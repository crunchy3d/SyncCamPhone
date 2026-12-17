package com.crunchy3d.synccamphone;

import java.util.Arrays;
import java.util.stream.IntStream;

/**
 * HDR burst merge + development without Android classes: the app (BurstMerger, an adapter for
 * Camera2 images and metadata) and the PC bench (tools/bench) run exactly this code.
 *
 * Merge (HDR+-like): reference frame + others; per frame: half-resolution green image, global
 * shift (1/8 res search), 64 px tiles (+/-3 px), difference to the reference -> noise variance
 * measured per brightness level -> weight 1 up to ROBUST * variance, 0 from twice that, 3x3
 * erosion (no ghosts) -> weighted sum per 2x2 Bayer quad. Long frames (bracketing) are scaled to
 * the reference exposure, weight x ratio, near-clipped pixels fade out. Then hot pixels.
 *
 * Develop (standard methods, see develop()):
 *  1. black / white level, white balance and colour matrix of the camera (capture result: the
 *     camera's own auto white balance), lens shading map;
 *  2. tone mapping by exposure fusion (Mertens et al. 2007, as in Google's HDR+ paper, Hasinoff
 *     et al. 2016): the merged image is rendered at several synthetic exposures (2 EV apart, from
 *     "highlights kept" to "median at mid-grey"), each pixel weighted by how well exposed it is,
 *     blended with Laplacian pyramids (no halos); done on the half-resolution luminance, the
 *     resulting gain is applied to the full-resolution colour image;
 *  3. sRGB with a mild S-curve, colour noise reduction, motion-area median.
 */
final class MergeCore {
    static final float ROBUST = 3f;
    static final float LOW_SIGNAL = 10f;          // raw units: below, the reference cannot show motion
    static final float ALIGN_MIN = 20f;           // raw units: darker reference tiles take the global shift
    static final float ALIGN_MIN_FIRST = 3f;      // the same for the first longer frame (+ the 3 % rule)
    // near-clip colour: from this raw level (fraction of white) towards neutral white (green
    // compresses slightly before it clips: magenta fringes at a bulb's edge with 0.80)
    static final float CLIP_DESAT = 0.65f;
    static final float DEFRINGE_FROM = 0.35f;     // clip map level (blurred): defringe from here
    // longer frames near their clip level (raw max of the quad, fraction of white): usable fully
    // below CLIP_USE_LO, not from CLIP_USE_HI (the sensor is slightly non-linear just below clipping)
    static final float CLIP_USE_LO = 0.70f, CLIP_USE_HI = 0.85f;
    static final int CLIP_GROW = 1;               // quads (= 2 px) excluded around clipped parts
    static final float CLIP_FEATHER = 1.5f;       // quads: soft transition
    static final int TILE = 64, SEARCH = 3;
    // motion test: tolerated misalignment next to edges (quarter-res pixels = 4 sensor px x this):
    // the paper's lit edge / shelf edge were rejected as motion -> noisy blocks
    static final float EDGE_TOL = 1.5f;

    /** Camera data of the burst (from the reference frame's capture result). */
    static final class Meta {
        int W, H, white = 1023;
        final float[] black = {64, 64, 64, 64};   // per 2x2 position (row-major)
        final int[] color = {0, 1, 1, 2};          // 0 R, 1 G, 2 B per 2x2 position (row-major)
        final float[] wb = {2, 1, 1, 2};           // white balance gains r, g_even, g_odd, b
        final float[] ccm = {1, 0, 0, 0, 1, 0, 0, 0, 1};   // white-balanced camera RGB -> linear sRGB, rows
        float[][] shading;                         // lens shading: rows x (cols*4: R Geven Godd B), or null
        long exposureNs = 10_000_000L;             // of the reference frame: the scene's light level
        // this unit's factory colour calibration (diagonal of SENSOR_CALIBRATION_TRANSFORM /
        // DNG CameraCalibration: reference camera -> this camera), R, G, B
        final float[] cal = {1, 1, 1};
        int iso = 100;
        // V0.204 dev03: lens distortion of the RAW sensor (LENS_DISTORTION k1..k5, LENS_INTRINSIC_CALIBRATION
        // fx fy cx cy s, in pre-correction active array pixels; SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE), or null
        float[] lensDist, lensIntr;
        int[] preCorr;                              // left top width height
        // dev03a: does the camera itself correct distortion (DISTORTION_CORRECTION_AVAILABLE_MODES has a mode
        // other than OFF)? FALSE: its values are never used / checked (Pixel 4 tele: wrong shape) -> not applied.
        // null = not known (older bench scenes): applied
        Boolean camCorrects;
        // dev03b: is the RAW from the ultra-wide? Only there the camera's own JPEG is corrected with these values
        // (7a UW #111/#112 within 2 px); main ~1 px (10 Pro #224), telephoto JPEGs NOT corrected (10 Pro #223:
        // -7 px pincushion, ours -15; Pixel 4 #143). FALSE: not applied; null = unknown (older scenes): applied
        Boolean lensWide;
    }

    /**
     * Global rendering of a burst, shared by all phones of a stereo set: the master publishes its
     * own (white balance + colour matrix of its reference frame, fusion exposures, brightness), the
     * cameras develop with exactly these numbers, so both images look the same (only the local
     * tone mapping follows each image). Text form: "r;ge;go;b|ccm(9 ;)|g0|step|ne|bright".
     */
    static final class Tone {
        final float[] wb = new float[4];
        final float[] ccm = new float[9];
        float g0 = 1, step = 1, bright = 1;
        int ne = 1;
        // V0.203 dev05: the shadow lift's median level (log2), so that all phones lift the same areas the same
        // (a dark area seen by one phone only moved its own median); NaN = each phone its own (older master)
        float shMed = Float.NaN;
        // V0.203 dev07: the mid anchor (weight, median output level, exponent; see fuseGain)
        float midT = 0, midA = 1, midS = 1;
        // V0.203 dev17: the EARLY part only (white balance, colour matrix, fusion exposures; sent before the
        // master's fusion): the camera fuses with it and waits for the full Tone (brightness, ...) afterwards
        boolean early;

        String encode() {
            StringBuilder s = new StringBuilder();
            for (int i = 0; i < 4; i++) s.append(i > 0 ? ";" : "").append(wb[i]);
            s.append('|');
            for (int i = 0; i < 9; i++) s.append(i > 0 ? ";" : "").append(ccm[i]);
            s.append('|').append(g0).append('|').append(step).append('|').append(ne).append('|').append(bright);
            s.append('|').append(shMed);                                 // NaN = none; older cameras ignore extra fields
            s.append('|').append(midT).append('|').append(midA).append('|').append(midS);
            return s.toString();
        }

        static Tone decode(String s) {
            try {
                String[] f = s.split("\\|");
                Tone t = new Tone();
                String[] w = f[0].split(";"), c = f[1].split(";");
                for (int i = 0; i < 4; i++) t.wb[i] = Float.parseFloat(w[i]);
                for (int i = 0; i < 9; i++) t.ccm[i] = Float.parseFloat(c[i]);
                t.g0 = Float.parseFloat(f[2]);
                t.step = Float.parseFloat(f[3]);
                t.ne = Integer.parseInt(f[4]);
                t.bright = Float.parseFloat(f[5]);
                if (f.length > 6) t.shMed = Float.parseFloat(f[6]);
                if (f.length > 9) {
                    t.midT = Float.parseFloat(f[7]);
                    t.midA = Float.parseFloat(f[8]);
                    t.midS = Float.parseFloat(f[9]);
                }
                return t;
            } catch (Exception e) {
                return null;
            }
        }
    }

    /** Master: publish(); camera: await() (null = develop alone). */
    interface ToneLink {
        void publish(Tone t);

        Tone await();

        /** V0.203 dev17: master - the early part (wb, ccm, fusion exposures) before its fusion. */
        default void publishEarly(Tone t) {
        }

        /** V0.203 dev17: camera - the early part (Tone.early) or the full Tone (older master), null = alone. */
        default Tone awaitEarly() {
            return await();
        }

        /** V0.203 dev05: master - its black point level (8-bit luma of the darkest BLACK_PCT %), after its develop. */
        default void publishBlack(int level) {
        }

        /** Camera: the master's black point level, or -1 (not received in time: own level). */
        default int awaitBlack() {
            return -1;
        }

        /** V0.205 dev05a: true = this phone waits for the master's rendering (camera), false = it publishes. */
        default boolean receives() {
            return false;
        }

        /** V0.210 dev07 (#68i-b): now in the master's clock (ns), MIN_VALUE = unknown. */
        default long masterNowNs() {
            return Long.MIN_VALUE;
        }

        /** V0.210 dev07 (#68i-b): master - the early part sent; camera - arrived (master clock, ns). */
        default long earlyNetNs() {
            return Long.MIN_VALUE;
        }
    }

    ToneLink toneLink;
    private Tone shared;                          // the master's rendering (camera), or null
    int[] checkCpuPx, checkGpuPx;                 // dev17a: GPU merge "Check", develop differs: both images (before levels)
    int checkW, checkH;
    int[] checkMap;                               // dev17b: largest difference per 4x4 block (x8, grey)
    int checkMapW, checkMapH;
    private long tWaitLate;                     // V0.203 dev17: camera - ms waited for the full Tone after its fusion
    private boolean lateMissing;                  // V0.203 dev17: early part received, the full Tone not
    private final float[] wbOwn;
    private final float[] cal;                    // R, G, B factory calibration of this unit
    private final float[] lensDist, lensIntr;      // V0.204 dev03 (see Meta)
    private final int[] preCorr;
    private final Boolean camCorrects, lensWide;

    /** The burst's raw frames (row-major Bayer, W*H unsigned 16 bit values). */
    interface Frames {
        void read(int k, short[] buf);

        /**
         * The raw data of frame k as it is (row-major Bayer, 2 bytes per pixel little endian, rows
         * directStride bytes apart), or null: the GPU uploads it without a copy in the Java heap.
         */
        default java.nio.ByteBuffer direct(int k) {
            return null;
        }

        default int directStride(int k) {
            return 0;
        }

        /**
         * Frame k is there (true) or missing (false: skipped). The merge during the capture
         * (PhotoBurst) waits here until the frame is final.
         */
        default boolean has(int k) {
            return true;
        }

        /** Frame k is no longer needed (the app closes the camera Image). */
        void release(int k);
    }

    // ---------------------------------------------------------------- GPU (item 21, 2026-11-18)
    // The robustness weights (half of the merge time) can run on the phone's GPU (GpuRobust, OpenGL ES
    // 3.1 compute). The PC bench has no factory: always the CPU. gpuMode 0 CPU, 1 GPU (CPU when it
    // fails), 2 CHECK: both, the CPU result used, the difference + timings in the log.
    static final String[] GPU_NAMES = {"Off", "On", "Check"};
    static volatile int gpuMode = Integer.getInteger("gpuMode", 0);

    /**
     * The merge on the GPU: same maths as the CPU code (float instead of double). Per merge: the
     * reference; per frame: its raw data + shifts, the robustness weights (robustWeightsCpu), the
     * longer frame's use map + blurred green, the accumulation. The accumulator stays on the GPU.
     */
    interface Gpu {
        /** Reference colour planes, its raw data (accumulator start) and its noise variance. */
        void setReference(float[][] refPl, short[] refRaw, float[] refVar);

        /** Frame k's raw data (row-major Bayer), from a Java array or a direct buffer. */
        void uploadRaw(short[] raw);

        void uploadRaw(java.nio.ByteBuffer bb, int rowStride);

        /** fixWarm on the GPU's frame; returns the number of pixels fixed. */
        int fixWarm(float abs, float rel, float neighbour);

        /** fixBlack: the 16x16 block medians per CFA channel (4 x bw x bh, row-major blocks). */
        float[] blockMedians(int bw, int bh);

        /** fixBlack pre-test: per block the number of values below below[d] (4 x bw x bh). */
        float[] blockBelow(int bw, int bh, float[] below);

        /** fixBlack: adds add[d] to the frame (clipped at white). */
        void addBlack(int[] add, int white);

        /** Half-res green of the frame (greenHalf) into plane p (MergeCore.GP_*). */
        void green(int p);

        /** measuredRatio samples: v / p where valid, else -1 (every step-th quad). */
        float[] ratioSamples(int gP, int prevP, float clip, int step, int count);

        void copyPlane(int src, int dst);

        void divPlane(int p, float d);

        /** align(): coarse errors, row partial sums {169 x rows}. */
        float[] alignCoarse(int refP, int gP, float clamp, int rows);

        /** align(): refine, per shift and sampled row {sum, count}. */
        float[] alignRefine(int refP, int gP, float clamp, int cy, int cx, int R, int step, int rows);

        /** align(): per tile and shift the error, then per tile the reference sum. */
        float[] alignTiles(int refP, int gP, float clamp, int gy, int gx, int search);

        /** The tile shifts (half-res px) of the frame for the weights / accumulation. */
        void setShifts(int[][][] sh);

        /**
         * Aligned colour planes (+ clip mask when doNear); returns the bias samples (every 7th quad:
         * 3x3 mean of the reference and the frame, R, G, B: 6 floats), valid until weights().
         */
        java.nio.FloatBuffer samples(float rk, float clipG, boolean doNear);

        /** Robustness + erosion + blur -> the frame's weight plane; returns its mean (every 31st quad). */
        double weights(double[] bias, boolean doNear, boolean doClipQ, double rS, double rO, double kS2,
                       double kO2, double RR, float rk, boolean oldErode);

        /** Check mode: the weight plane against the CPU's: {max |d|, sum |d|, count > 0.02}. */
        double[] compareWeights(float[] cpu);

        /** Longer frame: use map (clip ramp, erosion, feather) + its blurred green (noise model). */
        void longMaps(float rk, float lo, float hi, int grow, int featherR, boolean featherCap, boolean clipPixel,
                      int greenR, float greenBlack);

        /** #62 C: the frame's weight plane (and a longer frame's use map / its unwidened clip ramp, when not null) to the CPU. */
        void readWeights(float[] we, float[] use, float[] use0);

        /** #62 C: the frame's weight plane back to the GPU (after motionBlobs). */
        void writeWeights(float[] we);

        /** #62 regions: accumulator + weight sum (as readAccumulator gives them) back to the GPU. */
        void writeAccumulator(float[] acc, float[] wsum);

        /** Adds the frame to the accumulator (CPU merge loop: the same formula). */
        void accumulate(boolean isLong, boolean natK, float rk, double kS, double kO, double kR);

        /** Accumulator (W x H) and weight sum (W2 x H2) back to the CPU. */
        void readAccumulator(float[] acc, float[] wsum);

        /**
         * End of the merge on the GPU: accumulator / weight sum, hot pixels (removeHotPixels), adaptive
         * denoise (adaptiveDenoise). Returns {hot pixels, denoised pixels}.
         */
        int[] finishMerge(boolean hot, boolean newHot, float warmNb, boolean den, double rS, double rO,
                          float denK, float denSpace, double denMin, double R);

        /** Check mode: the GPU's final merged data against the CPU's: {max |d| DN, sum |d|, count > 0.5 DN, n}. */
        double[] compareFinal(float[] acc);

        /** Develop on the GPU: frees the merge buffers, output crop cw x ch. */
        void beginDevelop(int cw, int ch);

        /** develop() step 5 (demosaic, colour, gain, sRGB + S-curve) of the crop at (cx, cy). */
        void render(float[] m, float[] clipQ, float[] gmap, float[] lift, float[] toneRatio, int lw4, int lh4,
                    float[][] shading, int shCh, float[] ccm, float minGain, float lk, int cx, int cy, int[] color);

        /** V0.205 dev05 astro light colour: the neutral-white step's target (r, g, b planes per quad) for the next render, or null = white. */
        void lightTint(float[] t);

        /** #63 step 2: the noise map (half-res sensor grid, 8-bit levels) for chroma + sharpen, or null = old. */
        void noise(float[] n8, int cx, int cy);

        void chroma();

        void localContrast(float amount, int r, float eps, float clMax);

        void sharpen(float amount);

        /** #63 lens-correcting sharpening of the final image (after the levels; noise map from noise()), in place. */
        void lensSharpen(int[] px, float k);

        /** V0.210 dev14 (#68n): the GPU program times since the last call (then cleared), "" = none. */
        default String kernelTimes() {
            return "";
        }

        /** V0.210 dev13 (#68k): the last lensSharpen's times ("upload a, gpu b, read c ms"), "" = not measured. */
        default String lensTimes() {
            return "";
        }

        void readPixels(int[] out);

        /** Check mode: {max |d| levels, sum |d|, count > 1 level, n}. */
        double[] comparePixels(int[] cpu);

        String info();

        /** Waits until the GPU has finished (timings). */
        void sync();

        /** The GL context on the calling thread / off it (merge and develop may run on different threads). */
        void makeCurrent();

        void releaseCurrent();

        /** V0.210 dev04 (#68e): ms of weights() spent reading the mean back (since the last call; timing on). */
        default long takeMeanMs() {
            return 0;
        }

        /** V0.210 dev02 (#68): frees the merge-only buffers and opens the fusion planes (context current). */
        FusionGpu fusion();

        void close();
    }

    /**
     * V0.210 dev02 (#68): the heavy per-pixel work of the fusion stage (develop step 4) on the GPU - planes of
     * w x h floats in GPU memory (GpuFusion; PC bench: FusionSim, the same kernels in Java). MergeCore keeps the
     * statistics and the decisions; each method is the body of a CPU loop / filter of this class (float maths).
     */
    interface FusionGpu {
        int plane(int w, int h);

        void free(int p);

        void put(int p, float[] a);

        void get(int p, float[] a);

        /** = gauss(): 3 x (horizontal + vertical) box passes, radius max(1, round(0.8 sigma)), clamped edges. */
        void gauss(int src, int dst, float sigma);

        /** = guidedLog(guide, max(pMin, p)). */
        void guidedLog(int guide, int p, float pMin, int dst, int r, float eps);

        /** channelSnr's per-pixel part: k = gain per R, G, B; shCh = shading channel (shade null: none); xo = column offset. */
        void snr(int sr, int sg, int sb, int sw, int dst, float[] k, int[] shCh, int[] xo, float[] shade, int nR,
                 int rowLen, int sensW, int sensH, float rS, float rO, float[] ccm);

        /** fuseGainFusion weights: v = gam(min(1, lum gk[k])), w = normalised well-exposedness of exposure k. */
        void fuseVW(int lum, int v, int w, float[] gk, int ne, int k, float inv2s2);

        void down2(int src, int dst);

        /** res += gw (gv - up2(nv)); nv < 0: res += gw gv. */
        void lapAcc(int res, int gw, int gv, int nv);

        /** dst = up2(o) + res. */
        void upAdd(int o, int res, int dst);

        void fill(int p, float v);

        /** The fusion gain: min(gmax, degam(fo) / max(lum, eps)). */
        void fuseGm(int fo, int lum, int dst, float gmax, float eps);

        /** nightClamp's noise limit (ws < 0: weight 1). */
        void lim0(int ls, int ws, int dst, float rS, float rO, float g0, float vis);

        /** nightClamp's last loop in place on g (cf < 0: no crush); returns {clamped, crushed} pixel counts. */
        long[] clamp(int g, int fl, int cf, float g0, float lo, float hi);

        /** noiseMap's per-pixel part (ws < 0: weight 1). */
        void noise(int ls, int ws, int g, int dst, float rS, float rO);

        /** Frees all planes (the GPU state as before). */
        void close();
    }

    interface GpuFactory {
        /** ds = the 2x2 positions of R, G1, G2, B. Called on the merge thread (GL context there). */
        Gpu create(int W, int H, int tile, float[] black, int[] ds) throws Exception;
    }

    static volatile GpuFactory gpuFactory;        // set by the app (BurstMerger)
    private Gpu gpu;                              // during a merge, or null
    private long gpuMs, cpuMs;                    // weights time (check mode: both)
    private double gpuMaxD, gpuSumD;
    private long gpuBad, gpuN;
    private double[] gpuAccCmp;
    private long gpuPreShiftDiff, gpuPreTiles, gpuPreBlackDiff, gpuPreWarmDiff;
    private double gpuPreRatioDiff;
    // timings of the GPU pre-steps (synchronised: GL calls return before the GPU is done)
    static final boolean GPU_TIMES = !Boolean.getBoolean("noGpuTimes");
    private long gtUp, gtWarm, gtBlack, gtGreen, gtRatio, gtAlign;
    private long gfWait, gfSmp, gfBias, gfRob, gfMean, gfLong, gfAcc, gfFin, gfRead;    // #68e: per-frame merge times
    private final StringBuilder gfDone = new StringBuilder();

    private long gpuLap(long t0) {
        if (GPU_TIMES) gpu.sync();
        return now() - t0;
    }
    private int[] gpuCnt;

    final int W, H, W2, H2;
    private final int white;
    private final float[] black;
    private final int[] color;
    private final float[] gain = new float[4];    // per 2x2 position
    private final float[] ccm;
    private final float[][] shading;
    private final double sceneScale;              // normalised value -> scene light level (exposure x ISO)
    private float minGain = 1;                    // clip level after WB (where the first channel saturates)
    String log = "";

    MergeCore(Meta m) {
        W = m.W;
        H = m.H;
        W2 = W / 2;
        H2 = H / 2;
        white = m.white;
        black = m.black.clone();
        color = m.color.clone();
        ccm = m.ccm.clone();
        shading = m.shading;
        sceneScale = 1.0 / (m.exposureNs / 1e9 * m.iso / 50.0);
        wbOwn = m.wb.clone();
        cal = m.cal.clone();
        lensDist = m.lensDist;
        lensIntr = m.lensIntr;
        preCorr = m.preCorr;
        camCorrects = m.camCorrects;
        lensWide = m.lensWide;
        setWb(m.wb);
    }

    /** Calibration factor of a white-balance entry (r, g_even, g_odd, b). */
    private float calOfWb(int i) {
        return i == 0 ? cal[0] : i == 3 ? cal[2] : cal[1];
    }

    private final float[] wbUsed = new float[4];

    /** V0.209 dev02 (#70): the white balance (r, g_even, g_odd, b) the develop uses - for the DNG. */
    float[] wbUsed() {
        return wbUsed.clone();
    }

    /** V0.209 dev02 (#70): the colour matrix (rows, white-balanced camera RGB -> linear sRGB) - for the DNG. */
    float[] ccmUsed() {
        return ccm.clone();
    }

    private void setWb(float[] wb) {
        System.arraycopy(wb, 0, wbUsed, 0, 4);
        float gg = (wb[1] + wb[2]) / 2;
        for (int i = 0; i < 4; i++) gain[i] = color[i] == 0 ? wb[0] : color[i] == 2 ? wb[3] : gg;
        minGain = Math.min(gain[0], Math.min(gain[1], Math.min(gain[2], gain[3])));
    }

    static long now() {
        return System.nanoTime() / 1_000_000L;
    }

    /** One raw frame (a view of the shared buffer). */
    private final class Raw {
        final short[] px;

        Raw(short[] buf) {
            px = buf;
        }

        int get(int y, int x) {
            return px[y * W + x] & 0xFFFF;
        }
    }

    /** Merged Bayer -> 16-bit raw values (rounded, clipped at the white level) for the DNG. */
    /**
     * Scale for the merged DNG: the largest power of 2 with white x scale <= 65535 (10-bit
     * sensor: 64, i.e. 6 extra bits). The merge averages many frames and scales the longer
     * ones down, so its shadows have far finer steps than 1 sensor unit; rounding to sensor
     * units would throw that away. Black and white level are scaled the same (DngPatch).
     */
    int dngScale() {
        int s = 1;
        while ((long) white * s * 2 <= 65535) s *= 2;
        return s;
    }

    /** Merged Bayer -> unsigned 16-bit (stored in short), scaled by dngScale(). */
    short[] toRaw16(float[] m) {
        int sc = dngScale();
        int top = white * sc;
        short[] s = new short[m.length];
        for (int i = 0; i < m.length; i++) s[i] = (short) Math.min(top, Math.max(0, Math.round(m[i] * sc)));
        return s;
    }

    // ------------------------------------------------------------------ merge

    /**
     * Merges the frames (index ref = reference); releases every frame when it has been
     * used. Returns the merged Bayer data (raw units, float) and fills wsumOut (half res).
     * expRatio[k] = exposure of frame k / exposure of the reference (null = all 1).
     */
    float[] merge(Frames frames, int n, int refIdx, float[][] wsumOut, float[] expRatio) {
        try {
            return mergeImpl(frames, n, refIdx, wsumOut, expRatio);
        } catch (RuntimeException | Error e) {
            closeGpu();
            throw e;
        }
    }

    /** Frees the GPU (after develop, or when the photo is given up). */
    void releaseGpu() {
        closeGpu();
    }

    private float[] mergeImpl(Frames frames, int n, int refIdx, float[][] wsumOut, float[] expRatio) {
        long t0 = now();
        // V0.210 dev05 (#68e-b): the GPU (context, programs, buffers: 0.3 - 0.8 s on the 7a) starts on its own thread
        // while the reference is prepared below (the same conditions as the GPU block further down)
        final boolean newRobust0 = noiseS != null && noiseO != null && !Boolean.getBoolean("oldRobust");
        final boolean noiseModel0 = noiseS != null && noiseO != null && noiseS.length > refIdx;
        final boolean lowB0 = astro && Boolean.getBoolean("clipBound");
        final boolean regions0 = blobOn() && newRobust0 && noiseModel0 && n > 1 && !Boolean.getBoolean("noRegions");
        final boolean fmOn0 = FREQ_MERGE && plusMode && noiseModel0 && !lowB0 && !regions0;
        closeGpu();
        GpuStart gs = null;
        if (!fmOn0 && newRobust0 && noiseModel0 && !lowB0 && gpuMode > 0 && gpuFactory != null
                && System.getProperty("dbgRow") == null && !Boolean.getBoolean("robStats")) {
            closeStaleGpu();
            gs = new GpuStart(gpuFactory, W, H, TILE, black, bayerOrder());
        }
        final StringBuilder rp = new StringBuilder();     // #68e-b: reference preparation times
        long tl = now();
        short[] buf = new short[W * H];
        long tRead = 0, tAlign = 0, tWeight = 0, tAcc = 0, ts;
        ts = now();
        frames.read(refIdx, buf);
        rp.append("read ").append(now() - tl);
        tl = now();
        int warmFixed = fixWarm(buf, refIdx);
        rp.append(", warm ").append(now() - tl);
        tl = now();
        StringBuilder blackLog = new StringBuilder();
        fixBlack(buf, refIdx, blackLog);
        rp.append(", black ").append(now() - tl);
        tl = now();
        Raw rr = new Raw(buf);
        tRead += now() - ts;
        float[] acc = new float[W * H];
        // ASTRO: a clipped longer frame still says "at least its clip level / ratio" - in the glow
        // around a lamp all long frames clip and only the short reference (a few DN, read noise)
        // was left: black dots after the strong astro brightening (2026-11-17). Static tripod
        // scene: the merge is not allowed below that bound. (Not for handheld HDR: motion.)
        final float[] lowBound = astro && Boolean.getBoolean("clipBound") ? new float[W * H] : null;
        IntStream.range(0, H).parallel().forEach(y -> {
            for (int x = 0; x < W; x++) acc[y * W + x] = rr.get(y, x);
        });
        rp.append(", copy ").append(now() - tl);
        tl = now();
        float[] refG = greenHalf(rr);
        // (3x3 median of the reference: only the old motion weights use it - memory)
        boolean oldW = noiseS == null || noiseO == null || Boolean.getBoolean("oldRobust");
        refGmCache = expRatio != null && oldW ? median3(refG, W2, H2) : refG;
        final float[] refQ = down(refG, W2, H2, 2);         // quarter res, for the motion weights
        // local edge strength of the reference (quarter res): next to strong edges a sub-pixel
        // misalignment gives large differences that are not motion (edge-aware tolerance)
        final float[] edgeQ;
        {
            final int w4 = W2 / 2, h4 = H2 / 2;
            float[] rb = gauss(refQ, w4, h4, 1f);
            edgeQ = new float[w4 * h4];
            IntStream.range(1, h4 - 1).parallel().forEach(y -> {
                for (int x = 1; x < w4 - 1; x++) {
                    int i = y * w4 + x;
                    float gx = (rb[i + 1] - rb[i - 1]) / 2, gy = (rb[i + w4] - rb[i - w4]) / 2;
                    float e = EDGE_TOL * Math.max(Math.abs(gx), Math.abs(gy));
                    edgeQ[i] = e * e;
                }
            });
        }
        rp.append(", green + edges ").append(now() - tl);
        tl = now();
        float[] wsum = new float[W2 * H2];
        Arrays.fill(wsum, 1f);
        // reference colour planes at half resolution (one value per Bayer quad, black subtracted)
        // and their local 3x3 means / variances: the per-pixel robustness (step 3)
        final boolean newRobust = noiseS != null && noiseO != null && !Boolean.getBoolean("oldRobust");
        final float[][] refPl = newRobust ? quadPlanes(rr, null, 1f, 0f, 0f) : null;
        rp.append(", planes ").append(now() - tl);
        tl = now();
        // (their 3x3 means / variances are computed on the fly in robustWeights - storing them took
        // 96 MB for the whole merge: out of memory on the phone, 2026-11-17)
        // noise of the reference per quad (DN^2), from its local mean (a noisy value would bias it)
        final float[] refVar;
        final boolean noiseModel = noiseS != null && noiseO != null && noiseS.length > refIdx;
        if (noiseModel) {
            float[] rm = gauss(refG, W2, H2, 1.5f);
            final double rS = noiseS[refIdx], rO = noiseO[refIdx], R = white - (black[0] + black[1] + black[2] + black[3]) / 4;
            refVar = new float[W2 * H2];
            for (int i = 0; i < rm.length; i++) refVar[i] = (float) ((rS * Math.max(0, rm[i]) / R + rO) * R * R);
        } else {
            refVar = null;
        }
        rp.append(", noise ").append(now() - tl);
        tl = now();
        // #62 regions: moving areas from ONE best frame, after the merge (frames kept open until then)
        final boolean regions = blobOn() && newRobust && noiseModel && n > 1 && !Boolean.getBoolean("noRegions");
        rgSeed = regions ? new byte[n][] : null;
        rgClip = regions ? new byte[n][] : null;
        final int[][][][] rgSh = regions ? new int[n][][][] : null;
        final float[] rgRk = regions ? new float[n] : null;
        if (regions) rgClip[refIdx] = clipQuarter(rr);
        // GPU (item 21): weights + long-frame maps + accumulation on the graphics chip; the
        // accumulator stays there until the end (gpuMode 1). Check (2): the CPU does everything as
        // before and its result is used, the GPU runs alongside and is compared.
        closeGpu();
        gpuMs = cpuMs = 0;
        gpuMaxD = gpuSumD = 0;
        gpuBad = gpuN = 0;
        String gpuNote = "";
        final boolean fmOn = FREQ_MERGE && plusMode && noiseModel && lowBound == null && !regions;
        if (gs != null) {
            long tg = now();
            try {
                gpu = gs.await();                         // #68e-b: started at the beginning (own thread)
                synchronized (MergeCore.class) {
                    openGpu = gpu;
                }
                gpu.makeCurrent();
                long tr = now();
                rp.append(", gpu wait ").append(tr - tg);
                gpu.setReference(refPl, buf, refVar);
                rp.append(", upload ").append(now() - tr);
                gpuNote = String.format(java.util.Locale.US, " [gpu %s, start %d ms (own thread, waited %d ms), reference %d ms]",
                        gpu.info(), gs.ms, tr - tg, now() - tr);
            } catch (Throwable e) {
                gpuNote = " [gpu failed: " + e + "]";
                closeGpu();
            }
            gs = null;
        }
        tl = now();
        StringBuilder lg = new StringBuilder();
        final FreqMerge fm = fmOn ? new FreqMerge(rr, refG, noiseS[refIdx], noiseO[refIdx]) : null;
        final float[] subRefGb = SUB_ALIGN && !fmOn && noiseModel ? gauss(refG, W2, H2, 1f) : null;
        rp.append(", sub ").append(now() - tl).append(String.format(java.util.Locale.US, "; first frame from %.2f s",
                (now() - t0) / 1000.0));
        if (fm != null) lg.append(" [freq merge, tile ").append(FM_T).append(", c ").append(FM_C).append(']');
        if (!regions) frames.release(refIdx);
        // frames in order of their light (the bracketing chain: fast -> longer -> longest)
        Integer[] order = new Integer[n];
        for (int k = 0; k < n; k++) order[k] = k;
        if (expRatio != null) Arrays.sort(order, (a, b) -> Float.compare(expRatio[a], expRatio[b]));
        PreState cst = new PreState();           // CPU chain state (previous longer frame, chain of ratios)
        cst.chainG = refG;
        GPreState gst = new GPreState();         // the GPU's own (On: alone; Check: alongside, compared)
        int[] warmBox = {warmFixed};
        for (int oi = 0; oi < n; oi++) {
            final int k = order[oi];
            if (k == refIdx) continue;
            if (skip != null && k < skip.length && skip[k]) {    // (astro: a shorter frame)
                frames.release(k);
                continue;
            }
            long tWaitK = now();
            boolean hasK = frames.has(k);                     // (merge during the capture: may wait)
            gfWait += now() - tWaitK;
            if (!hasK) continue;
            ts = now();
            final boolean natK = noMotion != null && k < noMotion.length && noMotion[k];
            final float gbk = (black[0] + black[1] + black[2] + black[3]) / 4;
            // ---- GPU: upload (On: straight from the camera / cache buffer), warm + black fix, green,
            // ratio, alignment (item 21, 2026-11-18)
            Pre gp = null;
            boolean bufRead = false;
            if (gpu != null) {
                try {
                    long tu = now();
                    java.nio.ByteBuffer dir = gpuMode == 1 ? frames.direct(k) : null;
                    if (dir != null) {
                        gpu.uploadRaw(dir, frames.directStride(k));
                    } else {
                        frames.read(k, buf);
                        bufRead = true;
                        gpu.uploadRaw(buf);
                    }
                    gtUp += gpuLap(tu);
                    gp = gpuPreFrame(k, expRatio, gst, gpuMode == 2 ? null : lg, gpuMode == 2 ? null : blackLog, warmBox);
                } catch (Throwable e) {
                    lg.append(" [gpu failed at frame ").append(k).append(": ").append(e).append(" - cpu from here]");
                    if (gpuMode == 1) gpu.readAccumulator(acc, wsum);
                    closeGpu();
                    gp = null;
                }
            }
            long tGpuPre = now() - ts;
            // ---- CPU (Off, Check, or after a GPU failure)
            Pre cp = null;
            if (gpu == null || gpuMode == 2) {
                cp = cpuPreFrame(frames, k, buf, bufRead, expRatio, refG, cst, lg, blackLog, warmBox);
                if (gp != null) {                             // check: the GPU's shifts / ratio
                    gpuPreTiles += cp.sh.length * cp.sh[0].length;
                    for (int i = 0; i < cp.sh.length; i++)
                        for (int j = 0; j < cp.sh[0].length; j++)
                            if (cp.sh[i][j][0] != gp.sh[i][j][0] || cp.sh[i][j][1] != gp.sh[i][j][1]) gpuPreShiftDiff++;
                    gpuPreRatioDiff = Math.max(gpuPreRatioDiff, Math.abs(cp.rk - gp.rk));
                    if (!java.util.Arrays.equals(cp.blackAdd, gp.blackAdd)) gpuPreBlackDiff++;
                    if (cp.warm != gp.warm) gpuPreWarmDiff++;
                }
            }
            Pre pr = cp != null ? cp : gp;
            if (Boolean.getBoolean("shiftDump")) {          // #63 bench diagnostics: tile shifts (dy,dx)
                StringBuilder sd = new StringBuilder("SHIFTS " + k + "\n");
                for (int[][] row : pr.sh) {
                    for (int[] t : row) sd.append(String.format(java.util.Locale.US, "%3d,%-3d", t[0], t[1]));
                    sd.append('\n');
                }
                System.out.print(sd);
            }
            if (regions) {
                rgSh[k] = pr.sh;
                rgRk[k] = pr.rk;
            }
            if (cp != null) {
                tRead += cp.tRead;
                tAlign += cp.tAlign;
            } else {
                tRead += tGpuPre - gp.tAlign;                 // upload + fixes + green
                tAlign += gp.tAlign;
            }
            final Raw r = cp != null ? cp.r : null;
            final float[] g = cp != null ? cp.g : null;
            final float rk = pr.rk;
            final boolean isLong = rk > 1f;
            final int[][][] sh = pr.sh;
            ts = now();
            subSh = null;
            subGrid = null;
            final boolean lt = LONG_REF && LONG_REF_SUB && isLong && cst.longTarget != null && r != null && g != null && fm == null
                    && (gpu == null || gpuMode == 2);
            if (lt || subRefGb != null && r != null && g != null && fm == null && (gpu == null || gpuMode == 2)) {
                double[] st = new double[2];
                // L2 bench: a long frame is refined against the first long frame (clean) - its noise in reference units
                float[][] grid = lt ? refineShifts(gauss(g, W2, H2, 1f), cst.longTarget, sh, 1f,
                        noiseS[refIdx] / cst.prevLongR, noiseO[refIdx] / (cst.prevLongR * cst.prevLongR), st)
                        : refineShifts(gauss(g, W2, H2, 1f), subRefGb, sh, rk, noiseS[refIdx], noiseO[refIdx], st);
                subGrid = grid;
                subSh = sh;
                lg.append(String.format(java.util.Locale.US, " [sub %.2f, %d%%]", st[0], Math.round(100 * st[1])));
                tAlign += now() - ts;
                ts = now();
            }
            if (fm != null && r != null) {                    // #63 point 3: frequency-domain merge
                double u = fm.addFrame(r, g, sh, rk);
                tAcc += now() - ts;
                cpuMs += now() - ts;
                frames.release(k);
                lg.append(String.format(java.util.Locale.US, " %d:%.2f", k, u));
                if (fm.subN > 0) lg.append(String.format(java.util.Locale.US, "(sub %.2f)", fm.subSum / fm.subN));
                continue;
            }
            // aligned green - reference, blurred
            final float clipG = (CLIP_USE_LO * white - gbk) / rk;   // longer frame's clip level (reference units)
            // weights per Bayer quad: the per-pixel robustness (newRobust), else the old quarter-
            // resolution tile weights (their temporaries are not built when they are not used: memory)
            double wm = 0;
            boolean cpuDo = gpu == null || gpuMode == 2;
            if (gpu != null) {
                long tg = now();
                try {
                    float rkG = gp.rk;
                    double wg = gpuFrame(gp.sh, rkG, k, refIdx, rkG > 1f, natK, (CLIP_USE_LO * white - gbk) / rkG, gbk,
                            cpuDo ? null : lg);
                    if (!cpuDo) wm = wg;
                    gpuMs += now() - tg;
                } catch (Throwable e) {
                    // the GPU failed: its accumulator (frames before this one) back to the CPU, the
                    // CPU does this frame again from the start (a failure leaves the merge to the CPU)
                    lg.append(" [gpu failed at frame ").append(k).append(": ").append(e).append(" - cpu from here]");
                    if (!cpuDo) gpu.readAccumulator(acc, wsum);
                    closeGpu();
                    if (!cpuDo) {
                        oi--;                                 // this frame again, on the CPU
                        continue;
                    }
                }
            }            if (!cpuDo) {
                tWeight += now() - ts;
                if (!regions) frames.release(k);
                lg.append(String.format(java.util.Locale.US, " %d:%.2f%s%s", k, wm,
                        isLong ? String.format(java.util.Locale.US, "(long x%.1f)", rk) : "", natK ? "(natural)" : ""));
                gfDone.append(String.format(java.util.Locale.US, " %.2f", (now() - t0) / 1000.0));   // #68e
                continue;
            }
            ts = now();
            final float[] we;
            if (newRobust && !natK) {
                we = robustWeights(r, sh, rk, k, refIdx, isLong, clipG, gbk, refPl, lg);
                for (int i = 0; i < we.length; i += 31) wm += we[i];
                wm /= (we.length + 30) / 31;
                if (gpu != null) {                            // check mode: the GPU's weights
                    double[] c = gpu.compareWeights(we);
                    gpuMaxD = Math.max(gpuMaxD, c[0]);
                    gpuSumD += c[1];
                    gpuBad += (long) c[2];
                    gpuN += we.length;
                }
            } else {
                we = oldWeights(sh, g, rk, isLong, clipG, refG, refQ, edgeQ);
                for (int i = 0; i < we.length; i += 31) wm += we[i];
                wm /= (we.length + 30) / 31;
            }
            tWeight += now() - ts;
            cpuMs += now() - ts;
            ts = now();
            // longer frame: where it may be used, decided over an AREA, not per pixel - near its
            // clip level the decision flickered from pixel to pixel between the frames (colour
            // specks / blocks at bright edges). Usable 1 below CLIP_USE_LO, 0 from CLIP_USE_HI
            // (fraction of white, any channel), then excluded CLIP_GROW quads around clipped
            // parts and blended over CLIP_FEATHER quads.
            // noise-optimal weight of a longer frame (inverse variance, Granados et al. 2010):
            // var(frame, its own units) = S_k x + O_k; scaled to the reference by 1/rk -> its
            // variance / rk^2; weight relative to the reference = rk^2 var_ref / var_k. In the
            // shot-noise range this is ~rk (as before), where the read noise dominates (the dark
            // parts) up to rk^2: the longer frame counts much more there.
            final float[] gMean = noiseModel && isLong ? gauss(g, W2, H2, 1.5f) : null;
            final double kS = noiseModel ? noiseS[Math.min(k, noiseS.length - 1)] : 0;
            final double kO = noiseModel ? noiseO[Math.min(k, noiseO.length - 1)] : 0;
            final double kR = white - gbk;
            final float[] use;
            float[] u0Keep = null;                        // #62 regions: the unwidened clip ramp
            if (isLong) {
                final float[] u0 = new float[W2 * H2];
                u0Keep = u0;
                final float lo = CLIP_USE_LO * white, hi = CLIP_USE_HI * white;
                IntStream.range(0, H2).parallel().forEach(qy -> {
                    for (int qx = 0; qx < W2; qx++) {
                        float fy = Math.max(0, Math.min(H2 - 1.001f, qy + shiftF(sh, qy, qx, 0)));
                        float fx = Math.max(0, Math.min(W2 - 1.001f, qx + shiftF(sh, qy, qx, 1)));
                        int sy = (int) fy, sx = (int) fx, mx = 0;
                        for (int d = 0; d < 4; d++) {
                            int yy = 2 * sy + d / 2, xx = 2 * sx + d % 2;
                            mx = Math.max(mx, Math.max(Math.max(r.get(yy, xx), r.get(yy, xx + 2)),
                                    Math.max(r.get(yy + 2, xx), r.get(yy + 2, xx + 2))));
                        }
                        u0[qy * W2 + qx] = Math.min(1f, Math.max(0f, (hi - mx) / (hi - lo)));
                    }
                });
                float[] u = u0;
                if (newRobust && CLIP_PIXEL) {
                    // STEP 4: with the per-pixel robustness the longer frame is limited only by its
                    // own clip ramp (CLIP_USE_LO..HI); the transitions are left to the robustness
                    // (no extra margin / blur around bright parts: the dotted light edges)
                    use = u0;
                } else {
                for (int g2 = 0; g2 < CLIP_GROW; g2++) u = erode3(u, W2, H2);
                float[] ug = gauss(u, W2, H2, CLIP_FEATHER);
                // the blur must not reach back into the clipped pixels themselves: there it gave
                // ~25 % weight, x rk (up to ~46) = far more than the reference - clipped (too
                // dark) values at bright edges, a dark / pink line around a white paper (test
                // 2026-11-15). Capped by the pixel's own limit.
                if (!Boolean.getBoolean("oldFeather")) {          // bench switch
                    for (int i = 0; i < ug.length; i++) ug[i] = Math.min(ug[i], u0[i]);
                }
                use = ug;
                }
            } else {
                use = null;
            }
            // #62 C: moving things whole (only with the per-pixel test + noise model - the phones always
            // have it; the old tile weights reject scattered tiles from noise alone: bench s1, s6)
            if (!natK && newRobust && blobOn()) blobNote(lg, motionBlobs(we, use, u0Keep, k));
            // accumulate the aligned Bayer quads
            final boolean cubOn = SUB_CUBIC && subGrid != null;
            IntStream.range(0, H2).parallel().forEach(qy -> {
                final float[][] cub = cubOn ? new float[2][4] : null;
                for (int qx = 0; qx < W2; qx++) {
                    if (lowBound != null && isLong) {
                        // nearest pixel of the aligned frame: clipped -> lower bound (reference units)
                        int ny = Math.min(H2 - 1, Math.max(0, Math.round(qy + shiftF(sh, qy, qx, 0))));
                        int nx = Math.min(W2 - 1, Math.max(0, Math.round(qx + shiftF(sh, qy, qx, 1))));
                        for (int d = 0; d < 4; d++) {
                            if (r.get(2 * ny + d / 2, 2 * nx + d % 2) < CLIP_USE_HI * white) continue;
                            float bk = black[d], lb = bk + (CLIP_USE_HI * white - bk) / rk;
                            int j = (2 * qy + d / 2) * W + 2 * qx + d % 2;
                            if (lb > lowBound[j]) lowBound[j] = lb;
                        }
                    }
                    float wq = natK ? 1f : we[qy * W2 + qx];
                    if (wq <= 0) continue;
                    // the shift varies smoothly between the tile centres (bilinear, sub-pixel): a
                    // per-tile jump of the shift made rectangles on smooth bright gradients
                    float fy = Math.max(0, Math.min(H2 - 1.001f, qy + shiftF(sh, qy, qx, 0)));
                    float fx = Math.max(0, Math.min(W2 - 1.001f, qx + shiftF(sh, qy, qx, 1)));
                    int sy = (int) fy, sx = (int) fx;
                    float ay = fy - sy, ax = fx - sx;
                    float w00 = (1 - ay) * (1 - ax), w01 = (1 - ay) * ax, w10 = ay * (1 - ax), w11 = ay * ax;
                    float wk = rk;                    // weight factor of a longer frame vs the reference
                    if (isLong) {
                        wq *= use[qy * W2 + qx];
                        if (wq <= 1e-4f) continue;
                        if (gMean != null) {
                            double own = Math.max(0, gMean[sy * W2 + sx]) * rk;    // its own units (DN)
                            double vk = (kS * own / kR + kO) * kR * kR;
                            // (no lower limit at rk: a longer frame at a higher ISO collects only its
                            // exposure ratio in photons - the noise model gives it less weight)
                            wk = (float) Math.min(rk * rk, Math.max(0.01 * rk, rk * rk * refVar[qy * W2 + qx] / vk));
                        }
                    }
                    for (int d = 0; d < 4; d++) {
                        int yy = 2 * sy + d / 2, xx = 2 * sx + d % 2;
                        float v = w00 * r.get(yy, xx) + w01 * r.get(yy, xx + 2) + w10 * r.get(yy + 2, xx) + w11 * r.get(yy + 2, xx + 2);
                        if (cub != null) {                    // #63 sub-pixel: Catmull-Rom, clamped to the 2x2
                            float[] wy = cub[0], wx = cub[1];
                            if (d == 0) { crW(ay, wy); crW(ax, wx); }
                            float cv = 0;
                            for (int a = 0; a < 4; a++) {
                                int ry = 2 * Math.max(0, Math.min(H2 - 1, sy - 1 + a)) + d / 2;
                                float rowv = 0;
                                for (int b = 0; b < 4; b++)
                                    rowv += wx[b] * r.get(ry, 2 * Math.max(0, Math.min(W2 - 1, sx - 1 + b)) + d % 2);
                                cv += wy[a] * rowv;
                            }
                            int p00 = r.get(yy, xx), p01 = r.get(yy, xx + 2), p10 = r.get(yy + 2, xx), p11 = r.get(yy + 2, xx + 2);
                            float lo = Math.min(Math.min(p00, p01), Math.min(p10, p11)), hi = Math.max(Math.max(p00, p01), Math.max(p10, p11));
                            v = SUB_CLAMP ? Math.max(lo, Math.min(hi, cv)) : cv;
                        }
                        if (isLong) {                         // scaled to the reference exposure, weight x rk
                            float bk = black[d];
                            v = wk * (bk + (v - bk) / rk);
                        }
                        acc[(2 * qy + d / 2) * W + 2 * qx + d % 2] += wq * v;
                    }
                    wsum[qy * W2 + qx] += isLong ? wq * wk : wq;
                }
            });
            tAcc += now() - ts;
            cpuMs += now() - ts;
            if (!regions) frames.release(k);
            lg.append(String.format(java.util.Locale.US, " %d:%.2f%s%s", k, wm,
                    isLong ? String.format(java.util.Locale.US, "(long x%.1f)", rk) : "", natK ? "(natural)" : ""));
        }
        if (regions) {                                    // #62: moving areas from ONE best frame
            long tr = now();
            try {
                boolean onGpu = gpu != null && gpuMode == 1;
                if (onGpu) gpu.readAccumulator(acc, wsum);
                String note = moveRegions(frames, n, refIdx, buf, acc, wsum, rgSh, rgRk, refQ);
                if (onGpu && !note.isEmpty()) gpu.writeAccumulator(acc, wsum);
                if (!note.isEmpty()) lg.append(note).append(String.format(java.util.Locale.US, " (%d ms)", now() - tr));
            } catch (Throwable e) {
                lg.append(" [regions failed: ").append(e).append(']');
            }
            for (int k = 0; k < n; k++) frames.release(k);
            rgSeed = rgClip = null;
        }
        // end of the merge: division, hot pixels, adaptive denoise - on the GPU (On), or the CPU
        // (Off, Check: the GPU's result compared below)
        final boolean doHot = !Boolean.getBoolean("noHot");
        final boolean doDen = noiseS != null && noiseO != null && !Boolean.getBoolean("noAdaptDenoise");
        warmFixed = warmBox[0];
        int hot = 0, den = 0;
        boolean gpuDone = false;
        if (gpu != null) {
            long tg = now();
            try {
                long tq = now();
                int[] c = gpu.finishMerge(doHot, !Boolean.getBoolean("oldHot"), WARM_NEIGHBOUR, doDen,
                        doDen ? noiseS[refIdx] : 0, doDen ? noiseO[refIdx] : 0, DEN_K, DEN_SPACE, DEN_MIN,
                        white - (black[0] + black[1] + black[2] + black[3]) / 4.0);
                gfFin += gpuLap(tq);
                if (gpuMode == 2) {
                    gpuCnt = c;
                } else {
                    tq = now();
                    gpu.readAccumulator(acc, wsum);
                    gfRead += now() - tq;
                    hot = c[0];
                    den = c[1];
                    gpuDone = true;
                }
            } catch (Throwable e) {
                if (gpuMode != 2) throw new IllegalStateException("GPU merge end failed: " + e, e);
                gpuNote += " [gpu end failed: " + e + "]";
                closeGpu();
            }
            gpuMs += now() - tg;
        }
        if (fm != null) {
            fm.finish(acc, wsum);
            if (Boolean.getBoolean("fmWsN")) Arrays.fill(wsum, (float) fm.n);   // bench: develop as for a full average
        } else if (!gpuDone) {
            IntStream.range(0, H).parallel().forEach(y -> {
                for (int x = 0; x < W; x++) acc[y * W + x] /= wsum[(y / 2) * W2 + x / 2];
            });
        }
        if (lowBound != null) {
            int nb = 0;
            for (int i = 0; i < acc.length; i++) {
                if (acc[i] < lowBound[i]) {
                    acc[i] = lowBound[i];
                    nb++;
                }
            }
            lg.append(String.format(java.util.Locale.US, " [clip bound %d px]", nb));
        }
        if (noiseS != null && noiseO != null && refIdx < noiseS.length) {
            refNoiseS = noiseS[refIdx];
            refNoiseO = noiseO[refIdx];
        }
        if (!gpuDone) {
            long tc = now();
            hot = doHot ? removeHotPixels(acc) : 0;
            if (fm != null) den = FM_WIENER ? fm.wiener(acc) : 0;
            else den = doDen ? adaptiveDenoise(acc, wsum, noiseS[refIdx], noiseO[refIdx]) : 0;
            cpuMs += now() - tc;
            if (gpu != null && gpuMode == 2) {
                try {
                    gpuAccCmp = gpu.compareFinal(acc);
                } catch (Throwable e) {
                    gpuNote += " [gpu compare failed: " + e + "]";
                }
            }
        }
        // (the GPU stays open for develop: closed there, or by releaseGpu / the next merge; its
        // context is released from this thread - develop may run on another one)
        if (gpu != null) {
            try {
                gpu.releaseCurrent();
            } catch (Throwable ignored) {
            }
        }
        boolean gpuRan = gpu != null || gpuMs > 0;
        if (gpuMode == 2 && gpuRan) {
            gpuNote += String.format(java.util.Locale.US, " [gpu check: gpu %d ms, cpu %d ms (weights, accumulate,"
                    + " hot px, denoise); weights diff max %.4f, mean %.5f, %d of %d quads > 0.02", gpuMs, cpuMs, gpuMaxD,
                    gpuN > 0 ? gpuSumD / gpuN : 0, gpuBad, gpuN);
            if (gpuAccCmp != null) {
                gpuNote += String.format(java.util.Locale.US, "; result diff max %.3f DN, mean %.5f DN, %d of %d px > 0.5 DN",
                        gpuAccCmp[0], gpuAccCmp[1] / Math.max(1, gpuAccCmp[3]), (long) gpuAccCmp[2], (long) gpuAccCmp[3]);
            }
            if (gpuCnt != null) {
                gpuNote += String.format(java.util.Locale.US, "; hot px gpu %d / cpu %d, denoised gpu %d / cpu %d",
                        gpuCnt[0], hot, gpuCnt[1], den);
            }
            gpuNote += String.format(java.util.Locale.US, "; shifts differ in %d of %d tiles, ratio diff max %.4f,"
                    + " black fix differs in %d, warm fix in %d frames", gpuPreShiftDiff, gpuPreTiles, gpuPreRatioDiff,
                    gpuPreBlackDiff, gpuPreWarmDiff);
            gpuNote += "]";
        } else if (gpuMode == 1 && gpuRan) {
            gpuNote += String.format(java.util.Locale.US, " [gpu: merge %d ms]", gpuMs);
        }
        if (gpuRan && GPU_TIMES) {
            gpuNote += String.format(java.util.Locale.US, " [gpu pre: upload %d, warm %d, black %d, green %d, ratio %d,"
                    + " align %d ms]", gtUp, gtWarm, gtBlack, gtGreen, gtRatio, gtAlign);
            // V0.210 dev04 (#68e): where the merge's time goes (per frame, summed) and when each frame was done
            gpuNote += String.format(java.util.Locale.US, " [gpu frame: waiting for frames %d, samples %d, bias %d,"
                    + " weights %d (mean read %d), long maps %d, accumulate %d; end: finish %d, read back %d ms;"
                    + " frames done at (s)%s]", gfWait, gfSmp, gfBias, gfRob, gfMean, gfLong, gfAcc, gfFin, gfRead, gfDone);
            gpuNote += " [reference prep (ms): " + rp + "]";
            if (gpu != null) gpuNote += " [#68n merge gpu programs (ms, all frames): " + gpu.kernelTimes() + "]";
        }
        gtUp = gtWarm = gtBlack = gtGreen = gtRatio = gtAlign = 0;
        gfWait = gfSmp = gfBias = gfRob = gfMean = gfLong = gfAcc = gfFin = gfRead = 0;
        gfDone.setLength(0);
        gpuAccCmp = null;
        gpuCnt = null;
        gpuPreShiftDiff = gpuPreTiles = gpuPreBlackDiff = gpuPreWarmDiff = 0;
        gpuPreRatioDiff = 0;
        lg.append(gpuNote);
        if (den > 0) lg.append(String.format(java.util.Locale.US, " [adaptive denoise %.0f%%]", 100.0 * den / acc.length));
        wsumOut[0] = wsum;
        log = String.format(java.util.Locale.US,
                "merge %d ms (read %d, align %d, weights %d, accumulate %d), weights%s, %d hot px%s",
                now() - t0, tRead, tAlign, tWeight, tAcc, lg, hot,
                (warmFixed > 0 ? ", " + warmFixed + " warm px fixed in the frames" : "") + blackLog);
        return acc;
    }

    // ------------------------------------------------------------------ develop

    // exposure fusion (Mertens et al. 2007; HDR+ finishing, Hasinoff et al. 2016)
    static final float SHOULDER = 0.80f;      // linear output: highlight compression above this
    static final boolean OLD_SHOULDER = Boolean.getBoolean("oldShoulder");   // bench test switch
    static final double FUSE_HI = 0.80;      // shortest synthetic exposure: the 99.5 % point here
    static final double FUSE_TARGET = Double.parseDouble(System.getProperty("fuseTarget", "0.18"));   // brightest synthetic exposure: the median here (mid-grey); bench switch #63 night noise test
    // output median (EV below white) = BRIGHT_A + BRIGHT_DR * contrast EV (99.5 % / median)
    //   + BRIGHT_DARK * max(0, 2 - log2 scene light level): fitted on Google night mode, test set
    //   2026-11-15 (6 scenes: lamp at night .. overcast outdoors .. dim corridor), within ~0.7 EV
    static final double BRIGHT_A = 0.586, BRIGHT_DR = 0.543, BRIGHT_DARK = 0.375, BRIGHT_LV = 2.0;
    static final int FUSE_MAX = 7;            // at most 7 synthetic exposures (~2 EV apart; was 4 before the shadow lift)
    // SHADOW LIFT (2026-11-17: the astro house was black although 4 x 16 s frames held it): the fusion's
    // brightest exposure goes beyond "median at mid-grey" until the dark end (DARK_P point) reaches
    // DARK_TARGET, at most DARK_MAX x - but only as far as the merged data is clean there: SNR of the dark
    // level from the camera's noise model and the merge weights (averaged frames -> more lift)
    static final double DARK_P = 0.10, DARK_TARGET = Double.parseDouble(System.getProperty("darkTarget", "0.05"));
    static final double DARK_MAX = Double.parseDouble(System.getProperty("darkMax", "64"));
    static final double DARK_SNR_LO = 3, DARK_SNR_HI = 12;
    double refNoiseS, refNoiseO;              // the reference frame's noise model (set by merge)
    float[] devWsum;                          // merge weights for the develop (shadow lift)
    static final float FUSE_SIGMA = 0.2f;     // well-exposedness weight width (gamma-encoded value)
    // finishing
    static final float CONTRAST = 0.35f;      // S-curve strength on the sRGB-encoded image
    static final float SATURATION = 1.15f;
    static final float FUSE_CHMAX = Float.parseFloat(System.getProperty("fuseMax", "1"));   // #63: 1 = brightest channel, 0 = luminance (before)
    static final float TONE_MAX = Float.parseFloat(System.getProperty("toneMax", "1"));   // 0 luminance (before 2026-11-19) .. 1 max channel
    static final float TONE_SIGMA = Float.parseFloat(System.getProperty("toneSigma", "3"));   // half-res px
    static final float TONE_RATIO_MAX = 6f;
    private float[] toneRatio;                    // develop: smoothed max channel / luminance (half res)
    private volatile Thread trThread;             // V0.210 dev13 (#68l)
    private volatile Object[] trBox;

    /** #68l: the tone ratio thread's result in toneRatio (waits for it). */
    private void joinToneRatio() {
        Thread t = trThread;
        if (t == null) return;
        long tw = now();
        try {
            t.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("tone ratio interrupted");
        }
        trThread = null;
        Object[] box = trBox;
        trBox = null;
        trWaitMs += now() - tw;
        if (box[1] != null) {
            Throwable e = (Throwable) box[1];
            if (e instanceof RuntimeException) throw (RuntimeException) e;
            if (e instanceof Error) throw (Error) e;
            throw new IllegalStateException(e);
        }
        toneRatio = (float[]) box[0];
    }

    private long trWaitMs;

    private static final float[] SRGB = new float[4097];

    static {
        for (int i = 0; i <= 4096; i++) {
            double l = i / 4096.0;
            SRGB[i] = (float) (l <= 0.0031308 ? 12.92 * l : 1.055 * Math.pow(l, 1 / 2.4) - 0.055);
        }
    }

    /** linear 0..1 -> sRGB-encoded 0..1 */
    private static float srgb(float l) {
        return SRGB[(int) (Math.min(1f, Math.max(0f, l)) * 4096)];
    }

    private float[] clipQ;                        // per Bayer quad: max raw level / white (dilated, blurred)
    private float[] lightTint;                    // astro light colour: r, g, b planes per quad (max 1), or null

    /**
     * Develops the merged Bayer data (modified in place) into an ARGB crop [cx, cy, cw, ch] of the
     * sensor image. wsum = merge weights (half res).
     */
    int[] develop(float[] m, float[] wsum, int cx, int cy, int cw, int ch) {
        long t0 = now();
        dvProf = new StringBuilder();
        dvLast = dvT0 = t0;
        earlyNote = "";
        earlySentPending = false;
        // V0.203 dev17: the early part is enough until the fusion is done (fuseGain waits for the rest)
        String w0 = toneLink != null && toneLink.receives() ? wall() : null;
        long m0 = w0 != null ? toneLink.masterNowNs() : Long.MIN_VALUE;
        shared = toneLink != null ? toneLink.awaitEarly() : null;
        long tWait = now() - t0;
        if (w0 != null) earlyNote = ", #68i master's early rendering: waited from " + w0 + " to " + wall()
                + (shared != null ? "" : " (not received)") + "; master clock (s): waited " + mt(m0) + " .. "
                + mt(toneLink.masterNowNs()) + ", arrived " + mt(toneLink.earlyNetNs());
        dvLap("wait master");
        tWaitLate = 0;
        lateMissing = false;
        if (shared != null) {
            // the master's white balance is shared for the REFERENCE camera (its gains x its
            // calibration); this unit's sensor differs slightly (white card test 2026-11-16: two
            // Pixel 7a 0.8 % in red, 1.8 % in blue apart) - divided by its own calibration
            float[] w = new float[4];
            for (int i = 0; i < 4; i++) w[i] = shared.wb[i] / calOfWb(i);
            setWb(w);
            System.arraycopy(shared.ccm, 0, ccm, 0, 9);
        }
        int pr = 0, pb = 0, pg1 = -1, pg2 = -1;
        for (int i = 0; i < 4; i++) {
            if (color[i] == 0) pr = i;
            else if (color[i] == 2) pb = i;
            else if (pg1 < 0) pg1 = i;
            else pg2 = i;
        }
        final int fr = pr, fb = pb, fg1 = pg1, fg2 = pg2;
        // V0.210 dev10 (#68i-e): the fusion statistics (+ the master's early rendering) straight from the merged data:
        // the luminance of every 7th half-res pixel with the same per-pixel code as steps 2 + 3 (levelOf, lumOf) -
        // the same values, ~0.3 s sooner (the camera phones wait less). Astro / bench "flatten": after step 3 as before.
        boolean early = !astro && System.getProperty("flatten") == null && !Boolean.getBoolean("lateStats");
        if (early) {
            devWsum = wsum;
            fsReady = false;
            fusionStats(lum7Raw(m, fr, fb, fg1, fg2), W2 * H2);
            dvLap("fusion stats (early)");
        }
        // ---- 1. near-clipped quads (any channel >= 80 % of white): rendered neutral white later
        // (a clipped green next to an unclipped red gives pink edges otherwise)
        float[] cq = new float[W2 * H2];
        IntStream.range(0, H2).parallel().forEach(qy -> {
            for (int qx = 0; qx < W2; qx++) {
                float mx = 0;
                for (int d = 0; d < 4; d++) {
                    int i = (2 * qy + d / 2) * W + 2 * qx + d % 2;
                    mx = Math.max(mx, (m[i] - black[d]) / (white - black[d]));
                }
                cq[qy * W2 + qx] = mx;
            }
        });
        float[] cd = new float[W2 * H2];
        IntStream.range(0, H2).parallel().forEach(qy -> {
            for (int qx = 0; qx < W2; qx++) {
                float mx = 0;
                for (int dy = -1; dy <= 1; dy++) {
                    int yy = Math.min(H2 - 1, Math.max(0, qy + dy));
                    for (int dx = -1; dx <= 1; dx++) mx = Math.max(mx, cq[yy * W2 + Math.min(W2 - 1, Math.max(0, qx + dx))]);
                }
                cd[qy * W2 + qx] = mx;
            }
        });
        clipQ = gauss(cd, W2, H2, 2f);
        // V0.205 dev05: astro light colour - clipped cores coloured from their glow (bench 2026-12-12)
        lightTint = null;
        String lightNote = astro && lightColour > 0 ? lightRecon(m, cd) : "";
        dvLap("clip map");
        // ---- 2. black / white level, white balance (soft knee where the first channel clips),
        // lens shading
        IntStream.range(0, H).parallel().forEach(y -> {
            float[] sr = shadingAt(shading, y);
            for (int x = 0; x < W; x++) m[y * W + x] = levelOf(m[y * W + x], (y % 2) * 2 + x % 2, x, sr);
        });
        if (System.getProperty("flatten") != null) {      // bench only: a synthetic low-contrast (foggy) scene
            float c = Float.parseFloat(System.getProperty("flatten"));
            int nsm = m.length / 13;
            float[] sm = new float[nsm];
            for (int i = 0; i < nsm; i++) sm[i] = m[i * 13];
            Arrays.sort(sm);
            final float mm = Math.max(1e-4f, sm[nsm / 2]);
            IntStream.range(0, m.length).parallel().forEach(i -> m[i] = mm * (float) Math.pow(Math.max(1e-6f, m[i]) / mm, c));
        }
        dvLap("levels");
        // ---- 3. half-resolution luminance (linear sRGB) for the tone mapping
        float[] lum = new float[W2 * H2];
        IntStream.range(0, H2).parallel().forEach(qy -> {
            for (int qx = 0; qx < W2; qx++) {
                int o = 2 * qy * W + 2 * qx;
                float r = m[o + (fr / 2) * W + fr % 2], b = m[o + (fb / 2) * W + fb % 2];
                float g = (m[o + (fg1 / 2) * W + fg1 % 2] + m[o + (fg2 / 2) * W + fg2 % 2]) / 2;
                lum[qy * W2 + qx] = lumOf(r, g, b);
            }
        });
        // colour ratio for the brightness curve (item 24, 2026-11-19): brightest channel / luminance of
        // the SMOOTHED half-res colour - a saturated colour is not darkened like a shadow, while noise
        // (averaged out here) does not lift dark parts (the per-pixel max channel: +50 % noise, #84)
        dvLap("luminance");
        if (!early) {
            devWsum = wsum;
            fsReady = false;
            fusionStats(lum7(lum), lum.length);       // V0.210 dev07 (#68i-a): early rendering sent from here
            dvLap("fusion stats");
        }
        // V0.210 dev13 (#68l): the tone ratio on its own thread (first needed at the mid anchor, then the render):
        // in parallel with the GPU fusion steps; the same values
        toneRatio = null;
        trThread = null;
        if (TONE_MAX > 0) {
            final float[] mm = m;
            final Object[] box = new Object[2];        // this develop's result / error (a stale thread can not mix in)
            trBox = box;
            trThread = new Thread(() -> {
                try {
                    box[0] = toneRatioOf(mm, fr, fb, fg1, fg2);
                } catch (Throwable e) {
                    box[1] = e;
                }
            }, "tone-ratio");
            trThread.start();
        }
        dvLap("tone ratio started");
        long t1 = now();
        // ---- 4. exposure fusion -> gain per half-res pixel, then one global factor: the median
        // where Google puts it (darker for night scenes and for very high contrast)
        devWsum = wsum;
        // V0.208 dev05 (user 2026-12-13: "noisy objects should not be kept in 3D", SNR 2..5 approved on #154):
        // HDR+ only - not Astro (faint stars are low-SNR by nature)
        fuseGpuStart(lum, wsum);                      // V0.210 dev02 (#68): the fusion maps on the GPU
        dvLap(fz != null ? "| gpu upload" : "| cpu fusion");
        crushSnr = CRUSH_HI > 0 && CRUSH_CH && refNoiseS > 0 && wsum != null && lightRule() && !astro
                ? channelSnr(m, wsum, fr, fb, fg1, fg2) : null;
        dvLap("snr");
        final float[] gmap = fuseGain(lum, W2, H2);
        dvLap("mid anchor");
        fuseLog += lightNote;
        if (GAIN_SMOOTH > 0) smoothGain(gmap, lum, W2, H2);
        dvLap("smooth gain");
        {
            int ns = (lum.length + 6) / 7;
            float[] s = new float[ns], f = new float[ns];
            for (int i = 0, j = 0; j < ns; i += 7, j++) {
                s[j] = lum[i];
                f[j] = lum[i] * gmap[i];
            }
            Arrays.sort(s);
            Arrays.sort(f);
            double med = Math.max(1e-6, s[ns / 2]), hi = Math.min(1.0, Math.max(1e-4, s[(int) (ns * 0.995)]));
            double dr = Math.max(0, Math.log(hi / med) / Math.log(2));
            // a bare bulb in the picture (its 99.5 % point) must not darken the whole room: the
            // contrast counts at most DR_MAX (bulb scene 2026-11-17: 11.2 EV -> the room at -7.1 EV)
            double drUsed = Boolean.getBoolean("oldDr") ? dr : Math.min(dr, DR_MAX);
            double lv = Math.log(med * sceneScale) / Math.log(2);
            double ev = BRIGHT_A + BRIGHT_DR * drUsed + BRIGHT_DARK * Math.max(0, BRIGHT_LV - lv);
            if (brightness == BRIGHT_BRIGHT) ev = Math.min(ev, BRIGHT_MIN_EV);
            if (brightness == BRIGHT_NATURAL) ev = Math.min(ev, NATURAL_MIN_EV);
            // astro (tripod series of long frames): the night-look rule above was fitted to Google's
            // handheld night photos and put a moonless valley at -8 EV (almost black); balcony test
            // 2026-11-16: -5 EV looks like a natural night photo, "bright" -3 EV almost like dusk
            if (astro) ev = brightness == BRIGHT_BRIGHT ? BRIGHT_MIN_EV : ASTRO_EV;
            if (!Double.isNaN(medianEv)) ev = -medianEv;   // fixed median brightness (EV below white)
            double target = Math.pow(2, -ev), fmed = Math.min(0.9, Math.max(1e-6, f[ns / 2]));
            // brightness curve y = x * k^(1 - sqrt(x)): factor k for the dark and middle tones, 1 at
            // white (highlights stay where the fusion put them); k so that the median hits the target
            bright = (float) Math.pow(target / fmed, 1 / (1 - Math.sqrt(fmed)));
            if (lightRule()) {
                // #63 light rule: no night darkening, the light decides; night step 1: darker towards the scene-light
                // target when even the unlifted fusion is brighter than it (k <= 1: highlights stay)
                bright = !Double.isNaN(nightTarget) && NIGHT_DARK ? (float) Math.min(1,
                        Math.pow(nightTarget / fmed, 1 / (1 - Math.sqrt(fmed)))) : 1f;
            }
            fuseLog += String.format(java.util.Locale.US, ", contrast %.1f EV, light %.1f, median -> %.1f EV (k %.2f)",
                    dr, lv, -ev, bright) + fuseDarkLog + nightLog + clampLog;
        }
        if (shared != null) {
            bright = shared.bright;
            fuseLog += String.format(java.util.Locale.US, ", SHARED rendering from the master (waited %d + %d ms, k %.2f)",
                    tWait, tWaitLate, bright);
        } else if (lateMissing) {
            fuseLog += String.format(java.util.Locale.US, ", master's brightness not received (waited %d + %d ms): own", tWait, tWaitLate);
        } else if (toneLink != null && toneLink.receives()) {
            // V0.205 dev05a: a camera that waited in vain said "rendering published" (#120, weak Wi-Fi)
            fuseLog += String.format(java.util.Locale.US, ", master's rendering not received (waited %d ms): own", tWait);
        } else if (toneLink != null) {
            Tone t = new Tone();
            if (!Boolean.getBoolean("noShadow")) {
                shMedOwn = median(blockLevels(lum, gmap, (float) (Math.log(bright) / Math.log(2))));
                t.shMed = shMedOwn;
            }
            for (int i = 0; i < 4; i++) t.wb[i] = wbOwn[i] * calOfWb(i);    // for the reference camera
            System.arraycopy(ccm, 0, t.ccm, 0, 9);
            t.g0 = fuseG0;
            t.step = fuseStep;
            t.ne = fuseNe;
            t.bright = bright;
            t.midT = midT;
            t.midA = midA;
            t.midS = midS;
            toneLink.publish(t);
            fuseLog += ", rendering published";
        }
        dvLap("brightness + tone");
        // V0.210 dev11 (#68i-f): the noise map after the rendering is published (the Tone does not use it) - the
        // camera phones wait less for the master's full rendering
        noise8 = NOISE_DN && refNoiseS > 0 && (lightRule() || astro) ? noiseMap(lum, gmap, W2, H2) : null;
        dvLap("noise map");
        fuseGpuEnd();
        dvLap("gpu close");
        final float lk = (float) (Math.log(bright) / Math.log(2));
        float shMedUse = shared != null && !Float.isNaN(shared.shMed) ? shared.shMed : shMedOwn;   // dev05
        if (shared != null && !Float.isNaN(shared.shMed)) fuseLog += ", shadow level SHARED";
        final float[] lift = Boolean.getBoolean("noShadow") || midT >= 1 ? null : shadowLift(lum, gmap, wsum, lk, shMedUse);
        if (lift != null && midT > 0) {                   // mid anchor blend: the shadow lift fades out
            final float keep = 1 - midT;
            for (int i = 0; i < lift.length; i++) lift[i] = (float) Math.pow(lift[i], keep);
        }
        shMedOwn = Float.NaN;
        final int lw4 = (W2 + 3) / 4, lh4 = (H2 + 3) / 4;
        dvLap("shadow lift");
        if (earlySentPending) earlyNote += mt(toneLink.earlyNetNs());     // V0.210 dev07 (#68i-b): sent by now
        earlySentPending = false;
        fuseLog += " [develop steps (ms): " + dvProf + "]" + earlyNote;    // V0.210 dev06 (#68d, #68i)
        dvProf = null;
        earlyNote = "";
        joinToneRatio();                              // V0.210 dev13 (#68l): before the render (if the mid anchor did not)
        fuseLog += String.format(java.util.Locale.US, " [#68l tone ratio: waited %d ms]", trWaitMs);
        trWaitMs = 0;
        long t2 = now();
        // ---- 5. full resolution: demosaic, colour, gain, sRGB + S-curve
        // GPU (item 21): step 5 + chroma denoise + local contrast + sharpening there (On); Check: the
        // CPU's result is used, the GPU's compared
        if (gpu != null) {
            try {
                gpu.makeCurrent();                         // (merged on another thread: during the capture)
            } catch (Throwable e) {
                fuseLog += ", gpu context: " + e;
                closeGpu();
            }
        }
        int pcR = Integer.getInteger("pointColour", astro ? 6 : 0);
        // item 34: Night photos (people) - local contrast off, sharpening at most Low (user test #151)
        int clLev = nightLook ? 0 : Math.max(0, Math.min(CLARITY_AMOUNTS.length - 1, clarityLevel));
        float clarity = System.getProperty("clarity") != null ? Float.parseFloat(System.getProperty("clarity"))
                : CLARITY_AMOUNTS[clLev];
        int sl = Math.max(0, Math.min(SHARP_AMOUNTS.length - 1, nightLook ? Math.min(1, sharpLevel) : sharpLevel));
        boolean sharpOn = SHARP_AMOUNTS[sl] > 0 && !Boolean.getBoolean("noSharpen")
                && !(astro && Boolean.getBoolean("noAstroSharpen"));   // dev19: astro gets the adaptive lens sharpening
        boolean lcOn = clarity > 0 && !astro;
        // the GPU finishes the image unless a CPU-only step comes in between (astro colour fix, bench modes)
        boolean gpuFinish = !(pcR > 0 && wsum != null) && !Boolean.getBoolean("clarityFull")
                && System.getProperty("clarityMode") == null && !Boolean.getBoolean("motionDenoise");
        int[] gOut = null;
        long tGpu = 0;
        String gpuDevNote = "";
        if (gpu != null) {
            long tg = now();
            try {
                gOut = gpuDevelop(m, gmap, lift, lw4, lh4, lk, cx, cy, cw, ch, gpuFinish,
                        lcOn ? clarity : 0, sharpOn && !LENS_SHARP ? SHARP_AMOUNTS[sl] : 0, gpuMode == 1);
                tGpu = now() - tg;
            } catch (Throwable e) {
                gpuDevNote = ", gpu develop failed: " + e;
                gOut = null;
                closeGpu();
            }
        }
        if (gOut != null && gpuMode == 1) {
            long t3g = now();
            if (!gpuFinish) {
                finishCpu(gOut, cw, ch, wsum, cx, cy, pcR, clarity, clLev, lcOn, sharpOn, sl, true);
                if (Boolean.getBoolean("motionDenoise")) motionDenoise(gOut, cw, ch, wsum, cx, cy);
            } else {
                fuseLog += finishNote(clarity, clLev, sharpOn, sl);
                if (sharpOn && LENS_SHARP) {
                    lensDo = true;
                    lensNl = noiseN8(cx, cy);
                    lensAmt = SHARP_AMOUNTS[sl] / SHARP_AMOUNTS[SHARP_DEFAULT];
                }
            }
            String renderProf = rdProf == null ? "" : rdProf.toString();
            rdProf = new StringBuilder();
            rdLast = now();
            blackWaitMs = 0;
            fuseLog += levels(gOut);              // V0.203 dev04 black point + dev07 white point (CPU, 8-bit LUT)
            rdLap("levels");
            if (blackWaitMs > 0) rdProf.append(String.format(java.util.Locale.US, " (of which waited for the master's black %d)", blackWaitMs));
            fuseLog += undistort(gOut, cx, cy, cw, ch);   // V0.204 dev03: lens distortion (before the sharpening)
            rdLap("undistort");
            if (lensDo) {                         // #63 lens sharpening after the levels: GPU, else the CPU
                long tl = now();
                if (astro) fuseLog += lensSharpen(gOut, cw, ch, lensAmt, lensNl, true);   // dev19: the astro guards are CPU only
                else try {
                    gpu.lensSharpen(gOut, LS_K * lensAmt);
                    fuseLog += String.format(java.util.Locale.US, ", LENS SHARPEN k %.2f (gpu %d ms)", LS_K * lensAmt, now() - tl);
                } catch (Throwable e) {
                    fuseLog += ", gpu lens sharpen failed: " + e + " - cpu" + lensSharpen(gOut, cw, ch, lensAmt, lensNl);
                }
                lensDo = false;
                lensNl = null;
                rdLap("lens sharpen");
                String lt = gpu != null ? gpu.lensTimes() : "";
                if (!lt.isEmpty()) rdProf.append(" (").append(lt).append(')');
            }
            String kd = gpu != null ? gpu.kernelTimes() : "";   // V0.210 dev14 (#68n)
            closeGpu();
            if (rdProf != null) {
                long t = now();
                rdProf.append(", gpu close ").append(t - rdLast);
                fuseLog += " [#68k gpu render (ms): " + renderProf + "] [#68k cpu finish (ms): " + rdProf + "]"
                        + (kd.isEmpty() ? "" : " [#68n develop gpu programs (ms): " + kd + "]");
                rdProf = null;
            }
            long t5g = now();
            log += String.format(java.util.Locale.US, ", develop %d ms (prepare %d, fusion %d, gpu %d, cpu finish %d)%s",
                    t5g - t0, t1 - t0, t2 - t1, tGpu, t5g - t3g, fuseLog + gpuDevNote);
            return gOut;
        }
        final float[] lt = lightTint;
        int[] out = new int[cw * ch];
        IntStream.range(0, ch).parallel().forEach(oy -> {
            int y = cy + oy;
            float[] rgb = new float[3];
            float[] srow = shadingAt(shading, y);
            for (int ox = 0; ox < cw; ox++) {
                int x = cx + ox;
                demosaic(m, y, x, rgb);
                float r = Math.max(0, ccm[0] * rgb[0] + ccm[1] * rgb[1] + ccm[2] * rgb[2]);
                float g = Math.max(0, ccm[3] * rgb[0] + ccm[4] * rgb[1] + ccm[5] * rgb[2]);
                float b = Math.max(0, ccm[6] * rgb[0] + ccm[7] * rgb[1] + ccm[8] * rgb[2]);
                float cl = clipQ[Math.min(H2 - 1, y / 2) * W2 + Math.min(W2 - 1, x / 2)];
                if (cl > DEFRINGE_FROM) {
                    // purple / magenta fringe next to very bright areas (lens + demosaic at a hard
                    // edge, e.g. a lamp shade's lip): magenta (green below red and blue) removed
                    float mag = Math.min(r, b) - g;
                    if (mag > 0) {
                        float s2 = Math.min(1f, (cl - DEFRINGE_FROM) / 0.25f);
                        r -= mag * s2;
                        b -= mag * s2;
                    }
                }
                if (cl > CLIP_DESAT) {                    // near clipping: towards neutral white
                    float s = Math.min(1f, (cl - CLIP_DESAT) / (0.95f - CLIP_DESAT)), mxc = Math.max(r, Math.max(g, b));
                    s = s * s * (3 - 2 * s);
                    float tr = 1, tg = 1, tb = 1;       // V0.205 dev05: astro light colour (tint), else white
                    if (lt != null) {
                        float fx = (x + 0.5f) / 2 - 0.5f, fy = (y + 0.5f) / 2 - 0.5f;
                        tr = bilinearAt(lt, 0, W2, H2, fx, fy);
                        tg = bilinearAt(lt, W2 * H2, W2, H2, fx, fy);
                        tb = bilinearAt(lt, 2 * W2 * H2, W2, H2, fx, fy);
                    }
                    r += (mxc * tr - r) * s;
                    g += (mxc * tg - g) * s;
                    b += (mxc * tb - b) * s;
                }
                float gn = bilinear(gmap, W2, H2, (x + 0.5f) / 2 - 0.5f, (y + 0.5f) / 2 - 0.5f);
                // the curve's input: luminance mixed with the brightest channel (TONE_MAX) - with luminance
                // alone a saturated colour (red: 21 % of the luminance) was darkened like a shadow
                // (SanDisk red dark, the preview light red; user 2026-11-19)
                float trv = toneRatio == null ? 1f : bilinear(toneRatio, W2, H2, (x + 0.5f) / 2 - 0.5f, (y + 0.5f) / 2 - 0.5f);
                float l = (0.2126f * r + 0.7152f * g + 0.0722f * b) * (1 + TONE_MAX * (trv - 1)) * gn;
                gn *= fastExp2(lk * (1 - (float) Math.sqrt(Math.min(1f, Math.max(0f, l)))));
                if (lift != null) gn *= bilinear(lift, lw4, lh4, ((x + 0.5f) / 2 - 0.5f) / 4f - 0.375f, ((y + 0.5f) / 2 - 0.5f) / 4f - 0.375f);
                r *= gn;
                g *= gn;
                b *= gn;
                l = 0.2126f * r + 0.7152f * g + 0.0722f * b;
                r = Math.max(0, l + (r - l) * SATURATION);
                g = Math.max(0, l + (g - l) * SATURATION);
                b = Math.max(0, l + (b - l) * SATURATION);
                float mx = Math.max(r, Math.max(g, b));
                if (mx > SHOULDER && OLD_SHOULDER) {      // bench comparison only
                    float k = (float) (0.8 + 0.2 * Math.tanh((mx - 0.8) / 0.2)) / mx;
                    r *= k;
                    g *= k;
                    b *= k;
                } else if (mx > SHOULDER) {
                    // highlight shoulder, keeps the hue: extended Reinhard with the white point at
                    // the SENSOR's clip level of this pixel (gain x WB clip x lens shading), so
                    // only really clipped raw reaches 255 - a fixed shoulder made unclipped
                    // highlights white whenever the image was scaled up (dark main frame)
                    float wp = gn * minGain * (srow != null ? shadeGain(srow, fg1, x) : 1f);
                    float t = (mx - SHOULDER) / (1 - SHOULDER), tw = (wp - SHOULDER) / (1 - SHOULDER);
                    float yv = tw > 1 ? t * (1 + t / (tw * tw)) / (1 + t) : t;
                    float k = (SHOULDER + (1 - SHOULDER) * yv) / mx;
                    r *= k;
                    g *= k;
                    b *= k;
                }
                float mx2 = Math.max(r, Math.max(g, b));
                if (mx2 > 1f && !OLD_SHOULDER) {
                    // out of range although the sensor did not clip (a saturated colour - warm
                    // light on orange wood): keep the luminance, desaturate just enough that the
                    // largest channel is 1 (gamut compression, as camera ISPs do) instead of
                    // cutting that channel flat
                    float lu = 0.2126f * r + 0.7152f * g + 0.0722f * b;
                    if (lu >= 1f) {
                        r = g = b = 1f;
                    } else {
                        float sd = (1f - lu) / (mx2 - lu);
                        r = lu + (r - lu) * sd;
                        g = lu + (g - lu) * sd;
                        b = lu + (b - lu) * sd;
                    }
                }
                out[oy * cw + ox] = 0xFF000000 | curve(srgb(r)) << 16 | curve(srgb(g)) << 8 | curve(srgb(b));
            }
        });
        long t3 = now();
        finishCpu(out, cw, ch, wsum, cx, cy, pcR, clarity, clLev, lcOn, sharpOn, sl, false);
        long t4 = now();
        if (gOut != null && gpu != null && gpuFinish) {          // check mode: the GPU's image
            try {
                double[] c = gpu.comparePixels(out);
                gpuDevNote = String.format(java.util.Locale.US,
                        ", gpu develop check: gpu %d ms; diff max %.0f levels, mean %.4f, %d of %d px > 1 level",
                        tGpu, c[0], c[1] / Math.max(1, c[3]), (long) c[2], (long) c[3]);
                if (c.length >= 8) gpuDevNote += String.format(java.util.Locale.US,
                        " (max at x %d y %d: cpu #%06X gpu #%06X)", (int) c[4], (int) c[5], (int) c[6], (int) c[7]);
                if (c[0] > 8 && c.length >= 8) {     // dev17b diagnostic: crops at the worst pixel + where (small)
                    int[] gp = new int[cw * ch];
                    gpu.readPixels(gp);
                    int bw = (cw + 3) / 4, bh = (ch + 3) / 4;
                    int[] dm = new int[bw * bh];
                    for (int y = 0; y < ch; y++)
                        for (int x = 0; x < cw; x++) {
                            int a = out[y * cw + x], b = gp[y * cw + x];
                            int d = Math.max(Math.abs(((a >> 16) & 255) - ((b >> 16) & 255)), Math.max(
                                    Math.abs(((a >> 8) & 255) - ((b >> 8) & 255)), Math.abs((a & 255) - (b & 255))));
                            int k = (y / 4) * bw + x / 4;
                            if (d > dm[k]) dm[k] = d;
                        }
                    for (int k = 0; k < dm.length; k++) {
                        int v = Math.min(255, dm[k] * 8);
                        dm[k] = 0xFF000000 | v << 16 | v << 8 | v;
                    }
                    int cs = Math.min(768, Math.min(cw, ch));
                    int x0 = Math.max(0, Math.min(cw - cs, (int) c[4] - cs / 2)), y0 = Math.max(0, Math.min(ch - cs, (int) c[5] - cs / 2));
                    checkCpuPx = new int[cs * cs];
                    checkGpuPx = new int[cs * cs];
                    for (int y = 0; y < cs; y++) {
                        System.arraycopy(out, (y0 + y) * cw + x0, checkCpuPx, y * cs, cs);
                        System.arraycopy(gp, (y0 + y) * cw + x0, checkGpuPx, y * cs, cs);
                    }
                    checkW = checkH = cs;
                    checkMap = dm;
                    checkMapW = bw;
                    checkMapH = bh;
                    gpuDevNote += String.format(java.util.Locale.US, " (crops from x %d y %d, %d px)", x0, y0, cs);
                }
            } catch (Throwable e) {
                gpuDevNote = ", gpu develop compare failed: " + e;
            }
        }
        fuseLog += gpuDevNote;
        // the old "motion denoise" (3x3 median wherever < 3 frames were merged) is off: with the
        // exposure-bracketed burst most bright areas come from the reference alone, so it
        // softened text and fine detail everywhere (test 2026-11-15, paper on the shelf)
        if (Boolean.getBoolean("motionDenoise")) motionDenoise(out, cw, ch, wsum, cx, cy);   // bench switch
        fuseLog += levels(out);                   // V0.203 dev04 black point (outdoor #29-35) + dev07 white point
        fuseLog += undistort(out, cx, cy, cw, ch);    // V0.204 dev03: lens distortion (before the sharpening)
        if (lensDo) {
            int[] gIn = gpu != null && gpuMode == 2 && !astro ? out.clone() : null;   // check: the GPU on the same input (not astro: no GPU twin)
            fuseLog += lensSharpen(out, cw, ch, lensAmt, lensNl, astro);
            if (gIn != null) {
                try {
                    long tl = now();
                    gpu.lensSharpen(gIn, LS_K * lensAmt);
                    long tg = now() - tl;
                    int mx = 0;
                    long bad = 0;
                    for (int i = 0; i < out.length; i++) {
                        int a = out[i], b = gIn[i];
                        int d = Math.max(Math.abs(((a >> 16) & 255) - ((b >> 16) & 255)), Math.max(
                                Math.abs(((a >> 8) & 255) - ((b >> 8) & 255)), Math.abs((a & 255) - (b & 255))));
                        if (d > mx) mx = d;
                        if (d > 1) bad++;
                    }
                    fuseLog += String.format(java.util.Locale.US, ", gpu lens check: %d ms, diff max %d, %d of %d px > 1",
                            tg, mx, bad, out.length);
                } catch (Throwable e) {
                    fuseLog += ", gpu lens check failed: " + e;
                }
            }
            lensDo = false;
            lensNl = null;
        }
        closeGpu();
        long t5 = now();
        log += String.format(java.util.Locale.US, ", develop %d ms (prepare %d, fusion %d, pixels %d, chroma %d,"
                + " motion %d)%s", t5 - t0, t1 - t0, t2 - t1, t3 - t2, t4 - t3, t5 - t4, fuseLog);
        return out;
    }

    /** The noise map (#63 step 2) at output pixels of the crop at (cx, cy), or null. */
    private N8 noiseN8(int cx, int cy) {
        final float[] n8 = noise8;
        final int nx0 = cx, ny0 = cy;
        return n8 == null ? null : (x, y) -> bilinear(n8, W2, H2, (x + nx0 + 0.5f) / 2 - 0.5f, (y + ny0 + 0.5f) / 2 - 0.5f);
    }

    /** The finishing steps after step 5 on the CPU (chroma unless done on the GPU, astro colour, local contrast, sharpening). */
    private void finishCpu(int[] out, int cw, int ch, float[] wsum, int cx, int cy, int pcR, float clarity, int cl,
                           boolean lcOn, boolean sharpOn, int sl, boolean chromaDone) {
        N8 nl = noiseN8(cx, cy);
        if (!chromaDone) {
            if (nl != null) noiseDenoise(out, cw, ch, nl);
            else chromaDenoise(out, cw, ch);
        }
        // ASTRO: false colour of tiny lights + glows removed (item 7, option B, 2026-11-17: colour averaged
        // over r = 6 quads over the bright parts, saturation 0.8); bench: -DpointColour=r, -DpcBrightLo/Hi, -DpcSat
        if (pcR > 0 && wsum != null) {
            float lo = System.getProperty("pcBrightLo") != null ? PC_BRIGHT_LO : (astro ? 30f : 0f);
            float hi = System.getProperty("pcBrightHi") != null ? PC_BRIGHT_HI : (astro ? 90f : 120f);
            float sat = System.getProperty("pcSat") != null ? PC_SAT : (astro ? 0.8f : 1f);
            pointColour(out, cw, ch, wsum, cx, cy, pcR, lo, hi, sat);
        }
        // local contrast not in ASTRO (sky glow); the sharpening there is the adaptive lens sharpening (dev19) -
        // the plain one turned lamp glows into black dots / rings (2026-11-17, 2026-12-12)
        // LOCAL CONTRAST before the fine sharpening (bench: -Dclarity=amount overrides the level)
        if (lcOn) localContrast(out, cw, ch, clarity);
        if (sharpOn) {
            if (LENS_SHARP) {                     // after the levels (its extremes moved the black point)
                lensDo = true;
                lensNl = nl;
                lensAmt = SHARP_AMOUNTS[sl] / SHARP_AMOUNTS[SHARP_DEFAULT];
            }
            else sharpen(out, cw, ch, SHARP_AMOUNTS[sl], nl);
        }
        fuseLog += finishNote(clarity, cl, sharpOn, sl) + noiseLog;
    }

    private String finishNote(float clarity, int cl, boolean sharpOn, int sl) {
        return ", local contrast " + (astro ? "off (astro)" : clarity > 0 ? CLARITY_NAMES[cl] : "Off")
                + ", sharpening " + (sharpOn ? SHARP_NAMES[sl] : astro ? "off (astro)" : "Off");
    }

    /**
     * develop() step 5 + finishing on the GPU. use = the result is used (On): read back; else
     * (Check) only compared with the CPU's image later (gpuCmpPx, after the CPU has finished).
     */
    // V0.210 dev13 (#68k): GPU render steps (each synced when GPU_TIMES) + the CPU finish, ms since the previous mark
    private StringBuilder rdProf;
    private long rdLast, blackWaitMs;

    private void rdLap(String what) {
        if (rdProf == null) return;
        if (GPU_TIMES && gpu != null) gpu.sync();
        long t = now();
        rdProf.append(rdProf.length() == 0 ? "" : ", ").append(what).append(' ').append(t - rdLast);
        rdLast = t;
    }

    private int[] gpuDevelop(float[] m, float[] gmap, float[] lift, int lw4, int lh4, float lk, int cx, int cy,
                             int cw, int ch, boolean finish, float clarity, float sharpAmt, boolean use) {
        int[] ds = bayerOrder();
        rdProf = new StringBuilder();
        rdLast = now();
        gpu.beginDevelop(cw, ch);
        rdLap("begin");
        gpu.lightTint(lightTint);
        gpu.render(m, clipQ, gmap, lift, toneRatio, lw4, lh4, shading, shading != null ? shadeChannel(ds[1]) : 0, ccm,
                minGain, lk, cx, cy, color);
        rdLap("render (upload + gpu)");
        gpu.noise(noise8, cx, cy);
        rdLap("noise");
        gpu.chroma();
        rdLap("chroma");
        if (finish) {
            if (clarity > 0) {
                float rRel = Float.parseFloat(System.getProperty("clarityR", "24"));
                float eps = Float.parseFloat(System.getProperty("clarityEps", "12"));
                float clMax = Float.parseFloat(System.getProperty("clarityMax", "30"));
                gpu.localContrast(clarity, Math.max(1, Math.round(rRel * Math.max(cw, ch) / 4000f / 4)), eps, clMax);
                rdLap("local contrast");
            }
            if (sharpAmt > 0) {
                gpu.sharpen(sharpAmt);
                rdLap("sharpen");
            }
        }
        if (!use) return new int[0];              // check: compared after the CPU (comparePixels)
        int[] out = new int[cw * ch];
        gpu.readPixels(out);
        rdLap("read back");
        return out;
    }

    // BLACK POINT (V0.203 dev04, 2026-12-10; not in astro; each phone its own (stereo: TODO share), outdoor #29-35: darkest 0.1 % at 20-33 of 255 - no black):
    // the luma level of the darkest BLACK_PCT % goes to BLACK_TO, by a toe that fades out towards white
    // (v' = v - d (1 - v/255)^BLACK_POW: mid-tones nearly unchanged, white unchanged), all channels the same
    static final double BLACK_PCT = Double.parseDouble(System.getProperty("blackPct", "0.1"));
    static final double BLACK_TO = Double.parseDouble(System.getProperty("blackTo", "4"));
    static final double BLACK_POW = Double.parseDouble(System.getProperty("blackPow", "4"));
    static final double BLACK_MAX = Double.parseDouble(System.getProperty("blackMax", "60"));  // larger: leave

    // #63 LIGHT RULE (user 2026-12-10, V0.203 dev07: HDR+ default; not with "night look" or astro; bench
    // -DlightRule=false = the old night rule): see fuseGain. White point = Levels: the brightest LIGHT_PCT % of
    // the brightest channel -> WHITE_TO when the collected light was enough (lightOk), the whole image scaled
    static final boolean LIGHT_RULE = Boolean.parseBoolean(System.getProperty("lightRule", "true"));
    static final double LIGHT_PCT = Double.parseDouble(System.getProperty("lightPct", "0.1"));
    static final double LIGHT_WHITE = Double.parseDouble(System.getProperty("lightWhite", "0.95"));
    static final int WHITE_TO = 250;
    private boolean lightOk;
    static final double MID_S = Double.parseDouble(System.getProperty("midS", "2.5"));   // see fuseGain; bench 0 = off
    static final double MID_TO = Double.parseDouble(System.getProperty("midTo", "118"));
    static final double MID_BAND = Double.parseDouble(System.getProperty("midBand", "1.5"));   // stops of blend
    private float midT, midA = 1, midS = 1;           // mid anchor weight (0 = off), median output level, exponent

    private static double log2d(double v) {
        return Math.log(v) / Math.log(2);
    }

    /** Linear level that the output curve (sRGB + S-curve) puts at this 8-bit value. */
    private static double linFor(double v8) {
        double lo = 0, hi = 1;
        for (int i = 0; i < 40; i++) {
            double mid = (lo + hi) / 2;
            double sv = mid <= 0.0031308 ? 12.92 * mid : 1.055 * Math.pow(mid, 1 / 2.4) - 0.055;
            double c = (sv + CONTRAST * (sv * sv * (3 - 2 * sv) - sv)) * 255;
            if (c < v8) lo = mid;
            else hi = mid;
        }
        return Math.max(1e-6, (lo + hi) / 2);
    }

    boolean lightRule() {
        return LIGHT_RULE && plusMode && brightness != BRIGHT_NIGHT && !astro;
    }

    /** 8-bit level of the brightest LIGHT_PCT % of the brightest channel. */
    private static int whiteLevel(int[] px) {
        long[] hist = new long[256];
        for (int c : px) hist[Math.max((c >> 16) & 255, Math.max((c >> 8) & 255, c & 255))]++;
        long lim = Math.round(px.length * LIGHT_PCT / 100), acc = 0;
        int w = 255;
        while (w > 0 && (acc += hist[w]) < lim) w--;
        return w;
    }

    /**
     * V0.203 dev07: white point (light rule) + black point in ONE 8-bit LUT, the levels shared in stereo (the
     * master publishes black | white << 8 | lightOk << 16 after its develop, the cameras wait for it; dev05:
     * black only). White: v * WHITE_TO / w when the light was enough and w < WHITE_TO; then the black toe.
     */
    private String levels(int[] px) {
        boolean doBlack = BLACK_PCT > 0 && !astro;
        boolean rule = lightRule();
        if (!doBlack && !rule) return "";
        // V0.210 dev14 (#68m): the luma + brightest-channel histograms in ONE parallel pass (integer counts: the same
        // levels as blackLevel / whiteLevel / lumaLevel, which read the picture three times on one core)
        long[][] hs = levelHists(px);
        int ownB = pctFromBottom(hs[0], Math.round(px.length * BLACK_PCT / 100)),
                ownW = pctFromTop(hs[1], Math.round(px.length * LIGHT_PCT / 100)),
                ownM = pctFromBottom(hs[0], Math.round(px.length * 50.0 / 100));
        int b = ownB, w = ownW, md = ownM;
        boolean ok = lightOk;
        String src = "";
        if (toneLink != null && shared != null) {          // camera developing with the master's rendering
            long tbw = now();
            int m = toneLink.awaitBlack();
            blackWaitMs += now() - tbw;
            if (m >= 0) {
                b = m & 255;
                int mw = (m >> 8) & 255;
                if (mw > 0) {
                    w = mw;
                    ok = (m >> 16 & 1) == 1;
                }
                int mm = (m >> 17) & 255;
                if (mm > 0) md = mm;
                src = String.format(java.util.Locale.US, " SHARED (own black %d white %d)", ownB, ownW);
            } else {
                src = " own (the master's not received)";
            }
        } else if (toneLink != null) {
            toneLink.publishBlack(ownB | (rule ? ownW : 0) << 8 | (ok ? 1 : 0) << 16 | Math.max(1, ownM) << 17);
            src = " published";
        }
        // mid anchor (weight midT): the white and black levels fade out, the median is trimmed to MID_TO instead
        double keep = 1 - midT;
        double f = rule && ok && w < WHITE_TO && w >= 16 ? 1 + keep * (WHITE_TO / (double) w - 1) : 1;
        int b2 = (int) Math.round(b * f);                 // the dark level after the white stretch
        boolean black = doBlack && keep > 0 && b2 > BLACK_TO && b2 <= BLACK_MAX;
        double d = black ? keep * (b2 - BLACK_TO) / Math.pow(1 - b2 / 255.0, BLACK_POW) : 0;
        double mc = 1;
        if (midT > 0 && ownM >= 8) {
            // each phone trims its OWN median (the anchor already puts every phone's median at the same level)
            mc = Math.max(0.75, Math.min(1.5, Math.pow(MID_TO / (ownM * f), midT)));
            if (!ok) mc = Math.min(mc, 1);                // light short: never brighter
            mc = Math.min(mc, Math.max(1, 252.0 / Math.max(1, w * f)));   // the white part must not clip
        }
        int[] lut = new int[256];
        for (int v = 0; v < 256; v++) {
            double x = Math.min(255, v * f);
            if (black) x = Math.max(0, x - d * Math.pow(1 - x / 255.0, BLACK_POW));
            lut[v] = (int) Math.round(Math.min(255, x * mc));
        }
        if (f != 1 || black || mc != 1) {
            IntStream.range(0, px.length).parallel().forEach(i -> {
                int c = px[i];
                px[i] = 0xFF000000 | lut[(c >> 16) & 255] << 16 | lut[(c >> 8) & 255] << 8 | lut[c & 255];
            });
        }
        String ws = !rule ? "" : f != 1 ? String.format(java.util.Locale.US, ", white point %d -> %d (x%.2f)", w, WHITE_TO, f)
                : String.format(java.util.Locale.US, ", white point %d: unchanged%s", w, ok ? "" : " (light short)");
        String bs = !doBlack ? "" : black ? String.format(java.util.Locale.US, ", black point %d -> %.0f (mid-grey 128 -> %d)", b2, BLACK_TO, lut[128])
                : String.format(java.util.Locale.US, ", black point %d: unchanged", b2);
        String ms = midT <= 0 ? "" : String.format(java.util.Locale.US, ", mid anchor %.2f: median %d -> %d (x%.2f)",
                midT, (int) Math.round(ownM * f), lut[Math.min(255, ownM)], mc);
        return ws + bs + ms + src;
    }

    /** #68m: {luma histogram (as lumaLevel), brightest-channel histogram (as whiteLevel)}. */
    static long[][] levelHists(int[] px) {
        final int parts = Math.max(1, Math.min(64, px.length / 65536));
        final long[][][] ph = new long[parts][2][256];
        IntStream.range(0, parts).parallel().forEach(k -> {
            long[] hl = ph[k][0], hw = ph[k][1];
            int a = (int) ((long) px.length * k / parts), b = (int) ((long) px.length * (k + 1) / parts);
            for (int i = a; i < b; i++) {
                int c = px[i];
                int y = (int) (0.299f * ((c >> 16) & 255) + 0.587f * ((c >> 8) & 255) + 0.114f * (c & 255) + 0.5f);
                hl[Math.min(255, y)]++;
                hw[Math.max((c >> 16) & 255, Math.max((c >> 8) & 255, c & 255))]++;
            }
        });
        long[][] h = new long[2][256];
        for (long[][] p : ph) {
            for (int v = 0; v < 256; v++) {
                h[0][v] += p[0][v];
                h[1][v] += p[1][v];
            }
        }
        return h;
    }

    /** The level loop of lumaLevel / blackLevel on a histogram. */
    static int pctFromBottom(long[] hist, long lim) {
        long acc = 0;
        int l0 = 0;
        while (l0 < 255 && (acc += hist[l0]) < lim) l0++;
        return l0;
    }

    /** The level loop of whiteLevel on a histogram. */
    static int pctFromTop(long[] hist, long lim) {
        long acc = 0;
        int w = 255;
        while (w > 0 && (acc += hist[w]) < lim) w--;
        return w;
    }

    /** Luma level (8 bit) below which pct % of the pixels lie. */
    private static int lumaLevel(int[] px, double pct) {
        long[] hist = new long[256];
        for (int c : px) {
            int y = (int) (0.299f * ((c >> 16) & 255) + 0.587f * ((c >> 8) & 255) + 0.114f * (c & 255) + 0.5f);
            hist[Math.min(255, y)]++;
        }
        long lim = Math.round(px.length * pct / 100), acc = 0;
        int l0 = 0;
        while (l0 < 255 && (acc += hist[l0]) < lim) l0++;
        return l0;
    }

    /** Luma level (8 bit) of the darkest BLACK_PCT % of the pixels. */
    private static int blackLevel(int[] px) {
        long[] hist = new long[256];
        for (int c : px) {
            int y = (int) (0.299f * ((c >> 16) & 255) + 0.587f * ((c >> 8) & 255) + 0.114f * (c & 255) + 0.5f);
            hist[Math.min(255, y)]++;
        }
        long lim = Math.round(px.length * BLACK_PCT / 100), acc = 0;
        int l0 = 0;
        while (l0 < 255 && (acc += hist[l0]) < lim) l0++;
        return l0;
    }

    /** S-curve on an sRGB-encoded value -> 8 bit. */
    private static int curve(float v) {
        float s = v + CONTRAST * (v * v * (3 - 2 * v) - v);
        return Math.min(255, Math.max(0, Math.round(s * 255)));
    }

    private String fuseLog = "";
    private float fuseG0 = 1, fuseStep = 1;
    private int fuseNe = 1;
    private float bright = 1;
    double medianEv = Double.NaN;                 // optional fixed median (EV, e.g. -2.1); NaN = automatic
    int brightness;                               // BRIGHT_NIGHT (like Google) / BRIGHT_BRIGHT / BRIGHT_NATURAL
    // brightness setting (STATE field 38): 0 night look (Google night photos), 1 bright (median >= -3 EV),
    // 2 natural (median >= -4 EV; default since 2026-11-17: a lamp-lit room at night look was far too dark)
    static final int BRIGHT_NIGHT = 0, BRIGHT_BRIGHT = 1, BRIGHT_NATURAL = 2;
    static final double NATURAL_MIN_EV = 4.0;
    static final double DR_MAX = 9.5;             // night look: the contrast term counts at most this (EV)
    boolean[] noMotion;                           // per frame: no motion rejection (natural blur), or null
    boolean[] skip;                               // per frame: not merged (astro: only the longest frames), or null

    // ASTRO, LONGEST FRAMES ONLY (item 1, 2026-11-19): the shorter frames of the series put black dots
    // and dotted rings into the lamp cores (where the long frames clip only they were left: their
    // noise and wind-moved twigs, and the fusion's local gain dropped around such tiny very bright
    // points). The longest frames alone (reference = the first of them) gave clean white lamps, as a
    // real long exposure. Bench / test switch -DastroAll=true: all frames as before.
    static final boolean ASTRO_ALL = Boolean.getBoolean("astroAll");
    static final double ASTRO_LONG = 0.5;         // frames with >= this x the longest frame's light

    /** Item 1: the first of the longest frames (the astro reference); skipOut[k] = a shorter frame. */
    static int astroLongest(double[] light, boolean[] skipOut) {
        double mx = 0;
        for (double l : light) mx = Math.max(mx, l);
        int ref = -1;
        for (int k = 0; k < light.length; k++) {
            boolean lng = light[k] >= ASTRO_LONG * mx;
            skipOut[k] = !lng;
            if (lng && ref < 0) ref = k;
        }
        return Math.max(0, ref);
    }
    long[] frameExposureNs;                       // per frame (optional): long frames get the warm-pixel fix
    // per frame (optional): the camera's noise model, variance = S * x + O with x the signal as a
    // fraction of the sensor range (Camera2 SENSOR_NOISE_PROFILE / DNG NoiseProfile, green)
    double[] noiseS, noiseO;
    boolean astro;                                // astro series: own brightness (ASTRO_EV)
    static final double ASTRO_EV = 5.0;
    static final long WARM_FROM_NS = 250_000_000L;
    static final float WARM_ABS = 10f, WARM_REL = 0.2f, WARM_NEIGHBOUR = 0.25f;

    /**
     * Warm / hot pixels of a long exposure (dark current; Pixel 4 at 10 s: ~0.4 % of the pixels),
     * corrected in each frame BEFORE the merge (the merge took them for motion and filled the spot
     * from the dark reference: black specks). A pixel is warm when it exceeds all 8 same-colour
     * neighbours (2 px away) by WARM_ABS + WARM_REL x their median, while its 4 direct neighbours
     * (other colours, 1 px) are not raised by more than WARM_NEIGHBOUR of that excess: the lens
     * spreads a star over several pixels, a warm pixel is alone. Replaced by the median of the
     * same-colour neighbours. Returns the count.
     */
    /**
     * A frame darker than its black level: the sensor's stated black was too high (Pixel 4, the
     * 0.13 s frame after 10 s frames: true zero ~5.5 DN lower) - too much subtracted, the dim
     * edges of lights turned green / cyan. Per CFA channel the zero-light level = 2 % point of the
     * 16x16 block medians; only when it is clearly below the stated black (physically impossible
     * otherwise) the frame is shifted up by the difference. Never darkens a frame.
     */
    private int[] fixBlack(short[] buf, int k, StringBuilder lg) {
        if (Boolean.getBoolean("noBlackFix")) return new int[4];     // bench switch
        final int B = 16;
        int bw = W / 2 / B, bh = H / 2 / B;
        if (bw < 4 || bh < 4) return new int[4];
        int[] add = new int[4];
        boolean any = false;
        for (int d = 0; d < 4; d++) {
            final int dy = d / 2, dx = d % 2;
            float[] med = new float[bw * bh];
            IntStream.range(0, bh).parallel().forEach(by -> {
                short[] v = new short[B * B];
                for (int bx = 0; bx < bw; bx++) {
                    int n = 0;
                    for (int yy = 0; yy < B; yy++) {
                        int row = (2 * (by * B + yy) + dy) * W;
                        for (int xx = 0; xx < B; xx++) v[n++] = buf[row + 2 * (bx * B + xx) + dx];
                    }
                    Arrays.sort(v);
                    med[by * bw + bx] = ((v[B * B / 2 - 1] & 0xFFFF) + (v[B * B / 2] & 0xFFFF)) / 2f;
                }
            });
            Arrays.sort(med);
            float zero = med[(int) (med.length * 0.02)];
            float off = black[d] - zero;
            if (off > 1.5f) {
                add[d] = Math.round(off);
                any = true;
            }
        }
        if (!any) return add;
        IntStream.range(0, H).parallel().forEach(y -> {
            for (int x = 0; x < W; x++) {
                int a = add[(y & 1) * 2 + (x & 1)];
                if (a == 0) continue;
                int i = y * W + x;
                buf[i] = (short) Math.min(white, (buf[i] & 0xFFFF) + a);
            }
        });
        lg.append(String.format(java.util.Locale.US, ", frame %d black +%d/%d/%d/%d", k, add[0], add[1], add[2], add[3]));
        return add;
    }

    private int fixWarm(short[] buf, int k) {
        if (Boolean.getBoolean("noWarmFix")) return 0;    // bench switch
        long[] fe = frameExposureNs;
        if (fe == null || k >= fe.length || fe[k] < WARM_FROM_NS) return 0;
        final short[] src = buf.clone();
        int[] count = new int[H];
        IntStream.range(2, H - 2).parallel().forEach(y -> {
            float[] nb = new float[8];
            float[] tmp = new float[8];
            for (int x = 2; x < W - 2; x++) {
                int i = y * W + x;
                float bk = black[(y & 1) * 2 + (x & 1)];
                float v = (src[i] & 0xFFFF) - bk;
                if (v < WARM_ABS) continue;
                int n = 0;
                float mx = -1e9f;
                for (int dy = -2; dy <= 2; dy += 2) {
                    for (int dx = -2; dx <= 2; dx += 2) {
                        if (dx == 0 && dy == 0) continue;
                        float u = (src[i + dy * W + dx] & 0xFFFF) - bk;
                        nb[n++] = u;
                        if (u > mx) mx = u;
                    }
                }
                System.arraycopy(nb, 0, tmp, 0, 8);
                Arrays.sort(tmp);
                float med = (tmp[3] + tmp[4]) / 2;
                float excess = v - Math.max(mx, med);
                if (excess <= WARM_ABS + WARM_REL * Math.max(0, med)) continue;
                // direct neighbours (other colours): raised relative to their own surroundings?
                float raise = 0;
                int[] dn = {i - 1, i + 1, i - W, i + W};
                for (int j : dn) {
                    int yy = j / W, xx = j % W;
                    float bj = black[(yy & 1) * 2 + (xx & 1)];
                    float vj = (src[j] & 0xFFFF) - bj;
                    float s = 0;
                    int c = 0;
                    if (xx >= 2 && xx < W - 2 && yy >= 2 && yy < H - 2) {
                        s += (src[j - 2] & 0xFFFF) + (src[j + 2] & 0xFFFF) + (src[j - 2 * W] & 0xFFFF) + (src[j + 2 * W] & 0xFFFF);
                        c = 4;
                    }
                    if (c == 0) continue;
                    raise = Math.max(raise, vj - (s / c - bj));
                }
                if (raise > WARM_NEIGHBOUR * excess) continue;           // part of a star / detail
                buf[i] = (short) Math.round(med + bk);
                count[y]++;
            }
        });
        int s = 0;
        for (int c : count) s += c;
        return s;
    }
    static final double BRIGHT_MIN_EV = 3.0;      // "bright": the median at most this far below white                     // global brightness factor (dark / middle tones)
    float statMed, statHi;                        // luminance median / 99.5 % point (normalised, linear)

    private static float gam(float x) {                  // linear -> gamma 2.2 (fusion domain)
        return x <= 1e-7f ? 0 : fastExp2(fastLog2(x) / 2.2f);
    }

    private static float degam(float v) {
        return v <= 1e-7f ? 0 : fastExp2(fastLog2(v) * 2.2f);
    }

    /**
     * Exposure fusion of synthetic exposures of the luminance (w x h); returns the gain per pixel
     * (fused linear output / input). The shortest exposure puts the 99.5 % point at FUSE_HI, the
     * longest the median at FUSE_TARGET; up to FUSE_MAX exposures, equally spaced in EV.
     */
    String fuseDarkLog = "";

    // LOCAL SHADOW LIFT (2026-11-17, user: "the house is pitch black although the RAW frames show it"):
    // areas more than SHADOW_BELOW EV below the image's median are brightened towards that level
    // (SHADOW_STRENGTH of the deficit, at most SHADOW_MAX EV), local level from an edge-aware (guided)
    // filter of log brightness (no halos at the sky / house border), and only as far as the merged
    // data is clean there (SNR from the noise model and the merge weights: averaged frames -> more lift)
    static final double SHADOW_BELOW = Double.parseDouble(System.getProperty("shadowBelow", "2.5"));
    static final double SHADOW_STRENGTH = Double.parseDouble(System.getProperty("shadowStrength", "0.75"));
    static final double SHADOW_MAX = Double.parseDouble(System.getProperty("shadowMax", "4"));
    static final double SHADOW_SNR_LO = 3, SHADOW_SNR_HI = 10;
    // absolute target: areas darker than this (EV below white in the output) are lifted towards it -
    // the median alone did not work when the dark landscape itself sets the median (astro house)
    static final double SHADOW_ABS = Double.parseDouble(System.getProperty("shadowAbs", "5.0"));

    /** Gain map (linear factor, quarter of the half-res grid) for the shadow lift, or null. */
    private float shMedOwn = Float.NaN;               // dev05: the master's own shadow level (published)

    /** Log2 brightness of 4x4 blocks of the half-res image after fusion + brightness curve (shadow lift input). */
    private float[] blockLevels(float[] lum, float[] gmap, float lk) {
        final int w4 = (W2 + 3) / 4, h4 = (H2 + 3) / 4;
        float[] v = new float[w4 * h4];
        IntStream.range(0, h4).parallel().forEach(y -> {           // #68c: block rows on all cores
            for (int x = 0; x < w4; x++) {
                double s = 0;
                int n = 0;
                for (int yy = y * 4; yy < Math.min(H2, y * 4 + 4); yy++) {
                    for (int xx = x * 4; xx < Math.min(W2, x * 4 + 4); xx++) {
                        int i = yy * W2 + xx;
                        double l = lum[i] * gmap[i];
                        l *= Math.pow(2, lk * (1 - Math.sqrt(Math.min(1, Math.max(0, l)))));
                        s += l;
                        n++;
                    }
                }
                v[y * w4 + x] = (float) (Math.log(Math.max(s / n, 1e-7)) / Math.log(2));
            }
        });
        return v;
    }

    private static float median(float[] v) {
        float[] sv = v.clone();
        Arrays.sort(sv);
        return sv[sv.length / 2];
    }

    private float[] shadowLift(float[] lum, float[] gmap, float[] wsum, float lk, float medIn) {
        final int w4 = (W2 + 3) / 4, h4 = (H2 + 3) / 4;
        float[] v = blockLevels(lum, gmap, lk), raw = new float[w4 * h4], ws = new float[w4 * h4];
        IntStream.range(0, h4).parallel().forEach(y -> {           // #68c
            for (int x = 0; x < w4; x++) {
                double sr = 0, sw = 0;
                int n = 0;
                for (int yy = y * 4; yy < Math.min(H2, y * 4 + 4); yy++) {
                    for (int xx = x * 4; xx < Math.min(W2, x * 4 + 4); xx++) {
                        int i = yy * W2 + xx;
                        sr += lum[i];
                        sw += wsum != null ? wsum[i] : 1;
                        n++;
                    }
                }
                int k = y * w4 + x;
                raw[k] = (float) (sr / n);
                ws[k] = (float) (sw / n);
            }
        });
        // V0.203 dev05: stereo - the master's level (the same areas lifted on all phones)
        float med = Float.isNaN(medIn) ? median(v) : medIn;
        // edge-aware local level: self-guided filter in log2, radius 8 (= 64 px), eps (0.7 EV)^2
        int r = 8;
        float eps = 0.49f;
        float[] tmp = new float[v.length], m = new float[v.length], m2 = new float[v.length], vv = new float[v.length];
        for (int i = 0; i < v.length; i++) vv[i] = v[i] * v[i];
        boxH(v, tmp, w4, h4, r);
        boxV(tmp, m, w4, h4, r);
        boxH(vv, tmp, w4, h4, r);
        boxV(tmp, m2, w4, h4, r);
        float[] a = new float[v.length], b = new float[v.length];
        for (int i = 0; i < v.length; i++) {
            float var = Math.max(0, m2[i] - m[i] * m[i]);
            a[i] = var / (var + eps);
            b[i] = m[i] - a[i] * m[i];
        }
        float[] ma = new float[v.length], mb = new float[v.length];
        boxH(a, tmp, w4, h4, r);
        boxV(tmp, ma, w4, h4, r);
        boxH(b, tmp, w4, h4, r);
        boxV(tmp, mb, w4, h4, r);
        float target = (float) Math.max(med - SHADOW_BELOW, -SHADOW_ABS);
        float[] ev = new float[v.length];
        double maxEv = 0, sumEv = 0;
        int lifted = 0;
        for (int i = 0; i < v.length; i++) {
            float base = ma[i] * v[i] + mb[i];
            double d = target - base;
            if (d <= 0) continue;
            double e = Math.min(SHADOW_MAX, d * SHADOW_STRENGTH);
            // noise: SNR of this area in the merged data
            double x = Math.max(1e-9, raw[i]);
            double snr = refNoiseS > 0 ? x / Math.sqrt((refNoiseS * x + refNoiseO) / Math.max(1, ws[i])) : SHADOW_SNR_HI;
            double f = Math.min(1, Math.max(0, (snr - SHADOW_SNR_LO) / (SHADOW_SNR_HI - SHADOW_SNR_LO)));
            ev[i] = (float) (e * f);
            if (ev[i] > 0.05) {
                lifted++;
                sumEv += ev[i];
                maxEv = Math.max(maxEv, ev[i]);
            }
        }
        float[] evs = new float[v.length];                 // a little smoothing (no blocks)
        boxH(ev, tmp, w4, h4, 1);
        boxV(tmp, evs, w4, h4, 1);
        float[] gain = new float[v.length];
        for (int i = 0; i < v.length; i++) gain[i] = (float) Math.pow(2, evs[i]);
        fuseDarkLog += String.format(java.util.Locale.US, ", shadow lift %.0f %% of the image, mean %.1f EV, max %.1f EV",
                100.0 * lifted / v.length, lifted > 0 ? sumEv / lifted : 0, maxEv);
        return gain;
    }

    /**
     * #63 MID ANCHOR (user 2026-12-10, V0.203 dev07; HDR+ with the light rule only): a LOW-RANGE scene (fog, flat
     * light) keeps its own contrast x MID_S (in stops) with its median luminance at mid-grey MID_TO, instead of
     * white pinned to 250 (washed out). Weight t: 1 up to full/MID_S stops of scene range, 0 from MID_BAND stops
     * more (normal scenes: dev07 fusion + levels unchanged); in between the gains are mixed in log. Light short:
     * the anchor gets at most the light rule's gain at the brightest part. Stereo: t, a, s shared in the Tone.
     */
    float[] fuseGain(float[] lum, int w, int h) {
        float[] gF = fuseGainFusion(lum, w, h);
        dvLap("fusion");
        if (NIGHT_CLAMP && (lightRule() || astro) && refNoiseS > 0) nightClamp(gF, lum, w, h);
        dvLap("clamp");
        crushSnr = null;                              // dev05: 16 MB, not kept
        if (shared != null && shared.early) {         // V0.203 dev17: own fusion done - now the master's brightness
            long tw = now();
            Tone full = toneLink.await();
            tWaitLate = now() - tw;
            dvLap("wait master (late)");
            if (full != null) shared = full;
            else {
                shared = null;                        // not received: this phone's own brightness
                lateMissing = true;
            }
        }
        midT = 0;
        double t, a, se;
        if (shared == null && (MID_S <= 0 || !lightRule())) return gF;
        if (shared != null && shared.midT <= 0) return gF;
        int ns = (lum.length + 6) / 7;
        float[] s = new float[ns];
        for (int i = 0, j = 0; j < ns; i += 7, j++) s[j] = lum[i];
        Arrays.sort(s);
        float med = Math.max(1e-6f, s[ns / 2]);
        if (shared != null) {
            // the master's median LEVEL is shared (not its gain): each phone puts its own median there - a power
            // curve would multiply a small light difference between the phones by MID_S
            t = shared.midT;
            se = shared.midS;
            a = shared.midA / Math.pow(med, se);
        } else {
            float lo = Math.max(1e-5f, s[(int) (ns * LIGHT_PCT / 100)]);
            float hiS = Math.max(lo * 1.01f, s[Math.min(ns - 1, (int) (ns * (1 - LIGHT_PCT / 100)))]);
            double l4 = linFor(BLACK_TO), l250 = linFor(WHITE_TO), lMid = linFor(MID_TO);
            double full = log2d(l250 / l4), scene = log2d(hiS / lo), from = full / MID_S;
            t = scene <= from ? 1 : scene >= from + MID_BAND ? 0 : 1 - (scene - from) / MID_BAND;
            t = t * t * (3 - 2 * t);
            if (t <= 0) {
                fuseDarkLog += String.format(java.util.Locale.US, ", mid anchor off (scene %.1f stops)", scene);
                return gF;
            }
            se = Math.min(MID_S, full / scene);            // the anchored range never exceeds the output's
            joinToneRatio();                               // V0.210 dev13 (#68l)
            if (toneRatio != null && toneRatio.length == lum.length) {
                // lum is the brightest channel: the median LUMINANCE goes to MID_TO -> the target x the typical ratio
                float[] tr = new float[ns];
                for (int i = 0, j = 0; j < ns; i += 7, j++) tr[j] = toneRatio[i];
                Arrays.sort(tr);
                lMid *= Math.max(1, tr[ns / 2]);
            }
            double top = log2d(lMid) + se * log2d(hiS / med), bot = log2d(lMid) - se * log2d(med / lo);
            double sh = top > log2d(l250) ? log2d(l250) - top : bot < log2d(l4) ? log2d(l4) - bot : 0;
            a = lMid * Math.pow(2, sh) / Math.pow(med, se);
            double gHi = a * Math.pow(hiS, se - 1), cap = !lightOk ? fuseG0 : Double.MAX_VALUE;
            String capNote = "";
            if (gHi > cap) {                               // light short: not brighter than the collected light
                a *= cap / gHi;
                capNote = String.format(java.util.Locale.US, ", light short: %.1f stops darker", log2d(gHi / cap));
            }
            fuseDarkLog += String.format(java.util.Locale.US, ", MID ANCHOR weight %.2f: scene %.1f stops x%.2f, median -> %.0f%s%s",
                    t, scene, se, MID_TO, sh != 0 ? String.format(java.util.Locale.US, " (shifted %.2f stops)", sh) : "", capNote);
        }
        if (t <= 0) return gF;
        midT = (float) t;
        midA = (float) (a * Math.pow(med, se));           // the median's output level (shared)
        midS = (float) se;
        final float tf = (float) t, ex = (float) (se - 1), la = (float) Math.log(a), eps = 2f / (white - black[0]);
        IntStream.range(0, gF.length).parallel().forEach(i -> {
            float ga = la + ex * (float) Math.log(Math.max(lum[i], eps));
            gF[i] = (float) Math.exp(tf * ga + (1 - tf) * Math.log(Math.max(gF[i], 1e-6f)));
        });
        return gF;
    }

    // #63 NIGHT NOISE step 1 (docs/Plan_night_noise.md, user 2026-12-12: "as dark as Google"): the fusion's shadow
    // lift is limited by (1) the scene light - the Google-fitted median rule (BRIGHT_A/DR/DARK) for HDR+, and by
    // (2) the noise - the lifted noise at the median stays below NIGHT_NOISE_VIS 8-bit levels (HDR+ and astro).
    // Bench -DnightLift=false = old (dev13).
    static final boolean NIGHT_LIFT = Boolean.parseBoolean(System.getProperty("nightLift", "false"));
    static final double NIGHT_NOISE_VIS = Double.parseDouble(System.getProperty("nightNoise", "4"));
    static final boolean NIGHT_DARK = Boolean.parseBoolean(System.getProperty("nightDark", "false"));   // also darken mid-tones (k < 1)
    static final double NIGHT_TGT_K = Double.parseDouble(System.getProperty("nightK", "1"));
    String nightLog = "";
    double nightTarget = Double.NaN;          // median target (linear) of the scene-light rule, NaN = not used

    boolean nightLiftOn() {
        return NIGHT_LIFT && shared == null && (lightRule() || astro);
    }

    /** Median target (linear, EV below white) of the Google-fitted rule (same formula as the night look). */
    double sceneMedianTarget(double med, double hi) {
        double dr = Math.max(0, Math.log(hi / med) / Math.log(2));
        double lv = Math.log(med * sceneScale) / Math.log(2);
        double ev = BRIGHT_A + BRIGHT_DR * Math.min(dr, DR_MAX) + BRIGHT_DARK * Math.max(0, BRIGHT_LV - lv);
        return Math.pow(2, -ev) * NIGHT_TGT_K;
    }

    private double nightLift(double boost, float[] s, int ns, float med, float hi, float g0v, int nLum) {
        double b0 = boost, bLight = Double.POSITIVE_INFINITY, bNoise = Double.POSITIVE_INFINITY;
        nightTarget = Double.NaN;
        if (lightRule()) {                       // astro keeps its own fixed brightness (ASTRO_EV)
            nightTarget = sceneMedianTarget(med, hi);
            bLight = nightTarget / (med * g0v);
        }
        if (refNoiseS > 0 && NIGHT_NOISE_VIS > 0) {
            double nEff = 1;
            if (devWsum != null && devWsum.length == nLum) {
                float[] ws = new float[ns];
                for (int i = 0, j = 0; j < ns; i += 7, j++) ws[j] = devWsum[i];
                Arrays.sort(ws);
                nEff = Math.max(1, ws[ns / 2]);
            }
            double sig = Math.sqrt(Math.max(0, refNoiseS * med + refNoiseO) / nEff);
            // 8-bit noise at the median after the lift x: 255 * sRGB slope(y) * sig * g0 * x, y = med * g0 * x
            double lo = 1, hiB = Math.max(1, b0);
            if (vis8(med * g0v, sig * g0v) > NIGHT_NOISE_VIS) bNoise = 1;
            else if (vis8(med * g0v * hiB, sig * g0v * hiB) <= NIGHT_NOISE_VIS) bNoise = hiB;
            else {
                for (int it = 0; it < 40; it++) {
                    double mid = Math.sqrt(lo * hiB);
                    if (vis8(med * g0v * mid, sig * g0v * mid) <= NIGHT_NOISE_VIS) lo = mid;
                    else hiB = mid;
                }
                bNoise = lo;
            }
        }
        double b = Math.max(1, Math.min(b0, Math.min(bLight, bNoise)));
        nightLog = String.format(java.util.Locale.US, ", NIGHT LIFT x%.1f (was x%.1f; light x%.1f, noise x%.1f)",
                b, b0, Math.min(bLight, 1e4), Math.min(bNoise, 1e4));
        return b;
    }

    // #63 night step 1b: the gain of each area is limited by its OWN noise (camera noise model / merge weight there):
    // noisy dark shadows stay dark, clean brighter parts are still lifted. Smoothed luminance, so that the noise
    // itself does not modulate the gain. Bench -DnightClamp=false = off.
    static final boolean NIGHT_CLAMP = Boolean.parseBoolean(System.getProperty("nightClamp", "true"));
    static final float NIGHT_CLAMP_SIGMA = Float.parseFloat(System.getProperty("nightClampSigma", "2"));   // half-res px
    // the limit map is spread by a local MINIMUM (radius in half-res px) before it is smoothed: a dark wall next to a
    // lit window keeps its own (low) limit - a plain blur gave it the window's high limit = a bright glow (2026-12-12)
    static final int NIGHT_CLAMP_R = Integer.getInteger("nightClampR", 6);
    String clampLog = "";

    private void nightClamp(float[] g, float[] lum, int w, int h) {
        float[] gg = null;
        if (fz != null && w == W2 && h == H2) {
            long t = now();
            try {
                gg = fzCheck ? g.clone() : g;
                long[] cnt = nightClampGpu(gg);
                fzMs += now() - t;
                clampNote(cnt, g.length, crushSnr != null);
                if (!fzCheck) return;
            } catch (Throwable e) {
                gg = null;
                fuseGpuFail("clamp", e);
            }
        }
        nightClampCpu(g, lum, w, h);
        if (gg != null) fzCmp("clamp", gg, g, 1e-3f);
    }

    private void clampNote(long[] cnt, int n, boolean crush) {
        clampLog = String.format(java.util.Locale.US, ", NOISE CLAMP %.0f%% of the picture (noise %.1f levels)",
                100.0 * cnt[0] / n, NIGHT_NOISE_VIS);
        if (crush) clampLog += String.format(java.util.Locale.US, ", CRUSH %.0f%% (SNR %.1f..%.1f)",
                100.0 * cnt[1] / n, CRUSH_LO, CRUSH_HI);
    }

    /** nightClamp on the GPU (the default variant: edge-aware limit, SNR of the brightest channel); g in place. */
    private long[] nightClampGpu(float[] g) {
        int ls = fz.plane(W2, H2);
        fz.gauss(fzL, ls, NIGHT_CLAMP_SIGMA);
        int ws = -1;
        if (fzWs >= 0) {
            ws = fz.plane(W2, H2);
            fz.gauss(fzWs, ws, NIGHT_CLAMP_SIGMA);
        }
        int lim = fz.plane(W2, H2);
        fz.lim0(ls, ws, lim, (float) refNoiseS, (float) refNoiseO, (float) fuseG0, (float) NIGHT_NOISE_VIS);
        if (ws >= 0) fz.free(ws);
        int fl = fz.plane(W2, H2);
        fz.guidedLog(ls, lim, 1e-7f, fl, NIGHT_CLAMP_R, NCE_EPS);
        fz.free(lim);
        int cf = -1;
        if (crushSnr != null && crushSnr.length == W2 * H2) {
            if (fzSnr < 0 || fzCheck) {
                if (fzSnr < 0) fzSnr = fz.plane(W2, H2);
                fz.put(fzSnr, crushSnr);
            }
            cf = fz.plane(W2, H2);
            fz.guidedLog(ls, fzSnr, 0.01f, cf, CRUSH_R, NCE_EPS);
        }
        if (fzSnr >= 0) {
            fz.free(fzSnr);
            fzSnr = -1;
        }
        fz.free(ls);
        if (fzG < 0 || fzCheck) {
            if (fzG < 0) fzG = fz.plane(W2, H2);
            fz.put(fzG, g);
        }
        long[] cnt = fz.clamp(fzG, fl, cf, (float) fuseG0, CRUSH_LO, CRUSH_HI);
        fz.free(fl);
        if (cf >= 0) fz.free(cf);
        fz.get(fzG, g);
        return cnt;
    }

    private void nightClampCpu(float[] g, float[] lum, int w, int h) {
        final float[] ls = gauss(lum, w, h, NIGHT_CLAMP_SIGMA);
        final float[] ws = devWsum != null && devWsum.length == lum.length ? gauss(devWsum, w, h, NIGHT_CLAMP_SIGMA) : null;
        final double C = 255 * 1.055 / 2.4, V = NIGHT_NOISE_VIS, e = 1 / 2.4;   // vis = C (l g)^(e-1) sig g
        final double rS = refNoiseS, rO = refNoiseO;
        final float g0 = (float) fuseG0;
        final float[] lim0 = new float[w * h];
        final float[] snr = crushSnr != null && crushSnr.length == w * h ? crushSnr
                : CRUSH_HI > 0 && !CRUSH_CH && !astro ? new float[w * h] : null;
        final boolean lumSnr = snr != null && snr != crushSnr;
        IntStream.range(0, h).parallel().forEach(y -> {
            for (int x = 0; x < w; x++) {
                int i = y * w + x;
                double l = Math.max(1e-6, ls[i]);
                double sig = Math.sqrt(Math.max(1e-12, rS * l + rO) / Math.max(1, ws != null ? ws[i] : 1));
                if (lumSnr) snr[i] = (float) (Math.max(0, ls[i]) / sig);
                // C l^(e-1) sig g^e <= V  ->  g <= (V / (C l^(e-1) sig))^(1/e)
                lim0[i] = (float) Math.max(g0, Math.min(1e6, Math.pow(V / (C * Math.pow(l, e - 1) * sig), 1 / e)));
            }
        });
        final float[] fl = NIGHT_CLAMP_EDGE ? guidedLog(ls, lim0, w, h, NIGHT_CLAMP_R, NCE_EPS)
                : NIGHT_CLAMP_R > 0 ? gauss(minFilter(lim0, w, h, NIGHT_CLAMP_R), w, h, NIGHT_CLAMP_R / 2f) : lim0;
        // L2 bench (user 2026-12-13: "noisy areas should be crushed toward black"): the gain x a factor that goes
        // from 1 at SNR >= CRUSH_HI to 0 at SNR <= CRUSH_LO (smoothstep; SNR = smoothed signal / its noise after the
        // merge), the factor edge-aware smoothed like the limit map. V0.208 dev05: on (2..5, HDR+); bench -DcrushHi=0 = off.
        if (snr != null && System.getProperty("crushDump") != null) {    // bench: the SNR map, float32 LE, w x h
            try (java.io.DataOutputStream os = new java.io.DataOutputStream(new java.io.BufferedOutputStream(
                    new java.io.FileOutputStream(System.getProperty("crushDump"))))) {
                java.nio.ByteBuffer bb = java.nio.ByteBuffer.allocate(4 * snr.length).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                bb.asFloatBuffer().put(snr);
                os.write(bb.array());
            } catch (java.io.IOException ignored) {
            }
        }
        // dev05b: CRUSH_SNR_SMOOTH = the SNR is smoothed (edge-aware, log) BEFORE the map: dev05 smoothed the factor in
        // log units (down to 1e-4) - half-crushed windows averaged to black: ragged black bites into kept walls (#155)
        final float[] cf = snr == null ? null : CRUSH_SNR_SMOOTH
                ? crushMap(guidedLog(ls, posOf(snr), w, h, CRUSH_R, NCE_EPS))
                : NIGHT_CLAMP_EDGE ? guidedLog(ls, crushMap(snr), w, h, NIGHT_CLAMP_R, NCE_EPS) : crushMap(snr);
        final long[] cnt = new long[2];
        IntStream.range(0, h).parallel().forEach(y -> {
            long c = 0, cc = 0;
            for (int x = 0; x < w; x++) {
                int i = y * w + x;
                float gm = Math.max(g0, fl[i]);
                if (g[i] > gm) {
                    g[i] = gm;
                    c++;
                }
                if (cf != null) {
                    float f = Math.min(1f, cf[i]);
                    if (f < 0.99f) cc++;
                    g[i] *= f;
                }
            }
            synchronized (cnt) {
                cnt[0] += c;
                cnt[1] += cc;
            }
        });
        clampLog = String.format(java.util.Locale.US, ", NOISE CLAMP %.0f%% of the picture (noise %.1f levels)",
                100.0 * cnt[0] / g.length, V);
        if (cf != null) clampLog += String.format(java.util.Locale.US, ", CRUSH %.0f%% (SNR %.1f..%.1f)",
                100.0 * cnt[1] / g.length, CRUSH_LO, CRUSH_HI);
    }

    static final float CRUSH_LO = Float.parseFloat(System.getProperty("crushLo", "2"));     // dev05: approved 2..5
    static final float CRUSH_HI = Float.parseFloat(System.getProperty("crushHi", "5"));     // bench -DcrushHi=0 = off
    static final boolean CRUSH_CH = !Boolean.getBoolean("crushLum");      // SNR of the brightest OUTPUT channel
    static final float CRUSH_SIGMA = Float.parseFloat(System.getProperty("crushSigma", "10"));   // dev05b: 10 (dev05 2: ragged edges, #155)
    private float[] crushSnr;
    static final boolean CRUSH_SNR_SMOOTH = !Boolean.getBoolean("crushFactorSmooth");
    static final int CRUSH_R = Integer.getInteger("crushR", 20);    // dev05b: 20 (edge-aware smoothing of the SNR)

    private static float[] posOf(float[] a) {
        float[] o = new float[a.length];
        for (int i = 0; i < a.length; i++) o[i] = Math.max(0.01f, a[i]);
        return o;
    }

    /**
     * SNR per half-res pixel of its brightest output channel (camera RGB -> CCM): the raw noise model (reference
     * units, / merge weight) through the white balance x lens shading gains and the CCM. A wall lit by blue LEDs
     * has little green / red: its luminance looked clean, but its blue channel (WB x CCM ~5x) is very noisy.
     */
    // ------------------------------------------------------------------ V0.210 dev02 (#68): fusion maps on the GPU
    // On: channelSnr / the fusion pyramid / nightClamp / noiseMap run their per-pixel work in FusionGpu planes (the
    // luminance + weight sum uploaded once, the gain kept on the GPU between the steps). Check (GPU mode 2): both run
    // on the same input, the CPU's result is used, the largest difference per step goes to the info line. Any GPU
    // error: that step and the rest on the CPU. Bench: -DgpuFuse=false = CPU only; -DfuseSim=true = FusionSim (the
    // kernels in Java), -DfuseCheck=true = compare with the CPU.
    static final boolean GPU_FUSE = Boolean.parseBoolean(System.getProperty("gpuFuse", "true"));
    static volatile java.util.function.Supplier<FusionGpu> fuseSim;     // bench only
    private FusionGpu fz;
    private boolean fzCheck;
    private int fzL = -1, fzWs = -1, fzSnr = -1, fzG = -1;
    private long fzMs;
    private String fzNote = "";

    // V0.210 dev06 (#68d): develop step times (ms, each since the previous mark) + #68i the early rendering's times
    private StringBuilder dvProf;
    private long dvLast, dvT0;
    private String earlyNote = "";

    private void dvLap(String what) {
        if (dvProf == null) return;
        long t = now();
        dvProf.append(dvProf.length() == 0 ? "" : ", ").append(what).append(' ').append(t - dvLast);
        dvLast = t;
    }

    private boolean earlySentPending;

    /** V0.210 dev07 (#68i-b): a master-clock time in s (last 1000 s), "?" = unknown. */
    private static String mt(long ns) {
        return ns == Long.MIN_VALUE ? "?" : String.format(java.util.Locale.US, "%.3f", (ns % 1_000_000_000_000L) / 1e9);
    }

    private static String wall() {
        return new java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(new java.util.Date());
    }

    private void fuseGpuStart(float[] lum, float[] wsum) {
        fz = null;
        fzNote = "";
        fzMs = 0;
        fzL = fzWs = fzSnr = fzG = -1;
        // only the default variants are ported (bench switches of the old variants: CPU)
        if (!GPU_FUSE || GAIN_SMOOTH > 0 || !NIGHT_CLAMP_EDGE || !CRUSH_SNR_SMOOTH || !CRUSH_CH
                || System.getProperty("crushDump") != null) return;
        long t = now();
        try {
            if (gpu != null && gpuMode != 0) {
                gpu.makeCurrent();
                fz = gpu.fusion();
                fzCheck = gpuMode == 2;
            } else if (fuseSim != null) {
                fz = fuseSim.get();
                fzCheck = Boolean.getBoolean("fuseCheck");
            } else {
                return;
            }
            fzL = fz.plane(W2, H2);
            fz.put(fzL, lum);
            if (wsum != null && wsum.length == lum.length) {
                fzWs = fz.plane(W2, H2);
                fz.put(fzWs, wsum);
            }
        } catch (Throwable e) {
            fuseGpuFail("start", e);
        }
        fzMs += now() - t;
    }

    private void fuseGpuFail(String where, Throwable e) {
        fzNote += ", GPU FUSION FAILED at " + where + " (" + e + "): cpu";
        try {
            if (fz != null) fz.close();
        } catch (Throwable ignored) {
        }
        fz = null;
    }

    private void fuseGpuEnd() {
        if (fz != null) {
            long t = now();
            try {
                fz.close();
            } catch (Throwable e) {
                fzNote += ", gpu fusion close: " + e;
            }
            fz = null;
            fzMs += now() - t;
            fuseLog += String.format(java.util.Locale.US, ", GPU FUSION %d ms%s", fzMs, fzCheck ? " (check: cpu used)" : "")
                    + fzNote;
        } else {
            fuseLog += fzNote;
        }
        fzNote = "";
    }

    /** Check mode: the largest difference GPU - CPU, relative to max(|cpu|, floor). */
    private void fzCmp(String what, float[] g, float[] c, float floor) {
        double mx = 0, sum = 0;
        int at = 0;
        for (int i = 0; i < c.length; i++) {
            double d = Math.abs(g[i] - c[i]) / Math.max(Math.abs(c[i]), floor);
            if (!(d <= mx)) {                         // NaN counts as the largest
                mx = Double.isNaN(d) ? Double.POSITIVE_INFINITY : d;
                at = i;
            }
            sum += Double.isNaN(d) ? 0 : d;
        }
        fzNote += String.format(java.util.Locale.US, ", %s max %.2g mean %.1g (at %d: gpu %.4g cpu %.4g)",
                what, mx, sum / c.length, at, g[at], c[at]);
    }

    private float[] shadeFlat() {
        if (shading == null || shading.length < 2) return null;
        int rl = shading[0].length;
        float[] sh = new float[shading.length * rl];
        for (int r = 0; r < shading.length; r++) System.arraycopy(shading[r], 0, sh, r * rl, rl);
        return sh;
    }

    private float[] channelSnr(float[] m, float[] ws, int fr, int fb, int fg1, int fg2) {
        if (fz != null && fzWs >= 0) {
            long t = now();
            try {
                float[] g = channelSnrGpu(m, fr, fb, fg1, fg2);
                fzMs += now() - t;
                if (!fzCheck) return g;
                float[] c = channelSnrCpu(m, ws, fr, fb, fg1, fg2);
                fzCmp("snr", g, c, 0.5f);
                return c;
            } catch (Throwable e) {
                fuseGpuFail("snr", e);
            }
        }
        return channelSnrCpu(m, ws, fr, fb, fg1, fg2);
    }

    private float[] channelSnrGpu(float[] m, int fr, int fb, int fg1, int fg2) {
        final int n = W2 * H2;
        final float[] pr = new float[n], pg = new float[n], pb = new float[n];
        IntStream.range(0, H2).parallel().forEach(qy -> {
            for (int qx = 0; qx < W2; qx++) {
                int o = 2 * qy * W + 2 * qx, i = qy * W2 + qx;
                pr[i] = m[o + (fr / 2) * W + fr % 2];
                pb[i] = m[o + (fb / 2) * W + fb % 2];
                pg[i] = (m[o + (fg1 / 2) * W + fg1 % 2] + m[o + (fg2 / 2) * W + fg2 % 2]) / 2;
            }
        });
        int t = fz.plane(W2, H2), sr = fz.plane(W2, H2), sg = fz.plane(W2, H2), sb = fz.plane(W2, H2), sw = fz.plane(W2, H2);
        fz.put(t, pr);
        fz.gauss(t, sr, CRUSH_SIGMA);
        fz.put(t, pg);
        fz.gauss(t, sg, CRUSH_SIGMA);
        fz.put(t, pb);
        fz.gauss(t, sb, CRUSH_SIGMA);
        fz.gauss(fzWs, sw, CRUSH_SIGMA);
        fz.free(t);
        int[] pos = {fr, fg1, fb};
        float[] sh = shadeFlat();
        float[] k = new float[3];
        int[] shCh = new int[3], xo = new int[3];
        for (int c = 0; c < 3; c++) {
            k[c] = gain[pos[c]];
            shCh[c] = shadeChannel(pos[c]);
            xo[c] = pos[c] % 2;
        }
        if (fzSnr < 0) fzSnr = fz.plane(W2, H2);
        fz.snr(sr, sg, sb, sw, fzSnr, k, shCh, xo, sh, sh != null ? shading.length : 0, sh != null ? shading[0].length : 4,
                W, H, (float) refNoiseS, (float) refNoiseO, ccm);
        fz.free(sr);
        fz.free(sg);
        fz.free(sb);
        fz.free(sw);
        float[] out = new float[n];
        fz.get(fzSnr, out);
        return out;
    }

    private float[] channelSnrCpu(float[] m, float[] ws, int fr, int fb, int fg1, int fg2) {
        final int n = W2 * H2;
        final float[] pr = new float[n], pg = new float[n], pb = new float[n];
        IntStream.range(0, H2).parallel().forEach(qy -> {
            for (int qx = 0; qx < W2; qx++) {
                int o = 2 * qy * W + 2 * qx, i = qy * W2 + qx;
                pr[i] = m[o + (fr / 2) * W + fr % 2];
                pb[i] = m[o + (fb / 2) * W + fb % 2];
                pg[i] = (m[o + (fg1 / 2) * W + fg1 % 2] + m[o + (fg2 / 2) * W + fg2 % 2]) / 2;
            }
        });
        final float[] sr = gauss(pr, W2, H2, CRUSH_SIGMA), sg = gauss(pg, W2, H2, CRUSH_SIGMA),
                sb = gauss(pb, W2, H2, CRUSH_SIGMA), sw = gauss(ws, W2, H2, CRUSH_SIGMA);
        final double rS = refNoiseS, rO = refNoiseO;
        final float[] out = new float[n];
        IntStream.range(0, H2).parallel().forEach(qy -> {
            float[] shr = shadingAt(shading, 2 * qy);
            double[] mc = new double[3], vc = new double[3];
            for (int qx = 0; qx < W2; qx++) {
                int i = qy * W2 + qx, x = 2 * qx;
                double w = Math.max(1, sw[i]);
                mc[0] = Math.max(0, sr[i]);
                mc[1] = Math.max(0, sg[i]);
                mc[2] = Math.max(0, sb[i]);
                int[] pos = {fr, fg1, fb};
                for (int c = 0; c < 3; c++) {
                    double k = gain[pos[c]] * (shr != null ? shadeGain(shr, pos[c], x + pos[c] % 2) : 1);
                    // m = k x (raw fraction): var(m) = k^2 (rS raw + rO) = k rS m + k^2 rO; green = mean of two
                    vc[c] = (k * rS * mc[c] + k * k * rO) / w / (c == 1 ? 2 : 1);
                }
                double best = -1, snr = 0;
                for (int ch = 0; ch < 3; ch++) {
                    double o = ccm[3 * ch] * mc[0] + ccm[3 * ch + 1] * mc[1] + ccm[3 * ch + 2] * mc[2];
                    double v = ccm[3 * ch] * ccm[3 * ch] * vc[0] + ccm[3 * ch + 1] * ccm[3 * ch + 1] * vc[1]
                            + ccm[3 * ch + 2] * ccm[3 * ch + 2] * vc[2];
                    if (o > best) {
                        best = o;
                        snr = Math.max(0, o) / Math.sqrt(Math.max(1e-20, v));
                    }
                }
                out[i] = (float) snr;
            }
        });
        return out;
    }

    /** SNR -> crush factor (smoothstep CRUSH_LO..CRUSH_HI), at least 1e-4 (log domain of guidedLog). */
    private static float[] crushMap(float[] snr) {
        float[] f = new float[snr.length];
        for (int i = 0; i < f.length; i++) {
            float t = Math.max(0f, Math.min(1f, (snr[i] - CRUSH_LO) / (CRUSH_HI - CRUSH_LO)));
            f[i] = Math.max(1e-4f, t * t * (3 - 2 * t));
        }
        return f;
    }

    // #123 (user 2026-12-13): the min + blur spread put dark soft bands around windows / wall edges in lifted shadows
    // (looked like blur). EDGE-AWARE limit map: guided filter of log(limit), guided by log(luminance) - a window and
    // the wall keep their own limits, no band, no glow. Default on (V0.207 dev02); bench -DnightClampEdge=false = old, -DnceEps (log units squared).
    static final boolean NIGHT_CLAMP_EDGE = Boolean.parseBoolean(System.getProperty("nightClampEdge", "true"));   // V0.207 dev02 default
    static final float NCE_EPS = Float.parseFloat(System.getProperty("nceEps", "0.04"));

    /** Guided filter in the log domain: smooth log(p) where log(guide) is flat, follow it across edges. */
    private static float[] guidedLog(float[] guide, float[] p, int w, int h, int r, float eps) {
        int n = w * h;
        float[] I = new float[n], P = new float[n], II = new float[n], IP = new float[n];
        IntStream.range(0, n).parallel().forEach(i -> {
            float a = (float) Math.log(Math.max(1e-7f, guide[i])), b = (float) Math.log(Math.max(1e-7f, p[i]));
            I[i] = a;
            P[i] = b;
            II[i] = a * a;
            IP[i] = a * b;
        });
        float[] mI = boxMean(I, w, h, r), mP = boxMean(P, w, h, r), mII = boxMean(II, w, h, r), mIP = boxMean(IP, w, h, r);
        float[] A = new float[n], B = new float[n];
        IntStream.range(0, n).parallel().forEach(i -> {
            float v = mII[i] - mI[i] * mI[i], c = mIP[i] - mI[i] * mP[i];
            A[i] = c / (v + eps);
            B[i] = mP[i] - A[i] * mI[i];
        });
        float[] mA = boxMean(A, w, h, r), mB = boxMean(B, w, h, r);
        float[] out = new float[n];
        IntStream.range(0, n).parallel().forEach(i -> out[i] = (float) Math.exp(mA[i] * I[i] + mB[i]));
        return out;
    }

    /** Mean over a (2r+1)^2 square (separable running sums, borders: the part inside). */
    private static float[] boxMean(float[] a, int w, int h, int r) {
        float[] t = new float[w * h], o = new float[w * h];
        IntStream.range(0, h).parallel().forEach(y -> {
            double s = 0;
            int row = y * w;
            for (int x = 0; x <= Math.min(w - 1, r); x++) s += a[row + x];
            for (int x = 0; x < w; x++) {
                int lo = Math.max(0, x - r), hi = Math.min(w - 1, x + r);
                t[row + x] = (float) (s / (hi - lo + 1));
                if (x + r + 1 < w) s += a[row + x + r + 1];
                if (x - r >= 0) s -= a[row + x - r];
            }
        });
        IntStream.range(0, (w + STRIP - 1) / STRIP).parallel().forEach(st -> {     // #68a: strips (see boxV)
            int x0 = st * STRIP, m = Math.min(w, x0 + STRIP) - x0;
            double[] s = new double[m];
            for (int y = 0; y <= Math.min(h - 1, r); y++) for (int k = 0; k < m; k++) s[k] += t[y * w + x0 + k];
            for (int y = 0; y < h; y++) {
                int lo = Math.max(0, y - r), hi = Math.min(h - 1, y + r), cnt = hi - lo + 1, o0 = y * w + x0;
                for (int k = 0; k < m; k++) o[o0 + k] = (float) (s[k] / cnt);
                if (y + r + 1 < h) {
                    int ia = (y + r + 1) * w + x0;
                    for (int k = 0; k < m; k++) s[k] += t[ia + k];
                }
                if (y - r >= 0) {
                    int ib = (y - r) * w + x0;
                    for (int k = 0; k < m; k++) s[k] -= t[ib + k];
                }
            }
        });
        return o;
    }

    /** Separable local minimum over a (2r+1) x (2r+1) square. */
    private static float[] minFilter(float[] in, int w, int h, int r) {
        float[] t = new float[w * h], out = new float[w * h];
        IntStream.range(0, h).parallel().forEach(y -> {
            for (int x = 0; x < w; x++) {
                float m = Float.MAX_VALUE;
                for (int d = Math.max(0, x - r), e = Math.min(w - 1, x + r); d <= e; d++) m = Math.min(m, in[y * w + d]);
                t[y * w + x] = m;
            }
        });
        IntStream.range(0, w).parallel().forEach(x -> {
            for (int y = 0; y < h; y++) {
                float m = Float.MAX_VALUE;
                for (int d = Math.max(0, y - r), e = Math.min(h - 1, y + r); d <= e; d++) m = Math.min(m, t[d * w + x]);
                out[y * w + x] = m;
            }
        });
        return out;
    }

    /** 8-bit size of noise sig (linear) at linear level y after sRGB encoding. */
    private static double vis8(double y, double sig) {
        y = Math.min(1, Math.max(1e-6, y));
        double slope = y <= 0.0031308 ? 12.92 : 1.055 / 2.4 * Math.pow(y, 1 / 2.4 - 1);
        return 255 * slope * sig;
    }

    /** lum7 = the luminance of every 7th half-res pixel (lum[7 j]), n = W2 H2. */
    private void fusionStats(float[] lum7, int n) {
        int ns = (n + 6) / 7;
        float[] s = lum7.clone();
        Arrays.sort(s);
        float hi = Math.max(1e-4f, s[(int) (ns * 0.995)]), med = Math.max(1e-6f, s[ns / 2]);
        float g0v = (float) (FUSE_HI / hi);
        lightOk = false;
        if (lightRule()) {
            // #63 LIGHT RULE (user 2026-12-10; V0.203 dev07: HDR+ default, bench -DlightRule=false = old): rendered as ONE long exposure of the
            // collected light (N frames = N x the light): the brightest LIGHT_PCT % goes to LIGHT_WHITE when
            // that long exposure would reach white (N x b >= 1), else as far as the light goes (N x b)
            float b = Math.max(1e-5f, s[Math.min(ns - 1, (int) (ns * (1 - LIGHT_PCT / 100)))]);
            double nEff = 1;
            if (devWsum != null && devWsum.length == n) {
                float[] ws = new float[ns];
                for (int i = 0, j = 0; j < ns; i += 7, j++) ws[j] = devWsum[i];
                Arrays.sort(ws);
                nEff = Math.max(1, ws[ns / 2]);
            }
            double need = LIGHT_WHITE / b;
            lightOk = need <= nEff;
            // the brightest part already reaches white (lamps, sky): nothing to stretch, the fusion's own gain stays
            if (b < 1) g0v = (float) Math.min(need, nEff);
            fuseDarkLog = String.format(java.util.Locale.US, ", LIGHT RULE: brightest %.3f of white, needs x%.2f, "
                    + "collected x%.2f (frames) -> gain %.2f%s", b, need, nEff, g0v, lightOk ? " (enough light)" : " (short)");
        }
        double boost = FUSE_TARGET / (med * g0v);
        if (nightLiftOn()) boost = nightLift(boost, s, ns, med, hi, g0v, n);
        double lift = 1;
        if (Boolean.getBoolean("fuseLift") && devWsum != null && refNoiseS > 0 && devWsum.length == n) {
            float dark = s[(int) (ns * DARK_P)];
            if (dark > 1e-7f) {
                double want = DARK_TARGET / (dark * g0v * boost);
                if (want > 1.2) {
                    // merge weight around the dark level (pixels between the 5 % and 15 % points)
                    float lo = s[(int) (ns * 0.05)], hi2 = s[(int) (ns * 0.15)];
                    float[] wl = new float[ns];
                    int nw = 0;
                    for (int j = 0; j < ns && nw < ns; j++) if (lum7[j] >= lo && lum7[j] <= hi2) wl[nw++] = devWsum[7 * j];
                    double wd = 1;
                    if (nw > 100) {
                        Arrays.sort(wl, 0, nw);
                        wd = Math.max(1, wl[nw / 2]);
                    }
                    double snr = dark / Math.sqrt((refNoiseS * dark + refNoiseO) / wd);
                    double f = Math.min(1, Math.max(0, (snr - DARK_SNR_LO) / (DARK_SNR_HI - DARK_SNR_LO)));
                    lift = Math.pow(Math.min(want, DARK_MAX), f);
                    fuseDarkLog = String.format(java.util.Locale.US, ", shadow lift x%.1f (dark %.5f, weight %.0f, SNR %.1f)",
                            lift, dark, wd, snr);
                }
            }
        }
        boost *= lift;
        statMed = med;
        statHi = hi;
        int nev = boost <= 1.5 ? 1 : Math.min(FUSE_MAX, 1 + (int) Math.ceil(Math.log(boost) / Math.log(4)));
        float stepv = nev > 1 ? (float) Math.pow(boost, 1.0 / (nev - 1)) : 1f;
        if (shared != null) {                        // the master's synthetic exposures
            g0v = shared.g0;
            nev = shared.ne;
            stepv = shared.step;
            boost = Math.pow(stepv, nev - 1);
        }
        fuseG0 = g0v;
        fuseNe = nev;
        fuseStep = stepv;
        if (shared == null && toneLink != null) {    // V0.203 dev17: master - the early part before the fusion
            Tone t = new Tone();
            for (int i = 0; i < 4; i++) t.wb[i] = wbOwn[i] * calOfWb(i);
            System.arraycopy(ccm, 0, t.ccm, 0, 9);
            t.g0 = g0v;
            t.step = stepv;
            t.ne = nev;
            t.early = true;
            long mh = toneLink.masterNowNs();
            toneLink.publishEarly(t);
            earlyNote = String.format(java.util.Locale.US, ", #68i early rendering sent %d ms after the develop start (at %s)",
                    now() - dvT0, wall()) + "; master clock (s): handed over " + mt(mh) + ", sent ";
            earlySentPending = true;
        }
        fsG0 = g0v;
        fsNe = nev;
        fsStep = stepv;
        fsBoost = boost;
        fsReady = true;
    }

    /** Step 2's per-pixel level: black / white, white balance (soft knee where the first channel clips), shading. */
    private float levelOf(float raw, int p, int x, float[] sr) {
        float v = (raw - black[p]) / (white - black[p]) * gain[p];
        float k0 = 0.85f * minGain;
        if (v > k0) v = k0 + 0.15f * minGain * (float) Math.tanh((v - k0) / (0.15f * minGain));
        if (sr != null) v *= shadeGain(sr, p, x);
        return v;
    }

    /** Step 3's luminance of one quad (linear sRGB; + the brightest channel, #63). */
    private float lumOf(float r, float g, float b) {
        float lr = ccm[0] * r + ccm[1] * g + ccm[2] * b;
        float lg = ccm[3] * r + ccm[4] * g + ccm[5] * b;
        float lb = ccm[6] * r + ccm[7] * g + ccm[8] * b;
        float lu = Math.max(0, 0.2126f * lr + 0.7152f * lg + 0.0722f * lb);
        // #63 (V0.203 dev02, bench -DfuseMax=0 = old): the fusion sees the brightest channel too - a saturated
        // colour (yellow labels in lamp light) got the gain of its luminance: red > 1, text gone
        if (FUSE_CHMAX > 0) lu += FUSE_CHMAX * (Math.max(lu, Math.max(lr, Math.max(lg, lb))) - lu);
        return lu;
    }

    private float[] lum7(float[] lum) {
        float[] l = new float[(lum.length + 6) / 7];
        for (int j = 0; j < l.length; j++) l[j] = lum[7 * j];
        return l;
    }

    /** V0.210 dev10 (#68i-e): lum[7 j] from the merged data BEFORE steps 1 - 3 (same code: the same values). */
    private float[] lum7Raw(float[] m, int fr, int fb, int fg1, int fg2) {
        final int n = W2 * H2;
        final float[] l = new float[(n + 6) / 7];
        IntStream.range(0, H2).parallel().forEach(qy -> {
            int i0 = qy * W2, first = (7 - i0 % 7) % 7;
            if (first >= W2) return;
            float[] s0 = shadingAt(shading, 2 * qy), s1 = shadingAt(shading, 2 * qy + 1);
            for (int qx = first; qx < W2; qx += 7) {
                int o = 2 * qy * W + 2 * qx;
                float r = lev(m, o, fr, qx, s0, s1), b = lev(m, o, fb, qx, s0, s1);
                float g = (lev(m, o, fg1, qx, s0, s1) + lev(m, o, fg2, qx, s0, s1)) / 2;
                l[(i0 + qx) / 7] = lumOf(r, g, b);
            }
        });
        return l;
    }

    private float lev(float[] m, int o, int p, int qx, float[] s0, float[] s1) {
        return levelOf(m[o + (p / 2) * W + p % 2], p, 2 * qx + p % 2, p / 2 == 0 ? s0 : s1);
    }

    // V0.210 dev07 (#68i-a): the fusion statistics (exposures g0 / ne / step) + the master's early rendering are done
    // right after the luminance (before the tone ratio and the SNR map): the camera phones wait less. Same values.
    private boolean fsReady;
    private float fsG0, fsStep;
    private int fsNe;
    private double fsBoost;

    private float[] fuseGainFusion(float[] lum, int w, int h) {
        if (!fsReady) fusionStats(lum7(lum), lum.length);
        fsReady = false;
        float g0v = fsG0, stepv = fsStep;
        int nev = fsNe;
        double boost = fsBoost;
        float[] gm = new float[w * h];
        final float g0 = g0v;
        if (nev <= 1) {                              // low contrast: one exposure is enough
            Arrays.fill(gm, g0);
            fuseLog = String.format(java.util.Locale.US, ", fusion 1 exposure (gain %.2f)", g0);
            return gm;
        }
        final int ne = nev;
        final float step = stepv;
        final float[] gk = new float[ne];
        for (int k = 0; k < ne; k++) gk[k] = g0 * (float) Math.pow(step, k);
        final float inv2s2 = 1f / (2 * FUSE_SIGMA * FUSE_SIGMA);
        final float gmax = gk[ne - 1], eps = 2f / (white - black[0]);
        final String fNote = String.format(java.util.Locale.US, ", fusion %d exposures, %.1f EV (gain %.2f .. %.2f)",
                ne, Math.log(boost) / Math.log(2), g0, gmax);
        float[] gpuGm = null;
        dvLap("fusion setup");
        if (fz != null && w == W2 && h == H2) {       // V0.210 dev02 (#68)
            long t = now();
            try {
                gpuGm = fusePyrGpu(gk, ne, inv2s2, gmax, eps, w, h);
                fzMs += now() - t;
                if (!fzCheck) {
                    System.arraycopy(gpuGm, 0, gm, 0, gm.length);
                    fuseLog = fNote;
                    return gm;
                }
            } catch (Throwable e) {
                gpuGm = null;
                fuseGpuFail("fusion", e);
            }
        }
        // well-exposedness weights, normalised
        final float[][] wt = new float[ne][w * h];
        IntStream.range(0, h).parallel().forEach(y -> {
            for (int x = 0; x < w; x++) {
                int i = y * w + x;
                float sum = 0;
                for (int k = 0; k < ne; k++) {
                    float v = gam(Math.min(1f, lum[i] * gk[k])) - 0.5f;
                    float wv = (float) Math.exp(-v * v * inv2s2) + 1e-6f;
                    wt[k][i] = wv;
                    sum += wv;
                }
                for (int k = 0; k < ne; k++) wt[k][i] /= sum;
            }
        });
        // Laplacian pyramid blending
        int levels = 1;
        for (int lw = w, lh = h; Math.min(lw, lh) > 16; lw = (lw + 1) / 2, lh = (lh + 1) / 2) levels++;
        int[] lw = new int[levels], lh = new int[levels];
        lw[0] = w;
        lh[0] = h;
        for (int l = 1; l < levels; l++) {
            lw[l] = (lw[l - 1] + 1) / 2;
            lh[l] = (lh[l - 1] + 1) / 2;
        }
        float[][] res = new float[levels][];
        for (int l = 0; l < levels; l++) res[l] = new float[lw[l] * lh[l]];
        for (int k = 0; k < ne; k++) {
            final float g = gk[k];
            float[] v = new float[w * h];
            IntStream.range(0, h).parallel().forEach(y -> {
                for (int x = 0; x < w; x++) v[y * w + x] = gam(Math.min(1f, lum[y * w + x] * g));
            });
            float[] gv = v, gw = wt[k];
            for (int l = 0; l < levels; l++) {
                float[] nv = null, nw = null;
                float[] lap;
                if (l < levels - 1) {
                    nv = down2(gv, lw[l], lh[l]);
                    nw = down2(gw, lw[l], lh[l]);
                    float[] u = up2(nv, lw[l + 1], lh[l + 1], lw[l], lh[l]);
                    lap = u;
                    final float[] fg = gv;
                    IntStream.range(0, lap.length).parallel().forEach(i -> u[i] = fg[i] - u[i]);   // #68c: all cores
                } else {
                    lap = gv;
                }
                final float[] r = res[l], fw = gw, fl = lap;
                IntStream.range(0, r.length).parallel().forEach(i -> r[i] += fw[i] * fl[i]);
                gv = nv;
                gw = nw;
            }
            wt[k] = null;
        }
        float[] o = res[levels - 1];
        for (int l = levels - 2; l >= 0; l--) {
            float[] u = up2(o, lw[l + 1], lh[l + 1], lw[l], lh[l]);
            final float[] rl = res[l];
            IntStream.range(0, u.length).parallel().forEach(i -> u[i] += rl[i]);     // #68c
            o = u;
        }
        final float[] fo = o;
        IntStream.range(0, h).parallel().forEach(y -> {
            for (int x = 0; x < w; x++) {
                int i = y * w + x;
                float lo = degam(Math.min(1f, Math.max(0f, fo[i])));
                gm[i] = Math.min(gmax, lo / Math.max(lum[i], eps));
            }
        });
        fuseLog = fNote;
        if (gpuGm != null) fzCmp("fusion", gpuGm, gm, 1e-3f);
        return gm;
    }

    /** V0.210 dev02 (#68): the weights + Laplacian pyramid + gain of fuseGainFusion on the GPU (gain left in fzG). */
    private float[] fusePyrGpu(float[] gk, int ne, float inv2s2, float gmax, float eps, int w, int h) {
        int levels = 1;
        for (int lw = w, lh = h; Math.min(lw, lh) > 16; lw = (lw + 1) / 2, lh = (lh + 1) / 2) levels++;
        int[] lw = new int[levels], lh = new int[levels];
        lw[0] = w;
        lh[0] = h;
        for (int l = 1; l < levels; l++) {
            lw[l] = (lw[l - 1] + 1) / 2;
            lh[l] = (lh[l - 1] + 1) / 2;
        }
        int[] res = new int[levels];
        for (int l = 0; l < levels; l++) {
            res[l] = fz.plane(lw[l], lh[l]);
            fz.fill(res[l], 0f);
        }
        for (int k = 0; k < ne; k++) {
            int gv = fz.plane(w, h), gw = fz.plane(w, h);
            fz.fuseVW(fzL, gv, gw, gk, ne, k, inv2s2);
            for (int l = 0; l < levels; l++) {
                int nv = -1, nw = -1;
                if (l < levels - 1) {
                    nv = fz.plane(lw[l + 1], lh[l + 1]);
                    nw = fz.plane(lw[l + 1], lh[l + 1]);
                    fz.down2(gv, nv);
                    fz.down2(gw, nw);
                }
                fz.lapAcc(res[l], gw, gv, nv);
                fz.free(gv);
                fz.free(gw);
                gv = nv;
                gw = nw;
            }
        }
        int o = res[levels - 1];
        for (int l = levels - 2; l >= 0; l--) {
            int u = fz.plane(lw[l], lh[l]);
            fz.upAdd(o, res[l], u);
            fz.free(o);
            fz.free(res[l]);
            o = u;
        }
        if (fzG < 0) fzG = fz.plane(w, h);
        fz.fuseGm(o, fzL, fzG, gmax, eps);
        fz.free(o);
        float[] out = new float[w * h];
        fz.get(fzG, out);
        return out;
    }

    /** Pyramid reduce: [1 2 1]^2 / 16 blur at the even pixels -> ((w+1)/2) x ((h+1)/2). */
    private static float[] down2(float[] a, int w, int h) {
        int w2 = (w + 1) / 2, h2 = (h + 1) / 2;
        float[] o = new float[w2 * h2];
        IntStream.range(0, h2).parallel().forEach(y -> {
            int y0 = Math.max(0, 2 * y - 1), y1 = 2 * y, y2 = Math.min(h - 1, 2 * y + 1);
            for (int x = 0; x < w2; x++) {
                int x0 = Math.max(0, 2 * x - 1), x1 = Math.min(w - 1, 2 * x), x2 = Math.min(w - 1, 2 * x + 1);
                int yy1 = Math.min(h - 1, y1);
                float s = a[y0 * w + x0] + 2 * a[y0 * w + x1] + a[y0 * w + x2]
                        + 2 * (a[yy1 * w + x0] + 2 * a[yy1 * w + x1] + a[yy1 * w + x2])
                        + a[y2 * w + x0] + 2 * a[y2 * w + x1] + a[y2 * w + x2];
                o[y * w2 + x] = s / 16;
            }
        });
        return o;
    }

    /** Pyramid expand: bilinear from (w2 x h2) at the even pixels to (w x h). */
    private static float[] up2(float[] a, int w2, int h2, int w, int h) {
        float[] o = new float[w * h];
        IntStream.range(0, h).parallel().forEach(y -> {
            float fy = Math.min(h2 - 1.001f, y * 0.5f);
            int y0 = (int) fy;
            float ay = fy - y0;
            for (int x = 0; x < w; x++) {
                float fx = Math.min(w2 - 1.001f, x * 0.5f);
                int x0 = (int) fx;
                float ax = fx - x0;
                int i = y0 * w2 + x0;
                int x1 = Math.min(w2 - 1, x0 + 1), y1 = Math.min(h2 - 1, y0 + 1);
                o[y * w + x] = (a[i] * (1 - ax) + a[y0 * w2 + x1] * ax) * (1 - ay)
                        + (a[y1 * w2 + x0] * (1 - ax) + a[y1 * w2 + x1] * ax) * ay;
            }
        });
        return o;
    }

    // ------------------------------------------------------------------ tools

    /** Half-resolution green (mean of the two greens of each quad, black removed). */
    private float[] greenHalf(Raw r) {
        float[] g = new float[W2 * H2];
        int g1 = -1, g2 = -1;
        for (int i = 0; i < 4; i++) {
            if (color[i] == 1) {
                if (g1 < 0) g1 = i;
                else g2 = i;
            }
        }
        final int a = g1, b = g2;
        final float bk = (black[a] + black[b]) / 2;
        IntStream.range(0, H2).parallel().forEach(y -> {
            for (int x = 0; x < W2; x++) {
                g[y * W2 + x] = (r.get(2 * y + a / 2, 2 * x + a % 2) + r.get(2 * y + b / 2, 2 * x + b % 2)) / 2f - bk;
            }
        });
        return g;
    }

    /** Gaussian-like blur: three running-sum box passes per direction (O(1) per pixel). */
    static final float GAIN_SMOOTH = Float.parseFloat(System.getProperty("gainSmooth", "0"));   // #63 test: sigma, 0 = off
    static final float GAIN_EDGE = Float.parseFloat(System.getProperty("gainEdge", "1"));      // #63 test: EV where edges keep their gain

    /**
     * #63 test: small details (pen strokes on a label, 0.5 EV darker than around) got a larger fusion
     * gain than their surroundings - lifted like a shadow, the text faded. The gain is smoothed (log,
     * Gaussian sigma) where the pixel differs from its surroundings by less than GAIN_EDGE..2x EV;
     * big edges (lamp / dark wall) keep their own gain (no halos).
     */
    private static void smoothGain(float[] gm, float[] lum, int w, int h) {
        float[] lg = new float[gm.length], ll = new float[gm.length];
        for (int i = 0; i < gm.length; i++) {
            lg[i] = (float) Math.log(Math.max(1e-6f, gm[i]));
            ll[i] = (float) Math.log(Math.max(1e-6f, lum[i]));
        }
        float[] bg = gauss(lg, w, h, GAIN_SMOOTH), bl = gauss(ll, w, h, GAIN_SMOOTH);
        final double ln2 = Math.log(2);
        for (int i = 0; i < gm.length; i++) {
            float d = (float) (Math.abs(ll[i] - bl[i]) / ln2);
            float a = Math.max(0f, Math.min(1f, (d - GAIN_EDGE) / GAIN_EDGE));   // 0 smooth .. 1 own
            gm[i] = (float) Math.exp(bg[i] + (lg[i] - bg[i]) * a);
        }
    }

    private static float[] gauss(float[] in, int w, int h, float sigma) {
        int r = Math.max(1, Math.round(sigma * 0.8f));
        float[] a = in.clone(), b = new float[in.length];
        for (int pass = 0; pass < 3; pass++) {
            boxH(a, b, w, h, r);
            boxV(b, a, w, h, r);
        }
        return a;
    }

    private static void boxH(float[] in, float[] out, int w, int h, int r) {
        float n = 2 * r + 1;
        IntStream.range(0, h).parallel().forEach(y -> {
            int o = y * w;
            float s = 0;
            for (int i = -r; i <= r; i++) s += in[o + Math.min(w - 1, Math.max(0, i))];
            for (int x = 0; x < w; x++) {
                out[o + x] = s / n;
                s += in[o + Math.min(w - 1, x + r + 1)] - in[o + Math.max(0, x - r)];
            }
        });
    }

    /**
     * V0.210 dev01 (#68a): the vertical passes run over strips of STRIP columns, row by row (memory in order); the
     * old pass went column by column (a cache miss per pixel). Every column keeps its own running sum in the same
     * order as before: the result is bit-identical.
     */
    static final int STRIP = 64;

    private static void boxV(float[] in, float[] out, int w, int h, int r) {
        float n = 2 * r + 1;
        IntStream.range(0, (w + STRIP - 1) / STRIP).parallel().forEach(st -> {
            int x0 = st * STRIP, m = Math.min(w, x0 + STRIP) - x0;
            float[] s = new float[m];
            for (int i = -r; i <= r; i++) {
                int row = Math.min(h - 1, Math.max(0, i)) * w + x0;
                for (int k = 0; k < m; k++) s[k] += in[row + k];
            }
            for (int y = 0; y < h; y++) {
                int o = y * w + x0, ia = Math.min(h - 1, y + r + 1) * w + x0, ib = Math.max(0, y - r) * w + x0;
                for (int k = 0; k < m; k++) {
                    out[o + k] = s[k] / n;
                    s[k] += in[ia + k] - in[ib + k];
                }
            }
        });
    }

    private static float[] erode3(float[] in, int w, int h) {
        float[] out = new float[in.length];
        IntStream.range(0, h).parallel().forEach(y -> {
            for (int x = 0; x < w; x++) {
                float m = Float.MAX_VALUE;
                for (int dy = -1; dy <= 1; dy++) {
                    int yy = Math.min(h - 1, Math.max(0, y + dy));
                    for (int dx = -1; dx <= 1; dx++) {
                        int xx = Math.min(w - 1, Math.max(0, x + dx));
                        m = Math.min(m, in[yy * w + xx]);
                    }
                }
                out[y * w + x] = m;
            }
        });
        return out;
    }

    private static float[] down(float[] in, int w, int h, int f) {
        int w2 = w / f, h2 = h / f;
        float[] out = new float[w2 * h2];
        IntStream.range(0, h2).parallel().forEach(y -> {
            for (int x = 0; x < w2; x++) {
                float s = 0;
                for (int dy = 0; dy < f; dy++) for (int dx = 0; dx < f; dx++) s += in[(y * f + dy) * w + x * f + dx];
                out[y * w2 + x] = s / (f * f);
            }
        });
        return out;
    }

    /** Per-tile shift (half-res px) of g relative to ref: int[ty][tx][2]. */
    private int[][][] align(float[] ref, float[] g) {
        return align(ref, g, 0f, null);
    }

    /**
     * Per-tile shift of g relative to ref. A tile keeps the global shift unless its own search is
     * clearly better (> 3 % less difference: flat or noise-only tiles have no reliable minimum) and
     * the reference tile has signal (mean >= minSig; a black reference tile is pure noise - random
     * shifts there doubled text in the longer frames). reliable[ty][tx] (if given): own tile shift.
     */
    final int[] globalShift = new int[2];   // last align(): global shift (bench diagnostics)
    double globalGain;                      // last align(): error reduction of the refined global shift
    static final double GLOBAL_BETTER = Double.parseDouble(System.getProperty("globalBetter", "0.97"));

    private int[][][] align(float[] ref, float[] g, float minSig, boolean[][] reliable) {
        // global: 1/8 of the half-res image, +/-6 px there (+/-48 half-res px)
        final int f = 8, ws = W2 / f, hs = H2 / f;
        float[] rs = down(ref, W2, H2, f), gs = down(g, W2, H2, f);
        int bestY = 0, bestX = 0;
        double best = Double.MAX_VALUE;
        for (int sy = -6; sy <= 6; sy++) {
            for (int sx = -6; sx <= 6; sx++) {
                double e = 0;
                int n = 0;
                for (int y = 8; y < hs - 8; y++) {
                    for (int x = 8; x < ws - 8; x++) {
                        e += Math.abs(rs[y * ws + x] - gs[(y + sy) * ws + x + sx]);
                        n++;
                    }
                }
                e /= n;
                if (e < best) {
                    best = e;
                    bestY = sy;
                    bestX = sx;
                }
            }
        }
        int gy0 = bestY * f, gx0 = bestX * f;
        if ((!astro || Boolean.getBoolean("astroGlobal")) && !Boolean.getBoolean("oldGlobal")) {   // (astro: 2 s after the tap, stars move: unchanged)
            // REFINE the global shift to whole quads (item 7, 2026-11-17): the coarse search above
            // has steps of 8 quads, so a tap on the tripod (3-4 quads) gave 0 - the dark tiles kept 0
            // while the textured ones hit their +-SEARCH limit at -3: a shift field 0 .. -3 blended
            // across the tiles misaligned a longer frame at a paper edge (dotted coloured edge).
            // Full half-res, every 4th pixel, +-R around the coarse result.
            final int R = 8, st = Integer.getInteger("globalStep", 8), cy = gy0, cx = gx0;
            final double[] err = new double[(2 * R + 1) * (2 * R + 1)];
            IntStream.range(0, err.length).parallel().forEach(c -> {
                int sy = cy + c / (2 * R + 1) - R, sx = cx + c % (2 * R + 1) - R;
                double e = 0;
                int n = 0;
                for (int y = 64; y < H2 - 64; y += st) {
                    int yy = y + sy;
                    if (yy < 0 || yy >= H2) continue;
                    for (int x = 64; x < W2 - 64; x += st) {
                        int xx = x + sx;
                        if (xx < 0 || xx >= W2) continue;
                        e += Math.abs(ref[y * W2 + x] - g[yy * W2 + xx]);
                        n++;
                    }
                }
                err[c] = n > 0 ? e / n : Double.MAX_VALUE;
            });
            int bc = 0;
            for (int c = 1; c < err.length; c++) if (err[c] < err[bc]) bc = c;
            // only when clearly better than the coarse result (like the tiles): in a noise-only
            // astro sky the minimum is flat and a noise dip gave -1,2 quads on a tripod
            int c0 = R * (2 * R + 1) + R;
            globalGain = err[c0] > 0 ? 1 - err[bc] / err[c0] : 0;
            if (err[bc] <= err[c0] * GLOBAL_BETTER) {
                gy0 = cy + bc / (2 * R + 1) - R;
                gx0 = cx + bc % (2 * R + 1) - R;
            }
        }
        final int gy = gy0, gx = gx0;
        globalShift[0] = gy;
        globalShift[1] = gx;
        final int ty = H2 / TILE, tx = W2 / TILE;
        int[][][] sh = new int[ty][tx][2];
        IntStream.range(0, ty * tx).parallel().forEach(t -> {
            int i = t / tx, j = t % tx;
            double be = Double.MAX_VALUE, eg = 0, sum = 0;
            int by = gy, bx = gx;
            for (int y = 0; y < TILE; y += 2) {               // tile signal + error at the global shift
                int ry = i * TILE + y, yy = Math.min(H2 - 1, Math.max(0, ry + gy));
                for (int x = 0; x < TILE; x += 2) {
                    int rx = j * TILE + x, xx = Math.min(W2 - 1, Math.max(0, rx + gx));
                    sum += ref[ry * W2 + rx];
                    eg += Math.abs(ref[ry * W2 + rx] - g[yy * W2 + xx]);
                }
            }
            if (sum / (TILE * TILE / 4.0) < minSig) {
                sh[i][j][0] = gy;
                sh[i][j][1] = gx;
                return;
            }
            for (int sy = gy - SEARCH; sy <= gy + SEARCH; sy++) {
                for (int sx = gx - SEARCH; sx <= gx + SEARCH; sx++) {
                    double e = 0;
                    for (int y = 0; y < TILE; y += 2) {
                        int ry = i * TILE + y, yy = Math.min(H2 - 1, Math.max(0, ry + sy));
                        for (int x = 0; x < TILE; x += 2) {
                            int rx = j * TILE + x, xx = Math.min(W2 - 1, Math.max(0, rx + sx));
                            e += Math.abs(ref[ry * W2 + rx] - g[yy * W2 + xx]);
                        }
                    }
                    if (e < be) {
                        be = e;
                        by = sy;
                        bx = sx;
                    }
                }
            }
            if (be > eg * 0.97) {                             // not clearly better: the global shift
                by = gy;
                bx = gx;
            } else if (reliable != null) {
                reliable[i][j] = true;
            }
            sh[i][j][0] = by;
            sh[i][j][1] = bx;
        });
        return sh;
    }

    // tolerances tuned on the bench (2026-11-16): 2/4 sigma (Google-like) rejected too much for us - we
    // have ONE short reference (Google: ~12), so a rejected longer frame leaves only that frame's
    // noise (coloured speckles near the image edge of a handheld Auto HDR); 6/12 sigma + 2x local
    // structure keeps the per-pixel decision (no blocky edges) without the speckles
    static final double ROB_LO = Double.parseDouble(System.getProperty("robLo", "6.0"));   // robustness: sigma of the mean difference
    static final double ROB_HI = Double.parseDouble(System.getProperty("robHi", "12.0"));
    static final boolean CLIP_PIXEL = Boolean.getBoolean("clipPixel");   // step 4 test switch
    // ITEM 34 (V0.106): NIGHT averaging of equal frames (people): stricter - a moving mouth / hand passed
    // the 6/12 sigma + 2x structure test (a face's local structure is large); there the reference alone
    // (a bit noisier, but sharp). Set by PhotoBurst for the JPEG / RAW Night mode.
    static volatile boolean nightLook;
    // HDR+ (#63 phase 1): equal stream frames like Night -> the same strict motion test (a moving mouth
    // keeps the reference), but the normal look; no blobs / regions (every frame has the same exposure)
    static volatile boolean plusMode;
    static final double NIGHT_ROB_LO = Double.parseDouble(System.getProperty("nightRobLo", "3.0"));
    static final double NIGHT_ROB_HI = Double.parseDouble(System.getProperty("nightRobHi", "6.0"));
    static final double NIGHT_ROB_STRUCT = Double.parseDouble(System.getProperty("nightRobStruct", "0.5"));
    // HDR+ (#63, V0.203 dev03): a fast head moved beyond the tile search (+-3) already one frame after T;
    // with 0.5 x the local structure tolerated, those frames were averaged (soft face, faint label text).
    // 0.1: the face nearly as sharp as the reference alone, static parts still averaged (#7 tripod)
    static final double PLUS_ROB_STRUCT = Double.parseDouble(System.getProperty("plusRobStruct", "0.1"));

    static double robLo() {
        return nightLook || plusMode ? NIGHT_ROB_LO : ROB_LO;
    }

    static double robHi() {
        return nightLook || plusMode ? NIGHT_ROB_HI : ROB_HI;
    }

    static double robStruct() {
        return plusMode ? PLUS_ROB_STRUCT : nightLook ? NIGHT_ROB_STRUCT : ROB_STRUCT;
    }
    static final double ROB_STRUCT = Double.parseDouble(System.getProperty("robStruct", "2.0"));   // share of the local structure variance tolerated



    /**
     * Alignment of a longer frame (reference units, clamped at its clip level cg): to the reference
     * where it has detail, else chained to the previous longer frame. Own method: the clamped copies
     * (3 x 16 MB) are freed on return (memory, 2026-11-17).
     */
    private int[][][] alignLong(float[] refG, float[] g, float cg, float[] prevLong, float prevLongR,
                                int[][][] prevSh, StringBuilder lg) {
        int[][][] sh;
        float[] ra = new float[refG.length], ga = new float[g.length];
        for (int i = 0; i < g.length; i++) {
            ra[i] = Math.min(refG[i], cg);
            ga[i] = Math.min(g[i], cg);
        }
        boolean[][] relRef = new boolean[H2 / TILE][W2 / TILE];
        // the first longer frame: tile alignment to the reference wherever it has some
        // detail (the bright parts, where its data meets the reference's: lamp rim, wood)
        sh = align(ra, ga, prevLong == null ? ALIGN_MIN_FIRST : ALIGN_MIN, relRef);
        if (prevLong != null) {
            // where the reference is too dark: align to the previous longer frame (plenty of
            // signal there) and add its shift -> all longer frames lie exactly on each other
            float[] pa = new float[g.length];
            for (int i = 0; i < g.length; i++) {
                pa[i] = Math.min(prevLong[i], cg);
            }
            int[][][] shRel = align(pa, ga, ALIGN_MIN / prevLongR, null);
            int nChain = 0;
            for (int i = 0; i < sh.length; i++) {
                for (int j = 0; j < sh[0].length; j++) {
                    if (relRef[i][j]) continue;
                    sh[i][j][0] = prevSh[i][j][0] + shRel[i][j][0];
                    sh[i][j][1] = prevSh[i][j][1] + shRel[i][j][1];
                    nChain++;
                }
            }
            lg.append(String.format(java.util.Locale.US, " [%s %d%%]", LONG_REF ? "to-first" : "chain", 100 * nChain / (sh.length * sh[0].length)));
        }
        return sh;
    }

    /**
     * Per-pixel robustness weights of frame k (STEP 3) - its own method so that its temporary planes
     * (~120 MB: colour planes, 3x3 means, masks) are freed on return (memory: the phone allows 512 MB,
     * the merge of 4 frames ran out, 2026-11-17).
     */
    // the GPU of a photo whose develop never ran (failure): closed when the next merge starts
    private static Gpu openGpu;

    /**
     * V0.210 dev05 (#68e-b): the GPU created on its own thread (EGL context current there, released at the end: the
     * merge thread takes it with makeCurrent). Registered as openGpu at once, so a merge that fails before it is
     * taken still closes it (closeStaleGpu).
     */
    private static final class GpuStart extends Thread {
        private final GpuFactory f;
        private final int w, h, tile;
        private final float[] blk;
        private final int[] ds;
        private volatile Gpu g;
        private volatile Throwable err;
        volatile long ms;

        GpuStart(GpuFactory f, int w, int h, int tile, float[] blk, int[] ds) {
            super("gpu-start");
            this.f = f;
            this.w = w;
            this.h = h;
            this.tile = tile;
            this.blk = blk.clone();
            this.ds = ds;
            start();
        }

        @Override public void run() {
            long t = System.nanoTime();
            try {
                Gpu c = f.create(w, h, tile, blk, ds);
                synchronized (MergeCore.class) {
                    openGpu = c;
                }
                g = c;
                c.releaseCurrent();
            } catch (Throwable e) {
                err = e;
            }
            ms = (System.nanoTime() - t) / 1_000_000;
        }

        Gpu await() throws Throwable {
            join();
            if (err != null) {
                Gpu c = g;
                if (c != null) {
                    synchronized (MergeCore.class) {
                        if (openGpu == c) openGpu = null;
                    }
                    try {
                        c.close();
                    } catch (Throwable ignored) {
                    }
                }
                throw err;
            }
            return g;
        }
    }

    private void closeGpu() {
        if (gpu != null) {
            try {
                gpu.close();
            } catch (Throwable ignored) {
            }
            synchronized (MergeCore.class) {
                if (openGpu == gpu) openGpu = null;
            }
            gpu = null;
        }
    }

    private static void closeStaleGpu() {
        Gpu g;
        synchronized (MergeCore.class) {
            g = openGpu;
            openGpu = null;
        }
        if (g != null) {
            try {
                g.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** The 2x2 positions of R, G1, G2, B (quadPlanes order). */
    private int[] bayerOrder() {
        int pr = 0, pb = 0, g1 = -1, g2 = -1;
        for (int i = 0; i < 4; i++) {
            if (color[i] == 0) pr = i;
            else if (color[i] == 2) pb = i;
            else if (g1 < 0) g1 = i;
            else g2 = i;
        }
        return new int[]{pr, g1, g2, pb};
    }

    private float[] robustWeights(Raw r, int[][][] sh, float rk, int k, int refIdx, boolean isLong, float clipG,
                                  float gbk, float[][] refPl, StringBuilder lg) {
        return robustWeightsCpu(r, sh, rk, k, refIdx, isLong, clipG, gbk, refPl, lg);
    }

    // GPU planes of the pre-steps (GpuRobust AUX): reference green, frame green, previous longer
    // frame, chain frame
    static final int GP_REF = 7, GP_G = 8, GP_PREV = 9, GP_CHAIN = 10;

    /** Result of a frame's pre-steps (fixes, green, ratio, alignment). */
    private static final class Pre {
        Raw r;
        float[] g;
        float rk = 1f;
        int[][][] sh;
        int[] blackAdd = new int[4];
        int warm;
        long tRead, tAlign;
    }

    private static final class PreState {
        float[] chainG;
        float chainR = 1f;
        float[] prevLong;
        float prevLongR = 1f;
        int[][][] prevSh;
        float[] firstLong;          // L2 bench (LONG_REF): the first long frame (reference units) + its shifts
        int[][][] firstSh;
        float[] longTarget;         // ... resampled into the reference geometry, blurred (sub-pixel target)
    }

    private static final class GPreState {
        int chainP = GP_REF;
        float chainR = 1f;
        boolean havePrev;
        float prevLongR = 1f;
        int[][][] prevSh;
    }

    /** The CPU pre-steps of frame k (the merge loop as before). */
    private Pre cpuPreFrame(Frames frames, int k, short[] buf, boolean bufRead, float[] expRatio, float[] refG,
                            PreState st, StringBuilder lg, StringBuilder blackLog, int[] warmBox) {
        Pre p = new Pre();
        long ts = now();
        if (!bufRead) frames.read(k, buf);
        p.warm = fixWarm(buf, k);
        warmBox[0] += p.warm;
        p.blackAdd = fixBlack(buf, k, blackLog);
        Raw r = new Raw(buf);
        final float[] g = greenHalf(r);
        float rNom = expRatio != null && expRatio[k] > 1.2f ? expRatio[k] : 1f;
        if (rNom > 1f) {
            // the real ratio, measured against the previous frame of the chain (very short
            // exposures deviate from their nominal value: 1/3900 s was 6 % brighter -> the
            // longer frames looked like motion and were rejected in patches)
            float m = measuredRatio(g, st.chainG, 0.82f * white - (black[0] + black[1] + black[2] + black[3]) / 4);
            float rMeas = m > 0 ? st.chainR * m : rNom;
            if (Math.abs(rMeas / rNom - 1) > 0.25f) rMeas = rNom;   // implausible: keep the nominal
            lg.append(String.format(java.util.Locale.US, " [x%.1f->%.1f]", rNom, rMeas));
            st.chainG = g.clone();
            st.chainR = rMeas;
            rNom = rMeas;
        }
        final float rk = rNom;
        final boolean isLong = rk > 1f;
        final float gbk = (black[0] + black[1] + black[2] + black[3]) / 4;
        final float clipLo = 0.82f * white;
        int[][][] sh;
        p.tRead = now() - ts;
        ts = now();
        if (isLong) {
            // to the reference exposure; align on images clamped at the long frame's clip level
            final float cg = (clipLo - gbk) / rk;
            for (int i = 0; i < g.length; i++) g[i] /= rk;
            if (LONG_REF && st.firstLong != null) {
                sh = alignLong(refG, g, cg, st.firstLong, st.prevLongR, st.firstSh, lg);
            } else {
                sh = alignLong(refG, g, cg, st.prevLong, st.prevLongR, st.prevSh, lg);
            }
            st.prevLong = g.clone();
            st.prevLongR = rk;
            st.prevSh = sh;
            if (LONG_REF && st.firstLong == null) {
                st.firstLong = st.prevLong;
                st.firstSh = sh;
                st.longTarget = gauss(warpInt(g, sh), W2, H2, 1f);
            }
        } else {
            sh = align(refG, g);
        }
        if (Boolean.getBoolean("zeroShift")) {            // bench: tripod test, no alignment
            for (int[][] row : sh) for (int[] v : row) { v[0] = 0; v[1] = 0; }
        }
        if (Boolean.getBoolean("shiftStats")) {           // bench: how many tiles are shifted
            int nz = 0, tot = 0;
            for (int[][] row : sh) for (int[] v : row) { tot++; if (v[0] != 0 || v[1] != 0) nz++; }
            lg.append(String.format(java.util.Locale.US, " [shifted tiles %d of %d, global %d,%d gain %.1f%%]", nz, tot,
                    globalShift[0], globalShift[1], 100 * globalGain));
            java.util.Map<String, Integer> hist = new java.util.TreeMap<>();
            for (int[][] row : sh) for (int[] v : row) hist.merge(v[0] + "," + v[1], 1, Integer::sum);
            lg.append(" ").append(hist);
            StringBuilder rows = new StringBuilder(" rows(dy,dx):");
            for (int[][] row : sh) {
                double sy = 0, sx = 0;
                for (int[] v : row) { sy += v[0]; sx += v[1]; }
                rows.append(String.format(java.util.Locale.US, " %.1f,%.1f", sy / row.length, sx / row.length));
            }
            lg.append(rows);
            if (System.getProperty("dbgTile") != null) {     // DBG item 7: shifts around a quad
                String[] q = System.getProperty("dbgTile").split(",");
                int ty = Integer.parseInt(q[0]) / TILE, tx = Integer.parseInt(q[1]) / TILE;
                StringBuilder sb = new StringBuilder(" [tiles around " + ty + "," + tx + ":");
                for (int a2 = Math.max(0, ty - 2); a2 <= Math.min(sh.length - 1, ty + 2); a2++) {
                    sb.append(" |");
                    for (int b2 = Math.max(0, tx - 2); b2 <= Math.min(sh[0].length - 1, tx + 2); b2++)
                        sb.append(' ').append(sh[a2][b2][0]).append(',').append(sh[a2][b2][1]);
                }
                lg.append(sb).append(']');
            }
        }
        p.tAlign = now() - ts;
        p.r = r;
        p.g = g;
        p.rk = rk;
        p.sh = sh;
        return p;
    }

    /**
     * The same pre-steps on the GPU (the frame is uploaded already): the GPU computes the pixel
     * work (block medians, error sums, ratio samples), the decisions stay here, as in the CPU code.
     * lg / blackLog null: check mode (the CPU logs).
     */
    private Pre gpuPreFrame(int k, float[] expRatio, GPreState st, StringBuilder lg, StringBuilder blackLog,
                            int[] warmBox) {
        Pre p = new Pre();
        long ts = now();
        long tl = now();
        long[] fe = frameExposureNs;
        if (!Boolean.getBoolean("noWarmFix") && fe != null && k < fe.length && fe[k] >= WARM_FROM_NS) {
            p.warm = gpu.fixWarm(WARM_ABS, WARM_REL, WARM_NEIGHBOUR);
            if (lg != null) warmBox[0] += p.warm;
        }
        gtWarm += gpuLap(tl);
        tl = now();
        // fixBlack: the 2 % point of the 16x16 block medians per channel
        final int B = 16;
        int bw = W / 2 / B, bh = H / 2 / B;
        if (!Boolean.getBoolean("noBlackFix") && bw >= 4 && bh >= 4) {
            // PRE-TEST (item 25): the fix needs the 2 % point of the block medians below black - 1.5; a
            // block median (128th + 129th value) / 2 is below L for sure with >= 129 values < L, maybe with
            // 128, never with fewer. Too few possible blocks in every channel: no fix - the same result
            // as the full medians, without them (normal frames: always)
            float[] L = new float[4];
            for (int d = 0; d < 4; d++) L[d] = black[d] - 1.5f;
            float[] cb = gpu.blockBelow(bw, bh, L);
            int nb = bw * bh, need = (int) (nb * 0.02) + 1;
            boolean full = false;
            for (int d = 0; d < 4 && !full; d++) {
                int possible = 0;
                for (int i = 0; i < nb; i++) if (cb[d * nb + i] >= 128f) possible++;
                if (possible >= need) full = true;
            }
            float[] med = full ? gpu.blockMedians(bw, bh) : null;
            boolean any = false;
            for (int d = 0; d < 4 && med != null; d++) {
                float[] md = Arrays.copyOfRange(med, d * bw * bh, (d + 1) * bw * bh);
                Arrays.sort(md);
                float zero = md[(int) (md.length * 0.02)];
                float off = black[d] - zero;
                if (off > 1.5f) {
                    p.blackAdd[d] = Math.round(off);
                    any = true;
                }
            }
            if (any) {
                gpu.addBlack(p.blackAdd, white);
                if (blackLog != null) blackLog.append(String.format(java.util.Locale.US, ", frame %d black +%d/%d/%d/%d", k,
                        p.blackAdd[0], p.blackAdd[1], p.blackAdd[2], p.blackAdd[3]));
            }
        }
        gtBlack += gpuLap(tl);
        tl = now();
        gpu.green(GP_G);
        gtGreen += gpuLap(tl);
        tl = now();
        float rNom = expRatio != null && expRatio[k] > 1.2f ? expRatio[k] : 1f;
        if (rNom > 1f) {
            // measuredRatio: the median of g / chain over valid samples
            int step = Math.max(1, W2 * H2 / 400_000);
            int count = (W2 * H2 + step - 1) / step;
            float[] s = gpu.ratioSamples(GP_G, st.chainP, 0.82f * white - (black[0] + black[1] + black[2] + black[3]) / 4,
                    step, count);
            float[] rr = new float[count];
            int nn = 0;
            for (int i = 0; i < count; i++) if (s[i] >= 0) rr[nn++] = s[i];
            float m = 0;
            if (nn >= 2000) {
                Arrays.sort(rr, 0, nn);
                m = rr[nn / 2];
            }
            float rMeas = m > 0 ? st.chainR * m : rNom;
            if (Math.abs(rMeas / rNom - 1) > 0.25f) rMeas = rNom;
            if (lg != null) lg.append(String.format(java.util.Locale.US, " [x%.1f->%.1f]", rNom, rMeas));
            gpu.copyPlane(GP_G, GP_CHAIN);
            st.chainP = GP_CHAIN;
            st.chainR = rMeas;
            rNom = rMeas;
        }
        gtRatio += gpuLap(tl);
        final float rk = rNom;
        final float gbk = (black[0] + black[1] + black[2] + black[3]) / 4;
        p.tRead = now() - ts;
        ts = now();
        int[][][] sh;
        if (rk > 1f) {
            final float cg = (0.82f * white - gbk) / rk;
            gpu.divPlane(GP_G, rk);
            boolean[][] relRef = new boolean[H2 / TILE][W2 / TILE];
            sh = alignGpu(GP_REF, GP_G, cg, st.havePrev ? ALIGN_MIN : ALIGN_MIN_FIRST, relRef);
            if (st.havePrev) {
                int[][][] shRel = alignGpu(GP_PREV, GP_G, cg, ALIGN_MIN / st.prevLongR, null);
                int nChain = 0;
                for (int i = 0; i < sh.length; i++) {
                    for (int j = 0; j < sh[0].length; j++) {
                        if (relRef[i][j]) continue;
                        sh[i][j][0] = st.prevSh[i][j][0] + shRel[i][j][0];
                        sh[i][j][1] = st.prevSh[i][j][1] + shRel[i][j][1];
                        nChain++;
                    }
                }
                if (lg != null) lg.append(String.format(java.util.Locale.US, " [%s %d%%]", LONG_REF ? "to-first" : "chain", 100 * nChain / (sh.length * sh[0].length)));
            }
            // dev08: LONG_REF keeps the FIRST long frame in GP_PREV (+ its shifts): later frames align to it, not chained
            if (!LONG_REF || !st.havePrev) {
                gpu.copyPlane(GP_G, GP_PREV);
                st.prevLongR = rk;
                st.prevSh = sh;
            }
            st.havePrev = true;
        } else {
            sh = alignGpu(GP_REF, GP_G, 3e38f, 0f, null);
        }
        if (Boolean.getBoolean("zeroShift")) {
            for (int[][] row : sh) for (int[] v : row) { v[0] = 0; v[1] = 0; }
        }
        p.tAlign = now() - ts;
        gtAlign += p.tAlign;
        p.rk = rk;
        p.sh = sh;
        return p;
    }

    /** align() with the GPU's error sums (same search and rules; clamp = the longer frame's clip level). */
    private int[][][] alignGpu(int refP, int gP, float clamp, float minSig, boolean[][] reliable) {
        final int f = 8, ws = W2 / f, hs = H2 / f;
        int rows = hs - 16;
        float[] ce = gpu.alignCoarse(refP, gP, clamp, rows);
        long nC = (long) rows * (ws - 16);
        int bestY = 0, bestX = 0;
        double best = Double.MAX_VALUE;
        for (int sy = -6; sy <= 6; sy++) {
            for (int sx = -6; sx <= 6; sx++) {
                int c = (sy + 6) * 13 + sx + 6;
                double e = 0;
                for (int y = 0; y < rows; y++) e += ce[c * rows + y];
                e /= nC;
                if (e < best) {
                    best = e;
                    bestY = sy;
                    bestX = sx;
                }
            }
        }
        int gy0 = bestY * f, gx0 = bestX * f;
        if ((!astro || Boolean.getBoolean("astroGlobal")) && !Boolean.getBoolean("oldGlobal")) {
            final int R = 8, st = Integer.getInteger("globalStep", 8), cy = gy0, cx = gx0;
            int nRows = 0;
            for (int y = 64; y < H2 - 64; y += st) nRows++;
            float[] re = gpu.alignRefine(refP, gP, clamp, cy, cx, R, st, nRows);
            final double[] err = new double[(2 * R + 1) * (2 * R + 1)];
            for (int c = 0; c < err.length; c++) {
                double e = 0;
                long n = 0;
                for (int y = 0; y < nRows; y++) {
                    e += re[(c * nRows + y) * 2];
                    n += (long) re[(c * nRows + y) * 2 + 1];
                }
                err[c] = n > 0 ? e / n : Double.MAX_VALUE;
            }
            int bc = 0;
            for (int c = 1; c < err.length; c++) if (err[c] < err[bc]) bc = c;
            int c0 = R * (2 * R + 1) + R;
            globalGain = err[c0] > 0 ? 1 - err[bc] / err[c0] : 0;
            if (err[bc] <= err[c0] * GLOBAL_BETTER) {
                gy0 = cy + bc / (2 * R + 1) - R;
                gx0 = cx + bc % (2 * R + 1) - R;
            }
        }
        final int gy = gy0, gx = gx0;
        globalShift[0] = gy;
        globalShift[1] = gx;
        final int ty = H2 / TILE, tx = W2 / TILE, ns = (2 * SEARCH + 1) * (2 * SEARCH + 1);
        float[] te = gpu.alignTiles(refP, gP, clamp, gy, gx, SEARCH);
        int[][][] sh = new int[ty][tx][2];
        for (int t = 0; t < ty * tx; t++) {
            int i = t / tx, j = t % tx;
            double sum = te[ty * tx * ns + t];
            if (sum / (TILE * TILE / 4.0) < minSig) {
                sh[i][j][0] = gy;
                sh[i][j][1] = gx;
                continue;
            }
            double be = Double.MAX_VALUE, eg = te[t * ns + SEARCH * (2 * SEARCH + 1) + SEARCH];
            int by = gy, bx = gx;
            for (int s = 0; s < ns; s++) {
                double e = te[t * ns + s];
                if (e < be) {
                    be = e;
                    by = gy - SEARCH + s / (2 * SEARCH + 1);
                    bx = gx - SEARCH + s % (2 * SEARCH + 1);
                }
            }
            if (be > eg * 0.97) {
                by = gy;
                bx = gx;
            } else if (reliable != null) {
                reliable[i][j] = true;
            }
            sh[i][j][0] = by;
            sh[i][j][1] = bx;
        }
        return sh;
    }


    /** Smoothed brightest channel / luminance of the half-res colour (own method: its planes are freed on return). */
    private float[] toneRatioOf(float[] m, int fr, int fb, int fg1, int fg2) {
        float[] cr = new float[W2 * H2], cg = new float[W2 * H2], cb = new float[W2 * H2];
        IntStream.range(0, H2).parallel().forEach(qy -> {
            for (int qx = 0; qx < W2; qx++) {
                int o = 2 * qy * W + 2 * qx, i = qy * W2 + qx;
                float r = m[o + (fr / 2) * W + fr % 2], b = m[o + (fb / 2) * W + fb % 2];
                float g = (m[o + (fg1 / 2) * W + fg1 % 2] + m[o + (fg2 / 2) * W + fg2 % 2]) / 2;
                cr[i] = ccm[0] * r + ccm[1] * g + ccm[2] * b;
                cg[i] = ccm[3] * r + ccm[4] * g + ccm[5] * b;
                cb[i] = ccm[6] * r + ccm[7] * g + ccm[8] * b;
            }
        });
        float[] sr = gauss(cr, W2, H2, TONE_SIGMA), sg = gauss(cg, W2, H2, TONE_SIGMA), sb = gauss(cb, W2, H2, TONE_SIGMA);
        final float[] tr = new float[W2 * H2];
        IntStream.range(0, H2).parallel().forEach(qy -> {
            for (int qx = 0; qx < W2; qx++) {
                int i = qy * W2 + qx;
                float r = Math.max(0, sr[i]), g = Math.max(0, sg[i]), b = Math.max(0, sb[i]);
                float lu = 0.2126f * r + 0.7152f * g + 0.0722f * b, mx = Math.max(r, Math.max(g, b));
                tr[i] = lu > 1e-6f ? Math.min(TONE_RATIO_MAX, Math.max(1f, mx / lu)) : 1f;
            }
        });
        return tr;
    }

    private static int gaussR(float sigma) {             // the box radius of gauss()
        return Math.max(1, Math.round(sigma * 0.8f));
    }

    /**
     * Frame k on the GPU: weights (unless natK), the longer frame's maps, the accumulation - the
     * CPU merge loop step by step. Returns the mean weight (log).
     */
    private double gpuFrame(int[][][] sh, float rk, int k, int refIdx, boolean isLong, boolean natK,
                            float clipG, float gbk, StringBuilder lg) {
        long tq = now();
        gpu.setShifts(sh);
        double wm = 1;
        final double kS2 = noiseS[Math.min(k, noiseS.length - 1)], kO2 = noiseO[Math.min(k, noiseO.length - 1)];
        final double RR = white - gbk;
        if (!natK) {
            final double rS = noiseS[refIdx], rO = noiseO[refIdx];
            final boolean doNear = isLong && !Boolean.getBoolean("oldStruct");
            final boolean doClipQ = isLong && !Boolean.getBoolean("oldClipRob");
            java.nio.FloatBuffer smp = gpu.samples(rk, clipG, doNear);    // (the map waits for the GPU)
            gfSmp += now() - tq;
            tq = now();
            double[] bias = biasOf(smp);
            gfBias += now() - tq;
            if (lg != null) lg.append(String.format(java.util.Locale.US, " [bias %.2f/%.2f/%.2f]", bias[0], bias[1], bias[2]));
            tq = now();
            wm = gpu.weights(bias, doNear, doClipQ, rS, rO, kS2, kO2, RR, rk, Boolean.getBoolean("oldErode"));
            gfRob += now() - tq;
            gfMean += gpu.takeMeanMs();
        }
        if (isLong) {
            tq = now();
            int[] ds = bayerOrder();
            gpu.longMaps(rk, CLIP_USE_LO * white, CLIP_USE_HI * white, CLIP_GROW, gaussR(CLIP_FEATHER),
                    !Boolean.getBoolean("oldFeather"), CLIP_PIXEL, gaussR(1.5f), (black[ds[1]] + black[ds[2]]) / 2);
            gfLong += gpuLap(tq);
        }
        if (!natK && blobOn()) {                      // #62 C: moving things whole from the reference
            float[] we = new float[W2 * H2];
            float[] use = isLong ? new float[W2 * H2] : null;
            float[] use0 = isLong && rgClip != null ? new float[W2 * H2] : null;
            gpu.readWeights(we, use, use0);
            double bf = motionBlobs(we, use, use0, k);
            if (bf > 0) gpu.writeWeights(we);
            if (lg != null) blobNote(lg, bf);
        }
        tq = now();
        gpu.accumulate(isLong, natK, rk, kS2, kO2, RR);
        gfAcc += gpuLap(tq);
        return wm;
    }

    // ---- #62 C (2026-12-09): moving things (faces) WHOLE from the reference. The per-pixel test
    // took pieces of a moving face from frames ~0.3 s apart (HDR #226 / #227: doubled eyes, patchy
    // skin). Where a frame is clearly rejected over an AREA (not because it is clipped itself), its
    // weight is 0 in a grown, feathered region around it: there the image comes from the reference
    // (and the frames that matched it there). Mask at quarter resolution (1 px = 4 sensor px).
    static final int BLOB_SEED_R = Integer.getInteger("blobSeedR", 2);     // cluster test: 5x5 px
    static final float BLOB_SEED = Float.parseFloat(System.getProperty("blobSeed", "0.3"));   // rejected share
    // rejected = weight below BLOB_LO (ramp up to BLOB_HI): real motion gives solid areas of ~0,
    // noise in dim scenes only scattered partial weights (the first try, 0.2..0.6, took 20-50 % of
    // static dim bench scenes as moving: noisier)
    static final float BLOB_LO = Float.parseFloat(System.getProperty("blobLo", "0.2"));
    static final float BLOB_HI = Float.parseFloat(System.getProperty("blobHi", "0.6"));
    static final int BLOB_R = Integer.getInteger("blobR", 12);            // growth (48 sensor px)
    static final int BLOB_F = Integer.getInteger("blobF", 6);              // feather (24 sensor px)

    private static int blobDumpN;

    // ---- #62 regions (2026-12-09, the user's rule): a MOVING area comes from ONE frame - not always the
    // reference. HDR #314 / #318 / #322: half a face from the dark ISO-50 reference (x16-22 brighter:
    // noise, colour blotches) next to the clean merged half, seam through the face. Now: the frames'
    // motion clusters are joined, grown to whole objects (REG_R) and feathered (REG_F); per object
    // the source is chosen - sharp: the FASTEST frame where the object is bright enough (MOVE_SNR, the
    // noise model), else the best-lit one; natural blur: the best-lit frame plus its consecutive
    // frames of the same settings (~1/31 s: one continuous exposure). Frames whose MOVING pixels are
    // clipped (> MOVE_CLIP) are not used (a lamp held in the hand); static clipped pixels do not count.
    boolean moveNatural;                          // Movement "natural blur" (set by PhotoBurst / the bench)
    long[] moveExpNs, moveTsNs;                   // per frame: exposure, sensor timestamp (optional)
    long movePeriodNs;
    // per frame (optional): its slot (frame periods after T, by the end of the exposure) and the middle /
    // half width of the planned slots of all plan frames with its settings. The phones' longer frames can
    // land a slot apart (#322: left +427/461/494 ms, right +461/494/527 ms): of equal frames the one
    // nearest the middle is taken - a moment both phones have (the "earliest" gave 427 / 461 ms).
    double[] moveSlot, movePref, moveHalf;
    static final int REG_R = Integer.getInteger("regR", 32);      // quarter px (128 sensor px): whole objects
    static final int REG_F = Integer.getInteger("regF", 16);      // feather (64 sensor px each side)
    static final double MOVE_SNR = Double.parseDouble(System.getProperty("moveSnr", "20"));
    static final double MOVE_CLIP = Double.parseDouble(System.getProperty("moveClip", "0.01"));
    private byte[][] rgSeed, rgClip;              // per frame (quarter res) during one merge

    /** Quarter-res map of the reference's clipped parts (any pixel of the 4x4 block near white). */
    private byte[] clipQuarter(Raw r) {
        final int w4 = Math.max(1, W2 / 2), h4 = Math.max(1, H2 / 2);
        final byte[] c = new byte[w4 * h4];
        final float lim = CLIP_USE_HI * white;
        IntStream.range(0, h4).parallel().forEach(y -> {
            for (int x = 0; x < w4; x++) {
                int mx = 0;
                for (int dy = 0; dy < 4; dy++)
                    for (int dx = 0; dx < 4; dx++)
                        mx = Math.max(mx, r.get(Math.min(H - 1, 4 * y + dy), Math.min(W - 1, 4 * x + dx)));
                if (mx >= lim) c[y * w4 + x] = 1;
            }
        });
        return c;
    }

    /** Value of Bayer pixel d of quad (qx, qy) of frame k in reference units (as the accumulation). */
    private float sampleRef(Raw r, int[][][] sh, float rk, boolean isRef, int qy, int qx, int d) {
        if (isRef) return r.get(2 * qy + d / 2, 2 * qx + d % 2);
        float fy = Math.max(0, Math.min(H2 - 1.001f, qy + shiftF(sh, qy, qx, 0)));
        float fx = Math.max(0, Math.min(W2 - 1.001f, qx + shiftF(sh, qy, qx, 1)));
        int sy = (int) fy, sx = (int) fx;
        float ay = fy - sy, ax = fx - sx;
        int yy = 2 * sy + d / 2, xx = 2 * sx + d % 2;
        float v = (1 - ay) * (1 - ax) * r.get(yy, xx) + (1 - ay) * ax * r.get(yy, xx + 2)
                + ay * (1 - ax) * r.get(yy + 2, xx) + ay * ax * r.get(yy + 2, xx + 2);
        if (rk > 1f) v = black[d] + (v - black[d]) / rk;
        return v;
    }

    /** The regions step (acc / wsum: the sums before the division); returns the log note or "". */
    private String moveRegions(Frames frames, int n, int refIdx, short[] buf, float[] acc, float[] wsum,
                               int[][][][] sh, float[] rk, float[] refQ) {
        final int w4 = Math.max(1, W2 / 2), h4 = Math.max(1, H2 / 2), n4 = w4 * h4;
        float[] a = new float[n4], b = new float[n4];
        final byte[] core = new byte[n4];
        int nCore = 0;
        for (int k = 0; k < n; k++) {
            byte[] s = rgSeed[k];
            if (s == null) continue;
            for (int i = 0; i < n4; i++) {
                if (s[i] != 0 && core[i] == 0) {
                    core[i] = 1;
                    a[i] = 1f;
                    nCore++;
                }
            }
        }
        if (nCore == 0) return "";
        // support: grown by R + 2F; alpha 1 up to R, feathered to 0 at R + 2F
        boxH(a, b, w4, h4, REG_R + REG_F);
        boxV(b, a, w4, h4, REG_R + REG_F);
        for (int i = 0; i < n4; i++) a[i] = a[i] > 1e-6f ? 1f : 0f;
        final float[] alpha = new float[n4];
        boxH(a, b, w4, h4, REG_F);
        boxV(b, alpha, w4, h4, REG_F);
        // objects: connected parts of the support
        final int[] lab = new int[n4];
        int nl = 0;
        int[] stack = new int[n4];
        java.util.List<int[]> boxes = new java.util.ArrayList<>();      // x0, y0, x1, y1 (quarter px)
        for (int i0 = 0; i0 < n4; i0++) {
            if (alpha[i0] <= 1e-4f || lab[i0] != 0) continue;
            int id = ++nl, sp = 0;
            int[] bx = {i0 % w4, i0 / w4, i0 % w4, i0 / w4};
            lab[i0] = id;
            stack[sp++] = i0;
            while (sp > 0) {
                int i = stack[--sp], x = i % w4, y = i / w4;
                bx[0] = Math.min(bx[0], x);
                bx[1] = Math.min(bx[1], y);
                bx[2] = Math.max(bx[2], x);
                bx[3] = Math.max(bx[3], y);
                int[] nb = {x > 0 ? i - 1 : -1, x < w4 - 1 ? i + 1 : -1, y > 0 ? i - w4 : -1, y < h4 - 1 ? i + w4 : -1};
                for (int j : nb) {
                    if (j >= 0 && lab[j] == 0 && alpha[j] > 1e-4f) {
                        lab[j] = id;
                        stack[sp++] = j;
                    }
                }
            }
            boxes.add(bx);
        }
        stack = null;
        // per object: brightness (median of the reference over its moving pixels), clipped share per frame
        final double R = white - (black[0] + black[1] + black[2] + black[3]) / 4.0;
        final int[] coreN = new int[nl + 1];
        final int[][] clipN = new int[nl + 1][n];
        java.util.List<java.util.List<Float>> vals = new java.util.ArrayList<>();
        for (int c = 0; c <= nl; c++) vals.add(new java.util.ArrayList<>());
        for (int i = 0; i < n4; i++) {
            if (core[i] == 0 || lab[i] == 0) continue;
            int c = lab[i];
            coreN[c]++;
            if (i < refQ.length) vals.get(c).add(refQ[i]);
            for (int k = 0; k < n; k++) {
                byte[] cq = rgClip[k] != null ? rgClip[k] : rgClip[refIdx];
                if (cq != null && cq[i] != 0) clipN[c][k]++;
            }
        }
        final int[][] src = new int[nl + 1][];          // frames per object (null: stays as merged)
        StringBuilder note = new StringBuilder(" [regions:");
        double P = movePeriodNs > 0 ? movePeriodNs : 33_333_333;
        for (int c = 1; c <= nl; c++) {
            java.util.List<Float> v = vals.get(c);
            java.util.Collections.sort(v);
            double x = v.isEmpty() ? 0 : Math.max(0, v.get(v.size() / 2)) / R;    // reference units, 0..1
            java.util.List<Integer> cand = new java.util.ArrayList<>();
            for (int k = 0; k < n; k++) {
                if (k != refIdx && sh[k] == null) continue;                        // not merged
                if (clipN[c][k] > MOVE_CLIP * Math.max(1, coreN[c])) continue;     // its moving part clipped
                cand.add(k);
            }
            final float[] lt = new float[n];
            for (int k = 0; k < n; k++) lt[k] = k == refIdx ? 1f : Math.max(1e-3f, rk[k]);
            // best-lit: frames within 5 % count as equal, then the EARLIEST (both phones must take the
            // same frame: each measures the ratios a little differently, x22.0 / x21.9)
            int best = refIdx;
            for (int k : cand) {
                if (!cand.contains(best) || lt[k] > 1.05f * lt[best]) best = k;
                else if (lt[k] >= lt[best] / 1.05f && preferMoment(k, best)) best = k;
            }
            int pick = best;
            String why = "best-lit";
            if (cand.isEmpty()) {
                pick = refIdx;
                why = "all clipped";
            } else if (!moveNatural) {
                // sharp: the fastest frame that is bright enough (same exposure: the most light)
                java.util.List<Integer> ord = new java.util.ArrayList<>(cand);
                ord.sort((p, q) -> {
                    long ep = expOf(p, lt), eq = expOf(q, lt);
                    if (Math.abs(ep - eq) > 0.15 * Math.max(ep, eq)) return Long.compare(ep, eq);
                    if (Math.max(lt[p], lt[q]) > 1.05f * Math.min(lt[p], lt[q])) return Float.compare(lt[q], lt[p]);
                    return preferMoment(p, q) ? -1 : preferMoment(q, p) ? 1 : 0;   // the same settings
                });
                for (int k : ord) {
                    double xk = Math.min(1, x * lt[k]);
                    double snr = xk / Math.sqrt(Math.max(1e-12, noiseS[k] * xk + noiseO[k]));
                    if (snr >= MOVE_SNR) {
                        pick = k;
                        why = String.format(java.util.Locale.US, "SNR %.0f", snr);
                        break;
                    }
                }
            }
            java.util.List<Integer> set = new java.util.ArrayList<>();
            set.add(pick);
            if (moveNatural && moveTsNs != null && moveExpNs != null && expOf(pick, lt) >= 0.9 * P) {
                // natural blur: the consecutive frames of the same settings around the pick
                for (int dir = -1; dir <= 1; dir += 2) {
                    long t = moveTsNs[pick];
                    boolean found = true;
                    while (found) {
                        found = false;
                        for (int k : cand) {
                            if (set.contains(k) || Math.abs(lt[k] / lt[pick] - 1) > 0.05f) continue;
                            if (Math.abs(expOf(k, lt) - expOf(pick, lt)) > 0.15 * expOf(pick, lt)) continue;
                            if (!inPlanRange(k, pick)) continue;          // both phones: the planned slots only
                            long dt = (moveTsNs[k] - t) * dir;
                            if (Math.abs(dt - P) < 0.25 * P) {
                                set.add(k);
                                t = moveTsNs[k];
                                found = true;
                                break;
                            }
                        }
                    }
                }
                if (set.size() > 1) why += ", natural x" + set.size();
            }
            int area = 0;
            for (int i = 0; i < n4; i++) if (lab[i] == c && alpha[i] > 0.5f) area++;
            note.append(String.format(java.util.Locale.US, " %d%%: frame %s (%s, x%.0f)", Math.round(100.0 * area / n4),
                    set.toString().replace(" ", ""), why, x * R));
            if (set.size() == 1 && set.get(0) == refIdx) continue;   // the reference: the merge has it already
            int[] sa = new int[set.size()];
            for (int j = 0; j < sa.length; j++) sa[j] = set.get(j);
            src[c] = sa;
        }
        note.append(']');
        // the chosen frames into per-object buffers (each frame read once), then blended into the sums
        final float[][] sum = new float[nl + 1][];
        for (int c = 1; c <= nl; c++) {
            if (src[c] == null) continue;
            int[] bx = boxes.get(c - 1);
            sum[c] = new float[(2 * (bx[2] - bx[0] + 1)) * (2 * (bx[3] - bx[1] + 1)) * 4];
        }
        for (int k = 0; k < n; k++) {
            boolean need = false;
            for (int c = 1; c <= nl; c++) if (src[c] != null) for (int s : src[c]) need |= s == k;
            if (!need) continue;
            frames.read(k, buf);
            fixWarm(buf, k);
            fixBlack(buf, k, new StringBuilder());
            final Raw r = new Raw(buf);
            final int kk = k;
            for (int c = 1; c <= nl; c++) {
                if (src[c] == null) continue;
                boolean has = false;
                for (int s : src[c]) has |= s == k;
                if (!has) continue;
                final int[] bx = boxes.get(c - 1);
                final int qx0 = 2 * bx[0], qy0 = 2 * bx[1], qw = 2 * (bx[2] - bx[0] + 1);
                final int qh = 2 * (bx[3] - bx[1] + 1), cc = c;
                final float[] sm = sum[c];
                IntStream.range(0, qh).parallel().forEach(ly -> {
                    int qy = qy0 + ly;
                    if (qy >= H2) return;
                    for (int lx = 0; lx < qw; lx++) {
                        int qx = qx0 + lx;
                        if (qx >= W2) continue;
                        int i4 = Math.min(h4 - 1, qy / 2) * w4 + Math.min(w4 - 1, qx / 2);
                        if (lab[i4] != cc) continue;
                        for (int d = 0; d < 4; d++)
                            sm[(ly * qw + lx) * 4 + d] += sampleRef(r, sh[kk], rk[kk], kk == refIdx, qy, qx, d);
                    }
                });
            }
        }
        for (int c = 1; c <= nl; c++) {
            if (src[c] == null) continue;
            final int[] bx = boxes.get(c - 1);
            final int qx0 = 2 * bx[0], qy0 = 2 * bx[1], qw = 2 * (bx[2] - bx[0] + 1);
            final int qh = 2 * (bx[3] - bx[1] + 1), cc = c;
            final float[] sm = sum[c];
            final int ns = src[c].length;
            float wsrc = 0;
            for (int s : src[c]) wsrc += s == refIdx ? 1f : Math.max(1f, rk[s]);
            final float ws = wsrc;
            IntStream.range(0, qh).parallel().forEach(ly -> {
                int qy = qy0 + ly;
                if (qy >= H2) return;
                for (int lx = 0; lx < qw; lx++) {
                    int qx = qx0 + lx;
                    if (qx >= W2) continue;
                    int i4 = Math.min(h4 - 1, qy / 2) * w4 + Math.min(w4 - 1, qx / 2);
                    if (lab[i4] != cc) continue;
                    float al = Math.min(1f, alpha[i4]);
                    int q = qy * W2 + qx;
                    float w0 = wsum[q], w1 = (1 - al) * w0 + al * ws;
                    for (int d = 0; d < 4; d++) {
                        int j = (2 * qy + d / 2) * W + 2 * qx + d % 2;
                        float norm = acc[j] / w0, s = sm[(ly * qw + lx) * 4 + d] / ns;
                        acc[j] = ((1 - al) * norm + al * s) * w1;
                    }
                    wsum[q] = w1;
                }
            });
        }
        return note.toString();
    }

    /** Of two frames with the same settings: true when k is the better moment (nearest the planned middle, else earlier). */
    private boolean preferMoment(int k, int b) {
        if (moveSlot != null && movePref != null && k < moveSlot.length && b < moveSlot.length
                && !Double.isNaN(movePref[k]) && !Double.isNaN(movePref[b])) {
            double dk = Math.abs(moveSlot[k] - movePref[k]), db = Math.abs(moveSlot[b] - movePref[b]);
            if (Math.abs(dk - db) > 0.25) return dk < db;
        }
        return tsOf(k) < tsOf(b);
    }

    /** Natural blur: frame k lies within the planned slots of the pick's settings (or no plan data). */
    private boolean inPlanRange(int k, int pick) {
        if (moveSlot == null || movePref == null || moveHalf == null || pick >= movePref.length || k >= moveSlot.length
                || Double.isNaN(movePref[pick])) return true;
        return Math.abs(moveSlot[k] - movePref[pick]) <= moveHalf[pick] + 0.5;
    }

    /** Capture order of frame k (sensor timestamp; without it the frame index). */
    private long tsOf(int k) {
        return moveTsNs != null && k < moveTsNs.length ? moveTsNs[k] : k;
    }

    /** Exposure of frame k (ns; without the timing data: its light ratio as the order). */
    private long expOf(int k, float[] lt) {
        if (moveExpNs != null && k < moveExpNs.length) return moveExpNs[k];
        return Math.round(lt[k] * 1e6);
    }

    /** Not for Night (to be discussed, #62), astro (tripod: static scene) or the bench switch noBlob. */
    private boolean blobOn() {
        return !nightLook && !plusMode && !astro && !Boolean.getBoolean("noBlob");
    }

    private static void blobNote(StringBuilder lg, double bf) {
        if (bf > 0) lg.append(String.format(java.util.Locale.US, " [moving %.1f%% from the reference]", 100 * bf));
    }

    /**
     * Sets the frame's weights to 0 in the grown motion regions (use: a longer frame's clip map, or
     * null); returns the share of the image in these regions (0: nothing changed).
     */
    private double motionBlobs(float[] we, float[] use, float[] use0, int k) {
        final int w4 = Math.max(1, W2 / 2), h4 = Math.max(1, H2 / 2), n4 = w4 * h4;
        final float[] a = new float[n4], b = new float[n4];
        final float[] cu = use0 != null ? use0 : use;     // regions: the frame's own clip ramp (not widened)
        if (rgClip != null && cu != null && k >= 0 && k < rgClip.length) {   // regions: the frame's clipped parts
            byte[] cq = new byte[n4];
            for (int y = 0; y < h4; y++) {
                for (int x = 0; x < w4; x++) {
                    for (int d = 0; d < 4; d++) {
                        int i = Math.min(H2 - 1, 2 * y + d / 2) * W2 + Math.min(W2 - 1, 2 * x + d % 2);
                        if (cu[i] < 0.5f) cq[y * w4 + x] = 1;
                    }
                }
            }
            rgClip[k] = cq;
        }
        IntStream.range(0, h4).parallel().forEach(y -> {
            for (int x = 0; x < w4; x++) {
                float s = 0;
                for (int d = 0; d < 4; d++) {
                    int i = Math.min(H2 - 1, 2 * y + d / 2) * W2 + Math.min(W2 - 1, 2 * x + d % 2);
                    if (use != null && use[i] < 0.5f) continue;   // its own clipping, not motion
                    s += Math.min(1f, Math.max(0f, (BLOB_HI - we[i]) / (BLOB_HI - BLOB_LO)));
                }
                a[y * w4 + x] = s / 4;
            }
        });
        boxH(a, b, w4, h4, BLOB_SEED_R);
        boxV(b, a, w4, h4, BLOB_SEED_R);
        int seeds = 0;
        for (int i = 0; i < n4; i++) {
            boolean s = a[i] >= BLOB_SEED;               // a cluster, not single noisy pixels / thin edges
            a[i] = s ? 1f : 0f;
            if (s) seeds++;
        }
        if (rgSeed != null && k >= 0 && k < rgSeed.length && seeds > 0) {     // regions: the frame's motion clusters
            byte[] sb = new byte[n4];
            for (int i = 0; i < n4; i++) sb[i] = a[i] > 0 ? (byte) 1 : 0;
            rgSeed[k] = sb;
        }
        if (seeds == 0) return 0;
        boxH(a, b, w4, h4, BLOB_R + BLOB_F);           // grown by R + F ...
        boxV(b, a, w4, h4, BLOB_R + BLOB_F);
        for (int i = 0; i < n4; i++) a[i] = a[i] > 1e-6f ? 1f : 0f;
        boxH(a, b, w4, h4, BLOB_F);                    // ... feathered: 1 up to R, 0 at R + 2F
        boxV(b, a, w4, h4, BLOB_F);
        String dump = System.getProperty("blobDump");  // bench: the mask as a PGM per frame
        if (dump != null) {
            try (java.io.OutputStream os = new java.io.FileOutputStream(dump + "_" + (blobDumpN++) + ".pgm")) {
                os.write(("P5 " + w4 + " " + h4 + " 255\n").getBytes());
                byte[] px = new byte[n4];
                for (int i = 0; i < n4; i++) px[i] = (byte) Math.round(255 * Math.min(1f, a[i]));
                os.write(px);
            } catch (java.io.IOException ignored) {
            }
        }
        IntStream.range(0, H2).parallel().forEach(y -> {
            int yy = Math.min(h4 - 1, y / 2);
            for (int x = 0; x < W2; x++) {
                float f = a[yy * w4 + Math.min(w4 - 1, x / 2)];
                if (f > 0) we[y * W2 + x] *= 1f - Math.min(1f, f);
            }
        });
        int c = 0;
        for (int i = 0; i < n4; i++) if (a[i] > 0.5f) c++;
        return Math.max(1e-6, c / (double) n4);
    }

    /** V0.210 dev10 (#68e-d): groups of 256 sampled quads (GpuRobust SAMPLES: dark counts per group). */
    static int smpGroups(int m) {
        return (m + 255) / 256;
    }

    /**
     * The black-level bias from the GPU's samples (same rule as robustWeightsCpu): per colour the median of the first
     * cap dark differences (reference - frame, both < 8 DN) in quad order. V0.210 dev10 (#68e-d): only the groups of
     * 256 quads with dark pairs are read (counted by the GPU), and the median is selected, not sorted - the same values.
     */
    private double[] biasOf(java.nio.FloatBuffer smp) {
        final double[] bias = new double[3];
        final int M = (W2 * H2 + 6) / 7, cap = Math.max(1, W2 * H2 / 49), G = smpGroups(M);
        final java.nio.FloatBuffer src = smp.duplicate();
        final float[] cnt = new float[3 * G];
        src.position(6 * M);
        src.get(cnt, 0, 3 * G);
        final float[] blk = new float[512];
        for (int c = 0; c < 3; c++) {
            float[] sc = new float[cap];
            int n = 0;
            for (int g = 0; g < G && n < cap; g++) {
                if (cnt[g * 3 + c] == 0f) continue;
                int j0 = g * 256, nq = Math.min(256, M - j0);
                src.position((c * M + j0) * 2);
                src.get(blk, 0, 2 * nq);
                for (int q = 0; q < nq && n < cap; q++) {
                    float mr0 = blk[2 * q], mf0 = blk[2 * q + 1];
                    if (mr0 < 8f && mf0 < 8f) sc[n++] = mr0 - mf0;
                }
            }
            if (n > 200) bias[c] = selectK(sc, n, n / 2);
        }
        return bias;
    }

    /** The k-th smallest of a[0..n) (= a sorted, then a[k]); a is reordered. */
    static float selectK(float[] a, int n, int k) {
        int lo = 0, hi = n - 1;
        while (hi > lo) {
            int mid = (lo + hi) >>> 1;                // median of three as the pivot
            if (a[mid] < a[lo]) swapF(a, mid, lo);
            if (a[hi] < a[lo]) swapF(a, hi, lo);
            if (a[hi] < a[mid]) swapF(a, hi, mid);
            float p = a[mid];
            int i = lo, j = hi;
            while (i <= j) {
                while (a[i] < p) i++;
                while (a[j] > p) j--;
                if (i <= j) {
                    swapF(a, i, j);
                    i++;
                    j--;
                }
            }
            if (k <= j) hi = j;
            else if (k >= i) lo = i;
            else return a[k];
        }
        return a[k];
    }

    private static void swapF(float[] a, int i, int j) {
        float t = a[i];
        a[i] = a[j];
        a[j] = t;
    }

    private float[] robustWeightsCpu(Raw r, int[][][] sh, float rk, int k, int refIdx, boolean isLong, float clipG,
                                     float gbk, float[][] refPl, StringBuilder lg) {
            // STEP 3 - per-pixel robustness (after Wronski et al. 2019, Google Super Res / HDR+
            // with bracketing): per Bayer quad, the frame (sampled with the same sub-pixel shift
            // as the accumulation, scaled to the reference) against the reference: local 3x3
            // means of R, G, B; their difference judged against the expected noise of that
            // difference (the camera's noise model, both frames) plus a little of the local
            // structure (sub-pixel misalignment on edges). <= ROB_LO sigma: used, >= ROB_HI:
            // not used. Replaces the quarter-resolution tile weights (blocky edges at motion).
            // A clipped longer frame fails by itself (its value is too low).
            final float[][] fPl = quadPlanes(r, sh, rk, 0f, 0f);
            final double rS = noiseS[refIdx], rO = noiseO[refIdx];
            final double kS2 = noiseS[Math.min(k, noiseS.length - 1)], kO2 = noiseO[Math.min(k, noiseO.length - 1)];
            final double RR = white - gbk;
            // systematic offset between the frames (black level ~1 DN apart: in the dark parts
            // that alone was "5 sigma" against the reference noise and threw the longer frame
            // out exactly where it is needed): median difference in the darkest quads, per colour
            final double[] bias = new double[3];
            for (int c = 0; c < 3; c++) {
                int nS = 0;
                float[] smp = new float[Math.max(1, W2 * H2 / 49)];
                float lim = 8f;                                   // DN: dark (reference noise dominates)
                for (int i = 0; i < W2 * H2 && nS < smp.length; i += 7) {
                    int qx = i % W2, qy = i / W2;
                    float mr0 = m3(refPl[c], qx, qy), mf0 = m3(fPl[c], qx, qy);
                    if (mr0 < lim && mf0 < lim) smp[nS++] = mr0 - mf0;
                }
                if (nS > 200) {
                    Arrays.sort(smp, 0, nS);
                    bias[c] = smp[nS / 2];
                }
            }
            lg.append(String.format(java.util.Locale.US, " [bias %.2f/%.2f/%.2f]", bias[0], bias[1], bias[2]));
            // next to the longer frame's (near) clipped parts the structure tolerance is off: at
            // a tiny bright light the local variance is huge, so a longer frame whose light is
            // displaced / blurred by 1 px (x ratio up to 250) passed and put dark dots into the
            // light's core (astro 2026-11-17); edges there are covered by the clip map anyway
            final boolean[] nearClip = new boolean[W2 * H2];
            final boolean[] clipQ = isLong && !Boolean.getBoolean("oldClipRob") ? new boolean[W2 * H2] : null;
            if (isLong && !Boolean.getBoolean("oldStruct")) {
                final float cl = clipG;
                final int RAD = 2;
                IntStream.range(0, H2).parallel().forEach(y -> {
                    for (int x = 0; x < W2; x++) {
                        float m = Math.max(fPl[0][y * W2 + x], Math.max(fPl[1][y * W2 + x], fPl[2][y * W2 + x]));
                        if (m < cl) continue;
                        if (clipQ != null) clipQ[y * W2 + x] = true;
                        for (int yy = Math.max(0, y - RAD); yy <= Math.min(H2 - 1, y + RAD); yy++)
                            for (int xx = Math.max(0, x - RAD); xx <= Math.min(W2 - 1, x + RAD); xx++)
                                nearClip[yy * W2 + xx] = true;
                    }
                });
            }
            final float[] rob = new float[W2 * H2];
            IntStream.range(0, H2).parallel().forEach(y -> {
                for (int x = 0; x < W2; x++) {
                    int i = y * W2 + x;
                    final double st = nearClip[i] ? 0 : robStruct();
                    double dsum = 0;
                    for (int c = 0; c < 3; c++) {
                        double mr = m3(refPl[c], x, y), mf = m3(fPl[c], x, y);
                        double d = mr - mf - bias[c];
                        double vr = (rS * Math.max(0, mr) / RR + rO) * RR * RR;
                        double own = Math.max(0, mf) * rk;
                        double vf = (kS2 * own / RR + kO2) * RR * RR / (rk * rk);
                        double vn = (vr + vf) / 9.0;                    // variance of a 3x3 mean difference
                        double vs = Math.max(0, v3(refPl[c], x, y, mr) - vr);    // structure (beyond the noise)
                        dsum += d * d / (vn + st * vs);
                    }
                    double dd = Math.sqrt(dsum / 3);
                    if (clipQ != null && clipQ[i]) {
                        // the longer frame is clipped here: excluded by the clip map (use), not by
                        // the robustness - its failure here spread by the erosion below threw the
                        // frame out of the unclipped ring around every light (only the noisy
                        // short reference left there: dark dots in the astro lamp glows)
                        rob[i] = 1;
                        continue;
                    }
                    if (nearClip[i]) {
                        // ... and the quad itself, not only the 3x3 means: a light blurred by
                        // 1 px keeps its 3x3 mean, so the mean test cannot see it
                        double qsum = 0;
                        for (int c = 0; c < 3; c++) {
                            double pr = refPl[c][i], pf = fPl[c][i];
                            double d = pr - pf - bias[c];
                            double vr = (rS * Math.max(0, pr) / RR + rO) * RR * RR;
                            double vf = (kS2 * Math.max(0, pf) * rk / RR + kO2) * RR * RR / (rk * rk);
                            qsum += d * d / (vr + vf);
                        }
                        dd = Math.max(dd, Math.sqrt(qsum / 3));
                    }
                    rob[i] = (float) Math.min(1, Math.max(0, (robHi() - dd) / (robHi() - robLo())));
                }
            });
            if (Boolean.getBoolean("robStats")) {            // bench diagnostics: accepted share, median distance
                double acc1 = 0;
                for (int i = 0; i < rob.length; i += 13) acc1 += rob[i];
                lg.append(String.format(java.util.Locale.US, " [rob %.2f, medD %.2f]", acc1 / ((rob.length + 12) / 13),
                        medianDist(refPl, fPl, bias, rS, rO, kS2, kO2, RR, rk)));
            }
            if (System.getProperty("dbgRow") == null) {      // planes no longer needed: free 96 MB
                for (int c = 0; c < 3; c++) fPl[c] = null;     // before the blur (memory, 2026-11-17)
            }
            float[] er = erode3(rob, W2, H2);
            // next to clipped parts the quads are judged one by one (above): no erosion there -
            // it widened a 1-quad disagreement at a distant lamp (air shimmer: the short
            // reference catches the lamp at one instant) into a ring left to the noisy reference
            if (!Boolean.getBoolean("oldErode")) {
                for (int i = 0; i < er.length; i++) if (nearClip[i]) er[i] = rob[i];
            }
            float[] re = gauss(er, W2, H2, 0.7f);
            // next to clipped parts the blur must not carry weight back into a rejected quad
            // (x ratio up to 250: a little weight there is still far more than the reference)
            for (int i = 0; i < re.length; i++) if (nearClip[i]) re[i] = Math.min(re[i], er[i]);
            if (System.getProperty("dbgRow") != null) {          // DBG item 7
                String[] q = System.getProperty("dbgRow").split(",");
                int qy = Integer.parseInt(q[0]), qa = Integer.parseInt(q[1]), qb = Integer.parseInt(q[2]);
                StringBuilder sb = new StringBuilder("DBG k=" + k + " rk=" + rk + (char) 10);
                for (int qx = qa; qx <= qb; qx++) {
                    int i = qy * W2 + qx;
                    sb.append(String.format(java.util.Locale.US, "  qx %d rob %.2f er %.2f re %.2f %s%s refG %.1f fG %.1f refM %.1f fM %.1f refVar %.0f%n",
                            qx, rob[i], er[i], re[i], nearClip[i] ? "n" : "-", clipQ != null && clipQ[i] ? "c" : "-",
                            refPl[1][i], fPl[1][i], m3(refPl[1], qx, qy), m3(fPl[1], qx, qy),
                            v3(refPl[1], qx, qy, m3(refPl[1], qx, qy))));
                }
                System.out.print(sb);
            }
            return re;
    }

    /** The old quarter-resolution motion weights (only without the noise model / with natural motion). */
    private float[] oldWeights(int[][][] sh, float[] g, float rk, boolean isLong, float clipG, float[] refG,
                               float[] refQ, float[] edgeQ) {
        float[] diff = new float[W2 * H2];
        IntStream.range(0, H2).parallel().forEach(y -> {
            for (int x = 0; x < W2; x++) {
                int yy = Math.min(H2 - 1, Math.max(0, y + shiftOf(sh, y, x, 0)));
                int xx = Math.min(W2 - 1, Math.max(0, x + shiftOf(sh, y, x, 1)));
                float gv = g[yy * W2 + xx];
                // a (near) clipped longer frame says nothing about motion (its value is cut off):
                // no difference there - else whole blocks next to bright edges were rejected
                diff[y * W2 + x] = isLong && gv >= clipG ? 0f
                        : gv - (isLong ? refGm()[y * W2 + x] : refG[y * W2 + x]);
            }
        });
        // motion weights on a quarter-resolution map (2x2 mean of the half-res difference =
        // the noise smoothing; 4x less work than at half resolution, same result in practice)
        final int W4 = W2 / 2, H4 = H2 / 2;
        float[] dq = down(diff, W2, H2, 2);
        float[] db = gauss(dq, W4, H4, 0.8f);
        for (int i = 0; i < db.length; i++) db[i] *= db[i];       // d^2
        // noise variance per brightness level: median of d^2 / 0.455 (sampled)
        float maxLv = 0;
        for (int i = 0; i < refQ.length; i += 23) maxLv = Math.max(maxLv, log2(Math.max(refQ[i], 1)));
        final int NB = 16;
        final float lvMax = maxLv + 1e-3f;
        float[][] samples = new float[NB][];
        int[] cnt = new int[NB];
        for (int i = 0; i < refQ.length; i += 5) cnt[bin(refQ[i], lvMax, NB)]++;
        for (int b = 0; b < NB; b++) samples[b] = new float[cnt[b]];
        Arrays.fill(cnt, 0);
        for (int i = 0; i < refQ.length; i += 5) {
            int b = bin(refQ[i], lvMax, NB);
            samples[b][cnt[b]++] = db[i];
        }
        float[] var = new float[NB];
        for (int b = 0; b < NB; b++) {
            if (samples[b].length > 50) {
                Arrays.sort(samples[b]);
                var[b] = Math.max(1e-3f, samples[b][samples[b].length / 2] / 0.455f);
            } else {
                var[b] = Float.NaN;
            }
        }
        fillNaN(var);
        float[] d2s = gauss(db, W4, H4, 1f);
        db = null;
        float[] w = new float[W4 * H4];
        IntStream.range(0, H4).parallel().forEach(y -> {
            for (int x = 0; x < W4; x++) {
                int i = y * W4 + x;
                if (isLong && refQ[i] < LOW_SIGNAL) {
                    // the reference is too dark to show motion here (pure noise + outliers):
                    // the longer frame is trusted (static assumption in deep shadows)
                    w[i] = 1f;
                    continue;
                }
                float ratio = d2s[i] / (var[bin(refQ[i], lvMax, NB)] + edgeQ[i]);
                w[i] = Math.min(1f, Math.max(0f, (2 * ROBUST - ratio) / ROBUST));
            }
        });
        float[] w4 = erode3(w, W4, H4);
        // back to one weight per Bayer quad (half resolution)
        final float[] we = new float[W2 * H2];
        IntStream.range(0, H2).parallel().forEach(y -> {
            int y4 = Math.min(H4 - 1, y / 2);
            for (int x = 0; x < W2; x++) we[y * W2 + x] = w4[y4 * W4 + Math.min(W4 - 1, x / 2)];
        });
        return we;
    }

    /**
     * One value per Bayer quad for R, G (mean of both), B, black subtracted; with sh the frame is
     * sampled at the smooth sub-pixel shift (as in the accumulation) and divided by scale.
     */
    private float[][] quadPlanes(Raw r, int[][][] sh, float scale, float unusedA, float unusedB) {
        int pr = 0, pb = 0, g1 = -1, g2 = -1;
        for (int i = 0; i < 4; i++) {
            if (color[i] == 0) pr = i;
            else if (color[i] == 2) pb = i;
            else if (g1 < 0) g1 = i;
            else g2 = i;
        }
        final int fr = pr, fb = pb, fg1 = g1, fg2 = g2;
        float[][] out = {new float[W2 * H2], new float[W2 * H2], new float[W2 * H2]};
        IntStream.range(0, H2).parallel().forEach(qy -> {
            for (int qx = 0; qx < W2; qx++) {
                float fy = qy, fx = qx;
                if (sh != null) {
                    fy = Math.max(0, Math.min(H2 - 1.001f, qy + shiftF(sh, qy, qx, 0)));
                    fx = Math.max(0, Math.min(W2 - 1.001f, qx + shiftF(sh, qy, qx, 1)));
                }
                int sy = Math.min((int) fy, H2 - 2), sx = Math.min((int) fx, W2 - 2);
                float ay = fy - sy, ax = fx - sx;
                int[] ds = {fr, fg1, fg2, fb};
                float[] v = new float[4];
                for (int j = 0; j < 4; j++) {
                    int d = ds[j], yy = 2 * sy + d / 2, xx = 2 * sx + d % 2;
                    v[j] = ((1 - ay) * ((1 - ax) * r.get(yy, xx) + ax * r.get(yy, xx + 2))
                            + ay * ((1 - ax) * r.get(yy + 2, xx) + ax * r.get(yy + 2, xx + 2))) - black[d];
                }
                int i = qy * W2 + qx;
                out[0][i] = v[0] / scale;
                out[1][i] = (v[1] + v[2]) / 2 / scale;
                out[2][i] = v[3] / scale;
            }
        });
        return out;
    }

    /** Bench diagnostics: median normalised distance (noise only: ~0.9 when the noise model fits). */
    private double medianDist(float[][] rp, float[][] fp, double[] bias, double rS, double rO,
                              double kS, double kO, double RR, float rk) {
        int n = 0;
        float[] s = new float[W2 * H2 / 17 + 1];
        for (int i = 0; i < W2 * H2 && n < s.length; i += 17) {
            int x = i % W2, y = i / W2;
            double dsum = 0;
            for (int c = 0; c < 3; c++) {
                double mr = m3(rp[c], x, y), mf = m3(fp[c], x, y), d = mr - mf - bias[c];
                double vr = (rS * Math.max(0, mr) / RR + rO) * RR * RR;
                double vf = (kS * Math.max(0, mf) * rk / RR + kO) * RR * RR / (rk * rk);
                double vn = (vr + vf) / 9.0, vs = Math.max(0, v3(rp[c], x, y, mr) - vr);
                dsum += d * d / (vn + robStruct() * vs);
            }
            s[n++] = (float) Math.sqrt(dsum / 3);
        }
        Arrays.sort(s, 0, n);
        return s[n / 2];
    }

    /** 3x3 mean of a quad plane at (x, y), border pixels repeated (= box3). */
    private float m3(float[] p, int x, int y) {
        int xa = Math.max(0, x - 1), xb = Math.min(W2 - 1, x + 1);
        int ya = Math.max(0, y - 1) * W2, yc = y * W2, yb = Math.min(H2 - 1, y + 1) * W2;
        return (p[ya + xa] + p[ya + x] + p[ya + xb] + p[yc + xa] + p[yc + x] + p[yc + xb]
                + p[yb + xa] + p[yb + x] + p[yb + xb]) / 9f;
    }

    /** 3x3 variance (mean of squares - mean^2, >= 0) of a quad plane at (x, y), given its 3x3 mean. */
    private double v3(float[] p, int x, int y, double mean) {
        int xa = Math.max(0, x - 1), xb = Math.min(W2 - 1, x + 1);
        int ya = Math.max(0, y - 1) * W2, yc = y * W2, yb = Math.min(H2 - 1, y + 1) * W2;
        double s = sq(p[ya + xa]) + sq(p[ya + x]) + sq(p[ya + xb]) + sq(p[yc + xa]) + sq(p[yc + x]) + sq(p[yc + xb])
                + sq(p[yb + xa]) + sq(p[yb + x]) + sq(p[yb + xb]);
        return Math.max(0, s / 9 - mean * mean);
    }

    private static double sq(float v) {
        return (double) v * v;
    }

    static final float DEN_K = Float.parseFloat(System.getProperty("denK", "1.5"));   // range: x the remaining noise
    static final float DEN_SPACE = 1.6f;          // spatial sigma, in same-colour pixels (2 px steps)
    static final double DEN_MIN = Double.parseDouble(System.getProperty("denMin", "0"));

    /**
     * Noise reduction that follows the merge: the noise left in each pixel is the reference's noise
     * (camera noise model) / the merge's weight sum there (inverse-variance weights: var = var_ref /
     * wsum). An edge-preserving (bilateral) 5x5 same-colour filter whose range is DEN_K x that
     * noise: strong where the longer frames were rejected (only the short reference: its noise),
     * almost nothing where many frames were averaged - like Google's spatial denoise after the merge.
     * Returns the number of pixels changed.
     */
    private int adaptiveDenoise(float[] m, float[] wsum, double rS, double rO) {
        final float[] src = m.clone();
        final double R = white - (black[0] + black[1] + black[2] + black[3]) / 4;
        final float[] ws = new float[25];
        for (int dy = -2; dy <= 2; dy++)
            for (int dx = -2; dx <= 2; dx++)
                ws[(dy + 2) * 5 + dx + 2] = (float) Math.exp(-(dx * dx + dy * dy) / (2.0 * DEN_SPACE * DEN_SPACE));
        int[] cnt = new int[H];
        IntStream.range(4, H - 4).parallel().forEach(y -> {
            for (int x = 4; x < W - 4; x++) {
                int i = y * W + x;
                float bk = black[(y & 1) * 2 + (x & 1)];
                float v = src[i] - bk;
                double var = (rS * Math.max(0, v) / R + rO) * R * R / Math.max(1f, wsum[(y >> 1) * W2 + (x >> 1)]);
                double rng = DEN_K * DEN_K * var;
                if (rng < DEN_MIN) continue;                  // well merged: nothing to do
                double inv = 1.0 / (2 * rng), sw = 0, sv = 0;
                for (int dy = -2; dy <= 2; dy++) {
                    int row = (y + 2 * dy) * W;
                    for (int dx = -2; dx <= 2; dx++) {
                        float u = src[row + x + 2 * dx] - bk;
                        double d = u - v;
                        double w = ws[(dy + 2) * 5 + dx + 2] * Math.exp(-d * d * inv);
                        sw += w;
                        sv += w * u;
                    }
                }
                m[i] = (float) (sv / sw) + bk;
                cnt[y]++;
            }
        });
        int s = 0;
        for (int c : cnt) s += c;
        return s;
    }

    /** 3x3 box mean (edges clamped). */
    private static float[] box3(float[] in, int w, int h) {
        float[] tmp = new float[in.length], out = new float[in.length];
        IntStream.range(0, h).parallel().forEach(y -> {
            for (int x = 0; x < w; x++) {
                int xa = Math.max(0, x - 1), xb = Math.min(w - 1, x + 1);
                tmp[y * w + x] = (in[y * w + xa] + in[y * w + x] + in[y * w + xb]) / 3;
            }
        });
        IntStream.range(0, h).parallel().forEach(y -> {
            int ya = Math.max(0, y - 1), yb = Math.min(h - 1, y + 1);
            for (int x = 0; x < w; x++) out[y * w + x] = (tmp[ya * w + x] + tmp[y * w + x] + tmp[yb * w + x]) / 3;
        });
        return out;
    }

    // ---- #63 point 3: merge in the frequency domain (Hasinoff et al. 2016, section 5). Bench switch,
    // CPU only, HDR+ (equal exposures). Per Bayer position (4 half-res planes), overlapping TxT tiles
    // (half overlap, raised-cosine analysis window, sum = 1): per frequency the frame is pulled to the
    // reference where it differs more than the noise (A = |D|^2 / (|D|^2 + c var)), the result is
    // averaged, then a Wiener shrink per frequency with the noise left after the merge.
    static final boolean FREQ_MERGE = Boolean.parseBoolean(System.getProperty("freqMerge", "false"));
    static final int FM_T = Integer.getInteger("fmTile", 16);
    static final double FM_C = Double.parseDouble(System.getProperty("fmC", "8"));
    static final double FM_S = Double.parseDouble(System.getProperty("fmS", "1"));
    static final double FM_LO = Double.parseDouble(System.getProperty("fmLo", "0.25"));
    static final boolean FM_WIENER = !Boolean.getBoolean("fmNoWiener");
    static final boolean FM_SUB = !Boolean.getBoolean("fmNoSub");
    static final int[] FM_DBG = System.getProperty("fmDbg") == null ? null
            : java.util.Arrays.stream(System.getProperty("fmDbg").split(",")).mapToInt(Integer::parseInt).toArray();          // sub-pixel shift per tile
    static final int FM_LK_R = Integer.getInteger("fmLkR", 12);            // Lucas-Kanade half window (quads)

    private final class FreqMerge {
        final int T = FM_T, S = FM_T / 2, ny, nx;
        final float[] win = new float[FM_T * FM_T];
        final double w2, wsum1;
        final float[][] sum = new float[4][];      // planes, black subtracted (reference + merged frames)
        final float[][] ref = new float[4][];
        final float[][] tMean = new float[4][];    // per tile: mean reference signal (DN)
        final float[][] sumA = new float[4][], sumB = new float[4][];
        final double nS, nO, R;
        final int[] rev;
        final float[] cs, sn;
        int n = 1;
        final float[] refGb;                        // reference green (half res), blurred: sub-pixel shifts
        double subSum;
        long subN;

        FreqMerge(Raw rr, float[] refG, double nS, double nO) {
            refGb = FM_SUB ? gauss(refG, W2, H2, 1f) : null;
            this.nS = nS;
            this.nO = nO;
            R = white - (black[0] + black[1] + black[2] + black[3]) / 4.0;
            ny = (H2 - 1 + S) / S + 1;
            nx = (W2 - 1 + S) / S + 1;
            double a = 0, b = 0;
            for (int y = 0; y < T; y++)
                for (int x = 0; x < T; x++) {
                    double wy = 0.5 - 0.5 * Math.cos(2 * Math.PI * (y + 0.5) / T);
                    double wx = 0.5 - 0.5 * Math.cos(2 * Math.PI * (x + 0.5) / T);
                    win[y * T + x] = (float) (wy * wx);
                    a += wy * wx * wy * wx;
                    b += wy * wx;
                }
            w2 = a;
            wsum1 = b;
            int lg = Integer.numberOfTrailingZeros(T);
            rev = new int[T];
            for (int i = 0; i < T; i++) rev[i] = Integer.reverse(i) >>> (32 - lg);
            cs = new float[T / 2];
            sn = new float[T / 2];
            for (int i = 0; i < T / 2; i++) {
                cs[i] = (float) Math.cos(2 * Math.PI * i / T);
                sn[i] = (float) -Math.sin(2 * Math.PI * i / T);
            }
            for (int d = 0; d < 4; d++) {
                final int dd = d;
                final float bk = black[d];
                float[] p = new float[W2 * H2];
                IntStream.range(0, H2).parallel().forEach(qy -> {
                    for (int qx = 0; qx < W2; qx++) p[qy * W2 + qx] = rr.get(2 * qy + dd / 2, 2 * qx + dd % 2) - bk;
                });
                ref[d] = p;
                sum[d] = p.clone();
                sumA[d] = new float[ny * nx];
                sumB[d] = new float[ny * nx];
                float[] tm = new float[ny * nx];
                IntStream.range(0, ny).parallel().forEach(ty -> {
                    for (int tx = 0; tx < nx; tx++) {
                        double s = 0;
                        int oy = ty * S - S, ox = tx * S - S;
                        for (int y = 0; y < T; y++) {
                            int yy = Math.max(0, Math.min(H2 - 1, oy + y));
                            for (int x = 0; x < T; x++)
                                s += win[y * T + x] * p[yy * W2 + Math.max(0, Math.min(W2 - 1, ox + x))];
                        }
                        tm[ty * nx + tx] = (float) Math.max(0, s / wsum1);
                    }
                });
                tMean[d] = tm;
            }
        }

        /** Noise variance of one pixel (DN^2) at signal x (DN, black subtracted). */
        double var(double x) {
            return (nS * Math.max(0, x) / R + nO) * R * R;
        }

        /** In-place 1D FFT of length T (stride st from off); inverse without the 1/T. */
        void fft(float[] re, float[] im, int off, int st, boolean inv) {
            for (int i = 0; i < T; i++) {
                int j = rev[i];
                if (j > i) {
                    int a = off + i * st, b = off + j * st;
                    float t = re[a]; re[a] = re[b]; re[b] = t;
                    t = im[a]; im[a] = im[b]; im[b] = t;
                }
            }
            for (int len = 2; len <= T; len <<= 1) {
                int half = len >> 1, step = T / len;
                for (int i = 0; i < T; i += len)
                    for (int k = 0; k < half; k++) {
                        float wr = cs[k * step], wi = inv ? -sn[k * step] : sn[k * step];
                        int a = off + (i + k) * st, b = off + (i + k + half) * st;
                        float xr = re[b] * wr - im[b] * wi, xi = re[b] * wi + im[b] * wr;
                        re[b] = re[a] - xr;
                        im[b] = im[a] - xi;
                        re[a] += xr;
                        im[a] += xi;
                    }
            }
        }

        void fft2(float[] re, float[] im, boolean inv) {
            for (int y = 0; y < T; y++) fft(re, im, y * T, 1, inv);
            for (int x = 0; x < T; x++) fft(re, im, x, T, inv);
        }

        /** Windowed tile of a plane into re (im = 0). */
        void load(float[] p, int oy, int ox, float[] re, float[] im) {
            for (int y = 0; y < T; y++) {
                int yy = Math.max(0, Math.min(H2 - 1, oy + y));
                for (int x = 0; x < T; x++) {
                    re[y * T + x] = win[y * T + x] * p[yy * W2 + Math.max(0, Math.min(W2 - 1, ox + x))];
                    im[y * T + x] = 0;
                }
            }
        }

        /** Inverse-FFT'd tile (re, scaled 1/T^2) added into the plane (inside the image only). */
        void addBack(float[] re, float[] dst, int oy, int ox) {
            float sc = 1f / (T * T);
            for (int y = 0; y < T; y++) {
                int yy = oy + y;
                if (yy < 0 || yy >= H2) continue;
                for (int x = 0; x < T; x++) {
                    int xx = ox + x;
                    if (xx >= 0 && xx < W2) dst[yy * W2 + xx] += re[y * T + x] * sc;
                }
            }
        }

        static float bil(float[] p, int w, int h, float y, float x) {
            y = Math.max(0, Math.min(h - 1.001f, y));
            x = Math.max(0, Math.min(w - 1.001f, x));
            int iy = (int) y, ix = (int) x;
            float ay = y - iy, ax = x - ix;
            int i = iy * w + ix;
            return (1 - ay) * ((1 - ax) * p[i] + ax * p[i + 1]) + ay * ((1 - ax) * p[i + w] + ax * p[i + w + 1]);
        }

        /**
         * Shift (dy, dx, quads) of every merge tile: the alignment's shift at the tile centre, refined
         * by two Lucas-Kanade steps on the blurred green (frame(q + s) ~ reference(q)).
         */
        float[][] tileShifts(float[] g, int[][][] sh, float rk) {
            float[] fy = new float[ny * nx], fx = new float[ny * nx];
            float[] gb = FM_SUB && g != null ? gauss(g, W2, H2, 1f) : null;
            double[] ds = new double[ny];
            int[] dn = new int[ny];
            IntStream.range(0, ny).parallel().forEach(ty -> {
                for (int tx = 0; tx < nx; tx++) {
                    int cy = Math.max(0, Math.min(H2 - 1, ty * S)), cx = Math.max(0, Math.min(W2 - 1, tx * S));
                    float sy = shiftF(sh, cy, cx, 0), sx = shiftF(sh, cy, cx, 1);
                    if (gb != null) {
                        float dy0 = 0, dx0 = 0;
                        boolean ok = true;
                        for (int it = 0; it < 2 && ok; it++) {
                            double a11 = 0, a12 = 0, a22 = 0, b1 = 0, b2 = 0;
                            for (int y = cy - FM_LK_R; y <= cy + FM_LK_R; y += 1) {
                                if (y < 1 || y >= H2 - 1) continue;
                                for (int x = cx - FM_LK_R; x <= cx + FM_LK_R; x++) {
                                    if (x < 1 || x >= W2 - 1) continue;
                                    float py = y + sy + dy0, px = x + sx + dx0;
                                    float f = bil(gb, W2, H2, py, px) / rk;
                                    float gy = (bil(gb, W2, H2, py + 1, px) - bil(gb, W2, H2, py - 1, px)) / (2 * rk);
                                    float gx = (bil(gb, W2, H2, py, px + 1) - bil(gb, W2, H2, py, px - 1)) / (2 * rk);
                                    float e = refGb[y * W2 + x] - f;
                                    a11 += gy * gy; a12 += gy * gx; a22 += gx * gx;
                                    b1 += gy * e; b2 += gx * e;
                                }
                            }
                            double det = a11 * a22 - a12 * a12, tr = a11 + a22;
                            // weak or one-directional structure: no refinement (noise would move it)
                            double lmin = tr / 2 - Math.sqrt(Math.max(0, tr * tr / 4 - det));
                            double nv = var(Math.max(0, refGb[cy * W2 + cx])) / 2;   // gradient noise ~
                            // (blurred noise: gradient variance ~0.02 var per pixel; 4x that over the window)
                            if (det <= 0 || lmin < 0.08 * nv * (2 * FM_LK_R + 1) * (2 * FM_LK_R + 1)) { ok = false; break; }
                            dy0 += (float) ((a22 * b1 - a12 * b2) / det);
                            dx0 += (float) ((a11 * b2 - a12 * b1) / det);
                            if (Math.abs(dy0) > 1.5f || Math.abs(dx0) > 1.5f) { ok = false; break; }
                        }
                        if (ok) {
                            sy += dy0;
                            sx += dx0;
                            ds[ty] += Math.hypot(dy0, dx0);
                            dn[ty]++;
                        }
                    }
                    fy[ty * nx + tx] = sy;
                    fx[ty * nx + tx] = sx;
                }
            });
            for (int i = 0; i < ny; i++) { subSum += ds[i]; subN += dn[i]; }
            return new float[][]{fy, fx};
        }

        /** Merges one aligned frame; returns its mean use (1 - A, 1 = fully averaged). */
        double addFrame(Raw r, float[] g, int[][][] sh, float rk) {
            double[] use = new double[ny * 4];
            final float[][] ts = FM_SUB ? tileShifts(g, sh, rk) : null;
            for (int d = 0; d < 4; d++) {
                final int dd = d;
                final float bk = black[d];
                final float[] fp = new float[W2 * H2];    // this Bayer position: unshifted (sub) or aligned
                IntStream.range(0, H2).parallel().forEach(qy -> {
                    for (int qx = 0; qx < W2; qx++) {
                        if (ts != null) {
                            fp[qy * W2 + qx] = (r.get(2 * qy + dd / 2, 2 * qx + dd % 2) - bk) / rk;
                            continue;
                        }
                        float fy = Math.max(0, Math.min(H2 - 1.001f, qy + shiftF(sh, qy, qx, 0)));
                        float fx = Math.max(0, Math.min(W2 - 1.001f, qx + shiftF(sh, qy, qx, 1)));
                        int sy = (int) fy, sx = (int) fx;
                        float ay = fy - sy, ax = fx - sx;
                        int yy = 2 * sy + dd / 2, xx = 2 * sx + dd % 2;
                        float v = (1 - ay) * ((1 - ax) * r.get(yy, xx) + ax * r.get(yy, xx + 2))
                                + ay * ((1 - ax) * r.get(yy + 2, xx) + ax * r.get(yy + 2, xx + 2));
                        fp[qy * W2 + qx] = (v - bk) / rk;
                    }
                });
                final float[] rp = ref[d], dst = sum[d], tm = tMean[d], sa = sumA[d], sb = sumB[d];
                for (int par = 0; par < 2; par++) {      // even / odd tile rows: no overlap inside a pass
                    final int pp = par;
                    IntStream.range(0, (ny + 1 - pp) / 2).parallel().forEach(h -> {
                        int ty = 2 * h + pp;
                        float[] ar = new float[T * T], ai = new float[T * T], br = new float[T * T], bi = new float[T * T];
                        double u = 0;
                        for (int tx = 0; tx < nx; tx++) {
                            int oy = ty * S - S, ox = tx * S - S, ti = ty * nx + tx;
                            load(rp, oy, ox, ar, ai);
                            float fy = 0, fx = 0;
                            if (ts != null) {
                                float sy = ts[0][ti], sx = ts[1][ti];
                                int iy = Math.round(sy), ix = Math.round(sx);
                                fy = sy - iy;
                                fx = sx - ix;
                                load(fp, oy + iy, ox + ix, br, bi);
                            } else {
                                load(fp, oy, ox, br, bi);
                            }
                            fft2(ar, ai, false);
                            fft2(br, bi, false);
                            if (fy != 0 || fx != 0) {             // the fraction: exact shift (phase ramp)
                                for (int v = 0; v < T; v++) {
                                    int kv = v <= T / 2 ? v : v - T;
                                    for (int w = 0; w < T; w++) {
                                        int kw = w <= T / 2 ? w : w - T;
                                        if (2 * Math.abs(kv) == T || 2 * Math.abs(kw) == T) continue;
                                        double ph = 2 * Math.PI * (kv * fy + kw * fx) / T;
                                        float c = (float) Math.cos(ph), sn2 = (float) Math.sin(ph);
                                        int i = v * T + w;
                                        float xr = br[i] * c - bi[i] * sn2, xi = br[i] * sn2 + bi[i] * c;
                                        br[i] = xr;
                                        bi[i] = xi;
                                    }
                                }
                            }
                            double cv = FM_C * var(tm[ti]) * w2;
                            double ma = 0, mb = 0;
                            for (int i = 0; i < T * T; i++) {
                                float dr = ar[i] - br[i], di = ai[i] - bi[i];
                                double d2 = dr * dr + di * di;
                                float a = (float) (d2 / (d2 + cv + 1e-12));
                                br[i] += a * dr;
                                bi[i] += a * di;
                                ma += a;
                                mb += (1 - a) * (1 - a);
                            }
                            ma /= T * T;
                            mb /= T * T;
                            if (FM_DBG != null && dd == 1 && ty == FM_DBG[0] && tx == FM_DBG[1])
                                System.out.printf(java.util.Locale.US, "FMDBG mean %.2f var %.2f cv %.1f meanA %.3f  shift %.2f,%.2f%n",
                                        tm[ti], var(tm[ti]), cv, ma, fy, fx);
                            sa[ti] += (float) ma;
                            sb[ti] += (float) mb;
                            u += 1 - ma;
                            fft2(br, bi, true);
                            addBack(br, dst, oy, ox);
                        }
                        use[ty * 4 + dd] = u / nx;
                    });
                }
            }
            n++;
            double s = 0;
            for (double v : use) s += v;
            return s / use.length;
        }

        /** Mean merged result into acc (black added); effective frame count into wsum (half res). */
        void finish(float[] acc, float[] wsum) {
            Arrays.fill(wsum, 0f);
            for (int d = 0; d < 4; d++) {
                final int dd = d;
                final float bk = black[d];
                final float[] p = sum[d];
                IntStream.range(0, H2).parallel().forEach(qy -> {
                    for (int qx = 0; qx < W2; qx++) acc[(2 * qy + dd / 2) * W + 2 * qx + dd % 2] = p[qy * W2 + qx] / n + bk;
                });
                sum[d] = ref[d] = null;
                // effective frame count per tile, spread with the window (sum of windows = 1)
                final float[] sa = sumA[d], sb = sumB[d];
                for (int par = 0; par < 2; par++) {
                    final int pp = par;
                    IntStream.range(0, (ny + 1 - pp) / 2).parallel().forEach(h -> {
                        int ty = 2 * h + pp;
                        for (int tx = 0; tx < nx; tx++) {
                            int ti = ty * nx + tx, oy = ty * S - S, ox = tx * S - S;
                            double f = ((1 + sa[ti]) * (1 + sa[ti]) + sb[ti]) / ((double) n * n);
                            float ne = (float) (0.25 / f);
                            for (int y = 0; y < T; y++) {
                                int yy = oy + y;
                                if (yy < 0 || yy >= H2) continue;
                                for (int x = 0; x < T; x++) {
                                    int xx = ox + x;
                                    if (xx >= 0 && xx < W2) wsum[yy * W2 + xx] += ne * win[y * T + x];
                                }
                            }
                        }
                    });
                }
            }
        }

        /** Wiener shrink of the merged Bayer data, same tiles; returns the number of tiles changed. */
        int wiener(float[] acc) {
            int[] cnt = new int[ny];
            for (int d = 0; d < 4; d++) {
                final int dd = d;
                final float bk = black[d];
                float[] p = new float[W2 * H2], out = new float[W2 * H2];
                IntStream.range(0, H2).parallel().forEach(qy -> {
                    for (int qx = 0; qx < W2; qx++) p[qy * W2 + qx] = acc[(2 * qy + dd / 2) * W + 2 * qx + dd % 2] - bk;
                });
                final float[] sa = sumA[d], sb = sumB[d];
                final float[] fw = new float[T * T];          // frequency-dependent strength
                for (int y = 0; y < T; y++)
                    for (int x = 0; x < T; x++) {
                        int fy = y <= T / 2 ? y : y - T, fx = x <= T / 2 ? x : x - T;
                        double rr = Math.min(1, Math.sqrt(fy * fy + fx * fx) / (T / 2.0));
                        fw[y * T + x] = (float) (FM_S * (FM_LO + (1 - FM_LO) * rr));
                    }
                for (int par = 0; par < 2; par++) {
                    final int pp = par;
                    IntStream.range(0, (ny + 1 - pp) / 2).parallel().forEach(h -> {
                        int ty = 2 * h + pp;
                        float[] re = new float[T * T], im = new float[T * T];
                        for (int tx = 0; tx < nx; tx++) {
                            int ti = ty * nx + tx, oy = ty * S - S, ox = tx * S - S;
                            load(p, oy, ox, re, im);
                            fft2(re, im, false);
                            double f = ((1 + sa[ti]) * (1 + sa[ti]) + sb[ti]) / ((double) n * n);
                            double v = var(re[0] / wsum1) * w2 * f;
                            for (int i = 1; i < T * T; i++) {
                                double p2 = re[i] * re[i] + im[i] * im[i];
                                float g = (float) (p2 / (p2 + fw[i] * v + 1e-12));
                                re[i] *= g;
                                im[i] *= g;
                            }
                            fft2(re, im, true);
                            addBack(re, out, oy, ox);
                            cnt[ty]++;
                        }
                    });
                }
                IntStream.range(0, H2).parallel().forEach(qy -> {
                    for (int qx = 0; qx < W2; qx++) acc[(2 * qy + dd / 2) * W + 2 * qx + dd % 2] = out[qy * W2 + qx] + bk;
                });
            }
            int s = 0;
            for (int c : cnt) s += c;
            return s;
        }
    }

    // ---- #63: sub-pixel alignment in the existing merge (bench switch -DsubAlign, CPU path). The tile
    // shifts are refined on a finer grid (SUB_S quads) by Lucas-Kanade steps on the blurred green; every
    // sampler of the frame then uses that field (shiftF), the accumulation samples with a Catmull-Rom
    // cubic (clamped to the 2x2 neighbours: no ringing at bright edges) instead of bilinear (blur).
    static final boolean SUB_ALIGN = Boolean.getBoolean("subAlign");
    // dev08 (#159 handheld night): the long frames are aligned to the FIRST long frame (not chained to the previous:
    // rounding errors added up over 11 frames); CPU and GPU. Bench: -DlongRefOff=true = the old chain.
    // Bench only (off): -DlongRefSub=true also refines them to sub-pixel against it (the 1/31 s reference is noise)
    static final boolean LONG_REF = !Boolean.getBoolean("longRefOff");
    static final boolean LONG_REF_SUB = Boolean.getBoolean("longRefSub");

    /** g (half res) sampled at q + sh(q) (whole quads, tile field): the frame in the reference geometry. */
    private float[] warpInt(float[] g, int[][][] sh) {
        float[] o = new float[g.length];
        IntStream.range(0, H2).parallel().forEach(y -> {
            for (int x = 0; x < W2; x++) {
                int yy = Math.max(0, Math.min(H2 - 1, Math.round(y + shiftF(sh, y, x, 0))));
                int xx = Math.max(0, Math.min(W2 - 1, Math.round(x + shiftF(sh, y, x, 1))));
                o[y * W2 + x] = g[yy * W2 + xx];
            }
        });
        return o;
    }
    static final boolean SUB_CUBIC = !Boolean.getBoolean("subNoCubic");
    static final boolean SUB_CLAMP = !Boolean.getBoolean("subNoClamp");
    static final int SUB_S = Integer.getInteger("subStep", 16);
    static final int SUB_R = Integer.getInteger("subR", 12);
    private int[][][] subSh;
    private float[][] subGrid;
    private int subGy, subGx;

    /** Refined shift field (quads) of a frame: [0] = dy, [1] = dx on the SUB_S grid; mean |refinement| into stat. */
    private float[][] refineShifts(float[] gb, float[] refGb, int[][][] sh, float rk, double nS, double nO, double[] stat) {
        final int gy = (H2 - 1) / SUB_S + 2, gx = (W2 - 1) / SUB_S + 2;
        final double R = white - (black[0] + black[1] + black[2] + black[3]) / 4.0;
        float[] dy = new float[gy * gx], dx = new float[gy * gx];
        final boolean[] ok0 = new boolean[gy * gx];
        float[] by = new float[gy * gx], bx = new float[gy * gx];
        IntStream.range(0, gy).parallel().forEach(i -> {
            for (int j = 0; j < gx; j++) {
                int o = i * gx + j;
                int cy = Math.min(H2 - 1, i * SUB_S), cx = Math.min(W2 - 1, j * SUB_S);
                float sy = shiftF(sh, cy, cx, 0), sx = shiftF(sh, cy, cx, 1);
                by[o] = sy;
                bx[o] = sx;
                float d0 = 0, d1 = 0;
                boolean good = true;
                for (int it = 0; it < 2 && good; it++) {
                    double a11 = 0, a12 = 0, a22 = 0, b1 = 0, b2 = 0;
                    for (int y = Math.max(1, cy - SUB_R); y <= Math.min(H2 - 2, cy + SUB_R); y++)
                        for (int x = Math.max(1, cx - SUB_R); x <= Math.min(W2 - 2, cx + SUB_R); x++) {
                            float py = y + sy + d0, px = x + sx + d1;
                            float f = FreqMerge.bil(gb, W2, H2, py, px) / rk;
                            float gyv = (FreqMerge.bil(gb, W2, H2, py + 1, px) - FreqMerge.bil(gb, W2, H2, py - 1, px)) / (2 * rk);
                            float gxv = (FreqMerge.bil(gb, W2, H2, py, px + 1) - FreqMerge.bil(gb, W2, H2, py, px - 1)) / (2 * rk);
                            float e = refGb[y * W2 + x] - f;
                            a11 += gyv * gyv; a12 += gyv * gxv; a22 += gxv * gxv;
                            b1 += gyv * e; b2 += gxv * e;
                        }
                    double det = a11 * a22 - a12 * a12, tr = a11 + a22;
                    double lmin = tr / 2 - Math.sqrt(Math.max(0, tr * tr / 4 - det));
                    double nv = (nS * Math.max(0, refGb[cy * W2 + cx]) / R + nO) * R * R / 2;
                    // weak / one-directional structure: no refinement (noise would move it)
                    if (det <= 0 || lmin < 0.08 * nv * (2 * SUB_R + 1) * (2 * SUB_R + 1)) { good = false; break; }
                    d0 += (float) ((a22 * b1 - a12 * b2) / det);
                    d1 += (float) ((a11 * b2 - a12 * b1) / det);
                    if (Math.abs(d0) > 1.5f || Math.abs(d1) > 1.5f) good = false;
                }
                if (good) { dy[o] = d0; dx[o] = d1; ok0[o] = true; }
            }
        });
        // grid points without a refinement: the mean of refined neighbours (a few passes), else 0
        boolean[] ok = ok0;
        for (int pass = 0; pass < 4; pass++) {
            boolean[] ok2 = ok.clone();
            for (int i = 0; i < gy; i++)
                for (int j = 0; j < gx; j++) {
                    int o = i * gx + j;
                    if (ok[o]) continue;
                    float sy = 0, sx = 0; int c = 0;
                    for (int a = -1; a <= 1; a++)
                        for (int b = -1; b <= 1; b++) {
                            int ii = i + a, jj = j + b;
                            if (ii < 0 || jj < 0 || ii >= gy || jj >= gx || !ok[ii * gx + jj]) continue;
                            sy += dy[ii * gx + jj]; sx += dx[ii * gx + jj]; c++;
                        }
                    if (c >= 2) { dy[o] = sy / c; dx[o] = sx / c; ok2[o] = true; }
                }
            ok = ok2;
        }
        double s = 0; int c = 0;
        for (int o = 0; o < dy.length; o++) {
            if (ok[o]) { s += Math.hypot(dy[o], dx[o]); c++; }
            else { dy[o] = 0; dx[o] = 0; }
            dy[o] += by[o];
            dx[o] += bx[o];
        }
        stat[0] = c > 0 ? s / c : 0;
        stat[1] = (double) c / dy.length;
        subGy = gy;
        subGx = gx;
        return new float[][]{dy, dx};
    }

    /** Catmull-Rom weights at fraction t (taps -1, 0, 1, 2). */
    private static void crW(float t, float[] w) {
        float t2 = t * t, t3 = t2 * t;
        w[0] = (-t3 + 2 * t2 - t) / 2;
        w[1] = (3 * t3 - 5 * t2 + 2) / 2;
        w[2] = (-3 * t3 + 4 * t2 + t) / 2;
        w[3] = (t3 - t2) / 2;
    }

    /** Shift at a quad, bilinear between the tile centres (sub-pixel, no jumps at tile borders). */
    private float shiftF(int[][][] sh, int qy, int qx, int k) {
        if (sh == subSh && subGrid != null) {             // #63: the refined sub-pixel field of this frame
            float fy = Math.max(0, Math.min(subGy - 1.001f, (float) qy / SUB_S));
            float fx = Math.max(0, Math.min(subGx - 1.001f, (float) qx / SUB_S));
            int i = (int) fy, j = (int) fx;
            float a = fy - i, b = fx - j;
            float[] f = subGrid[k];
            int o = i * subGx + j;
            return (f[o] * (1 - b) + f[o + 1] * b) * (1 - a) + (f[o + subGx] * (1 - b) + f[o + subGx + 1] * b) * a;
        }
        int ty = sh.length, tx = sh[0].length;
        float fy = Math.max(0, Math.min(ty - 1.001f, (qy + 0.5f) / TILE - 0.5f));
        float fx = Math.max(0, Math.min(tx - 1.001f, (qx + 0.5f) / TILE - 0.5f));
        if (ty == 1 || tx == 1) return sh[Math.min(ty - 1, qy / TILE)][Math.min(tx - 1, qx / TILE)][k];
        int i = (int) fy, j = (int) fx;
        float a = fy - i, b = fx - j;
        return (sh[i][j][k] * (1 - b) + sh[i][j + 1][k] * b) * (1 - a) + (sh[i + 1][j][k] * (1 - b) + sh[i + 1][j + 1][k] * b) * a;
    }

    private int shiftOf(int[][][] sh, int qy, int qx, int k) {
        int i = Math.min(sh.length - 1, qy / TILE), j = Math.min(sh[0].length - 1, qx / TILE);
        return sh[i][j][k];
    }

    /**
     * Median of g / prev over pixels where prev is well above the noise (> 30 raw units) and both
     * are below the clip level; 0 if too few such pixels.
     */
    private float[] refGmCache, refGmSrc;

    /** 3x3 median of the reference green (the motion test of longer frames: no single outliers). */
    private float[] refGm() {
        return refGmCache;
    }

    private static float measuredRatio(float[] g, float[] prev, float clip) {
        int step = Math.max(1, g.length / 400_000);
        float[] r = new float[g.length / step + 1];
        int n = 0;
        for (int i = 0; i < g.length; i += step) {
            float p = prev[i], v = g[i];
            if (p > 30 && p < clip && v > 0 && v < clip) r[n++] = v / p;
        }
        if (n < 2000) return 0;
        Arrays.sort(r, 0, n);
        return r[n / 2];
    }

    private static float log2(float v) {
        return (float) (Math.log(v) / Math.log(2));
    }

    /** log2 with ~1e-4 error (exponent bits + ln(mantissa) polynomial / ln 2). */
    private static float fastLog2(float v) {
        int b = Float.floatToRawIntBits(v);
        float e = ((b >> 23) & 255) - 127;
        float m = Float.intBitsToFloat((b & 0x7FFFFF) | 0x3F800000);
        float ln = -1.7417939f + (2.8212026f + (-1.4699568f + (0.44717955f - 0.056570851f * m) * m) * m) * m;
        return e + ln * 1.4426950f;
    }

    /** 2^x with ~1e-4 relative error. */
    private static float fastExp2(float x) {
        if (x < -126) return 0;
        if (x > 127) x = 127;
        int i = (int) Math.floor(x);
        float f = x - i;
        float p = 1 + f * (0.6931472f + f * (0.2402265f + f * (0.0555041f + f * 0.0096181f)));
        return Float.intBitsToFloat((i + 127) << 23) * p;
    }

    private static int bin(float v, float lvMax, int nb) {
        int b = (int) (log2(Math.max(v, 1)) / lvMax * nb);
        return Math.min(nb - 1, Math.max(0, b));
    }

    private static void fillNaN(float[] v) {
        int first = -1;
        for (int i = 0; i < v.length; i++) if (!Float.isNaN(v[i])) {
            first = i;
            break;
        }
        if (first < 0) {
            Arrays.fill(v, 1f);
            return;
        }
        for (int i = 0; i < first; i++) v[i] = v[first];
        for (int i = first + 1; i < v.length; i++) if (Float.isNaN(v[i])) v[i] = v[i - 1];
    }

    /** A pixel far above all 8 same-colour neighbours (distance 2) gets their median. */
    private int removeHotPixels(float[] m) {
        int[] count = new int[H];
        float[] copy = m.clone();
        // (3-pixel border: the neighbour test below reads up to 3 rows / columns away - with 2 it
        // read past the last row: ArrayIndexOutOfBounds on the phone, 2026-11-17)
        IntStream.range(3, H - 3).parallel().forEach(y -> {
            float[] nb = new float[8];
            for (int x = 3; x < W - 3; x++) {
                float bk = black[(y % 2) * 2 + x % 2];
                float v = copy[y * W + x];
                int n = 0;
                float mx = -1;
                for (int dy = -2; dy <= 2; dy += 2) {
                    for (int dx = -2; dx <= 2; dx += 2) {
                        if (dy == 0 && dx == 0) continue;
                        float u = copy[(y + dy) * W + x + dx];
                        nb[n++] = u;
                        mx = Math.max(mx, u);
                    }
                }
                if (v <= mx + 12) continue;
                Arrays.sort(nb);
                float med = (nb[3] + nb[4]) / 2;
                // a tiny light / star covers its direct neighbours (other colours, 1 px) too - a hot
                // pixel does not (it destroyed the cores of distant lamps in the astro merge,
                // 2026-11-17): same test as fixWarm
                float excess = v - Math.max(mx, med);
                float raise = -1e9f;
                int i0 = y * W + x;
                for (int j : new int[]{i0 - 1, i0 + 1, i0 - W, i0 + W}) {
                    raise = Math.max(raise, copy[j] - (copy[j - 2] + copy[j + 2] + copy[j - 2 * W] + copy[j + 2 * W]) / 4);
                }
                if (!Boolean.getBoolean("oldHot") && raise > WARM_NEIGHBOUR * excess) continue;
                if (v - bk > 2 * (med - bk) + 12) {
                    m[y * W + x] = med;
                    count[y]++;
                }
            }
        });
        int s = 0;
        for (int c : count) s += c;
        return s;
    }

    private static float bilinear(float[] a, int w, int h, float fx, float fy) {
        return bilinearAt(a, 0, w, h, fx, fy);
    }

    /** bilinear of the w x h plane starting at off */
    private static float bilinearAt(float[] a, int off, int w, int h, float fx, float fy) {
        fx = Math.max(0, Math.min(w - 1.001f, fx));
        fy = Math.max(0, Math.min(h - 1.001f, fy));
        int x0 = (int) fx, y0 = (int) fy;
        float ax = fx - x0, ay = fy - y0;
        return (a[off + y0 * w + x0] * (1 - ax) + a[off + y0 * w + x0 + 1] * ax) * (1 - ay)
                + (a[off + (y0 + 1) * w + x0] * (1 - ax) + a[off + (y0 + 1) * w + x0 + 1] * ax) * ay;
    }

    /** Bayer value with mirrored borders. */
    private float at(float[] m, int y, int x) {
        if (y < 0) y = -y;
        if (x < 0) x = -x;
        if (y >= H) y = 2 * H - 2 - y;
        if (x >= W) x = 2 * W - 2 - x;
        return m[y * W + x];
    }

    /** Malvar-He-Cutler demosaicing at (y, x): rgb[0..2]. */
    private void demosaic(float[] m, int y, int x, float[] rgb) {
        if (y >= 2 && x >= 2 && y < H - 2 && x < W - 2) {
            demosaicInner(m, y, x, rgb);
            return;
        }
        int p = (y % 2) * 2 + x % 2;
        int c = color[p];
        float C = at(m, y, x);
        if (c == 1) {
            // green site: the colour of the horizontal neighbours
            int ch = color[(y % 2) * 2 + (x + 1) % 2];
            float hz = (5 * C + 4 * (at(m, y, x - 1) + at(m, y, x + 1))
                    - (at(m, y - 1, x - 1) + at(m, y - 1, x + 1) + at(m, y + 1, x - 1) + at(m, y + 1, x + 1))
                    - (at(m, y, x - 2) + at(m, y, x + 2)) + 0.5f * (at(m, y - 2, x) + at(m, y + 2, x))) / 8;
            float vt = (5 * C + 4 * (at(m, y - 1, x) + at(m, y + 1, x))
                    - (at(m, y - 1, x - 1) + at(m, y - 1, x + 1) + at(m, y + 1, x - 1) + at(m, y + 1, x + 1))
                    - (at(m, y - 2, x) + at(m, y + 2, x)) + 0.5f * (at(m, y, x - 2) + at(m, y, x + 2))) / 8;
            rgb[1] = C;
            if (ch == 0) {
                rgb[0] = hz;
                rgb[2] = vt;
            } else {
                rgb[2] = hz;
                rgb[0] = vt;
            }
        } else {
            float g = (4 * C + 2 * (at(m, y - 1, x) + at(m, y + 1, x) + at(m, y, x - 1) + at(m, y, x + 1))
                    - (at(m, y - 2, x) + at(m, y + 2, x) + at(m, y, x - 2) + at(m, y, x + 2))) / 8;
            float o = (6 * C + 2 * (at(m, y - 1, x - 1) + at(m, y - 1, x + 1) + at(m, y + 1, x - 1) + at(m, y + 1, x + 1))
                    - 1.5f * (at(m, y - 2, x) + at(m, y + 2, x) + at(m, y, x - 2) + at(m, y, x + 2))) / 8;
            rgb[1] = g;
            if (c == 0) {
                rgb[0] = C;
                rgb[2] = o;
            } else {
                rgb[2] = C;
                rgb[0] = o;
            }
        }
    }

    /** demosaic() without border handling (2 <= y < H-2, 2 <= x < W-2). */
    static final boolean DEM_CLAMP = !Boolean.getBoolean("noDemClamp");

    private static float clamp2(float v, float a, float b) {
        return Math.max(Math.min(a, b), Math.min(Math.max(a, b), v));
    }

    private static float clamp4(float v, float a, float b, float c, float d) {
        float lo = Math.min(Math.min(a, b), Math.min(c, d)), hi = Math.max(Math.max(a, b), Math.max(c, d));
        return Math.max(lo, Math.min(hi, v));
    }

    private void demosaicInner(float[] m, int y, int x, float[] rgb) {
        final int w = W, i = y * w + x;
        int c = color[(y & 1) * 2 + (x & 1)];
        float C = m[i];
        if (c == 1) {
            float diag = m[i - w - 1] + m[i - w + 1] + m[i + w - 1] + m[i + w + 1];
            float hz = (5 * C + 4 * (m[i - 1] + m[i + 1]) - diag - (m[i - 2] + m[i + 2])
                    + 0.5f * (m[i - 2 * w] + m[i + 2 * w])) / 8;
            float vt = (5 * C + 4 * (m[i - w] + m[i + w]) - diag - (m[i - 2 * w] + m[i + 2 * w])
                    + 0.5f * (m[i - 2] + m[i + 2])) / 8;
            if (DEM_CLAMP) {
                // no overshoot beyond the neighbours that were interpolated (Malvar's gradient term
                // made dark dots in tiny bright lights and a dotted line at hard clip edges)
                hz = clamp2(hz, m[i - 1], m[i + 1]);
                vt = clamp2(vt, m[i - w], m[i + w]);
            }
            rgb[1] = C;
            if (color[(y & 1) * 2 + ((x + 1) & 1)] == 0) {
                rgb[0] = hz;
                rgb[2] = vt;
            } else {
                rgb[2] = hz;
                rgb[0] = vt;
            }
        } else {
            float cross2 = m[i - 2 * w] + m[i + 2 * w] + m[i - 2] + m[i + 2];
            float g = (4 * C + 2 * (m[i - w] + m[i + w] + m[i - 1] + m[i + 1]) - cross2) / 8;
            float o = (6 * C + 2 * (m[i - w - 1] + m[i - w + 1] + m[i + w - 1] + m[i + w + 1]) - 1.5f * cross2) / 8;
            if (DEM_CLAMP) {
                g = clamp4(g, m[i - w], m[i + w], m[i - 1], m[i + 1]);
                o = clamp4(o, m[i - w - 1], m[i - w + 1], m[i + w - 1], m[i + w + 1]);
            }
            rgb[1] = g;
            if (c == 0) {
                rgb[0] = C;
                rgb[2] = o;
            } else {
                rgb[2] = C;
                rgb[0] = o;
            }
        }
    }

    // sharpening (unsharp mask on the luminance only, as camera JPEGs do; the raw data have no
    // sharpening at all): detail = Y - blur(Y); changes below SHARP_THRESH levels (noise) are
    // ignored, the rest x SHARP_AMOUNT; less in the shadows (strongly brightened = noisy)
    static final float SHARP_SIGMA = 1.0f, SHARP_THRESH = 2f, SHARP_DARK = 48f;
    // user setting "Sharpening" (master, sent to all cameras): Off / Low / Normal / Strong
    static final String[] SHARP_NAMES = {"Off", "Low", "Normal", "Strong"};
    static final float[] SHARP_AMOUNTS = {0f, 0.4f, 0.7f, 1.0f};
    static final int SHARP_DEFAULT = 2;
    static volatile int sharpLevel = Integer.getInteger("sharp", SHARP_DEFAULT);   // bench: -Dsharp=0..3
    // V0.205 dev05 user setting "Light colour" (astro only, master, sent to all cameras): White = the old
    // neutral white cores, Soft / Full = clipped light cores take the colour of their glow (lights bench
    // data/lights_bench_0026, 2026-12-12: no rings or broken trails, unlike merging the short frames)
    static final String[] LIGHT_NAMES = {"White", "Soft", "Full"};
    static final float[] LIGHT_SAT = {0f, 0.6f, 1.0f};      // how much of the glow's colour the core keeps
    static final float[] LIGHT_WHITEN = {0f, 0.7f, 0.45f};  // whiter towards the centre of a large core
    static final int LIGHT_DEFAULT = 1;
    static volatile int lightColour = Integer.getInteger("lightColour", LIGHT_DEFAULT);   // bench: -DlightColour=0..2

    /**
     * Astro light colour (V0.205 dev05): the clipped cores of lights (quads whose dilated clip level
     * cd >= 0.95) get the colour of the glow around them - a ring of unclipped quads, weighted by
     * brightness, spread inwards by normalised blurs of growing size - whiter towards the centre of a
     * large core. Result: lightTint, the target colour of the neutral-white step (m is only read).
     */
    private String lightRecon(float[] m, float[] cd) {
        long t0 = now();
        int lev = Math.max(0, Math.min(LIGHT_NAMES.length - 1, lightColour));
        final int n = W2 * H2;
        int sr = 0, sb = 0, sg1 = -1, sg2 = -1;
        for (int d = 0; d < 4; d++) {
            if (color[d] == 0) sr = d;
            else if (color[d] == 2) sb = d;
            else if (sg1 < 0) sg1 = d;
            else sg2 = d;
        }
        final int fr = sr, fb = sb, fg1 = sg1, fg2 = sg2 < 0 ? sg1 : sg2;
        final float[] cr = new float[n], cg = new float[n], cb = new float[n], w = new float[n];
        final boolean[] core = new boolean[n];
        int[] cnt = new int[1];
        for (int i = 0; i < n; i++) if (cd[i] >= 0.95f) { core[i] = true; cnt[0]++; }
        if (cnt[0] == 0) return ", light colour " + LIGHT_NAMES[lev] + " (no clipped lights)";
        // ring: up to 2 quads around the cores, not clipped; colour = WB'd rgb / mean, weight = brightness
        float[] cf = new float[n];
        for (int i = 0; i < n; i++) cf[i] = core[i] ? 1f : 0f;
        final float[] near = localMax(cf, W2, H2, 2);
        IntStream.range(0, H2).parallel().forEach(qy -> {
            for (int qx = 0; qx < W2; qx++) {
                int i = qy * W2 + qx;
                if (core[i] || near[i] == 0) continue;
                int b0 = 2 * qy * W + 2 * qx;
                float r = qv(m, b0, fr) * gain[fr], b = qv(m, b0, fb) * gain[fb];
                float g = 0.5f * (qv(m, b0, fg1) * gain[fg1] + qv(m, b0, fg2) * gain[fg2]);
                float y = (r + g + b) / 3f;
                if (y <= 1e-4f) continue;
                cr[i] = r;                   // colour (r / y) x weight (y)
                cg[i] = g;
                cb[i] = b;
                w[i] = y;
            }
        });
        // fill: normalised blurs of growing size, each quad from the smallest one that reaches it
        final float[] fr2 = new float[n], fg2a = new float[n], fb2 = new float[n];
        final boolean[] have = new boolean[n];
        // where the neutral-white step acts (clipQ > CLIP_DESAT): the colour is needed there
        final boolean[] need = new boolean[n];
        for (int i = 0; i < n; i++) need[i] = clipQ[i] > CLIP_DESAT;
        for (float sg : new float[]{1, 2, 4, 8, 16}) {
            float[] nw = gauss(w, W2, H2, sg), nr = gauss(cr, W2, H2, sg), ng = gauss(cg, W2, H2, sg), nb = gauss(cb, W2, H2, sg);
            boolean left = false;
            for (int i = 0; i < n; i++) {
                if (!need[i] || have[i]) continue;
                if (nw[i] > 1e-6f) {
                    fr2[i] = nr[i] / nw[i];
                    fg2a[i] = ng[i] / nw[i];
                    fb2[i] = nb[i] / nw[i];
                    have[i] = true;
                } else left = true;
            }
            if (!left) break;
        }
        // distance into the core (quads, chamfer) for the whitening towards the centre
        final float[] dist = gauss(chamfer(core, W2, H2), W2, H2, 1f);
        final float sat = LIGHT_SAT[lev], whiten = LIGHT_WHITEN[lev];
        // the tint: the glow's colour after the colour matrix, brightest channel 1 (neutral = 1, 1, 1);
        // the neutral-white step goes to this colour instead of white (CPU + GPU render, same weight -
        // a tint in the raw data gave a bright jagged rim round a greyer core, bench dev05)
        final float[] t = new float[3 * n];
        final float[] cm = ccm.clone();
        IntStream.range(0, H2).parallel().forEach(qy -> {
            for (int qx = 0; qx < W2; qx++) {
                int i = qy * W2 + qx;
                float r = 1, g = 1, b = 1;
                if (have[i]) {
                    float dpx = 2 * dist[i], rmp = dpx / (dpx + 3f), s = sat * (1 - whiten * rmp);
                    float r0 = fr2[i], g0 = fg2a[i], b0 = fb2[i];
                    r = Math.max(0, cm[0] * r0 + cm[1] * g0 + cm[2] * b0);
                    g = Math.max(0, cm[3] * r0 + cm[4] * g0 + cm[5] * b0);
                    b = Math.max(0, cm[6] * r0 + cm[7] * g0 + cm[8] * b0);
                    float mx = Math.max(1e-6f, Math.max(r, Math.max(g, b)));
                    r = 1 + s * (r / mx - 1);
                    g = 1 + s * (g / mx - 1);
                    b = 1 + s * (b / mx - 1);
                }
                t[i] = r;
                t[n + i] = g;
                t[2 * n + i] = b;
            }
        });
        lightTint = t;
        return String.format(java.util.Locale.US, ", light colour %s (%d clipped quads, %d ms)", LIGHT_NAMES[lev], cnt[0], now() - t0);
    }

    /** normalised level of Bayer site d of the quad starting at b0 */
    private float qv(float[] m, int b0, int d) {
        return (m[b0 + (d / 2) * W + d % 2] - black[d]) / (white - black[d]);
    }

    /** distance (in quads) from each inside quad to the nearest outside quad, 3-4 chamfer / 3 */
    private static float[] chamfer(boolean[] in, int w, int h) {
        float[] d = new float[w * h];
        final float BIG = 1e9f;
        for (int i = 0; i < d.length; i++) d[i] = in[i] ? BIG : 0;
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                int i = y * w + x;
                if (d[i] == 0) continue;
                float v = d[i];
                v = Math.min(v, x > 0 ? d[i - 1] + 3 : 3);
                v = Math.min(v, y > 0 ? d[i - w] + 3 : 3);
                v = Math.min(v, x > 0 && y > 0 ? d[i - w - 1] + 4 : 4);
                v = Math.min(v, x < w - 1 && y > 0 ? d[i - w + 1] + 4 : 4);
                d[i] = v;
            }
        for (int y = h - 1; y >= 0; y--)
            for (int x = w - 1; x >= 0; x--) {
                int i = y * w + x;
                if (d[i] == 0) continue;
                float v = d[i];
                v = Math.min(v, x < w - 1 ? d[i + 1] + 3 : 3);
                v = Math.min(v, y < h - 1 ? d[i + w] + 3 : 3);
                v = Math.min(v, x < w - 1 && y < h - 1 ? d[i + w + 1] + 4 : 4);
                v = Math.min(v, x > 0 && y < h - 1 ? d[i + w - 1] + 4 : 4);
                d[i] = v;
            }
        for (int i = 0; i < d.length; i++) d[i] /= 3f;
        return d;
    }
    // user setting "Local contrast" (2026-11-17, like Google's clarity; edge-aware, no halos - bench
    // data/local_contrast_20261117): Off / Low / Normal / Strong, never in astro
    static final String[] CLARITY_NAMES = {"Off", "Low", "Normal", "Strong"};
    static final float[] CLARITY_AMOUNTS = {0f, 0.5f, 1.0f, 1.5f};
    static final int CLARITY_DEFAULT = 2;
    static volatile int clarityLevel = Integer.getInteger("clarityLevel", CLARITY_DEFAULT);
    static final float SHARP_MAX = 40f;           // levels: limits halos at hard edges
    static final float SHARP_MARGIN = 3f;         // levels beyond the neighbours' range allowed
    static final boolean OLD_SHARP = Boolean.getBoolean("oldSharp");   // bench switch

    // #63 lens-correcting sharpening (bench -DlensSharp): 3 luminance bands (differences of Gaussians
    // 0.6 / 1.2 / 2.4 px), gains fitted to the frequency curve that brings our daylight #89 to Google's
    // (x1.5 at 0.09, x3.1 at 0.16, x6 at 0.25 cycles/px); per band a soft coring at LS_CK x the band's
    // share of the local noise (step 2 noise map): detail clearly above the noise gets the full boost,
    // noise gets almost none; at high noise the whole boost is reduced (LS_N0, LS_N1). The result stays
    // within the 3x3 neighbours' range + LS_MARGIN levels (halos).
    static final boolean LENS_SHARP = Boolean.parseBoolean(System.getProperty("lensSharp", "true"));   // V0.203 dev16
    private boolean lensDo;
    private N8 lensNl;
    private float lensAmt;
    static final float LS_K = Float.parseFloat(System.getProperty("lsK", "0.7"));
    static final float[] LS_SIG = {0.6f, 1.2f, 2.4f};
    static final float[] LS_GAIN = {Float.parseFloat(System.getProperty("lsA1", "2.08")),
            Float.parseFloat(System.getProperty("lsA2", "8.95")), Float.parseFloat(System.getProperty("lsA3", "-2.6"))};
    static final float[] LS_BN = {0.603f, 0.349f, 0.158f};        // white-noise std of each band / image noise
    static final float LS_CK = Float.parseFloat(System.getProperty("lsCk", "2.5"));
    static final float LS_N0 = Float.parseFloat(System.getProperty("lsN0", "1"));   // noise (levels): full boost below
    static final float LS_N1 = Float.parseFloat(System.getProperty("lsN1", "4"));   // ... reduced to LS_NMIN above
    static final float LS_NMIN = Float.parseFloat(System.getProperty("lsNmin", "0.25"));
    static final float LS_MARGIN = Float.parseFloat(System.getProperty("lsMargin", "20"));
    static final float LS_NDEF = 0.8f;                                // noise when there is no noise map
    static final boolean LS_HALO = Boolean.parseBoolean(System.getProperty("lsHalo", "true"));   // #123 halo limiter (V0.207 dev02 default)
    static final int LS_HR = Integer.getInteger("lsHr", 3);
    static final float LS_HC = Float.parseFloat(System.getProperty("lsHc", "12"));
    static final float LS_HMIN = Float.parseFloat(System.getProperty("lsHmin", "2"));

    // LENS DISTORTION (V0.204 dev03, 2026-12-12): the preview / camera JPEG / video are corrected by the camera,
    // the RAW is not - HDR+ of the ultra-wide was barrel-shaped (7a #109 vs JPEG #110: 79 px in the 16:9 corners;
    // the phone's LENS_DISTORTION predicts 67 px). Android's model (normalised by the intrinsic calibration):
    // corrected = distorted * (1 + k1 r^2 + k2 r^4 + k3 r^6) + tangential (k4, k5). Each output pixel (corrected
    // position) takes the colour at its distorted position (inverted iteratively, bilinear). Barrel: the source
    // lies nearer the centre -> no empty borders, the far corners' outermost content is cut (as the camera's JPEG).
    // In bands with a ring of source rows (no second full-size image). Bench -DnoUndistort: off.
    static final boolean UNDISTORT = !Boolean.getBoolean("noUndistort");
    static final int UD_BAND = 64;

    /** Source x, y (crop pixels) of output pixel (u, v); xy = out. */
    private void udSource(double u, double v, int cx, int cy, double[] xy) {
        float[] d = lensDist, k = lensIntr;
        int ox = preCorr != null ? preCorr[0] : 0, oy = preCorr != null ? preCorr[1] : 0;
        double fx = k[0], fy = k[1], ccx = k[2], ccy = k[3], sk = k[4];
        double X = u + cx + 0.5 - ox, Y = v + cy + 0.5 - oy;        // pre-correction array pixels (centres)
        double yc = (Y - ccy) / fy, xc = (X - ccx - sk * yc) / fx;
        double xd = xc, yd = yc;
        for (int it = 0; it < 6; it++) {
            double r2 = xd * xd + yd * yd;
            double f = 1 + d[0] * r2 + d[1] * r2 * r2 + d[2] * r2 * r2 * r2;
            double tx = d[3] * 2 * xd * yd + d[4] * (r2 + 2 * xd * xd);
            double ty = d[4] * 2 * xd * yd + d[3] * (r2 + 2 * yd * yd);
            xd = (xc - tx) / f;
            yd = (yc - ty) / f;
        }
        xy[0] = xd * fx + sk * yd + ccx - 0.5 + ox - cx;
        xy[1] = yd * fy + ccy - 0.5 + oy - cy;
    }

    private String undistort(int[] px, int cx, int cy, int cw, int ch) {
        if (!UNDISTORT) return ", distortion: off (bench)";
        // dev03a (Pixel 4 #143: the bar's slight pincushion -8 px became -19 px with the camera's values)
        if (Boolean.FALSE.equals(camCorrects)) return ", distortion: the camera doesn't correct it (values not used)";
        if (Boolean.FALSE.equals(lensWide)) return ", distortion: not corrected for this lens (main / telephoto)";
        if (lensDist == null || lensIntr == null || lensDist.length < 5 || lensIntr.length < 5
                || lensIntr[0] <= 0 || lensIntr[1] <= 0) return ", distortion: no lens data";
        double sum = 0;
        for (float v : lensDist) sum += Math.abs(v);
        if (sum < 1e-6) return ", distortion: none (zero coefficients)";
        long t0 = now();
        // largest shift (border + coarse grid) -> the ring of source rows needed around each band
        double[] xy = new double[2];
        double maxDy = 0, maxD = 0;
        for (int j = 0; j <= 32; j++) {
            for (int i = 0; i <= 32; i++) {
                double u = (cw - 1) * i / 32.0, v = (ch - 1) * j / 32.0;
                udSource(u, v, cx, cy, xy);
                maxDy = Math.max(maxDy, Math.abs(xy[1] - v));
                maxD = Math.max(maxD, Math.hypot(xy[0] - u, xy[1] - v));
            }
        }
        if (maxD < 0.3) return String.format(java.util.Locale.US, ", distortion: < 0.3 px (skipped)");
        if (maxDy > 600) return String.format(java.util.Locale.US, ", distortion: shift %.0f px - implausible, skipped", maxD);
        final int S = (int) Math.ceil(maxDy) + 2;
        final int ringRows = UD_BAND + 2 * S + 2;
        final int[] ring = new int[ringRows * cw];          // source row r at ring slot r % ringRows
        final int[] band = new int[UD_BAND * cw];
        int copied = 0;                                     // source rows [0, copied) are in the ring
        for (int v0 = 0; v0 < ch; v0 += UD_BAND) {
            final int vb = v0, nb = Math.min(UD_BAND, ch - v0);
            int need = Math.min(ch, v0 + nb + S + 1);
            for (; copied < need; copied++) System.arraycopy(px, copied * cw, ring, (copied % ringRows) * cw, cw);
            final int lo = Math.max(0, v0 - S - 1), hi = need - 1;    // rows usable from the ring
            IntStream.range(0, nb).parallel().forEach(r -> {
                double[] q = new double[2];
                int v = vb + r;
                for (int u = 0; u < cw; u++) {
                    udSource(u, v, cx, cy, q);
                    double sx = Math.max(0, Math.min(cw - 1.001, q[0]));
                    double sy = Math.max(lo, Math.min(hi - 0.001, q[1]));
                    int x0 = (int) sx, y0 = (int) sy;
                    int x1 = Math.min(cw - 1, x0 + 1), y1 = Math.min(hi, y0 + 1);
                    float fx = (float) (sx - x0), fy = (float) (sy - y0);
                    int b0 = (y0 % ringRows) * cw, b1 = (y1 % ringRows) * cw;
                    int c00 = ring[b0 + x0], c01 = ring[b0 + x1], c10 = ring[b1 + x0], c11 = ring[b1 + x1];
                    int o = 0xFF000000;
                    for (int sh = 16; sh >= 0; sh -= 8) {
                        float a = ((c00 >> sh) & 255) * (1 - fx) + ((c01 >> sh) & 255) * fx;
                        float b = ((c10 >> sh) & 255) * (1 - fx) + ((c11 >> sh) & 255) * fx;
                        o |= Math.min(255, Math.max(0, Math.round(a * (1 - fy) + b * fy))) << sh;
                    }
                    band[r * cw + u] = o;
                }
            });
            System.arraycopy(band, 0, px, v0 * cw, nb * cw);
        }
        return String.format(java.util.Locale.US, ", DISTORTION corrected (max shift %.0f px, %d ms)", maxD, now() - t0);
    }

    // ASTRO ADAPTIVE SHARPENING (V0.203 dev19, 2026-12-12; default in astro, bench -DnoAstroSharpen = off as before): the lens sharpening
    // above put black rings around the valley lamps and stars and lifted the sky noise. In astro:
    // (1) no undershoot (margin AS_MARGIN instead of LS_MARGIN); (2) bright-point guard: where a much
    // brighter pixel lies within AS_R px (local max - own > AS_PT0..AS_PT1 levels) the darkening fades
    // out - only brightening stays; (3) dark-sky guard: below AS_D0..AS_D1 levels (local mean) the
    // sharpening fades out, and the noise coring is stronger (AS_CK instead of LS_CK).
    static final float AS_MARGIN = Float.parseFloat(System.getProperty("asMargin", "8"));
    static final int AS_R = Integer.getInteger("asR", 5);
    static final float AS_PT0 = Float.parseFloat(System.getProperty("asPt0", "20"));
    static final float AS_PT1 = Float.parseFloat(System.getProperty("asPt1", "50"));
    static final float AS_D0 = Float.parseFloat(System.getProperty("asD0", "8"));
    static final float AS_D1 = Float.parseFloat(System.getProperty("asD1", "20"));
    static final float AS_CK = Float.parseFloat(System.getProperty("asCk", "3"));
    static final boolean AS_OLD = Boolean.getBoolean("astroSharpOld");   // bench: the plain lens sharpening in astro

    /** Local maximum over a (2r+1)^2 square (separable). */
    private static float[] localMax(float[] a, int w, int h, int r) {
        float[] t = new float[w * h], o = new float[w * h];
        IntStream.range(0, h).parallel().forEach(y -> {
            for (int x = 0; x < w; x++) {
                float m = -Float.MAX_VALUE;
                for (int d = Math.max(0, x - r); d <= Math.min(w - 1, x + r); d++) m = Math.max(m, a[y * w + d]);
                t[y * w + x] = m;
            }
        });
        IntStream.range(0, h).parallel().forEach(y -> {
            for (int x = 0; x < w; x++) {
                float m = -Float.MAX_VALUE;
                for (int d = Math.max(0, y - r); d <= Math.min(h - 1, y + r); d++) m = Math.max(m, t[d * w + x]);
                o[y * w + x] = m;
            }
        });
        return o;
    }

    private static String lensSharpen(int[] px, int w, int h, float amount, N8 nl) {
        return lensSharpen(px, w, h, amount, nl, false);
    }

    private static String lensSharpen(int[] px, int w, int h, float amount, N8 nl, boolean astroIn) {
        final boolean as = astroIn && !AS_OLD;
        final float margin = as ? AS_MARGIN : LS_MARGIN, ck = as ? AS_CK : LS_CK;
        float[] y = new float[w * h];
        IntStream.range(0, h).parallel().forEach(r -> {
            for (int x = 0; x < w; x++) {
                int c = px[r * w + x];
                y[r * w + x] = 0.299f * ((c >> 16) & 255) + 0.587f * ((c >> 8) & 255) + 0.114f * (c & 255);
            }
        });
        float[] g1 = gauss(y, w, h, LS_SIG[0]), g2 = gauss(g1, w, h, (float) Math.sqrt(LS_SIG[1] * LS_SIG[1] - LS_SIG[0] * LS_SIG[0])),
                g3 = gauss(g2, w, h, (float) Math.sqrt(LS_SIG[2] * LS_SIG[2] - LS_SIG[1] * LS_SIG[1]));
        final float[] ymax = as ? localMax(y, w, h, AS_R) : null;
        // #123 (user 2026-12-13: "very pronounced halos"): near a strong edge the overshoot beyond the
        // (2 LS_HR + 1)^2 neighbourhood's range shrinks with that range: margin LS_MARGIN / (1 + (range / LS_HC)^2),
        // at least LS_HMIN - dark twigs against a bright sky get no bright rim / dark core. Default on (V0.207 dev02, lsHc 12); bench -DlsHalo=false = old.
        final boolean halo = LS_HALO && !as;
        final float[] hMax = halo ? localMax(y, w, h, LS_HR) : null, hMin;
        if (halo) {
            float[] ny = new float[w * h];
            for (int i = 0; i < ny.length; i++) ny[i] = -y[i];
            hMin = localMax(ny, w, h, LS_HR);                         // = -local minimum
        } else hMin = null;
        final float k = LS_K * amount;
        double[] sumS = new double[h];
        IntStream.range(0, h).parallel().forEach(r -> {
            float[] out = new float[w];
            for (int x = 0; x < w; x++) {
                int i = r * w + x;
                float n = nl == null ? LS_NDEF : Math.max(0.3f, nl.at(x, r));
                float att = n <= LS_N0 ? 1f : n >= LS_N1 ? LS_NMIN : 1f - (1f - LS_NMIN) * (n - LS_N0) / (LS_N1 - LS_N0);
                float[] b = {y[i] - g1[i], g1[i] - g2[i], g2[i] - g3[i]};
                float s = 0;
                for (int j = 0; j < 3; j++) {
                    float t = ck * n * LS_BN[j], bb = b[j] * b[j];
                    s += LS_GAIN[j] * b[j] * bb / (bb + t * t);
                }
                s *= k * att;
                if (as) {
                    float dk = (g3[i] - AS_D0) / (AS_D1 - AS_D0);       // (3) dark sky
                    s *= Math.max(0f, Math.min(1f, dk));
                    if (s < 0) {                                         // (2) a bright point nearby
                        float pt = (ymax[i] - y[i] - AS_PT0) / (AS_PT1 - AS_PT0);
                        s *= 1f - Math.max(0f, Math.min(1f, pt));
                    }
                }
                if (r > 0 && r < h - 1 && x > 0 && x < w - 1) {
                    float mn = Float.MAX_VALUE, mx = -Float.MAX_VALUE;
                    for (int dy = -1; dy <= 1; dy++)
                        for (int dx = -1; dx <= 1; dx++) {
                            float v = y[i + dy * w + dx];
                            mn = Math.min(mn, v);
                            mx = Math.max(mx, v);
                        }
                    float yi = y[i];
                    s = Math.max(s, Math.min(0f, mn - margin - yi));
                    s = Math.min(s, Math.max(0f, mx + margin - yi));
                }
                if (halo) {
                    float lo = -hMin[i], hi = hMax[i], rg = (hi - lo) / LS_HC;
                    float me = Math.max(LS_HMIN, LS_MARGIN / (1 + rg * rg)), yi = y[i];
                    s = Math.max(s, Math.min(0f, lo - me - yi));
                    s = Math.min(s, Math.max(0f, hi + me - yi));
                }
                s = Math.max(-SHARP_MAX, Math.min(SHARP_MAX, s));
                out[x] = s;
                sumS[r] += Math.abs(s);
            }
            for (int x = 0; x < w; x++) {
                float sv = out[x];
                if (sv == 0) continue;
                int i = r * w + x, c = px[i];
                px[i] = 0xFF000000 | clamp8(((c >> 16) & 255) + sv) << 16 | clamp8(((c >> 8) & 255) + sv) << 8
                        | clamp8((c & 255) + sv);
            }
        });
        double t = 0;
        for (double v : sumS) t += v;
        return String.format(java.util.Locale.US, ", LENS SHARPEN%s k %.2f (mean change %.2f levels)",
                as ? " (astro adaptive)" : astroIn ? " (astro plain)" : "", k, t / ((double) w * h));
    }

    private static void sharpen(int[] px, int w, int h, float amount, N8 nl) {
        float[] y = new float[w * h];
        IntStream.range(0, h).parallel().forEach(r -> {
            for (int x = 0; x < w; x++) {
                int c = px[r * w + x];
                y[r * w + x] = 0.299f * ((c >> 16) & 255) + 0.587f * ((c >> 8) & 255) + 0.114f * (c & 255);
            }
        });
        float[] b = gauss(y, w, h, SHARP_SIGMA);
        IntStream.range(0, h).parallel().forEach(r -> {
            for (int x = 0; x < w; x++) {
                int i = r * w + x;
                float d = y[i] - b[i], ad = Math.abs(d);
                // #63 step 2: the threshold follows the local noise (only differences clearly above it are edges)
                float th = nl == null ? SHARP_THRESH : SHARP_THRESH + SHARP_NK * Math.max(0, nl.at(x, r) - SHARP_N0);
                if (ad <= th) continue;
                // soft threshold, shadows weaker, size limited
                float s = Math.signum(d) * Math.min(SHARP_MAX, (ad - th) * amount
                        * Math.min(1f, b[i] / SHARP_DARK));
                if (!OLD_SHARP && r > 0 && r < h - 1 && x > 0 && x < w - 1) {
                    // no over- / undershoot: the result stays within its 8 neighbours' range (+ a
                    // small margin) - edges still get steeper, but a pixel never becomes darker
                    // than everything around it (black dots in the astro lamp glows, 2026-11-17)
                    float mn = Float.MAX_VALUE, mx = -Float.MAX_VALUE;
                    for (int dy = -1; dy <= 1; dy++) {
                        for (int dx = -1; dx <= 1; dx++) {
                            if (dy == 0 && dx == 0) continue;
                            float v = y[i + dy * w + dx];
                            mn = Math.min(mn, v);
                            mx = Math.max(mx, v);
                        }
                    }
                    float yi = y[i];
                    s = Math.max(s, Math.min(0f, mn - SHARP_MARGIN - yi));   // only limits, never inverts
                    s = Math.min(s, Math.max(0f, mx + SHARP_MARGIN - yi));
                    if (s == 0) continue;
                }
                int c = px[i];
                px[i] = 0xFF000000 | clamp8(((c >> 16) & 255) + s) << 16 | clamp8(((c >> 8) & 255) + s) << 8
                        | clamp8((c & 255) + s);
            }
        });
    }

    /**
     * Local contrast ("clarity", like Google): luminance detail at a large scale (radius
     * -DclarityR px, relative to a 4000 px wide image) is boosted by the amount. Base: "gauss" = a
     * plain large blur (halos at strong edges), "guided" = a self-guided filter (He et al. 2010) that
     * keeps strong edges in the base (no halos); -DclarityEps = its edge threshold (levels). The
     * change is limited to +-CL_MAX levels and weaker in the shadows (noise).
     */
    private static void localContrast(int[] px, int w, int h, float amount) {
        if (Boolean.getBoolean("clarityFull") || "gauss".equals(System.getProperty("clarityMode"))) {
            localContrastFull(px, w, h, amount);      // bench reference (needs ~10 full-size arrays)
            return;
        }
        // FAST guided filter (He & Sun 2015): a, b computed on a 4x smaller image, applied at full
        // resolution - a few MB instead of ~500 MB (the full version ran out of memory on the phone,
        // 2026-11-17: OutOfMemoryError, heap 512 MB)
        float rRel = Float.parseFloat(System.getProperty("clarityR", "24"));
        float eps = Float.parseFloat(System.getProperty("clarityEps", "12"));
        float clMax = Float.parseFloat(System.getProperty("clarityMax", "30"));
        final int S = 4;
        final int lw = (w + S - 1) / S, lh = (h + S - 1) / S;
        int r = Math.max(1, Math.round(rRel * Math.max(w, h) / 4000f / S));
        float[] m = new float[lw * lh], m2 = new float[lw * lh];
        IntStream.range(0, lh).parallel().forEach(ly -> {
            for (int lx = 0; lx < lw; lx++) {
                float s = 0, s2 = 0;
                int n = 0;
                for (int yy = ly * S; yy < Math.min(h, ly * S + S); yy++) {
                    for (int xx = lx * S; xx < Math.min(w, lx * S + S); xx++) {
                        int c = px[yy * w + xx];
                        float v = 0.299f * ((c >> 16) & 255) + 0.587f * ((c >> 8) & 255) + 0.114f * (c & 255);
                        s += v;
                        s2 += v * v;
                        n++;
                    }
                }
                m[ly * lw + lx] = s / n;
                m2[ly * lw + lx] = s2 / n;
            }
        });
        float[] tmp = new float[lw * lh], mean = new float[lw * lh], mean2 = new float[lw * lh];
        boxH(m, tmp, lw, lh, r);
        boxV(tmp, mean, lw, lh, r);
        boxH(m2, tmp, lw, lh, r);
        boxV(tmp, mean2, lw, lh, r);
        float e2 = eps * eps;
        float[] a = m, b = m2;                    // (arrays reused: memory on the phone)
        for (int i = 0; i < a.length; i++) {
            float v = Math.max(0, mean2[i] - mean[i] * mean[i]);
            a[i] = v / (v + e2);
            b[i] = mean[i] - a[i] * mean[i];
        }
        final float[] ma = mean, mb = mean2;
        boxH(a, tmp, lw, lh, r);
        boxV(tmp, ma, lw, lh, r);
        boxH(b, tmp, lw, lh, r);
        boxV(tmp, mb, lw, lh, r);
        IntStream.range(0, h).parallel().forEach(y0 -> {
            float fy = Math.max(0, Math.min(lh - 1.001f, (y0 + 0.5f) / S - 0.5f));
            int iy = (int) fy;
            float ay = fy - iy;
            for (int x = 0; x < w; x++) {
                float fx = Math.max(0, Math.min(lw - 1.001f, (x + 0.5f) / S - 0.5f));
                int ix = (int) fx;
                float ax = fx - ix;
                int k = iy * lw + ix;
                float A = (ma[k] * (1 - ax) + ma[k + 1] * ax) * (1 - ay) + (ma[k + lw] * (1 - ax) + ma[k + lw + 1] * ax) * ay;
                float B = (mb[k] * (1 - ax) + mb[k + 1] * ax) * (1 - ay) + (mb[k + lw] * (1 - ax) + mb[k + lw + 1] * ax) * ay;
                int i = y0 * w + x;
                int c = px[i];
                float v = 0.299f * ((c >> 16) & 255) + 0.587f * ((c >> 8) & 255) + 0.114f * (c & 255);
                float base = A * v + B;
                float s = amount * (v - base) * Math.min(1f, base / SHARP_DARK);
                s = Math.max(-clMax, Math.min(clMax, s));
                if (Math.abs(s) < 0.5f) continue;
                px[i] = 0xFF000000 | clamp8(((c >> 16) & 255) + s) << 16 | clamp8(((c >> 8) & 255) + s) << 8
                        | clamp8((c & 255) + s);
            }
        });
    }

    /** Full-resolution version (bench reference / gauss mode): ~10 full-size float arrays. */
    private static void localContrastFull(int[] px, int w, int h, float amount) {
        float rRel = Float.parseFloat(System.getProperty("clarityR", "24"));
        int r = Math.max(2, Math.round(rRel * Math.max(w, h) / 4000f));
        boolean guided = !"gauss".equals(System.getProperty("clarityMode", "guided"));
        float eps = Float.parseFloat(System.getProperty("clarityEps", "12"));
        float clMax = Float.parseFloat(System.getProperty("clarityMax", "30"));
        float[] y = new float[w * h];
        IntStream.range(0, h).parallel().forEach(r0 -> {
            for (int x = 0; x < w; x++) {
                int c = px[r0 * w + x];
                y[r0 * w + x] = 0.299f * ((c >> 16) & 255) + 0.587f * ((c >> 8) & 255) + 0.114f * (c & 255);
            }
        });
        float[] base;
        if (guided) {
            float[] tmp = new float[w * h], m = new float[w * h], m2 = new float[w * h], yy = new float[w * h];
            boxH(y, tmp, w, h, r);
            boxV(tmp, m, w, h, r);
            for (int i = 0; i < yy.length; i++) yy[i] = y[i] * y[i];
            boxH(yy, tmp, w, h, r);
            boxV(tmp, m2, w, h, r);
            float e2 = eps * eps;
            float[] a = new float[w * h], b = new float[w * h];
            for (int i = 0; i < a.length; i++) {
                float v = Math.max(0, m2[i] - m[i] * m[i]);
                a[i] = v / (v + e2);
                b[i] = m[i] - a[i] * m[i];
            }
            float[] ma = new float[w * h], mb = new float[w * h];
            boxH(a, tmp, w, h, r);
            boxV(tmp, ma, w, h, r);
            boxH(b, tmp, w, h, r);
            boxV(tmp, mb, w, h, r);
            base = new float[w * h];
            for (int i = 0; i < base.length; i++) base[i] = ma[i] * y[i] + mb[i];
        } else {
            base = gauss(y, w, h, r);
        }
        final float[] bs = base;
        IntStream.range(0, h).parallel().forEach(r0 -> {
            for (int x = 0; x < w; x++) {
                int i = r0 * w + x;
                float d = y[i] - bs[i];
                float s = amount * d * Math.min(1f, bs[i] / SHARP_DARK);
                s = Math.max(-clMax, Math.min(clMax, s));
                if (Math.abs(s) < 0.5f) continue;
                int c = px[i];
                px[i] = 0xFF000000 | clamp8(((c >> 16) & 255) + s) << 16 | clamp8(((c >> 8) & 255) + s) << 8
                        | clamp8((c & 255) + s);
            }
        });
    }

    /**
     * FALSE COLOUR OF TINY LIGHTS (item 7): a light of 1-3 px lands mostly on one colour of the Bayer
     * pattern, so its colour in the short reference is random from quad to quad ("confetti"); where only
     * that frame is used (merge weight ~1: the longer frames are clipped there) the colour is replaced
     * by its brightness-weighted mean over (2r+1)^2 quads (the light's real colour); brightness unchanged.
     */
    static final float PC_BRIGHT_LO = Float.parseFloat(System.getProperty("pcBrightLo", "0"));
    static final float PC_BRIGHT_HI = Float.parseFloat(System.getProperty("pcBrightHi", "120"));
    static final float PC_SAT = Float.parseFloat(System.getProperty("pcSat", "1"));

    private void pointColour(int[] px, int w, int h, float[] wsum, int cx, int cy, int r, float pcLo, float pcHi, float pcSat) {
        int w2 = w / 2, h2 = h / 2;
        float[] sy = new float[w2 * h2], sb = new float[w2 * h2], sr = new float[w2 * h2], mk = new float[w2 * h2];
        IntStream.range(0, h2).parallel().forEach(y -> {
            for (int x = 0; x < w2; x++) {
                float yy = 0, cb = 0, cr = 0;
                for (int d = 0; d < 4; d++) {
                    int c = px[(2 * y + d / 2) * w + 2 * x + d % 2];
                    int rr = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
                    float l = 0.299f * rr + 0.587f * g + 0.114f * b;
                    yy += l;
                    cb += b - l;
                    cr += rr - l;
                }
                int i = y * w2 + x;
                sy[i] = yy / 4;                      // weight: brightness (the light dominates its colour)
                sb[i] = cb / 4 * sy[i];
                sr[i] = cr / 4 * sy[i];
                int qy = Math.min(H2 - 1, (cy / 2) + y), qx = Math.min(W2 - 1, (cx / 2) + x);
                float ws = wsum[qy * W2 + qx];
                mk[i] = ws <= 2f ? 1f : ws >= 6f ? 0f : (6f - ws) / 4f;   // only the reference used there
                if (pcLo > 0) {                          // also lights + glows: bright parts of the image
                    float bm = (sy[i] - pcLo) / (pcHi - pcLo);
                    mk[i] = Math.max(mk[i], Math.min(1f, Math.max(0f, bm)));
                }
            }
        });
        float[] tmp = new float[w2 * h2], my = new float[w2 * h2], mb = new float[w2 * h2], mr = new float[w2 * h2];
        boxH(sy, tmp, w2, h2, r);
        boxV(tmp, my, w2, h2, r);
        boxH(sb, tmp, w2, h2, r);
        boxV(tmp, mb, w2, h2, r);
        boxH(sr, tmp, w2, h2, r);
        boxV(tmp, mr, w2, h2, r);
        float[] mm = new float[w2 * h2];
        boxH(mk, tmp, w2, h2, 2);
        boxV(tmp, mm, w2, h2, 2);
        IntStream.range(0, h).parallel().forEach(y -> {
            for (int x = 0; x < w; x++) {
                int i2 = Math.min(h2 - 1, y / 2) * w2 + Math.min(w2 - 1, x / 2);
                float a = Math.min(mm[i2], mk[i2] > 0 ? 1f : mm[i2]);
                if (a <= 0.01f || my[i2] < 1f) continue;
                int c = px[y * w + x];
                int rr = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
                float l = 0.299f * rr + 0.587f * g + 0.114f * b;
                float cb0 = b - l, cr0 = rr - l;
                float cb1 = mb[i2] / my[i2], cr1 = mr[i2] / my[i2];
                float cb = cb0 + a * (cb1 - cb0), cr = cr0 + a * (cr1 - cr0);
                float sat = 1f - a * (1f - pcSat);              // a little less saturation on lights
                cb *= sat;
                cr *= sat;
                float nr = l + cr, nb = l + cb;
                float ng = (l - 0.299f * nr - 0.114f * nb) / 0.587f;
                px[y * w + x] = 0xFF000000 | clamp8(nr) << 16 | clamp8(ng) << 8 | clamp8(nb);
            }
        });
    }

    static final int CHROMA_PASSES = Integer.getInteger("chromaPasses", 1);                    // #63 B test
    static final float CHROMA_DARK = Float.parseFloat(System.getProperty("chromaDark", "0"));   // #63 B test (8-bit luma)

    // ---- #63 NIGHT NOISE step 2 (docs/Plan_night_noise.md): denoise + sharpening that follow the REAL noise.
    // noise8 = expected noise (8-bit levels) of every half-res pixel in the finished picture: camera noise model /
    // merge weight, x the develop gain, through the sRGB slope. Bench -DnoiseDn=false = old (fixed chroma pass).
    static final boolean NOISE_DN = Boolean.parseBoolean(System.getProperty("noiseDn", "true"));
    static final float LUMA_NK = Float.parseFloat(System.getProperty("lumaNk", "2.5"));     // luma sigma filter: +-k x noise
    static final int LUMA_NR = Integer.getInteger("lumaNr", 2);                              // its window radius
    static final float LUMA_NMIN = Float.parseFloat(System.getProperty("lumaNmin", "2.5"));  // below this noise: no luma filter
    static final float CHROMA_NLO = Float.parseFloat(System.getProperty("chromaNlo", "1"));  // colour: old pass up to here
    static final float CHROMA_NHI = Float.parseFloat(System.getProperty("chromaNhi", "4"));  // ... wide filter from here
    static final int CHROMA_NPASSES = Integer.getInteger("chromaNpasses", 6);                // wide = this many box5 passes
    static final float SHARP_NK = Float.parseFloat(System.getProperty("sharpNk", "2.5"));   // sharpen only above k x noise
    static final float SHARP_N0 = Float.parseFloat(System.getProperty("sharpN0", "1.5"));   // ... of the noise above this (daylight unchanged)

    interface N8 {
        float at(int x, int y);
    }

    float[] noise8;
    String noiseLog = "";

    private float[] noiseMap(float[] lum, float[] g, int w, int h) {
        float[] n = null;
        if (fz != null && w == W2 && h == H2) {       // V0.210 dev02 (#68)
            long t = now();
            try {
                float[] gn = noiseMapGpu(g);
                fzMs += now() - t;
                if (fzCheck) {
                    float[] c = noiseMapCpu(lum, g, w, h);
                    fzCmp("noise", gn, c, 1f);
                    n = c;
                } else {
                    n = gn;
                }
            } catch (Throwable e) {
                fuseGpuFail("noise", e);
            }
        }
        if (n == null) n = noiseMapCpu(lum, g, w, h);
        float[] srt = n.clone();
        Arrays.parallelSort(srt);                     // #68b: the same order, all cores
        noiseLog = String.format(java.util.Locale.US, ", NOISE MAP median %.1f, 90%% %.1f levels", srt[srt.length / 2],
                srt[(int) (srt.length * 0.9)]);
        return n;
    }

    private float[] noiseMapGpu(float[] g) {
        int ls = fz.plane(W2, H2), dst = fz.plane(W2, H2);
        fz.gauss(fzL, ls, 1.5f);
        if (fzG < 0) fzG = fz.plane(W2, H2);
        fz.put(fzG, g);                               // the final gain (after the mid anchor)
        fz.noise(ls, fzWs, fzG, dst, (float) refNoiseS, (float) refNoiseO);
        float[] n = new float[W2 * H2];
        fz.get(dst, n);
        fz.free(ls);
        fz.free(dst);
        return n;
    }

    private float[] noiseMapCpu(float[] lum, float[] g, int w, int h) {
        final float[] ws = devWsum != null && devWsum.length == lum.length ? devWsum : null;
        final float[] ls = gauss(lum, w, h, 1.5f);
        final double rS = refNoiseS, rO = refNoiseO;
        float[] n = new float[w * h];
        IntStream.range(0, h).parallel().forEach(y -> {
            for (int x = 0; x < w; x++) {
                int i = y * w + x;
                double l = Math.max(0, ls[i]);
                double sig = Math.sqrt(Math.max(1e-12, rS * l + rO) / Math.max(1, ws != null ? ws[i] : 1));
                n[i] = (float) Math.min(255, vis8(l * g[i], sig * g[i]));
            }
        });
        return n;
    }

    // V0.203 dev17 #63 COARSE NOISE (user 2026-12-12, #97 ISO 3200 x12 short of light: 10-20 px colour + luma
    // blotches the 5x5 / 6x box5 filters leave): the image f x smaller, sigma filter (radius CN_R, CN_IT passes,
    // range k x noise), ONLY the low-pass difference added back (fine detail unchanged); weight 0 at noise CN_N0
    // .. 1 at CN_N1 levels; colour also at CN_FC2 (range CN_KC2), luma also at CN_F2 (CN_KY2); fewer than CN_MINCNT
    // similar neighbours (an isolated blob): 3x3 median. Bench: -DcoarseDn=false (dev16), -DcnF, -DcnF2, -DcnFc2, -DcnR,
    // -DcnIt, -DcnKy, -DcnKy2, -DcnKc, -DcnKc2, -DcnMinCnt, -DcnN0, -DcnN1
    static final boolean COARSE_DN = Boolean.parseBoolean(System.getProperty("coarseDn", "true"));
    static final int CN_F = Integer.getInteger("cnF", 8);
    static final int CN_R = Integer.getInteger("cnR", 2);
    static final int CN_IT = Integer.getInteger("cnIt", 2);
    static final float CN_KY = Float.parseFloat(System.getProperty("cnKy", "1.0"));
    static final float CN_KC = Float.parseFloat(System.getProperty("cnKc", "1.0"));
    static final int CN_F2 = Integer.getInteger("cnF2", 4);
    static final int CN_FC2 = Integer.getInteger("cnFc2", 16);
    static final float CN_KC2 = Float.parseFloat(System.getProperty("cnKc2", "0.6"));
    static final int CN_MINCNT = Integer.getInteger("cnMinCnt", 6);
    static final float CN_KY2 = Float.parseFloat(System.getProperty("cnKy2", "0.4"));
    static final float CN_N0 =Float.parseFloat(System.getProperty("cnN0", "3"));
    static final float CN_N1 = Float.parseFloat(System.getProperty("cnN1", "8"));

    /** Coarse noise of a (w x h, noise map n of the same size): see COARSE_DN; in place. */
    private static void coarseDn(float[] a, int w, int h, float[] n, int f, float k) {
        final int wq = (w + f - 1) / f, hq = (h + f - 1) / f;
        float[] q = new float[wq * hq], nq = new float[wq * hq];
        IntStream.range(0, hq).parallel().forEach(qy -> {
            for (int qx = 0; qx < wq; qx++) {
                double s = 0, sn = 0;
                int c = 0;
                for (int y = qy * f; y < Math.min(h, qy * f + f); y++)
                    for (int x = qx * f; x < Math.min(w, qx * f + f); x++) {
                        s += a[y * w + x];
                        sn += n[y * w + x];
                        c++;
                    }
                q[qy * wq + qx] = (float) (s / c);
                nq[qy * wq + qx] = (float) (sn / c);
            }
        });
        float[] cur = q;
        for (int it = 0; it < CN_IT; it++) {
            final float[] src = cur, dst = new float[wq * hq];
            IntStream.range(0, hq).parallel().forEach(qy -> {
                for (int qx = 0; qx < wq; qx++) {
                    float c0 = src[qy * wq + qx], th = k * nq[qy * wq + qx], s = 0;
                    int cnt = 0;
                    for (int dy = -CN_R; dy <= CN_R; dy++) {
                        int ry = Math.min(hq - 1, Math.max(0, qy + dy)) * wq;
                        for (int dx = -CN_R; dx <= CN_R; dx++) {
                            float v = src[ry + Math.min(wq - 1, Math.max(0, qx + dx))];
                            if (Math.abs(v - c0) <= th) {
                                s += v;
                                cnt++;
                            }
                        }
                    }
                    float v = s / cnt;
                    if (cnt < CN_MINCNT) {                    // an isolated blob (sigma filters keep it): 3x3 median
                        float[] m9 = new float[9];
                        int k9 = 0;
                        for (int dy = -1; dy <= 1; dy++) {
                            int ry = Math.min(hq - 1, Math.max(0, qy + dy)) * wq;
                            for (int dx = -1; dx <= 1; dx++) m9[k9++] = src[ry + Math.min(wq - 1, Math.max(0, qx + dx))];
                        }
                        Arrays.sort(m9);
                        v = m9[4];
                    }
                    dst[qy * wq + qx] = v;
                }
            });
            cur = dst;
        }
        final float[] dd = new float[wq * hq], fin = cur;
        for (int i = 0; i < dd.length; i++) dd[i] = fin[i] - q[i];
        IntStream.range(0, h).parallel().forEach(y -> {
            float fy = Math.min(hq - 1.001f, Math.max(0, (y + 0.5f) / f - 0.5f));
            for (int x = 0; x < w; x++) {
                int i = y * w + x;
                float t = Math.min(1, Math.max(0, (n[i] - CN_N0) / (CN_N1 - CN_N0)));
                if (t <= 0) continue;
                float fx = Math.min(wq - 1.001f, Math.max(0, (x + 0.5f) / f - 0.5f));
                a[i] += t * bilinear(dd, wq, hq, fx, fy);
            }
        });
    }

    /** Luma: sigma filter with a range of LUMA_NK x the local noise; chroma: old pass blended with a wide one by the noise. */
    private static void noiseDenoise(int[] px, int w, int h, N8 nl) {
        int w2 = w / 2, h2 = h / 2;
        float[] Y = new float[w * h];
        IntStream.range(0, h).parallel().forEach(y -> {
            for (int x = 0; x < w; x++) {
                int c = px[y * w + x];
                Y[y * w + x] = 0.299f * ((c >> 16) & 255) + 0.587f * ((c >> 8) & 255) + 0.114f * (c & 255);
            }
        });
        float[] cb = new float[w2 * h2], cr = new float[w2 * h2], nh = new float[w2 * h2];
        IntStream.range(0, h2).parallel().forEach(y -> {
            for (int x = 0; x < w2; x++) {
                float sb = 0, sr = 0;
                for (int d = 0; d < 4; d++) {
                    int o = (2 * y + d / 2) * w + 2 * x + d % 2, c = px[o];
                    sb += (c & 255) - Y[o];
                    sr += ((c >> 16) & 255) - Y[o];
                }
                cb[y * w2 + x] = sb / 4;
                cr[y * w2 + x] = sr / 4;
                nh[y * w2 + x] = nl.at(2 * x, 2 * y);
            }
        });
        float[] cb1 = box5(median3(cb, w2, h2), w2, h2), cr1 = box5(median3(cr, w2, h2), w2, h2);
        float[] cbW = cb1, crW = cr1;
        for (int p = 1; p < CHROMA_NPASSES; p++) {
            cbW = box5(cbW, w2, h2);
            crW = box5(crW, w2, h2);
        }
        final float[] fcb = new float[w2 * h2], fcr = new float[w2 * h2], fb1 = cb1, fr1 = cr1, fbW = cbW, frW = crW;
        IntStream.range(0, w2 * h2).parallel().forEach(i -> {
            float t = Math.min(1, Math.max(0, (nh[i] - CHROMA_NLO) / (CHROMA_NHI - CHROMA_NLO)));
            fcb[i] = fb1[i] + t * (fbW[i] - fb1[i]);
            fcr[i] = fr1[i] + t * (frW[i] - fr1[i]);
        });
        if (COARSE_DN) {                              // V0.203 dev17 #63: coarse (blotchy) noise of very dark pictures
            coarseDn(fcb, w2, h2, nh, CN_F / 2, CN_KC);
            coarseDn(fcr, w2, h2, nh, CN_F / 2, CN_KC);
            if (CN_FC2 > 0) {                         // the largest colour patches (gentler range)
                coarseDn(fcb, w2, h2, nh, CN_FC2 / 2, CN_KC2);
                coarseDn(fcr, w2, h2, nh, CN_FC2 / 2, CN_KC2);
            }
            float[] nf = new float[w * h];
            IntStream.range(0, h).parallel().forEach(y -> {
                for (int x = 0; x < w; x++) nf[y * w + x] = nl.at(x, y);
            });
            coarseDn(Y, w, h, nf, CN_F, CN_KY);
            if (CN_F2 > 0) coarseDn(Y, w, h, nf, CN_F2, CN_KY2);   // the medium (3-8 px) luma grain
        }
        IntStream.range(0, h).parallel().forEach(y -> {
            for (int x = 0; x < w; x++) {
                float n = nl.at(x, y), yy = Y[y * w + x];
                if (n > LUMA_NMIN) {
                    float th = LUMA_NK * n, c0 = yy, s = 0;
                    int cnt = 0;
                    for (int dy = -LUMA_NR; dy <= LUMA_NR; dy++) {
                        int ry = Math.min(h - 1, Math.max(0, y + dy)) * w;
                        for (int dx = -LUMA_NR; dx <= LUMA_NR; dx++) {
                            float v = Y[ry + Math.min(w - 1, Math.max(0, x + dx))];
                            if (Math.abs(v - c0) <= th) {
                                s += v;
                                cnt++;
                            }
                        }
                    }
                    float f = Math.min(1, (n - LUMA_NMIN) / LUMA_NMIN);   // soft start
                    yy = c0 + f * (s / cnt - c0);
                }
                float fx = Math.min(w2 - 1.001f, Math.max(0, (x + 0.5f) / 2 - 0.5f));
                float fy = Math.min(h2 - 1.001f, Math.max(0, (y + 0.5f) / 2 - 0.5f));
                float ncb = bilinear(fcb, w2, h2, fx, fy), ncr = bilinear(fcr, w2, h2, fx, fy);
                float nr = yy + ncr, nb = yy + ncb;
                float ng = (yy - 0.299f * nr - 0.114f * nb) / 0.587f;
                px[y * w + x] = 0xFF000000 | clamp8(nr) << 16 | clamp8(ng) << 8 | clamp8(nb);
            }
        });
    }

    /** Colour noise: chroma (Cb, Cr) at half resolution, 3x3 median + 5x5 box, back to full res. */
    private static void chromaDenoise(int[] px, int w, int h) {
        int w2 = w / 2, h2 = h / 2;
        float[] cb = new float[w2 * h2], cr = new float[w2 * h2];
        IntStream.range(0, h2).parallel().forEach(y -> {
            for (int x = 0; x < w2; x++) {
                float sb = 0, sr = 0;
                for (int d = 0; d < 4; d++) {
                    int c = px[(2 * y + d / 2) * w + 2 * x + d % 2];
                    int r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
                    float yy = 0.299f * r + 0.587f * g + 0.114f * b;
                    sb += b - yy;
                    sr += r - yy;
                }
                cb[y * w2 + x] = sb / 4;
                cr[y * w2 + x] = sr / 4;
            }
        });
        float[] cbm = box5(median3(cb, w2, h2), w2, h2), crm = box5(median3(cr, w2, h2), w2, h2);
        for (int p = 1; p < CHROMA_PASSES; p++) {           // #63 B test: wider (night: blotches of 10-20 px)
            cbm = box5(cbm, w2, h2);
            crm = box5(crm, w2, h2);
        }
        final float[] fcb = cbm, fcr = crm;
        final float[] yf = LUMA_DN > 0 ? lumaSigma(px, w, h) : null;
        IntStream.range(0, h).parallel().forEach(y -> {
            for (int x = 0; x < w; x++) {
                int c = px[y * w + x];
                int r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
                float yy = 0.299f * r + 0.587f * g + 0.114f * b;
                if (yf != null) {                                  // #63 B test: luma grain, dark tones only
                    float wgt = Math.min(1, Math.max(0, (2 * LUMA_DARK - yy) / LUMA_DARK));
                    yy += wgt * (yf[y * w + x] - yy);
                }
                float fx = Math.min(w2 - 1.001f, Math.max(0, (x + 0.5f) / 2 - 0.5f));
                float fy = Math.min(h2 - 1.001f, Math.max(0, (y + 0.5f) / 2 - 0.5f));
                float ncb = bilinear(fcb, w2, h2, fx, fy), ncr = bilinear(fcr, w2, h2, fx, fy);
                if (CHROMA_DARK > 0 && yy < CHROMA_DARK) {      // #63 B test: dark pixels less colourful
                    float s = yy / CHROMA_DARK;
                    ncb *= s;
                    ncr *= s;
                }
                float nr = yy + ncr, nb = yy + ncb;
                float ng = (yy - 0.299f * nr - 0.114f * nb) / 0.587f;
                px[y * w + x] = 0xFF000000 | clamp8(nr) << 16 | clamp8(ng) << 8 | clamp8(nb);
            }
        });
    }

    static final float LUMA_DN = Float.parseFloat(System.getProperty("lumaDn", "0"));       // #63 B test: sigma (8-bit)
    static final float LUMA_DARK = Float.parseFloat(System.getProperty("lumaDark", "60"));  // full below, off at 2x
    static final int LUMA_R = Integer.getInteger("lumaR", 2);                               // window radius

    /** Sigma filter on luma: mean of the window pixels within +-LUMA_DN of the centre (keeps edges). */
    private static float[] lumaSigma(int[] px, int w, int h) {
        float[] Y = new float[w * h], out = new float[w * h];
        IntStream.range(0, h).parallel().forEach(y -> {
            for (int x = 0; x < w; x++) {
                int c = px[y * w + x];
                Y[y * w + x] = 0.299f * ((c >> 16) & 255) + 0.587f * ((c >> 8) & 255) + 0.114f * (c & 255);
            }
        });
        IntStream.range(0, h).parallel().forEach(y -> {
            for (int x = 0; x < w; x++) {
                float c0 = Y[y * w + x], s = 0;
                int n = 0;
                for (int dy = -LUMA_R; dy <= LUMA_R; dy++) {
                    int yy = Math.min(h - 1, Math.max(0, y + dy));
                    for (int dx = -LUMA_R; dx <= LUMA_R; dx++) {
                        float v = Y[yy * w + Math.min(w - 1, Math.max(0, x + dx))];
                        if (Math.abs(v - c0) <= LUMA_DN) { s += v; n++; }
                    }
                }
                out[y * w + x] = s / n;
            }
        });
        return out;
    }

    private static int clamp8(float v) {
        return Math.min(255, Math.max(0, Math.round(v)));
    }

    private static float[] median3(float[] in, int w, int h) {
        float[] out = new float[in.length];
        IntStream.range(0, h).parallel().forEach(y -> {
            float[] v = new float[9];
            for (int x = 0; x < w; x++) {
                int n = 0;
                for (int dy = -1; dy <= 1; dy++) for (int dx = -1; dx <= 1; dx++) {
                    int yy = Math.min(h - 1, Math.max(0, y + dy)), xx = Math.min(w - 1, Math.max(0, x + dx));
                    v[n++] = in[yy * w + xx];
                }
                Arrays.sort(v);
                out[y * w + x] = v[4];
            }
        });
        return out;
    }

    private static float[] box5(float[] in, int w, int h) {
        float[] tmp = new float[in.length], out = new float[in.length];
        IntStream.range(0, h).parallel().forEach(y -> {
            for (int x = 0; x < w; x++) {
                float s = 0;
                for (int d = -2; d <= 2; d++) s += in[y * w + Math.min(w - 1, Math.max(0, x + d))];
                tmp[y * w + x] = s / 5;
            }
        });
        IntStream.range(0, h).parallel().forEach(y -> {
            for (int x = 0; x < w; x++) {
                float s = 0;
                for (int d = -2; d <= 2; d++) s += tmp[Math.min(h - 1, Math.max(0, y + d)) * w + x];
                out[y * w + x] = s / 5;
            }
        });
        return out;
    }

    /** Where fewer than 3 frames were merged (motion): blend towards a 3x3 median (per channel). */
    private void motionDenoise(int[] px, int w, int h, float[] wsum, int cx, int cy) {
        float[] wb = gauss(wsum, W2, H2, 2f);
        int[] src = px.clone();
        IntStream.range(1, h - 1).parallel().forEach(y -> {
            int[] cr = new int[9], cg = new int[9], cbl = new int[9];
            for (int x = 1; x < w - 1; x++) {
                int qy = Math.min(H2 - 1, (cy + y) / 2), qx = Math.min(W2 - 1, (cx + x) / 2);
                float a = Math.min(1f, Math.max(0f, (3f - wb[qy * W2 + qx]) / 2f));
                if (a <= 0) continue;
                int n = 0;
                for (int dy = -1; dy <= 1; dy++) for (int dx = -1; dx <= 1; dx++) {
                    int c = src[(y + dy) * w + x + dx];
                    cr[n] = (c >> 16) & 255;
                    cg[n] = (c >> 8) & 255;
                    cbl[n++] = c & 255;
                }
                Arrays.sort(cr);
                Arrays.sort(cg);
                Arrays.sort(cbl);
                int c = src[y * w + x];
                int r = Math.round(((c >> 16) & 255) * (1 - a) + cr[4] * a);
                int g = Math.round(((c >> 8) & 255) * (1 - a) + cg[4] * a);
                int b = Math.round((c & 255) * (1 - a) + cbl[4] * a);
                px[y * w + x] = 0xFF000000 | r << 16 | g << 8 | b;
            }
        });
    }

    private int shadeChannel(int p) {
        int c = color[p];
        if (c == 0) return 0;
        if (c == 2) return 3;
        // green on a red row = "even" green
        int other = color[(p / 2) * 2 + (1 - p % 2)];
        return other == 0 ? 1 : 2;
    }

    /** The map interpolated to image row y: float[col * 4 + ch], or null. */
    private float[] shadingAt(float[][] rows, int y) {
        if (rows == null) return null;
        float fy = (float) y / (H - 1) * (rows.length - 1);
        int j = Math.min(rows.length - 2, (int) fy);
        float a = fy - j;
        float[] out = new float[rows[0].length];
        for (int i = 0; i < out.length; i++) out[i] = rows[j][i] * (1 - a) + rows[j + 1][i] * a;
        return out;
    }

    private float shadeGain(float[] row, int p, int x) {
        int cols = row.length / 4;
        float fx = (float) x / (W - 1) * (cols - 1);
        int i = Math.min(cols - 2, (int) fx);
        float a = fx - i;
        int ch = shadeChannel(p);
        return row[i * 4 + ch] * (1 - a) + row[(i + 1) * 4 + ch] * a;
    }
}
