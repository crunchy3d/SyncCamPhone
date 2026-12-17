package com.crunchy3d.synccamphone;

import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Range;
import android.util.Size;
import android.view.Surface;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * V0.205 dev01 (item 3): ASTRO START-TIMING TEST, one phone on its own (Probe screen, ~2 min).
 * Astro #113 (2026-12-12): the two 7a started their frames 5.5 ms apart. The start is open-loop: two
 * 200 ms lead frames W0 / W1 measure the camera's frame period, a spacer W2 of computed length should put
 * the first frame at the target T - but the camera's pause after the spacer (exposure change) varies.
 * The test repeats the start 12 times (no files, no clock sync: target = this phone's own time) with the
 * same request type as Astro, plan 1/30 s, 1/4 s, 1 s, 2 s, 2 s at ISO 800, in three variants:
 *   A  as Astro now: W2 + all frames queued at once;
 *   B  "settle": a frame with the first frame's exposure between the spacer and the first frame (the
 *      exposure change then happens one frame earlier);
 *   C  frames queued one by one (each when the frame two before starts), frame F2 with +10 ms frame
 *      duration: can a running series still be re-timed (closed-loop correction of drift / start error)?
 * The report has every frame's start (relative to T), requested / reported exposure and frame duration,
 * and per variant the mean and spread of the first frame's error (the spread is what no learning removes).
 */
final class AstroTimingTest {
    interface Listener {
        void onProgress(String message);

        void onDone(String report);

        void onError(String message);
    }

    static final long LEAD_NS = 200_000_000L;          // as SyncCamera.ASTRO_LEAD_NS
    static final long SYNC_NS = 2_500_000_000L;        // as SyncCamera.ASTRO_SYNC_NS: T = submit + 2.5 s
    static final long PAD_NS = 20_000_000L;            // frame duration = exposure + 20 ms (as Astro)
    static final long C_EXTRA_NS = 10_000_000L;        // variant C: F2 frame duration +10 ms
    static final long[] EXP = {33_333_333L, 250_000_000L, 1_000_000_000L, 2_000_000_000L, 2_000_000_000L};
    static final int ISO = 800;
    static final String[] VARIANTS = {"A", "B", "C"};
    static final int CYCLES = 4;
    // V0.205 dev03 (item 2, #115: a 16 s first frame started 1.8 / 2.0 s late, 203 ms apart; spacer 0.54 s): variant
    // D = a LONG first frame (4 s, 16 s; F0 and F1 the same) right after the spacer ("direct") or after a 1/30 s sync
    // frame Z, spacers about 0.55 / 1.05 / 1.35 s; frames exposure + 50 ms (as Astro now), every second run F0
    // 7.5 ms shorter (can the loop shorten a long frame?)
    static final long D_PAD_NS = 50_000_000L, Z_EXP_NS = 33_333_333L, D_SHORT_NS = -7_500_000L;
    static final long[] D_LONG = {4_000_000_000L, 16_000_000_000L};
    static final long[] D_OFFSET = {-500_000_000L, 0, 300_000_000L};
    static final int D_RUNS = D_LONG.length * 2 * D_OFFSET.length;
    private volatile long[] runExp = EXP;
    private volatile long runPad = PAD_NS, runOffset, runExtra0;
    private volatile boolean runZ;
    private double fitA = Double.NaN, fitB = Double.NaN;
    private final List<double[]> dRes = new ArrayList<>();   // {L s, Z, extra0 ms, spacer, W2->next, Z->F0, F0->F1, W2->F0}

    private final Context ctx;
    private final CameraManager cm;
    private final SurfaceTexture tex;
    private final Listener listener;
    private final StringBuilder rep = new StringBuilder();
    private volatile boolean cancelled;
    private HandlerThread camThread;
    private Handler h;
    private Thread worker;

    private CameraDevice dev;
    private CameraCaptureSession ses;
    private ImageReader rawReader;
    private Surface preview;
    private CameraCharacteristics chars;
    private long minFrameNs;
    private int isoUsed = ISO;

    // one run (camera thread writes, worker reads after the latch)
    private final Map<String, Long> starts = new ConcurrentHashMap<>();
    private final Map<String, long[]> results = new ConcurrentHashMap<>();   // tag -> {exp, frameDur}
    private volatile long runT, runW0, runP, runGap, runSpacer;
    private volatile String runVariant = "A";
    private volatile CountDownLatch runDone;
    private volatile String runNote = "";

    AstroTimingTest(Context ctx, CameraManager cm, SurfaceTexture tex, Listener listener) {
        this.ctx = ctx;
        this.cm = cm;
        this.tex = tex;
        this.listener = listener;
    }

    void start() {
        camThread = new HandlerThread("astrotiming-cam");
        camThread.start();
        h = new Handler(camThread.getLooper());
        worker = new Thread(this::run, "astrotiming");
        worker.start();
    }

    void cancel() {
        cancelled = true;
        if (worker != null) worker.interrupt();
    }

    // ------------------------------------------------------------------ main sequence

    private void run() {
        List<double[]> errs = new ArrayList<>();     // {variant index, F0 start err ms, F0 end err ms, C check ms}
        try {
            rep.append(String.format(Locale.US, "# %s Astro start-timing test, %s %s, Android %s (%s)%n# app %s, %s%n",
                    App.TITLE, Build.MANUFACTURER, Build.MODEL, Build.VERSION.RELEASE, Build.ID, App.VERSION,
                    App.AUTHORS));
            String id = backCamera();
            if (id == null) throw new IllegalStateException("no back camera with RAW");
            open(id);
            rep.append(String.format(Locale.US, "camera %s, RAW %s, min frame %.1f ms, ISO %d, timestamp source %s%n",
                    id, rawReader.getWidth() + "x" + rawReader.getHeight(), minFrameNs / 1e6, isoUsed,
                    chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)));
            rep.append("plan: W0 W1 200 ms, spacer W2 (computed), [B: settle S], F0..F4 = 1/30 s, 1/4 s, 1 s, 2 s, 2 s; ")
                    .append("frame duration = exposure + 20 ms\n")
                    .append("D (dev03): W0 W1, spacer (T offset -500 / 0 / +300 ms), [Z 1/30 s], F0 = F1 = 4 s or 16 s, ")
                    .append("frame = exposure + 50 ms, every 2nd run F0 frame 7.5 ms shorter\n");
            rep.append("times in ms relative to T (= the model's start of F0); 'end err' = F0 end - (T + F0 exposure)\n");
            int run = 0;
            int all = CYCLES * VARIANTS.length + D_RUNS;
            for (int c = 0; c < CYCLES; c++) {
                for (int v = 0; v < VARIANTS.length; v++) {
                    if (cancelled) throw new InterruptedException();
                    run++;
                    progress(String.format(Locale.US, "Astro timing test: run %d of %d (variant %s)", run,
                            all, VARIANTS[v]));
                    runExp = EXP;
                    runPad = PAD_NS;
                    runOffset = 0;
                    runExtra0 = 0;
                    runZ = false;
                    double[] e = oneRun(run, VARIANTS[v]);
                    if (e != null) errs.add(new double[]{v, e[0], e[1], e[2], e[3], e[4], e[5]});
                    previewFor(1500);
                }
            }
            summary(errs);
            calibrate(errs);
            rep.append("\n== VARIANT D (long first frame: direct / after a 1/30 s sync frame Z; F0 = F1)\n");
            save();                                       // A-C saved even if D is stopped
            int di = 0;
            for (long L : D_LONG) {
                for (int z = 0; z < 2; z++) {
                    for (long off : D_OFFSET) {
                        if (cancelled) throw new InterruptedException();
                        run++;
                        progress(String.format(Locale.US, "Astro timing test: run %d of %d (variant D, %.0f s %s)", run,
                                all, L / 1e9, z == 1 ? "after Z" : "direct"));
                        runExp = new long[]{L, L};
                        runPad = D_PAD_NS;
                        runOffset = off;
                        runExtra0 = (di++ % 2 == 1) ? D_SHORT_NS : 0;
                        runZ = z == 1;
                        oneRun(run, "D");
                        previewFor(1500);
                    }
                }
            }
            dSummary();
            rep.append("\nDONE\n");
            save();
            listener.onDone(rep.toString());
        } catch (InterruptedException e) {
            rep.append("\nSTOPPED\n");
            save();
            listener.onError("stopped\n\n" + rep);
        } catch (Throwable e) {
            rep.append("\nERROR ").append(e).append('\n');
            save();
            listener.onError(e + "\n\n" + rep);
        } finally {
            close();
            camThread.quitSafely();
        }
    }

    private void summary(List<double[]> errs) {
        rep.append("\n== SUMMARY (F0 = first frame; spread = standard deviation over the runs)\n");
        for (int v = 0; v < VARIANTS.length; v++) {
            double n = 0, s0 = 0, q0 = 0, s1 = 0, q1 = 0, sc = 0, nc = 0;
            for (double[] e : errs) {
                if ((int) e[0] != v) continue;
                n++;
                s0 += e[1];
                q0 += e[1] * e[1];
                s1 += e[2];
                q1 += e[2] * e[2];
                if (!Double.isNaN(e[3])) {
                    sc += e[3];
                    nc++;
                }
            }
            if (n == 0) continue;
            double m0 = s0 / n, m1 = s1 / n;
            rep.append(String.format(Locale.US, "%s: %d runs, F0 start err mean %+.3f spread %.3f ms; end err mean %+.3f spread %.3f ms",
                    VARIANTS[v], (int) n, m0, Math.sqrt(Math.max(0, q0 / n - m0 * m0)), m1,
                    Math.sqrt(Math.max(0, q1 / n - m1 * m1))));
            if (nc > 0) rep.append(String.format(Locale.US, "; F2->F3 shift vs A %+.3f ms (wanted +%.0f)", sc / nc,
                    C_EXTRA_NS / 1e6));
            rep.append('\n');
        }
    }

    /**
     * V0.205 dev02 (item 3): the start rule of this phone from all runs - first frame start = W2 start + a * spacer
     * + b (least squares over A and C; B's spacer -> settle-frame transition lies off that line), W2 start = W1 start + W period + d (mean), and the closed-loop gain (C's
     * F2->F3 shift / the 10 ms frame-duration change). Saved for Astro (prefs "astroSync") when plausible; the
     * learned start correction of the rule is reset (the rule now holds what it learned).
     */
    private void calibrate(List<double[]> errs) {
        double n = 0, sx = 0, sy = 0, sxx = 0, sxy = 0, nd = 0, sd = 0, ng = 0, sg = 0;
        for (double[] e : errs) {
            if ((int) e[0] != 1 && !Double.isNaN(e[4]) && !Double.isNaN(e[5]) && e[5] > 0) {   // A, C (B: other transition)
                n++;
                sx += e[4];
                sy += e[5];
                sxx += e[4] * e[4];
                sxy += e[4] * e[5];
            }
            if (!Double.isNaN(e[6]) && Math.abs(e[6]) < 100) {
                nd++;
                sd += e[6];
            }
            if (!Double.isNaN(e[3])) {
                ng++;
                sg += e[3] / (C_EXTRA_NS / 1e6);
            }
        }
        rep.append("\n== CALIBRATION (V0.205 dev02: used by Astro on this phone)\n");
        double den = n * sxx - sx * sx;
        if (n < 5 || den <= 0 || nd < 3) {
            rep.append("not enough runs: nothing saved\n");
            return;
        }
        double a = (n * sxy - sx * sy) / den, b = (sy - a * sx) / n, d = sd / nd;
        fitA = a;
        fitB = b;
        double q = 0;
        for (double[] e : errs) {
            if ((int) e[0] == 1 || Double.isNaN(e[4]) || Double.isNaN(e[5]) || e[5] <= 0) continue;
            double r = e[5] - (a * e[4] + b);
            q += r * r;
        }
        double rms = Math.sqrt(q / n);
        double gain = ng > 0 ? sg / ng : Double.NaN;
        boolean gainOk = !Double.isNaN(gain) && gain > 0.5 && gain < 4;
        rep.append(String.format(Locale.US, "first frame start = W2 start + %.4f * spacer %+.2f ms (%d runs, rms %.2f ms)%n",
                a, b, (int) n, rms));
        rep.append(String.format(Locale.US, "W2 start = W1 start + W period %+.2f ms (%d runs)%n", d, (int) nd));
        rep.append(Double.isNaN(gain) ? "closed-loop gain: no C runs\n"
                : String.format(Locale.US, "closed-loop gain %.2f (%d runs)%s%n", gain, (int) ng,
                gainOk ? "" : " - implausible, not used"));
        if (a < 0.5 || a > 2 || Math.abs(b) > 300 || Math.abs(d) > 100 || rms > 3) {
            rep.append("implausible (or too scattered): NOT saved, Astro keeps its previous start rule\n");
            return;
        }
        android.content.SharedPreferences.Editor ed = ctx.getSharedPreferences("astroSync", Context.MODE_PRIVATE).edit()
                .putFloat("ruleA", (float) a)
                .putLong("ruleBNs", Math.round(b * 1e6))
                .putLong("ruleDNs", Math.round(d * 1e6))
                .putLong("rcorrNs", 0);
        if (gainOk) ed.putFloat("loopGain", (float) gain);
        ed.apply();
        rep.append("SAVED: Astro uses this rule from now on (main camera), its learned start correction reset to 0\n");
    }

    /** dev03: variant D per run and per group (residual = start after the spacer - the A/C rule). */
    private void dSummary() {
        rep.append("\n== VARIANT D SUMMARY (ms; 'rule res' = start of the frame after the spacer - (W2 + a*spacer + b))\n");
        for (double[] r : dRes) {
            double res = Double.isNaN(fitA) ? Double.NaN : r[4] - (fitA * r[3] + fitB);
            rep.append(String.format(Locale.US, "%2.0f s %-7s spacer %7.1f  W2->%s %8.1f  rule res %+7.1f  Z->F0 %8.1f  "
                            + "W2->F0 %8.1f  F0->F1 %9.1f (F0 frame %+.1f)%n", r[0], r[1] > 0 ? "after Z" : "direct",
                    r[3], r[1] > 0 ? "Z " : "F0", r[4], res, r[5], r[7], r[6], r[2]));
        }
        for (long L : D_LONG) {
            for (int z = 0; z < 2; z++) {
                double n = 0, s = 0, q = 0, nz = 0, sz = 0, qz = 0;
                double n0 = 0, s0 = 0, n1 = 0, s1 = 0;
                for (double[] r : dRes) {
                    if (r[0] != L / 1e9 || (int) r[1] != z) continue;
                    double res = Double.isNaN(fitA) ? Double.NaN : r[4] - (fitA * r[3] + fitB);
                    if (!Double.isNaN(res)) {
                        n++;
                        s += res;
                        q += res * res;
                    }
                    if (!Double.isNaN(r[5])) {
                        nz++;
                        sz += r[5];
                        qz += r[5] * r[5];
                    }
                    if (!Double.isNaN(r[6])) {
                        if (r[2] == 0) {
                            n0++;
                            s0 += r[6];
                        } else {
                            n1++;
                            s1 += r[6];
                        }
                    }
                }
                if (n + nz + n0 == 0) continue;
                double m = n > 0 ? s / n : Double.NaN, mz = nz > 0 ? sz / nz : Double.NaN;
                rep.append(String.format(Locale.US, "%.0f s %s: rule res mean %+.1f spread %.1f (%d)", L / 1e9,
                        z == 1 ? "after Z" : "direct", m, n > 0 ? Math.sqrt(Math.max(0, q / n - m * m)) : Double.NaN, (int) n));
                if (nz > 0) rep.append(String.format(Locale.US, "; Z->F0 mean %.1f spread %.1f (%d)", mz,
                        Math.sqrt(Math.max(0, qz / nz - mz * mz)), (int) nz));
                if (n0 > 0 && n1 > 0) rep.append(String.format(Locale.US, "; F0->F1 %.1f, with F0 %.1f ms shorter %.1f -> gain %.2f",
                        s0 / n0, -D_SHORT_NS / 1e6, s1 / n1, (s1 / n1 - s0 / n0) / (D_SHORT_NS / 1e6)));
                rep.append('\n');
            }
        }
    }

    private void progress(String s) {
        if (cancelled) return;
        int n = rep.length();
        listener.onProgress(s + "\n\n" + (n > 1500 ? "..." + rep.substring(n - 1500) : rep.toString()));
    }

    private double aSpacing23 = Double.NaN;          // F2 -> F3 start spacing of the last A run (for C)

    /** One start: {F0 start err ms, F0 end err ms, C: F2->F3 spacing minus A's (ms) or NaN}. */
    private double[] oneRun(int run, String variant) throws Exception {
        starts.clear();
        results.clear();
        runVariant = variant;
        runNote = "";
        runW0 = 0;
        runDone = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        h.post(() -> {
            try {
                ses.stopRepeating();
                runT = SystemClock.elapsedRealtimeNanos() + SYNC_NS + runOffset;
                ses.capture(req(LEAD_NS, 0, "W0"), cb, h);
                ses.capture(req(LEAD_NS, 0, "W1"), cb, h);
            } catch (Exception e) {
                runNote = "start failed: " + e;
                runDone.countDown();
            }
            go.countDown();
        });
        go.await(3, TimeUnit.SECONDS);
        long total = SYNC_NS + 2_000_000_000L;
        for (long e : runExp) total += e + runPad + 50_000_000L;
        if (!runDone.await(total / 1_000_000L, TimeUnit.MILLISECONDS)) runNote += " (timeout: frames missing)";
        Thread.sleep(300);                            // last results
        // report
        StringBuilder l = new StringBuilder();
        l.append(String.format(Locale.US, "%n-- run %d variant %s: W period %.3f ms, gap %.3f ms, spacer %.3f ms%s%n",
                run, variant, runP / 1e6, runGap / 1e6, runSpacer / 1e6, runNote));
        List<String> tags = new ArrayList<>(Arrays.asList("W0", "W1", "W2", "S", "Z", "F0", "F1", "F2", "F3", "F4"));
        Long prev = null;
        for (String t : tags) {
            Long s = starts.get(t);
            if (s == null) continue;
            long[] r = results.get(t);
            l.append(String.format(Locale.US, "   %-2s start %+10.3f  (+%9.3f)  exp %s  frame %s%n", t, (s - runT) / 1e6,
                    prev == null ? 0 : (s - prev) / 1e6,
                    r != null ? String.format(Locale.US, "%9.3f", r[0] / 1e6) : "        ?",
                    r != null ? String.format(Locale.US, "%9.3f", r[1] / 1e6) : "?"));
            prev = s;
        }
        rep.append(l);
        Long f0 = starts.get("F0");
        if (f0 == null) return null;
        long[] r0 = results.get("F0");
        double startErr = (f0 - runT) / 1e6;
        double endErr = (f0 + (r0 != null ? r0[0] : runExp[0]) - (runT + runExp[0])) / 1e6;
        if ("D".equals(variant)) {
            Long dw2 = starts.get("W2"), dz = starts.get("Z"), df1 = starts.get("F1");
            Long nx0 = runZ ? dz : f0;
            dRes.add(new double[]{runExp[0] / 1e9, runZ ? 1 : 0, runExtra0 / 1e6, runSpacer / 1e6,
                    dw2 != null && nx0 != null ? (nx0 - dw2) / 1e6 : Double.NaN,
                    dz != null ? (f0 - dz) / 1e6 : Double.NaN,
                    df1 != null ? (df1 - f0) / 1e6 : Double.NaN,
                    dw2 != null ? (f0 - dw2) / 1e6 : Double.NaN});
            rep.append(String.format(Locale.US, "   D: first frame %.0f s %s, F0 frame %+.1f ms%n", runExp[0] / 1e9,
                    runZ ? "after Z" : "direct", runExtra0 / 1e6));
            return null;
        }
        double cShift = Double.NaN;
        Long f2 = starts.get("F2"), f3 = starts.get("F3");
        if (f2 != null && f3 != null) {
            double sp = (f3 - f2) / 1e6;
            if ("A".equals(variant)) aSpacing23 = sp;
            else if ("C".equals(variant) && !Double.isNaN(aSpacing23)) cShift = sp - aSpacing23;
        }
        rep.append(String.format(Locale.US, "   F0 start err %+.3f ms, end err %+.3f ms%s%n", startErr, endErr,
                Double.isNaN(cShift) ? "" : String.format(Locale.US, ", F2->F3 vs A %+.3f ms", cShift)));
        // dev02 calibration data: spacer -> start of the frame after it (B: the settle frame, same exposure as F0),
        // W1 -> W2 vs the W period
        Long w1 = starts.get("W1"), w2 = starts.get("W2"), nx = starts.get("B".equals(variant) ? "S" : "F0");
        double y = w2 != null && nx != null ? (nx - w2) / 1e6 : Double.NaN;
        double dW = w1 != null && w2 != null ? (w2 - w1 - runP) / 1e6 : Double.NaN;
        return new double[]{startErr, endErr, cShift, runSpacer / 1e6, y, dW};
    }

    /** Camera thread: W1 started -> spacer + frames (as SyncCamera.astroLeadStarted / astroQueueFrames). */
    private void queueFrames(long w1) {
        try {
            long p = w1 - runW0;
            long gap = p - LEAD_NS;
            long w2 = w1 + p;
            long spacer = runT - w2 - gap;
            String v = runVariant;
            if ("B".equals(v)) spacer -= EXP[0] + PAD_NS + gap;   // the settle frame S takes its place
            runP = p;
            runGap = gap;
            runSpacer = spacer;
            if (spacer < 50_000_000L || spacer > 2_000_000_000L) {
                runNote = String.format(Locale.US, " SPACER OUT OF RANGE (%.1f ms)", spacer / 1e6);
                runDone.countDown();
                return;
            }
            ses.capture(req(spacer, 0, "W2"), cb, h);
            if ("D".equals(v)) {
                if (runZ) ses.capture(req(Z_EXP_NS, 0, "Z"), cb, h);
                for (int j = 0; j < runExp.length; j++) ses.capture(req(runExp[j], j == 0 ? runExtra0 : 0, "F" + j, runPad), cb, h);
                return;
            }
            if ("B".equals(v)) ses.capture(req(EXP[0], 0, "S"), cb, h);
            int upTo = "C".equals(v) ? 2 : EXP.length;      // C: F0, F1 now, F2.. when F0.. start
            for (int j = 0; j < upTo; j++) ses.capture(req(EXP[j], 0, "F" + j), cb, h);
        } catch (Exception e) {
            runNote = " queue failed: " + e;
            runDone.countDown();
        }
    }

    private final CameraCaptureSession.CaptureCallback cb = new CameraCaptureSession.CaptureCallback() {
        @Override public void onCaptureStarted(CameraCaptureSession s, CaptureRequest r, long ts, long n) {
            Object o = r.getTag();
            if (o == null) return;
            String t = o.toString();
            starts.put(t, ts);
            if ("W0".equals(t)) runW0 = ts;
            else if ("W1".equals(t)) queueFrames(ts);
            else if ("C".equals(runVariant) && t.startsWith("F")) {
                int k = t.charAt(1) - '0' + 2;               // frame k starts -> queue frame k + 2
                if (k < EXP.length) {
                    try {
                        ses.capture(req(EXP[k], k == 2 ? C_EXTRA_NS : 0, "F" + k), cb, h);
                    } catch (Exception e) {
                        runNote += " C queue failed: " + e;
                    }
                }
            }
        }

        @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r, TotalCaptureResult res) {
            Object o = r.getTag();
            if (o == null) return;
            String t = o.toString();
            Long e = res.get(CaptureResult.SENSOR_EXPOSURE_TIME);
            Long d = res.get(CaptureResult.SENSOR_FRAME_DURATION);
            results.put(t, new long[]{e != null ? e : -1, d != null ? d : -1});
            if (("F" + (runExp.length - 1)).equals(t)) runDone.countDown();
        }
    };

    /** The Astro request (as SyncCamera.buildAstroRequest): manual, focus infinity, exposure + 20 ms frame. */
    private CaptureRequest req(long exposureNs, long extraNs, String tag) throws Exception {
        return req(exposureNs, extraNs, tag, PAD_NS);
    }

    private CaptureRequest req(long exposureNs, long extraNs, String tag, long padNs) throws Exception {
        CaptureRequest.Builder b = dev.createCaptureRequest(CameraDevice.TEMPLATE_MANUAL);
        b.addTarget(rawReader.getSurface());
        b.addTarget(preview);
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_OFF);
        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
        b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
        b.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0f);
        Range<Integer>[] fr = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (fr != null && fr.length > 0) {
            Range<Integer> lo = fr[0];
            for (Range<Integer> r : fr) if (r.getLower() < lo.getLower()) lo = r;
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, lo);
        }
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureNs);
        b.set(CaptureRequest.SENSOR_SENSITIVITY, isoUsed);
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, Math.max(minFrameNs, exposureNs + padNs) + extraNs);
        b.setTag(tag);
        return b.build();
    }

    // ------------------------------------------------------------------ camera helpers

    private String backCamera() throws Exception {
        for (String id : cm.getCameraIdList()) {
            CameraCharacteristics c = cm.getCameraCharacteristics(id);
            Integer f = c.get(CameraCharacteristics.LENS_FACING);
            if (f == null || f != CameraMetadata.LENS_FACING_BACK) continue;
            if (!CameraInfo.has(c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),
                    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)) continue;
            chars = c;
            return id;
        }
        return null;
    }

    private void open(String id) throws Exception {
        final CountDownLatch c = new CountDownLatch(1);
        cm.openCamera(id, new CameraDevice.StateCallback() {
            @Override public void onOpened(CameraDevice d) {
                dev = d;
                c.countDown();
            }

            @Override public void onDisconnected(CameraDevice d) {
                d.close();
                c.countDown();
            }

            @Override public void onError(CameraDevice d, int e) {
                d.close();
                c.countDown();
            }
        }, h);
        if (!c.await(4, TimeUnit.SECONDS) || dev == null) throw new IllegalStateException("camera " + id + " did not open");
        StreamConfigurationMap m = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size raw = null;
        for (Size z : m.getOutputSizes(ImageFormat.RAW_SENSOR)) {
            if (raw == null || (long) z.getWidth() * z.getHeight() > (long) raw.getWidth() * raw.getHeight()) raw = z;
        }
        minFrameNs = m.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, raw);
        Range<Integer> ir = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        if (ir != null) isoUsed = Math.max(ir.getLower(), Math.min(ir.getUpper(), ISO));
        tex.setDefaultBufferSize(1280, 960);
        preview = new Surface(tex);
        rawReader = ImageReader.newInstance(raw.getWidth(), raw.getHeight(), ImageFormat.RAW_SENSOR, 4);
        rawReader.setOnImageAvailableListener(r -> {
            try {
                Image img = r.acquireNextImage();
                if (img != null) img.close();       // timing only: no files
            } catch (Exception ignored) {
                // reader closed
            }
        }, h);
        final CountDownLatch cfg = new CountDownLatch(1);
        final CameraCaptureSession[] got = new CameraCaptureSession[1];
        dev.createCaptureSession(new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                Arrays.asList(new OutputConfiguration(preview), new OutputConfiguration(rawReader.getSurface())),
                h::post, new CameraCaptureSession.StateCallback() {
            @Override public void onConfigured(CameraCaptureSession s) {
                got[0] = s;
                cfg.countDown();
            }

            @Override public void onConfigureFailed(CameraCaptureSession s) {
                cfg.countDown();
            }
        }));
        if (!cfg.await(5, TimeUnit.SECONDS) || got[0] == null) throw new IllegalStateException("session failed");
        ses = got[0];
        previewFor(1500);
    }

    private void previewFor(long ms) throws Exception {
        CaptureRequest.Builder pb = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
        pb.addTarget(preview);
        ses.setRepeatingRequest(pb.build(), null, h);
        Thread.sleep(ms);
    }

    private void close() {
        try {
            if (ses != null) ses.close();
        } catch (Exception ignored) {
            // closing anyway
        }
        ses = null;
        if (dev != null) dev.close();
        dev = null;
        if (rawReader != null) rawReader.close();
        rawReader = null;
        if (preview != null) preview.release();
        preview = null;
    }

    private void save() {
        try {
            Downloads.Out out = Downloads.open(ctx, "Info/" + Downloads.fileName("astro_timing", "txt"), "text/plain");
            try (OutputStream os = out.stream) {
                os.write(rep.toString().getBytes(StandardCharsets.UTF_8));
            }
            rep.append("Saved: ").append(out.path).append('\n');
        } catch (Exception e) {
            rep.append("(report save failed: ").append(e.getMessage()).append(")\n");
        }
    }
}
