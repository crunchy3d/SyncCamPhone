package com.crunchy3d.synccamphone;

import android.annotation.SuppressLint;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.media.Image;
import android.media.ImageReader;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.view.Surface;
import android.view.TextureView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Continuous manual-exposure camera stream with a fixed frame duration, plus single-frame
 * duration steps for phase steering. All camera work runs on one background thread; frame
 * callbacks are delivered on that thread.
 */
final class SyncCamera {

    interface FrameListener {
        /** timestampNs = SENSOR_TIMESTAMP (elapsedRealtime base), tag = "R" or step tag. */
        void onFrame(long timestampNs, String tag);
    }

    /** Optional per-frame image analysis (small YUV stream) and per-frame result data. */
    interface Analyzer {
        void onImage(Image img);                 // analyzer thread; image closed by the caller
        void onResult(long tsLocal, long exposureNs, long skewNs, long durationNs);  // camera thread
    }

    static final int ANALYSIS_WIDTH = 640;
    static final String VIDEO_SUFFIX = "+v";   // request tag suffix: frame goes to the encoder

    static final class Settings {
        final long periodNs, exposureNs;
        final int iso;
        final int videoHeight;                // encoder size: 1080 or 2160 (16:9)
        final boolean photoMode;              // full-resolution JPEG stream instead of the encoder
        final int photoFormat;                // PhotoCapture.FORMATS: 0 JPEG, 1 RAW, 2 RAW+JPEG, 3 HDR burst
        final boolean appJpeg;                // JPEG made in the app from full-res YUV (camera JPEG stalls)
        final int tone;                       // TONES: 0 camera standard, 1 soft, 2 strong highlight roll-off
        // the small YUV analysis stream only for the LED test (power: an unused stream at 30 fps)
        boolean analysis;
        // lens (Lenses): camera ID + zoom ratio (< 1 = ultra-wide inside a logical camera)
        String cameraId = "0";
        float zoom = 1f;
        // V0.204 dev02 (fix B): RAW stream from this physical sensor of the logical camera (wide / tele lens),
        // null = the logical camera's RAW (= main sensor)
        String rawPhysId;
        // V0.204 dev03b: the selected lens's kind (Lenses.MAIN / WIDE / TELE ...): distortion is corrected only
        // for the ultra-wide (not part of sameSession: a lens change always changes cameraId / zoom / rawPhysId)
        int lensKind = -1;

        Settings(long periodNs, long exposureNs, int iso, int videoHeight, boolean photoMode, int photoFormat,
                 boolean appJpeg, int tone) {
            this.tone = tone;
            this.periodNs = periodNs;
            this.exposureNs = exposureNs;
            this.iso = iso;
            this.videoHeight = videoHeight;
            this.photoMode = photoMode;
            this.photoFormat = photoFormat;
            this.appJpeg = appJpeg;
        }

        boolean jpeg() {
            return photoFormat == 0 || photoFormat == 2;
        }

        boolean raw() {
            return photoFormat != 0;
        }

        /** HDR burst: RAW stream all the time, zero shutter lag (PhotoBurst). */
        boolean burst() {
            return photoMode && photoFormat == 3;
        }

        boolean same(Settings o) {
            return sameSession(o) && o.exposureNs == exposureNs && o.iso == iso && o.tone == tone;
        }

        /** Same camera session (exposure and ISO only change the requests, no restart). */
        boolean sameSession(Settings o) {
            return o != null && o.periodNs == periodNs && o.videoHeight == videoHeight && o.photoMode == photoMode
                    && o.analysis == analysis && o.cameraId.equals(cameraId) && o.zoom == zoom
                    && java.util.Objects.equals(o.rawPhysId, rawPhysId)
                    && (!photoMode || (o.photoFormat == photoFormat && o.appJpeg == appJpeg));
        }
    }

    private final CameraManager cm;
    private final String cameraId;

    String cameraId() {
        return cameraId;
    }
    private final TextureView view;
    private final FrameListener listener;

    private final HandlerThread thread;
    private final Handler handler;
    private final HandlerThread analysisThread;
    private final Handler analysisHandler;
    volatile Analyzer analyzer;
    private CameraCharacteristics chars;
    // V0.204 dev02: characteristics of the sensor delivering the RAW stream (= chars unless a physical RAW stream)
    private CameraCharacteristics rawChars;
    private volatile String rawPhysInUse;     // the physical RAW sensor of the running session, or null
    private CameraDevice device;
    private CameraCaptureSession session;
    private Surface surface;
    private ImageReader reader;
    private Size size, analysisSize, videoSize;
    private volatile long videoMinFrameDurationNs;
    private VideoRecorder recorder;           // persistent encoder surface, kept across sessions
    private volatile boolean recording;       // requests target the encoder (camera thread writes)
    private ImageReader jpegReader;           // photo mode: full-resolution JPEG stream
    private ImageReader rawReader;            // photo mode: RAW_SENSOR stream (DNG)
    private final PhotoBurst.Ring ring = new PhotoBurst.Ring();          // photo thread
    private final PhotoBurst.Results burstResults = new PhotoBurst.Results();
    private volatile PhotoBurst burst;        // burst being collected
    private volatile boolean burstWriting;    // burst being merged / written: do not refill the ring
    private volatile AstroCapture astro;      // astro series being captured
    volatile boolean statsWanted;             // AE is running: RAW statistics often
    private volatile long astroSubmitNs;      // local time the astro requests were queued (0 = not yet)
    // After the preview stream stops, the Pixel 7a and 4 run one hidden frame with the settings of
    // the FIRST new request (balcony tests 2026-11-16: +16 s after the first long frame, both when
    // all frames were queued at once and when requested one by one). So a short lead-in frame
    // (tag "W", discarded) goes first; all frames are queued at once (no gaps between them).
    static final long ASTRO_LEAD_NS = 200_000_000L;
    // SYNCHRONISED START (stereo, 2026-11-17: the phones started 12-23 ms apart - a car moves 17-32
    // cm in that time, more than the stereo base): the shortest frames go FIRST and must start at
    // the same master time T on all phones. The HAL does not keep the requested frame length (the
    // time between exposure starts is "exposure + a gap" that it chooses), so it is MEASURED: two
    // identical lead-in frames W0, W1 give the gap; when W1 starts, a spacer W2 is queued whose
    // exposure makes the first frame start at T, then all frames. A remaining model error is the
    // same on phones of the same model (cancels in stereo).
    // T = start + this. 1 s was too short (balcony test 2026-11-17: the HAL made each 0.2 s lead-in frame
    // 440 ms long and started ~0.35 s after the request -> spacer -0.5 s, both phones fell back, 40 ms
    // apart); with 2.5 s the spacer is ~1 s on both phones (a timing-model error then is the same on
    // both and cancels in the stereo pair)
    static final long ASTRO_SYNC_NS = 2_500_000_000L;
    static final long ASTRO_SPACER_MIN_NS = 5_000_000L, ASTRO_SPACER_MAX_NS = 3_000_000_000L;
    private AstroCapture astroPending;        // camera thread: waiting for W0 / W1 to start
    // the countdown on the screen: the series from its start until 5 s after the result
    private volatile AstroCapture astroUi;
    private volatile long astroUiDoneMs;      // elapsedRealtime of the result (0 = not yet)
    private long astroW0Ts, astroT;
    private long[] astroE;
    private int[] astroS;
    private volatile android.hardware.camera2.params.ColorSpaceTransform appliedXform;
    /** Start of an astro series this long after the press (the tap must not shake the phone). */
    static final long ASTRO_DELAY_NS = 2_000_000_000L;
    volatile boolean keepBurstFrames;         // also save the 8 single DNGs (PC comparison)
    volatile boolean burstDng = true;         // V0.203 dev08: HDR+ / Astro save the merged DNG ("Save DNG")
    // HDR plan of the next burst (from the master's state): mode (PhotoBurst.MODE_*), longer frames
    volatile int hdrMode = PhotoBurst.MODE_AUTO;
    volatile int nightOut = -1;               // night mode of JPEG / RAW: which files the burst saves
    volatile long[] planExp = new long[0];
    volatile int[] planIso = new int[0];
    volatile boolean natural;
    volatile int brightness;

    /** Stereo: the master's rendering of a burst (publish on the master, await on a camera). */
    interface ToneBus {
        void publish(int seq, String tone);

        String await(int seq, long timeoutMs);

        /** V0.203 dev17: the early part (master: send before its fusion). */
        default void publishEarly(int seq, String tone) {
        }

        /** V0.203 dev17: camera - "E" + early part, or the full Tone (older master), or null. */
        default String awaitEarly(int seq, long timeoutMs) {
            return await(seq, timeoutMs);
        }

        /** V0.203 dev05: the master's black point level (master: send; camera: wait, -1 = none). */
        default void publishBlack(int seq, int level) {
        }

        default int awaitBlack(int seq, long timeoutMs) {
            return -1;
        }

        /** V0.210 dev07 (#68i-b): now in the master's clock (ns), MIN_VALUE = unknown. */
        default long masterNowNs() {
            return Long.MIN_VALUE;
        }

        /** V0.210 dev07 (#68i-b): master - when the early part left; camera - when it arrived (master clock, ns). */
        default long earlyNetNs() {
            return Long.MIN_VALUE;
        }
    }

    volatile ToneBus toneBus;
    volatile int toneRole;                    // 0 alone, 1 publish (master), 2 wait for the master

    /** Plan "exp:iso;exp:iso" (ns, ISO) or "-" -> the two arrays. */
    void setPlan(String s) {
        if (s == null || s.equals("-") || s.isEmpty()) {
            planExp = new long[0];
            planIso = new int[0];
            return;
        }
        String[] p = s.split(";");
        long[] e = new long[p.length];
        int[] i = new int[p.length];
        for (int k = 0; k < p.length; k++) {
            String[] f = p[k].split(":");
            e[k] = Long.parseLong(f[0]);
            i[k] = Integer.parseInt(f[1]);
        }
        planIso = i;
        planExp = e;
    }

    private ImageReader yuvReader;            // photo mode, in-app JPEG: full-resolution YUV stream
    private Size jpegSize, rawSize, yuvSize;
    private volatile boolean jpegStalls;      // the camera's full-size JPEG has a stall (Pixel 4)
    private volatile boolean appJpegAuto;     // in-app JPEG because every camera JPEG size stalls

    /** Photo stream size while streaming in photo mode, else null (for display). */
    Size photoStreamSize() {
        Settings a = active;
        return a != null && a.photoMode ? photoSize() : null;
    }

    /** Size of the photo stream that gives the JPEG (camera JPEG or full-res YUV), else RAW. */
    private Size photoSize() {
        return yuvReader != null ? yuvSize : jpegReader != null ? jpegSize : rawSize;
    }
    private volatile long jpegMinFrameDurationNs;
    private volatile PhotoCapture photo;      // photo window in progress
    private volatile boolean photoWindow;     // requests target the JPEG stream
    private final HandlerThread photoThread;
    private final Handler photoHandler;
    volatile String photoStatus = "";
    volatile android.graphics.Bitmap lastThumb;   // upright thumbnail of the last saved JPEG
    volatile android.net.Uri lastJpeg;            // that JPEG (set before lastThumb)
    volatile int lastPhotoSeq = -1;
    volatile long lastPhotoErrNs;
    private Range<Integer> fpsRange;
    private boolean afContinuous;
    private boolean afAuto;                   // the lens can focus (the front camera may be fixed focus)

    /** The lens' zoom ratio on every request (ultra-wide inside the logical camera: 0.53 on the 7a). */
    private void applyZoom(CaptureRequest.Builder b) {
        Settings s = active != null ? active : settings;
        if (s != null && s.zoom != 1f && android.os.Build.VERSION.SDK_INT >= 30) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, s.zoom);
        }
    }

    private volatile Settings settings;       // requested
    private volatile Settings active;         // currently streaming
    private volatile long minFrameDurationNs;
    private volatile String status = "idle";
    private int stepCounter;
    private int generation;                   // invalidates callbacks of closed sessions

    // Watchdog (2026-11-28, Pixel 10 Pro: after an HDR burst the camera was closed and never reopened):
    // if the camera should run but no frame arrived for a while, open it again. Logs go to logcat "SyncCamera".
    static final String TAG = "SyncCamera";
    private static final long WATCHDOG_MS = 3000;
    private volatile long lastFrameMs = SystemClock.elapsedRealtime();
    private volatile boolean paused;
    private final Runnable watchdog = new Runnable() {
        @Override public void run() {
            long now = SystemClock.elapsedRealtime();
            Settings s = settings;
            long limit = s == null ? WATCHDOG_MS : Math.max(WATCHDOG_MS, 3 * s.periodNs / 1_000_000L);
            if (s != null && !paused && !recording && astro == null && astroPending == null
                    && now - lastFrameMs > limit) {
                Log.w(TAG, "watchdog: no frame for " + (now - lastFrameMs) + " ms (status '" + status
                        + "', active " + (active != null) + ") -> reopen");
                status = "camera restarted (no frames)";
                reopen();
            }
            handler.postDelayed(this, 1000);
        }
    };

    SyncCamera(CameraManager cm, String cameraId, TextureView view, FrameListener listener) {
        this.cm = cm;
        this.cameraId = cameraId;
        this.view = view;
        this.listener = listener;
        thread = new HandlerThread("SyncCamera");
        thread.start();
        handler = new Handler(thread.getLooper());
        analysisThread = new HandlerThread("SyncCameraAnalysis");
        analysisThread.start();
        analysisHandler = new Handler(analysisThread.getLooper());
        photoThread = new HandlerThread("SyncCameraPhoto");
        photoThread.start();
        photoHandler = new Handler(photoThread.getLooper());
        handler.postDelayed(watchdog, 1000);
        // After the app was in the background Android gives the preview a new SurfaceTexture; the
        // running session still draws into the old one (frozen preview): reopen with the new one.
        view.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                handler.post(() -> {
                    // not during a recording (that would end the file): reopen after its end
                    if (settings == null || surface == null) return;
                    if (recording) reopenAfterRecording = true;
                    else reopen();
                });
            }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
            }
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                return true;
            }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture st) {
            }
        });
    }

    // ------------------------------------------------------------------ photo

    /**
     * Takes a synchronized photo: the JPEG stream is on for the frames around master time T and the
     * frame closest to T is saved. Only in photo mode.
     */
    void takePhoto(android.content.Context ctx, String name, String info, int seq, long targetMaster,
                   LedCapture.Clock clock, int deviceDegrees, int aspect) {
        // open the JPEG window only ~0.2 s before T (16 MP JPEGs are heavy: keep it to ~8 frames)
        long nowLocal = android.os.SystemClock.elapsedRealtimeNanos();
        long nowMaster = clock.toMaster(nowLocal);
        long delayMs = nowMaster == Long.MIN_VALUE ? 0
                : Math.max(0, (targetMaster - nowMaster) / 1_000_000L - 200);
        Settings ab = active;
        if (ab != null && ab.burst()) {
            // zero shutter lag: T may already be in the past; the ring has the frames before it
            final int rot = rotationFor(deviceDegrees);
            if (hdrMode == PhotoBurst.MODE_ASTRO) {
                photoHandler.post(() -> startAstro(ctx, name, info, seq, targetMaster, clock, rot, aspect));
                return;
            }
            // dev02b: the HDR+ long block is requested HERE, straight on the camera thread (#144: through the photo
            // queue the CONTROL's request came at T + 5.2 periods, the CAMERA's at T + 2.8 -> 2 frames apart)
            final long[] longAt = {0};
            final long pressLocal = nowLocal;
            final int mdNow = hdrMode;
            final long[] peNow = mdNow == PhotoBurst.MODE_SINGLE ? new long[0] : resolveLong(planExp, ab);
            final int[] piNow = mdNow == PhotoBurst.MODE_SINGLE ? new int[0] : planIso;
            final boolean plusLongNow = mdNow == PhotoBurst.MODE_PLUS && hasLong(peNow, ab) && rawReader != null
                    && !burstBusy();
            final int subSlot = LongCal.submitSlot();                // dev12: S0 + latMax - own latency
            if (plusLongNow) {
                stepHoldUntilNs = nowLocal + 20_000_000_000L;        // dev11: released when the burst is complete
                submitPlusLong(Math.min(ab.exposureNs, ab.periodNs - EXPOSURE_MARGIN_NS), ab.iso, peNow, piNow,
                        targetMaster, clock, ab.periodNs, longAt, subSlot);
            }
            photoHandler.post(() -> {
                final long burstLocal = SystemClock.elapsedRealtimeNanos();
                if (rawReader == null || burst != null || burstWriting || astro != null) {
                    photoStatus = "burst #" + seq + ": " + (rawReader == null ? "no RAW stream" : "busy");
                    if (rawReader == null) photoFailed(seq);
                    return;
                }
                final int md = mdNow;
                // V0.207 dev06 (L1): "-k" = a long frame of k stream periods -> this phone's exposure (dev02b: resolved
                // at the press, the same arrays as the requests)
                final long[] pe = peNow;
                final boolean plusLong = plusLongNow;
                final int[] pi = piNow;
                StringBuilder pl = new StringBuilder();
                for (int j = 0; j < pe.length; j++) pl.append(String.format(Locale.US, " + 1/%.0f s ISO %d", 1e9 / pe[j], pi[j]));
                PhotoBurst b = new PhotoBurst(ctx, name, info + ", " + rawSize + ", " + PhotoBurst.MODES[md] + pl + ", " + focusInfo(),
                        seq, targetMaster, ab.periodNs, clock, rawCh(), burstResults, rot, aspect, md, pe, pi, natural);
                b.brightness = brightness;
                b.outFormat = nightOut;
                b.keepFrames = keepBurstFrames || plusLong;   // dev06 (L1): the frames for the bench
                b.dngOut = burstDng;
                b.toneBus = toneBus;
                b.toneRole = toneRole;
                b.shortExpNs = Math.min(ab.exposureNs, ab.periodNs - EXPOSURE_MARGIN_NS);
                b.shortIso = ab.iso;
                b.longSubmitRef = longAt;                   // dev02b: requested at the press (above)
                b.longSubmitSlot = subSlot;                 // dev12
                b.pressLocalNs = pressLocal;
                b.burstLocalNs = burstLocal;
                b.takeFromRing(ring);
                burst = b;
                burstUi = b;
                burstUiDoneMs = 0;
                if (plusLong) {
                    // (requested above)
                } else if (pe.length > 0) {
                    // the longer frames: RAW only (the preview keeps its brightness), same frame duration
                    // (the timing grid is not disturbed), queued right after the press, the whole plan
                    // repeated so that every phone gets a matching frame in the agreed slots
                    // requested at the same MASTER time on every phone (the master handles the
                    // press at once, a camera ~30-60 ms later: requesting at once put their frames
                    // into different slots) -> identical pipelines give identical slots
                    long nowM = clock.toMaster(android.os.SystemClock.elapsedRealtimeNanos());
                    long waitMs = nowM == Long.MIN_VALUE ? 0
                            : Math.max(0, (targetMaster + Math.round(PhotoBurst.SUBMIT_AT * ab.periodNs) - nowM) / 1_000_000L);
                    handler.postDelayed(() -> {
                        Settings a = active;
                        if (a == null || session == null || rawReader == null) return;
                        try {
                            // each entry REPEAT times in a row; a run of identical (averaging) frames as one
                            // block of run + REPEAT - 1 requests (the same slot safety, little extra time)
                            for (int[] run : PhotoBurst.requestRuns(pe, pi)) {
                                int j = run[0];
                                // item 34: frames like the stream's (Night / noise averaging) come from it
                                if (PhotoBurst.sameAsStream(pe[j], pi[j], b.shortExpNs, b.shortIso)) continue;
                                for (int r = 0; r < run[1]; r++) {
                                    session.capture(buildRequest(a, a.periodNs, "L" + j, pe[j], pi[j]), callback, handler);
                                }
                            }
                        } catch (Exception ignored) {
                        }
                    }, waitMs);
                }
                if (LATENCY_PROBE) startLatencyProbe(ctx, seq, targetMaster, clock, ab.periodNs);
                photoStatus = "burst #" + seq + "...";
                checkBurst(b);
            });
            return;
        }
        handler.postDelayed(() -> {
            Settings a = active;
            if (a != null && a.photoMode && a.jpeg() && jpegReader == null && yuvReader == null
                    && rawReader == null && jpegStalls) {
                photoStatus = "photo #" + seq + ": camera JPEG stalls - Settings > Advanced > Photo JPEG: app";
                photoFailed(seq);
                return;
            }
            if (photo != null) {                          // dev09: was reported as "not in photo mode"
                photoStatus = "photo #" + seq + ": busy (previous photo still being saved)";
                return;
            }
            if (a == null || !a.photoMode || (jpegReader == null && rawReader == null && yuvReader == null)
                    || session == null) {
                photoStatus = "photo #" + seq + ": not in photo mode";
                photoFailed(seq);
                return;
            }
            photoRotation = rotationFor(deviceDegrees);
            photo = new PhotoCapture(ctx, name, info + ", " + photoSize()
                    + ", " + PhotoCapture.FORMATS[a.photoFormat] + (yuvReader != null ? " (in-app JPEG)" : "")
                    + "\n" + wbInfo() + "\n" + focusInfo(),
                    seq, targetMaster, clock, aspect);
            photo.setRaw(rawCh(), photoRotation);
            photoWindow = true;
            photoStatus = "photo #" + seq + "...";
            try {
                session.setRepeatingRequest(buildRequest(a, a.periodNs, "R"), callback, handler);
            } catch (Exception e) {
                endPhotoWindow();
            }
        }, delayMs);
    }

    // ------------------------------------------------------------------ astro

    /**
     * Photo thread: an astro series. The repeating preview stops at the common start time
     * (master time T + ASTRO_DELAY_NS on every phone), the planned frames are queued back to back
     * (each phone clamps the exposure to its own maximum: Pixel 7a 16 s, Pixel 4 10.2 s), the
     * preview shows each long frame as it comes ("post-shutter viewfinder"), then the preview
     * stream resumes.
     */
    private void startAstro(android.content.Context ctx, String name, String info, int seq, long targetMaster,
                            LedCapture.Clock clock, int rot, int aspect) {
        if (rawReader == null || burst != null || burstWriting || astro != null) {
            photoStatus = "astro #" + seq + ": " + (rawReader == null ? "no RAW stream" : "busy");
            return;
        }
        MergeCore.nightLook = false;
        MergeCore.plusMode = false;
        long[] pe = planExp;
        int[] pi = planIso;
        if (pe.length == 0) {
            photoStatus = "astro #" + seq + ": no plan (press AE first)";
            return;
        }
        Range<Long> er = rawCh().get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        Range<Integer> ir = rawCh().get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        long[] e = new long[pe.length];
        int[] s = new int[pe.length];
        StringBuilder pl = new StringBuilder();
        // V0.205 dev04 (item 2, timing test D: a 16 s frame + 50 ms was cut to the camera's 16.033 s frame limit, the
        // closed loop could not change it): exposure <= max frame duration - frame pad - loop range
        Long maxFd = rawCh().get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION);
        long expCap = maxFd != null && maxFd > 1_000_000_000L ? maxFd - ASTRO_FRAME_PAD_NS - ASTRO_LOOP_MAX_NS : Long.MAX_VALUE;
        String capNote = "";
        for (int j = 0; j < pe.length; j++) {
            e[j] = er != null ? Math.max(er.getLower(), Math.min(er.getUpper(), pe[j])) : pe[j];
            if (e[j] > expCap) {
                capNote = String.format(Locale.US, " (exposures capped at %.3f s: frame limit %.3f s)", expCap / 1e9, maxFd / 1e9);
                e[j] = expCap;
            }
            s[j] = ir != null ? Math.max(ir.getLower(), Math.min(ir.getUpper(), pi[j])) : pi[j];
            pl.append(String.format(Locale.US, " %.3gs/%d", e[j] / 1e9, s[j]));
        }
        // shortest first: the fast frames are the ones that must be synchronised (moving lights)
        for (int a = 1; a < e.length; a++) {
            for (int b = a; b > 0 && e[b] < e[b - 1]; b--) {
                long te = e[b]; e[b] = e[b - 1]; e[b - 1] = te;
                int ts2 = s[b]; s[b] = s[b - 1]; s[b - 1] = ts2;
            }
        }
        pl.setLength(0);
        for (int j = 0; j < e.length; j++) pl.append(String.format(Locale.US, " %.3gs/%d", e[j] / 1e9, s[j]));
        prefCtx = ctx.getApplicationContext();
        ring.clear();                           // buffers free for the series
        long start = targetMaster + ASTRO_DELAY_NS;
        final long syncT = start + ASTRO_SYNC_NS;
        // (target in the info file = T: "master-target_us" of the first frame = its start error)
        AstroCapture as = new AstroCapture(ctx, name, info + ", " + rawSize + ", Astro" + pl + capNote, seq, syncT, e, s,
                clock, rawCh(), burstResults, rot, aspect, brightness);
        as.onComplete = () -> photoHandler.post(() -> completeAstro(as));
        as.toneBus = toneBus;
        as.toneRole = toneRole;
        as.saveDng = burstDng;
        astroSubmitNs = 0;
        astro = as;
        astroUiDoneMs = 0;
        astroUi = as;
        // V0.205 dev04 (item 1, #115: with the 1/4 s Astro focusing preview the lead frames started 0.65 s later
        // -> spacer 0.54 s, outside the measured rule, first frames 1.8 / 2.0 s late): during the wait the preview
        // runs 1/30 s frames, so the pipeline is short when the lead frames are queued (spacer ~1.05 s as #113)
        handler.post(() -> {
            Settings fa = active;
            if (session == null || fa == null || astro != as) return;
            try {
                session.setRepeatingRequest(buildRequest(fa, ASTRO_FAST_PREVIEW_NS, "R"), callback, handler);
            } catch (Exception ignored) {
                // the series starts anyway
            }
        });
        photoStatus = String.format(Locale.US, "astro #%d: %d frames, starting...", seq, e.length);
        long nowM = clock.toMaster(android.os.SystemClock.elapsedRealtimeNanos());
        long waitMs = nowM == Long.MIN_VALUE ? ASTRO_DELAY_NS / 1_000_000L
                : Math.max(0, (start - nowM) / 1_000_000L);
        handler.postDelayed(() -> {
            Settings a = active;
            if (as.finished) return;                     // stopped by the user before the start
            if (a == null || session == null || rawReader == null || astro != as) {
                abortAstro(as, "camera not ready");
                return;
            }
            try {
                session.stopRepeating();
                astroSubmitNs = android.os.SystemClock.elapsedRealtimeNanos();
                astroPending = as;
                astroW0Ts = 0;
                astroT = syncT;
                astroE = e;
                astroS = s;
                session.capture(buildAstroRequest(ASTRO_LEAD_NS, s[0], "W0"), callback, handler);
                session.capture(buildAstroRequest(ASTRO_LEAD_NS, s[0], "W1"), callback, handler);
                // safety: no start report of W1 -> the frames go anyway (not synchronised)
                handler.postDelayed(() -> astroQueueFrames(as, -1, "start sync FAILED (no start report): not synchronised", null),
                        3000);
                photoStatus = String.format(Locale.US, "astro #%d: %d frames running (about %.0f s)", seq, e.length,
                        (as.deadlineMs - 30_000L - android.os.SystemClock.elapsedRealtime()) / 1e3);
            } catch (Exception ex) {
                abortAstro(as, ex.getMessage());
                return;
            }
            // safety: frames lost -> finish at the deadline anyway
            photoHandler.postDelayed(() -> {
                if (astro == as) completeAstro(as);
            }, Math.max(0, as.deadlineMs - android.os.SystemClock.elapsedRealtime()));
        }, waitMs);
    }

    /** Camera thread: a lead-in frame started (sensor time ts). */
    private void astroLeadStarted(String tag, long ts) {
        AstroCapture as = astroPending;
        if (as == null || astro != as) return;
        if ("W0".equals(tag)) {
            astroW0Ts = ts;
            return;
        }
        long tm = as.clock.toMaster(ts);
        if (astroW0Ts == 0 || tm == Long.MIN_VALUE) {
            astroQueueFrames(as, -1, "start sync FAILED (no W0 start / no clock): not synchronised", null);
            return;
        }
        long p = ts - astroW0Ts;                 // W period: exposure start to exposure start
        long gap = p - ASTRO_LEAD_NS;            // the HAL's gap after an exposure
        AstroRule rule = astroRule();
        if (rule != null) {
            // V0.205 dev02 (item 1): the MEASURED start rule (Probe "Astro start-timing test", 2026-12-12, both
            // 7a): W2 starts p + d after W1 (d = -19.3 ms), the first frame a*spacer + b after W2 starts
            // (a = 1.25..1.26, b = -29..-38 ms, rms 0.14..0.44 ms). #113's 5.5 ms came from the old model:
            // its spacers differed by 19 ms and the camera stretches a spacer by a = 1.25 (0.25 * 19 = 4.7 ms).
            // (dev02: the target was "first frame ENDS at T" - wrong for a long first frame, see below)
            // dev02a (#114: a 16 s first frame put the target 16 s in the past): the first frame STARTS at T (the
            // same plan on all phones -> same ends too)
            long w2 = tm + p + rule.dNs;
            // dev03 (item 3, #115: a 16 s first frame started 1.8 / 2.0 s late, 203 ms apart - the rule holds only
            // for a SHORT frame after the spacer): a long first frame gets a short sync frame Z before it (1/30 s,
            // not used); the rule puts Z's start at T - its frame, the first frame follows at about T
            astroUseZ = astroE[0] > ASTRO_Z_LIMIT_NS;
            String key = "r" + astroKey() + (astroUseZ ? "_z" : "");
            long corr = astroCorrNs(key);
            long zLead = astroUseZ ? astroZDur() : 0;
            long spacer = Math.round((astroT - zLead - corr - w2 - rule.bNs) / rule.a);
            if (spacer < ASTRO_SPACER_MIN_NS || spacer > ASTRO_SPACER_MAX_NS) {
                astroQueueFrames(as, -1, String.format(Locale.US,
                        "start sync FAILED (spacer %.1f ms out of range, W period %.3f ms): not synchronised",
                        spacer / 1e6, p / 1e6), null);
                return;
            }
            as.syncOk = true;
            as.corrKey = key;
            astroQueueFrames(as, spacer, String.format(Locale.US,
                    "start sync (rule %s: a %.4f, b %.2f ms, d %.2f ms): W period %.3f ms, spacer %.3f ms "
                            + "(phone correction %.3f ms)%s%s -> first frame starts at T",
                    rule.src, rule.a, rule.bNs / 1e6, rule.dNs / 1e6, p / 1e6, spacer / 1e6, corr / 1e6,
                    astroUseZ ? String.format(Locale.US, ", sync frame Z 1/30 s (%.1f ms) before the long first frame",
                            zLead / 1e6) : "",
                    spacer < ASTRO_RULE_SPACER_MIN_NS || spacer > ASTRO_RULE_SPACER_MAX_NS
                            ? ", WARNING spacer outside the measured range 950-1320 ms" : ""), rule);
            return;
        }
        long w2 = tm + p;                        // master time W2 will start
        // this phone's own correction, learned from its previous series (the camera adds a phone-
        // specific pause after the spacer: 0.4 ms on one Pixel 7a, 5-7 ms on the other, 2026-11-17)
        astroUseZ = astroE[0] > ASTRO_Z_LIMIT_NS;                // dev03: sync frame, as above
        String okey = astroKey() + (astroUseZ ? "_z" : "");
        long corr = astroCorrNs(okey);
        long spacer = astroT - (astroUseZ ? astroZDur() : 0) - w2 - gap - corr;  // W2 exposure: the first frame starts at T
        if (spacer < ASTRO_SPACER_MIN_NS || spacer > ASTRO_SPACER_MAX_NS) {
            astroQueueFrames(as, -1, String.format(Locale.US,
                    "start sync FAILED (spacer %.1f ms out of range, W period %.3f ms): not synchronised",
                    spacer / 1e6, p / 1e6), null);
            return;
        }
        as.syncOk = true;
        as.corrKey = okey;
        astroQueueFrames(as, spacer, String.format(Locale.US,
                "start sync: W period %.3f ms (gap %.3f ms), spacer %.3f ms (phone correction %.3f ms) -> first frame at T",
                p / 1e6, gap / 1e6, spacer / 1e6, corr / 1e6)
                + (astroUseZ ? ", sync frame Z 1/30 s before the long first frame" : ""), null);
    }

    static final long ASTRO_FAST_PREVIEW_NS = 33_333_333L;
    // dev04: the rule (with the sync frame) was measured for spacers 1.0 - 1.32 s (0.5 s: +130 ms off)
    static final long ASTRO_RULE_SPACER_MIN_NS = 950_000_000L, ASTRO_RULE_SPACER_MAX_NS = 1_320_000_000L;
    // dev04 (item 3, test D): a frame-duration change moves the next start 1.0x when the next frame has the same
    // exposure (4 s frames: 0.98 / 1.06 / 0.81 / 1.03); the saved gain (test C, 2.0) is for an exposure change
    static final double ASTRO_LOOP_GAIN_SAME = 1.0;

    // dev03 (item 3): a first frame longer than this gets the short sync frame Z after the spacer
    static final long ASTRO_Z_LIMIT_NS = 500_000_000L, ASTRO_Z_NS = 33_333_333L;
    private boolean astroUseZ;                 // camera thread: this series has the sync frame

    /** The sync frame's duration (as the timing test's first frame: 1/30 s, frame = max(min frame, + 20 ms)). */
    private long astroZDur() {
        return Math.max(minFrameDurationNs, ASTRO_Z_NS + ASTRO_PAD_NS);
    }

    /**
     * V0.205 dev02: the measured astro start rule of this phone (Probe "Astro start-timing test" saves it, prefs
     * "astroSync"), else the Pixel 7a default (both 7a, 2026-12-12), else null (other models: the old model).
     */
    static final class AstroRule {
        final double a, gain;            // spacer stretch; closed loop: start shift per frame-duration change
        final long bNs, dNs;             // first frame start = W2 start + a * spacer + b; W2 start = W1 start + p + d
        final String src;

        AstroRule(double a, long bNs, long dNs, double gain, String src) {
            this.a = a;
            this.bNs = bNs;
            this.dNs = dNs;
            this.gain = gain;
            this.src = src;
        }
    }

    static final double ASTRO_7A_A = 1.255, ASTRO_LOOP_GAIN = 2.0;
    static final long ASTRO_7A_B_NS = -33_600_000L, ASTRO_7A_D_NS = -19_300_000L;

    private AstroRule astroRule() {
        if (prefCtx != null) {
            android.content.SharedPreferences sp = prefCtx.getSharedPreferences("astroSync", android.content.Context.MODE_PRIVATE);
            if (sp.contains("ruleA")) {
                return new AstroRule(sp.getFloat("ruleA", 1f), sp.getLong("ruleBNs", 0), sp.getLong("ruleDNs", 0),
                        sp.getFloat("loopGain", (float) ASTRO_LOOP_GAIN), "measured");
            }
        }
        if ("Pixel 7a".equals(android.os.Build.MODEL)) {
            return new AstroRule(ASTRO_7A_A, ASTRO_7A_B_NS, ASTRO_7A_D_NS, ASTRO_LOOP_GAIN, "Pixel 7a default");
        }
        return null;
    }

    // V0.205 dev02 (item 2, user: "can they compensate for it during the procedure?"): CLOSED LOOP. The frames
    // are queued one by one (each when the frame two before starts - start-timing test variant C: all frames
    // came on time, and a frame-duration change of x moved the next start by gain * x, gain 2.0). Every frame
    // start is compared with the nominal schedule (first frame ends at T, then each frame's duration); the
    // error is removed through the duration of the next frame still to be queued. The camera's pause at an
    // exposure change is not known, but it is the same on phones of the same model (variants A/C): there
    // the error is carried over; frames with the same exposure measure it again (jitter, drift, rule error).
    static final long ASTRO_LOOP_AHEAD_NS = 400_000_000L;   // a frame is queued at least this long before its start
    static final long ASTRO_LOOP_MAX_NS = 15_000_000L;      // largest start shift per frame
    private volatile AstroCapture astroLoop;   // camera thread: the series under the closed loop
    private int astroLastJ;                    // last frame handled by the loop
    private long[] astroDur, astroCorrL, astroStartM;   // nominal duration (master), start shift applied, start
    private int astroNextQ;                    // next frame to queue
    private long astroErr;                     // start error of the last started frame vs the nominal schedule
    private double astroLoopGain, astroLPerM;
    private final StringBuffer astroLoopLog = new StringBuffer();

    /** Camera thread: spacer W2 (spacerNs, or a plain lead-in when < 0) + the frames (all, or closed loop). */
    private void astroQueueFrames(AstroCapture as, long spacerNs, String note, AstroRule loop) {
        if (astroPending != as || astro != as) return;
        astroPending = null;
        // V0.205 dev01 (item 2, user 2026-12-12): DRIFT COMPENSATION - this phone's clock runs at a slightly
        // different rate than the CONTROL's (#113: 3.8 ppm = 60 us per 16 s frame). The clock fit knows the
        // rate: every frame's duration (not its exposure) is lengthened / shortened so that it lasts the same
        // in master time on all phones
        double lPerM = localPerMaster(as.clock);
        as.syncNote = note + (Double.isNaN(lPerM) ? ", drift: rate unknown (not compensated)"
                : String.format(Locale.US, ", drift %+.2f ppm compensated (%+.1f us per 16 s frame)",
                (lPerM - 1) * 1e6, (lPerM - 1) * 16e9 / 1e3));
        astroLPerM = Double.isNaN(lPerM) ? 1 : lPerM;
        try {
            session.capture(buildAstroRequest(spacerNs > 0 ? spacerNs : ASTRO_LEAD_NS, astroS[0], "W2"), callback, handler);
            if (spacerNs > 0 && astroUseZ) session.capture(buildAstroRequest(ASTRO_Z_NS, astroS[0], "Z"), callback, handler);
            if (loop == null) {
                astroLoop = null;
                for (int j = 0; j < astroE.length; j++) astroQueueOne(j, 0);
                return;
            }
            int n = astroE.length;
            astroLoop = as;
            astroDur = new long[n];
            astroCorrL = new long[n];
            astroStartM = new long[n];
            for (int j = 0; j < n; j++) {
                astroDur[j] = Math.max(minFrameDurationNs, astroE[j] + ASTRO_FRAME_PAD_NS);
                astroStartM[j] = Long.MIN_VALUE;
            }
            astroNextQ = 0;
            astroLastJ = -1;
            astroErr = 0;
            astroLoopGain = loop.gain > 0.5 && loop.gain < 4 ? loop.gain : ASTRO_LOOP_GAIN;
            astroLoopLog.setLength(0);
            astroLoopFill(-1);
        } catch (Exception ex) {
            abortAstro(as, ex.getMessage());
        }
    }

    /** Camera thread: queue frame j with a start shift corrNs (of the NEXT frame) on top of the drift compensation. */
    private void astroQueueOne(int j, long corrNs) throws Exception {
        long dur = Math.max(minFrameDurationNs, astroE[j] + ASTRO_FRAME_PAD_NS);
        long extra = Math.round(dur * (astroLPerM - 1));
        if (corrNs != 0) {
            boolean same = j + 1 < astroE.length && astroE[j + 1] == astroE[j] && astroS[j + 1] == astroS[j];
            double g = same ? ASTRO_LOOP_GAIN_SAME : astroLoop != null ? astroLoopGain : ASTRO_LOOP_GAIN;
            extra += Math.round(corrNs / g);
        }
        session.capture(buildAstroRequest(astroE[j], astroS[j], "A" + j, extra), callback, handler);
    }

    /** Camera thread: frame k started (k = -1: W2 queued) - queue the frames due now, with their corrections. */
    private void astroLoopFill(int k) throws Exception {
        int n = astroE.length;
        while (astroNextQ < n) {
            int q = astroNextQ;
            long ahead = 0;                              // how far ahead q would be when frame k + 1 starts
            for (int i = k + 1; i < q; i++) ahead += astroDur[i];
            if (q > k + 2 && ahead >= ASTRO_LOOP_AHEAD_NS) break;
            long c = 0;
            if (k >= 0 && q < n - 1) {                   // the last frame's duration moves nothing
                long pred = astroErr;                    // predicted error of frame q's start
                for (int i = k; i < q; i++) pred += astroCorrL[i];
                c = Math.max(-ASTRO_LOOP_MAX_NS, Math.min(ASTRO_LOOP_MAX_NS, -pred));
                if (Math.abs(c) < 100_000L) c = 0;       // < 0.1 ms: below the frame jitter
            }
            astroCorrL[q] = c;
            astroQueueOne(q, c);
            astroNextQ = q + 1;
        }
    }

    /** Camera thread: an astro frame started (tMaster = MIN_VALUE: failed / unknown) - closed loop step. */
    private void astroLoopStarted(AstroCapture as, int j, long tMaster) {
        if (astroLoop != as || astro != as || astroE == null || j < 0 || j >= astroE.length) return;
        if (j <= astroLastJ) return;                  // already handled (started, then failed)
        int last = astroLastJ;
        astroLastJ = j;
        String how;
        if (j == 0) {
            if (tMaster == Long.MIN_VALUE) {
                astroErr = 0;
                how = "start unknown";
            } else {
                astroErr = tMaster - astroT;
                how = "vs target";
            }
        } else if (last == j - 1 && tMaster != Long.MIN_VALUE && astroStartM[j - 1] != Long.MIN_VALUE
                && astroE[j] == astroE[j - 1] && astroS[j] == astroS[j - 1]) {
            astroErr += tMaster - astroStartM[j - 1] - astroDur[j - 1];   // same exposure: measured
            how = "measured";
        } else {
            // exposure change (the same on all phones) or a start not reported: carried, with the shifts given
            for (int i = Math.max(0, last); i < j; i++) astroErr += astroCorrL[i];
            how = tMaster == Long.MIN_VALUE ? "start unknown, carried" : "carried";
        }
        astroStartM[j] = tMaster;
        try {
            astroLoopFill(j);
        } catch (Exception ex) {
            abortAstro(as, ex.getMessage());
            return;
        }
        astroLoopLog.append(String.format(Locale.US, " A%d %+.2f (%s)", j, astroErr / 1e6, how));
        int q = astroNextQ - 1;
        if (q > j && astroCorrL[q] != 0 && j >= 0) {
            astroLoopLog.append(String.format(Locale.US, " -> A%d %+.2f", q, astroCorrL[q] / 1e6));
        }
    }

    /** Photo thread: all frames there (or deadline): preview back on, info file written. */
    // SELF-CALIBRATION of the synchronised start (item 8): after a synchronised series the phone knows
    // how far its first frame was from the model (target: its exposure ENDS at T, the same on all
    // phones) and corrects the next spacer by 70 % of that (running average, survives restarts)
    static final double ASTRO_CORR_GAIN = 0.7;
    static final long ASTRO_CORR_MAX_NS = 50_000_000L;   // larger errors: something else went wrong
    private android.content.Context prefCtx;

    /** V0.204 dev02: the astro timing correction per RAW sensor (a physical sensor has its own readout). */
    private String astroKey() {
        String p = rawPhysInUse;
        return p == null ? "corrNs" : "corrNs_" + p;
    }

    /** V0.204 dev02: characteristics of the sensor delivering the RAW frames. */
    private CameraCharacteristics rawCh() {
        CameraCharacteristics c = rawChars;
        return c != null ? c : chars;
    }

    /** V0.204 dev02: the physical RAW sensor of the running session (null = the logical camera / main sensor). */
    String rawSensor() {
        return rawPhysInUse;
    }

    /** V0.204 dev02: the RAW sensor's own capture result (physical stream), else the logical result. */
    @SuppressWarnings("deprecation")
    private CaptureResult rawResult(TotalCaptureResult r) {
        String p = rawPhysInUse;
        if (p == null) return r;
        try {
            java.util.Map<String, CaptureResult> m = r.getPhysicalCameraResults();
            CaptureResult pr = m != null ? m.get(p) : null;
            return pr != null ? pr : r;
        } catch (Exception e) {
            return r;
        }
    }

    private long astroCorrNs(String key) {
        if (prefCtx == null) return 0;
        return prefCtx.getSharedPreferences("astroSync", android.content.Context.MODE_PRIVATE).getLong(key, 0);
    }

    private void learnAstroCorr(AstroCapture as) {
        if (prefCtx == null || App.resetting || !as.syncOk || as.a0StartMaster == Long.MIN_VALUE || as.a0ExposureNs <= 0) return;
        // rule start (dev02a): first frame START at T; old model: its end (short first frames only)
        boolean ruleKey = as.corrKey != null && as.corrKey.startsWith("r");
        long err = as.a0StartMaster - as.startMaster + (ruleKey ? 0 : as.a0ExposureNs);
        if (Math.abs(err) > ASTRO_CORR_MAX_NS) return;
        String key = as.corrKey != null ? as.corrKey : astroKey();
        long corr = astroCorrNs(key) + Math.round(ASTRO_CORR_GAIN * err);
        prefCtx.getSharedPreferences("astroSync", android.content.Context.MODE_PRIVATE).edit().putLong(key, corr).apply();
        as.syncNote += String.format(Locale.US, "; first frame %+.3f ms from the model -> correction now %.3f ms",
                err / 1e6, corr / 1e6);
    }

    private void completeAstro(AstroCapture as) {
        if (astro != as) return;
        if (astroLoop == as) {
            as.syncNote += String.format(Locale.US, "; closed loop (gain %.2f at an exposure change, 1.00 same exposure), start error ms vs nominal [and the start shift "
                    + "given to a later frame]:%s", astroLoopGain, astroLoopLog);
        }
        learnAstroCorr(as);
        astro = null;
        astroSubmitNs = 0;
        as.finished = true;
        resumePreview();
        photoStatus = String.format(Locale.US, "astro #%d: merging...", as.seq);
        burstWriting = true;                    // no new burst / series while merging (memory)
        new Thread(() -> {
            try {
                photoStatus = as.finish();
            } finally {
                burstWriting = false;
            }
            if (as.thumb != null) {
                lastJpeg = as.jpegUri;
                lastThumb = as.thumb;
            }
            lastPhotoErrNs = 0;
            lastPhotoSeq = as.seq;
            astroUiDoneMs = android.os.SystemClock.elapsedRealtime();
        }, "astro-write").start();
    }

    private void abortAstro(AstroCapture as, String why) {
        if (astro == as) astro = null;
        astroSubmitNs = 0;
        resumePreview();
        photoStatus = "astro #" + as.seq + " stopped: " + why;
        lastPhotoSeq = as.seq;
        astroUiDoneMs = android.os.SystemClock.elapsedRealtime();
    }

    private void resumePreview() {
        handler.post(() -> {
            Settings a = active;
            try {
                if (session != null && a != null) session.setRepeatingRequest(buildRequest(a, a.periodNs, "R"), callback, handler);
            } catch (Exception ignored) {
                // a new session will start the stream
            }
        });
    }

    /** Astro frames are being captured (no phase steps, no other photo). */
    /**
     * Text of the astro countdown ("starts in 3", "0:47", "merging…", "saved 3D_img_0007-l"), or
     * null when no astro series is to be shown.
     */
    String astroCountdown() {
        AstroCapture as = astroUi;
        if (as == null) return null;
        long done = astroUiDoneMs;
        if (done > 0) {
            if (android.os.SystemClock.elapsedRealtime() - done > 5000) {
                if (astroUi == as) astroUi = null;
                return null;
            }
            if (as.jpegUri == null) {
                String st = photoStatus;
                int c = st.indexOf(": ");
                return c > 0 ? st.substring(c + 2) : st;
            }
            String n = Downloads.mainName("img", as.seq, "jpg");
            n = n.substring(n.lastIndexOf('/') + 1);
            return "saved " + n.replace(".jpg", "");
        }
        if (as.finished) return "merging\u2026";
        long now = as.clock.toMaster(android.os.SystemClock.elapsedRealtimeNanos());
        if (now == Long.MIN_VALUE) return "running\u2026";
        if (now < as.startMaster) return "starts in " + ((as.startMaster - now) / 1_000_000_000L + 1);
        long left = Math.max(0, (as.endMaster - now + 999_999_999L) / 1_000_000_000L);
        return String.format(Locale.US, "%d:%02d", left / 60, left % 60);
    }

    // HDR notice on the screen (user 2026-11-17: show when the phone may be moved)
    private volatile PhotoBurst burstUi;
    private volatile boolean burstMerging;
    private volatile long burstUiDoneMs;

    /** "hold still…" / "merging images – you can move the phone" / "saved …" (3 s), or null. */
    String burstNotice() {
        PhotoBurst b = burstUi;
        if (b == null) return null;
        if (burst == b) return "hold still…";
        if (burstMerging) return "merging images – you can move the phone";
        long done = burstUiDoneMs;
        if (done > 0 && android.os.SystemClock.elapsedRealtime() - done < 3000) {
            if (b.jpegUri == null) {
                String st = photoStatus;
                int c = st.indexOf(": ");
                return c > 0 ? st.substring(c + 2) : st;
            }
            String n = Downloads.mainName("img", b.seq, "jpg");
            return "saved " + n.substring(n.lastIndexOf('/') + 1).replace(".jpg", "");
        }
        if (done > 0 && burstUi == b) burstUi = null;
        return null;
    }

    /** The user stopped the astro series (shutter on the master): all frames dropped, preview back. */
    void stopAstro() {
        handler.post(() -> {
            AstroCapture as = astro;
            if (as == null) return;
            astroPending = null;
            try {
                if (session != null) session.abortCaptures();
            } catch (Exception ignored) {
            }
            as.discard();
            abortAstro(as, "stopped");
            photoStatus = "astro #" + as.seq + ": stopped";
        });
    }

    boolean astroBusy() {
        return astro != null;
    }

    /**
     * One astro frame: RAW + preview (the preview shows the long frame). Full manual control: the
     * Pixel HAL limits the frame duration to the AE fps range unless the control mode is OFF;
     * white balance = the gains / matrix in use just before (AWB is off in this mode); focus at
     * infinity, or the manual focus (dev04); lens shading map for the merge.
     */
    private CaptureRequest buildAstroRequest(long exposureNs, int iso, String tag) throws Exception {
        return buildAstroRequest(exposureNs, iso, tag, 0);
    }

    /** V0.205 dev01: local frame time per master frame time (1 + rate difference), NaN if the clock fit is unknown. */
    private static double localPerMaster(LedCapture.Clock clock) {
        if (clock == null) return Double.NaN;
        long t = android.os.SystemClock.elapsedRealtimeNanos();
        long m1 = clock.toMaster(t), m2 = clock.toMaster(t + 10_000_000_000L);
        if (m1 == Long.MIN_VALUE || m2 == Long.MIN_VALUE) return Double.NaN;
        double mPerL = (m2 - m1) / 1e10;
        if (Math.abs(mPerL - 1) > 200e-6) return Double.NaN;      // > 200 ppm: not a clock rate, a bad fit
        return 1 / mPerL;
    }

    static final long ASTRO_PAD_NS = 20_000_000L;      // lead / spacer / sync frames: frame duration = exposure + 20 ms
    // dev03 (item 1, #115: 16 s frames lasted 16.028 s for 16.020 asked - the camera needs >= exposure + ~28 ms, so
    // the loop's -7.5 ms did nothing): series frames get exposure + 50 ms, the loop can shorten and lengthen
    static final long ASTRO_FRAME_PAD_NS = 50_000_000L;

    /** extraNs (dev04): added to the frame duration only (drift compensation), the exposure stays. */
    private CaptureRequest buildAstroRequest(long exposureNs, int iso, String tag, long extraNs) throws Exception {
        CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_MANUAL);
        applyZoom(b);
        b.addTarget(rawReader.getSurface());
        b.addTarget(surface);
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_OFF);
        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
        b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
        // V0.205 dev01 (item 1, user: "sometimes it is useful to be able to focus in ASTRO"): a focus set by hand (tap /
        // manual distance) is used; autofocus keeps infinity as before (AF in the dark may stop anywhere)
        Look lk = look;
        b.set(CaptureRequest.LENS_FOCUS_DISTANCE, lk != null && lk.focusManual ? lk.diopters : 0f);
        Range<Integer>[] fr = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (fr != null && fr.length > 0) {
            Range<Integer> lo = fr[0];
            for (Range<Integer> r : fr) if (r.getLower() < lo.getLower()) lo = r;
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, lo);
        }
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureNs);
        b.set(CaptureRequest.SENSOR_SENSITIVITY, iso);
        long pad = tag.startsWith("A") ? ASTRO_FRAME_PAD_NS : ASTRO_PAD_NS;
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, Math.max(minFrameDurationNs, exposureNs + pad) + extraNs);
        android.hardware.camera2.params.RggbChannelVector g = appliedGains;
        android.hardware.camera2.params.ColorSpaceTransform x = appliedXform;
        if (g != null && x != null) {
            b.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX);
            b.set(CaptureRequest.COLOR_CORRECTION_GAINS, g);
            b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, x);
        }
        b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON);
        b.setTag(tag);
        return b.build();
    }

    /** The small analysis stream is part of the running session (LED test). */
    boolean hasAnalysis() {
        return reader != null;
    }

    /**
     * The white balance the camera uses now (from the latest frames) and what was asked for - written
     * into every photo's info file (2026-11-24: the colours of a Pixel 4 pair differed; the reason
     * could not be seen afterwards).
     */
    private volatile float appliedFocusD = Float.NaN;
    private volatile int appliedAfMode = -1;

    /** "focus manual 1.20 m, lens 1.18 m (0.85 dpt)": requested by the CONTROL phone / used by the lens (item 38). */
    String focusInfo() {
        Look l = look;
        String req = l == null ? "-" : l.focusManual ? "manual " + (l.diopters > 0.001f
                ? String.format(java.util.Locale.US, "%.2f m", 1 / l.diopters) : "infinity") : "auto";
        float d = appliedFocusD;
        String lens = Float.isNaN(d) ? "?" : d > 0.001f
                ? String.format(java.util.Locale.US, "%.2f m (%.2f dpt)", 1 / d, d) : "infinity (0 dpt)";
        return "focus " + req + ", lens " + lens + (appliedAfMode == CaptureResult.CONTROL_AF_MODE_OFF ? ", AF off" : ", AF on");
    }

    String wbInfo() {
        android.hardware.camera2.params.RggbChannelVector g = appliedGains;
        android.hardware.camera2.params.ColorSpaceTransform x = appliedXform;
        Look l = look;
        StringBuilder sb = new StringBuilder("white balance ").append(appliedAwbOff ? "locked (AWB off)" : "auto (AWB on)");
        sb.append(", requested ").append(l == null ? "-" : l.wbMode == WB_COPY
                ? (l.gains == null ? "shared, not locked yet" : l.xform != null ? "shared gains + matrix" : "shared gains, own matrix")
                : l.wbMode == WB_PRESET ? "preset " + l.awbPreset : "auto");
        if (calPresets != null) sb.append(", calibrating");
        if (g != null) sb.append(String.format(java.util.Locale.US, "%nwb gains R %.4f Ge %.4f Go %.4f B %.4f",
                g.getRed(), g.getGreenEven(), g.getGreenOdd(), g.getBlue()));
        if (x != null) {
            sb.append("\nwb matrix");
            for (int r = 0; r < 3; r++) for (int c = 0; c < 3; c++)
                sb.append(String.format(java.util.Locale.US, " %.4f", x.getElement(c, r).floatValue()));
        }
        return sb.toString();
    }

    /** Exposure (ns) x ISO of the stream now running, or -1. */
    double activeLight() {
        Settings a = active;
        return a == null ? -1 : Math.min(a.exposureNs, a.periodNs - EXPOSURE_MARGIN_NS) * (double) a.iso;
    }

    volatile int frameIso;                           // ISO of the frame just delivered (camera thread)

    /** dev08b: exposure ns x ISO of the frame just delivered (0 = none yet). */
    double frameLight() {
        return frameExposureNs * (double) frameIso;
    }

    /** dev08b: the frame time of the active settings (ms). */
    long activePeriodMs() {
        Settings a = active;
        return a == null ? 33 : a.periodNs / 1_000_000;
    }

    /** A burst is being collected or written (a new one would be skipped). */
    boolean burstBusy() {
        return burst != null || burstWriting || astro != null;
    }

    /** dev09: a photo of any format still being taken or saved on this phone. */
    boolean photoBusy() {
        return photo != null || burstBusy();
    }

    /** dev02b: why photoBusy() (for the log), null if not busy. */
    String photoBusyReason() {
        if (photo != null) return "own photo in progress";
        if (burst != null) return "own HDR burst capturing";
        if (burstWriting) return "own HDR burst merging / saving";
        if (astro != null) return "own astro series";
        return null;
    }

    /** dev09: photos this phone could not take for a reason other than "busy" (reported as handled). */
    volatile int failedPhotoSeq = -1;

    private void photoFailed(int seq) {
        failedPhotoSeq = Math.max(failedPhotoSeq, seq);
    }

    /**
     * RAW highlight statistics of a recent frame (burst mode): {99.5 % point, clipped fraction, 99.9 % point},
     * both relative to the sensor range (0 = black, 1 = white level); null if none.
     */
    volatile float[] rawStats;
    volatile float[] rawHist;                 // histogram of the sampled RAW values (1025 bins over 0..1)
    volatile float rawDark = Float.NaN;       // mean of the darker half of 8x8 block means (0..1)
    volatile float rawMedian = Float.NaN;
    private int rawStatsCount;
    volatile long rawStatsMs;                 // dev18: elapsedRealtime when rawStats were last computed

    private void updateRawStats(Image img) {
        Image.Plane p = img.getPlanes()[0];
        java.nio.ShortBuffer sb = p.getBuffer().order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        int stride = p.getRowStride() / 2, w = img.getWidth(), h = img.getHeight();
        // dev03: the frame's real levels (10 Pro: characteristics 256/4095, stream 64/~1023)
        RawLevels lv = rawLevels != null ? rawLevels : RawLevels.of(rawCh(), null);
        float white = lv.white, black = lv.black0();
        int[] hist = new int[1025];
        int n = 0, clipped = 0;
        int[] cmax = new int[4], cmin = {65535, 65535, 65535, 65535}, cAtMax = new int[4];   // DEVELOPMENT (dev02)
        for (int y = 0; y < h; y += 5) {             // odd step: all four CFA colours
            for (int x = 0; x < w; x += 5) {
                int raw = sb.get(y * stride + x) & 0xFFFF, ci = ((y & 1) << 1) | (x & 1);
                if (raw > cmax[ci]) {
                    cmax[ci] = raw;
                    cAtMax[ci] = 0;
                }
                if (raw >= cmax[ci] - 8) cAtMax[ci]++;
                if (raw < cmin[ci]) cmin[ci] = raw;
                float v = (raw - black) / (white - black);
                int b = Math.min(1024, Math.max(0, Math.round(v * 1024)));
                hist[b]++;
                if (v >= 0.98f) clipped++;
                n++;
            }
        }
        // 99.5 % and 99.9 % points
        int acc = 0, p995 = -1, p999 = -1;
        for (int b = 1024; b >= 0; b--) {
            acc += hist[b];
            if (p999 < 0 && acc >= n * 0.001) p999 = b;
            if (acc >= n * 0.005) {
                p995 = b;
                break;
            }
        }
        if (p995 < 0) p995 = 0;
        if (p999 < 0) p999 = p995;
        rawStats = new float[]{p995 / 1024f, clipped / (float) n, p999 / 1024f};
        rawStatsMs = android.os.SystemClock.elapsedRealtime();
        // dark half: mean of the darker half of 8x8 block means (block means average the noise, so
        // the fast frame predicts the dark parts of a longer frame: lamp test 0.0415 vs 0.0409)
        int bw = w / 8, bh = h / 8;
        float[] bm = new float[bw * bh];
        for (int by = 0; by < bh; by++) {
            for (int bx = 0; bx < bw; bx++) {
                int s = 0;
                for (int yy = 0; yy < 8; yy += 2) {
                    int o = (by * 8 + yy) * stride + bx * 8;
                    for (int xx = 0; xx < 8; xx++) s += sb.get(o + xx) & 0xFFFF;
                }
                bm[by * bw + bx] = (s / 32f - black) / (white - black);
            }
        }
        float[] sorted = bm.clone();
        java.util.Arrays.sort(sorted);
        double sum = 0;
        int half = sorted.length / 2;
        for (int i = 0; i < half; i++) sum += sorted[i];
        rawDark = (float) (sum / Math.max(1, half));
        rawMedian = sorted[half];
        float[] hf = new float[hist.length];
        for (int b = 0; b < hist.length; b++) hf[b] = hist[b];
        rawHist = hf;
        PhotoBurst.rawLevels = String.format(java.util.Locale.US,
                "white %.0f black %.0f | dark %.5f median %.5f p99.5 %.4f p99.9 %.4f clipped>=98%% %.4f | "
                        + "max raw per CFA %d/%d/%d/%d (samples within 8 of max %d/%d/%d/%d) min raw %d/%d/%d/%d | %dx%d stride %d",
                white, black, rawDark, rawMedian, p995 / 1024f, p999 / 1024f, clipped / (float) n,
                cmax[0], cmax[1], cmax[2], cmax[3], cAtMax[0], cAtMax[1], cAtMax[2], cAtMax[3],
                cmin[0], cmin[1], cmin[2], cmin[3], w, h, stride) + " | levels " + lv;
    }

    /** Photo thread: a RAW image in burst mode -> running burst, or the ring. */
    private void onBurstRaw(Image img) {
        AstroCapture as = astro;
        if (as != null) {
            // frames of the series: those that started after the requests were queued (the
            // preview frames still in flight are older)
            long sub = astroSubmitNs;
            if (sub > 0 && img.getTimestamp() >= sub && !as.finished) {
                as.offer(img);                // the writer keeps only the astro requests' frames
            } else {
                img.close();
            }
            return;
        }
        // RAW statistics (16 MP): every 90th frame (~3 s) - computed continuously they took 35 % of a big CPU core
        // (~0.3 W, 2026-11-17); while AE runs (statsWanted) at most every 150 ms (dev18: was every 10th frame =
        // 2.5 s at 1/4 s frames - AE steps measured RAW data of the OLD exposure)
        boolean statsDue = statsWanted ? android.os.SystemClock.elapsedRealtime() - rawStatsMs >= 150
                : rawStatsCount++ % 90 == 0;
        if (burst == null && !burstWriting && statsDue) {
            try {
                updateRawStats(img);
            } catch (Exception ignored) {
            }
        }
        PhotoBurst b = burst;
        if (b != null) {
            b.offer(img);                     // keeps or closes it
            checkBurst(b);
        } else if (burstWriting) {
            img.close();                      // buffers are held by the frames being written
        } else {
            ring.add(img);
        }
    }

    /** Photo thread: when the burst is complete, write it on its own thread. */
    private void checkBurst(PhotoBurst b) {
        long nowMaster = b.clock.toMaster(android.os.SystemClock.elapsedRealtimeNanos());
        if (!b.complete(nowMaster)) return;
        burst = null;
        stepHoldUntilNs = 0;                  // dev11: the long block is over
        burstWriting = true;
        b.finished = true;
        burstMerging = true;
        new Thread(() -> {
            String st;
            try {
                st = b.finish(keepBurstFrames);
            } finally {
                burstMerging = false;
                burstUiDoneMs = android.os.SystemClock.elapsedRealtime();
            }
            if (b.thumb != null) {
                lastJpeg = b.jpegUri;
                lastThumb = b.thumb;
            }
            photoStatus = st;
            lastPhotoErrNs = b.refErrorNs();
            lastPhotoSeq = b.seq;
            burstWriting = false;
        }, "burst-write").start();
    }

    private int photoRotation;

    private int rotationFor(int deviceDegrees) {
        Integer so = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
        Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
        int dev = facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT ? -deviceDegrees : deviceDegrees;
        return ((so == null ? 0 : so) + dev + 360) % 360;
    }

    /** Camera thread: switch the JPEG stream off and save the best frame a bit later. */
    private void endPhotoWindow() {
        if (!photoWindow) return;
        photoWindow = false;
        Settings a = active;
        try {
            if (session != null && a != null) {
                session.setRepeatingRequest(buildRequest(a, a.periodNs, "R"), callback, handler);
            }
        } catch (Exception ignored) {
        }
        final PhotoCapture p = photo;
        photoHandler.postDelayed(() -> {
            photoStatus = p.finish();
            if (p.thumb != null) {
                lastJpeg = p.jpegUri;
                lastThumb = p.thumb;
            }
            lastPhotoErrNs = p.errorNs();
            lastPhotoSeq = p.seq;
            photo = null;
        }, 1500);
    }

    String status() {
        return status;
    }

    boolean isStreaming() {
        return active != null;
    }

    Settings activeSettings() {
        return active;
    }

    long minFrameDurationNs() {
        return minFrameDurationNs;
    }

    /** Starts streaming, or restarts if the settings changed. Safe to call repeatedly. */
    void start(Settings s) {
        if (s.same(settings)) return;
        Settings old = settings;
        settings = s;
        if (s.sameSession(old) && active != null) {
            // exposure / ISO only: new repeating request, the camera keeps running (phase lock too)
            handler.post(() -> {
                if (active != null && settings == s) {
                    active = s;
                    refreshRepeating();
                }
            });
            return;
        }
        handler.post(this::reopen);
    }

    void stop() {
        if (settings == null && active == null) return;
        settings = null;
        handler.post(() -> {
            close();
            status = "idle";
        });
    }

    // ------------------------------------------------------------------ video

    boolean isRecording() {
        VideoRecorder r = recorder;
        return r != null && r.isRecording();
    }

    /** The current (or last) recorder, for status display; may be null. */
    VideoRecorder recorder() {
        return recorder;
    }

    /** Starts recording without restarting the camera. */
    /**
     * Starts recording without restarting the camera. deviceDegrees = physical device rotation
     * (OrientationEventListener, snapped to 0/90/180/270) -> rotation flag of the MP4.
     */
    void startRecording(android.content.Context ctx, String name, String info, LedCapture.Clock clock,
                        int deviceDegrees, long startMaster, long soundOffsetNs, int conformFps,
                        int bitrateBps, boolean hevc) {
        handler.post(() -> {
            Settings a = active;
            if (recording || recorder == null || session == null || a == null) return;
            if (a.photoMode) {
                status = "photo mode: no video";
                return;
            }
            try {
                Integer so = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
                Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
                int dev = facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT
                        ? -deviceDegrees : deviceDegrees;
                int rotation = ((so == null ? 0 : so) + dev + 360) % 360;
                recorder.configure(bitrateBps, hevc);
                recorder.begin(ctx, name, info + ", device " + deviceDegrees + " deg, " + recorder.modeText()
                        + (size != null ? ", preview " + size.getWidth() + "x" + size.getHeight() : ""), clock, rotation,
                        startMaster, soundOffsetNs, a.periodNs, conformFps);
                recording = true;
                session.setRepeatingRequest(buildRequest(a, a.periodNs, "R"), callback, handler);
            } catch (Exception e) {
                recording = false;
                status = "cannot start recording: " + e.getMessage();
                new Thread(recorder::end).start();
            }
        });
    }

    /** Master time of the last frame to record; 0 = stop now. The recording ends by itself. */
    void setRecordingStop(long stopMaster) {
        VideoRecorder r = recorder;
        if (r == null || !r.isRecording()) return;
        r.setStop(stopMaster);
        if (stopMaster == 0) handler.post(this::stopRecordingOnThread);
    }

    private void stopRecordingOnThread() {
        if (!recording) return;
        recording = false;
        Settings a = active;
        try {
            if (session != null && a != null) {
                session.setRepeatingRequest(buildRequest(a, a.periodNs, "R"), callback, handler);
            }
        } catch (Exception ignored) {
        }
        // let the frames in flight reach the encoder, then finish the file off the camera thread
        final VideoRecorder r = recorder;
        handler.postDelayed(() -> new Thread(r::end, "video-end").start(), 500);
        if (reopenAfterRecording) {
            reopenAfterRecording = false;
            handler.postDelayed(this::reopen, 900);
        }
    }

    private boolean reopenAfterRecording;     // camera thread: preview surface replaced while recording

    void release() {
        settings = null;
        handler.removeCallbacks(watchdog);
        handler.post(() -> {
            stopRecordingOnThread();
            if (recorder != null) {
                final VideoRecorder r = recorder;
                recorder = null;
                new Thread(r::release, "video-release").start();
            }
            close();
            thread.quitSafely();
            analysisThread.quitSafely();
            photoThread.quitSafely();
        });
    }

    /**
     * Requests one frame with duration period + delta (call on the camera thread, i.e. from
     * onFrame). Returns the tag of the step frame, or null if not possible.
     */
    /** P + rate (DEVELOPMENT #46): added to the duration of every stream frame (the camera's own period trim). */
    volatile RawLevels rawLevels;                     // dev03: levels of the latest frame (capture result)
    volatile long frameDurationNs;
    volatile long frameSkewNs;
    volatile float frameFocusD = Float.NaN;
    volatile int frameLensState = -1;
    volatile long frameExposureNs;                  // exposure of the frame just delivered (camera thread)
    volatile long trimNs;

    void setTrim(long ns) {
        if (ns == trimNs) return;
        trimNs = ns;
        handler.post(this::refreshRepeating);
    }

    // V0.203 dev06d (standby test 2026-12-10, 4 fps): the 7a moves its frame timing by at most the gap between
    // the exposure and the frame time (~1 ms at 248.8 / 250 ms); a longer frame became a WHOLE extra period.
    // For a big phase step the aligner caps the stream exposure for a few frames (ISO raised by the same factor:
    // same brightness), steps, then releases the cap. 0 = no cap. Not in photo captures.
    volatile long expCapNs;

    void setExposureCap(long ns) {
        if (ns == expCapNs) return;
        expCapNs = ns;
        handler.post(this::refreshRepeating);
    }

    /** The frame time of the running stream (ns), 0 when not streaming (V0.203 dev05: sync at any fps). */
    long activePeriodNs() {
        Settings a = active;
        return a == null ? 0 : a.periodNs;
    }

    /** V0.203 dev06b: changes with every camera close (standby, fps change, astro ...): the sensor restarts at
     *  a random phase. Camera thread. */
    int sessionGeneration() {
        return generation;
    }

    /** A phase step could be requested now (stream running, no HDR burst / astro series). */
    boolean stepsAllowed() {
        return active != null && session != null && burst == null && astro == null;
    }

    private volatile long stepHoldUntilNs;

    String requestStep(long deltaNs) {
        Settings a = active;
        if (a == null || session == null) return null;
        // no phase correction while an HDR burst is collected: all 8 frames keep the same timing
        if (burst != null || astro != null) return null;
        // V0.208 dev11 (#B2): none from the press of an HDR+ long block on (a step queued before the long requests
        // delays them: 10 Pro probe, the CAMERA's long frame came 3 - 5 frames after the CONTROL's)
        if (SystemClock.elapsedRealtimeNanos() < stepHoldUntilNs) return null;
        long d = a.periodNs + deltaNs;
        // With the full-resolution JPEG stream in the session the camera refuses frames shorter than
        // the JPEG minimum even when the JPEG stream is not used (photo mode: use 29.9 fps).
        long limit = recording ? Math.max(minFrameDurationNs, videoMinFrameDurationNs)
                : a.photoMode ? Math.max(minFrameDurationNs, jpegMinFrameDurationNs) : minFrameDurationNs;
        if (recording || photoWindow) {
            // never insert a whole extra frame period into a recording (that drops a video frame);
            // a too large negative step is clamped to the shortest allowed frame (partial step)
            if (deltaNs > a.periodNs / 2) return null;
            if (d < limit) {
                if (a.periodNs <= limit) return null;
                d = limit;
            }
        } else if (d < limit) {
            return null;
        }
        String tag = "S" + (++stepCounter) + (recording ? VIDEO_SUFFIX : "");
        try {
            session.capture(buildRequest(a, d, tag), callback, handler);
            return tag;
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ camera thread

    private void close() {
        if (device != null || session != null) {
            Log.i(TAG, "close camera (gen " + generation + ", status '" + status + "')", new Throwable("caller"));
        }
        lookFrames = 0;
        activePhysicalId = null;
        if (recording) {
            recording = false;
            final VideoRecorder r = recorder;
            new Thread(r::end, "video-end").start();
        }
        generation++;
        active = null;
        try {
            if (session != null) session.close();
        } catch (Exception ignored) {
        }
        try {
            if (device != null) device.close();
        } catch (Exception ignored) {
        }
        if (photoWindow) {
            photoWindow = false;
            final PhotoCapture p = photo;
            photoHandler.post(() -> {
                photoStatus = p.finish();
                photo = null;
            });
        }
        // burst: the ring images belong to the reader that is closed now
        photoHandler.post(() -> {
            ring.clear();
            PhotoBurst b = burst;
            burst = null;
            stepHoldUntilNs = 0;
            if (b != null) {
                b.finished = true;
                photoStatus = "burst #" + b.seq + ": camera restarted";
            }
        });
        if (surface != null) surface.release();
        if (reader != null) reader.close();
        if (jpegReader != null) jpegReader.close();
        if (rawReader != null) rawReader.close();
        if (yuvReader != null) yuvReader.close();
        session = null;
        device = null;
        surface = null;
        reader = null;
        jpegReader = null;
        rawReader = null;
        yuvReader = null;
    }

    @SuppressLint("MissingPermission")
    /** Preview width limit (user setting, VIDEO tab): a change rebuilds the camera session (after a recording). */
    void setPreviewMax(int w) {
        handler.post(() -> {
            if (w == previewMax) return;
            previewMax = w;
            if (settings == null || settings.photoMode) return;   // dev12i: photos always use the full preview
            if (recording) reopenAfterRecording = true;
            else reopen();
        });
    }

    private void reopen() {
        Log.i(TAG, "reopen", new Throwable("caller"));
        lastFrameMs = SystemClock.elapsedRealtime();
        close();
        final Settings s = settings;
        if (s == null) return;
        if (!view.isAvailable()) {
            status = "waiting for preview";
            handler.postDelayed(this::reopen, 200);
            return;
        }
        try {
            chars = cm.getCameraCharacteristics(s.cameraId);
            rawChars = chars;
            if (s.rawPhysId != null && s.photoMode && s.raw()) {
                try {
                    rawChars = cm.getCameraCharacteristics(s.rawPhysId);
                } catch (Exception e) {
                    Log.w(TAG, "physical RAW sensor " + s.rawPhysId + ": " + e);
                }
            }
            prepare(s.periodNs, s.videoHeight, s.photoMode, s.appJpeg);
            final int gen = generation;
            status = "opening camera " + s.cameraId + (s.zoom != 1f ? " zoom " + s.zoom : "");
            cm.openCamera(s.cameraId, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice d) {
                    if (gen != generation || settings != s) {
                        d.close();
                        return;
                    }
                    device = d;
                    createSession(s, gen);
                }
                @Override public void onDisconnected(CameraDevice d) {
                    Log.w(TAG, "camera disconnected (gen " + gen + "/" + generation + ")");
                    d.close();
                    if (gen == generation) {
                        active = null;
                        status = "camera disconnected";
                        retryOpen();
                    }
                }
                @Override public void onError(CameraDevice d, int error) {
                    Log.w(TAG, "camera error " + error + " (gen " + gen + "/" + generation + ")");
                    d.close();
                    if (gen == generation) {
                        active = null;
                        status = "camera error " + error;
                        retryOpen();
                    }
                }
            }, handler);
        } catch (Throwable e) {          // also OutOfMemoryError (large RAW / JPEG readers)
            Log.e(TAG, "cannot open camera", e);
            status = "cannot open camera: " + e.getMessage();
            retryOpen();
        }
    }

    /**
     * Camera thread: open again a little later (e.g. another app had the camera).
     * dev09 (user report 2026-12-05): not while the app is in the background - Android refuses the camera
     * there, so V0.108 retried about once a second (buffers prepared each time, log noise) until the user
     * came back; onResume() reopens anyway. Only one retry is pending at a time (a second chain could close
     * the camera the other one had just opened).
     */
    private void retryOpen() {
        handler.removeCallbacks(retryRun);
        if (paused) {
            Log.i(TAG, "retry: app in background -> wait for onResume");
            return;
        }
        handler.postDelayed(retryRun, 1000);
    }

    private final Runnable retryRun = () -> {
        if (!paused && settings != null && active == null && !recording) reopen();
    };

    /**
     * The activity is visible again: the preview surface may be new and the camera may have been
     * taken by another app in the meantime -> open the camera again (not during a recording).
     */
    void onPause() {
        paused = true;
    }

    void onResume() {
        paused = false;
        lastFrameMs = SystemClock.elapsedRealtime();
        handler.post(() -> {
            handler.removeCallbacks(retryRun);           // dev09: this reopen replaces a pending retry
            if (settings == null) return;
            if (recording) {
                reopenAfterRecording = true;
                return;
            }
            if (view.isAvailable()) reopen();
        });
    }

    // PREVIEW SIZE (user setting 2026-11-26, VIDEO tab: 1920 / 1280 / 960 / 720, default 1920): a smaller preview
    // lowers the image processor's load (Beam Pro 4K: lost camera frames ~1 in 1000 at 1920, ~1 in 2000 at 960)
    static volatile int previewMax = 1920;

    static int previewMaxW() {
        return previewMax >= 320 ? previewMax : 1920;
    }

    /** Size of the preview stream (landscape sensor orientation), or null. */
    Size previewSize() {
        return active != null ? size : null;
    }

    private void prepare(long periodNs, int videoHeight, boolean photoMode, boolean appJpeg) {
        StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size[] sizes = map.getOutputSizes(SurfaceTexture.class);
        Size best = null;
        long bestArea = -1;
        // preview with the aspect of the output: photo 4:3 (whole sensor), video 16:9
        double want = photoMode ? 4.0 / 3 : 16.0 / 9;
        // leave room for steps down to half a period; a camera that runs no size faster than the
        // frame rate (Xreal Beam Pro: 30 fps max, 2026-11-20 - the smallest size was taken: blurry
        // preview) gets the best size at the frame rate: the aligner then steps only forwards
        // (delta + one period), which works as well
        for (int pass = 0; pass < 2 && best == null; pass++) {
            long maxDur = pass == 0 ? periodNs / 2 : (long) (periodNs * 1.005);
            for (Size z : sizes) {
                if (z.getWidth() > (photoMode ? 1920 : previewMaxW()) || z.getHeight() > 1080) continue;   // dev12i
                if (Math.abs(z.getWidth() / (double) z.getHeight() / want - 1) > 0.01) continue;
                if (map.getOutputMinFrameDuration(SurfaceTexture.class, z) > maxDur) continue;
                long area = (long) z.getWidth() * z.getHeight();
                if (area > bestArea) {
                    best = z;
                    bestArea = area;
                }
            }
        }
        if (best == null) best = sizes[sizes.length - 1];
        size = best;
        minFrameDurationNs = map.getOutputMinFrameDuration(SurfaceTexture.class, size);

        // Pixel HAL clamps SENSOR_FRAME_DURATION to the AE target fps range even with AE off.
        Range<Integer>[] ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        fpsRange = null;
        if (ranges != null) {
            for (Range<Integer> r : ranges) {
                if (fpsRange == null || r.getUpper() > fpsRange.getUpper()
                        || (r.getUpper().equals(fpsRange.getUpper()) && r.getLower() < fpsRange.getLower())) {
                    fpsRange = r;
                }
            }
        }
        // small 4:3 YUV stream for image analysis: 4:3 covers the full sensor height, so image
        // row r corresponds to the rolling-shutter position (r + 0.5) / height
        analysisSize = null;
        Size[] yuv = map.getOutputSizes(ImageFormat.YUV_420_888);
        if (yuv != null) {
            for (Size z : yuv) {
                if (z.getWidth() * 3 != z.getHeight() * 4 || z.getWidth() < ANALYSIS_WIDTH) continue;
                if (analysisSize == null || z.getWidth() < analysisSize.getWidth()) analysisSize = z;
            }
        }

        // video encoder size: 16:9 with the requested height (e.g. 3840x2160), else the preview size
        videoSize = size;
        Size[] vs = map.getOutputSizes(android.media.MediaCodec.class);
        if (vs != null) {
            for (Size z : vs) {
                if (z.getHeight() == videoHeight && z.getWidth() * 9 == z.getHeight() * 16) {
                    videoSize = z;
                    break;
                }
            }
        }
        videoMinFrameDurationNs = map.getOutputMinFrameDuration(android.media.MediaCodec.class, videoSize);

        // video encoder (re-created only if size or frame rate change)
        int fps = (int) Math.round(1e9 / periodNs);
        if (recorder == null || recorder.width != videoSize.getWidth() || recorder.height != videoSize.getHeight()
                || recorder.fps != fps) {
            if (recorder != null) {
                final VideoRecorder old = recorder;
                new Thread(old::release, "video-release").start();
            }
            Integer orient = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
            try {
                recorder = new VideoRecorder(videoSize.getWidth(), videoSize.getHeight(), fps,
                        orient == null ? 0 : orient);
            } catch (Exception e) {
                recorder = null;
            }
        }

        // photo mode: largest 4:3 JPEG that keeps the frame rate (Pixel 7a: 4624x3472 = 16 MP)
        jpegSize = null;
        yuvSize = null;
        jpegMinFrameDurationNs = 0;
        if (photoMode) {
            Size[] js = map.getOutputSizes(ImageFormat.JPEG);
            long bestA = -1, largest = -1;
            boolean largestStalls = false;
            if (js != null) {
                for (Size z : js) {
                    // about 4:3 (4624x3472 is 1.3318, not exactly 4:3)
                    if (Math.abs(z.getWidth() * 3.0 / (z.getHeight() * 4.0) - 1) > 0.01) continue;
                    long ar = (long) z.getWidth() * z.getHeight();
                    if (ar > largest) {
                        largest = ar;
                        largestStalls = map.getOutputStallDuration(ImageFormat.JPEG, z) > 0;
                    }
                    // 0.5 % tolerance: 4624x3472 reports a hair more than 33,333,333 ns
                    if (map.getOutputMinFrameDuration(ImageFormat.JPEG, z) > periodNs * 1.005) continue;
                    if (map.getOutputStallDuration(ImageFormat.JPEG, z) > 0) continue;
                    if (ar > bestA) {
                        bestA = ar;
                        jpegSize = z;
                    }
                }
            }
            jpegStalls = largestStalls;
            // no camera JPEG size keeps the frame rate (all stall: Xreal Beam Pro, 2026-11-20): the
            // in-app JPEG by itself, no setting needed (Pixel 4: the setting, as before)
            appJpegAuto = !appJpeg && jpegSize == null && largestStalls;
            if (appJpeg || appJpegAuto) {
                // in-app JPEG: largest about-4:3 YUV size that keeps the frame rate (no stall)
                jpegSize = null;
                Size[] ys = map.getOutputSizes(ImageFormat.YUV_420_888);
                long bestY = -1;
                if (ys != null) {
                    for (Size z : ys) {
                        if (Math.abs(z.getWidth() * 3.0 / (z.getHeight() * 4.0) - 1) > 0.01) continue;
                        if (map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, z) > periodNs * 1.005) continue;
                        if (map.getOutputStallDuration(ImageFormat.YUV_420_888, z) > 0) continue;
                        long ar = (long) z.getWidth() * z.getHeight();
                        if (ar > bestY) {
                            bestY = ar;
                            yuvSize = z;
                        }
                    }
                }
                if (yuvSize != null) {
                    jpegMinFrameDurationNs = map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, yuvSize);
                }
            } else if (jpegSize != null) {
                jpegMinFrameDurationNs = map.getOutputMinFrameDuration(ImageFormat.JPEG, jpegSize);
            }
            // RAW: the largest RAW_SENSOR size (full sensor, e.g. 4624x3472); V0.204 dev02: of the physical
            // RAW sensor when there is one (10 Pro telephoto 4032x3024)
            rawSize = null;
            StreamConfigurationMap rmap = rawChars != null && rawChars != chars
                    ? rawChars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) : map;
            if (rmap == null) rmap = map;
            Size[] rs = rmap.getOutputSizes(ImageFormat.RAW_SENSOR);
            if (rs != null) {
                for (Size z : rs) {
                    if (rawSize == null || (long) z.getWidth() * z.getHeight()
                            > (long) rawSize.getWidth() * rawSize.getHeight()) rawSize = z;
                }
            }
            if (rawSize != null) {
                jpegMinFrameDurationNs = Math.max(jpegMinFrameDurationNs,
                        rmap.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, rawSize));
            }
        }

        afContinuous = CameraInfo.has(chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES),
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        afAuto = CameraInfo.has(chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES),
                CaptureRequest.CONTROL_AF_MODE_AUTO);
    }

    @SuppressWarnings("deprecation")
    private void createSession(Settings s, int gen) {
        try {
            SurfaceTexture st = view.getSurfaceTexture();
            st.setDefaultBufferSize(size.getWidth(), size.getHeight());
            surface = new Surface(st);
            List<Surface> outputs = new ArrayList<>();
            outputs.add(surface);
            // the small analysis stream (LED test) is left out with RAW: not too many streams
            if (s.analysis && analysisSize != null && !(s.photoMode && s.raw() && rawSize != null)) {
                reader = ImageReader.newInstance(analysisSize.getWidth(), analysisSize.getHeight(),
                        ImageFormat.YUV_420_888, 4);
                final ImageReader rd = reader;
                reader.setOnImageAvailableListener(r -> {
                    Image img;
                    try {
                        img = r.acquireNextImage();
                    } catch (Exception e) {
                        return;
                    }
                    if (img == null) return;
                    try {
                        Analyzer a = analyzer;
                        if (a != null && rd == reader) a.onImage(img);
                    } catch (Exception ignored) {
                    } finally {
                        img.close();
                    }
                }, analysisHandler);
                outputs.add(reader.getSurface());
            }
            if (s.photoMode && s.raw() && rawSize != null) {
                // burst: ring (8) + spare buffers so the stream never waits for us
                final boolean bm = s.burst();
                rawReader = ImageReader.newInstance(rawSize.getWidth(), rawSize.getHeight(), ImageFormat.RAW_SENSOR,
                        bm ? PhotoBurst.RING + PhotoBurst.FRAMES / 2 + 1 : 4);
                rawReader.setOnImageAvailableListener(r -> {
                    Image img;
                    try {
                        img = r.acquireNextImage();
                    } catch (Exception e) {
                        return;
                    }
                    if (img == null) return;
                    if (bm) {
                        try {
                            onBurstRaw(img);
                        } catch (Exception e) {
                            img.close();
                        }
                        return;
                    }
                    PhotoCapture p = photo;
                    boolean kept = false;
                    try {
                        kept = p != null && !p.finished && p.onRaw(img);
                    } catch (Exception ignored) {
                    } finally {
                        if (!kept) img.close();
                    }
                }, photoHandler);
                outputs.add(rawReader.getSurface());
            }
            if (s.photoMode && s.jpeg() && (s.appJpeg || appJpegAuto) && yuvSize != null) {
                yuvReader = ImageReader.newInstance(yuvSize.getWidth(), yuvSize.getHeight(),
                        ImageFormat.YUV_420_888, 3);
                yuvReader.setOnImageAvailableListener(r -> {
                    Image img;
                    try {
                        img = r.acquireNextImage();
                    } catch (Exception e) {
                        return;
                    }
                    if (img == null) return;
                    PhotoCapture p = photo;
                    boolean kept = false;
                    try {
                        kept = p != null && !p.finished && p.onYuv(img);
                    } catch (Exception ignored) {
                    } finally {
                        if (!kept) img.close();
                    }
                }, photoHandler);
                outputs.add(yuvReader.getSurface());
            } else if (s.photoMode && s.jpeg() && !s.appJpeg && !appJpegAuto && jpegSize != null) {
                jpegReader = ImageReader.newInstance(jpegSize.getWidth(), jpegSize.getHeight(), ImageFormat.JPEG, 3);
                jpegReader.setOnImageAvailableListener(r -> {
                    Image img;
                    try {
                        img = r.acquireNextImage();
                    } catch (Exception e) {
                        return;
                    }
                    if (img == null) return;
                    try {
                        PhotoCapture p = photo;
                        if (p != null && !p.finished) p.onJpeg(img);
                    } catch (Exception ignored) {
                    } finally {
                        img.close();
                    }
                }, photoHandler);
                outputs.add(jpegReader.getSurface());
            } else if (!s.photoMode && recorder != null) {
                outputs.add(recorder.surface());
            }
            CameraCaptureSession.StateCallback scb = new CameraCaptureSession.StateCallback() {
                        @Override public void onConfigured(CameraCaptureSession cs) {
                            if (gen != generation) {
                                cs.close();
                                return;
                            }
                            session = cs;
                            try {
                                cs.setRepeatingRequest(buildRequest(s, s.periodNs, "R"), callback, handler);
                                active = s;
                                status = String.format(Locale.US, "streaming %s @ %.3f fps, %s %s",
                                        size, 1e9 / s.periodNs, s.photoMode ? "photo" : "video",
                                        s.photoMode ? photoSize() + (yuvReader != null ? " YUV (in-app JPEG)"
                                                : s.jpeg() && jpegReader == null && jpegStalls
                                                ? " (camera JPEG stalls: Advanced > Photo JPEG: app)" : "")
                                                : videoSize);
                            } catch (Exception e) {
                                Log.e(TAG, "cannot start stream", e);
                                status = "cannot start stream: " + e.getMessage();
                                retryOpen();
                            }
                        }
                        @Override public void onConfigureFailed(CameraCaptureSession cs) {
                            Log.e(TAG, "session configuration failed (gen " + gen + "/" + generation + ")");
                            status = "session configuration failed";
                            if (gen == generation) retryOpen();
                        }
                    };
            // V0.204 dev02 (fix B): the RAW stream from the lens's own sensor (physical stream of the logical
            // camera; Physical RAW test 2026-12-12: 10 Pro tele + ultra-wide, 7a ultra-wide, Pixel 4 tele)
            String phys = rawReader != null && rawChars != chars && s.rawPhysId != null ? s.rawPhysId : null;
            rawPhysInUse = phys;
            PhotoBurst.rawSensor = phys;
            // dev03b: the sensor the RAW really comes from - an ultra-wide inside a logical camera (zoom < 1)
            // without its own stream gives the main sensor's RAW
            PhotoBurst.rawKind = s.lensKind == Lenses.WIDE && (phys != null || s.zoom >= 1f) ? "wide"
                    : s.lensKind == Lenses.TELE && phys != null ? "tele"
                    : s.lensKind == Lenses.FRONT ? "front" : s.lensKind < 0 ? null : "main";
            if (phys != null) {
                List<android.hardware.camera2.params.OutputConfiguration> oc = new ArrayList<>();
                Surface rsf = rawReader.getSurface();
                for (Surface o : outputs) {
                    android.hardware.camera2.params.OutputConfiguration c = new android.hardware.camera2.params.OutputConfiguration(o);
                    if (o == rsf) c.setPhysicalCameraId(phys);
                    oc.add(c);
                }
                Log.i(TAG, "session with the RAW stream of physical sensor " + phys + " " + rawSize);
                device.createCaptureSession(new android.hardware.camera2.params.SessionConfiguration(
                        android.hardware.camera2.params.SessionConfiguration.SESSION_REGULAR, oc, handler::post, scb));
            } else {
                device.createCaptureSession(outputs, scb, handler);
            }
        } catch (Throwable e) {
            Log.e(TAG, "cannot create session", e);
            status = "cannot create session: " + e.getMessage();
            retryOpen();
        }
    }

    private CaptureRequest buildRequest(Settings s, long frameDurationNs, String tag) throws Exception {
        return buildRequest(s, frameDurationNs, tag, 0, 0);
    }

    /** longExposureNs > 0: an HDR-burst longer frame (RAW target only, that exposure and ISO). */
    private CaptureRequest buildRequest(Settings s, long frameDurationNs, String tag, long longExposureNs, int longIso)
            throws Exception {
        // P + rate (DEVELOPMENT #46): the stream frames and phase steps carry the period trim
        if (longExposureNs <= 0 && tag != null && (tag.startsWith("R") || tag.startsWith("S") || tag.startsWith("P")))
            frameDurationNs += trimNs;                   // V0.207 dev03: "P" = latency marker, exactly a stream frame
        CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
        applyZoom(b);
        if (longExposureNs > 0) {
            b.addTarget(rawReader.getSurface());
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
            if (fpsRange != null) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange);
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, frameDurationNs);
            // dev05 probe "X": the exposure may exceed the frame duration (the frame stretches to k periods)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, tag.startsWith("X") || tag.startsWith("LK") ? longExposureNs
                    : Math.min(longExposureNs, frameDurationNs - EXPOSURE_MARGIN_NS));
            b.set(CaptureRequest.SENSOR_SENSITIVITY, longIso > 0 ? longIso : s.iso);
            applyTone(b, s.tone);
            b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE,
                    CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON);
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
            applyOis(b, s);
            applyLook(b);
            b.setTag(tag);
            return b.build();
        }
        b.addTarget(surface);
        if (reader != null) b.addTarget(reader.getSurface());
        if (recording && recorder != null) {
            b.addTarget(recorder.surface());
            if (!tag.endsWith(VIDEO_SUFFIX)) tag += VIDEO_SUFFIX;
        }
        if (photoWindow && jpegReader != null) {
            b.addTarget(jpegReader.getSurface());
            b.set(CaptureRequest.JPEG_ORIENTATION, photoRotation);
            b.set(CaptureRequest.JPEG_QUALITY, (byte) PhotoCapture.jpegQuality);
        }
        // "Sharpening: Off" also for the camera's own JPEG / the app JPEG from YUV (the camera's
        // edge enhancement; its strength cannot be set - Low .. Strong leave the camera default)
        if (photoWindow && MergeCore.sharpLevel == 0) b.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF);
        if (rawReader != null && (photoWindow || s.burst())) b.addTarget(rawReader.getSurface());
        if (photoWindow && yuvReader != null) b.addTarget(yuvReader.getSurface());
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
        if (fpsRange != null) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange);
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, frameDurationNs);
        // the exposure must fit into the frame (else the camera lengthens the frame and the timing
        // is lost): up to the period minus a margin; a shortened step frame (locking) gets a
        // shorter exposure for that one frame only
        long expNs = Math.min(s.exposureNs, Math.min(s.periodNs, frameDurationNs) - EXPOSURE_MARGIN_NS);
        int iso = s.iso;
        long cap = expCapNs;
        if (cap > 0 && !photoWindow && expNs > cap) {
            // dev06d: big phase step at long frames - shorter exposure, the ISO keeps the brightness
            Range<Integer> ir = chars != null ? chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) : null;
            int isoMax = ir != null ? ir.getUpper() : 3200;
            iso = (int) Math.min(isoMax, Math.round(s.iso * (double) expNs / cap));
            expNs = cap;
        }
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, expNs);
        b.set(CaptureRequest.SENSOR_SENSITIVITY, iso);
        applyTone(b, s.tone);
        if (s.burst()) {
            // the RAW frames have no lens shading correction: the merge applies this map
            b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE,
                    CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON);
        }
        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
        applyOis(b, s);
        applyLook(b);
        b.setTag(tag);
        return b.build();
    }

    // ------------------------------------------------------------------ V0.207 dev06 (L1): HDR+ long frames

    // 7a (latency probe dev03-dev05b, 2026-12-13): a request lands 4 frames after the last exposure end before it
    // (any phase); a frame lasts max(previous frame duration, own exposure + 0.449 ms); a long frame with the
    // normal frame duration and exposure k x real period - 0.449 ms lasts exactly k periods (the next frame too:
    // its stretched duration), the grid stays. The exposure is floored to a sensor line (~14 us): + half a line.
    static final long LONG_HALF_LINE_NS = 7_000L;


    /** V0.208: width of the RAW burst stream, 0 if none. */
    int rawWidth() {
        Size r = rawSize;
        return r == null ? 0 : r.getWidth();
    }


    private long lastRTs;
    private final double[] realIv = new double[31];
    private int realIvN;

    /** Median interval of the recent plain stream frames (local clock), 0 if too few. */
    double realPeriodNs() {
        synchronized (realIv) {
            int n = Math.min(realIvN, realIv.length);
            if (n < 10) return 0;
            double[] v = java.util.Arrays.copyOf(realIv, n);
            java.util.Arrays.sort(v);
            return v[n / 2];
        }
    }

    /** Plan entries "-k" (k periods) -> this phone's exposure; uncalibrated model / no period: one frame. */
    private long[] resolveLong(long[] plan, Settings a) {
        long[] pe = plan.clone();
        double real = realPeriodNs();
        for (int j = 0; j < pe.length; j++) {
            if (pe[j] >= 0) continue;
            long k = -pe[j];
            LongCal lc = LongCal.own;                     // dev12: this phone's Long-frame test
            if (lc != null && real > 0 && k >= 2) pe[j] = lc.exposureNs((int) k, real) + LONG_HALF_LINE_NS;
            else pe[j] = a.periodNs - EXPOSURE_MARGIN_NS;
        }
        return pe;
    }

    /** Any entry clearly longer than the stream frames (HDR+ long block). */
    private static boolean hasLong(long[] pe, Settings a) {
        long e0 = Math.min(a.exposureNs, a.periodNs - EXPOSURE_MARGIN_NS);
        for (long e : pe) if (e > 1.5 * e0) return true;
        return false;
    }

    /**
     * HDR+ long block: every long entry ONCE, back to back, requested at slot + LongCal.PHASE after the
     * exposure ends (master time; dev12b: was T + slot + 0.5 = from the frame STARTS;
     * dev12: slot = LongCal.submitSlot(), later on a phone with a shorter latency -> the same landing slots). Stretched frames (exposure >
     * one period) keep the normal frame duration (tag "LK": the exposure is not clamped to it).
     */
    private void submitPlusLong(long shortExp, int shortIso, long[] pe, int[] pi, long targetMaster, LedCapture.Clock clock,
                                long periodNs, long[] submittedAt, int slot) {
        long nowM = clock.toMaster(SystemClock.elapsedRealtimeNanos());
        long waitMs = nowM == Long.MIN_VALUE ? 0
                : Math.max(0, (targetMaster + shortExp + Math.round((slot + LongCal.PHASE) * periodNs) - nowM) / 1_000_000L);
        handler.postDelayed(() -> {
            Settings a = active;
            if (a == null || session == null || rawReader == null) return;
            try {
                long dur = a.periodNs + trimNs;
                long first = 0;
                for (int j = 0; j < pe.length; j++) {
                    if (PhotoBurst.sameAsStream(pe[j], pi[j], shortExp, shortIso)) continue;   // from the stream
                    boolean stretch = pe[j] > dur - EXPOSURE_MARGIN_NS;
                    CaptureRequest r = buildRequest(a, stretch ? dur : a.periodNs, (stretch ? "LK" : "L") + j, pe[j], pi[j]);
                    if (first == 0) first = SystemClock.elapsedRealtimeNanos();
                    session.capture(r, callback, handler);
                }
                // dev12d: the FIRST request's time (was after all 11 captures: #243 looked a frame late -> "latency 3")
                submittedAt[0] = first != 0 ? first : SystemClock.elapsedRealtimeNanos();
            } catch (Exception ignored) {
            }
        }, waitMs);
    }

    // ------------------------------------------------------------------ V0.208 dev12: Long-frame test (SYSTEM)

    private long blkLastTs;
    private final double[] blkIv = new double[64];
    private int blkIvN;

    /** dev12g (item 4 as a guard): the start-to-start spacing of the long frames of an HDR+ block ("LK", back to
     *  back) vs the k periods they were planned for -> LongCal.checkLength (more than allowNs off: values cleared).
     *  Camera thread. */
    private void blockShift(String t, long ts) {
        if (t.startsWith("LK")) {
            if (blkLastTs != 0 && blkIvN < blkIv.length) blkIv[blkIvN++] = ts - blkLastTs;
            blkLastTs = ts;
        } else if (t.startsWith("R") || t.startsWith("S")) {
            if (blkIvN > 0) {
                double p = realPeriodNs();
                double[] v = java.util.Arrays.copyOf(blkIv, blkIvN);
                java.util.Arrays.sort(v);
                double d = v[blkIvN / 2];
                long k = p > 0 ? Math.round(d / p) : 0;
                if (k >= 2) LongCal.checkLength(d - k * p, blkIvN + 1, k, p);
            }
            blkIvN = 0;
            blkLastTs = 0;
        }
    }

    /** markers (stream-like requests at phase PHASE), long-frame PAIRS of these periods (the length table), then the
     *  verification blocks (3 back to back, like the HDR+ handheld / tripod blocks) with the measured table */
    static final int LT_MARKERS = 6;
    static final int[] LT_K = {2, 4, 8, 15, 29};
    static final int[] LT_VERIFY_K = {7, 29};
    static final int LT_VERIFY_N = 3;
    static final int LT_GAP_MARKER = 3, LT_GAP_LONG = 12;      // stream frames between the requests
    static final long LT_TIMEOUT_NS = 60_000_000_000L;
    private volatile LongTest longTest;

    interface LongTestDone {
        /** cal = null: failed (msg says why). Camera thread. */
        void done(LongCal cal, String msg);
    }

    /** Starts the Long-frame test on this phone; null = started, else why not. */
    String startLongTest(android.content.Context ctx, LongTestDone cb) {
        Settings a = active;
        if (a == null || session == null) return "camera not running";
        if (rawReader == null) return "no RAW stream (photo mode with the HDR+ format needed)";
        if (a.periodNs > 40_000_000L) return String.format(Locale.US, "frame time %.1f ms > 40 ms (30 fps needed; run the test from the CONTROL)",
                a.periodNs / 1e6);
        if (burst != null || astro != null || burstBusy()) return "a burst is running";
        if (realPeriodNs() <= 0) return "no measured frame period yet";
        LongTest cur = longTest;
        if (cur != null && !cur.done) return "already running";
        long maxE = 1_000_000_000L;
        try {
            Range<Long> er = rawCh().get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
            if (er != null) maxE = er.getUpper();
        } catch (Exception ignored) {
        }
        int isoMin = 50;
        try {
            Range<Integer> ir = rawCh().get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
            if (ir != null) isoMin = ir.getLower();
        } catch (Exception ignored) {
        }
        LongTest lt = new LongTest(ctx, cb, maxE, isoMin);
        stepHoldUntilNs = SystemClock.elapsedRealtimeNanos() + LT_TIMEOUT_NS + 2_000_000_000L;   // no phase steps
        longTest = lt;
        return null;
    }

    boolean longTestRunning() {
        LongTest t = longTest;
        return t != null && !t.done;
    }

    /**
     * dev12g. Requests at frame phase LongCal.PHASE (local clock, after a stream frame's exposure end):
     * <ol>
     * <li>LT_MARKERS stream frames "Q<i>" -> latency (frames from the last exposure end before a request to its
     *     frame, the most frequent value);</li>
     * <li>long-frame TRIPLES "X<i>", "X<100+i>", "X<200+i>" (exposure k x period, normal frame duration, RAW only)
     *     for LT_K -> the length table (start of the 3rd - start of the 2nd; dev12j: the 1st one's start jitters)
     *     and the tail (stream back 2+ periods later than k);</li>
     * <li>VERIFICATION: blocks of LT_VERIFY_N long frames "X<i>", "X<100+i>", "X<200+i>" of LT_VERIFY_K periods with
     *     the exposure from the NEW table: mean error within LongCal.allowNs(k), each frame within JITTER_NS, the first with the
     *     measured latency. Only then the values are kept; else the test fails (and the old values are cleared).</li>
     * </ol>
     * Writes Info/longtest_*.csv with every frame. Camera thread.
     */
    private final class LongTest {
        final android.content.Context ctx;
        final LongTestDone cb;
        final long startNs = SystemClock.elapsedRealtimeNanos();
        final java.util.ArrayList<int[]> steps = new java.util.ArrayList<>();   // {k (0 = marker), count, verify}
        final java.util.ArrayList<Long> stepExp = new java.util.ArrayList<>();   // exposure (0 = k x period)
        final java.util.ArrayList<Long> subNs = new java.util.ArrayList<>();
        final int isoMin;
        final long maxE;                                  // dev12n: the sensor's longest exposure (message)
        final java.util.ArrayList<long[]> fr = new java.util.ArrayList<>();      // ts, exposure, code (-1 = stream)
        final StringBuilder sb = new StringBuilder();
        int step, since, waitFrames;
        boolean waiting, done, verifyAdded;
        long lastEnd;
        LongCal measured;
        String measuredInfo = "";

        LongTest(android.content.Context ctx, LongTestDone cb, long maxE, int isoMin) {
            this.ctx = ctx;
            this.cb = cb;
            this.isoMin = isoMin;
            this.maxE = maxE;
            double p = realPeriodNs();
            for (int i = 0; i < LT_MARKERS; i++) add(0, 1, 0, 0);
            java.util.ArrayList<Integer> ks = new java.util.ArrayList<>();
            for (int k : LT_K) {
                int kk = (int) Math.min(k, Math.floor(maxE / p) - 1);   // the sensor's longest exposure
                if (kk >= 2 && !ks.contains(kk)) {
                    ks.add(kk);
                    add(kk, 3, 0, 0);          // dev12j: 3 frames, the length from the 2nd to the 3rd
                }
            }
            sb.append("# long-frame test, ").append(android.os.Build.MODEL).append(", ").append(App.VERSION)
                    .append(String.format(Locale.US, ", period %.1f ns, max exposure %d ns%n", p, maxE));
            sb.append("# F;tag;sensorTsLocalNs;exposureNs\n# Q;tag;submitLocalNs;k;count;exposureNs\n");
            since = LT_GAP_LONG - 4;
        }

        private void add(int k, int count, int verify, long exp) {
            steps.add(new int[]{k, count, verify});
            stepExp.add(exp);
            subNs.add(0L);
        }

        String tagOf(int i, int c) {
            return (steps.get(i)[0] == 0 ? "Q" : "X") + (100 * c + i);
        }

        void frame(String tag, long ts, long exp) {
            if (done) return;
            int code = -1;
            if ((tag.startsWith("Q") || tag.startsWith("X")) && tag.length() > 1) {
                try {
                    code = Integer.parseInt(tag.substring(1));
                } catch (NumberFormatException ignored) {
                }
            }
            fr.add(new long[]{ts, exp, code});
            sb.append("F;").append(tag).append(';').append(ts).append(';').append(exp).append('\n');
            if (SystemClock.elapsedRealtimeNanos() - startNs > LT_TIMEOUT_NS) {
                finish("timeout at step " + step + " of " + steps.size());
                return;
            }
            if (code >= 0) {
                // a step is done when its LAST frame came
                if (waiting && step < steps.size() && code == 100 * (steps.get(step)[1] - 1) + step) {
                    waiting = false;
                    since = 0;
                    step++;
                }
                return;
            }
            since++;
            lastEnd = ts + exp;
            if (waiting) {
                // the requested frame never came (dropped): go on without it (the analysis then fails)
                int[] s = steps.get(step);
                if (++waitFrames > s[0] * s[1] * 3 + 40) {
                    sb.append("# step ").append(step).append(" missing\n");
                    waiting = false;
                    since = 0;
                    step++;
                }
                return;
            }
            if (step >= steps.size()) {
                if (since < LT_GAP_LONG) return;
                if (!verifyAdded) {
                    verifyAdded = true;
                    Object[] r = analyse();
                    measured = (LongCal) r[0];
                    measuredInfo = (String) r[1];
                    if (measured == null) {
                        finish(measuredInfo.startsWith("this camera") ? measuredInfo : "measured: " + measuredInfo);
                        return;
                    }
                    double p = realPeriodNs();
                    for (int k : LT_VERIFY_K) {
                        if (k > measured.e[measured.e.length - 1] / p + 1) continue;   // beyond the sensor's longest
                        add(k, LT_VERIFY_N, 1, measured.exposureNs(k, p) + LONG_HALF_LINE_NS);   // as in resolveLong
                    }
                    since = LT_GAP_LONG;
                } else {
                    finish("ok");
                    return;
                }
            }
            int[] s = steps.get(step);
            if (since < (s[0] == 0 && step > 0 ? LT_GAP_MARKER : LT_GAP_LONG)) return;
            double p = realPeriodNs();
            if (p <= 0) return;
            long now = SystemClock.elapsedRealtimeNanos();
            double at = lastEnd + LongCal.PHASE * p;
            while (at < now + 4_000_000L) at += p;
            final int i = step;
            waiting = true;
            waitFrames = 0;
            final long atNs = Math.round(at);
            handler.postDelayed(() -> submit(i, atNs), Math.max(0, (atNs - now) / 1_000_000L));
        }

        void submit(int i, long atNs) {
            if (done) return;
            Settings a = active;
            if (a == null || session == null) {
                finish("camera stopped");
                return;
            }
            // the postDelayed timer has ms steps: wait the last part (< 1 ms) here
            while (SystemClock.elapsedRealtimeNanos() < atNs - 200_000L) Thread.yield();
            try {
                int[] s = steps.get(i);
                CaptureRequest[] r = new CaptureRequest[s[1]];
                long e = 0;
                if (s[0] == 0) {
                    r[0] = buildRequest(a, a.periodNs + trimNs, tagOf(i, 0));   // exactly a stream frame (incl. the trim)
                } else {
                    double p = realPeriodNs();
                    e = stepExp.get(i) > 0 ? stepExp.get(i) : Math.round(s[0] * p);
                    long e0 = Math.min(a.exposureNs, a.periodNs - EXPOSURE_MARGIN_NS);
                    int iso = (int) Math.max(isoMin, Math.min(a.iso, Math.round(a.iso * (double) e0 / e)));
                    stepExp.set(i, e);
                    for (int c = 0; c < s[1]; c++) r[c] = buildRequest(a, a.periodNs + trimNs, tagOf(i, c), e, iso);
                }
                subNs.set(i, SystemClock.elapsedRealtimeNanos());
                for (CaptureRequest q : r) session.capture(q, callback, handler);
                sb.append("Q;").append(tagOf(i, 0)).append(';').append(subNs.get(i)).append(';').append(s[0]).append(';')
                        .append(s[1]).append(';').append(e).append('\n');
            } catch (Exception ex) {
                finish("error " + ex);
            }
        }

        void finish(String why) {
            if (done) return;
            done = true;
            stepHoldUntilNs = 0;
            LongCal cal = null;
            String msg;
            if (!"ok".equals(why)) {
                msg = "failed: " + why;
            } else {
                String v = verify();
                if (v == null) {
                    cal = measured;
                    msg = measured.text() + " - VERIFIED (" + lastVerify + "); " + measuredInfo;
                } else {
                    msg = "failed: verification: " + v + "; measured " + measured.text() + "; " + measuredInfo;
                }
            }
            sb.append("# end: ").append(why).append("\n# result: ").append(msg).append('\n');
            try {
                Downloads.Out out = Downloads.open(ctx, "Info/" + Downloads.fileName("longtest", "csv"), "text/csv");
                out.stream.write(sb.toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                out.stream.close();
            } catch (Exception ignored) {
            }
            cb.done(cal, msg);
        }

        private java.util.ArrayList<long[]> sortedFrames() {
            java.util.ArrayList<long[]> f = new java.util.ArrayList<>(fr);
            java.util.Collections.sort(f, (x, y) -> Long.compare(x[0], y[0]));
            return f;
        }

        private double period(java.util.ArrayList<long[]> f) {
            Settings a = active;
            double nom = a != null ? a.periodNs : realPeriodNs();
            java.util.ArrayList<Double> iv = new java.util.ArrayList<>();
            for (int q = 1; q < f.size(); q++) {
                if (f.get(q)[2] >= 0 || f.get(q - 1)[2] >= 0) continue;
                double d = f.get(q)[0] - f.get(q - 1)[0];
                if (d > 0.9 * nom && d < 1.1 * nom) iv.add(d);
            }
            if (iv.size() < 20) return 0;
            java.util.Collections.sort(iv);
            return iv.get(iv.size() / 2);
        }

        private int indexOf(java.util.ArrayList<long[]> f, int code) {
            for (int q = 0; q < f.size(); q++) if (f.get(q)[2] == code) return q;
            return -1;
        }

        /** frames from the last exposure end before the request of step i to its first frame, -1 = unknown */
        private int latencyOf(java.util.ArrayList<long[]> f, int i) {
            int idx = indexOf(f, i);
            if (idx < 0 || subNs.get(i) == 0) return -1;
            int j = -1;
            for (int q = 0; q < idx; q++) if (f.get(q)[0] + f.get(q)[1] <= subNs.get(i)) j = q;
            return j < 0 ? -1 : idx - j;
        }

        /** markers + pairs -> {LongCal or null, message} */
        Object[] analyse() {
            java.util.ArrayList<long[]> f = sortedFrames();
            double p = period(f);
            if (p <= 0) return new Object[]{null, "failed: too few stream frames"};
            int[] latN = new int[64];
            StringBuilder lats = new StringBuilder(), xs = new StringBuilder();
            java.util.ArrayList<long[]> pts = new java.util.ArrayList<>();
            int tailYes = 0, pairs = 0;
            for (int i = 0; i < steps.size(); i++) {
                int[] s = steps.get(i);
                if (s[2] != 0) continue;
                int lat = latencyOf(f, i);
                if (lat > 0 && lat < latN.length) latN[lat]++;
                if (lat >= 0) lats.append(lats.length() > 0 ? "," : "").append(lat);
                if (s[0] == 0) continue;
                // dev12j: the FIRST long frame's start jitters (green 7a up to 0.6 ms) -> the 2nd to the 3rd
                int a0 = indexOf(f, i), a = indexOf(f, 100 + i), b = indexOf(f, 200 + i);
                if (a0 < 0 || a != a0 + 1 || b != a + 1) {
                    xs.append(String.format(Locale.US, "; k %d: frames %s", s[0], a0 < 0 || a < 0 || b < 0 ? "missing"
                            : "not back to back"));
                    continue;
                }
                long e = f.get(a)[1], len = f.get(b)[0] - f.get(a)[0];
                double tp = b + 1 < f.size() && f.get(b + 1)[2] < 0 ? (f.get(b + 1)[0] - f.get(b)[0]) / p - s[0] : Double.NaN;
                long tl = Double.isNaN(tp) ? 0 : Math.round(tp) - 1;
                if (tl >= 2) tailYes++;
                pairs++;
                pts.add(new long[]{e, len});
                xs.append(String.format(Locale.US, "; k %d: exposure %.3f ms, length %.3f ms (%+.3f), tail %d periods",
                        s[0], e / 1e6, len / 1e6, (len - e) / 1e6, tl));
                xs.append(String.format(Locale.US, " (1st frame %+.3f)", (f.get(a)[0] - f.get(a0)[0] - len) / 1e6));
            }
            int lat = 0;
            for (int q = 1; q < latN.length; q++) if (latN[q] > 0 && latN[q] >= latN[lat]) lat = q;
            String info = String.format(Locale.US, "period %.1f us, latencies %s%s", p / 1e3, lats, xs);
            if (lat == 0 || latN[lat] < 4) return new Object[]{null, "latency unclear (" + info + ")"};
            // dev12n (user 2026-12-15, Beam Pro: 4 or 5 frames at random, the same request phase): a camera whose
            // delay is not constant can not land long frames together with another phone - a clear reason, no
            // values (one outlier is fine: Pixel 4 had 7,..,6,..,7)
            int tot = 0;
            StringBuilder dl = new StringBuilder();
            for (int q = 1; q < latN.length; q++) {
                if (latN[q] == 0) continue;
                tot += latN[q];
                dl.append(dl.length() > 0 ? " or " : "").append(q);
            }
            if (latN[lat] < 0.8 * tot) {
                return new Object[]{null, String.format(Locale.US, "this camera's delay is not constant (%s frames at "
                        + "random) - long frames can not land together: not used on this phone%s | %s", dl,
                        maxE < 1_000_000_000L ? String.format(Locale.US, " (longest exposure also only %.2f s)", maxE / 1e9) : "",
                        info)};
            }
            if (pts.size() < 3 || pts.size() < LT_K.length - 1) return new Object[]{null, "only " + pts.size()
                    + " long-frame pairs measured (" + info + ")"};
            java.util.Collections.sort(pts, (x, y) -> Long.compare(x[0], y[0]));
            long[] e = new long[pts.size()], l = new long[pts.size()];
            for (int q = 0; q < e.length; q++) {
                e[q] = pts.get(q)[0];
                l[q] = pts.get(q)[1];
            }
            LongCal c = new LongCal(lat, tailYes * 2 > pairs, e, l);
            if (!c.plausible()) return new Object[]{null, "implausible table " + c.text() + " (" + info + ")"};
            return new Object[]{c, info};
        }

        String lastVerify = "";

        /** The verification blocks: null = passed, else why not. */
        String verify() {
            java.util.ArrayList<long[]> f = sortedFrames();
            double p = period(f);
            if (p <= 0) return "too few stream frames";
            StringBuilder vs = new StringBuilder();
            int blocks = 0;
            String bad = null;
            for (int i = 0; i < steps.size(); i++) {
                int[] s = steps.get(i);
                if (s[2] == 0) continue;
                blocks++;
                int lat = latencyOf(f, i);
                vs.append(String.format(Locale.US, "%sk %d: latency %d, lengths", vs.length() > 0 ? "; " : "", s[0], lat));
                if (lat != measured.lat && bad == null) bad = String.format(Locale.US, "k %d block: latency %d, measured %d",
                        s[0], lat, measured.lat);
                // dev12j: the MEAN error per frame within allowNs (it adds up over a block), each frame within JITTER_NS
                double sum = 0, allow = LongCal.allowNs(s[0], p);
                int n = 0;
                for (int c = 1; c < s[1]; c++) {
                    int a = indexOf(f, 100 * (c - 1) + i), b = indexOf(f, 100 * c + i);
                    if (a < 0 || b != a + 1) {
                        vs.append(" missing");
                        if (bad == null) bad = "k " + s[0] + " block: frame missing or not back to back";
                        continue;
                    }
                    double err = f.get(b)[0] - f.get(a)[0] - s[0] * p;
                    vs.append(String.format(Locale.US, " %+.3f ms", err / 1e6));
                    sum += err;
                    n++;
                    if (Math.abs(err) > LongCal.JITTER_NS && bad == null) {
                        bad = String.format(Locale.US, "k %d block: a frame %+.3f ms off its planned length (limit %.1f ms)",
                                s[0], err / 1e6, LongCal.JITTER_NS / 1e6);
                    }
                }
                if (n > 0) {
                    vs.append(String.format(Locale.US, ", mean %+.3f ms (limit %.3f)", sum / n / 1e6, allow / 1e6));
                    if (Math.abs(sum / n) > allow && bad == null) bad = String.format(Locale.US,
                            "k %d block: frames %+.3f ms off their planned length (limit %.3f ms)", s[0], sum / n / 1e6, allow / 1e6);
                }
            }
            lastVerify = vs.toString();
            if (blocks == 0) return "no verification block";
            return bad == null ? null : bad + " (" + lastVerify + ")";
        }
    }

    // ------------------------------------------------------------------ V0.207 dev03: latency probe (TEST)

    /** TEST BUILD: after every HDR+ burst, measure the request-to-frame latency (markers + two long frames). */
    static final boolean LATENCY_PROBE = false;    // off (test builds only: V0.207 dev03..dev05b, V0.208 dev10)
    static final int PROBE_START = 30, PROBE_MARKERS = 10, PROBE_SPACING = 3, PROBE_LONG = 2;
    /**
     * dev05: 7a (dev04): a frame lasts max(previous request's frame duration, own exposure + ~0.38 ms). So a long
     * frame keeps the NORMAL frame duration and gets exposure = k periods - 0.38 ms: the frame then lasts exactly
     * k periods and the next one is normal. X0 = 8 periods, X1 = 4 periods (two points for the overhead).
     */
    static final int[] PROBE_LONG_PERIODS = {8, 4};
    static final long PROBE_OVH_NS = 449_000L;      // dev05b: measured (dev05: 0.448 / 0.449 ms)
    /** where the long frames are submitted (periods after T, phase 0.5) */
    static final double[] PROBE_LONG_AT = {62.5, 84.5};
    private volatile LatencyProbe probe;

    /** Collects the submits and every frame result of one probe; writes Info/latency_<seq>_...csv. */
    private static final class LatencyProbe {
        final android.content.Context ctx;
        final int seq;
        final long targetMaster, periodNs;
        final LedCapture.Clock clock;
        final StringBuilder sb = new StringBuilder();
        final long startNs = SystemClock.elapsedRealtimeNanos();
        int pending = PROBE_MARKERS + PROBE_LONG;
        int after = -1;                              // frames still logged after the last tagged one
        boolean done;
        long lastTs;                                 // dev05b: the real frame period from the normal frames
        final double[] iv = new double[60];
        int ivN;

        /** Median interval of the recent normal frames (local clock), 0 if too few. */
        synchronized double measuredPeriod() {
            int n = Math.min(ivN, iv.length);
            if (n < 10) return 0;
            double[] v = java.util.Arrays.copyOf(iv, n);
            java.util.Arrays.sort(v);
            return n % 2 == 1 ? v[n / 2] : 0.5 * (v[n / 2 - 1] + v[n / 2]);
        }

        LatencyProbe(android.content.Context ctx, int seq, long targetMaster, LedCapture.Clock clock, long periodNs) {
            this.ctx = ctx;
            this.seq = seq;
            this.targetMaster = targetMaster;
            this.clock = clock;
            this.periodNs = periodNs;
            sb.append("# latency probe, burst #").append(seq).append(", ").append(android.os.Build.MODEL)
                    .append(", period ").append(periodNs).append(" ns, T ").append(targetMaster).append('\n');
            sb.append("# Q;tag;submitLocalNs;submitMasterNs;plannedPhase\n");
            sb.append("# F;frameNumber;tag;sensorTsLocalNs;sensorTsMasterNs;exposureNs;frameDurationNs;iso;resultLocalNs\n");
        }

        synchronized void submit(String tag, long localNs, double planned) {
            sb.append(String.format(Locale.US, "Q;%s;%d;%d;%.3f\n", tag, localNs, clock.toMaster(localNs), planned));
        }

        synchronized void frame(long fn, String tag, long ts, long exp, long dur, int iso) {
            if (done) return;
            sb.append(String.format(Locale.US, "F;%d;%s;%d;%d;%d;%d;%d;%d\n", fn, tag, ts, clock.toMaster(ts), exp, dur, iso,
                    SystemClock.elapsedRealtimeNanos()));
            if (lastTs != 0 && !tag.startsWith("X")) {
                double d = ts - lastTs;
                if (d > 0.9 * periodNs && d < 1.1 * periodNs) iv[ivN++ % iv.length] = d;
            }
            lastTs = tag.startsWith("X") ? 0 : ts;
            if (tag.startsWith("P") || tag.startsWith("X")) {
                if (--pending <= 0) after = 40;
            } else if (after > 0 && --after == 0) {
                finish("ok");
            }
            if (SystemClock.elapsedRealtimeNanos() - startNs > 10_000_000_000L) finish("timeout, " + pending + " missing");
        }

        synchronized void finish(String why) {
            if (done) return;
            done = true;
            sb.append("# end: ").append(why).append('\n');
            try {
                Downloads.Out out = Downloads.open(ctx, "Info/" + Downloads.fileName("latency_" + seq, "csv"), "text/csv");
                out.stream.write(sb.toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                out.stream.close();
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * Markers P0..P9: requests identical to the stream's, submitted at frame phases 5 % .. 95 %, 3 frames
     * apart, starting 30 periods after T (after the burst window). Then X0 / X1: RAW-only long frames of 8 / 4
     * stream periods (normal frame duration, exposure k periods - overhead), submitted at phase 50 % (dev05:
     * does the stream stay exactly on the grid, no CAMERA correction?).
     */
    private void startLatencyProbe(android.content.Context ctx, int seq, long targetMaster, LedCapture.Clock clock, long periodNs) {
        if (probe != null && !probe.done) return;
        LatencyProbe lp = new LatencyProbe(ctx, seq, targetMaster, clock, periodNs);
        probe = lp;
        long nowM = clock.toMaster(SystemClock.elapsedRealtimeNanos());
        if (nowM == Long.MIN_VALUE) {
            lp.finish("no master clock");
            return;
        }
        for (int m = 0; m < PROBE_MARKERS + PROBE_LONG; m++) {
            final boolean isLong = m >= PROBE_MARKERS;
            final double planned = isLong ? 0.5 : 0.05 + 0.1 * m;
            double at = isLong ? PROBE_LONG_AT[m - PROBE_MARKERS] : PROBE_START + PROBE_SPACING * m + planned;
            long waitMs = Math.max(0, (targetMaster + Math.round(at * periodNs) - nowM) / 1_000_000L);
            final int mm = m;
            handler.postDelayed(() -> {
                Settings a = active;
                if (probe != lp || lp.done) return;
                if (a == null || session == null) {
                    lp.finish("no session");
                    return;
                }
                try {
                    if (!isLong) {
                        CaptureRequest r = buildRequest(a, a.periodNs, "P" + mm);
                        lp.submit("P" + mm, SystemClock.elapsedRealtimeNanos(), planned);
                        session.capture(r, callback, handler);
                    } else if (rawReader != null) {
                        int j = mm - PROBE_MARKERS;
                        long per = a.periodNs + trimNs;
                        double real = lp.measuredPeriod();    // dev05b: the sensor's real period (33.547 vs 33.557 ms)
                        if (real <= 0) {
                            lp.finish("no measured period");
                            return;
                        }
                        long exp = Math.round(PROBE_LONG_PERIODS[j] * real) - PROBE_OVH_NS;
                        CaptureRequest r = buildRequest(a, per, "X" + j, exp, a.iso);
                        lp.submit("X" + j, SystemClock.elapsedRealtimeNanos(), planned);
                        synchronized (lp) {
                            lp.sb.append("# long frame X").append(j).append(": ").append(PROBE_LONG_PERIODS[j])
                                    .append(" periods, duration ").append(per).append(" ns, exposure ").append(exp)
                                    .append(" ns, trim ").append(trimNs).append(" ns, measured period ")
                                    .append(String.format(Locale.US, "%.1f", real)).append(" ns\n");
                        }
                        session.capture(r, callback, handler);
                    } else {
                        lp.finish("no RAW stream");
                    }
                } catch (Exception e) {
                    lp.finish("error " + e);
                }
            }, waitMs);
        }
    }

    /** Photo mode: optical stabilisation on (if the lens has it); video: the camera's default. */
    private void applyOis(CaptureRequest.Builder b, Settings s) {
        if (!s.photoMode || chars == null) return;
        int[] modes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION);
        if (modes == null) return;
        for (int m : modes) {
            if (m == CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON) {
                b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON);
                return;
            }
        }
    }

    // ------------------------------------------------------------------ tone curve

    /** Frame time not available for the exposure (readout / blanking reserve). */
    static final long EXPOSURE_MARGIN_NS = 1_200_000L;
    static final String[] TONES = {"standard", "soft", "strong"};
    private static final float[][] toneCurves = new float[3][];

    /**
     * Highlight roll-off curve (linear in -> sRGB out). Exposure for the highlights (AE) leaves the
     * scene ~1-2 EV darker; this curve lifts mid-tones and shadows by b = 2 (soft) or 4 (strong)
     * and compresses the highlights (extended Reinhard, white point 1 -> 1), so bright areas keep
     * their detail instead of clipping. Same curve for R, G, B.
     */
    private static float[] toneCurve(int tone, int maxPoints) {
        if (toneCurves[tone] != null) return toneCurves[tone];
        double boost = tone == 2 ? 4 : 2;
        // evenly spaced points, as many as allowed: the Pixel HAL resamples the curve on a
        // uniform grid (unevenly spaced points gave a blotchy, posterized image)
        int n = Math.max(32, Math.min(256, maxPoints));
        float[] c = new float[n * 2];
        for (int i = 0; i < n; i++) {
            double xs = i / (double) (n - 1);
            double xb = xs * boost;
            double y = xb * (1 + xb / (boost * boost)) / (1 + xb);
            double srgb = y <= 0.0031308 ? 12.92 * y : 1.055 * Math.pow(y, 1 / 2.4) - 0.055;
            c[2 * i] = (float) xs;
            c[2 * i + 1] = (float) Math.max(0, Math.min(1, srgb));
        }
        toneCurves[tone] = c;
        return c;
    }

    private void applyTone(CaptureRequest.Builder b, int tone) {
        if (tone <= 0 || tone >= TONES.length) return;
        if (!CameraInfo.has(chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES),
                CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)) return;
        Integer mp = chars.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS);
        float[] c = toneCurve(tone, mp == null ? 64 : mp);
        b.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE);
        b.set(CaptureRequest.TONEMAP_CURVE, new android.hardware.camera2.params.TonemapCurve(c, c, c));
    }

    // ------------------------------------------------------------------ white balance + focus

    static final int WB_AUTO = 0, WB_PRESET = 1, WB_COPY = 2;

    /** White balance and focus: changes only the repeating request (no camera restart). */
    static final class Look {
        final int wbMode, awbPreset;          // awbPreset = CONTROL_AWB_MODE_* for WB_PRESET
        final float[] gains;                  // WB_COPY: R, Geven, Godd, B (null = not locked yet)
        final int[] xform;                    // WB_COPY: 3x3 rationals as 18 ints
        final boolean focusManual;
        final float diopters;                 // manual focus distance (1 / metres; 0 = infinity)

        Look(int wbMode, int awbPreset, float[] gains, int[] xform, boolean focusManual, float diopters) {
            this.wbMode = wbMode;
            this.awbPreset = awbPreset;
            this.gains = gains;
            this.xform = xform;
            this.focusManual = focusManual;
            this.diopters = diopters;
        }

        boolean same(Look o) {
            return o != null && o.wbMode == wbMode && o.awbPreset == awbPreset
                    && java.util.Arrays.equals(o.gains, gains) && java.util.Arrays.equals(o.xform, xform)
                    && o.focusManual == focusManual && o.diopters == diopters;
        }
    }

    interface FocusCallback {
        void onFocused(float diopters, boolean sharp);
    }

    private volatile Look look = new Look(WB_AUTO, CaptureRequest.CONTROL_AWB_MODE_AUTO, null, null, false, 0);
    private volatile android.hardware.camera2.params.MeteringRectangle tapRegion;
    private volatile FocusCallback tapCallback;
    private volatile long tapStartNs;
    private volatile boolean tapTriggered;
    private boolean afTriggerNext;            // camera thread: next built request starts the AF scan
    // latest values measured by this camera (for "copy" white balance and the focus display)
    volatile android.hardware.camera2.params.RggbChannelVector lastGains;
    volatile android.hardware.camera2.params.ColorSpaceTransform lastXform;
    volatile float lastFocusDiopters = -1;
    volatile android.hardware.camera2.params.RggbChannelVector appliedGains;   // in use (any mode)
    volatile boolean appliedAwbOff;

    // white balance calibration: the camera applies its presets one by one; gains/matrix recorded
    interface WbCalCallback {
        void done(float[][] gains, int[][] xforms);      // null entries = preset not measured
    }

    private volatile int[] calPresets;
    private int calIdx, calFrames;
    private float[][] calGains;
    private int[][] calXforms;
    private WbCalCallback calCallback;
    private long calStartNs;

    void calibrateWb(int[] presets, WbCalCallback cb) {
        handler.post(() -> {
            if (active == null || session == null || calPresets != null) {
                cb.done(null, null);
                return;
            }
            calIdx = 0;
            calFrames = 0;
            calGains = new float[presets.length][];
            calXforms = new int[presets.length][];
            calCallback = cb;
            calStartNs = android.os.SystemClock.elapsedRealtimeNanos();
            calPresets = presets;
            refreshRepeating();
        });
    }

    /** Camera thread: one result during the calibration. */
    private void onCalResult(TotalCaptureResult result) {
        int[] presets = calPresets;
        Integer awb = result.get(CaptureResult.CONTROL_AWB_MODE);
        boolean timeout = android.os.SystemClock.elapsedRealtimeNanos() - calStartNs > 15_000_000_000L;
        if (!timeout && (awb == null || awb != presets[calIdx])) return;     // request still in flight
        android.hardware.camera2.params.RggbChannelVector g = result.get(CaptureResult.COLOR_CORRECTION_GAINS);
        android.hardware.camera2.params.ColorSpaceTransform x = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM);
        if (!timeout && ++calFrames < 12) return;                              // let the preset settle
        if (!timeout && g != null && x != null) {
            calGains[calIdx] = new float[]{g.getRed(), g.getGreenEven(), g.getGreenOdd(), g.getBlue()};
            int[] xi = new int[18];
            x.copyElements(xi, 0);
            calXforms[calIdx] = xi;
        }
        calIdx++;
        calFrames = 0;
        if (timeout || calIdx >= presets.length) {
            WbCalCallback cb = calCallback;
            calPresets = null;
            refreshRepeating();
            cb.done(calGains, calXforms);
        } else {
            refreshRepeating();
        }
    }

    /** Applies white balance / focus settings (only rebuilds the repeating request if changed). */
    // shared gains without a colour matrix (CONTROL only phone, 2026-11-22): this camera's own matrix
    // at the moment of the lock (its automatic one; the same model gives the same matrices)
    private volatile android.hardware.camera2.params.ColorSpaceTransform copyXform;

    void setLook(Look l) {
        if (l.same(look)) return;
        if (l.wbMode == WB_COPY && l.gains != null && l.xform == null) {
            if (copyXform == null) copyXform = lastXform;
        } else {
            copyXform = null;
        }
        look = l;
        handler.post(this::refreshRepeating);
    }

    private void refreshRepeating() {
        Settings a = active;
        if (session == null || a == null) return;
        // V0.205 dev02a (#114, green 7a): a look update from the CONTROL during an astro series set the preview as
        // the repeating request; when the queue ran empty at the last frame the camera tried to switch to it
        // ("reconfigureCamera: Can't idle device in 16.02 seconds") -> camera error 4, last frame lost. The
        // preview comes back with the current look when the series ends (resumePreview)
        if (astro != null || astroPending != null) return;
        try {
            session.setRepeatingRequest(buildRequest(a, a.periodNs, "R"), callback, handler);
        } catch (Exception ignored) {
        }
    }

    /**
     * Tap to focus at (u, v) = position in the preview view, 0..1, shown with the display
     * rotation displayDeg; the point is rotated back into sensor coordinates.
     */
    void tapFocus(float u, float v, int displayDeg, FocusCallback cb) {
        handler.post(() -> {
            Settings a = active;
            android.graphics.Rect arr = chars == null ? null
                    : chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            if (a == null || session == null || arr == null || astro != null || astroPending != null) return;   // dev02a: not during astro
            Integer so = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
            float nx, ny;
            switch (((so == null ? 0 : so) - displayDeg + 360) % 360) {
                case 90: nx = v; ny = 1 - u; break;
                case 180: nx = 1 - u; ny = 1 - v; break;
                case 270: nx = 1 - v; ny = u; break;
                default: nx = u; ny = v;
            }
            // the preview is a centred crop of the sensor with the preview's aspect ratio
            float aspect = size.getWidth() / (float) size.getHeight();
            float cw = arr.width(), ch = arr.width() / aspect;
            if (ch > arr.height()) {
                ch = arr.height();
                cw = ch * aspect;
            }
            float x = arr.left + (arr.width() - cw) / 2 + nx * cw;
            float y = arr.top + (arr.height() - ch) / 2 + ny * ch;
            int half = (int) (arr.width() * 0.05f);
            int l = (int) Math.max(arr.left, x - half), t = (int) Math.max(arr.top, y - half);
            int r = (int) Math.min(arr.right - 1, x + half), bo = (int) Math.min(arr.bottom - 1, y + half);
            tapRegion = new android.hardware.camera2.params.MeteringRectangle(l, t, r - l, bo - t,
                    android.hardware.camera2.params.MeteringRectangle.METERING_WEIGHT_MAX);
            tapCallback = cb;
            tapTriggered = false;
            tapStartNs = android.os.SystemClock.elapsedRealtimeNanos();
            try {
                session.setRepeatingRequest(buildRequest(a, a.periodNs, "R"), callback, handler);
                // one ordinary frame (all outputs, same duration) that also starts the AF scan
                afTriggerNext = true;
                CaptureRequest trig = buildRequest(a, a.periodNs, "AF");
                afTriggerNext = false;
                session.capture(trig, callback, handler);
            } catch (Exception e) {
                afTriggerNext = false;
                tapRegion = null;
            }
        });
    }

    private void applyLook(CaptureRequest.Builder b) {
        Look l = look;
        int[] cal = calPresets;
        if (cal != null) {
            b.set(CaptureRequest.CONTROL_AWB_MODE, cal[Math.min(calIdx, cal.length - 1)]);
        } else if (l.wbMode == WB_COPY && l.gains != null && (l.xform != null || copyXform != null)) {
            b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF);
            b.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX);
            b.set(CaptureRequest.COLOR_CORRECTION_GAINS, new android.hardware.camera2.params.RggbChannelVector(
                    l.gains[0], l.gains[1], l.gains[2], l.gains[3]));
            b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, l.xform != null
                    ? new android.hardware.camera2.params.ColorSpaceTransform(l.xform) : copyXform);
        } else if (l.wbMode == WB_PRESET) {
            b.set(CaptureRequest.CONTROL_AWB_MODE, l.awbPreset);
        } else {
            b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO);
        }
        android.hardware.camera2.params.MeteringRectangle tr = tapRegion;
        if (tr != null && afAuto) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
            b.set(CaptureRequest.CONTROL_AF_REGIONS, new android.hardware.camera2.params.MeteringRectangle[]{tr});
        } else if (l.focusManual) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, l.diopters);
        } else if (afContinuous) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        }
        if (afTriggerNext) b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
    }

    /** Camera thread: measured values and the tap-to-focus state machine. */
    volatile String activePhysical = "-";       // lens check: the physical sensor delivering the frames
    volatile String activePhysicalId;           // (null = not a logical camera / not known yet)
    volatile int lookFrames;                    // results of the current session (lens check)

    private void onLookResult(CaptureRequest request, TotalCaptureResult result) {
        if (calPresets != null) onCalResult(result);
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            String ph = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID);
            activePhysicalId = ph;
            lookFrames++;
            Float zr = android.os.Build.VERSION.SDK_INT >= 30 ? result.get(CaptureResult.CONTROL_ZOOM_RATIO) : null;
            String now = (ph == null ? "-" : ph) + " zoom " + zr;
            if (!now.equals(activePhysical)) {
                activePhysical = now;
                android.util.Log.i("CamSyncLens", "active physical camera " + now + " tag " + request.getTag());
            }
        }
        android.hardware.camera2.params.RggbChannelVector g = result.get(CaptureResult.COLOR_CORRECTION_GAINS);
        android.hardware.camera2.params.ColorSpaceTransform x = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM);
        Integer awb = result.get(CaptureResult.CONTROL_AWB_MODE);
        if (g != null) appliedGains = g;
        if (x != null) appliedXform = x;
        if (awb != null) appliedAwbOff = awb == CaptureResult.CONTROL_AWB_MODE_OFF;
        Float lfd = result.get(CaptureResult.LENS_FOCUS_DISTANCE);     // item 38: focus in the info file
        Integer afm = result.get(CaptureResult.CONTROL_AF_MODE);
        if (lfd != null) appliedFocusD = lfd;
        if (afm != null) appliedAfMode = afm;
        if (g != null && x != null && awb != null && awb != CaptureResult.CONTROL_AWB_MODE_OFF) {
            lastGains = g;                    // only values found by the automatic white balance
            lastXform = x;
        }
        Float fd = result.get(CaptureResult.LENS_FOCUS_DISTANCE);
        if (fd != null) lastFocusDiopters = fd;
        if (tapRegion == null) return;
        Object tg = request.getTag();
        if (tg != null && tg.toString().startsWith("AF")) tapTriggered = true;
        Integer st = result.get(CaptureResult.CONTROL_AF_STATE);
        boolean locked = st != null && (st == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
                || st == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED);
        boolean timeout = android.os.SystemClock.elapsedRealtimeNanos() - tapStartNs > 3_000_000_000L;
        if ((tapTriggered && locked) || timeout) {
            FocusCallback cb = tapCallback;
            tapRegion = null;
            tapCallback = null;
            if (cb != null) cb.onFocused(fd != null ? fd : 0,
                    st != null && st == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED);
        }
    }

    private final CameraCaptureSession.CaptureCallback callback = new CameraCaptureSession.CaptureCallback() {
        @Override
        public void onCaptureStarted(CameraCaptureSession cs, CaptureRequest request, long timestamp, long frameNumber) {
            if (cs != session) return;
            Object tag = request.getTag();
            AstroCapture asL = astro;                      // item 8: log the lead-in / spacer timing
            if (asL != null && tag != null && (tag.toString().startsWith("W") || "Z".equals(tag.toString()))) {
                asL.leadStarted(tag.toString(), asL.clock.toMaster(timestamp));
            }
            if (asL != null && tag != null && tag.toString().startsWith("A")) {   // countdown: real timing
                try {
                    int j = Integer.parseInt(tag.toString().substring(1));
                    long tm = asL.clock.toMaster(timestamp);
                    asL.frameStarted(j, tm);
                    if (astroLoop == asL) astroLoopStarted(asL, j, tm);
                } catch (NumberFormatException ignored) {
                }
            }
            if (astroPending == null) return;
            if ("W0".equals(tag) || "W1".equals(tag)) astroLeadStarted(tag.toString(), timestamp);
        }

        @Override
        public void onCaptureFailed(CameraCaptureSession cs, CaptureRequest request,
                                    android.hardware.camera2.CaptureFailure failure) {
            Object tag = request.getTag();
            AstroCapture as = astro;
            if (as != null && tag != null && tag.toString().startsWith("A")) {
                try {
                    int j = Integer.parseInt(tag.toString().substring(1));
                    as.frameFailed(j);
                    if (astroLoop == as) astroLoopStarted(as, j, Long.MIN_VALUE);   // dev02: the chain goes on
                } catch (NumberFormatException ignored) {
                    // not an astro tag
                }
            }
        }

        @Override
        public void onCaptureCompleted(CameraCaptureSession cs, CaptureRequest request, TotalCaptureResult result) {
            if (cs != session) return;
            lastFrameMs = SystemClock.elapsedRealtime();
            Long ts = result.get(CaptureResult.SENSOR_TIMESTAMP);
            if (ts == null) return;
            Object tag = request.getTag();
            String t = tag == null ? "?" : tag.toString();
            AstroCapture asR = astro;
            if (asR != null && (t.startsWith("W") || "Z".equals(t))) {
                Long ex = result.get(CaptureResult.SENSOR_EXPOSURE_TIME), fd = result.get(CaptureResult.SENSOR_FRAME_DURATION);
                asR.leadResult(t, ex == null ? -1 : ex, fd == null ? -1 : fd,
                        request.get(CaptureRequest.SENSOR_EXPOSURE_TIME), request.get(CaptureRequest.SENSOR_FRAME_DURATION));
            }
            CaptureResult rr = rawResult(result);            // V0.204 dev02: the RAW sensor's own result
            RawLevels lv = RawLevels.of(rawChars != null ? rawChars : chars, rr);     // dev03: the frame's real RAW levels
            rawLevels = lv;
            PhotoBurst.lastLevels = lv;
            Long fexp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
            frameExposureNs = fexp == null ? 0 : fexp;    // 2026-11-29 (#43): phase at the END of the exposure
            Integer fiso = result.get(CaptureResult.SENSOR_SENSITIVITY);
            frameIso = fiso == null ? 0 : fiso;           // dev08b: AE waits for frames at the new exposure
            Long fdur = result.get(CaptureResult.SENSOR_FRAME_DURATION);
            frameDurationNs = fdur == null ? 0 : fdur;    // DEVELOPMENT log (#46)
            if (t.startsWith("R")) {                      // dev06: the sensor's real period (7a 33.547 vs 33.557 ms)
                long lt = lastRTs;
                lastRTs = ts;
                if (lt != 0 && frameDurationNs > 0) {
                    double d = ts - lt;
                    if (d > 0.9 * frameDurationNs && d < 1.1 * frameDurationNs) {
                        synchronized (realIv) {
                            realIv[realIvN++ % realIv.length] = d;
                        }
                    }
                }
            } else {
                lastRTs = 0;
            }
            LatencyProbe lp = probe;
            if (lp != null) lp.frame(result.getFrameNumber(), t, ts, frameExposureNs, frameDurationNs,
                    fiso == null ? 0 : fiso);
            LongTest ltest = longTest;                    // V0.208 dev12
            if (ltest != null && !ltest.done) ltest.frame(t, ts, frameExposureNs);
            blockShift(t, ts);
            Long fskew = result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW);
            frameSkewNs = fskew == null ? 0 : fskew;
            Float ffd = result.get(CaptureResult.LENS_FOCUS_DISTANCE);
            frameFocusD = ffd == null ? Float.NaN : ffd;
            Integer fls = result.get(CaptureResult.LENS_STATE);
            frameLensState = fls == null ? -1 : fls;       // 0 stationary, 1 moving
            listener.onFrame(ts, t);
            onLookResult(request, result);
            PhotoCapture ph = photo;
            if (photoWindow && ph != null) ph.onResult(ts, rr);
            Settings act = active;
            if (act != null && act.burst()) burstResults.put(ts, rr);
            if (photoWindow && ph != null) {
                // window: from now until two frames after T (or 3 s as a safety limit)
                long tm = ph.clock.toMaster(ts);
                Settings a = active;
                long p = a != null ? a.periodNs : 33_333_333L;
                if ((tm != Long.MIN_VALUE && tm > ph.targetMaster + 2 * p)
                        || android.os.SystemClock.elapsedRealtimeNanos() - ph.startedNs > 3_000_000_000L) {
                    endPhotoWindow();
                }
            }
            VideoRecorder vr = recorder;
            if (vr != null && t.endsWith(VIDEO_SUFFIX)) {
                vr.onFrame(ts);
                if (recording && vr.doneWriting) stopRecordingOnThread();   // past the stop time
            }
            Analyzer a = analyzer;
            if (a != null) {
                Long exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
                Long skew = result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW);
                Long dur = result.get(CaptureResult.SENSOR_FRAME_DURATION);
                a.onResult(ts, exp == null ? -1 : exp, skew == null ? -1 : skew, dur == null ? -1 : dur);
            }
        }
    };
}
