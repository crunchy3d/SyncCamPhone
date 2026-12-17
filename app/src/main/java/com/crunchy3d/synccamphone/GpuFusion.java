package com.crunchy3d.synccamphone;

import android.opengl.GLES30;
import android.opengl.GLES31;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.function.ToIntFunction;

/**
 * V0.210 dev02 (#68 processing speed): the heavy per-pixel work of the develop fusion stage on the GPU
 * (OpenGL ES 3.1 compute, in GpuRobust's context): channel SNR, fusion weights + Laplacian pyramid, noise clamp +
 * crush (Gaussian blurs, edge-aware guided filters) and the noise map. Each plane is its own storage buffer
 * (w x h floats, 16 MB at half resolution: below every storage-block limit); the kernels bind their planes at
 * bindings 0..5 (GpuRobust's bindings there are restored by close()). The same kernels in Java: tools/bench/
 * FusionSim.java (the PC bench) - keep both identical. Blurs: running sums over SEG outputs per invocation.
 */
final class GpuFusion implements MergeCore.FusionGpu {
    private static final int SEG = 16, NBIND = 6;

    private final ToIntFunction<String> compiler;
    private final List<int[]> planes = new ArrayList<>();     // {gl buffer, w, h, in use}
    private final int[] saved = new int[NBIND];
    private final int cntBuf;
    private int pBox, pGPrep, pGAB, pGOut, pSnr, pVW, pDown, pLap, pUpAdd, pFill, pGm, pLim, pClamp, pNoise;

    GpuFusion(ToIntFunction<String> compiler) {
        this.compiler = compiler;
        for (int i = 0; i < NBIND; i++) {
            int[] v = new int[1];
            GLES30.glGetIntegeri_v(GLES31.GL_SHADER_STORAGE_BUFFER_BINDING, i, v, 0);
            saved[i] = v[0];
        }
        pBox = program(BOXSEG);
        pGPrep = program(GPREP);
        pGAB = program(GAB);
        pGOut = program(GOUT);
        pSnr = program(SNR);
        pVW = program(FUSEVW);
        pDown = program(DOWN2);
        pLap = program(LAPACC);
        pUpAdd = program(UPADD);
        pFill = program(FILL);
        pGm = program(FUSEGM);
        pLim = program(LIM0);
        pClamp = program(CLAMP);
        pNoise = program(NOISE);
        int[] b = new int[1];
        GLES31.glGenBuffers(1, b, 0);
        cntBuf = b[0];
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, cntBuf);
        GLES31.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, 16, null, GLES31.GL_DYNAMIC_COPY);
        check("fusion init");
    }

    private int program(String src) {
        return compiler.applyAsInt(src);
    }

    private static void check(String what) {
        int e = GLES31.glGetError();
        if (e != GLES31.GL_NO_ERROR) throw new IllegalStateException(String.format(java.util.Locale.US, "GL error 0x%x at %s", e, what));
    }

    // ------------------------------------------------------------------ planes

    @Override public int plane(int w, int h) {
        for (int i = 0; i < planes.size(); i++) {      // a free plane of this size
            int[] p = planes.get(i);
            if (p[3] == 0 && p[1] == w && p[2] == h) {
                p[3] = 1;
                return i;
            }
        }
        int[] b = new int[1];
        GLES31.glGenBuffers(1, b, 0);
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, b[0]);
        GLES31.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, 4 * w * h, null, GLES31.GL_DYNAMIC_COPY);
        check("plane " + w + " x " + h);
        planes.add(new int[]{b[0], w, h, 1});
        return planes.size() - 1;
    }

    @Override public void free(int p) {
        if (p >= 0) planes.get(p)[3] = 0;
    }

    private int w(int p) {
        return planes.get(p)[1];
    }

    private int h(int p) {
        return planes.get(p)[2];
    }

    private static final int CHUNK = 1 << 22;

    @Override public void put(int p, float[] a) {
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, planes.get(p)[0]);
        for (int o = 0; o < a.length; o += CHUNK) {
            int n = Math.min(CHUNK, a.length - o);
            GLES31.glBufferSubData(GLES31.GL_SHADER_STORAGE_BUFFER, 4 * o, 4 * n, FloatBuffer.wrap(a, o, n));
        }
        check("put");
    }

    @Override public void get(int p, float[] a) {
        GLES31.glMemoryBarrier(GLES31.GL_ALL_BARRIER_BITS);
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, planes.get(p)[0]);
        ByteBuffer bb = (ByteBuffer) GLES31.glMapBufferRange(GLES31.GL_SHADER_STORAGE_BUFFER, 0, 4 * a.length, GLES31.GL_MAP_READ_BIT);
        if (bb == null) throw new IllegalStateException("map failed (" + GLES31.glGetError() + ")");
        bb.order(ByteOrder.nativeOrder()).asFloatBuffer().get(a);
        GLES31.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER);
        check("get");
    }

    @Override public void close() {
        int[] ids = new int[planes.size() + 1];
        for (int i = 0; i < planes.size(); i++) ids[i] = planes.get(i)[0];
        ids[planes.size()] = cntBuf;
        planes.clear();
        for (int i = 0; i < NBIND; i++) GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, i, saved[i]);
        GLES31.glDeleteBuffers(ids.length, ids, 0);
        for (int p : new int[]{pBox, pGPrep, pGAB, pGOut, pSnr, pVW, pDown, pLap, pUpAdd, pFill, pGm, pLim, pClamp, pNoise}) {
            if (p != 0) GLES31.glDeleteProgram(p);
        }
        GLES31.glGetError();
    }

    // ------------------------------------------------------------------ dispatch helpers

    /** Binds the planes (or -1: a placeholder, the first plane) at 0, 1, ... */
    private void bind(int... ps) {
        for (int i = 0; i < ps.length; i++) {
            int p = ps[i] >= 0 ? ps[i] : ps[0];
            GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, i, planes.get(p)[0]);
        }
    }

    private static void u(int p, String n, int v) {
        GLES31.glUniform1i(GLES31.glGetUniformLocation(p, n), v);
    }

    private static void u(int p, String n, float v) {
        GLES31.glUniform1f(GLES31.glGetUniformLocation(p, n), v);
    }

    private static void use(int p, int w, int h) {
        GLES31.glUseProgram(p);
        u(p, "w", w);
        u(p, "h", h);
    }

    private static void run(int gx, int gy, String what) {
        GLES31.glDispatchCompute((gx + 15) / 16, (gy + 15) / 16, 1);
        GLES31.glMemoryBarrier(GLES31.GL_ALL_BARRIER_BITS);
        check(what);
    }

    // ------------------------------------------------------------------ kernels

    private void boxSeg(int src, int dst, int dir, int r, int mode) {
        int w = w(src), h = h(src);
        bind(src, dst);
        use(pBox, w, h);
        u(pBox, "dir", dir);
        u(pBox, "r", r);
        u(pBox, "mode", mode);
        if (dir == 0) run((w + SEG - 1) / SEG, h, "box");
        else run(w, (h + SEG - 1) / SEG, "box");
    }

    @Override public void gauss(int src, int dst, float sigma) {
        int w = w(src), h = h(src), r = Math.max(1, Math.round(sigma * 0.8f));
        int t1 = plane(w, h), t2 = plane(w, h);
        boxSeg(src, t1, 0, r, 0);
        boxSeg(t1, t2, 1, r, 0);
        boxSeg(t2, t1, 0, r, 0);
        boxSeg(t1, t2, 1, r, 0);
        boxSeg(t2, t1, 0, r, 0);
        boxSeg(t1, dst, 1, r, 0);
        free(t1);
        free(t2);
    }

    private void boxMean(int src, int dst, int r) {
        int t = plane(w(src), h(src));
        boxSeg(src, t, 0, r, 1);
        boxSeg(t, dst, 1, r, 1);
        free(t);
    }

    @Override public void guidedLog(int guide, int p, float pMin, int dst, int r, float eps) {
        int w = w(guide), h = h(guide);
        int I = plane(w, h), P = plane(w, h), II = plane(w, h), IP = plane(w, h);
        bind(guide, p, I, P, II, IP);
        use(pGPrep, w, h);
        u(pGPrep, "pMin", pMin);
        run(w, h, "guided prep");
        int mI = plane(w, h), mP = plane(w, h), mII = plane(w, h), mIP = plane(w, h);
        boxMean(I, mI, r);
        boxMean(P, mP, r);
        boxMean(II, mII, r);
        boxMean(IP, mIP, r);
        free(P);
        free(II);
        free(IP);
        int A = plane(w, h), B = plane(w, h);
        bind(mI, mP, mII, mIP, A, B);
        use(pGAB, w, h);
        u(pGAB, "eps", eps);
        run(w, h, "guided ab");
        free(mP);
        free(mII);
        free(mIP);
        boxMean(A, mI, r);                            // mI = mean A
        int mB = plane(w, h);
        boxMean(B, mB, r);
        free(A);
        free(B);
        bind(mI, I, mB, dst);
        use(pGOut, w, h);
        run(w, h, "guided out");
        free(mI);
        free(mB);
        free(I);
    }

    private int shadeBuf;

    @Override public void snr(int sr, int sg, int sb, int sw, int dst, float[] k, int[] shCh, int[] xo, float[] shade,
                              int nR, int rowLen, int sensW, int sensH, float rS, float rO, float[] ccm) {
        int w = w(dst), h = h(dst);
        boolean hasShade = shade != null && nR >= 2;
        int[] b = new int[1];
        GLES31.glGenBuffers(1, b, 0);
        shadeBuf = b[0];
        float[] sh = hasShade ? shade : new float[4];
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, shadeBuf);
        GLES31.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, 4 * sh.length, FloatBuffer.wrap(sh), GLES31.GL_STATIC_DRAW);
        bind(sr, sg, sb, sw, dst);
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 5, shadeBuf);
        use(pSnr, w, h);
        GLES31.glUniform1fv(GLES31.glGetUniformLocation(pSnr, "k"), 3, k, 0);
        GLES31.glUniform1fv(GLES31.glGetUniformLocation(pSnr, "ccm"), 9, ccm, 0);
        GLES31.glUniform3i(GLES31.glGetUniformLocation(pSnr, "shCh"), shCh[0], shCh[1], shCh[2]);
        GLES31.glUniform3i(GLES31.glGetUniformLocation(pSnr, "xo"), xo[0], xo[1], xo[2]);
        u(pSnr, "hasShade", hasShade ? 1 : 0);
        u(pSnr, "nR", Math.max(2, nR));
        u(pSnr, "rowLen", rowLen);
        u(pSnr, "sensW", sensW);
        u(pSnr, "sensH", sensH);
        u(pSnr, "rS", rS);
        u(pSnr, "rO", rO);
        run(w, h, "snr");
        GLES31.glDeleteBuffers(1, b, 0);
    }

    @Override public void fuseVW(int lum, int v, int w, float[] gk, int ne, int k, float inv2s2) {
        float[] g = new float[7];
        System.arraycopy(gk, 0, g, 0, Math.min(7, ne));
        bind(lum, v, w);
        use(pVW, w(lum), h(lum));
        GLES31.glUniform1fv(GLES31.glGetUniformLocation(pVW, "gk"), 7, g, 0);
        u(pVW, "ne", Math.min(7, ne));
        u(pVW, "k", k);
        u(pVW, "inv2s2", inv2s2);
        run(w(lum), h(lum), "fuse vw");
    }

    @Override public void down2(int src, int dst) {
        bind(src, dst);
        use(pDown, w(dst), h(dst));
        u(pDown, "sw", w(src));
        u(pDown, "sh", h(src));
        run(w(dst), h(dst), "down2");
    }

    @Override public void lapAcc(int res, int gw, int gv, int nv) {
        bind(res, gw, gv, nv);
        use(pLap, w(res), h(res));
        u(pLap, "hasNv", nv >= 0 ? 1 : 0);
        u(pLap, "w2", nv >= 0 ? w(nv) : 1);
        u(pLap, "h2", nv >= 0 ? h(nv) : 1);
        run(w(res), h(res), "lap");
    }

    @Override public void upAdd(int o, int res, int dst) {
        bind(o, res, dst);
        use(pUpAdd, w(dst), h(dst));
        u(pUpAdd, "w2", w(o));
        u(pUpAdd, "h2", h(o));
        run(w(dst), h(dst), "upadd");
    }

    @Override public void fill(int p, float v) {
        bind(p);
        use(pFill, w(p), h(p));
        u(pFill, "v", v);
        run(w(p), h(p), "fill");
    }

    @Override public void fuseGm(int fo, int lum, int dst, float gmax, float eps) {
        bind(fo, lum, dst);
        use(pGm, w(dst), h(dst));
        u(pGm, "gmax", gmax);
        u(pGm, "eps", eps);
        run(w(dst), h(dst), "gm");
    }

    @Override public void lim0(int ls, int ws, int dst, float rS, float rO, float g0, float vis) {
        bind(ls, ws, dst);
        use(pLim, w(dst), h(dst));
        u(pLim, "hasWs", ws >= 0 ? 1 : 0);
        u(pLim, "rS", rS);
        u(pLim, "rO", rO);
        u(pLim, "g0", g0);
        u(pLim, "vis", vis);
        run(w(dst), h(dst), "lim0");
    }

    @Override public long[] clamp(int g, int fl, int cf, float g0, float lo, float hi) {
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, cntBuf);
        GLES31.glBufferSubData(GLES31.GL_SHADER_STORAGE_BUFFER, 0, 16, java.nio.IntBuffer.wrap(new int[4]));
        bind(g, fl, cf);
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 3, cntBuf);
        use(pClamp, w(g), h(g));
        u(pClamp, "hasCf", cf >= 0 ? 1 : 0);
        u(pClamp, "g0", g0);
        u(pClamp, "lo", lo);
        u(pClamp, "hi", hi);
        run(w(g), h(g), "clamp");
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, cntBuf);
        ByteBuffer bb = (ByteBuffer) GLES31.glMapBufferRange(GLES31.GL_SHADER_STORAGE_BUFFER, 0, 16, GLES31.GL_MAP_READ_BIT);
        if (bb == null) throw new IllegalStateException("map counters failed");
        java.nio.IntBuffer ib = bb.order(ByteOrder.nativeOrder()).asIntBuffer();
        long[] c = {ib.get(0) & 0xFFFFFFFFL, ib.get(1) & 0xFFFFFFFFL};
        GLES31.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER);
        check("clamp counters");
        return c;
    }

    @Override public void noise(int ls, int ws, int g, int dst, float rS, float rO) {
        bind(ls, ws, g, dst);
        use(pNoise, w(dst), h(dst));
        u(pNoise, "hasWs", ws >= 0 ? 1 : 0);
        u(pNoise, "rS", rS);
        u(pNoise, "rO", rO);
        run(w(dst), h(dst), "noise");
    }

    // ------------------------------------------------------------------ GLSL (the same as FusionSim, line by line)

    private static final String HEAD = "#version 310 es\n"
            + "precision highp float;\nprecision highp int;\n"
            + "layout(local_size_x = 16, local_size_y = 16) in;\n"
            + "uniform int w, h;\n";

    private static final String B0 = "layout(std430, binding = 0) buffer B0 { float a0[]; };\n";
    private static final String B1 = "layout(std430, binding = 1) buffer B1 { float a1[]; };\n";
    private static final String B2 = "layout(std430, binding = 2) buffer B2 { float a2[]; };\n";
    private static final String B3 = "layout(std430, binding = 3) buffer B3 { float a3[]; };\n";
    private static final String B4 = "layout(std430, binding = 4) buffer B4 { float a4[]; };\n";
    private static final String B5 = "layout(std430, binding = 5) buffer B5 { float a5[]; };\n";

    /** One invocation per pixel; i = its index. */
    private static final String PIX = "void main() {\n"
            + "  int x = int(gl_GlobalInvocationID.x), y = int(gl_GlobalInvocationID.y);\n"
            + "  if (x >= w || y >= h) return;\n"
            + "  int i = y * w + x;\n";

    /** MergeCore.fastLog2 / fastExp2 / gam / degam. */
    private static final String FAST = ""
            + "float fastLog2(float v) {\n"
            + "  int b = floatBitsToInt(v);\n"
            + "  float e = float((b >> 23) & 255) - 127.0;\n"
            + "  float m = intBitsToFloat((b & 0x7FFFFF) | 0x3F800000);\n"
            + "  float ln = -1.7417939 + (2.8212026 + (-1.4699568 + (0.44717955 - 0.056570851 * m) * m) * m) * m;\n"
            + "  return e + ln * 1.4426950;\n"
            + "}\n"
            + "float fastExp2(float x) {\n"
            + "  if (x < -126.0) return 0.0;\n"
            + "  x = min(x, 127.0);\n"
            + "  float fi = floor(x);\n"
            + "  int i = int(fi);\n"
            + "  float f = x - fi;\n"
            + "  float p = 1.0 + f * (0.6931472 + f * (0.2402265 + f * (0.0555041 + f * 0.0096181)));\n"
            + "  return intBitsToFloat((i + 127) << 23) * p;\n"
            + "}\n"
            + "float gam(float x) { return x <= 1e-7 ? 0.0 : fastExp2(fastLog2(x) / 2.2); }\n"
            + "float degam(float v) { return v <= 1e-7 ? 0.0 : fastExp2(fastLog2(v) * 2.2); }\n";

    /** Box pass over SEG outputs (running sum): mode 0 = gauss box (clamped / (2r+1)), 1 = inside mean. */
    private static final String BOXSEG = HEAD + B0 + B1
            + "uniform int dir, r, mode;\n"
            + "void main() {\n"
            + "  int L = dir == 0 ? w : h, M = dir == 0 ? h : w;\n"
            + "  int line = dir == 0 ? int(gl_GlobalInvocationID.y) : int(gl_GlobalInvocationID.x);\n"
            + "  int s0 = (dir == 0 ? int(gl_GlobalInvocationID.x) : int(gl_GlobalInvocationID.y)) * " + SEG + ";\n"
            + "  if (line >= M || s0 >= L) return;\n"
            + "  int step = dir == 0 ? 1 : w, base = dir == 0 ? line * w : line;\n"
            + "  float s = 0.0;\n"
            + "  if (mode == 0) {\n"
            + "    for (int t = s0 - r; t <= s0 + r; t++) s += a0[base + clamp(t, 0, L - 1) * step];\n"
            + "  } else {\n"
            + "    for (int t = max(0, s0 - r); t <= min(L - 1, s0 + r); t++) s += a0[base + t * step];\n"
            + "  }\n"
            + "  int e = min(L, s0 + " + SEG + ");\n"
            + "  for (int t = s0; t < e; t++) {\n"
            + "    if (mode == 0) {\n"
            + "      a1[base + t * step] = s / float(2 * r + 1);\n"
            + "      s += a0[base + min(L - 1, t + r + 1) * step] - a0[base + max(0, t - r) * step];\n"
            + "    } else {\n"
            + "      int lo = max(0, t - r), hi = min(L - 1, t + r);\n"
            + "      a1[base + t * step] = s / float(hi - lo + 1);\n"
            + "      if (t + r + 1 < L) s += a0[base + (t + r + 1) * step];\n"
            + "      if (t - r >= 0) s -= a0[base + (t - r) * step];\n"
            + "    }\n"
            + "  }\n"
            + "}\n";

    /** guidedLog: I, P, II, IP (a2..a5) from the guide a0 and the input a1. */
    private static final String GPREP = HEAD + B0 + B1 + B2 + B3 + B4 + B5
            + "uniform float pMin;\n"
            + PIX
            + "  float a = log(max(1e-7, a0[i])), b = log(max(pMin, a1[i]));\n"
            + "  a2[i] = a;\n"
            + "  a3[i] = b;\n"
            + "  a4[i] = a * a;\n"
            + "  a5[i] = a * b;\n"
            + "}\n";

    /** guidedLog: A, B (a4, a5) from the means mI, mP, mII, mIP (a0..a3). */
    private static final String GAB = HEAD + B0 + B1 + B2 + B3 + B4 + B5
            + "uniform float eps;\n"
            + PIX
            + "  float mi = a0[i], mp = a1[i];\n"
            + "  float v = a2[i] - mi * mi, c = a3[i] - mi * mp;\n"
            + "  float aa = c / (v + eps);\n"
            + "  a4[i] = aa;\n"
            + "  a5[i] = mp - aa * mi;\n"
            + "}\n";

    /** guidedLog: out a3 = exp(mean A x I + mean B). */
    private static final String GOUT = HEAD + B0 + B1 + B2 + B3
            + PIX
            + "  a3[i] = exp(a0[i] * a1[i] + a2[i]);\n"
            + "}\n";

    /** channelSnr per pixel: smoothed R, G, B, weight (a0..a3) -> SNR of the brightest output channel (a4). */
    private static final String SNR = HEAD + B0 + B1 + B2 + B3 + B4
            + "layout(std430, binding = 5) buffer B5 { float shade[]; };\n"
            + "uniform float k[3];\nuniform float ccm[9];\nuniform ivec3 shCh, xo;\n"
            + "uniform int hasShade, nR, rowLen, sensW, sensH;\nuniform float rS, rO;\n"
            + PIX
            + "  float wv = max(1.0, a3[i]);\n"
            + "  vec3 mc = vec3(max(0.0, a0[i]), max(0.0, a1[i]), max(0.0, a2[i]));\n"
            + "  vec3 vc;\n"
            + "  float fy = float(2 * y) / float(sensH - 1) * float(nR - 1);\n"
            + "  int j = min(nR - 2, int(fy));\n"
            + "  float ay = fy - float(j);\n"
            + "  for (int c = 0; c < 3; c++) {\n"
            + "    float kk = k[c];\n"
            + "    if (hasShade == 1) {\n"
            + "      int cols = rowLen / 4, sc = shCh[c];\n"
            + "      float fx = float(2 * x + xo[c]) / float(sensW - 1) * float(cols - 1);\n"
            + "      int ix = min(cols - 2, int(fx));\n"
            + "      float ax = fx - float(ix);\n"
            + "      int o0 = j * rowLen, o1 = (j + 1) * rowLen;\n"
            + "      float s00 = shade[o0 + ix * 4 + sc], s10 = shade[o1 + ix * 4 + sc];\n"
            + "      float s01 = shade[o0 + (ix + 1) * 4 + sc], s11 = shade[o1 + (ix + 1) * 4 + sc];\n"
            + "      float r0 = s00 * (1.0 - ay) + s10 * ay;\n"
            + "      float r1 = s01 * (1.0 - ay) + s11 * ay;\n"
            + "      kk *= r0 * (1.0 - ax) + r1 * ax;\n"
            + "    }\n"
            + "    vc[c] = (kk * rS * mc[c] + kk * kk * rO) / wv / (c == 1 ? 2.0 : 1.0);\n"
            + "  }\n"
            + "  float best = -1.0, snr = 0.0;\n"
            + "  for (int ch = 0; ch < 3; ch++) {\n"
            + "    float c0 = ccm[3 * ch], c1 = ccm[3 * ch + 1], c2 = ccm[3 * ch + 2];\n"
            + "    float o = c0 * mc[0] + c1 * mc[1] + c2 * mc[2];\n"
            + "    float v = c0 * c0 * vc[0] + c1 * c1 * vc[1] + c2 * c2 * vc[2];\n"
            + "    if (o > best) {\n"
            + "      best = o;\n"
            + "      snr = max(0.0, o) / sqrt(max(1e-20, v));\n"
            + "    }\n"
            + "  }\n"
            + "  a4[i] = snr;\n"
            + "}\n";

    /** Fusion: v (a1) and the normalised weight (a2) of exposure k from the luminance a0. */
    private static final String FUSEVW = HEAD + B0 + B1 + B2 + FAST
            + "uniform float gk[7];\nuniform int ne, k;\nuniform float inv2s2;\n"
            + PIX
            + "  float l = a0[i], sum = 0.0, wk = 0.0;\n"
            + "  for (int j = 0; j < ne; j++) {\n"
            + "    float vv = gam(min(1.0, l * gk[j])) - 0.5;\n"
            + "    float wv = exp(-vv * vv * inv2s2) + 1e-6;\n"
            + "    sum += wv;\n"
            + "    if (j == k) wk = wv;\n"
            + "  }\n"
            + "  a1[i] = gam(min(1.0, l * gk[k]));\n"
            + "  a2[i] = wk / sum;\n"
            + "}\n";

    /** Pyramid reduce: [1 2 1]^2 / 16 of a0 (sw x sh) -> a1 (w x h). */
    private static final String DOWN2 = HEAD + B0 + B1
            + "uniform int sw, sh;\n"
            + PIX
            + "  int y0 = max(0, 2 * y - 1), y1 = min(sh - 1, 2 * y), y2 = min(sh - 1, 2 * y + 1);\n"
            + "  int x0 = max(0, 2 * x - 1), x1 = min(sw - 1, 2 * x), x2 = min(sw - 1, 2 * x + 1);\n"
            + "  float s = a0[y0 * sw + x0] + 2.0 * a0[y0 * sw + x1] + a0[y0 * sw + x2]\n"
            + "      + 2.0 * (a0[y1 * sw + x0] + 2.0 * a0[y1 * sw + x1] + a0[y1 * sw + x2])\n"
            + "      + a0[y2 * sw + x0] + 2.0 * a0[y2 * sw + x1] + a0[y2 * sw + x2];\n"
            + "  a1[i] = s / 16.0;\n"
            + "}\n";

    /** Pyramid expand (bilinear) of the plane a3 / a0 (w2 x h2) at (x, y) of the w x h grid -> float u. */
    private static final String UP_A3 = ""
            + "  float fy = min(float(h2) - 1.001, float(y) * 0.5);\n"
            + "  int y0 = int(fy);\n"
            + "  float ay = fy - float(y0);\n"
            + "  float fx = min(float(w2) - 1.001, float(x) * 0.5);\n"
            + "  int x0 = int(fx);\n"
            + "  float ax = fx - float(x0);\n"
            + "  int x1 = min(w2 - 1, x0 + 1), y1 = min(h2 - 1, y0 + 1);\n"
            + "  float u = (a3[y0 * w2 + x0] * (1.0 - ax) + a3[y0 * w2 + x1] * ax) * (1.0 - ay)\n"
            + "      + (a3[y1 * w2 + x0] * (1.0 - ax) + a3[y1 * w2 + x1] * ax) * ay;\n";

    private static final String UP_A0 = ""
            + "  float fy = min(float(h2) - 1.001, float(y) * 0.5);\n"
            + "  int y0 = int(fy);\n"
            + "  float ay = fy - float(y0);\n"
            + "  float fx = min(float(w2) - 1.001, float(x) * 0.5);\n"
            + "  int x0 = int(fx);\n"
            + "  float ax = fx - float(x0);\n"
            + "  int x1 = min(w2 - 1, x0 + 1), y1 = min(h2 - 1, y0 + 1);\n"
            + "  float u = (a0[y0 * w2 + x0] * (1.0 - ax) + a0[y0 * w2 + x1] * ax) * (1.0 - ay)\n"
            + "      + (a0[y1 * w2 + x0] * (1.0 - ax) + a0[y1 * w2 + x1] * ax) * ay;\n";

    /** res (a0) += gw (a1) x (gv (a2) - up2(nv (a3))); no nv: res += gw x gv. */
    private static final String LAPACC = HEAD + B0 + B1 + B2 + B3
            + "uniform int hasNv, w2, h2;\n"
            + PIX
            + "  float lap = a2[i];\n"
            + "  if (hasNv == 1) {\n"
            + UP_A3
            + "    lap = a2[i] - u;\n"
            + "  }\n"
            + "  a0[i] += a1[i] * lap;\n"
            + "}\n";

    /** dst (a2) = up2(o (a0)) + res (a1). */
    private static final String UPADD = HEAD + B0 + B1 + B2
            + "uniform int w2, h2;\n"
            + PIX
            + UP_A0
            + "  a2[i] = u + a1[i];\n"
            + "}\n";

    private static final String FILL = HEAD + B0
            + "uniform float v;\n"
            + PIX
            + "  a0[i] = v;\n"
            + "}\n";

    /** The fusion gain (a2) from the collapsed pyramid (a0) and the luminance (a1). */
    private static final String FUSEGM = HEAD + B0 + B1 + B2 + FAST
            + "uniform float gmax, eps;\n"
            + PIX
            + "  float lo = degam(min(1.0, max(0.0, a0[i])));\n"
            + "  a2[i] = min(gmax, lo / max(a1[i], eps));\n"
            + "}\n";

    /** nightClamp: the gain limit (a2) where the lifted noise stays below vis 8-bit levels. */
    private static final String LIM0 = HEAD + B0 + B1 + B2
            + "uniform int hasWs;\nuniform float rS, rO, g0, vis;\n"
            + PIX
            + "  const float C = 255.0 * 1.055 / 2.4, e = 1.0 / 2.4;\n"
            + "  float l = max(1e-6, a0[i]);\n"
            + "  float sig = sqrt(max(1e-12, rS * l + rO) / max(1.0, hasWs == 1 ? a1[i] : 1.0));\n"
            + "  float lim = pow(vis / (C * pow(l, e - 1.0) * sig), 1.0 / e);\n"
            + "  a2[i] = max(g0, min(1e6, lim));\n"
            + "}\n";

    /** nightClamp's last loop: g (a0) limited by the smoothed limit (a1), x the crush factor of the smoothed SNR (a2). */
    private static final String CLAMP = HEAD + B0 + B1 + B2
            + "layout(std430, binding = 3) buffer B3 { uint cnt[]; };\n"
            + "uniform int hasCf;\nuniform float g0, lo, hi;\n"
            + "shared uint c0, c1;\n"
            + "void main() {\n"
            + "  int x = int(gl_GlobalInvocationID.x), y = int(gl_GlobalInvocationID.y);\n"
            + "  if (gl_LocalInvocationIndex == 0u) { c0 = 0u; c1 = 0u; }\n"
            + "  barrier();\n"
            + "  if (x < w && y < h) {\n"
            + "    int i = y * w + x;\n"
            + "    float g = a0[i], gm = max(g0, a1[i]);\n"
            + "    if (g > gm) {\n"
            + "      g = gm;\n"
            + "      atomicAdd(c0, 1u);\n"
            + "    }\n"
            + "    if (hasCf == 1) {\n"
            + "      float t = clamp((a2[i] - lo) / (hi - lo), 0.0, 1.0);\n"
            + "      float f = min(1.0, max(1e-4, t * t * (3.0 - 2.0 * t)));\n"
            + "      if (f < 0.99) atomicAdd(c1, 1u);\n"
            + "      g *= f;\n"
            + "    }\n"
            + "    a0[i] = g;\n"
            + "  }\n"
            + "  barrier();\n"
            + "  if (gl_LocalInvocationIndex == 0u) {\n"
            + "    if (c0 > 0u) atomicAdd(cnt[0], c0);\n"
            + "    if (c1 > 0u) atomicAdd(cnt[1], c1);\n"
            + "  }\n"
            + "}\n";

    /** noiseMap: 8-bit size of the noise after the gain (a3) from the smoothed luminance (a0), weight (a1), gain (a2). */
    private static final String NOISE = HEAD + B0 + B1 + B2 + B3
            + "uniform int hasWs;\nuniform float rS, rO;\n"
            + PIX
            + "  float l = max(0.0, a0[i]), g = a2[i];\n"
            + "  float sig = sqrt(max(1e-12, rS * l + rO) / max(1.0, hasWs == 1 ? a1[i] : 1.0));\n"
            + "  float yy = min(1.0, max(1e-6, l * g));\n"
            + "  float slope = yy <= 0.0031308 ? 12.92 : 1.055 / 2.4 * pow(yy, 1.0 / 2.4 - 1.0);\n"
            + "  a3[i] = min(255.0, 255.0 * slope * sig * g);\n"
            + "}\n";
}
