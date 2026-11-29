package com.crunchy3d.synccamphone;

import android.content.Context;

import java.io.BufferedWriter;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * DEVELOPMENT ONLY (2026-11-28, item #46): per-frame log of the phase control on a camera phone,
 * Download/SyncCamPhone/Info/frames_*.csv, semicolon separated, for the user's analysis in Matlab / Octave.
 * Starts with the first frame that has a reference grid, stops by itself after MAX_S seconds (one file per
 * app start). Remove or switch off (ENABLED = false) before a public release.
 */
final class FrameLog {
    static final boolean ENABLED = false;            // V0.108 release: off (development logs)
    static final double MAX_S = 60;                   // user 2026-11-29: tests of 60 s

    private final Context ctx;
    private final String prefix;
    private BufferedWriter w;
    private long t0 = Long.MIN_VALUE;
    private boolean done;
    private int lines;

    FrameLog(Context ctx) {
        this(ctx, "frames");
    }

    FrameLog(Context ctx, String prefix) {
        this.ctx = ctx.getApplicationContext();
        this.prefix = prefix;
    }

    /** CONTROL phone (2026-11-29): time;tag;exposure;frame duration;own grid phase (all us). */
    void control(long localNs, String tag, double expNs, double durNs, double gridNs, double skewNs, float focusD,
                 int lensState, double fixNs) {
        if (!ENABLED || done) return;
        try {
            if (w == null) {
                Downloads.Out out = Downloads.open(ctx, "Info/" + Downloads.fileName(prefix, "csv"), "text/csv");
                w = new BufferedWriter(new OutputStreamWriter(out.stream, StandardCharsets.US_ASCII), 1 << 16);
                t0 = localNs;
            }
            double t = (localNs - t0) / 1e9;
            w.write(String.format(Locale.US, "%.6f;%s;%s;%s;%s;%s;%.3f;%d;%s\n", t, tag, us(expNs), us(durNs), us(gridNs),
                    us(skewNs), focusD, lensState, us(fixNs)));
            if (++lines % 30 == 0) w.flush();
            if (t >= MAX_S) close();
        } catch (Exception e) {
            done = true;
        }
    }

    /** Camera thread, every frame. Values in ns; NaN = not available. */
    void frame(long localNs, double eNs, double uNs, double ufNs, double deltaNs, double clockOffNs, double clockErrNs,
               double uiNs, double emNs, double qNs, double owedNs, double trimNs, double slopeNs, double expNs,
               String tag, double durNs, double skewNs, float focusD, int lensState,
               double fixNs) {
        if (!ENABLED || done) return;
        try {
            if (w == null) {
                if (Double.isNaN(eNs)) return;            // wait for the reference grid
                Downloads.Out out = Downloads.open(ctx, "Info/" + Downloads.fileName(prefix, "csv"), "text/csv");
                w = new BufferedWriter(new OutputStreamWriter(out.stream, StandardCharsets.US_ASCII), 1 << 16);
                t0 = localNs;
            }
            double t = (localNs - t0) / 1e9;
            w.write(String.format(Locale.US, "%.6f;%s;%s;%s;%s;%s;%s;%s;%s;%s;%s;%s;%s;%s;%s;%s;%s;%.3f;%d;%s\n", t, us(eNs), us(uNs), us(ufNs),
                    us(deltaNs), us(clockOffNs), us(clockErrNs), us(uiNs), us(emNs), us(qNs), us(owedNs),
                    us(trimNs), us(slopeNs), us(expNs), tag, us(durNs), us(skewNs), focusD, lensState, us(fixNs)));
            if (++lines % 30 == 0) w.flush();             // the app may be closed at any moment
            if (t >= MAX_S) close();
        } catch (Exception e) {
            done = true;
        }
    }

    void close() {
        done = true;
        try {
            if (w != null) w.close();
        } catch (Exception ignored) {
        }
        w = null;
    }

    private static String us(double ns) {
        return Double.isNaN(ns) ? "NaN" : String.format(Locale.US, "%.3f", ns / 1e3);
    }
}
