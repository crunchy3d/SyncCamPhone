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
 */
final class ControlGrid {
    static final int RING = 60, EVERY = 15;
    static final double KEEP_NS = 30_000;

    private final long[] ring = new long[RING];
    private int n, sinceFit;
    long t0;
    double period;
    boolean valid;
    int held;                                 // diagnostics: fits not used

    void add(long t) {
        ring[n % RING] = t;
        n++;
        if (++sinceFit < EVERY || n < RING) return;
        sinceFit = 0;
        fit();
    }

    private void fit() {
        int m = RING;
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
        double am = median(a);
        double sx = 0, sy = 0;
        int c = 0;
        for (int i = 0; i < m; i++) {
            if (Math.abs(a[i] - am) > KEEP_NS) continue;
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
            if (Math.abs(a[i] - am) > KEEP_NS) continue;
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
