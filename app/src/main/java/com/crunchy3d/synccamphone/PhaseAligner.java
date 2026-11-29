package com.crunchy3d.synccamphone;

import java.util.Arrays;

/**
 * Measures the frame phase of this camera (in master time) against the reference camera and
 * corrects it with one-frame duration steps. Also measures this camera's own period and frame
 * anchor, which the master uses when this camera is the reference.
 *
 * Runs on the camera thread (onFrame); results are read by other threads via volatile fields.
 */
final class PhaseAligner {
    static final int N = 30;                 // frames per estimate (1 s at 30 fps)
    static final int N_FAST = 10;            // frames per estimate while not yet aligned
    // tighter since 2026-11-17 (user: correct at 10 us): was 50 / 100 us
    static final long ALIGN_NS = 20_000;     // aligning: correct until |error| < 20 us
    static final long TRACK_NS = 40_000;     // aligned: correct again when |error| > 40 us

    // Drift-aware tracking: once the phase drift rate is known, let the phase sweep through
    // zero: correct when it is TRIG_NS past zero in the drift direction, to TARGET_NS on the
    // other side. Gives a sawtooth centred on zero instead of one between 0 and -TRACK_NS.
    // +-10 us (was 30 / 25 us): sawtooth -10..+10 us, a small step about every 3 s at 6.5 us/s
    static final long TRIG_NS = 10_000;
    static final long TARGET_NS = 10_000;
    static final double MIN_DRIFT_NS_PER_S = 1_000;   // below 1 us/s: use plain hysteresis
    // FILTERED TRACKING WITH OVERSHOOT (#5, user's design 2026-11-25). The Pixel 4's phase estimates scatter
    // ~+-15 us (much of it the Wi-Fi clock); deciding on single estimates chased that noise (a step every
    // 2.5 s, half the wrong way) and every step paused the measurement ~1 s (red / "measuring"). Now:
    //  - first-order filter y = y + A (x - y) per frame (time constant ~1 s on top of the 1 s median),
    //    started at the measured value;
    //  - aligned: filtered > +TRACK_T -> step to -TRACK_T/2, < -TRACK_T -> to +TRACK_T/2 (overshoot by the
    //    sign of the error: a real drift gives a long sawtooth around zero, noise alone rarely reaches T);
    //  - a step shifts the stored frame times and the filter by the step: no measurement pause;
    //  - coarse: |filtered| or |measured - filtered| > COARSE_NS -> straight to 0, filter restarted.
    static final double FILTER_A = 1.0 / 30;
    static final long TRACK_T_NS = 20_000;
    static final long COARSE_NS = 1_000_000;
    private double filtNs = Double.NaN;
    volatile double rawPhaseNs = Double.NaN;  // last unfiltered estimate (log)
    volatile int coarseSteps;
    private long pendingDelta;                // the step requested, applied to the history when it lands
    volatile double noiseNs = Double.NaN;     // (unused since the filter; kept for the log format)

    double trigNs() {
        return TRACK_T_NS;
    }
    // segment length for a drift estimate: the segments between the steps are ~2 s now (was 5 s / 50)
    static final double MIN_SEG_S = 1.5;
    static final int MIN_SEG_POINTS = 40;

    /** Reference frame grid in master time: frames at t0 + k * period. */
    static final class Ref {
        final long t0;
        final double period;

        Ref(long t0, double period) {
            this.t0 = t0;
            this.period = period;
        }
    }

    private final long[] buf = new long[64];
    final ControlGrid ctrlGrid = new ControlGrid();   // dev04 (CONTROL only)
    private int count;                        // frames since the last reset
    private String pendingTag;                // step requested, its frame not seen yet
    private int pendingFrames;

    volatile boolean phaseValid;
    volatile double phaseNs;
    volatile boolean aligned;
    volatile int steps;
    volatile double lastStepNs;
    volatile boolean ownValid;
    volatile long ownT0;                      // a recent own frame time (master time), robust
    volatile double ownPeriodNs;              // own frame period in master time
    volatile boolean driftValid;
    volatile double driftNsPerS;              // phase drift rate (ns per second)

    // phase estimates since the last step: (master time, phase)
    private final long[] segT = new long[1024];
    private final double[] segP = new double[1024];
    private int segCount;

    void reset() {
        count = 0;
        pendingTag = null;
        phaseValid = false;
        ownValid = false;
        aligned = false;
        segCount = 0;
        driftValid = false;
    }

    /** Least-squares slope (ns/s) of the current segment, or NaN if it is too short. */
    private double segmentSlope() {
        int n = Math.min(segCount, segT.length);
        if (n < MIN_SEG_POINTS) return Double.NaN;
        int first = segCount - n;
        long t0 = segT[first % segT.length];
        double span = (segT[(segCount - 1) % segT.length] - t0) / 1e9;
        if (span < MIN_SEG_S) return Double.NaN;
        double mx = 0, my = 0;
        for (int i = first; i < segCount; i++) {
            mx += (segT[i % segT.length] - t0) / 1e9;
            my += segP[i % segP.length];
        }
        mx /= n;
        my /= n;
        double sxx = 0, sxy = 0;
        for (int i = first; i < segCount; i++) {
            double dx = (segT[i % segT.length] - t0) / 1e9 - mx;
            sxx += dx * dx;
            sxy += dx * (segP[i % segP.length] - my);
        }
        if (sxx <= 0) return Double.NaN;
        double b = sxy / sxx, r2 = 0;
        for (int i = first; i < segCount; i++) {
            double dx = (segT[i % segT.length] - t0) / 1e9 - mx;
            double r = segP[i % segP.length] - my - b * dx;
            r2 += r * r;
        }
        lastResidNs = Math.sqrt(r2 / n);
        return b;
    }

    private double lastResidNs = Double.NaN;

    /**
     * @param tMaster frame timestamp converted to master time (Long.MIN_VALUE if no clock yet)
     * @param ref     reference grid, or null
     * @param correct true if this camera should steer its phase (align on, not the reference)
     */
    // DEVELOPMENT per-frame log (FrameLog): this frame's single measurement e, u, uf and the step requested
    double frameE = Double.NaN, frameU = Double.NaN, frameUf = Double.NaN, frameDelta = 0;

    // DEVELOPMENT PI controller (#46, user's design 2026-11-28), chosen on the CONTROL phone (Settings > Sync test):
    // once aligned, on every frame: ui = ui + e/KI;  delta = -e/KP - ui;  one frame of P + delta is requested.
    // ui learns the rate difference of the two cameras. |e| > COARSE_NS: classic coarse step to 0, ui = 0.
    volatile boolean piMode;
    volatile double piKp = 30, piKi = 1000;
    private double ui;
    // anti-windup (user 2026-11-28): beyond [uiMin, uiMax] ui is frozen while e would push it further out
    volatile double uiMinNs = -10_000, uiMaxNs = 10_000;
    double frameUi = Double.NaN;
    double frameEm = Double.NaN;                      // median of 5 used by the PI (log)
    static final int EM_N = 5;
    private final double[] em = new double[EM_N];
    private int emN;

    private static double median3(double a, double b, double c) {
        return Math.max(Math.min(a, b), Math.min(Math.max(a, b), c));
    }
    volatile int piSteps;

    void onFrame(long tMaster, String tag, Ref ref, boolean correct, SyncCamera cam) {
        frameE = tMaster != Long.MIN_VALUE && ref != null && ref.period > 0
                ? wrap(tMaster - ref.t0, ref.period) : Double.NaN;
        frameU = Double.NaN;
        frameDelta = 0;
        frameEm = Double.NaN;
        if (!aligned) emN = 0;                         // the median of 3 starts afresh after a coarse step
        if (!aligned) owed = 0;
        if (!aligned && rLen > 0) rateClear();         // a coarse step breaks the phase history
        // 2026-11-29: r only from intervals while aligned - dev09: unless the alignment fails for 3 s (Beam Pro:
        // frames 24 us shorter than requested, the steps only cancelled the drift, phase stuck at -300 us)
        if (aligned) unalignedFrames = 0;
        else if (++unalignedFrames <= UNALIGNED_RATE) rIvN = 0;
        if (ref != null && ref.period > 0) refPeriodNs = ref.period;
        curTag = tag;
        measureQ();
        onFrame2(tMaster, tag, ref, correct, cam);
        if (rateMode && !aligned && unalignedFrames > UNALIGNED_RATE && cam != null) updateTrim(cam);   // dev09
        frameQ = piMode ? qUsedNs() : Double.NaN;
        frameOwed = piMode ? owed : Double.NaN;
        frameUf = filtNs;
        frameUi = !piMode ? Double.NaN : rateMode ? rateUsedNs() : ui;
        frameTrim = rateMode ? trimNs : Double.NaN;
        frameSlope = rateMode ? rateFitNs : Double.NaN;
    }

    /** PI step on this frame (aligned, no coarse step pending). Returns false if a coarse step is needed. */
    private boolean piStep(SyncCamera cam) {
        double e1 = frameE;
        if (Double.isNaN(e1)) return true;
        // median of the last 3 frames (user 2026-11-28): single-frame timestamp outliers (Pixel 7a #9ECD,
        // 150-470 us) must not move the camera
        // median of 5 (user 2026-11-28): also 2 bad frames in a row (7a #9ECD at 72 s: 3 in a row)
        em[emN % EM_N] = e1;
        emN++;
        double e = emN >= EM_N ? median(em) : e1;
        frameEm = e;
        if (Math.abs(e) > COARSE_NS) {
            emN = 0;
            return false;
        }
        double kp = piKp > 0 ? piKp : 30, ki = piKi > 0 ? piKi : 1000;
        double uiNew, d;
        if (rateMode) {
            // P + RATE (user 2026-11-28): the phase alone would drift by r per frame; r is measured as the slope
            // of phi = e - (corrections landed) over the last rateWinS seconds and fed forward: delta = -e/P - r
            double landedNow = lagQ[lagN % LAG];          // the correction sent LAG frames ago lands now
            cumLanded += landedNow;
            ratePoint(e - cumLanded);                     // phase-slope fit: log only (check)
            updateTrim(cam);
            uiNew = rateUsedNs();
            d = -e / kp - uiNew;
        } else {
            double inc = e / ki;
            boolean freeze = (ui >= uiMaxNs && inc > 0) || (ui <= uiMinNs && inc < 0);
            uiNew = freeze ? ui : ui + inc;
            d = -e / kp - uiNew;
        }
        if (!cam.stepsAllowed()) {                 // e.g. HDR burst: no correction, no integration
            if (rateMode) lagQ[lagN++ % LAG] = 0;
            return true;
        }
        // sigma-delta (2026-11-28): the sensor changes the frame duration only in whole lines (q: 10 Pro
        // 6.25 us, 7a ~14 us); smaller requests were ignored. Owed corrections are collected and sent as n * q.
        double q = qUsedNs();
        double owedNew = Math.max(-OWED_MAX_NS, Math.min(OWED_MAX_NS, owed + d));
        long n = Math.round(owedNew / q);
        long req = Math.round(n * q);
        // 2026-11-29: q locked at 2 lines (28 us on the 7a): all requests were multiples of 28, so every measured
        // step confirmed 28. Every 4th single step asks for half a line: if it lands as half, q is halved by the
        // lower cluster; with the right q it lands as 0 or 1 line and changes nothing.
        boolean probe = Math.abs(n) == 1 && qManualNs <= 0 && ++stepCount % 4 == 0;
        if (probe) req = Math.round(n * q / 2);
        String sentTagNow = n != 0 ? cam.requestStep(req) : null;
        if (sentTagNow != null) noteSent(sentTagNow, req, probe);
        if (n != 0 && sentTagNow == null) {
            if (rateMode) lagQ[lagN++ % LAG] = 0;
            return true;
        }
        if (rateMode) lagQ[lagN++ % LAG] = req;
        else ui = uiNew;
        owed = owedNew - req;
        frameDelta = req;
        if (n != 0) {
            lastStepNs = req;
            piSteps++;
        }
        return true;
    }

    // ---- P + rate: rate of the uncorrected phase, least-squares slope over a sliding window ----
    volatile boolean rateMode;
    // computed rate (user 2026-11-28): r = P_own (local, frames without step) * (1 + c1) - P_ref; most of it goes
    // into the camera's own frame duration (trim), the residual rRes is fed forward per frame
    volatile double clockRate;                        // c1 of the clock conversion (set by the activity)
    String curTag;
    private String prevTag;
    private final double[] rIv = new double[90];
    private int rIvN;
    private int unalignedFrames;                      // dev09: frames since the last aligned frame
    static final int UNALIGNED_RATE = 90;             // dev09: ~3 s
    volatile double rRes = Double.NaN;                // residual rate after the trim (ns per frame)
    volatile long trimNs;
    private int trimFrames;
    private int trimSkip;
    double frameTrim = Double.NaN, frameSlope = Double.NaN;

    private void updateTrim(SyncCamera cam) {
        int n = Math.min(rIvN, rIv.length);
        // 2026-11-29: was n >= 15 used at once: r jumped -0.4 / +3.2 / -0.4 / +0.9 us per frame within 2 s at the
        // start. Now 45 intervals, the clock rate limited to +-20 ppm, and the value used follows smoothly.
        if (n >= 45) {
            double pOwn = median(Arrays.copyOf(rIv, n));
            double c1 = Math.max(-100e-6, Math.min(100e-6, clockRate));   // dev10: the clock fit limits it (20/100 ppm)
            double r = pOwn * (1 + c1) - refPeriodNs;
            // 2026-11-29: start from the remembered rate of the pair and follow slowly (~3 s): the first value
            // (-3.3 instead of -0.14 us per frame) ran the phase off by 135 us and q locked at 2 lines
            if (Double.isNaN(rRes)) rRes = Double.isNaN(rateInitNs) ? r : rateInitNs + trimNs;
            rRes += (r - rRes) / 90;
        }
        if (++trimFrames < 45 || Double.isNaN(rRes)) return;
        double q = qUsedNs();
        if (Math.abs(rRes) < 0.6 * q) return;           // small residual: the per-frame feed forward does it
        // whole lines only (user 2026-11-28): the camera applies the trim in lines anyway; the exact rest stays
        // in the per-frame feed forward
        long lines = Math.round(-rRes / q);
        if (lines == 0) return;
        long newTrim = trimNs + Math.round(lines * q);
        if (Math.abs(newTrim) > 200_000) return;         // implausible (> 200 us per frame)
        rRes = rRes + (newTrim - trimNs);                 // expected until the new frames are measured
        trimNs = newTrim;
        cam.setTrim(newTrim);
        rIvN = 0;
        trimFrames = 0;
        trimSkip = 8;
    }
    volatile double rateWinS = 30;
    volatile double rateInitNs = Double.NaN;          // remembered per CONTROL phone (set by the activity)
    volatile double rateFitNs = Double.NaN;           // measured (ns per frame); NaN until the window has 10 s
    private double rateStartNs = Double.NaN;          // own period - reference period at the alignment
    static final int LAG = 3;                         // frames from a request to its frame
    private final double[] lagQ = new double[LAG];
    private int lagN;
    private double cumLanded;
    private final double[] rT = new double[4096], rP = new double[4096];
    private int rHead, rLen;
    private int rCount;
    private double refPeriodNs = 33_333_333;

    double rateUsedNs() {
        if (!Double.isNaN(rRes)) return rRes;
        if (trimNs != 0) return 0;
        if (!Double.isNaN(rateInitNs)) return rateInitNs;
        return Double.isNaN(rateStartNs) ? 0 : rateStartNs;
    }

    private void rateClear() {
        if (!Double.isNaN(rRes)) rateInitNs = rRes - trimNs;       // the rate belongs to the pair: keep it
        rLen = 0;
        rateFitNs = Double.NaN;
        cumLanded = 0;
        java.util.Arrays.fill(lagQ, 0);
    }

    private void ratePoint(double phi) {
        if (localNs == Long.MIN_VALUE) return;
        double t = localNs / 1e9;
        int cap = rT.length;
        rT[(rHead + rLen) % cap] = t;
        rP[(rHead + rLen) % cap] = phi;
        if (rLen < cap) rLen++;
        else rHead = (rHead + 1) % cap;
        double win = Math.max(5, Math.min(120, rateWinS));
        while (rLen > 2 && t - rT[rHead] > win) {
            rHead = (rHead + 1) % cap;
            rLen--;
        }
        if (++rCount % 15 != 0 || rLen < 100) return;
        double t0 = rT[rHead];
        if (t - t0 < Math.min(10, win)) return;
        double mx = 0, my = 0;
        for (int i = 0; i < rLen; i++) {
            int j = (rHead + i) % cap;
            mx += rT[j] - t0;
            my += rP[j];
        }
        mx /= rLen;
        my /= rLen;
        double sxx = 0, sxy = 0;
        for (int i = 0; i < rLen; i++) {
            int j = (rHead + i) % cap;
            double dx = rT[j] - t0 - mx;
            sxx += dx * dx;
            sxy += dx * (rP[j] - my);
        }
        if (sxx > 0) rateFitNs = sxy / sxx * refPeriodNs / 1e9;   // ns per second -> ns per frame
    }

    // ---- line step q of the frame duration (sigma-delta), auto-measured from the own frame intervals ----
    volatile double qManualNs;                        // > 0: set by the user; 0 = auto
    volatile double qEstNs = Double.NaN;              // measured
    long localNs = Long.MIN_VALUE;                    // this frame's local timestamp (set before onFrame)
    private long prevLocalNs = Long.MIN_VALUE;
    private double lastIv = Double.NaN;
    private final double[] ivRing = new double[61];
    private int ivN;
    private final double[] devRing = new double[300];
    private int devN;
    private double owed;
    static final double OWED_MAX_NS = 500_000;
    static final double Q_DEFAULT_NS = 10_000;        // until measured
    double frameQ = Double.NaN, frameOwed = Double.NaN;

    double qUsedNs() {
        if (qManualNs > 0) return qManualNs;
        if (!Double.isNaN(qEstNs)) return qEstNs;
        return qInitNs > 0 ? qInitNs : Q_DEFAULT_NS;
    }
    volatile double qInitNs;                          // remembered for this phone (set by the activity)
    private int stepCount;

    /** Frame interval deviations from the median interval: whole-line steps (2..40 us) -> q. */
    private void measureQ() {
        long l = localNs;
        String pt = prevTag;
        prevTag = curTag;
        if (l == Long.MIN_VALUE) return;
        long p = prevLocalNs;
        String prevTag = pt;
        prevLocalNs = l;
        if (p == Long.MIN_VALUE) return;
        double iv = l - p;
        double ivInto = lastIv;                           // the interval INTO the previous frame
        lastIv = iv;
        // P + rate: the interval after a plain stream frame ("R", no step) = the own trimmed period, local clock
        // 2026-11-29: and into a plain frame too: on the Pixel 10 Pro a step shows in the interval INTO its frame
        if (trimSkip > 0) trimSkip--;                     // frames still from before the last trim change
        else if (prevTag != null && prevTag.startsWith("R") && curTag != null && curTag.startsWith("R")) {
            rIv[rIvN % rIv.length] = iv;
            rIvN++;
        }
        ivRing[ivN % ivRing.length] = iv;
        ivN++;
        if (ivN < 15) return;
        // q from the EFFECT of our own steps (user 2026-11-28): the old estimate from the interval spread took
        // the 7a's timestamp jitter (~5 us) for the line (~14 us) and the camera ignored every request
        if (prevTag == null || !prevTag.startsWith("S")) return;
        double req = sentReq(prevTag);
        if (Double.isNaN(req) || req == 0 || Math.abs(req) > 60_000) return;
        int n = Math.min(rIvN, rIv.length);
        double base = n >= 15 ? median(Arrays.copyOf(rIv, n))
                : median(Arrays.copyOf(ivRing, Math.min(ivN, ivRing.length)));
        // 2026-11-29: the effect over BOTH intervals around the step frame. On the Pixel 10 Pro (phase at the end
        // of the exposure) it shows in the interval into the step frame, on the 7a in the one after it; looking
        // only after it, every 10 Pro step seemed ignored and q grew to 60 us (line 6.29 us)
        double applied = (iv - base) + (Double.isNaN(ivInto) ? 0 : ivInto - base);
        // 2026-11-29: half-line probes are judged on their own (mixed into the lower cluster, the 7a jitter
        // pulled q from 14.07 to 9.37 us): q is halved only if >= 6 of 8 probes landed as about half a line
        if (sentIsProbe(prevTag)) {
            double qp = qUsedNs(), a = Math.abs(applied);
            if (Math.signum(applied) == Math.signum(req) && a > 0.3 * qp && a < 0.7 * qp) {
                probeHalf[probeHalfN++ % probeHalf.length] = a;
            }
            if (++probeN >= 8) {
                if (probeHalfN >= 6) qEstNs = median(Arrays.copyOf(probeHalf, Math.min(probeHalfN, probeHalf.length)));
                probeN = 0;
                probeHalfN = 0;
            }
            return;
        }
        if (Math.abs(applied) < 0.5 * Math.abs(req) || Math.signum(applied) != Math.signum(req)) {
            qIgnored++;
        } else {
            qLanded[qLandedN++ % qLanded.length] = Math.abs(applied);
        }
        if (qIgnored + Math.min(qLandedN, qLanded.length) < 20) return;
        double qNow = qUsedNs();
        int landed = Math.min(qLandedN, qLanded.length);
        if (qIgnored > landed) {
            qEstNs = Math.min(60_000, qNow * 1.5);           // too small: most requests were rounded to 0
        } else if (landed >= 10) {
            // the LOWER cluster of the steps that landed = one line (2026-11-28: a +1-line request may land as
            // 2 lines when the period sits between two lines; the median then gave 28 instead of 14 us)
            double[] v = Arrays.copyOf(qLanded, landed);
            Arrays.sort(v);
            double c = v[(int) (0.2 * (v.length - 1))];
            double sum = 0;
            int k = 0;
            for (double x : v) {
                if (x > 0.7 * c && x < 1.3 * c) {
                    sum += x;
                    k++;
                }
            }
            if (k >= 3) qEstNs = sum / k;
        }
        qIgnored = 0;
        qLandedN = 0;
    }

    // requests sent by the PI / P + rate controller: tag -> requested extra duration (q from their effect)
    private final String[] sentTag = new String[32];
    private final double[] sentVal = new double[32];
    private int sentN;
    private int qIgnored;
    private final double[] qLanded = new double[40];
    private int qLandedN;

    private final boolean[] sentProbe = new boolean[32];
    private int probeN, probeHalfN;
    private final double[] probeHalf = new double[16];

    private void noteSent(String tag, double req, boolean probe) {
        sentTag[sentN % sentTag.length] = tag;
        sentVal[sentN % sentVal.length] = req;
        sentProbe[sentN % sentProbe.length] = probe;
        sentN++;
    }

    private boolean sentIsProbe(String tag) {
        for (int i = 0; i < sentTag.length; i++) if (tag.equals(sentTag[i])) return sentProbe[i];
        return false;
    }

    private double sentReq(String tag) {
        for (int i = 0; i < sentTag.length; i++) if (tag.equals(sentTag[i])) return sentVal[i];
        return Double.NaN;
    }

    private void onFrame2(long tMaster, String tag, Ref ref, boolean correct, SyncCamera cam) {
        boolean stepLanded = false;
        if (pendingTag != null) {
            // frames up to and including the step frame are not shifted yet; after it all frames are
            // later by pendingDelta: shift the history (frame times, filter) by it and go on (no pause)
            if (pendingTag.equals(tag)) {
                pendingTag = null;
                stepLanded = true;
            } else if (++pendingFrames > 60) {        // step frame never seen: restart cleanly
                pendingTag = null;
                count = 0;
                filtNs = Double.NaN;
                aligned = false;
                return;
            }
        }
        if (tMaster == Long.MIN_VALUE) return;
        buf[count % buf.length] = tMaster;
        count++;
        if (ref == null && !correct) ctrlGrid.add(tMaster);   // dev04: the CONTROL's own grid, robust
        if (stepLanded) {
            int n = Math.min(count, buf.length);          // all stored frames incl. the step frame itself
            for (int k = 0; k < n; k++) buf[(count - 1 - k) % buf.length] += pendingDelta;
            if (!Double.isNaN(filtNs)) filtNs += pendingDelta;
        }
        int nf = correct && !aligned ? N_FAST : N;   // fewer frames while aligning (faster start)
        if (count < nf) {
            phaseValid = false;
            return;
        }

        long[] t = new long[nf];
        for (int i = 0; i < nf; i++) t[i] = buf[(count - nf + i) % buf.length];

        // own period (median interval; robust against single-timestamp outliers and drops)
        double[] iv = new double[nf - 1];
        for (int i = 0; i < nf - 1; i++) iv[i] = t[i + 1] - t[i];
        double period = median(iv);
        double[] anchor = new double[nf];
        for (int i = 0; i < nf; i++) anchor[i] = (t[i] - t[nf - 1]) - (i - (nf - 1)) * period;
        ownT0 = t[nf - 1] + Math.round(median(anchor));
        ownPeriodNs = period;
        if (ref == null && !correct && ctrlGrid.valid) {   // dev04: CONTROL - straight-line fit over 20 s
            ownT0 = ctrlGrid.t0;
            ownPeriodNs = ctrlGrid.period;
        }
        ownValid = true;

        if (ref == null || ref.period <= 0) {
            phaseValid = false;
            return;
        }
        double raw = phaseError(t, ref);
        rawPhaseNs = raw;
        frameU = raw;
        if (Double.isNaN(filtNs)) filtNs = raw;
        else filtNs += FILTER_A * (raw - filtNs);
        phaseNs = aligned ? filtNs : raw;
        phaseValid = true;

        if (!correct) {
            aligned = false;
            segCount = 0;
            return;
        }
        segT[segCount % segT.length] = t[nf - 1];
        segP[segCount % segP.length] = phaseNs;
        segCount++;
        double slope = segmentSlope();                // drift: for the log only
        if (pendingTag != null) return;               // a step is on its way

        double target, err;
        if (piMode && aligned && piStep(cam)) return;     // PI: every frame (else: coarse below)
        if (piMode && aligned) {                           // PI: |e| > 1 ms -> classic coarse step to 0
            aligned = false;
            coarseSteps++;
            filtNs = Double.NaN;                      // ui is kept: the rate difference belongs to the pair
            err = frameE;                             // this frame (the 30-frame median may lag a jump)
            target = 0;
        } else if (!aligned) {
            // (re)aligning on the measured value, straight to 0; then the filter starts there
            if (Math.abs(raw) <= ALIGN_NS) {
                aligned = true;
                // P + rate: first guess of the rate (own period - reference period, both in master time)
                rateStartNs = ownValid ? ownPeriodNs - ref.period : Double.NaN;
                filtNs = raw;
                return;
            }
            err = raw;
            target = 0;
        } else if (Math.abs(filtNs) > COARSE_NS || Math.abs(raw - filtNs) > COARSE_NS) {
            aligned = false;                          // a big jump: coarse correction to 0
            coarseSteps++;
            filtNs = Double.NaN;
            err = raw;
            target = 0;
        } else if (filtNs > TRACK_T_NS) {
            err = filtNs;
            target = -TRACK_T_NS / 2.0;               // overshoot to the other side
        } else if (filtNs < -TRACK_T_NS) {
            err = filtNs;
            target = TRACK_T_NS / 2.0;
        } else {
            return;
        }
        // we are err late (positive) or early: shift all later frames by target - err
        long delta = Math.round(target - err);
        String stepTag = cam.requestStep(delta);
        if (stepTag == null) {
            delta += Math.round(ref.period);
            stepTag = cam.requestStep(delta);
        }
        if (stepTag != null) {
            pendingTag = stepTag;
            pendingFrames = 0;
            pendingDelta = Double.isNaN(filtNs) ? 0 : delta;
            if (Double.isNaN(filtNs)) count = 0;     // coarse: measure afresh after it
            steps++;
            lastStepNs = delta;
            frameDelta = delta;
            if (!Double.isNaN(slope)) {
                driftNsPerS = driftValid ? 0.5 * (driftNsPerS + slope) : slope;
                driftValid = true;
            }
            segCount = 0;
        }
    }

    /** Robust circular estimate of (frame time - reference grid), wrapped to (-P/2, P/2]. */
    private static double phaseError(long[] t, Ref ref) {
        double p = ref.period;
        double[] e = new double[t.length];
        double s = 0, c = 0;
        for (int i = 0; i < t.length; i++) {
            e[i] = wrap(t[i] - ref.t0, p);
            double a = 2 * Math.PI * e[i] / p;
            s += Math.sin(a);
            c += Math.cos(a);
        }
        double m = Math.atan2(s, c) / (2 * Math.PI) * p;
        for (int i = 0; i < e.length; i++) e[i] = m + wrap(e[i] - m, p);
        return wrap(median(e), p);
    }

    static double wrap(double x, double p) {
        double r = x - p * Math.floor(x / p);
        return r > p / 2 ? r - p : r;
    }

    private static double median(double[] v) {
        double[] s = v.clone();
        Arrays.sort(s);
        int n = s.length;
        return n % 2 == 1 ? s[n / 2] : 0.5 * (s[n / 2 - 1] + s[n / 2]);
    }
}
