package com.crunchy3d.synccamphone;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Estimates offset (master clock - local clock) and drift from NTP-style ping samples.
 *
 * Method: keep all samples of the last 120 s; select the 10% with the shortest round trip
 * (least queueing, so the least asymmetric delay); fit offset(t) = a + b*t by least squares;
 * drop outliers beyond 3 robust sigmas and refit. With less than 10 s of data only the
 * offset is fitted (no drift).
 */
final class ClockEstimator {

    static final class Sample {
        final long localMid;   // local time of the sample (middle of the round trip)
        final double offset;   // ns, master - local
        final double rtt;      // ns, network round trip without master processing time

        Sample(long localMid, double offset, double rtt) {
            this.localMid = localMid;
            this.offset = offset;
            this.rtt = rtt;
        }
    }

    static final class Result {
        boolean valid;
        double offsetNs;       // master - local at the time of compute()
        double offsetErrNs;    // standard error of the fitted offset
        double scatterNs;      // std of the selected samples around the fit
        double driftPpm;       // master clock rate relative to local clock
        double residualNs;     // best sample of the last second minus fit (for the graph)
        double minRttNs, medRttNs;
        int used, total;
        double windowS;
    }

    private static final long WINDOW_NS = 120_000_000_000L;
    private static final double KEEP_FRACTION = 0.10;
    private static final int MIN_FIT = 8;
    private static final double MIN_DRIFT_SPAN_S = 10;
    private static final double SLOPE_PRIOR = 10_000;     // ns/s = 10 ppm (ridge prior of the drift)
    private static final double SLOPE_MAX = 20_000;       // ns/s = 20 ppm (window shorter than SLOPE_OPEN_S)
    // dev10 (2026-11-29): Beam Pro vs Pixel 4 drift -32 ppm; the 20 ppm limit made the fit wrong by 12 us per second
    // (prior dropped after 2 min, sync lost). With 30 s of pings the slope is known to < 1 ppm: then up to 100 ppm
    // (two crystals of +-50 ppm). Pixel pairs (< 5 ppm) never reach the limit.
    private static final double SLOPE_MAX_OPEN = 100_000; // ns/s = 100 ppm
    private static final double SLOPE_OPEN_S = 30;
    private static final double SLOPE_FADE_S = 40;
    // EVEN SELECTION (2026-11-22): the fastest 10 % PER 10 s SLICE instead of the fastest 10 % of the
    // whole window. At the start the app pings faster and a hotspot may be quickest in the first
    // seconds: all chosen samples came from there, and extrapolating them with a ~5 ppm drift made
    // the error grow 20 -> 305 us for 2 min, until they left the window (SYNC yellow / red).
    private static final long SLICE_NS = 10_000_000_000L;
    static boolean evenSelection = true;       // false: the old selection (bench comparison)

    // V0.110 dev03 (#47 + #11, user 2026-12-05): the drift measured in earlier sessions with this CONTROL, kept for
    // good (no age limit, also after a restart: the drift is the clocks' speed difference, not their distance).
    // The fit starts from it (+-0.3 ppm, from the first second) instead of 0 +- 10 ppm faded in over 10-50 s;
    // the fresh pings outweigh it as the window grows. NaN = none saved (first pairing).
    // replay of real logs (10 Pro, 7a): 0.1 ppm let a saved drift 0.3 ppm off hold the fit 20-25 us wrong after
    // 2 min; 0.3 ppm: real error <= ~16 us from 8 s on (V0.109 first run: 60-143 us at 3-45 s), honest claimed error
    static final double SAVED_DRIFT_SIGMA = 300;          // ns/s = 0.3 ppm
    volatile double savedDrift = Double.NaN;              // ns/s

    private final ArrayDeque<Sample> samples = new ArrayDeque<>();

    // V0.110 dev04 (user 2026-12-05): the drift that is SAVED comes from the last 10 min of this session (one 120 s
    // fit on the 10 Pro's noisy Wi-Fi: +-1-2 ppm; 10 min: ~+-0.1 ppm). Not across sessions (other temperatures);
    // 10 min rather than 30 so that it follows a warm-up / cool-down. Only for saving: the running fit keeps 120 s.
    private static final long LONG_NS = 600_000_000_000L;
    private static final double LONG_MIN_S = 60;
    private final ArrayDeque<Sample> longSamples = new ArrayDeque<>();

    /** t1 = local send, t2 = master receive, t3 = master send, t4 = local receive (all ns). */
    synchronized void add(long t1, long t2, long t3, long t4) {
        double rtt = (double) (t4 - t1) - (t3 - t2);
        if (rtt < 0) return;
        double offset = ((double) (t2 - t1) + (double) (t3 - t4)) / 2.0;
        long mid = t1 + (t4 - t1) / 2;
        Sample s = new Sample(mid, offset, rtt);
        samples.addLast(s);
        while (!samples.isEmpty() && samples.peekFirst().localMid < mid - WINDOW_NS) samples.pollFirst();
        longSamples.addLast(s);
        while (!longSamples.isEmpty() && longSamples.peekFirst().localMid < mid - LONG_NS) longSamples.pollFirst();
    }

    synchronized void reset() {
        samples.clear();
        longSamples.clear();
        resets++;
    }

    /** dev06: counts the resets (a new connection = a new drift piece in CameraNode.saveDrift). */
    volatile int resets;

    /** dev06: the time span (s) of the 10-min window's data. */
    synchronized double longSpanS() {
        return longSamples.size() < 2 ? 0 : (longSamples.peekLast().localMid - longSamples.peekFirst().localMid) / 1e9;
    }

    /**
     * dev04: drift (ns/s) over the last 10 min of this session (at least 60 s, else NaN): per 10 s slice its
     * fastest 10 % (not slower than the median), straight-line fit, 3-sigma (MAD) outliers removed, refit.
     */
    synchronized double longDrift() {
        if (longSamples.size() < MIN_FIT) return Double.NaN;
        double spanS = (longSamples.peekLast().localMid - longSamples.peekFirst().localMid) / 1e9;
        if (spanS < LONG_MIN_S) return Double.NaN;
        double[] rtts = new double[longSamples.size()];
        int i = 0;
        for (Sample s : longSamples) rtts[i++] = s.rtt;
        Arrays.sort(rtts);
        double cap = rtts[rtts.length / 2];
        long t0 = longSamples.peekFirst().localMid;
        java.util.TreeMap<Long, List<Sample>> slices = new java.util.TreeMap<>();
        for (Sample s : longSamples) slices.computeIfAbsent((s.localMid - t0) / SLICE_NS, x -> new ArrayList<>()).add(s);
        List<Sample> sel = new ArrayList<>();
        for (List<Sample> sl : slices.values()) {
            sl.sort((p, q) -> Double.compare(p.rtt, q.rtt));
            int kb = Math.max(1, (int) Math.ceil(sl.size() * KEEP_FRACTION));
            for (int j = 0; j < kb && j < sl.size(); j++) if (sl.get(j).rtt <= cap) sel.add(sl.get(j));
        }
        if (sel.size() < MIN_FIT) return Double.NaN;
        double[] ab = line(sel, t0);
        if (ab == null) return Double.NaN;
        double[] dev = new double[sel.size()];
        for (int j = 0; j < dev.length; j++) {
            Sample s = sel.get(j);
            dev[j] = Math.abs(s.offset - (ab[0] + ab[1] * (s.localMid - t0) / 1e9));
        }
        double[] sorted = dev.clone();
        Arrays.sort(sorted);
        double cut = Math.max(20_000, 3 * 1.4826 * sorted[sorted.length / 2]);
        List<Sample> kept = new ArrayList<>();
        for (int j = 0; j < dev.length; j++) if (dev[j] <= cut) kept.add(sel.get(j));
        if (kept.size() >= MIN_FIT && kept.size() < sel.size()) {
            double[] ab2 = line(kept, t0);
            if (ab2 != null) ab = ab2;
        }
        return ab[1];
    }

    /** Plain least-squares line offset = a + b * (t - t0) / 1e9; null if the times do not spread. */
    private static double[] line(List<Sample> pts, long t0) {
        int n = pts.size();
        double mx = 0, my = 0;
        for (Sample s : pts) {
            mx += (s.localMid - t0) / 1e9;
            my += s.offset;
        }
        mx /= n;
        my /= n;
        double sxx = 0, sxy = 0;
        for (Sample s : pts) {
            double dx = (s.localMid - t0) / 1e9 - mx;
            sxx += dx * dx;
            sxy += dx * (s.offset - my);
        }
        if (sxx <= 0) return null;
        double b = sxy / sxx;
        return new double[]{my - b * mx, b};
    }

    /**
     * Fit result: a = offset at x = 0, b = slope (ns/s), sigma, se = standard error of a. The slope is shrunk
     * towards priorB with the weight of a prior of +-priorSigma (ridge).
     */
    private static double[] fit(List<Sample> pts, long now, double slopeW, double priorB, double priorSigma) {
        boolean withSlope = slopeW > 0;
        int n = pts.size();
        double mx = 0, my = 0;
        for (Sample s : pts) {
            mx += (s.localMid - now) / 1e9;
            my += s.offset;
        }
        mx /= n;
        my /= n;
        double sxx = 0, sxy = 0;
        for (Sample s : pts) {
            double dx = (s.localMid - now) / 1e9 - mx;
            sxx += dx * dx;
            sxy += dx * (s.offset - my);
        }
        double b = 0, kRidge = 0;
        if (withSlope) {
            // 2026-11-29: the first slope (10 s of pings) was badly wrong and switched on in one step. Shrink it
            // towards the prior (0 +- 10 ppm; dev03: the saved drift +- 0.1 ppm) by its own uncertainty (ridge),
            // so it grows in smoothly as the window lengthens; and never beyond +-20 ppm (crystals).
            double bOls = sxx > 0 ? sxy / sxx : priorB;
            double ss0 = 0;
            for (Sample s : pts) {
                double e = s.offset - (my + bOls * ((s.localMid - now) / 1e9 - mx));
                ss0 += e * e;
            }
            double s2 = ss0 / Math.max(1, n - 2);
            kRidge = s2 / (priorSigma * priorSigma);
            if (sxx + kRidge > 0) b = (sxy + priorB * kRidge) / (sxx + kRidge);
            long tMin = Long.MAX_VALUE, tMax = Long.MIN_VALUE;
            for (Sample s : pts) {
                tMin = Math.min(tMin, s.localMid);
                tMax = Math.max(tMax, s.localMid);
            }
            double spanS = (tMax - tMin) / 1e9;
            double lim = spanS >= SLOPE_OPEN_S ? SLOPE_MAX_OPEN : SLOPE_MAX;     // dev10
            lim = Math.max(lim, Math.abs(priorB));                                // dev03: a saved drift is allowed
            b = Math.max(-lim, Math.min(lim, b)) * slopeW;
        }
        double a = my - b * mx;
        double ss = 0;
        for (Sample s : pts) {
            double e = s.offset - (a + b * (s.localMid - now) / 1e9);
            ss += e * e;
        }
        int dof = Math.max(1, n - (withSlope ? 2 : 1));
        double sigma = Math.sqrt(ss / dof);
        // dev03: the slope's variance includes the prior (sxx + kRidge): a known drift makes the young offset
        // precise (before: 1/sxx, the slope from the pings alone)
        // (without a saved drift as before: the slope's own variance 1/sxx)
        double kSe = priorSigma < SLOPE_PRIOR ? kRidge : 0;
        double se = withSlope && sxx + kSe > 0 ? sigma * Math.sqrt(1.0 / n + mx * mx / (sxx + kSe))
                : sigma / Math.sqrt(n);
        return new double[]{a, b, sigma, se};
    }

    synchronized Result compute(long now) {
        Result r = new Result();
        int n = samples.size();
        r.total = n;
        if (n == 0) return r;

        double[] rtts = new double[n];
        int i = 0;
        Sample best = null;
        for (Sample s : samples) {
            rtts[i++] = s.rtt;
            if (best == null || s.rtt < best.rtt) best = s;
        }
        Arrays.sort(rtts);
        r.minRttNs = rtts[0];
        r.medRttNs = rtts[n / 2];
        r.windowS = (samples.peekLast().localMid - samples.peekFirst().localMid) / 1e9;

        int k = Math.max(Math.min(n, MIN_FIT), (int) Math.ceil(n * KEEP_FRACTION));
        double limit = rtts[k - 1];
        List<Sample> sel = new ArrayList<>();
        if (evenSelection) {
            // per slice its fastest 10 % (at least one), but nothing slower than the window's median
            double cap = rtts[n / 2];
            long t0 = samples.peekFirst().localMid;
            java.util.TreeMap<Long, List<Sample>> slices = new java.util.TreeMap<>();
            for (Sample s : samples) slices.computeIfAbsent((s.localMid - t0) / SLICE_NS, x -> new ArrayList<>()).add(s);
            for (List<Sample> sl : slices.values()) {
                sl.sort((p, q) -> Double.compare(p.rtt, q.rtt));
                int kb = Math.max(1, (int) Math.ceil(sl.size() * KEEP_FRACTION));
                for (int j = 0; j < kb && j < sl.size(); j++) if (sl.get(j).rtt <= cap) sel.add(sl.get(j));
            }
        }
        if (sel.size() < MIN_FIT) {
            sel.clear();
            for (Sample s : samples) if (s.rtt <= limit) sel.add(s);
        }

        r.valid = true;
        if (sel.size() < MIN_FIT) {
            r.offsetNs = best.offset;
            r.offsetErrNs = best.rtt / 2;
            r.scatterNs = best.rtt / 2;
            r.used = 1;
            return r;
        }

        // 2026-11-29: the slope is faded in between 10 s and 50 s of window (was: switched on at 10 s)
        // dev03: with a saved drift the slope is used from the start (it begins at the saved value)
        double sd = savedDrift;
        boolean known = !Double.isNaN(sd);
        double withSlope = known ? 1 : Math.max(0, Math.min(1, (r.windowS - MIN_DRIFT_SPAN_S) / SLOPE_FADE_S));
        double pB = known ? sd : 0, pS = known ? SAVED_DRIFT_SIGMA : SLOPE_PRIOR;
        double[] f = fit(sel, now, withSlope, pB, pS);

        // robust outlier rejection (3 sigma via median absolute deviation), then refit
        double[] res = new double[sel.size()];
        for (int j = 0; j < res.length; j++) {
            Sample s = sel.get(j);
            res[j] = s.offset - (f[0] + f[1] * (s.localMid - now) / 1e9);
        }
        double[] sorted = res.clone();
        Arrays.sort(sorted);
        double med = sorted[sorted.length / 2];
        double[] dev = new double[res.length];
        for (int j = 0; j < res.length; j++) dev[j] = Math.abs(res[j] - med);
        Arrays.sort(dev);
        double cut = Math.max(20_000, 3 * 1.4826 * dev[dev.length / 2]);
        List<Sample> kept = new ArrayList<>();
        for (int j = 0; j < res.length; j++) if (Math.abs(res[j] - med) <= cut) kept.add(sel.get(j));
        if (kept.size() >= MIN_FIT && kept.size() < sel.size()) {
            sel = kept;
            f = fit(sel, now, withSlope, pB, pS);
        }

        r.offsetNs = f[0];
        r.driftPpm = f[1] / 1e3;
        r.scatterNs = f[2];
        r.offsetErrNs = f[3];
        r.used = sel.size();

        // graph value: the shortest-RTT sample of the last second against the fit
        Sample recent = null;
        for (Sample s : samples) {
            if (s.localMid >= now - 1_000_000_000L && (recent == null || s.rtt < recent.rtt)) recent = s;
        }
        if (recent != null) {
            r.residualNs = recent.offset - (f[0] + f[1] * (recent.localMid - now) / 1e9);
        }
        return r;
    }
}
