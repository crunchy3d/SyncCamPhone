package com.crunchy3d.synccamphone;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * V0.208 dev11 (#B2 item 3): the HDR+ long block's landing compared between the phones. Each phone publishes the
 * starts of its long frames ("seq:5.012,11.013,..." in periods after T, master time): a CAMERA in its STATUS
 * (field 46), the CONTROL in its STATE (field 74; a CONTROL without its own burst passes on the newest camera list).
 * Every phone compares its own list with the other one(s): the same number of frames and every start within
 * MAX_DIFF periods, else the long block is not used (on both phones: they compare the same two lists).
 * (10 Pro probe dev10: a CAMERA's long frame came 3 - 5 frames after the CONTROL's.)
 */
final class LongCheck {
    private LongCheck() {
    }

    static final double MAX_DIFF = 0.25;
    static final String NO_PARTNER = "no list of the other phone";

    static volatile int role;                       // 0 alone, 1 CONTROL, 2 CAMERA (SyncActivity)
    static volatile int peers;                      // CONTROL: connected cameras (MasterNode)
    static volatile String own = "-";               // "seq:list"
    static volatile String control = "-";           // CAMERA: the CONTROL's (or reference) list from STATE
    static final Map<String, String> cams = new ConcurrentHashMap<>();   // CONTROL: camera id -> "seq:list"

    /** dev12c: "seq:list" = a phone's own list, "seq=list" = the CONTROL's FINAL list (the frames all phones use). */
    private static int sep(String v) {
        if (v == null) return -1;
        int a = v.indexOf(':'), b = v.indexOf('=');
        return a < 0 ? b : b < 0 ? a : Math.min(a, b);
    }

    static int seqOf(String v) {
        int c = sep(v);
        if (c <= 0) return -1;
        try {
            return Integer.parseInt(v.substring(0, c));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static boolean isFinal(String v) {
        int c = sep(v);
        return c > 0 && v.charAt(c) == '=';
    }

    private static String listOf(String v) {
        return v.substring(sep(v) + 1);
    }

    /** CONTROL -> STATE field: its own list, else the newest camera list (a CONTROL without camera). */
    static String stateField() {
        String best = own;
        int bs = seqOf(best);
        for (String v : cams.values()) {
            int s = seqOf(v);
            if (s > bs) {
                bs = s;
                best = v;
            }
        }
        return bs < 0 ? "-" : best;
    }

    /**
     * dev12c (#239: one long frame missing on the CAMERA - the whole block was dropped on both phones): only the long
     * frames present on all phones at the same moments are used. mine = this phone's starts in time order; keep (same
     * length) = which of them to use. The CONTROL compares with every camera, publishes the common frames as its
     * FINAL list ("seq=list"); a CAMERA keeps its frames that are in that list. Returns null = use the kept frames,
     * NO_PARTNER... = no list (all kept), else why the whole block is not used (fewer than half at the same moments).
     */
    static String decide(int seq, String mine, long timeoutMs, boolean[] keep) {
        java.util.Arrays.fill(keep, true);
        own = seq + ":" + mine;
        int r = role;
        if (r == 0 || (r == 1 && peers <= 0)) return null;
        double[] x = sorted(mine);
        long until = android.os.SystemClock.elapsedRealtime() + timeoutMs;
        long untilCam = until + 2000;                 // the CAMERA: the CONTROL decides after the lists came
        while (true) {
            long now = android.os.SystemClock.elapsedRealtime();
            if (r == 2) {
                String c = control;
                if (seqOf(c) == seq && (isFinal(c) || now >= untilCam)) return match(x, sorted(listOf(c)), "CONTROL", keep);
                if (now >= untilCam) return NO_PARTNER + " after " + (timeoutMs + 2000) / 1000 + " s";
            } else {
                int got = 0;
                for (String v : cams.values()) if (seqOf(v) == seq) got++;
                if (got >= peers) {
                    String bad = null;
                    for (String v : cams.values()) {
                        if (seqOf(v) != seq) continue;
                        String why = match(x, sorted(listOf(v)), "camera", keep);
                        if (why != null && bad == null) bad = why;
                    }
                    if (bad != null) {
                        java.util.Arrays.fill(keep, false);
                        own = seq + "=none";
                        return bad;
                    }
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < x.length; i++) {
                        if (!keep[i]) continue;
                        if (sb.length() > 0) sb.append(',');
                        sb.append(String.format(Locale.US, "%.3f", x[i]));
                    }
                    own = seq + "=" + (sb.length() == 0 ? "none" : sb.toString());
                    return null;
                }
                if (now >= until) {
                    own = seq + "=" + mine;
                    return NO_PARTNER + " after " + timeoutMs / 1000 + " s";
                }
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                return NO_PARTNER + " (interrupted)";
            }
        }
    }

    private static double[] sorted(String s) {
        double[] v = parse(s);
        java.util.Arrays.sort(v);
        return v;
    }

    /** keep[i] &= x[i] has a partner in y (within MAX_DIFF, each used once); null, or why the block is not used. */
    static String match(double[] x, double[] y, String other, boolean[] keep) {
        boolean[] used = new boolean[y.length];
        int common = 0;
        for (int i = 0; i < x.length; i++) {
            int best = -1;
            double bd = MAX_DIFF;
            for (int j = 0; j < y.length; j++) {
                double d = Math.abs(x[i] - y[j]);
                if (!used[j] && d <= bd) {
                    bd = d;
                    best = j;
                }
            }
            if (best >= 0) {
                used[best] = true;
                common++;
            } else {
                keep[i] = false;
            }
        }
        if (x.length > 0 && (common == 0 || 2 * common < Math.max(x.length, y.length))) {
            StringBuilder sb = new StringBuilder();
            for (double v : y) sb.append(sb.length() > 0 ? "," : "").append(String.format(Locale.US, "%.3f", v));
            return String.format(Locale.US, "only %d of %d long frames at the same moments as on the %s (%s)", common,
                    Math.max(x.length, y.length), other, sb.length() == 0 ? "none" : sb);
        }
        return null;
    }

    private static double[] parse(String s) {
        if (s == null || s.isEmpty() || s.equals("none")) return new double[0];
        String[] p = s.split(",");
        double[] v = new double[p.length];
        for (int i = 0; i < p.length; i++) {
            try {
                v[i] = Double.parseDouble(p[i]);
            } catch (NumberFormatException e) {
                v[i] = Double.NaN;
            }
        }
        return v;
    }
}
