package com.crunchy3d.synccamphone;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * V0.208 dev12 (user 2026-12-14: no per-model defaults in the app - automatic measurements on the phone, numbers in
 * the settings): THIS phone's HDR+ long-frame timing, measured by SYSTEM > "Long-frame test" (SyncCamera.LongTest),
 * kept in the "device" prefs, editable in SYSTEM.
 * <ul>
 * <li>lat: frames from the last exposure end before a request (submitted at frame phase PHASE) to its frame. The
 *     exposure END of a long frame of k periods then lies exactly on the grid, lat - 1 + k periods after that last
 *     exposure end (dev10 probes: Pixel 7a 4, Pixel 4 7, Pixel 10 Pro 4 - the same rule on all three models).</li>
 * <li>dev12g: a LENGTH TABLE (was a straight line scale x e + ovh): exposure -> real length of a long frame (normal
 *     frame duration, start to start in a block), measured at 2, 4, 8, 15, 29 periods; in between interpolated,
 *     outside along the nearest segment. (7a: the overhead grows from 0.37 ms at 134 ms to 1.8 ms at 1 s - the line
 *     missed by 0.1 ms; dev12 took the line from a wrong assumption and a tripod block failed.)</li>
 * <li>tail: the frame after a long block is stretched too (a block costs more than n k periods).</li>
 * </ul>
 * The phones compensate their latencies: each requests its long block at slot S0 + latMax - lat (latMax = the largest
 * latency of all connected phones, sent by the CONTROL), so the long frames of different models land in the same
 * slots. Long frames only when every connected phone has a VERIFIED test (dev12g: a failed test clears the values; a
 * long block whose frames are more than allowNs() off their planned length clears them too: "test needed").
 */
final class LongCal {
    final int lat;
    final boolean tail;
    final long[] e, l;                              // exposure -> length (ns), ascending

    LongCal(int lat, boolean tail, long[] e, long[] l) {
        this.lat = lat;
        this.tail = tail;
        this.e = e;
        this.l = l;
    }

    /** Length of a long frame of exposure x (ns). */
    double lengthNs(double x) {
        int n = e.length, i = 0;
        while (i < n - 2 && x > e[i + 1]) i++;
        double s = (double) (l[i + 1] - l[i]) / (e[i + 1] - e[i]);
        return l[i] + s * (x - e[i]);
    }

    /** Exposure for a long frame of exactly k periods (real period of this phone). */
    long exposureNs(int k, double periodNs) {
        double y = k * periodNs;
        int n = e.length, i = 0;
        while (i < n - 2 && y > l[i + 1]) i++;
        double s = (double) (e[i + 1] - e[i]) / (l[i + 1] - l[i]);
        return Math.round(e[i] + s * (y - l[i]));
    }

    /** Periods a long frame of exposure x takes. */
    long periods(double x, double periodNs) {
        return Math.max(1, Math.round(lengthNs(x) / periodNs));
    }

    boolean plausible() {
        if (lat < 1 || lat > 20 || e == null || l == null || e.length < 2 || e.length != l.length) return false;
        for (int i = 0; i < e.length; i++) {
            if (e[i] <= 0 || Math.abs(l[i] - e[i]) > 5_000_000L || l[i] < 0.98 * e[i] || l[i] > 1.02 * e[i]) return false;
            if (i > 0 && (e[i] <= e[i - 1] || l[i] <= l[i - 1])) return false;
        }
        return true;
    }

    /** Message field (STATUS 47): "lat/tail/e:l,e:l,..." (ns). */
    String field() {
        StringBuilder sb = new StringBuilder().append(lat).append('/').append(tail ? 1 : 0).append('/');
        for (int i = 0; i < e.length; i++) sb.append(i > 0 ? "," : "").append(e[i]).append(':').append(l[i]);
        return sb.toString();
    }

    /** The table for the SYSTEM field: "exposure:length" in ms. */
    String tableText() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < e.length; i++) {
            sb.append(i > 0 ? ", " : "").append(String.format(Locale.US, "%.3f:%.3f", e[i] / 1e6, l[i] / 1e6));
        }
        return sb.toString();
    }

    String text() {
        StringBuilder sb = new StringBuilder(String.format(Locale.US, "latency %d frames, tail %s, length - exposure",
                lat, tail ? "yes" : "no"));
        for (int i = 0; i < e.length; i++) {
            sb.append(String.format(Locale.US, " %s%.2f ms @ %.0f ms", i > 0 ? "/ " : "", (l[i] - e[i]) / 1e6, e[i] / 1e6));
        }
        return sb.toString();
    }

    /** null if missing or not plausible. */
    static LongCal parse(String s) {
        if (s == null || s.isEmpty() || "-".equals(s)) return null;
        String[] p = s.split("/");
        if (p.length < 3) return null;
        try {
            String[] q = p[2].split(",");
            long[] e = new long[q.length], l = new long[q.length];
            for (int i = 0; i < q.length; i++) {
                String[] r = q[i].split(":");
                e[i] = Long.parseLong(r[0].trim());
                l[i] = Long.parseLong(r[1].trim());
            }
            LongCal c = new LongCal(Integer.parseInt(p[0]), "1".equals(p[1]), e, l);
            return c.plausible() ? c : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The SYSTEM table text "e:l, e:l" (ms) -> arrays {e, l}, null if not readable. */
    static long[][] parseTable(String s) {
        try {
            String[] q = s.split(",");
            long[] e = new long[q.length], l = new long[q.length];
            for (int i = 0; i < q.length; i++) {
                String[] r = q[i].split(":");
                e[i] = Math.round(Double.parseDouble(r[0].trim()) * 1e6);
                l[i] = Math.round(Double.parseDouble(r[1].trim()) * 1e6);
            }
            return new long[][]{e, l};
        } catch (RuntimeException ex) {
            return null;
        }
    }

    // ------------------------------------------------------------------ this phone

    /** requests of the long block at slot S0 + latMax - lat: the press is handled at T + 1.3 - 2.4 periods (dev11
     *  logs: requested at T + 2.9 - 3.7 with S0 = 2, i.e. too late): 5 leaves 2.5 periods margin */
    static final int S0 = 5;
    /** dev12b: the request's phase after the exposure end (night #236/#237: requests came 0.25 - 0.6 periods late,
     *  the camera thread was busy at the press; the latency is the same at every phase on the 7a / 10 Pro) */
    static final double PHASE = 0.3;
    /**
     * dev12j (user 2026-12-15, test #2 failed at 0.1 ms: the 7a repeats to ~0.1 ms, the green 7a's first long frame
     * jitters up to 0.6 ms): the limit follows what matters - the error ADDS UP over a block and the frames must land
     * in the same period slot (landing tolerance 1/4 period). Allowed mean error per frame = 1/10 period over the
     * longest possible block of k-period frames (8 s tripod budget, at most PLUS_MAX - PLUS_SHORT_WITH_LONG = 11
     * long frames): 30 fps -> 0.42 ms at k 29 (8 frames), 0.31 ms at k <= 21 (11 frames).
     */
    static double allowNs(long k, double periodNs) {
        int maxN = SyncActivity.PLUS_MAX - SyncActivity.PLUS_SHORT_WITH_LONG;
        int n = (int) Math.max(1, Math.min(maxN, Math.floor(SyncActivity.LONG_BUDGET_TRIPOD_S * 1e9 / (k * periodNs))));
        return 0.1 * periodNs / n;
    }

    /** dev12j: a single long frame may be this far off (start-time jitter of the first frame) */
    static final long JITTER_NS = 1_000_000L;

    static volatile LongCal own;                    // null = no (verified) test
    static volatile String status = "not tested";   // the last test / guard message (SYSTEM)
    static volatile int latMax;                     // CAMERA: from the CONTROL's STATE (0 = unknown)
    static final Map<String, String> cams = new ConcurrentHashMap<>();   // CONTROL: camera id -> field
    private static volatile Context app;
    /** dev12g: prefs key of the table format (the dev12..dev12f line values are not used: never verified) */
    private static final String KEY = "longCalTable";

    /** Slot (periods after T) at whose frame phase PHASE this phone requests its long block. */
    static int submitSlot() {
        LongCal c = own;
        if (c == null) return S0;
        return S0 + Math.max(0, latMax - c.lat);
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences("device", Context.MODE_PRIVATE);
    }

    static void load(Context ctx) {
        app = ctx.getApplicationContext();
        SharedPreferences p = prefs(ctx);
        own = parse(p.getString(KEY, null));
        status = p.getString("longCalStatus2", "not tested (dev12g: every phone needs a new, verified test)");
    }

    static void save(LongCal c, String why) {
        own = c;
        status = why;
        Context ctx = app;
        if (ctx == null) return;
        prefs(ctx).edit().putString(KEY, c == null ? "-" : c.field()).putString("longCalStatus2", why).apply();
    }

    // ------------------------------------------------------------------ checks after every long block (item 4)

    private static int candLat = -1, candN;

    /**
     * After a long block (landing check passed): latObs = the latency the first long frame showed (whole frames,
     * request at phase 0.1 - 0.9). A different latency is taken when 2 blocks in a row show it. Returns a log line.
     */
    static synchronized String learn(int latObs) {
        LongCal c = own;
        if (c == null) return "no calibration";
        if (latObs == c.lat || latObs < 1 || latObs > 20) {
            candLat = -1;
            candN = 0;
            return "latency " + latObs + " as calibrated";
        }
        if (latObs == candLat && ++candN >= 2) {
            candLat = -1;
            candN = 0;
            String msg = "latency " + c.lat + " -> " + latObs + " (2 long blocks in a row)";
            save(new LongCal(latObs, c.tail, c.e, c.l), "learned " + msg);
            return msg;
        }
        if (latObs != candLat) {
            candLat = latObs;
            candN = 1;
        }
        return "latency " + latObs + " seen (calibrated " + c.lat + "; taken if the next block shows it too)";
    }

    static volatile String lengthNote = "";         // the last length check (info file)
    static volatile String guardAlert = "";         // dev12g: "test needed" reason for the screen ("" = none)

    /**
     * dev12g (item 4 as a GUARD, user 2026-12-15: no slow drift of wrong values): after a long block, its frames were
     * errNs (median, start to start) longer than planned; more than allowNs(k) -> the values are cleared (long frames
     * off on all phones until the test is run again).
     */
    static synchronized void checkLength(double errNs, int n, long k, double periodNs) {
        LongCal c = own;
        if (c == null || Double.isNaN(errNs)) return;
        double allow = allowNs(k, periodNs);
        String m = String.format(Locale.US, "%d long frames of %d periods %+.3f ms longer than planned", n, k, errNs / 1e6);
        if (Math.abs(errNs) <= allow) {
            lengthNote = String.format(Locale.US, "%s (ok, limit %.3f ms)", m, allow / 1e6);
            return;
        }
        lengthNote = String.format(Locale.US, "%s - MORE than %.3f ms: values cleared, Long-frame test needed", m, allow / 1e6);
        guardAlert = "Long-frame test needed: " + m;
        PhotoBurst.alert("Long frames " + m + " - values cleared: Long-frame test needed");
        save(null, "cleared " + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new java.util.Date())
                + ": " + m + " (test again)");
    }
}
