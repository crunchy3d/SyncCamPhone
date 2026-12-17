package com.crunchy3d.synccamphone;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * V0.208 dev09 (Beam Pro, Adreno 710: storage blocks <= 128 MB): a float storage buffer of a compute
 * shader split into two buffers. The shader text is rewritten: the declaration "layout(std430, binding = b)
 * [readonly] buffer Bb { float name[]; };" becomes two buffers (name_a at b, name_b at b2) + accessors,
 * every read name[k] becomes name_r(k), every write name[k] = v / name[k] += v becomes name_w(k, ...).
 * Elements below the split index S (an int expression: a literal or a uniform) are in name_a, the rest
 * in name_b at k - S. Used ONLY when the GPU's block limit is too small; other phones keep the original text.
 * Pure Java (no Android): tested on the PC with glslang (tools/check_shaders.py --split).
 */
final class GlslSplit {
    private GlslSplit() {
    }

    /**
     * @param src    shader text
     * @param name   buffer array name ("aux", "dev")
     * @param b2     binding of the second buffer
     * @param split  split index (GLSL int expression)
     * @param splitU if not null: a uniform declaration added for the split index (e.g. "uniform int devS;\n")
     */
    static String split(String src, String name, int b2, String split, String splitU) {
        Pattern decl = Pattern.compile("layout\\(std430, binding = (\\d+)\\) (readonly )?buffer (\\w+) \\{ float "
                + name + "\\[\\]; \\};\\n");
        Matcher m = decl.matcher(src);
        if (!m.find()) return src;
        boolean ro = m.group(2) != null;
        String blk = m.group(3);
        String ph = "\u0001DECL\u0001";
        String body = src.substring(0, m.start()) + ph + src.substring(m.end());
        body = rewrite(body, name);
        String ra = ro ? "readonly " : "";
        StringBuilder d = new StringBuilder();
        d.append("layout(std430, binding = ").append(m.group(1)).append(") ").append(ra).append("buffer ").append(blk)
                .append(" { float ").append(name).append("_a[]; };\n");
        d.append("layout(std430, binding = ").append(b2).append(") ").append(ra).append("buffer ").append(blk)
                .append("s { float ").append(name).append("_b[]; };\n");
        if (splitU != null) d.append(splitU);
        d.append("float ").append(name).append("_r(int k) { int s = ").append(split).append("; return k < s ? ")
                .append(name).append("_a[k] : ").append(name).append("_b[k - s]; }\n");
        if (!ro) {
            d.append("void ").append(name).append("_w(int k, float v) { int s = ").append(split).append("; if (k < s) ")
                    .append(name).append("_a[k] = v; else ").append(name).append("_b[k - s] = v; }\n");
        }
        return body.replace(ph, d.toString());
    }

    private static boolean idChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    /** name[i] -> name_r(i); name[i] = v; -> name_w(i, v); name[i] += v; -> name_w(i, name_r(i) + (v)); */
    private static String rewrite(String s, String name) {
        StringBuilder out = new StringBuilder();
        String key = name + "[";
        int p = 0;
        while (true) {
            int q = s.indexOf(key, p);
            if (q < 0) {
                out.append(s, p, s.length());
                return out.toString();
            }
            if (q > 0 && idChar(s.charAt(q - 1))) {       // e.g. "faux[": not ours
                out.append(s, p, q + key.length());
                p = q + key.length();
                continue;
            }
            out.append(s, p, q);
            int e = match(s, q + name.length(), '[', ']');
            String idx = rewrite(s.substring(q + key.length(), e), name);
            int r = e + 1;
            while (r < s.length() && s.charAt(r) == ' ') r++;
            boolean set = r < s.length() && s.charAt(r) == '=' && (r + 1 >= s.length() || s.charAt(r + 1) != '=');
            boolean add = r + 1 < s.length() && s.charAt(r) == '+' && s.charAt(r + 1) == '=';
            if (set || add) {
                int v0 = r + (set ? 1 : 2);
                int v1 = endOfStatement(s, v0);
                String v = rewrite(s.substring(v0, v1), name).trim();
                if (set) out.append(name).append("_w(").append(idx).append(", ").append(v).append(")");
                else out.append(name).append("_w(").append(idx).append(", ").append(name).append("_r(").append(idx)
                        .append(") + (").append(v).append("))");
                p = v1;                                       // the ';' stays
            } else {
                out.append(name).append("_r(").append(idx).append(")");
                p = e + 1;
            }
        }
    }

    private static int match(String s, int open, char o, char c) {
        int depth = 0;
        for (int i = open; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == o) depth++;
            else if (ch == c && --depth == 0) return i;
        }
        throw new IllegalStateException("GlslSplit: unbalanced " + o);
    }

    private static int endOfStatement(String s, int from) {
        int depth = 0;
        for (int i = from; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '(' || ch == '[') depth++;
            else if (ch == ')' || ch == ']') depth--;
            else if (ch == ';' && depth == 0) return i;
        }
        throw new IllegalStateException("GlslSplit: no ';'");
    }

    /** PC test: java GlslSplit in.comp out.comp auxS  -> both buffers split (aux at 17, dev at 18 + uniform devS). */
    public static void main(String[] a) throws Exception {
        String t = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(a[0])), "UTF-8");
        t = split(t, "aux", 17, a[2], null);
        t = split(t, "dev", 18, "devS", "uniform int devS;\n");
        java.nio.file.Files.write(java.nio.file.Paths.get(a[1]), t.getBytes("UTF-8"));
    }
}
