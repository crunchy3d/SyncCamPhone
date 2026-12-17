package com.crunchy3d.synccamphone;

import java.util.Arrays;

/**
 * 2026-11-29 (dev04): the CONTROL phone's own frame grid, robust against displaced timestamps. The old grid
 * (median of the last 30 frames) jumped by up to 4.5 ms when the 7a #D1D4 delivered ~10 displaced timestamps
 * per second. The frames do NOT lie on one straight line for long (the period drifts after the start, the
 * residual against one line bends by 100-300 us per minute), so: a straight-line fit over the last 2 s
 * (60 frames), refitted every 0.5 s, frames further than 30 us from the median anchor left out; a fit with
 * less than half of the frames kept is not used. Replayed on today's CONTROL logs against a centred reference:
 * worst grid error 294 -> 47 us (12:05), 58 -> 10 us (09:58). Camera thread only.
 *
 * V0.203 dev05 (4 fps test 2026-12-10): the window is 2 s of TIME (60 frames at 30 fps, 8 at 4 fps; before:
 * always 60 frames = 15 s at 4 fps, the old 30 fps grid was sent for 15 s after the switch), refit every 0.5 s,
 * and reset() on a frame-time change or a jump of the frame timing (the camera then measures afresh).
 *
 * V0.203 dev06 (4 fps test 2026-12-10, dev05 logs): at 1/4 s the 7a timestamps scatter ~100 us typical, up to
 * 1.2 ms; only 15-30 % of the frames were within KEEP_NS = 30 us, so 151 of ~180 fits were rejected and the
 * old line ran on for up to 30 s, then jumped (grid error up to 3.7 ms). Now: frames are kept within
 * max(30 us, 3 x the median deviation) and long frames (> 40 ms) use a 10 s window (40 frames at 4 fps), fitted
 * from MIN_FRAMES on. Replayed on the dev05 CONTROL log: no fit rejected, grid error median 89 us, max 398 us.
 * Unchanged at 30 fps (deviation a few us -> 30 us, 2 s window).
 */
final class ControlGrid {
    static final int RING = 60, MIN_FRAMES = 8;
    static final double WINDOW_NS = 2e9, REFIT_NS = 0.5e9;
    static final double LONG_FRAME_NS = 40e6, LONG_WINDOW_NS = 10e9;   // dev06
    static final double KEEP_NS = 30_000;
    static final double JUMP_NS = 2_000_000;  // frames this far off the fitted grid ...
    static final int JUMP_FRAMES = 4;         // ... this many in a row: restart

    private final long[] ring = new long[RING];
    private int n, sinceFit, offGrid;
    long t0;
    double period;
    boolean valid;
    int held;                                 // diagnostics: fits not used
    int resets;                               // diagnostics: restarts after a timing jump / frame-time change

    void reset() {
        n = 0;
        sinceFit = 0;
        offGrid = 0;
        valid = false;
    }

    void add(long t) {
        if (valid && period > 0) {
            // off the fitted grid for JUMP_FRAMES frames IN A ROW (single displaced timestamps never are):
            // the frame time changed or the timing jumped - the old fit is wrong now
            double r = t - t0 - period * Math.rint((t - t0) / period);
            if (Math.abs(r) > Math.max(JUMP_NS, 0.01 * period)) {
                if (++offGrid >= JUMP_FRAMES) {
                    reset();
                    resets++;
                }
            } else {
                offGrid = 0;
            }
        }
        ring[n % RING] = t;
        n++;
        sinceFit++;
        if (n < MIN_FRAMES) return;
        double p = recentPeriod();
        if (p <= 0) return;
        boolean longFrames = p > LONG_FRAME_NS;
        int m = (int) Math.max(MIN_FRAMES, Math.min(RING, Math.round((longFrames ? LONG_WINDOW_NS : WINDOW_NS) / p)));
        int every = (int) Math.max(1, Math.min(15, Math.round(REFIT_NS / p)));
        if (sinceFit < every) return;
        if (n < m && !longFrames) return;
        sinceFit = 0;
        fit(Math.min(n, m));                  // dev06: long frames fit from MIN_FRAMES on (else 10 s without a grid)
    }

    /** Median of the last (up to 7) intervals. */
    private double recentPeriod() {
        int k = Math.min(n - 1, 7);
        if (k < 1) return 0;
        double[] iv = new double[k];
        for (int i = 0; i < k; i++) iv[i] = ring[(n - 1 - i) % RING] - ring[(n - 2 - i) % RING];
        return median(iv);
    }

    private void fit(int m) {
        long last = ring[(n - 1) % RING];
        double[] iv = new double[m - 1];
        for (int i = 0; i < m - 1; i++) iv[i] = ring[(n - m + i + 1) % RING] - ring[(n - m + i) % RING];
        double p0 = median(iv);
        if (p0 <= 0) return;
        double[] k = new double[m], a = new double[m];
        for (int i = 0; i < m; i++) {
            double d = ring[(n - m + i) % RING] - last;
            k[i] = Math.rint(d / p0);
            a[i] = d - k[i] * p0;
        }
        double keep = KEEP_NS;
        if (p0 > LONG_FRAME_NS) {
            // dev06, long frames: the median interval of 40 scattered frames is off by tens of us, a trend of
            // ms over the window; so the deviations are taken from a first straight line through all frames,
            // and the kept band follows the scatter (3 x the median deviation, at least 30 us; 30 fps unchanged)
            double mk = 0, md = 0;
            for (int i = 0; i < m; i++) {
                mk += k[i];
                md += ring[(n - m + i) % RING] - last;
            }
            mk /= m;
            md /= m;
            double kk = 0, kd = 0;
            for (int i = 0; i < m; i++) {
                double dk = k[i] - mk;
                kk += dk * dk;
                kd += dk * (ring[(n - m + i) % RING] - last - md);
            }
            double p1 = kk > 0 ? kd / kk : p0;
            for (int i = 0; i < m; i++) a[i] = ring[(n - m + i) % RING] - last - (md + p1 * (k[i] - mk));
            double am0 = median(a);
            double[] dev = new double[m];
            for (int i = 0; i < m; i++) dev[i] = Math.abs(a[i] - am0);
            keep = Math.max(KEEP_NS, 3 * median(dev));
        }
        double am = median(a);
        double sx = 0, sy = 0;
        int c = 0;
        for (int i = 0; i < m; i++) {
            if (Math.abs(a[i] - am) > keep) continue;
            sx += k[i];
            sy += ring[(n - m + i) % RING] - last;
            c++;
        }
        if (c < m / 2) {
            held++;
            return;
        }
        double mx = sx / c, my = sy / c, sxx = 0, sxy = 0;
        for (int i = 0; i < m; i++) {
            if (Math.abs(a[i] - am) > keep) continue;
            double dx = k[i] - mx;
            sxx += dx * dx;
            sxy += dx * (ring[(n - m + i) % RING] - last - my);
        }
        period = sxx > 0 ? sxy / sxx : p0;
        t0 = last + Math.round(my - period * mx);
        valid = true;
    }

    private static double median(double[] v) {
        double[] c = v.clone();
        Arrays.sort(c);
        return c[c.length / 2];
    }
}
