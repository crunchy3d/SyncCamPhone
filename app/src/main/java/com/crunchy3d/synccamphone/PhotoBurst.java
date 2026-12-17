package com.crunchy3d.synccamphone;

import android.content.Context;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.DngCreator;
import android.media.Image;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * HDR burst with zero shutter lag (photo thread only, except the result map).
 *
 * The RAW stream runs all the time in burst mode; the last RING frames are kept open (ring). A
 * burst for master time T takes the frames whose master time lies in [T - BEFORE*P, T + AFTER*P]:
 * BEFORE of them come from the ring (taken before the shutter was touched), the rest arrive live.
 * All phones use the same master-time window, so frame k matches frame k on every phone.
 * HDR modes (the master's AE plan, the same on every phone): MODE_SINGLE = one frame (the one at
 * T), MODE_TWO = that frame + one longer frame, MODE_AUTO = that frame + the planned longer
 * frames (0..4: exposure first, then ISO). The frames before / after T are not merged (motion). The longer frames are requested at the
 * press, REPEAT times each; for plan entry j each phone keeps the matching frame (recognised by
 * exposure and ISO in its capture result) whose exposure ends nearest to slot T + (EXTRA_SLOT +
 * REPEAT * j) periods (the frame grid is the end of the exposure), so all phones use the same moments. The reference (moving parts, sync) is always the frame at T.
 * Saved: burst_NNNN_<phone>_k.dng (k = 0..7) + burst_NNNN_<phone>.txt (timing, WB gains, colour
 * matrix, black / white level) for tools/merge_burst.py.
 */
final class PhotoBurst {
    static final int FRAMES = 8, BEFORE = 3;
    static final int RING = 8;                // frames kept while waiting (~0.27 s at 29.8 fps)
    // plan entry j is requested REPEAT times in a row; each phone keeps the frame whose exposure ENDS
    // in slot T + (EXTRA_SLOT + REPEAT * j) periods. Requests landed 5..7 frames after the press
    // (measured, varies per burst): with 4 repeats slot 8 is covered for delays of 5..8 frames.
    static final int EXTRA_SLOT = 9, REPEAT = 4;
    static final double SUBMIT_AT = 3.5;      // the longer frames are requested at T + 3.5 periods (master time)
    static final int MODE_SINGLE = 0, MODE_TWO = 1, MODE_AUTO = 2, MODE_ASTRO = 3, MODE_PLUS = 4;
    // MODE_ASTRO: tripod series of long frames (+ short highlight frames), AstroCapture
    // MODE_PLUS (#63 phase 1, 2026-12-09): HDR+ like Google - only equal frames of the stream around T
    // (the plan = N - 1 entries with the reference's exposure + ISO -> neighbour slots, no requests)
    static final String[] MODES = {"1 frame", "2-frame HDR", "Auto HDR", "Astro", "HDR+"};

    /** Capture results of recent frames by sensor timestamp (camera thread writes). */
    static final class Results {
        private final Map<Long, CaptureResult> map = new LinkedHashMap<Long, CaptureResult>() {
            @Override protected boolean removeEldestEntry(Map.Entry<Long, CaptureResult> e) {
                return size() > 150;          // ~5 s

            }
        };

        synchronized void put(long ts, CaptureResult r) {
            map.put(ts, r);
        }

        synchronized CaptureResult get(long ts) {
            return map.get(ts);
        }
    }

    /** Ring of the newest RAW images (photo thread). */
    static final class Ring {
        final ArrayDeque<Image> q = new ArrayDeque<>();

        void add(Image img) {
            q.addLast(img);
            while (q.size() > RING) q.pollFirst().close();
        }

        void clear() {
            for (Image i : q) i.close();
            q.clear();
        }
    }

    final int seq;
    final long targetMaster, periodNs;
    final LedCapture.Clock clock;
    private final Context ctx;
    private final String name, info;
    private final String levelNote = Leveller.I.note();   // V0.206 dev01: this phone's level at the shot
    private final CameraCharacteristics chars;
    private final Results results;
    private final int rotation, aspect;
    final int mode;
    final long[] planExp;                     // longer frames: exposure (ns) and ISO per plan entry
    final int[] planIso;
    final boolean natural;                    // longer frames near the frame time: no motion rejection
    /**
     * A burst frame: the camera's image, or (plan frames, as soon as they are kept) a copy in direct
     * memory with the camera buffer released - the RAW reader has only ~13 buffers, a night burst keeps
     * up to 18 frames (averaging frames, 2026-11-17).
     */
    static final class Frm {
        Image img;
        java.nio.ByteBuffer copy;
        final long ts;
        final int w, h;

        Frm(Image i) {
            img = i;
            ts = i.getTimestamp();
            w = i.getWidth();
            h = i.getHeight();
        }

        /** dev12g: a kept copy (rows packed) - the reference frame alone when the merged photo came out black. */
        Frm(java.nio.ByteBuffer c, long ts, int w, int h) {
            img = null;
            copy = c.duplicate();
            this.ts = ts;
            this.w = w;
            this.h = h;
        }

        long getTimestamp() {
            return ts;
        }

        int getWidth() {
            return w;
        }

        int getHeight() {
            return h;
        }

        /**
         * Copies the RAW data (rows packed, 2 bytes per pixel) into a region of a memory-mapped cache
         * file and releases the camera buffer. (Not allocateDirect: on Android that counts against the
         * 512 MB Java heap - 15 frames ran out of memory, 2026-11-17; mapped file pages do not.)
         */
        void detach(FrameStore store) {
            if (img == null || copy != null) return;
            Image.Plane p = img.getPlanes()[0];
            java.nio.ByteBuffer src = p.getBuffer();
            int rs = p.getRowStride();
            copy = store.region((long) w * h * 2);
            if (copy == null) return;                    // no store: keep the camera image
            for (int y = 0; y < h; y++) {
                src.limit(y * rs + w * 2);
                src.position(y * rs);
                copy.put(src);
            }
            copy.rewind();
            img.close();
            img = null;
        }

        void close() {
            if (img != null) img.close();
            img = null;
            copy = null;
        }
    }

    /** Memory-mapped cache file for the copied frames of one burst (deleted at the end). */
    static final class FrameStore {
        private final java.io.File file;
        private java.io.RandomAccessFile raf;
        private long next;

        FrameStore(java.io.File f) {
            file = f;
        }

        synchronized java.nio.ByteBuffer region(long size) {
            try {
                if (raf == null) raf = new java.io.RandomAccessFile(file, "rw");
                java.nio.MappedByteBuffer mb = raf.getChannel().map(java.nio.channels.FileChannel.MapMode.READ_WRITE, next, size);
                next += size;
                mb.order(java.nio.ByteOrder.LITTLE_ENDIAN);
                return mb;
            } catch (Exception e) {
                return null;
            }
        }

        synchronized void delete() {
            try {
                if (raf != null) raf.close();
            } catch (Exception ignored) {
            }
            raf = null;
            file.delete();
        }
    }

    private final FrameStore store;
    private final Frm[] extra;                // best frame per plan entry
    private final long[] extraMaster;
    private final long[] tslot;               // target slot per plan entry (runs of identical frames: consecutive)
    private final List<Frm> pending = new ArrayList<>();   // result not known yet
    private final List<Frm> frames = new ArrayList<>();
    private final List<Long> masters = new ArrayList<>();
    final long startedMs = android.os.SystemClock.elapsedRealtime();
    volatile boolean finished;

    PhotoBurst(Context ctx, String name, String info, int seq, long targetMaster, long periodNs,
               LedCapture.Clock clock, CameraCharacteristics chars, Results results, int rotation, int aspect,
               int mode, long[] planExp, int[] planIso, boolean natural) {
        this.mode = mode;
        this.planExp = planExp;
        this.planIso = planIso;
        this.natural = natural;
        extra = new Frm[planExp.length];
        fin = new boolean[planExp.length];
        store = new FrameStore(new java.io.File(ctx.getCacheDir(), "burst_frames.raw"));
        extraMaster = new long[planExp.length];
        tslot = new long[planExp.length];
        long s = EXTRA_SLOT;
        for (int j = 0; j < planExp.length; j++) {
            boolean same = j > 0 && planExp[j] == planExp[j - 1] && planIso[j] == planIso[j - 1];
            if (j > 0) s += same ? 1 : REPEAT;
            tslot[j] = s;
        }
        this.ctx = ctx.getApplicationContext();
        GpuRobust.cacheDir = new java.io.File(this.ctx.getCacheDir(), "gpu");
        this.name = name;
        this.info = info;
        this.seq = seq;
        this.targetMaster = targetMaster;
        this.periodNs = periodNs;
        this.clock = clock;
        this.chars = chars;
        this.results = results;
        this.rotation = rotation;
        this.aspect = aspect;
    }

    /**
     * Only the frame at T (the user, 2026-11-15: the fast frames before / after the press doubled
     * text with slight motion - not used in any mode any more).
     */
    private int shortMax() {
        return 1;
    }

    private long lo() {
        return targetMaster - periodNs / 2;
    }

    private long hi() {
        return targetMaster + periodNs / 2;
    }

    private long end() {
        if (planExp.length == 0) return hi();
        long mx = Long.MIN_VALUE;
        for (long t : tslot) mx = Math.max(mx, t);
        return targetMaster + Math.round((mx + REPEAT + 0.5 + (mode == MODE_PLUS ? PLUS_LONG_SLACK : 0)) * periodNs);
    }

    /** Earliest frame kept: the ring frames before T when averaging frames come from the stream. */
    private long first() {
        return anyRefLike ? lo() - NEAR_BEFORE * periodNs : lo();
    }

    long shortExpNs;                          // exposure of the base frames (slot of a frame = its exposure end)
    int shortIso;                             // ISO of the base frames

    // ITEM 34 (V0.106): averaging (Night / noise) frames with the reference's own exposure + ISO are NOT
    // requested after the press any more (they landed 9+ frames = 0.3 s later: moving faces smeared):
    // the running RAW stream already has them -> the NEIGHBOURS of the reference, from the ring
    // (before the press) and live: slots -1, +1, -2, +2, -3, +3, +4, +5 ...
    static final int NEAR_BEFORE = 3;         // the ring (8 frames) holds at least these before T
    private boolean anyRefLike;

    /** Plan entry j has the reference's settings (comes from the stream). */
    private boolean refLikeEntry(int j) {
        return shortExpNs > 0 && shortIso > 0 && Math.abs(planExp[j] - shortExpNs) <= shortExpNs * 0.15
                && Math.abs(planIso[j] - shortIso) <= shortIso * 0.2;
    }

    /** Called once shortExpNs / shortIso are known: neighbour slots for the reference-like entries. */
    private void planNeighbours() {
        MergeCore.nightLook = outFormat >= 0;      // JPEG / RAW Night: strict motion test, gentle look
        MergeCore.plusMode = mode == MODE_PLUS;    // HDR+: strict motion test, no regions / blobs
        int n = 0;
        for (int j = 0; j < planExp.length; j++) {
            if (!refLikeEntry(j)) continue;
            anyRefLike = true;
            tslot[j] = neighbourSlot(n++);
        }
        if (mode == MODE_PLUS) {
            // V0.207 dev06 (L1): the long block, requested once each at T + 2.5 periods: on the 7a the first lands
            // 4 frames after the last exposure end before the request (slot 2) -> ends at slot 5 + k, then + k each
            // dev12: requested at slot longSubmitSlot (phase 0.5) -> the first ends lat - 1 + k periods after it (this
            // phone's Long-frame test; S0 + latMax - 1 + k on every phone)
            LongCal lc = LongCal.own;
            long s = lc != null ? longSubmitSlot + lc.lat - 1 : PLUS_LONG_FIRST;
            for (int j = 0; j < planExp.length; j++) {
                if (refLikeEntry(j)) continue;
                s += lc != null ? lc.periods(planExp[j], periodNs) : Math.max(1, Math.round(planExp[j] / (double) periodNs));
                tslot[j] = s;
            }
        }
    }

    private String tp(long local) {
        if (local == 0) return "-";
        long m = clock.toMaster(local);
        return m == Long.MIN_VALUE ? "?" : String.format(Locale.US, "%+.2f", (m - targetMaster) / (double) periodNs);
    }

    static final long PLUS_LONG_FIRST = 5;
    int longSubmitSlot = LongCal.S0;          // dev12: slot whose phase 0.5 the long block was requested at (SyncCamera)
    static final long PLUS_LONG_SLACK = 8;    // dev01b: a long block up to 8 periods late is still taken

    private long plusSlack(int j) {
        return mode == MODE_PLUS && !refLikeEntry(j) ? PLUS_LONG_SLACK : 0;
    }    // dev06: slot before the first long frame (submit 2.5 + latency 4 - 1)
    volatile long[] longSubmitRef;            // dev02b: [0] = when the long block was requested (local clock), 0 = not
    volatile long pressLocalNs, burstLocalNs; // dev02b: press handled on this phone / photo queue started (local)

    /** n-th neighbour of slot 0: -1, +1, -2, +2, ... down to -NEAR_BEFORE, then only later frames. */
    static long neighbourSlot(int n) {
        if (n < 2 * NEAR_BEFORE) return n % 2 == 0 ? -(n / 2 + 1) : n / 2 + 1;
        return n - NEAR_BEFORE + 1;
    }

    /**
     * #62 B (2026-12-09): may the moving parts of a frame be mixed in (Movement "natural blur": no
     * motion test)? Only when the frames from the reference up to this one are CONSECUTIVE frames of
     * (nearly) the full frame time, the reference included - together one continuous exposure, like a
     * longer shutter (so Slowest shutter must be the longest). Not clipped: the clip map still applies.
     * A gap (the longer frames come ~0.3 s after the reference) gave doubled faces (#227). Everything
     * else: moving parts from the reference only. Night keeps its old rule (to be discussed).
     * slot: frames after the reference; slotExp: slot -> exposure (ns) of the frames merged so far.
     */
    static boolean naturalOk(boolean natural, boolean night, float ratio, long slot, Long expK,
                             Map<Long, Long> slotExp, long periodNs) {
        if (!natural || expK == null) return false;
        double full = 0.9 * periodNs;
        if (night) return ratio > 1.2f && expK >= full;
        if (expK < full || slot == 0) return false;
        long step = slot > 0 ? 1 : -1;
        for (long s = 0; s != slot; s += step) {
            Long e = slotExp.get(s);
            if (e == null || e < full) return false;
        }
        return true;
    }

    /**
     * #62 regions: the timing of merge frame k for the choice of the moving areas' frame - exposure,
     * timestamp, slot (periods after T by the exposure end) and the middle / half width of the planned
     * slots of its settings (the same on every phone: equal frames -> the same moment on both).
     */
    private void moveInfo(MergeCore core, int n, int k, long tsLocal, Long e, Integer iso) {
        if (core.moveExpNs == null || core.moveExpNs.length != n) {
            core.moveExpNs = new long[n];
            core.moveTsNs = new long[n];
            core.moveSlot = new double[n];
            core.movePref = new double[n];
            core.moveHalf = new double[n];
            java.util.Arrays.fill(core.movePref, Double.NaN);
            core.movePeriodNs = periodNs;
            core.moveNatural = natural && outFormat < 0;
        }
        if (k < 0 || k >= n || e == null) return;
        core.moveExpNs[k] = e;
        core.moveTsNs[k] = tsLocal;
        long tm = clock.toMaster(tsLocal);
        core.moveSlot[k] = tm == Long.MIN_VALUE ? Double.NaN : (tm + e - shortExpNs - targetMaster) / (double) periodNs;
        double lo = Double.MAX_VALUE, hi = -Double.MAX_VALUE;
        for (int j = 0; j < planExp.length && iso != null; j++) {
            if (Math.abs(e - planExp[j]) <= planExp[j] * 0.15 && Math.abs(iso - planIso[j]) <= planIso[j] * 0.2) {
                lo = Math.min(lo, tslot[j]);
                hi = Math.max(hi, tslot[j]);
            }
        }
        if (hi >= lo && Math.abs(core.moveSlot[k]) > 0.5) {
            core.movePref[k] = (lo + hi) / 2;
            core.moveHalf[k] = (hi - lo) / 2;
        }
    }

    /** Frame slot of a sensor timestamp relative to the reference's. */
    private long slotFrom(long ts, long refTs) {
        return Math.round((ts - refTs) / (double) periodNs);
    }

    /** The requests needed: only entries that differ from the stream (reference) settings. */
    static boolean sameAsStream(long pe, int pi, long shortExp, int shortIso) {
        return Math.abs(pe - shortExp) <= shortExp * 0.15 && Math.abs(pi - shortIso) <= shortIso * 0.2;
    }

    /** Frame slot (periods after T) of a frame of plan entry j: by the END of its exposure. */
    private long slotOf(long tm, int j) {
        return Math.round((tm + planExp[j] - shortExpNs - targetMaster) / (double) periodNs);
    }

    private long targetSlot(int j) {
        return tslot[j];
    }

    /** Requests for the plan entries: a run of identical frames (averaging) as one block of run + REPEAT - 1. */
    static int[][] requestRuns(long[] pe, int[] pi) {
        List<int[]> runs = new ArrayList<>();
        int j = 0;
        while (j < pe.length) {
            int k = j;
            while (k + 1 < pe.length && pe[k + 1] == pe[j] && pi[k + 1] == pi[j]) k++;
            runs.add(new int[]{j, k - j + 1 + REPEAT - 1});        // {first entry, number of requests}
            j = k + 1;
        }
        return runs.toArray(new int[0][]);
    }

    /** Plan entry this frame belongs to by its exposure + ISO: -1 none, -2 result not there yet. */
    private int planOf(long tsLocal) {
        if (planExp.length == 0) return -1;
        CaptureResult r = results.get(tsLocal);
        if (r == null) return -2;
        Long e = r.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        Integer s = r.get(CaptureResult.SENSOR_SENSITIVITY);
        if (e == null || s == null) return -1;
        for (int j = 0; j < planExp.length; j++) {
            if (Math.abs(e - planExp[j]) <= planExp[j] * 0.15 && Math.abs(s - planIso[j]) <= planIso[j] * 0.2) return j;
        }
        return -1;
    }

    /** Takes the matching frames from the ring (the rest of the ring is closed). */
    void takeFromRing(Ring ring) {
        planNeighbours();
        while (!ring.q.isEmpty()) offer(ring.q.pollFirst());
    }

    private int shortsKept() {
        return frames.size();
    }

    // ---- MERGE DURING THE CAPTURE (item 21, 2026-11-18): with the GPU on, the merge starts when the
    // reference frame (at T) is there and takes each plan frame as soon as it is FINAL - no better-timed
    // candidate can come any more (a merged frame is never replaced). The burst ends as before; finish()
    // only waits for the merge. The frames stay open until the end (the single DNGs are written from
    // them as before); any problem: the normal merge after the capture.
    volatile boolean keepFrames;
    private Stream stream;
    private final boolean[] fin;              // plan entry handed to the merge

    private boolean streamWanted() {
        return planExp.length > 0 && MergeCore.gpuMode == 1 && !Boolean.getBoolean("noStream");
    }

    private static double lightOf(CaptureResult r) {
        Long e = r.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        Integer s = r.get(CaptureResult.SENSOR_SENSITIVITY);
        return (e == null ? 1 : e) * (double) (s == null ? 100 : s);
    }

    /** Plan entry j can not get a better-timed frame any more (frames arrive in time order). */
    private boolean entryFinal(int j) {
        // V0.210 dev12 (#68j): an HDR+ long-block entry takes the frames in arrival order and is never replaced
        // (offerExtra): final as soon as it has its frame (was: held back like a best-timed entry - up to the end)
        if (mode == MODE_PLUS && !refLikeEntry(j) && extra[j] != null) return true;
        if (!pending.isEmpty() || lastSeenMaster == Long.MIN_VALUE) return false;
        long s = slotOf(lastSeenMaster, j);
        if (extra[j] == null) return s >= tslot[j] + REPEAT + 1 + plusSlack(j);      // none came: missing
        long bs = slotOf(extraMaster[j], j);
        // at / after the target: later frames are farther; before it: once a frame as far after it
        // has come
        return bs >= tslot[j] || s >= 2 * tslot[j] - bs;
    }

    private void streamCheck() {
        if (stream == null) return;
        for (int j = 0; j < planExp.length; j++) {
            if (fin[j] || !entryFinal(j)) continue;
            fin[j] = true;
            Frm f = extra[j];
            stream.deliver(j + 1, f, f == null ? null : results.get(f.getTimestamp()));
        }
    }

    private void streamFinishAll() {
        if (stream == null) return;
        for (int j = 0; j < planExp.length; j++) {
            if (fin[j]) continue;
            fin[j] = true;
            Frm f = extra[j];
            stream.deliver(j + 1, f, f == null ? null : results.get(f.getTimestamp()));
        }
    }

    /**
     * dev11 (#B2 item 3): this phone's long frames (start, periods after T, master time) -> LongCheck; the same lists
     * of the other phone(s) are compared: count and every frame within 0.25 period, else the long block is removed
     * here (droppedLong: closed after the merge during the capture). Returns the info line, null = no long block.
     */
    private String landingCheck(List<Frm> droppedLong) {
        if (mode != MODE_PLUS) return null;
        List<double[]> st = new ArrayList<>();       // {start, entry}
        int n = 0;
        for (int j = 0; j < planExp.length; j++) {
            if (refLikeEntry(j)) continue;
            n++;
            if (extra[j] != null) st.add(new double[]{(extraMaster[j] - targetMaster) / (double) periodNs, j});
        }
        java.util.Collections.sort(st, (a, b) -> Double.compare(a[0], b[0]));   // dev11b: time order
        StringBuilder sb = new StringBuilder();
        for (double[] v : st) {
            if (sb.length() > 0) sb.append(',');
            sb.append(String.format(Locale.US, "%.3f", v[0]));
        }
        if (n == 0) return null;
        String mine = sb.length() == 0 ? "none" : sb.toString();
        boolean[] keep = new boolean[st.size()];
        String why = LongCheck.decide(seq, mine, 4000, keep);
        if (why == null) {
            // dev12c: frames missing on another phone are not used here either (the same frames on all phones)
            StringBuilder off = new StringBuilder();
            for (int i = 0; i < st.size(); i++) {
                if (keep[i]) continue;
                int j = (int) st.get(i)[1];
                droppedLong.add(extra[j]);
                extra[j] = null;
                off.append(off.length() > 0 ? "," : "").append(String.format(Locale.US, "%.3f", st.get(i)[0]));
            }
            String part = off.length() == 0 ? "" : String.format(Locale.US, ", %d of %d used (not on the other phone: %s)",
                    st.size() - off.toString().split(",").length, st.size(), off);
            if (off.length() > 0) {
                burstDebug += "; HDR+ long frames not on the other phone, not used: " + off;
                alert(String.format(Locale.US, "#%d: %d of %d long frames used (not on all phones)",
                        seq, st.size() - off.toString().split(",").length, st.size()));
            }
            return "ok (" + mine + ")" + part + "; " + learnLong();
        }
        if (why.startsWith(LongCheck.NO_PARTNER)) return why + ", kept (" + mine + "); " + learnLong();
        for (int j = 0; j < planExp.length; j++) {
            if (refLikeEntry(j) || extra[j] == null) continue;
            droppedLong.add(extra[j]);
            extra[j] = null;
        }
        burstDebug += "; HDR+ long block NOT used: " + why;     // dev12g: this burst only (was the static plan text)
        alert("#" + seq + ": long frames NOT used (darker photo) - " + why);
        return "DROPPED: " + why + " (this phone " + mine + ")";
    }

    /**
     * dev12 (item 4): the first long frame's real latency -> LongCal.learn (the length: SyncCamera.blockShift). The
     * request time (local) -> master: the last exposure end before it = slot jl; the frame ended lat - 1 + k later.
     */
    private String learnLong() {
        LongCal lc = LongCal.own;
        long[] lr = longSubmitRef;
        if (lc == null || lr == null || lr[0] == 0) return "learn: -";
        long subM = clock.toMaster(lr[0]);
        if (subM == Long.MIN_VALUE) return "learn: no clock";
        int first = -1;
        double firstEnd = Double.POSITIVE_INFINITY;
        for (int j = 0; j < planExp.length; j++) {
            if (refLikeEntry(j) || extra[j] == null) continue;
            double e = (extraMaster[j] + planExp[j] - shortExpNs - targetMaster) / (double) periodNs;
            if (e < firstEnd) {
                firstEnd = e;
                first = j;
            }
        }
        if (first < 0) return "learn: no long frame";
        // dev12b: from the exposure ENDS (T + shortExp + j periods; #236 took the starts: "latency 3" at 1/31 s)
        double sub = (subM - targetMaster - shortExpNs) / (double) periodNs;
        double ph = sub - Math.floor(sub);
        if (ph < 0.1 || ph > 0.9) return String.format(Locale.US, "learn: request phase %.2f (not 0.1 - 0.9)", ph);
        long jl = (long) Math.floor(sub);
        long k = lc.periods(planExp[first], periodNs);
        long endSlot = Math.round(firstEnd);
        int latObs = (int) (endSlot - jl - k + 1);
        return String.format(Locale.US, "learn (request at %.2f, first end %.3f): ", sub, firstEnd)
                + LongCal.learn(latObs) + "; " + LongCal.lengthNote;
    }

    private void streamStart(Frm ref) {
        if (stream != null || !streamWanted()) return;
        keepRef(ref);                             // dev12g: the merge during the capture closes it
        stream = new Stream();
        stream.deliver(0, ref, results.get(ref.getTimestamp()));
        stream.th = new Thread(stream::run, "burst-merge-" + seq);
        mergeStartNs = android.os.SystemClock.elapsedRealtimeNanos();      // #68i-c
        stream.th.start();
    }

    private final class Stream {
        final int n = 1 + planExp.length;
        final Frm[] fr = new Frm[n];
        final CaptureResult[] rs = new CaptureResult[n];
        final int[] state = new int[n];       // 0 waiting, 1 there, 2 missing
        final float[] expRatio = new float[n];
        final long t0 = android.os.SystemClock.elapsedRealtime();
        final java.util.Set<Long> used = new java.util.HashSet<>();   // timestamps of the merged frames
        Thread th;
        volatile BurstMerger mg;
        volatile float[] m;
        final float[][] ws = new float[1][];
        volatile Throwable err;
        volatile boolean done;
        volatile long doneMs;

        synchronized void deliver(int k, Frm f, CaptureResult r) {
            fr[k] = f;
            rs[k] = r;
            state[k] = f == null ? 2 : 1;
            notifyAll();
        }

        synchronized boolean await(int k) {
            while (state[k] == 0) {
                long left = 20_000 - (android.os.SystemClock.elapsedRealtime() - t0);
                if (left <= 0) {
                    state[k] = 2;                 // (finish delivers everything: only a safety net)
                    break;
                }
                try {
                    wait(Math.min(left, 200));
                } catch (InterruptedException e) {
                    state[k] = 2;
                }
            }
            return state[k] == 1;
        }

        void run() {
            try {
                CaptureResult rr = rs[0] != null ? rs[0] : resultFor(fr[0].getTimestamp());
                if (rr == null) throw new IllegalStateException("no capture result for the reference");
                rs[0] = rr;
                final double l0 = lightOf(rr);
                BurstMerger b = new BurstMerger(chars, rr, fr[0].getWidth(), fr[0].getHeight());
                b.core.brightness = brightness;
                b.initNoise(n, rr);
                final boolean[] nm = new boolean[n];
                b.core.noMotion = nm;
                final Map<Long, Long> slotExp = new java.util.HashMap<>();     // #62 B
                slotExp.put(0L, rr.get(CaptureResult.SENSOR_EXPOSURE_TIME));
                final long refTs = fr[0].getTimestamp();
                moveInfo(b.core, n, 0, refTs, rr.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                        rr.get(CaptureResult.SENSOR_SENSITIVITY));
                expRatio[0] = 1f;
                for (int k = 1; k < n; k++) expRatio[k] = (float) (planExp[k - 1] * (double) planIso[k - 1] / l0);
                final MergeCore.Frames base = b.source(fr, false);
                MergeCore.Frames src = new MergeCore.Frames() {
                    @Override public boolean has(int k) {
                        if (k == 0) return true;
                        if (!await(k)) return false;
                        CaptureResult r = rs[k] != null ? rs[k] : resultFor(fr[k].getTimestamp());
                        if (r == null) return false;
                        expRatio[k] = (float) (lightOf(r) / l0);
                        Long e = r.get(CaptureResult.SENSOR_EXPOSURE_TIME);
                        long sl = slotFrom(fr[k].getTimestamp(), refTs);
                        nm[k] = naturalOk(natural, outFormat >= 0, expRatio[k], sl, e, slotExp, periodNs);
                        if (e != null) slotExp.put(sl, e);
                        moveInfo(b.core, n, k, fr[k].getTimestamp(), e, r.get(CaptureResult.SENSOR_SENSITIVITY));
                        b.setNoise(k, r);
                        synchronized (used) {
                            used.add(fr[k].getTimestamp());
                        }
                        return true;
                    }

                    @Override public void read(int k, short[] buf) {
                        base.read(k, buf);
                    }

                    @Override public void release(int k) {
                    }

                    @Override public java.nio.ByteBuffer direct(int k) {
                        return base.direct(k);
                    }

                    @Override public int directStride(int k) {
                        return base.directStride(k);
                    }
                };
                synchronized (used) {
                    used.add(fr[0].getTimestamp());
                }
                mg = b;
                m = b.core.merge(src, n, 0, ws, expRatio);
            } catch (Throwable e) {
                err = e;
            } finally {
                doneMs = android.os.SystemClock.elapsedRealtime();
                done = true;
            }
        }
    }


    /** A plan frame: kept if it is nearer to its slot than the one kept so far (same settings: any free entry). */
    private final StringBuilder candidates = new StringBuilder();   // diagnostics: all plan frames seen

    private void offerExtra(Frm img, long tm, int j0) {
        long slot = slotOf(tm, j0);
        candidates.append(' ').append(j0).append('@').append(slot);
        if (mode == MODE_PLUS && !refLikeEntry(j0)) {
            // dev01b: the long block (each requested once): the free entries in arrival order (#139: a late block
            // left the first targets empty and the last frames without an entry)
            for (int j = 0; j < planExp.length; j++) {
                if (planExp[j] != planExp[j0] || planIso[j] != planIso[j0] || fin[j] || extra[j] != null) continue;
                img.detach(store);
                extra[j] = img;
                extraMaster[j] = tm;
                return;
            }
            img.close();
            return;
        }
        int best = -1;
        long bestD = Long.MAX_VALUE;
        for (int j = 0; j < planExp.length; j++) {
            if (planExp[j] != planExp[j0] || planIso[j] != planIso[j0]) continue;
            if (fin[j]) continue;                 // already merged: never replaced
            long d = Math.abs(slot - targetSlot(j));
            long cur = extra[j] == null ? Long.MAX_VALUE : Math.abs(slotOf(extraMaster[j], j) - targetSlot(j));
            if (d < cur && d < bestD) {
                best = j;
                bestD = d;
            }
        }
        if (best < 0) {
            img.close();
            return;
        }
        if (extra[best] != null) extra[best].close();
        img.detach(store);                    // copy now, camera buffer back to the stream
        extra[best] = img;
        extraMaster[best] = tm;
    }

    /** Classify frames whose capture result arrived late. */
    private void retryPending() {
        for (int i = pending.size() - 1; i >= 0; i--) {
            Frm img = pending.get(i);
            int j = planOf(img.getTimestamp());
            if (j == -2) continue;
            pending.remove(i);
            place(img, clock.toMaster(img.getTimestamp()), j);
        }
        streamCheck();
    }

    private void place(Frm img, long tm, int j) {
        lastArriveNs = android.os.SystemClock.elapsedRealtimeNanos();      // #68i-c
        if (tm != Long.MIN_VALUE && tm > lastSensorM) lastSensorM = tm;
        // averaging (noise) frames have the reference's own settings (item 19): a frame in the
        // reference slot is the reference, not a plan frame (else no reference: "no frames", #55)
        boolean refLike = j >= 0 && shortExpNs > 0 && Math.abs(planExp[j] - shortExpNs) <= shortExpNs * 0.15;
        if (refLike && tm >= lo() && tm <= hi() && shortsKept() < shortMax()) {
            frames.add(img);
            masters.add(tm);
            streamStart(img);
        } else if (j >= 0) {
            offerExtra(img, tm, j);
        } else if (tm >= lo() && tm <= hi() && shortsKept() < shortMax()) {
            frames.add(img);
            masters.add(tm);
            streamStart(img);
        } else {
            img.close();
        }
    }

    /** A new RAW image; it is kept or closed here. */
    boolean offer(Image image) {
        Frm img = new Frm(image);
        long tm = clock.toMaster(img.getTimestamp());
        if (tm != Long.MIN_VALUE) lastSeenMaster = Math.max(lastSeenMaster, tm);
        retryPending();
        if (tm == Long.MIN_VALUE || finished || tm < first() || tm > end()) {
            img.close();
            return true;
        }
        int j = planOf(img.getTimestamp());
        if (j == -2) {
            // dev12c (#239: a long frame lost on the CAMERA - the 4th image ahead of its capture result was closed):
            // copied at once (the camera buffer goes back to the stream), up to PENDING_MAX waiting
            if (pending.size() < PENDING_MAX) {
                img.detach(store);
                pending.add(img);
            } else {
                img.close();
                pendingDrops++;
            }
            return true;
        }
        place(img, tm, j);
        streamCheck();
        return true;
    }

    private long lastSeenMaster = Long.MIN_VALUE;
    static final int PENDING_MAX = 12;
    private int pendingDrops;                 // dev12c: images closed because too many waited for their result

    /**
     * A frame after the last needed slot has arrived (images come ~0.1-0.2 s after their
     * timestamp, so the clock alone would end too early), or a safety timeout.
     */
    boolean complete(long nowMaster) {
        // V0.203 dev07: the safety timeout grows with the frame time (HDR+ at 1/4 s: 6 frames after T = 1.5 s,
        // plus the target's lead and the delivery; was a fixed 3 s)
        long limitMs = Math.max(3000, 2000 + (planExp.length + 4) * periodNs / 1_000_000);
        long mxs = 0;                                 // dev06: the long block (tripod: 3 x 1 s + 1 s) is longer
        for (long t : tslot) mxs = Math.max(mxs, t);
        limitMs = Math.max(limitMs, 2000 + (mxs + REPEAT + 2) * periodNs / 1_000_000);
        if (android.os.SystemClock.elapsedRealtime() - startedMs > limitMs) return true;
        if (planExp.length == 0) return !frames.isEmpty() && lastSeenMaster > hi();
        return lastSeenMaster > end();
    }

    int brightness;                           // develop: 0 night look, 1 bright
    SyncCamera.ToneBus toneBus;               // stereo: the master's rendering for all phones
    int toneRole;                             // 0 alone, 1 publish (master), 2 wait for the master
    private long[] extraSlots = new long[0];

    private int planOfWait(long ts) {
        resultFor(ts);
        int j = planOf(ts);
        return j == -2 ? -1 : j;
    }

    /** The capture result may arrive after the image: wait up to 1 s for it (writer thread). */
    private CaptureResult resultFor(long ts) {
        long until = android.os.SystemClock.elapsedRealtime() + 1000;
        CaptureResult r;
        while ((r = results.get(ts)) == null && android.os.SystemClock.elapsedRealtime() < until) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                break;
            }
        }
        return r;
    }

    /** Small upright thumbnail of the developed photo (set by finish), or null. */
    volatile android.graphics.Bitmap thumb;
    volatile android.net.Uri jpegUri;               // the saved JPEG (photo viewer)

    private int exifOrientation() {
        return rotation == 90 ? android.media.ExifInterface.ORIENTATION_ROTATE_90
                : rotation == 180 ? android.media.ExifInterface.ORIENTATION_ROTATE_180
                : rotation == 270 ? android.media.ExifInterface.ORIENTATION_ROTATE_270
                : android.media.ExifInterface.ORIENTATION_NORMAL;
    }

    /**
     * Merges the burst in the app and saves 3D_img_NNNN-l.jpg (developed, look, aspect crop) +
     * 3D_img_NNNN-l.dng (merged RAW) + Info/3D_img_NNNN_info-l.txt; with keepFrames also the single
     * frames as Frames/3D_img_NNNN_frameK-l.dng (names: Downloads; -r on the right camera,
     * Mono/2D_img_NNNN... on a mono phone). Writer thread.
     */
    // night mode of JPEG / RAW (item 19): -1 = HDR (JPEG + merged DNG), 0 JPEG only, 1 merged DNG only,
    // 2 both
    volatile int outFormat = -1;
    volatile boolean dngOut = true;                  // V0.203 dev08: "Save DNG" (off = the JPEG only)
    // V0.204 dev02 (fix B): physical sensor of the RAW stream (wide / tele lens), null = the logical camera (main)
    static volatile String rawSensor;
    static volatile String rawKind;          // V0.204 dev03b: "wide" / "main" / "tele" / "front", null = unknown
    static volatile RawLevels lastLevels;             // dev03: levels of the latest frame (SyncCamera)
    static volatile String rawLevels = "-";          // DEVELOPMENT (dev02): set by SyncCamera.updateRawStats
    static volatile String aeNote = "";              // dev12i: the last AE's whole text (CONTROL), into the info files
    static volatile String planDebug = "";           // DEVELOPMENT (dev02): set by SyncActivity.computeHdrPlan
    private String burstDebug = "";                  // dev12g: notes of THIS burst (landing check)
    /** dev12g (#5, #7): the newest problem of a burst on this phone, "n|text" (n counts up), shown on the screens */
    static volatile String alert = "";
    private static int alertN;
    private static long alertMs;

    /** Alerts within 5 s are joined (the STATUS carries only the newest one). */
    static synchronized void alert(String text) {
        long now = android.os.SystemClock.uptimeMillis();
        String t = text.replace('|', '/').replace('^', '/');
        int bar = alert.indexOf('|');
        if (bar >= 0 && now - alertMs < 5000) t = alert.substring(bar + 1) + "\n" + t;
        alertMs = now;
        alert = (++alertN) + "|" + t;
    }

    /** The alert's text, or null (none / the same counter as seen). */
    static String alertText(String a) {
        int bar = a == null ? -1 : a.indexOf('|');
        return bar < 0 ? null : a.substring(bar + 1);
    }

    String finish(boolean keepFrames) {
        finished = true;
        final long tl0 = android.os.SystemClock.elapsedRealtime();     // #68f: "Merging" shown (the capture is complete)
        // #68i-c (V0.210 dev08): the capture's moments in the master clock
        final String tlPre = " target " + mtM(targetMaster) + ", last frame (sensor) " + mtM(lastSensorM)
                + ", last frame arrived " + mt(lastArriveNs) + ", merge started " + mt(mergeStartNs)
                + ", \"Merging\" shown " + mt(android.os.SystemClock.elapsedRealtimeNanos());
        final StringBuilder tl = new StringBuilder();
        String imgDng = Downloads.mainName("img", seq, "dng"), imgJpg = Downloads.mainName("img", seq, "jpg");
        String infoTxt = Downloads.infoName("img", seq, "info", "txt");
        if (frames.isEmpty()) return "burst #" + seq + ": no frames";
        StringBuilder meta = new StringBuilder();
        meta.append(String.format(Locale.US, "# " + App.TITLE + " HDR burst #%d, %s, %s%n", seq, name, info));
        if (outFormat >= 0) meta.append("# night mode of ").append(PhotoCapture.FORMATS[outFormat]).append('\n');
        meta.append(BatteryNote.line(ctx)).append('\n');       // V0.210 dev09: battery / heat / screen
        final boolean saveJpg = outFormat != 1, saveDng = outFormat != 0 && dngOut;
        meta.append(String.format(Locale.US, "target %d%nperiod %d%nrotation %d%naspect %s%nframes %d%n",
                targetMaster, periodNs, rotation, PhotoCapture.ASPECTS[aspect], frames.size()));
        RawLevels lvm = lastLevels;
        meta.append("white_level ").append(String.valueOf(lvm != null ? (Object) lvm.white : chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)))
                .append('\n');
        meta.append("# levels ").append(lvm).append(" (characteristics: white ")
                .append(chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)).append(")\n");
        meta.append("# ").append(levelNote).append('\n');            // V0.206 dev01
        meta.append("# k,file,tsLocal,tsMaster,master-target_us,exposure_ns,iso,wb_gains(r;ge;go;b),ccm(9),black(4)\n");
        // frames whose result came late, then the plan frames
        for (Frm img : pending) place(img, clock.toMaster(img.getTimestamp()), planOfWait(img.getTimestamp()));
        pending.clear();
        streamFinishAll();                        // the merge during the capture: the rest (or missing)
        // V0.208 dev11 (#B2 item 3): the long block's landing compared with the other phone(s); different moments ->
        // not used on any phone (the short frames alone; both phones decide on the same two lists)
        List<Frm> droppedLong = new ArrayList<>();
        String longCheck = landingCheck(droppedLong);
        final long finishMs = android.os.SystemClock.elapsedRealtime();
        int nExtra = 0;
        extraSlots = new long[extra.length];
        for (int j = 0; j < extra.length; j++) {
            extraSlots[j] = extra[j] == null ? Long.MIN_VALUE : slotOf(extraMaster[j], j);
            if (extra[j] == null) continue;
            frames.add(extra[j]);
            masters.add(extraMaster[j]);
            extra[j] = null;
            nExtra++;
        }
        CaptureResult[] res = new CaptureResult[frames.size()];
        for (int k = 0; k < frames.size(); k++) res[k] = resultFor(frames.get(k).getTimestamp());
        List<Frm> fr = new ArrayList<>();
        List<Long> ms = new ArrayList<>();
        List<CaptureResult> rs = new ArrayList<>();
        for (int k = 0; k < frames.size(); k++) {
            if (res[k] == null) {
                frames.get(k).close();
                continue;
            }
            fr.add(frames.get(k));
            ms.add(masters.get(k));
            rs.add(res[k]);
        }
        frames.clear();
        frames.addAll(fr);
        masters.clear();
        masters.addAll(ms);
        res = rs.toArray(new CaptureResult[0]);
        if (frames.isEmpty()) return "burst #" + seq + ": no frames with capture results";
        // light of each frame (exposure x ISO); the reference: the base-light frame closest to T
        double[] light = new double[frames.size()];
        double minLight = Double.MAX_VALUE;
        for (int k = 0; k < frames.size(); k++) {
            Long e = res[k].get(CaptureResult.SENSOR_EXPOSURE_TIME);
            Integer s = res[k].get(CaptureResult.SENSOR_SENSITIVITY);
            light[k] = (e == null ? 1 : e) * (double) (s == null ? 100 : s);
            minLight = Math.min(minLight, light[k]);
        }
        int ref = -1;
        for (int k = 0; k < frames.size(); k++) {
            if (light[k] > minLight * 1.3) continue;
            if (ref < 0 || Math.abs(masters.get(k) - targetMaster) < Math.abs(masters.get(ref) - targetMaster)) ref = k;
        }
        if (ref < 0) ref = 0;
        float[] ratio = new float[frames.size()];
        boolean[] noMotion = new boolean[frames.size()];
        Map<Long, Long> slotExp = new java.util.HashMap<>();             // #62 B: all merged frames
        long refTs = frames.get(ref).getTimestamp();
        for (int k = 0; k < frames.size(); k++) {
            Long e = res[k].get(CaptureResult.SENSOR_EXPOSURE_TIME);
            if (e != null) slotExp.put(slotFrom(frames.get(k).getTimestamp(), refTs), e);
        }
        int nNatural = 0;
        for (int k = 0; k < frames.size(); k++) {
            ratio[k] = (float) (light[k] / light[ref]);
            Long e = res[k].get(CaptureResult.SENSOR_EXPOSURE_TIME);
            noMotion[k] = k != ref && naturalOk(natural, outFormat >= 0, ratio[k],
                    slotFrom(frames.get(k).getTimestamp(), refTs), e, slotExp, periodNs);
            if (noMotion[k]) nNatural++;
        }
        String err = "";
        int singles = 0;
        String singleNote = null;                         // V0.209 dev01 (#69): compression of the last one
        for (int k = 0; k < frames.size(); k++) {
            String file = Downloads.frameName(seq, k);
            if (keepFrames) {
                try {
                    if (res[k] == null) throw new IllegalStateException("no capture result");
                    DngCreator dng = new DngCreator(chars, res[k]);
                    dng.setOrientation(exifOrientation());
                    // V0.209 dev01 (#69): cache file -> lossless compression -> Downloads
                    java.io.File stmp = new java.io.File(ctx.getCacheDir(), "single.dng");
                    try (OutputStream os = new java.io.FileOutputStream(stmp)) {
                        Frm f = frames.get(k);
                        if (f.img != null) {
                            dng.writeImage(os, f.img);
                        } else {
                            f.copy.rewind();
                            dng.writeByteBuffer(os, new android.util.Size(f.w, f.h), f.copy, 0);
                            f.copy.rewind();
                        }
                    }
                    dng.close();
                    float[][] sc = BurstMerger.colourOf(chars, res[k]);     // V0.209 dev02 (#70)
                    if (sc != null) DngPatch.colourNote(stmp.getAbsolutePath(), sc[0], sc[1]);
                    String lj = DngCompress.maybe(stmp.getAbsolutePath());
                    if (lj != null) singleNote = lj;
                    Downloads.Out out = Downloads.open(ctx, file, "image/x-adobe-dng");
                    try (OutputStream os = out.stream) {
                        java.nio.file.Files.copy(stmp.toPath(), os);
                    }
                    stmp.delete();
                    singles++;
                } catch (Exception e) {
                    err = ", " + file + ": " + e.getMessage();
                }
            }
            long tm = masters.get(k);
            meta.append(k).append(',').append(keepFrames ? file : "-").append(',').append(frames.get(k).getTimestamp())
                    .append(',').append(tm).append(',').append(String.format(Locale.US, "%.1f", (tm - targetMaster) / 1e3));
            appendResult(meta, res[k]);
            meta.append('\n');
        }
        if (singleNote != null) meta.append("# single DNGs (last one): ").append(singleNote).append('\n');
        // dev06 (L1): rotation (gyroscope RMS, deg/s) during each frame's exposure; the long block's request time
        for (int k = 0; k < res.length; k++) {
            Long ex = res[k] == null ? null : res[k].get(CaptureResult.SENSOR_EXPOSURE_TIME);
            long t0 = frames.get(k).getTimestamp();
            double rr = ex == null ? Double.NaN : Stillness.I.rms(t0 - 5_000_000L, t0 + ex + 5_000_000L);
            meta.append(String.format(Locale.US, "rotation %d %.3f deg/s (exposure %.3f ms)%n", k, Math.toDegrees(rr),
                    ex == null ? Double.NaN : ex / 1e6));
        }
        // dev02b: the timing of the press on this phone (periods after T, master time)
        long[] lr = longSubmitRef;
        long lsub = lr == null ? 0 : lr[0];
        meta.append(String.format(Locale.US, "timing (T + periods): press handled %s, photo queue %s, long block requested %s%n",
                tp(pressLocalNs), tp(burstLocalNs), lsub == 0 ? "-" : tp(lsub)));
        if (mode == MODE_PLUS && !(planDebug + burstDebug).isEmpty()) meta.append("plan_debug ").append(planDebug)
                .append(burstDebug).append('\n');
        if (!aeNote.isEmpty()) meta.append("ae_note ").append(ascii(aeNote)).append('\n');   // dev12i
        meta.append("reference ").append(ref).append('\n');
        meta.append("mode ").append(MODES[mode]).append('\n');
        if (rawSensor != null) meta.append("raw_sensor ").append(rawSensor).append(" (physical stream)\n");
        meta.append(BurstMerger.lensLines(chars, ref >= 0 && ref < res.length ? res[ref] : null));   // V0.204 dev03
        // #62 A: the Movement setting (natural blur mixes moving parts only of consecutive full-time frames)
        meta.append(String.format(Locale.US, "movement %s (%d frames mixed in moving parts)%n",
                natural ? "natural blur" : "sharp", nNatural));
        StringBuilder pl = new StringBuilder();
        for (int j = 0; j < planExp.length; j++) pl.append(String.format(Locale.US, " %.3fms/ISO%d", planExp[j] / 1e6, planIso[j]));
        StringBuilder slots = new StringBuilder();
        for (int j = 0; j < planExp.length; j++) {
            slots.append(' ').append(j < extraSlots.length && extraSlots[j] != Long.MIN_VALUE ? String.valueOf(extraSlots[j]) : "-")
                    .append('/').append(targetSlot(j));
        }
        meta.append("plan_candidates (entry@slot)").append(candidates).append('\n');
        meta.append("plan_slots (used/target)").append(slots).append('\n');
        if (longCheck != null) meta.append("long_check ").append(longCheck).append('\n');
        meta.append("pending_drops ").append(pendingDrops).append(" (images lost while waiting for their result)\n");
        meta.append(String.format(Locale.US, "plan%s (%d of %d longer frames used)%n",
                pl.length() == 0 ? " none" : pl.toString(), nExtra, planExp.length));

        // ---- merge + develop in the app
        Frm[] arr = frames.toArray(new Frm[0]);
        frames.clear();
        CaptureResult rr = res[ref];
        String merged = "";
        // merged DNG: written to the cache first, saved after the JPEG (embedded as its preview)
        // #68g: one cache file per photo (the DNG of the previous photo may still be saved in the background)
        cleanDngCache(ctx.getCacheDir());
        final java.io.File dtmp = new java.io.File(ctx.getCacheDir(), "burst_" + seq + ".dng");
        DNG_BUSY.add(dtmp.getName());
        String dngNote = null;                    // set when the DNG in the cache is complete
        byte[] previewJpeg = null;
        float[][] devColour = null;               // V0.209 dev02 (#70): wb + matrix the develop used
        try {
            if (rr == null) throw new IllegalStateException("no capture result for the reference frame");
            int w = arr[ref].getWidth(), h = arr[ref].getHeight();
            float[][] ws = new float[1][];
            BurstMerger mg = null;
            float[] m = null;
            if (refKeep == null || refKeepTs != arr[ref].getTimestamp()) keepRef(arr[ref]);   // dev12g
            Stream st = stream;
            String streamNote = "";
            if (st != null) {
                try {
                    st.th.join(120_000);
                } catch (InterruptedException ignored) {
                }
                boolean same;
                synchronized (st.used) {
                    same = st.used.size() == arr.length;
                    for (Frm f : arr) same &= st.used.contains(f.getTimestamp());
                }
                if (st.done && st.err == null && st.m != null && ref == 0 && same) {
                    mg = st.mg;
                    m = st.m;
                    ws[0] = st.ws[0];
                    streamNote = String.format(Locale.US, ", merged during the capture (ready %d ms after it)",
                            Math.max(0, st.doneMs - finishMs));
                } else {
                    streamNote = ", merge during the capture not used (" + (st.err != null ? String.valueOf(st.err)
                            : !st.done ? "not finished" : ref != 0 ? "other reference" : !same ? "other frames" : "no result")
                            + ")";
                    if (st.mg != null) st.mg.core.releaseGpu();
                    // dev12f (7a #171: OutOfMemoryError in the new merge after a dropped long block): the merge
                    // during the capture is not used - its buffers go before the new merge starts
                    st.mg = null;
                    st.m = null;
                    st.ws[0] = null;
                    stream = null;
                    System.gc();
                }
            }
            for (Frm f : droppedLong) f.close();         // dev11: after the merge during the capture has ended
            droppedLong.clear();
            if (m == null) {
                mg = new BurstMerger(chars, rr, w, h);
                mg.core.noMotion = noMotion;
                for (int k = 0; k < arr.length; k++) {           // #62 regions: frame timing
                    moveInfo(mg.core, arr.length, k, arr[k].getTimestamp(), res[k].get(CaptureResult.SENSOR_EXPOSURE_TIME),
                            res[k].get(CaptureResult.SENSOR_SENSITIVITY));
                }
                mg.setNoise(java.util.Arrays.asList(res));
                mg.core.brightness = brightness;
                m = mg.merge(arr, ref, ws, ratio);       // closes every frame when used
            }
            tlMark(tl, tl0, "merge ready");
            if (toneBus != null && toneRole != 0) {
                final SyncCamera.ToneBus bus = toneBus;
                final int role = toneRole;
                mg.core.toneLink = new MergeCore.ToneLink() {
                    @Override public void publish(MergeCore.Tone t) {
                        if (role == 1) bus.publish(seq, t.encode());
                    }

                    @Override public MergeCore.Tone await() {
                        if (role != 2) return null;
                        String s = bus.await(seq, 8000);
                        return s == null ? null : MergeCore.Tone.decode(s);
                    }

                    @Override public void publishEarly(MergeCore.Tone t) {
                        if (role == 1) bus.publishEarly(seq, t.encode());
                    }

                    @Override public MergeCore.Tone awaitEarly() {         // V0.203 dev17
                        if (role != 2) return null;
                        String s = bus.awaitEarly(seq, 8000);
                        if (s == null) return null;
                        boolean e = s.startsWith("E");
                        MergeCore.Tone t = MergeCore.Tone.decode(e ? s.substring(1) : s);
                        if (t != null) t.early = e;
                        return t;
                    }

                    @Override public void publishBlack(int level) {
                        if (role == 1) bus.publishBlack(seq, level);
                    }

                    @Override public long masterNowNs() {             // V0.210 dev07 (#68i-b)
                        return bus.masterNowNs();
                    }

                    @Override public long earlyNetNs() {
                        return bus.earlyNetNs();
                    }

                    @Override public boolean receives() {             // V0.205 dev05a
                        return role == 2;
                    }

                    @Override public int awaitBlack() {
                        return role == 2 ? bus.awaitBlack(seq, 8000) : -1;
                    }
                };
            }
            // dev12g (#7, user 2026-12-15: never a black photo): merged data with NaN / only zeros -> no DNG
            String badM = badData(m);
            if (badM != null) meta.append("# merged data BAD: ").append(badM).append(" - merged DNG not saved\n");
            // merged RAW
            DngCreator dng = new DngCreator(chars, rr);
            dng.setOrientation(exifOrientation());
            dng.setDescription(String.format(Locale.US, App.TITLE + " HDR burst #%d (%d frames merged%s), %s",
                    seq, arr.length, nExtra > 0 ? ", " + nExtra + " longer" : "", name));
            // 16-bit: pixels x dngScale (the merge's extra precision); DngCreator writes the
            // sensor's black/white level, so they are scaled in the file afterwards
            // (a DNG problem must not cost the JPEG)
            try {
                if (badM != null) throw new IllegalStateException("merged data bad (" + badM + ")");
                try (java.io.FileOutputStream os = new java.io.FileOutputStream(dtmp)) {
                    dng.writeByteBuffer(os, new android.util.Size(w, h), mg.toDngPixels(m), 0);
                }
                int dngScale = mg.core.dngScale();
                RawLevels lvd = RawLevels.of(chars, rr);      // dev03: real levels first, then x dngScale
                DngPatch.setLevels(dtmp.getAbsolutePath(), lvd.black, lvd.white);
                int patched = DngPatch.scaleLevels(dtmp.getAbsolutePath(), dngScale);
                if (patched < 2) throw new java.io.IOException("levels not found (" + patched + ")");
                dngNote = String.format(Locale.US, "16-bit, pixels and levels x%d", dngScale);
            } catch (Exception e) {
                err += ", merged DNG: " + e.getMessage();
            } finally {
                dng.close();
            }
            tlMark(tl, tl0, "merged DNG to cache");
            // developed JPEG (crop to the aspect, sensor orientation + EXIF orientation)
            double asp = PhotoCapture.ASPECT_VALUES[aspect];
            int cw = w, ch = (int) Math.round(w / asp);
            if (ch > h) {
                ch = h;
                cw = (int) Math.round(h * asp);
            }
            int cx = ((w - cw) / 2) & ~1, cy = ((h - ch) / 2) & ~1;
            int[] px = mg.develop(m, ws[0], cx, cy, cw, ch);
            tlMark(tl, tl0, "develop done");
            devColour = new float[][]{mg.core.wbUsed(), mg.core.ccmUsed()};
            m = null;
            // dev12g (#7, user 2026-12-15: a black photo must never be made or saved): a (nearly) all-black result ->
            // neither it nor the merged DNG is saved; the reference frame alone instead; black too -> nothing saved
            double bf = blackFraction(px);
            if (bf >= BLACK_FRAC) {
                dngNote = null;
                meta.append(String.format(Locale.US, "# BLACK RESULT: %.1f %% of the pixels black - the merged photo is "
                        + "NOT saved%n", bf * 100));
                px = null;
                mg.core.releaseGpu();
                int[] p2 = null;
                try {
                    p2 = developRefOnly(rr, w, h, cx, cy, cw, ch);
                } catch (Throwable t) {
                    meta.append("# the reference frame alone failed: ").append(t).append('\n');
                }
                if (p2 == null || blackFraction(p2) >= BLACK_FRAC) {
                    alert("#" + seq + ": the photo came out BLACK - not saved");
                    throw new IllegalStateException("the photo came out black (merged and the reference frame alone) - not saved");
                }
                px = p2;
                blackNote = " (merged result black: the reference frame alone)";
                meta.append("# saved instead: the reference frame alone\n");
                alert("#" + seq + ": merged photo came out black - the single reference frame was saved instead");
            }
            if (mg.core.checkGpuPx != null) {         // dev17a diagnostic (GPU merge "Check"): CPU + GPU develop
                int[][] cg = {mg.core.checkCpuPx, mg.core.checkGpuPx, mg.core.checkMap};
                String[] tag = {"cpu", "gpu", "diffmap"};
                for (int k = 0; k < 3; k++) {
                    try {
                        android.graphics.Bitmap b = BurstMerger.toBitmap(cg[k], k < 2 ? mg.core.checkW : mg.core.checkMapW,
                                k < 2 ? mg.core.checkH : mg.core.checkMapH);
                        Downloads.Out o = Downloads.open(ctx, Downloads.infoName("img", seq, tag[k], "jpg"), "image/jpeg");
                        try (OutputStream os = o.stream) {
                            b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 97, os);
                        }
                        b.recycle();
                    } catch (Exception e) {
                        err += ", check image: " + e.getMessage();
                    }
                }
                mg.core.checkCpuPx = mg.core.checkGpuPx = mg.core.checkMap = null;
            }
            // V0.210 dev06 (#68h): encoded once in memory, EXIF put in there, written once (no temp file + rewrite)
            long tj = android.os.SystemClock.elapsedRealtime();
            StringBuilder jt = new StringBuilder();
            android.graphics.Bitmap bmp = BurstMerger.toBitmap(px, cw, ch);
            px = null;
            tj = jLap(jt, "bitmap", tj);
            java.io.ByteArrayOutputStream jbo = new java.io.ByteArrayOutputStream(cw * ch / 2);
            bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, PhotoCapture.jpegQuality, jbo);
            tj = jLap(jt, "encode", tj);
            android.graphics.Matrix rot = new android.graphics.Matrix();
            rot.postRotate(rotation);
            float s = 480f / Math.max(cw, ch);
            rot.preScale(s, s);
            thumb = android.graphics.Bitmap.createBitmap(bmp, 0, 0, cw, ch, rot, true);
            bmp.recycle();
            tj = jLap(jt, "thumbnail", tj);
            byte[] jb = JpegExif.insert(jbo.toByteArray(), exifTags(rr, arr.length));
            jbo = null;
            tj = jLap(jt, "exif", tj);
            previewJpeg = jb;
            if (saveJpg) {
                Downloads.Out jout = Downloads.open(ctx, imgJpg, "image/jpeg");
                try (OutputStream os = jout.stream) {
                    os.write(jb);
                }
                jpegUri = jout.uri;
                merged = ", merged -> " + jout.path + blackNote;
                jLap(jt, "write", tj);
            } else {
                merged = ", merged -> " + imgDng;
            }
            meta.append("# #68h JPEG (ms): ").append(jt).append(String.format(Locale.US, " (%.1f MB)%n", jb.length / 1048576.0));
            meta.append("# in-app merge: ").append(mg.log()).append(streamNote).append('\n');
        } catch (Throwable e) {
            merged = ", merge failed: " + e;
            // the reason also into the burst's text file and the log (the screen line is gone soon)
            StringBuilder st = new StringBuilder();
            for (StackTraceElement el : e.getStackTrace()) {
                if (st.length() > 600) break;
                String cn = el.getClassName();
                st.append(" | ").append(cn.substring(cn.lastIndexOf('.') + 1)).append('.')
                        .append(el.getMethodName()).append(':').append(el.getLineNumber());
            }
            Runtime rt = Runtime.getRuntime();
            meta.append("# in-app merge FAILED: ").append(e).append(String.format(Locale.US,
                    " (heap %d of %d MB)", (rt.totalMemory() - rt.freeMemory()) >> 20, rt.maxMemory() >> 20))
                    .append(st).append('\n');
            android.util.Log.e(App.NAME, "burst merge failed", e);
        } finally {
            for (Frm i : arr) if (i != null) i.close();
            store.delete();
        }
        // #68g (user 2026-12-16): the photo is shown and the shutter free now - the merged DNG (preview, lossless
        // compression, copy to Downloads) and the info file follow on the DNG saver thread (one photo after the other)
        tlMark(tl, tl0, "JPEG saved + photo shown + shutter free");
        final String dngNoteF = dngNote, errA = err;
        final byte[] pjF = previewJpeg;
        final float[][] dcF = devColour;
        final boolean dngF = dngNote != null && saveDng;
        previewJpeg = null;
        Runnable saveRest = () -> {
            String e2 = errA, note = dngNoteF;
            try {
                if (dngF) {
                    if (dcF != null) {                    // V0.209 dev02 (#70): the app's colours
                        String cn = DngPatch.colourNote(dtmp.getAbsolutePath(), dcF[0], dcF[1]);
                        if (cn != null) note += ", " + cn;
                    }
                    // the app's JPEG as the DNG preview: viewers show our rendering, raw editors can
                    // match it (RawTherapee auto-matched tone curve). Cropped to the aspect, in sensor
                    // orientation like the raw.
                    if (pjF != null) {
                        try {
                            DngPatch.addPreview(dtmp.getAbsolutePath(), pjF);
                            note += ", app JPEG embedded as preview";
                        } catch (Exception e) {
                            e2 += ", DNG preview: " + e.getMessage();
                        }
                    }
                    String lj = DngCompress.maybe(dtmp.getAbsolutePath());   // V0.209 dev01 (#69): last step
                    if (lj != null) note += ", " + lj;
                    try {
                        Downloads.Out dout = Downloads.open(ctx, imgDng, "image/x-adobe-dng");
                        try (OutputStream os = dout.stream) {
                            java.nio.file.Files.copy(dtmp.toPath(), os);
                        }
                        meta.append("# merged DNG: ").append(note).append('\n');
                    } catch (Exception e) {
                        e2 += ", merged DNG: " + e.getMessage();
                    }
                    tlMark(tl, tl0, "DNG saved");
                }
            } catch (Throwable t) {
                e2 += ", DNG save: " + t;
            } finally {
                dtmp.delete();
                new java.io.File(dtmp.getAbsolutePath() + ".lj92tmp").delete();
                DNG_BUSY.remove(dtmp.getName());
            }
            meta.append("timeline (s after the capture = \"Merging\" shown):").append(tl)
                    .append(BG_DNG ? " (DNG in the background)" : "").append('\n');
            meta.append("#68i-c master clock (s):").append(tlPre).append('\n');
            if (!e2.isEmpty()) meta.append("# errors").append(e2).append('\n');
            try {
                Downloads.Out t = Downloads.open(ctx, infoTxt, "text/plain");
                try (OutputStream os = t.stream) {
                    os.write(meta.toString().getBytes(StandardCharsets.US_ASCII));
                }
            } catch (Exception e) {
                android.util.Log.e(App.NAME, "info file " + infoTxt, e);
            }
        };
        String status = String.format(Locale.US, "burst #%d: ref %+.0f us%s%s%s", seq,
                (masters.get(ref) - targetMaster) / 1e3, keepFrames ? ", " + singles + " single DNG" : "", merged, err);
        if (BG_DNG) {
            DNG_SAVER.execute(saveRest);
            return status + (dngF ? ", DNG saving" : "");
        }
        saveRest.run();
        return status;
    }

    // #68g: the merged DNGs + info files are saved here, one after the other (test: -DnoBgDng=true = in finish(), as before)
    static final boolean BG_DNG = !Boolean.getBoolean("noBgDng");
    private static final java.util.concurrent.ExecutorService DNG_SAVER =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "dng-saver");
                t.setPriority(Thread.NORM_PRIORITY - 1);
                return t;
            });
    private static final java.util.Set<String> DNG_BUSY = java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    /** Leftover cache DNGs (the app closed while saving) - not the ones still being written / saved. */
    private static void cleanDngCache(java.io.File dir) {
        java.io.File[] fs = dir.listFiles();
        if (fs == null) return;
        for (java.io.File f : fs) {
            String n = f.getName();
            if (!n.startsWith("burst_") || !(n.endsWith(".dng") || n.endsWith(".lj92tmp"))) continue;
            String base = n.endsWith(".lj92tmp") ? n.substring(0, n.length() - ".lj92tmp".length()) : n;
            if (!DNG_BUSY.contains(base)) f.delete();
        }
    }

    /** #68f: " name t.tt" (seconds since t0); V0.210 dev08 (#68i-c): + " [m s.sss]" = the master clock. */
    private void tlMark(StringBuilder tl, long t0, String name) {
        tl.append(tl.length() > 0 ? "," : "").append(String.format(Locale.US, " %s %.2f", name,
                (android.os.SystemClock.elapsedRealtime() - t0) / 1000.0))
                .append(" [m ").append(mt(android.os.SystemClock.elapsedRealtimeNanos())).append(']');
    }

    // V0.210 dev08 (#68i-c): the burst's moments in the master clock (both phones comparable)
    private volatile long lastSensorM = Long.MIN_VALUE, lastArriveNs = Long.MIN_VALUE, mergeStartNs = Long.MIN_VALUE;

    /** Local elapsedRealtimeNanos -> master clock "s.sss" (last 1000 s), "?" = unknown. */
    private String mt(long localNs) {
        long m = localNs == Long.MIN_VALUE ? Long.MIN_VALUE : clock.toMaster(localNs);
        return mtM(m);
    }

    private static String mtM(long m) {
        return m == Long.MIN_VALUE ? "?" : String.format(Locale.US, "%.3f", (m % 1_000_000_000_000L) / 1e9);
    }

    // ------------------------------------------------------------------ dev12g (#7): no black photos

    static final double BLACK_FRAC = 0.995;   // share of black pixels (max channel <= 3 of 255) = a black photo
    private java.nio.ByteBuffer refKeep;      // the reference frame's copy (for the fallback)
    private long refKeepTs;
    private String blackNote = "";

    private void keepRef(Frm f) {
        if (f == null) return;
        f.detach(store);
        if (f.copy != null) {
            refKeep = f.copy;
            refKeepTs = f.getTimestamp();
        }
    }

    /** Share of (sampled) pixels that are black. */
    /** One ASCII line (info files are ASCII). */
    static String ascii(String t) {
        StringBuilder sb = new StringBuilder();
        for (char ch : t.replace("\u2212", "-").replace('\n', ';').toCharArray()) sb.append(ch < 128 ? ch : '?');
        return sb.toString();
    }

    static double blackFraction(int[] px) {
        if (px == null || px.length == 0) return 1;
        int n = 0, b = 0;
        for (int i = 0; i < px.length; i += 7) {
            int p = px[i];
            if (Math.max((p >> 16) & 255, Math.max((p >> 8) & 255, p & 255)) <= 3) b++;
            n++;
        }
        return b / (double) n;
    }

    /** null = usable; else why the merged data is not (NaN / infinite values, or only zeros). */
    static String badData(float[] m) {
        if (m == null || m.length == 0) return "no data";
        int n = 0, nan = 0, zero = 0;
        for (int i = 0; i < m.length; i += 97) {
            float v = m[i];
            if (Float.isNaN(v) || Float.isInfinite(v)) nan++;
            else if (v == 0f) zero++;
            n++;
        }
        if (nan > n / 100) return String.format(Locale.US, "%.1f %% NaN / infinite", 100.0 * nan / n);
        if (zero >= n * BLACK_FRAC) return String.format(Locale.US, "%.1f %% zero", 100.0 * zero / n);
        return null;
    }

    /** The reference frame developed alone (no merge partners, no shared tone). */
    private int[] developRefOnly(CaptureResult rr, int w, int h, int cx, int cy, int cw, int ch) {
        if (refKeep == null) return null;
        Frm f = new Frm(refKeep, refKeepTs, w, h);
        BurstMerger m2 = new BurstMerger(chars, rr, w, h);
        m2.core.noMotion = new boolean[1];
        moveInfo(m2.core, 1, 0, refKeepTs, rr.get(CaptureResult.SENSOR_EXPOSURE_TIME), rr.get(CaptureResult.SENSOR_SENSITIVITY));
        m2.setNoise(java.util.Collections.singletonList(rr));
        m2.core.brightness = brightness;
        float[][] w2 = new float[1][];
        float[] mm = m2.merge(new Frm[]{f}, 0, w2, new float[]{1f});
        if (badData(mm) != null) return null;
        int[] px = m2.develop(mm, w2[0], cx, cy, cw, ch);
        m2.core.releaseGpu();
        return px;
    }

    private static long jLap(StringBuilder sb, String what, long t) {
        long n = android.os.SystemClock.elapsedRealtime();
        sb.append(sb.length() == 0 ? "" : ", ").append(what).append(' ').append(n - t);
        return n;
    }

    /** V0.210 dev06 (#68h): the same tags as the old writeExif (ExifInterface) wrote, for JpegExif. */
    private JpegExif.Tags exifTags(CaptureResult r, int n) {
        JpegExif.Tags t = new JpegExif.Tags();
        t.orientation = exifOrientation();
        t.make = android.os.Build.MANUFACTURER;
        t.model = android.os.Build.MODEL;
        t.software = App.TITLE + " (HDR burst, " + n + " frames)";
        t.dateTime = new java.text.SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(new java.util.Date());
        t.description = String.format(Locale.US, App.TITLE + " HDR burst #%d, %s, aspect %s", seq, name, PhotoCapture.ASPECTS[aspect]);
        Long et = r.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        Integer iso = r.get(CaptureResult.SENSOR_SENSITIVITY);
        Float fn = r.get(CaptureResult.LENS_APERTURE);
        Float fl = r.get(CaptureResult.LENS_FOCAL_LENGTH);
        if (et != null) t.exposureNs = et;
        if (iso != null) t.iso = iso;
        if (fn != null) t.fNumber = fn;
        if (fl != null) t.focal = fl;
        return t;
    }

    /** Master-time error of the reference frame (closest to T), or MIN_VALUE. */
    long refErrorNs() {
        long best = Long.MIN_VALUE;
        for (long tm : masters) {
            if (best == Long.MIN_VALUE || Math.abs(tm - targetMaster) < Math.abs(best)) best = tm - targetMaster;
        }
        return best;
    }

    static void appendResult(StringBuilder m, CaptureResult r) {
        if (r == null) {
            m.append(",,,,,");
            return;
        }
        Long et = r.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        Integer iso = r.get(CaptureResult.SENSOR_SENSITIVITY);
        android.hardware.camera2.params.RggbChannelVector g = r.get(CaptureResult.COLOR_CORRECTION_GAINS);
        android.hardware.camera2.params.ColorSpaceTransform t = r.get(CaptureResult.COLOR_CORRECTION_TRANSFORM);
        float[] black = r.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL);
        m.append(',').append(et).append(',').append(iso).append(',');
        if (g != null) m.append(String.format(Locale.US, "%.4f;%.4f;%.4f;%.4f", g.getRed(), g.getGreenEven(),
                g.getGreenOdd(), g.getBlue()));
        m.append(',');
        if (t != null) {
            for (int i = 0; i < 9; i++) {
                if (i > 0) m.append(';');
                m.append(String.format(Locale.US, "%.4f", t.getElement(i % 3, i / 3).floatValue()));
            }
        }
        m.append(',');
        if (black != null) {
            for (int i = 0; i < black.length; i++) {
                if (i > 0) m.append(';');
                m.append(String.format(Locale.US, "%.1f", black[i]));
            }
        }
    }
}
