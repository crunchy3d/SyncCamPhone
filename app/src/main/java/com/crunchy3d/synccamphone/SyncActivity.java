package com.crunchy3d.synccamphone;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.hardware.camera2.CameraManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Master / camera screen of the sync system. */
public class SyncActivity extends Activity {
    static final String EXTRA_ROLE = "role";
    static final String EXTRA_CAMERA = "camera";
    static final String EXTRA_SIDE = "side";      // Downloads.SIDE_* (asked at every start)
    static final int ROLE_MASTER_CAMERA = 0, ROLE_CAMERA = 1, ROLE_MASTER_ONLY = 2;

    private static final int GREEN = 0xFF66BB6A, YELLOW = 0xFFFFCA28, RED = 0xFFEF5350, GREY = 0xFF808080;

    private int role;
    private MasterNode master;
    private CameraNode camera;
    private SyncCamera syncCamera;            // local camera (master+camera and camera roles)
    private final PhaseAligner aligner = new PhaseAligner();
    private LedCapture led;                   // LED detection / capture on the local camera
    private int seenCaptureSeq = -1;
    private long ledPendingSinceMs;           // V0.109: LED stream requested but not there -> give up after 10 s
    /**
     * V0.109 (#48): this phone's timestamp offset, + = its pictures are really LATER than its SENSOR_TIMESTAMPs
     * say (a fixed delay of the camera HAL, e.g. Pixel 8a vs Beam Pro 5.6 ms, measured with a rotating LED).
     * Added to all frame times of this phone (alignment, photo / video frame choice). Stored on the phone.
     */
    private volatile long tsOffsetNs;
    private EditText tsOffsetEdit;
    static final double TS_OFFSET_MAX_MS = 50;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private TextView header, table, logView, syncView;

    /** Sync display: green <= 50 us, yellow <= 1 ms, red above or unknown (< 0). */
    // qNs <= -2: MEASURING (#5, 2026-11-25) - the frame phase is paused after a correction step but the clock
    // is fine: yellow with the last measured value (-2 - qNs) instead of a red "…"
    /** dev12j: until this time (elapsedRealtime ms) the SYNC line says TEST (grey): the Long-frame test moves the
     *  frames off the common rhythm on purpose (phase up to +-11 ms), back in ~4 s after it */
    static volatile long syncTestUntilMs;

    private static void showSync(TextView v, long qNs, String detail) {
        if (SystemClock.elapsedRealtime() < syncTestUntilMs) {
            SpannableStringBuilder sb = new SpannableStringBuilder();
            dot(sb, 0xFF9E9E9E);
            int s = sb.length();
            sb.append("SYNC TEST (Long-frame test)");
            sb.setSpan(new ForegroundColorSpan(0xFF9E9E9E), s, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            v.setText(sb);
            return;
        }
        boolean measuring = qNs <= -2;
        if (measuring) qNs = -2 - qNs;
        int color = qNs < 0 ? RED : measuring ? YELLOW : qNs <= 100_000 ? GREEN : qNs <= 1_000_000 ? YELLOW : RED;
        String q = qNs < 0 ? "…" : (qNs < 1_000_000 ? String.format(Locale.US, "±%d µs", Math.round(qNs / 1e3))
                : String.format(Locale.US, "±%.1f ms", qNs / 1e6)) + (measuring ? " (measuring)" : "");
        SpannableStringBuilder sb = new SpannableStringBuilder();
        dot(sb, color);
        int s = sb.length();
        sb.append("SYNC ").append(q);
        sb.setSpan(new ForegroundColorSpan(color), s, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (!detail.isEmpty()) sb.append("  ").append(detail);
        v.setText(sb);
    }

    /** Sync quality of a camera: |phase error| + clock uncertainty (ns), or -1 if unknown. */
    private static long quality(boolean isRef, boolean phaseValid, double phaseUs, double clockErrUs) {
        if (clockErrUs < 0) return -1;
        if (isRef) return Math.round(clockErrUs * 1e3);
        if (!phaseValid) return -1;
        return Math.round((Math.abs(phaseUs) + clockErrUs) * 1e3);
    }

    // last known quality per camera: the phase is unknown for ~0.5 s after each correction step,
    // which only makes the sync better - keep showing the last value for up to 3 s
    private final java.util.Map<String, long[]> lastQuality = new java.util.HashMap<>();

    private long held(String key, long q) {
        return held(key, q, false);
    }

    /** As held(); clockOk: 3..15 s after the last value, -2 - last ("measuring", yellow) instead of -1. */
    private long held(String key, long q, boolean clockOk) {
        long now = SystemClock.elapsedRealtime();
        if (q >= 0) {
            lastQuality.put(key, new long[]{q, now});
            return q;
        }
        long[] l = lastQuality.get(key);
        if (l == null) return -1;
        if (now - l[1] < 3000) return l[0];
        return clockOk && now - l[1] < 15000 ? -2 - l[0] : -1;
    }

    /** The value of a held() result: >= 0, or -1 when unknown ("measuring" counts as its last value). */
    private static long qValue(long q) {
        return q <= -2 ? -2 - q : q;
    }
    private EditText fpsEdit, expEdit, isoEdit, capEdit, asymEdit, videoEdit, soundEdit, distEdit, bitrateEdit;
    private Button startButton, alignButton, stopButton, captureButton, recordButton, modeButton, photoButton;
    private Button wbButton, lockWbButton, focusButton;
    private int wbChoice;
    private EditText kelvinEdit, tintEdit;
    private TextView awbText;
    private android.hardware.camera2.CameraCharacteristics camChars;
    // "auto shared" (default): automatic white balance measured on all phones at AE, combined and
    // locked on all - both phones of a stereo pair get the same colours
    private static final String[] WB_NAMES = {"auto shared", "auto", "K", "daylight", "cloudy", "shade",
            "incandescent", "fluorescent", "copy"};
    private static final int[] WB_PRESETS = {0, 0, 0, android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT,
            android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT,
            android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE_SHADE,
            android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT,
            android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT, 0};

    private static float metresToDiopters(double m) {
        return m <= 0 || m > 1000 ? 0f : (float) (1 / m);
    }

    private static String focusText(float d) {
        return d > 0.001f ? String.format(Locale.US, "%.2f m", 1 / d) : "infinity";
    }

    private void applyWbChoice() {
        String n = WB_NAMES[wbChoice];
        if (n.equals("auto") || n.equals("auto shared")) {
            master.wbMode = SyncCamera.WB_AUTO;
        } else if (n.equals("K")) {
            applyKelvin();
            return;
        } else if (n.equals("copy")) {
            master.wbMode = SyncCamera.WB_COPY;     // values come with "Lock WB"
        } else {
            master.wbMode = SyncCamera.WB_PRESET;
            master.awbPreset = WB_PRESETS[wbChoice];
        }
        master.lookChanged("WB " + n + (n.equals("copy") && master.wbGains == null ? " (press Lock WB)" : ""));
    }

    private ColorTemp wbTable;                 // K calibration from the camera's presets (master)

    // V0.204 dev02: the K calibration per lens - a wide / tele sensor needs other gains for the same K
    // ("table" = main lens, as before; "table_1" / "table_2" = wide / tele); not calibrated -> the main lens's
    private String wbKey() {
        return curLens == null || curLens.kind == Lenses.MAIN ? "table" : "table_" + curLens.kind;
    }

    private void loadWbTable() {
        android.content.SharedPreferences p = getSharedPreferences("wb", MODE_PRIVATE);
        String t = p.getString(wbKey(), null);
        if (t == null) t = p.getString("table", null);
        wbTable = ColorTemp.parse(t);
    }

    private double estimateK(android.hardware.camera2.params.RggbChannelVector g) {
        return wbTable == null ? Double.NaN : wbTable.estimate(g);
    }

    /** "Calibrate WB": the master camera applies its presets; the table is saved on this phone. */
    private void calibrateWb() {
        calibrateWb(null);
    }

    /** then: run after a successful calibration (the Kelvin slider calibrates by itself the first time). */
    private void calibrateWb(Runnable then) {
        if (syncCamera == null || !syncCamera.isStreaming()) {
            master.log.add("Calibrate WB: start the master camera first");
            showRedNote(syncCamera == null ? "White balance in K needs a camera on the CONTROL phone"
                    : "Calibrate WB: the camera is not running yet");
            return;
        }
        if (wbCalibrating) return;
        wbCalibrating = true;
        master.log.add("Calibrate WB: presets ... (about 3 s)");
        showNote("Calibrating white balance (about 3 s) ...");
        syncCamera.calibrateWb(ColorTemp.PRESETS, (g, x) -> ui.post(() -> {
            wbCalibrating = false;
            ColorTemp t = g == null ? null : ColorTemp.fromPresets(ColorTemp.PRESET_K, g, x);
            if (t == null) {
                master.log.add("Calibrate WB failed");
                showRedNote("White balance calibration failed - try again");
                return;
            }
            wbTable = t;
            if (!App.resetting) getSharedPreferences("wb", MODE_PRIVATE).edit().putString(wbKey(), t.serialize()).apply();
            master.log.add("WB calibrated: " + t.describe());
            showNote("White balance calibrated");
            if (then != null) then.run();
        }));
    }

    private boolean wbCalibrating;

    /** White balance from the K and tint fields, from the preset calibration. */
    private void applyKelvin() {
        double k = Math.max(1800, Math.min(12000, parse(kelvinEdit, 5000)));
        double tint = Math.max(-150, Math.min(150, parse(tintEdit, 0)));
        if (wbTable == null) {
            // not calibrated yet (e.g. a new install): calibrate once by itself, then apply the K value
            // (user 2026-11-24: the slider changed nothing - only a line in the log said why)
            calibrateWb(this::applyKelvin);
            return;
        }
        ColorTemp.Result r = wbTable.compute(k, tint);
        if (r == null) {
            showRedNote("White balance " + Math.round(k) + " K: not possible with this calibration");
            return;
        }
        master.wbGains = r.gains;
        master.wbXform = r.xform;
        master.wbMode = SyncCamera.WB_COPY;            // sent like copied values
        master.lookChanged(String.format(Locale.US, "WB %.0f K tint %+.0f (gains R %.2f B %.2f)", k, tint,
                r.gains[0], r.gains[3]));
    }

    /** Copies the master camera's current automatic white balance to all cameras (fixed). */
    private void lockWb() {
        if (syncCamera == null || syncCamera.lastGains == null || syncCamera.lastXform == null) {
            master.log.add("Lock WB: the master camera must run with WB auto first");
            return;
        }
        android.hardware.camera2.params.RggbChannelVector g = syncCamera.lastGains;
        int[] x = new int[18];
        syncCamera.lastXform.copyElements(x, 0);
        master.wbGains = new float[]{g.getRed(), g.getGreenEven(), g.getGreenOdd(), g.getBlue()};
        master.wbXform = x;
        master.wbMode = SyncCamera.WB_COPY;
        wbChoice = WB_NAMES.length - 1;
        double k = estimateK(g);
        if (!Double.isNaN(k)) kelvinEdit.setText(String.format(Locale.US, "%.0f", k));
        master.lookChanged(String.format(Locale.US, "WB locked: gains R %.2f G %.2f B %.2f",
                g.getRed(), g.getGreenEven(), g.getBlue()));
    }
    private int startedRecordId = -1;
    private volatile int deviceDegrees;       // physical rotation (0/90/180/270) for the video flag
    private android.view.OrientationEventListener orientationListener;
    private GraphView graph;
    private boolean graphShowsPhase;
    private final ArrayDeque<String> logLines = new ArrayDeque<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        RemoteTrigger.appCtx = getApplicationContext();
        // dev04: after a reset the old activity's threads may still be ending: keep blocking saves for 2 s
        if (App.resetting) ui.postDelayed(() -> App.resetting = false, 2000);
        role = getIntent().getIntExtra(EXTRA_ROLE, ROLE_CAMERA);
        tsOffsetNs = Math.round(getSharedPreferences("device", MODE_PRIVATE).getFloat(tsKey(Lenses.MAIN), 0f) * 1e6);
        Leveller.I.levelOffset = getSharedPreferences("device", MODE_PRIVATE).getFloat("levelOffset", 0f);   // V0.206
        Leveller.I.pitchOffset = getSharedPreferences("device", MODE_PRIVATE).getFloat("pitchOffset", 0f);
        LongCal.load(this);                                  // V0.208 dev12: this phone's Long-frame test
        Downloads.side = Math.max(0, Math.min(2, getIntent().getIntExtra(EXTRA_SIDE, Downloads.SIDE_MONO)));
        lenses = Lenses.detect(getSystemService(CameraManager.class));
        curLens = Lenses.find(lenses, Lenses.MAIN);
        Lenses.Lens tele = Lenses.find(lenses, Lenses.TELE);       // dev05: the zoom found earlier on this phone
        if (tele != null) {
            float tz = getSharedPreferences("device", MODE_PRIVATE).getFloat("teleZoom_" + tele.cameraId, 0f);
            if (tz >= tele.zoom && tz <= tele.maxZoom) tele.zoom = tz;
        }
        String cameraId = curLens != null ? curLens.cameraId : "0";
        try {
            camChars = getSystemService(CameraManager.class).getCameraCharacteristics(cameraId);
        } catch (Exception ignored) {
        }
        loadWbTable();

        TextureView preview = role == ROLE_CAMERA ? buildCameraUi() : buildMasterUi();
        String after = afterRestart;                          // dev08: message of a reset / load
        if (after != null) {
            afterRestart = null;
            ui.post(() -> infoDialog("Done", after));
        }
        if (preview != null) {
            syncCamera = new SyncCamera(getSystemService(CameraManager.class), cameraId, preview, this::onFrame);
        }
        try {
            if (role == ROLE_CAMERA) {
                camera = new CameraNode(this);
                camera.tsOffsetUs = Math.round(tsOffsetNs / 1e3);
            // a new photo is started at once (zero-lag burst: the ring holds only ~0.27 s)
            camera.onNewPhoto = () -> ui.post(() -> checkPhoto(camera.photoSeq, camera.photoTime, camera.running));
                camera.aligner = aligner;
                camera.start();
            } else {
                master = new MasterNode(SyncNet.deviceName(this), role == ROLE_MASTER_CAMERA);
                master.driftPrefs = getSharedPreferences("drift", MODE_PRIVATE);   // dev06
                master.appCtx = getApplicationContext();          // V0.207 dev01 (#64): Wi-Fi-bound replies
                loadPhotoPrefs();
                master.start();
                // dev07 (2026-11-29): the CONTROL's Wi-Fi must not sleep either (CameraNode holds the same
                // lock): without it the CAMERA's pings arrived up to ~100 ms late in some runs (power save)
                android.net.wifi.WifiManager wm = getSystemService(android.net.wifi.WifiManager.class);
                masterWifiLock = wm.createWifiLock(android.os.Build.VERSION.SDK_INT >= 29
                        ? android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                        : android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, App.NAME + " control");
                masterWifiLock.acquire();
            }
        } catch (Exception e) {
            header.setText("Network error: " + e.getMessage());
        }
        // highest 3D_/2D_ file numbers on this phone: the master continues after the highest of all
        Downloads.clash = "-";                           // dev11: the note of a former session is not repeated
        final MasterNode mn0 = master;
        final CameraNode cn0 = camera;
        new Thread(() -> {
            int[] mx = Downloads.maxNumbers(this);
            if (mn0 != null) {
                mn0.ownMaxImg = mx[0];
                mn0.ownMaxVid = mx[1];
            }
            if (cn0 != null) {
                cn0.maxImg = mx[0];
                cn0.maxVid = mx[1];
            }
        }, "scan-numbers").start();
        if (syncCamera != null) {
            LedCapture.Clock clock = frameClock();
            led = new LedCapture(this, SyncNet.deviceName(this), clock);
            syncCamera.analyzer = led;
            if (camera != null) camera.led = led;
        }
        orientationListener = new android.view.OrientationEventListener(this) {
            @Override
            public void onOrientationChanged(int deg) {
                if (deg == ORIENTATION_UNKNOWN) return;
                deviceDegrees = ((deg + 45) / 90 * 90) % 360;
            }
        };
        if (orientationListener.canDetectOrientation()) orientationListener.enable();
        if (master != null) {
            seenCaptureSeq = master.captureSeq;
            seenPhotoSeq = master.photoSeq;
            ui.postDelayed(() -> sendState(true, true), 300);   // cameras start by themselves, Align on
        }
        ui.post(tick);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (resumedOnce && syncCamera != null) syncCamera.onResume();
        resumedOnce = true;
    }

    private boolean resumedOnce;

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        if (syncCamera != null) syncCamera.onPause();
        Leveller.I.setActive(this, false);                  // V0.206 dev01 (on again by the tick)
        Stillness.I.setActive(this, false);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        ui.removeCallbacks(tick);
        if (led != null) led.stop();
        if (orientationListener != null) orientationListener.disable();
        if (syncCamera != null) syncCamera.release();
        if (master != null) master.stop();
        if (masterWifiLock != null && masterWifiLock.isHeld()) masterWifiLock.release();
        if (camera != null) camera.stop();
    }

    private android.net.wifi.WifiManager.WifiLock masterWifiLock;   // dev07: CONTROL phone

    // ------------------------------------------------------------------ local camera

    /** Called on the camera thread for every frame. */
    private void onFrame(long timestampNs, String tag) {
        // 2026-11-29 (#43): the phase is measured at the END of the exposure. SENSOR_TIMESTAMP is the start; an
        // exposure change moves the start although the readout grid stays (run 1: +150 us in 0.5 s, no step sent)
        long expNs = syncCamera.frameExposureNs;
        // 2026-11-29: the timestamp cleaning (FrameClock) was removed again (user): with displaced timestamps
        // lasting longer than its 30 frames it turned a slow disturbance into a jump of up to 500 us
        long pts = timestampNs + expNs + tsOffsetNs;      // V0.109: + this phone's timestamp offset
        if (FrameLog.ENABLED) {                           // dev06b: a new log file for every camera session (standby)
            int g = syncCamera.sessionGeneration();
            if (g != logGen) {
                if (logGen != Integer.MIN_VALUE) {
                    if (frameLog != null) frameLog.close();
                    if (ctrlLog != null) ctrlLog.close();
                    frameLog = null;
                    ctrlLog = null;
                    ctrlGrid0 = 0;
                }
                logGen = g;
            }
        }
        if (master != null) {
            // master's own camera: master time = local time; it is the reference, never steers
            master.gridShiftNs = expNs;
            aligner.onFrame(pts, tag, null, false, syncCamera);
            if (FrameLog.ENABLED) {                       // DEVELOPMENT (#46): why the CONTROL grid jumps
                if (ctrlLog == null) ctrlLog = new FrameLog(this, "frames_ctrl");
                long g0 = aligner.ownT0;
                double p = aligner.ownPeriodNs;
                double g = Double.NaN;
                if (g0 != 0 && p > 0) {
                    if (ctrlGrid0 == 0) ctrlGrid0 = g0;
                    double d = (double) (g0 - ctrlGrid0);
                    g = d - p * Math.rint(d / p);
                }
                ctrlLog.control(timestampNs, tag, expNs, syncCamera.frameDurationNs, g, syncCamera.frameSkewNs,
                        syncCamera.frameFocusD, syncCamera.frameLensState, 0);
            }
        } else if (camera != null) {
            boolean correct = camera.running && camera.align && !camera.isReference();
            long tm = camera.toMaster(pts);
            aligner.piMode = camera.syncCtrl >= 1;        // DEVELOPMENT (#46): 1 PI, 2 P + rate
            aligner.rateMode = camera.syncCtrl == 2;
            aligner.rateWinS = camera.rateWinS;
            aligner.clockRate = camera.clockRate();
            if (camera.syncCtrl != 2 && syncCamera.trimNs != 0) {
                syncCamera.setTrim(0);
                aligner.trimNs = 0;
                aligner.rRes = Double.NaN;      // measured with the old trim
            }
            rememberRate();
            aligner.piKp = camera.piKp;
            aligner.piKi = camera.piKi;
            aligner.uiMinNs = camera.uiMinUs * 1e3;
            aligner.uiMaxNs = camera.uiMaxUs * 1e3;
            aligner.qManualNs = camera.qUs * 1e3;
            aligner.localNs = pts;
            aligner.onFrame(tm, tag, camera.ref, correct, syncCamera);
            if (FrameLog.ENABLED) {                       // DEVELOPMENT per-frame log (#46)
                if (frameLog == null) frameLog = new FrameLog(this);
                long ce = camera.clockErrNs;
                frameLog.frame(timestampNs, aligner.frameE, aligner.frameU, aligner.frameUf, aligner.frameDelta,
                        tm == Long.MIN_VALUE ? Double.NaN : tm - pts, ce >= 0 ? ce : Double.NaN,
                        aligner.frameUi, aligner.frameEm, aligner.frameQ, aligner.frameOwed,
                        aligner.frameTrim, aligner.frameSlope, expNs, tag, syncCamera.frameDurationNs,
                        syncCamera.frameSkewNs, syncCamera.frameFocusD, syncCamera.frameLensState, 0);
            }
        }
    }

    private FrameLog frameLog;                            // DEVELOPMENT (#46), camera thread
    private FrameLog ctrlLog;                             // DEVELOPMENT (#46), CONTROL phone
    private long ctrlGrid0;
    private int logGen = Integer.MIN_VALUE;               // dev06b: camera session of the current frame logs
    private String rateMaster;
    private int rateFrames;

    /** P + rate: the measured rate per CONTROL phone is remembered (start value next time). Camera thread. */
    private void rememberRate() {
        String m = camera.masterName;
        if (m == null || m.isEmpty() || App.resetting) return;
        android.content.SharedPreferences p = getSharedPreferences("rate", MODE_PRIVATE);
        // V0.203 dev05: RELATIVE to the frame time (key "rr_"; the old "r_" in ns per frame was wrong after an fps
        // change and is ignored: 4 fps test 2026-12-10)
        String key = "rr_" + m;
        if (!m.equals(rateMaster)) {
            rateMaster = m;
            aligner.rateInitRel = p.contains(key) ? p.getFloat(key, 0f) * 1e-6 : Double.NaN;   // stored in ppm
        }
        // 2026-11-29: remember the computed rate without the trim (the start value until 45 intervals are measured)
        // instead of the phase-slope fit, which was wrong for about a minute
        double rRel = (aligner.rRes - aligner.trimNs) / aligner.refPeriodNs;
        if (++rateFrames % 300 == 0 && !Double.isNaN(rRel) && Math.abs(rRel) < 200e-6) {
            p.edit().putFloat(key, (float) (rRel * 1e6)).apply();
        }
        // 2026-11-29: the line step q belongs to this phone's sensor: remember it as the start value
        if (aligner.qInitNs == 0) aligner.qInitNs = p.getFloat("q_own", 0f);
        if (rateFrames % 300 == 150 && !Double.isNaN(aligner.qEstNs)) {
            p.edit().putFloat("q_own", (float) aligner.qEstNs).apply();
        }
    }

    // ------------------------------------------------------------------ lenses (2026-11-20)
    private List<Lenses.Lens> lenses = new ArrayList<>();
    private Lenses.Lens curLens;                     // the lens in use on this phone
    private int ownLens = -1;                        // camera phone: own choice (-1 = follow the master)
    private int seenMasterLens = -1;                 // camera phone: last lens received from the master
    private String lensSig = "";                     // what the mismatch note was last checked for
    // lenses the camera driver did not really switch to, per mode ("1/raw"): Main is used there
    private final java.util.Set<String> lensBlocked = new java.util.HashSet<>();
    // V0.110 dev02: the mode the lens is chosen for - "video", "photo" (JPEG only) or "raw" (RAW, RAW+JPEG,
    // HDR / Night: a full-size RAW stream of the main sensor). Pixel 7a 2026-12-05: the ultra-wide works in
    // video and JPEG photo, but not with the RAW stream; before, one refusal blocked every photo format.
    private String lensMode = "video";

    /** This phone's lens of that kind, else the main lens (also when it does not work in this mode). */
    private Lenses.Lens lensFor(int kind) {
        Lenses.Lens l = Lenses.find(lenses, kind);
        if (l != null && lensBlocked.contains(kind + "/" + lensMode)) l = null;
        return l != null ? l : Lenses.find(lenses, Lenses.MAIN);
    }

    /**
     * Lens check (any phone, no table): ~1 s after a zoom lens started, the frames must come from its
     * own sensor. Pixel 7a: the ultra-wide works in video, but with the full-size photo streams the
     * driver stays on the main sensor (2026-11-20) -> Main is used in that mode, with a note.
     */
    private long lensOffSinceMs;                     // dev05: since when the frames come from another sensor
    // V0.204 dev02 (fix B): the lens's own RAW stream gave up (the driver switched to the main sensor: subject too
    // close / too dark) -> the logical RAW (main sensor crop) until the next AE, lens or format change
    private boolean rawPhysOff;
    private boolean rawPhysAeWas;
    private String rawPhysModeWas = "";
    private String lensOffNoted = "";

    // dev05: the zoom at which this phone's driver really uses the telephoto sensor is searched once: from the
    // whole factor above the field of view in steps of 0.25 (up to +1.5) until the frames come from it; found ->
    // remembered on this phone (prefs "device"/"teleZoom_<camera>"); not found (subject too close / too dark)
    // -> back to the start value, searched again at the next start
    static final float TELE_STEP = 0.25f, TELE_MAX_EXTRA = 1.5f;
    private float teleStartZoom = Float.NaN;
    private boolean teleSearchDone;

    /** True while the search is still running (a new zoom was set or is being tried). */
    private boolean teleSearch(Lenses.Lens l, String active) {
        if (teleSearchDone || l.maxZoom <= 0) return false;
        if (Float.isNaN(teleStartZoom)) teleStartZoom = l.zoom;
        float next = l.zoom + TELE_STEP;
        if (next > teleStartZoom + TELE_MAX_EXTRA + 1e-3f || next > l.maxZoom + 1e-3f) {
            teleSearchDone = true;
            if (master != null) master.log.add("Telephoto: no zoom up to " + l.zoom + " used the telephoto sensor (now "
                    + active + "): back to " + teleStartZoom);
            l.zoom = teleStartZoom;
            return true;
        }
        if (master != null) master.log.add("Telephoto: zoom " + l.zoom + " -> frames from sensor " + active
                + ", trying " + next);
        l.zoom = next;
        lensOffSinceMs = 0;
        return true;
    }

    /** dev05: the telephoto sensor delivers at this zoom: remember it (first time) and end the search. */
    private void teleFound(Lenses.Lens l) {
        if (teleSearchDone || App.resetting) return;
        teleSearchDone = true;
        if (!Float.isNaN(teleStartZoom) && l.zoom != teleStartZoom && master != null) {
            master.log.add("Telephoto: the telephoto sensor delivers from zoom " + l.zoom + " (remembered)");
        }
        getSharedPreferences("device", MODE_PRIVATE).edit().putFloat("teleZoom_" + l.cameraId, l.zoom).apply();
    }

    private void checkLensInUse() {
        Lenses.Lens l = curLens;
        if (l == null || l.expectPhysical == null || syncCamera == null || !syncCamera.isStreaming()) {
            lensOffSinceMs = 0;
            return;
        }
        if (syncCamera.lookFrames < 30) {
            lensOffSinceMs = 0;
            return;
        }
        String a = syncCamera.activePhysicalId;
        // dev05: any sensor mode of that lens counts (Pixel 10 Pro telephoto: camera 4 or its crop 6)
        if (a == null || a.equals(l.expectPhysical) || l.expectIds.contains(a)) {
            lensOffSinceMs = 0;
            if (a != null && l.kind == Lenses.TELE) teleFound(l);
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (lensOffSinceMs == 0) lensOffSinceMs = now;
        String mode = lensMode;
        if (l.kind == Lenses.TELE && teleSearch(l, a)) return;
        // dev05: a short change of sensor is not a refusal - telephoto: 4 s (Pixels switch it to a main-sensor crop
        // for close / dark subjects and back); V0.110 dev02 (user): other lenses 1 s - the 7a's ultra-wide refusal
        // is fixed from the first frames, and users change the lens again well before 4 s
        if (now - lensOffSinceMs < (l.kind == Lenses.TELE ? 4000 : 1000)) return;
        if (l.kind == Lenses.TELE && syncCamera.rawSensor() != null && !rawPhysOff) {
            // V0.204 dev02 (fix B): with the telephoto's own RAW stream the frames would be lost now -> the main
            // sensor's RAW (crop) until the next AE / lens / format change
            rawPhysOff = true;
            lensOffNoted = mode;
            showWarnNote("Telephoto: the camera switched to the main sensor (subject too close or too dark) - "
                    + "HDR+ uses the main sensor crop now. Press AE to try the telephoto again.");
            if (master != null) master.log.add("Telephoto: frames from sensor " + a + " - own RAW stream off, main sensor RAW");
            return;
        }
        if (l.kind == Lenses.TELE) {
            // dev05: Pixels use the main sensor's centre for the telephoto view when the subject is too close or
            // too dark: same framing, same timing -> keep the lens, note it once per session and mode
            if (!lensOffNoted.equals(mode)) {
                lensOffNoted = mode;
                showWarnNote("Telephoto: the camera uses the main sensor now (subject too close or too dark)");
                if (master != null) master.log.add("Telephoto: frames from sensor " + a + " (main sensor crop) in "
                        + mode + " mode");
            }
            return;
        }
        if (lensBlocked.add(l.kind + "/" + mode)) {
            String where = mode.equals("raw") ? "with RAW / HDR / Night" : mode.equals("photo") ? "in JPEG photo mode"
                    : "in video mode";
            String other = mode.equals("raw") ? "JPEG photo or video" : mode.equals("photo") ? "video" : "photo";
            showRedNote(Lenses.KIND_NAMES[l.kind] + " not available " + where + " on this phone - Main used ("
                    + other + ": try there)");
            if (master != null) master.log.add(Lenses.KIND_NAMES[l.kind] + ": the driver stays on sensor " + a
                    + " in " + mode + " mode - Main used");
        }
    }

    private String lensName(int kind) {
        Lenses.Lens own = Lenses.find(lenses, kind);
        if (own != null && own.name != null) return own.name;
        return kind >= 0 && kind < Lenses.KIND_NAMES.length ? Lenses.KIND_NAMES[kind] : "?";
    }

    /** The lens this phone should use now: master = its choice; camera = own choice or the master's. */
    private Lenses.Lens wantedLens() {
        if (master != null) return lensFor(master.lens);
        if (camera == null) return curLens;
        if (camera.lens != seenMasterLens) {             // the master set a lens: copied, own choice reset
            seenMasterLens = camera.lens;
            ownLens = -1;
        }
        if (ownLens == Lenses.FRONT && camera.frontOff) ownLens = -1;   // V0.110: the CONTROL hid the front lens
        return lensFor(ownLens >= 0 ? ownLens : camera.lens);
    }

    /** V0.110: the CONTROL's SYSTEM "Front lens" hidden (on a camera phone: as sent in STATE 65). */
    private boolean frontHidden() {
        return master != null ? master.frontOff : camera != null && camera.frontOff;
    }

    /**
     * The lenses the lens chips offer: usable ones, without Front when it is hidden (V0.110 dev01) and without a
     * lens this phone's camera refused in the current mode (dev02: it would only show Main's "1x" a second time).
     */
    private List<Lenses.Lens> pickable() {
        List<Lenses.Lens> u = Lenses.usable(lenses);
        List<Lenses.Lens> r = new java.util.ArrayList<>();
        for (Lenses.Lens l : u) {
            if (l.kind == Lenses.FRONT && frontHidden()) continue;
            if (lensBlocked.contains(l.kind + "/" + lensMode)) continue;
            r.add(l);
        }
        return r.isEmpty() ? u : r;
    }

    /** Next offered lens of this phone after the given kind (also when that kind is not offered itself). */
    private int nextLens(int kind) {
        List<Lenses.Lens> all = Lenses.usable(lenses), u = pickable();
        if (u.isEmpty()) return Lenses.MAIN;
        int start = -1;
        for (int i = 0; i < all.size(); i++) if (all.get(i).kind == kind) start = i;
        for (int j = 1; j <= all.size(); j++) {
            Lenses.Lens c = all.get(((start < 0 ? -1 : start) + j + all.size()) % all.size());
            if (u.contains(c)) return c.kind;
        }
        return u.get(0).kind;
    }

    private void setMasterLens(int kind) {
        if (master == null || kind == master.lens) return;
        master.lens = kind;
        master.lookChanged("lens " + lensFor(kind).label() + " (copied to all cameras)");
    }

    /** Red note for a few seconds after a lens change when a camera's lens differs from the master's. */
    // dev07: the "Different lens" note only when the difference still exists 3 s after the last change (a camera
    // phone reports its old lens for ~1 s while it restarts with the new one: users saw a false red note)
    static final long LENS_NOTE_DELAY_MS = 3000;
    private long lensSigSinceMs;
    private boolean lensSigNoted;

    /** True once per lens state, when it differs and has lasted LENS_NOTE_DELAY_MS. */
    private boolean lensNoteDue(String sig, boolean differs) {
        long now = SystemClock.elapsedRealtime();
        if (!sig.equals(lensSig)) {
            lensSig = sig;
            lensSigSinceMs = now;
            lensSigNoted = false;
        }
        if (!differs || lensSigNoted || now - lensSigSinceMs < LENS_NOTE_DELAY_MS) return false;
        lensSigNoted = true;
        return true;
    }

    private void checkLensMismatch() {
        if (master != null) {
            int ml = lensFor(master.lens).kind;          // the lens really used (Main where it does not work)
            StringBuilder sig = new StringBuilder().append(ml);
            StringBuilder diff = new StringBuilder();
            for (MasterNode.ClientInfo c : master.clients.values()) {
                if (c.lost || c.lens < 0) continue;
                sig.append(',').append(c.id).append('=').append(c.lens);
                if (!Lenses.sameView(c.lens, ml)) {
                    diff.append(diff.length() > 0 ? "\n" : "").append(c.name.replace("Pixel 7a ", "")).append(": ")
                            .append(lensName(c.lens)).append(" (CONTROL: ").append(lensName(ml)).append(')');
                }
            }
            String s = sig.toString();
            if (lensNoteDue(s, diff.length() > 0)) showRedNote("Different lens\n" + diff);
        } else if (camera != null && curLens != null) {
            int ml = lensFor(camera.lens).kind;          // the master's lens as it works on this phone
            String s = ml + "/" + curLens.kind;
            if (lensNoteDue(s, !Lenses.sameView(curLens.kind, ml))) {
                showRedNote("Lens " + lensName(curLens.kind) + " - the CONTROL phone uses " + lensName(camera.lens)
                        + (Lenses.find(lenses, camera.lens) == null ? " (not on this phone)" : ""));
            }
        }
    }

    /** A yellow note for 6 s (e.g. not enough light after AE). */
    private void showWarnNote(String msg) {
        showNote(msg);
        if (noteView == null) return;
        noteView.setBackground(rounded(0xE0B07800, 0));
        ui.removeCallbacks(hideNote);
        ui.postDelayed(hideNote, 6000);
    }

    private void showRedNote(String msg) {
        showNote(msg);
        if (noteView == null) return;
        noteView.setBackground(rounded(0xE0C62828, 0));
        ui.removeCallbacks(hideNote);
        ui.postDelayed(hideNote, 4000);
    }

    /** Starts/stops the local camera according to the desired state. */
    private void applyCameraState(boolean running, long periodNs, long exposureNs, int iso, int videoHeight,
                                  boolean photoMode, int photoFormat, boolean appJpeg, int tone) {
        if (syncCamera == null) {
            checkLensMismatch();                         // (master only: no camera of its own)
            return;
        }
        lensMode = !photoMode ? "video" : photoFormat == 0 ? "photo" : "raw";
        checkLensInUse();
        Lenses.Lens lens = wantedLens();
        if (lens != null && lens != curLens) {
            saveTsOffset();                              // dev03 (#53): the offset belongs to the lens
            curLens = lens;
            loadTsOffset();
            lensOffSinceMs = 0;                          // dev05
            lensOffNoted = "";
            rawPhysOff = false;                          // V0.204 dev02
            loadWbTable();                               // V0.204 dev02: the WB table of this lens
            try {
                camChars = getSystemService(CameraManager.class).getCameraCharacteristics(lens.cameraId);
            } catch (Exception ignored) {
            }
        }
        // V0.204 dev02: a new AE (CONTROL: its own; cameras: the CONTROL's) or another format tries the own RAW again
        boolean aeNow = master != null ? aeRunning : camera != null && camera.aeActive;
        if ((aeNow && !rawPhysAeWas) || !lensMode.equals(rawPhysModeWas)) {
            if (rawPhysOff) {
                rawPhysOff = false;
                lensOffSinceMs = 0;
                lensOffNoted = "";
            }
        }
        rawPhysAeWas = aeNow;
        rawPhysModeWas = lensMode;
        if (camera != null) camera.lensInUse = curLens != null ? curLens.kind : -1;
        checkLensMismatch();
        if (running) {
            SyncCamera.Settings want = new SyncCamera.Settings(periodNs, exposureNs, iso, videoHeight, photoMode,
                    photoFormat, appJpeg, tone);
            if (curLens != null) {
                want.cameraId = curLens.cameraId;
                want.zoom = curLens.zoom;
                want.lensKind = curLens.kind;               // V0.204 dev03b
                // V0.204 dev02 (fix B): RAW formats with the wide / tele lens: that sensor's own RAW stream
                if (photoMode && photoFormat != 0 && curLens.rawPhys != null && !rawPhysOff
                        && (curLens.kind == Lenses.WIDE || curLens.kind == Lenses.TELE)) want.rawPhysId = curLens.rawPhys;
            }
            want.analysis = ledPending || (led != null && led.isCapturing());
            if (!want.sameSession(syncCamera.activeSettings())) aligner.reset();
            syncCamera.start(want);
        } else if (syncCamera.isStreaming() || !"idle".equals(syncCamera.status())) {
            syncCamera.stop();
            aligner.reset();
        }
    }

    // ------------------------------------------------------------------ UI building

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics()));
    }

    private TextView mono(float size) {
        TextView t = new TextView(this);
        t.setTypeface(Typeface.MONOSPACE);
        t.setTextSize(size);
        return t;
    }

    private EditText field(LinearLayout row, String label, String value) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(12);
        row.addView(t);
        EditText e = new EditText(this);
        e.setText(value);
        e.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL
                | InputType.TYPE_NUMBER_FLAG_SIGNED);
        e.setSingleLine();
        e.setTextSize(14);
        // Enter = done: keyboard closed, editing ends, value saved (not: jump to the next field)
        // no full-screen edit line of the keyboard in landscape (it sits top left, under the rounded corner
        // of the Pixel 10 Pro): edit in place
        e.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                | android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN);
        e.setOnEditorActionListener((v, actionId, ev) -> {
            boolean enter = actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                    || actionId == android.view.inputmethod.EditorInfo.IME_ACTION_NEXT
                    || (ev != null && ev.getKeyCode() == android.view.KeyEvent.KEYCODE_ENTER
                        && ev.getAction() == android.view.KeyEvent.ACTION_DOWN);
            if (!enter) return false;
            android.view.inputmethod.InputMethodManager imm = (android.view.inputmethod.InputMethodManager)
                    getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(v.getWindowToken(), 0);
            // focus to the row itself (a plain clearFocus would hand it to the first field)
            android.view.View host = (android.view.View) v.getParent();
            host.setFocusableInTouchMode(true);
            host.requestFocus();
            savePhotoPrefs();
            applyTyped();
            return true;
        });
        e.setOnFocusChangeListener((v, has) -> {
            if (has) {
                imeFocus(e);                              // dev10
            } else {
                savePhotoPrefs();
                applyTyped();
                imeRelease();
            }
        });
        row.addView(e, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return e;
    }

    // ------------------------------------------------------------------ dev10: keyboard over the settings panel
    // (user 2026-12-06) The window does not resize for the keyboard (adjustNothing: the preview must not jump), so
    // the keyboard covered the lower fields. Now only the settings panel reacts: while a field is edited it gets
    // empty space at the bottom as tall as the keyboard and scrolls the field's row to just above the keyboard.
    // Keyboard height from the window insets (Android 11+); if Android does not report it, 60 % of the screen.
    private int imePad, imeHeight;

    private void imeWatch() {
        if (android.os.Build.VERSION.SDK_INT < 30) return;
        settingsPanel.setOnApplyWindowInsetsListener((v, ins) -> {
            boolean vis = ins.isVisible(android.view.WindowInsets.Type.ime());
            int h = ins.getInsets(android.view.WindowInsets.Type.ime()).bottom;
            android.view.View f = settingsPanel.findFocus();
            if (vis && h > 0) {
                imeHeight = h;
                if (f instanceof EditText) {
                    setImePad(h);
                    settingsPanel.post(() -> scrollIntoView(f));
                }
            } else if (!vis && imePad > 0) {
                setImePad(0);
            }
            return ins;
        });
    }

    // dev11 (white 10 Pro 2026-12-06): a keyboard closed by the back / swipe gesture leaves the field focused and no
    // inset callback came, so the space stayed below About. Polled every 250 ms (tick): once the keyboard was seen
    // up and is now down -> space removed and the field left (value saved as with Enter).
    private boolean imeSeen;

    private void imeTick() {
        if (imePad == 0 || settingsPanel == null || android.os.Build.VERSION.SDK_INT < 30) return;
        android.view.WindowInsets wi = settingsPanel.getRootWindowInsets();
        if (wi == null) return;
        boolean vis = wi.isVisible(android.view.WindowInsets.Type.ime());
        if (vis) {
            imeSeen = true;
            int h = wi.getInsets(android.view.WindowInsets.Type.ime()).bottom;
            if (h > 0 && h != imeHeight) {
                imeHeight = h;
                setImePad(h);
            }
        } else if (imeSeen) {
            imeSeen = false;
            setImePad(0);
            android.view.View f = settingsPanel.findFocus();
            if (f instanceof EditText && f.getParent() instanceof android.view.View) {
                android.view.View host = (android.view.View) f.getParent();
                host.setFocusableInTouchMode(true);
                host.requestFocus();                          // -> focus lost: saved like Enter
            }
        }
    }

    private int imeGuess() {
        return imeHeight > 0 ? imeHeight : (int) (getResources().getDisplayMetrics().heightPixels * 0.6);
    }

    private void imeFocus(EditText e) {
        if (settingsPanel == null || !inPanel(e)) return;
        imeSeen = false;
        setImePad(imeGuess());
        settingsPanel.postDelayed(() -> scrollIntoView(e), 150);   // after the new padding is laid out
        settingsPanel.postDelayed(() -> scrollIntoView(e), 500);   // and once the keyboard is up
    }

    private void imeRelease() {
        if (settingsPanel == null) return;
        settingsPanel.post(() -> {
            if (!(settingsPanel.findFocus() instanceof EditText)) setImePad(0);
        });
    }

    private void setImePad(int px) {
        if (px == imePad || settingsContent == null) return;
        imePad = px;
        settingsContent.setPadding(dp(16), dp(8), dp(16), dp(24) + px);
    }

    private boolean inPanel(android.view.View v) {
        for (android.view.ViewParent p = v.getParent(); p != null; p = p.getParent()) if (p == settingsPanel) return true;
        return false;
    }

    /** Scrolls the panel so that the field's whole row is visible just above the keyboard. */
    private void scrollIntoView(android.view.View e) {
        if (!e.hasFocus() || settingsPanel == null) return;
        android.view.View row = e.getParent() instanceof android.view.View ? (android.view.View) e.getParent() : e;
        int top = 0;
        for (android.view.View p = row; p != null && p != settingsContent; ) {
            top += p.getTop();
            p = p.getParent() instanceof android.view.View ? (android.view.View) p.getParent() : null;
        }
        int visible = settingsPanel.getHeight() - imeGuess();
        if (visible <= row.getHeight()) visible = row.getHeight() + dp(16);
        int y = settingsPanel.getScrollY();
        if (top < y + dp(8)) settingsPanel.smoothScrollTo(0, Math.max(0, top - dp(8)));
        else if (top + row.getHeight() > y + visible - dp(8)) {
            settingsPanel.smoothScrollTo(0, top + row.getHeight() - visible + dp(8));
        }
    }

    /** A typed value was finished (Enter / left the field): the master sends it to all phones. */
    private void applyTyped() {
        if (master != null && master.running && !standby) sendState(true, master.align);
    }

    private Button button(LinearLayout row, String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        row.addView(b, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return b;
    }

    // ------------------------------------------------------------------ main screen (landscape)
    //
    //  [ preview area: image always fully visible, aspect of the output   ][ right column ]
    //    video: SYNC bar on top + chips at the bottom, over the image          mode, shutter, gear
    //    photo: image at the right, SYNC + chips in the left black column      (camera: info)
    //  The gear opens the settings panel (old controls, grouped in sections).

    private android.widget.FrameLayout rootFrame, previewArea;
    private TextureView previewView;
    private MaskView mask;
    private LevelView levelView;                       // V0.206 dev01
    private boolean resumed;
    private LinearLayout topBar, leftCol, rightCol, settingsContent;
    private ViewGroup bottomBar;
    private android.widget.ScrollView settingsPanel;
    private TextView recView, shutterLabel, rightInfo, leftSync, videoTab, photoTab;
    private ShutterView shutter;
    private final List<TextView> bottomChips = new ArrayList<>(), leftChips = new ArrayList<>();
    private final java.util.Map<String, android.view.View> sections = new java.util.HashMap<>();
    private String layoutKey = "";

    /** Big round shutter: 0 = record (red dot), 1 = recording (red square), 2 = photo (white). */
    private static final class ShutterView extends android.view.View {
        int mode;
        private final android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);

        ShutterView(android.content.Context c) {
            super(c);
        }

        @Override
        protected void onDraw(android.graphics.Canvas c) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f, r = Math.min(cx, cy) * 0.92f;
            p.setStyle(android.graphics.Paint.Style.STROKE);
            p.setStrokeWidth(r * 0.08f);
            p.setColor(Color.WHITE);
            c.drawCircle(cx, cy, r, p);
            p.setStyle(android.graphics.Paint.Style.FILL);
            if (mode == 1) {
                p.setColor(RED);
                float s = r * 0.42f;
                c.drawRoundRect(cx - s, cy - s, cx + s, cy + s, s * 0.2f, s * 0.2f, p);
            } else {
                p.setColor(mode == 2 ? Color.WHITE : RED);
                c.drawCircle(cx, cy, r * 0.8f, p);
            }
        }
    }

    /**
     * V0.206 dev01 LEVELLER over the preview: a line through the image centre that stays on the real horizon
     * (white, green within Leveller.LEVEL_OK_DEG), fixed ticks at its ends, the level and pitch in degrees; the
     * CONTROL also writes the left - right level and pitch differences at the bottom (yellow above 0.5 deg).
     */
    private static final class LevelView extends android.view.View {
        float level = Float.NaN, pitch = Float.NaN;
        String diff;                          // CONTROL: "Δ level .. Δ pitch ..", or null
        int diffColor = Color.WHITE;
        int bottomInset;                      // px kept free at the bottom (chips over the image)
        boolean calib;                        // dev02: calibration mode (yellow dashed line + instruction)
        boolean showLine = true, showDashed = true;   // dev03: this phone's choice (the numbers always show)
        private final android.graphics.Paint fixed = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Paint line = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Paint text = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final float dens;

        LevelView(android.content.Context c) {
            super(c);
            dens = c.getResources().getDisplayMetrics().density;
            line.setStrokeWidth(2 * dens);
            line.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            line.setShadowLayer(2 * dens, 0, 0, Color.BLACK);
            text.setTextSize(15 * dens);
            text.setTypeface(Typeface.DEFAULT_BOLD);
            text.setShadowLayer(3 * dens, 0, 0, Color.BLACK);
            fixed.setStyle(android.graphics.Paint.Style.STROKE);
            fixed.setPathEffect(new android.graphics.DashPathEffect(new float[]{10 * dens, 6 * dens}, 0));
            fixed.setShadowLayer(1.5f * dens, 0, 0, Color.BLACK);
            setLayerType(LAYER_TYPE_SOFTWARE, null);       // shadows on lines
        }

        @Override
        protected void onDraw(android.graphics.Canvas c) {
            float w = getWidth(), h = getHeight(), cx = w / 2, cy = h / 2, half = Math.min(w, h) * 0.3f;
            // dev03 (user 2026-12-13): calibration always shows the dashed line and hides the moving one (it
            // covered the dashed line's centre); otherwise each line as this phone's setting says
            if (calib || (showDashed && (!Float.isNaN(level) || !Float.isNaN(pitch)))) {
                // dev02: FIXED reference line across the whole image (the image's own horizontal): turn the phone
                // until a real horizon lies on it, then the level / pitch shown is the offset to use
                fixed.setColor(calib ? 0xFFFFD040 : 0x99FFFFFF);
                fixed.setStrokeWidth((calib ? 2f : 1.2f) * dens);
                c.drawLine(0, cy, w, cy, fixed);
            }
            if (calib) {
                text.setColor(0xFFFFD040);
                text.setTextAlign(android.graphics.Paint.Align.CENTER);
                c.drawText("Turn the phone until a real horizon", cx, cy - 58 * dens, text);
                c.drawText("lies on the dashed line, then touch CAPTURE", cx, cy - 38 * dens, text);
            }
            if (!Float.isNaN(level)) {
                boolean ok = Math.abs(level) <= Leveller.LEVEL_OK_DEG;
                int col = ok ? 0xFF40E060 : Color.WHITE;
                if (showLine && !calib) {
                    line.setColor(col);
                    c.save();
                    c.rotate(-level, cx, cy);              // the real horizon (the phone turned by +level)
                    c.drawLine(cx - half, cy, cx + half, cy, line);
                    c.restore();
                }
                text.setColor(col);
                text.setTextAlign(android.graphics.Paint.Align.LEFT);
                c.drawText(String.format(Locale.US, "%+.1f°", level), cx + half + 28 * dens, cy + 5 * dens, text);
            }
            if (!Float.isNaN(pitch)) {
                text.setColor(Color.WHITE);
                text.setTextAlign(android.graphics.Paint.Align.LEFT);
                c.drawText(String.format(Locale.US, "↕ %+.1f°", pitch), cx + half + 28 * dens, cy + 26 * dens, text);
            }
            if (diff != null) {
                text.setColor(diffColor);
                text.setTextAlign(android.graphics.Paint.Align.CENTER);
                c.drawText(diff, cx, h - bottomInset - 10 * dens, text);
            }
        }
    }

    // ------------------------------------------------------------------ V0.206 dev01: leveller
    /** Every UI tick: sensor on / off (setting, activity in front, no standby). */
    private void levelTick(boolean on, boolean line, boolean dashed) {
        // dev05 (user 2026-12-13): the CONTROL's line choice on every phone (camera phones have no switches)
        if (levelView != null && (levelView.showLine != line || levelView.showDashed != dashed)) {
            levelView.showLine = line;
            levelView.showDashed = dashed;
            levelView.invalidate();
        }
        Leveller.I.setActive(this, on && resumed);
        if (!Leveller.I.running()) showLevel();
        Stillness.I.setActive(this, resumed);             // V0.207 dev06: long-frame limit + per-frame rotation log
    }

    /** Draws this phone's level + pitch; the CONTROL adds the left - right differences. */
    private void showLevel() {
        if (levelView == null) return;
        Leveller lv = Leveller.I;
        boolean on = lv.running();
        levelView.level = on ? lv.level() : Float.NaN;
        levelView.pitch = on ? lv.pitch() : Float.NaN;
        levelView.diff = null;
        if (on && master != null) {
            float[] d = levelDiff();
            if (d != null) {
                boolean ok = Math.abs(d[0]) <= Leveller.LEVEL_OK_DEG && Math.abs(d[1]) <= Leveller.LEVEL_OK_DEG;
                levelView.diff = String.format(Locale.US, "Δ level %s   Δ pitch %s",
                        Float.isNaN(d[0]) ? "-" : String.format(Locale.US, "%+.1f°", d[0]),
                        Float.isNaN(d[1]) ? "-" : String.format(Locale.US, "%+.1f°", d[1]));
                levelView.diffColor = ok ? 0xFF40E060 : 0xFFFFD040;
            }
        }
        levelView.invalidate();
    }

    /**
     * Left - right {level, pitch} differences (CONTROL): the phones marked L and R (this phone if it is a camera,
     * else the camera phones); without sides exactly two phones (this one first, then by name). null = no pair.
     */
    private float[] levelDiff() {
        java.util.List<float[]> all = new java.util.ArrayList<>();
        float[] l = null, r = null;
        Leveller lv = Leveller.I;
        if (role == ROLE_MASTER_CAMERA) {
            float[] own = {lv.level(), lv.pitch()};
            all.add(own);
            if (Downloads.side == Downloads.SIDE_LEFT) l = own;
            if (Downloads.side == Downloads.SIDE_RIGHT) r = own;
        }
        long now = SystemClock.elapsedRealtime();
        java.util.List<MasterNode.ClientInfo> cs = new java.util.ArrayList<>(master.clients.values());
        cs.sort((x, y) -> String.valueOf(x.name).compareTo(String.valueOf(y.name)));   // a steady order
        for (MasterNode.ClientInfo c : cs) {
            if (c.lost || now - c.lastSeenMs > 5000) continue;
            float[] v = {c.level, c.pitch};
            all.add(v);
            if (c.side == Downloads.SIDE_LEFT && l == null) l = v;
            else if (c.side == Downloads.SIDE_RIGHT && r == null) r = v;
        }
        if (l == null || r == null) {
            if (all.size() != 2) return null;
            l = all.get(0);
            r = all.get(1);
        }
        return new float[]{l[0] - r[0], l[1] - r[1]};
    }

    /** Black bars over the parts of the 4:3 preview that are cropped away (photo aspect). */
    private static final class MaskView extends android.view.View {
        double aspect;                      // 0 = no mask
        private final android.graphics.Paint p = new android.graphics.Paint();

        MaskView(android.content.Context c) {
            super(c);
            p.setColor(Color.BLACK);
        }

        @Override
        protected void onDraw(android.graphics.Canvas c) {
            if (aspect <= 0) return;
            float w = getWidth(), h = getHeight();
            if (aspect > w / h) {
                float ch = (float) (w / aspect), m = (h - ch) / 2;
                c.drawRect(0, 0, w, m, p);
                c.drawRect(0, h - m, w, h, p);
            } else {
                float cw = (float) (h * aspect), m = (w - cw) / 2;
                c.drawRect(0, 0, m, h, p);
                c.drawRect(w - m, 0, w, h, p);
            }
        }
    }

    private android.graphics.drawable.GradientDrawable rounded(int fill, int stroke) {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setCornerRadius(dp(14));
        g.setColor(fill);
        if (stroke != 0) g.setStroke(dp(1), stroke);
        return g;
    }

    private TextView chip(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(Color.WHITE);
        t.setTextSize(18);                           // item 23 (2026-11-19): larger, taller chips
        t.setPadding(dp(16), dp(12), dp(16), dp(12));
        t.setBackground(rounded(0x66000000, 0xCCFFFFFF));
        return t;
    }

    private void section(LinearLayout root, String name) {
        TextView t = new TextView(this);
        t.setText(name);
        t.setTextSize(18);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(Color.WHITE);
        t.setPadding(0, dp(18), 0, dp(6));
        root.addView(t);
        sections.put(name, t);
    }

    private void openSettings(String sectionName) {
        settingsPanel.setVisibility(android.view.View.VISIBLE);
        if (master != null) {                       // master: the tab that fits ("Photo" / "Video" chip)
            selectTab(sectionName.equals("Video") ? TAB_VIDEO : sectionName.equals("Info") ? TAB_SYSTEM
                    : sectionName.equals("Photo") ? TAB_PHOTO : tabSel);
            return;
        }
        android.view.View s = sections.get(sectionName);
        if (s != null) settingsPanel.post(() -> settingsPanel.scrollTo(0, s.getTop()));
    }

    private int displayRotationDeg() {
        return getWindowManager().getDefaultDisplay().getRotation() * 90;
    }

    /** The frame of both roles: preview area, overlays, right column, settings panel. */
    private void buildFrame() {
        getWindow().getDecorView().setSystemUiVisibility(android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | android.view.View.SYSTEM_UI_FLAG_FULLSCREEN | android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION);
        rootFrame = new android.widget.FrameLayout(this);
        rootFrame.setBackgroundColor(Color.BLACK);
        setContentView(rootFrame);
        row = new LinearLayout(this);
        rootFrame.addView(row, new android.widget.FrameLayout.LayoutParams(-1, -1));

        previewArea = new android.widget.FrameLayout(this);
        previewArea.setOnClickListener(v -> {           // tap beside / on the image: close the menu
            if (settingsPanel != null) settingsPanel.setVisibility(android.view.View.GONE);
        });
        row.addView(previewArea, new LinearLayout.LayoutParams(0, -1, 1f));
        rightCol = new LinearLayout(this);
        rightCol.setOrientation(LinearLayout.VERTICAL);
        rightCol.setGravity(Gravity.CENTER_HORIZONTAL);
        rightCol.setBackgroundColor(0xFF121212);
        rightCol.setPadding(dp(8), dp(12), dp(8), dp(12));
        row.addView(rightCol, new LinearLayout.LayoutParams(dp(170), -1));

        previewView = new TextureView(this);
        previewArea.addView(previewView, new android.widget.FrameLayout.LayoutParams(1, 1));
        mask = new MaskView(this);
        previewArea.addView(mask, new android.widget.FrameLayout.LayoutParams(1, 1));
        levelView = new LevelView(this);                  // V0.206 dev01
        previewArea.addView(levelView, new android.widget.FrameLayout.LayoutParams(1, 1));
        Leveller.I.onChange = () -> ui.post(this::showLevel);
        buildCalibBar();                                  // V0.206 dev02

        leftCol = new LinearLayout(this);
        leftCol.setOrientation(LinearLayout.VERTICAL);
        leftCol.setPadding(dp(10), dp(10), dp(10), dp(10));
        leftCol.setVisibility(android.view.View.GONE);
        previewArea.addView(leftCol, new android.widget.FrameLayout.LayoutParams(1, -1));
        leftSync = new TextView(this);
        leftSync.setTextSize(18);
        leftSync.setTypeface(Typeface.DEFAULT_BOLD);
        leftCol.addView(leftSync);

        topBar = new LinearLayout(this);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(12), dp(6), dp(12), dp(6));
        topBar.setBackground(rounded(0x99000000, 0));
        android.widget.FrameLayout.LayoutParams tl = new android.widget.FrameLayout.LayoutParams(-1, -2, Gravity.TOP);
        tl.setMargins(dp(8), dp(8), dp(8), 0);
        previewArea.addView(topBar, tl);
        syncView = new TextView(this);
        syncView.setTextSize(20);
        syncView.setTypeface(Typeface.DEFAULT_BOLD);
        topBar.addView(syncView, new LinearLayout.LayoutParams(0, -2, 1f));
        recView = new TextView(this);
        recView.setTextSize(20);
        recView.setTypeface(Typeface.DEFAULT_BOLD);
        recView.setTextColor(RED);
        topBar.addView(recView);

        bottomBar = new FlowLayout(this);
        android.widget.FrameLayout.LayoutParams bl = new android.widget.FrameLayout.LayoutParams(-2, -2,
                Gravity.BOTTOM | Gravity.START);
        bl.setMargins(dp(8), 0, dp(8), dp(8));
        previewArea.addView(bottomBar, bl);
        countView = new TextView(this);                   // dev11: self-timer countdown
        countView.setTextSize(140);
        countView.setTypeface(Typeface.DEFAULT_BOLD);
        countView.setTextColor(Color.WHITE);
        countView.setShadowLayer(dp(6), 0, 0, Color.BLACK);
        countView.setGravity(Gravity.CENTER);
        countView.setVisibility(android.view.View.GONE);
        previewArea.addView(countView, new android.widget.FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        settingsPanel = new android.widget.ScrollView(this);
        settingsPanel.setBackgroundColor(0xFC121212);
        settingsPanel.setVisibility(android.view.View.GONE);
        android.widget.FrameLayout.LayoutParams sl = new android.widget.FrameLayout.LayoutParams(
                (int) (getResources().getDisplayMetrics().widthPixels * 0.62), -1, Gravity.END);
        rootFrame.addView(settingsPanel, sl);
        settingsContent = new LinearLayout(this);
        settingsContent.setOrientation(LinearLayout.VERTICAL);
        settingsContent.setPadding(dp(16), dp(8), dp(16), dp(24));
        settingsPanel.addView(settingsContent);
        imeWatch();                                           // dev10
        LinearLayout closeRow = new LinearLayout(this);
        closeRow.setGravity(Gravity.END);
        TextView close = new TextView(this);
        close.setText("✕");
        close.setTextSize(26);
        close.setTextColor(Color.WHITE);
        close.setPadding(dp(16), dp(4), dp(8), dp(4));
        close.setOnClickListener(v -> settingsPanel.setVisibility(android.view.View.GONE));
        closeRow.addView(close);
        settingsContent.addView(closeRow);

        // only when the area's size changed: relayout() sets child layout params, which runs another
        // layout pass -> with an unconditional call this looped endlessly (CPU / battery)
        previewArea.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, orr, ob) -> {
            if (r - l != orr - ol || b - t != ob - ot) v.post(() -> relayout(true));
        });
    }

    // ------------------------------------------------------------------ orientation (landscape / portrait)

    private LinearLayout row;
    private LinearLayout tabs;
    private android.view.View gearView;
    private final List<android.view.View> landscapeViews = new ArrayList<>();
    private final List<ViewGroup.LayoutParams> landscapeParams = new ArrayList<>();
    private boolean portrait;
    private LinearLayout shutterBox;                 // portrait: shutter + label

    /** Simple wrapping row: children left to right, continued on the next line when full. */
    private static final class FlowLayout extends ViewGroup {
        FlowLayout(android.content.Context c) {
            super(c);
        }

        @Override
        protected void onMeasure(int ws, int hs) {
            int maxW = MeasureSpec.getSize(ws), x = 0, y = 0, lineH = 0, used = 0;
            for (int i = 0; i < getChildCount(); i++) {
                android.view.View c = getChildAt(i);
                if (c.getVisibility() == GONE) continue;
                measureChild(c, MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST), hs);
                int cw = c.getMeasuredWidth() + 12, ch = c.getMeasuredHeight() + 12;
                if (x + cw > maxW && x > 0) {
                    x = 0;
                    y += lineH;
                    lineH = 0;
                }
                x += cw;
                used = Math.max(used, x);
                lineH = Math.max(lineH, ch);
            }
            setMeasuredDimension(MeasureSpec.getMode(ws) == MeasureSpec.EXACTLY ? maxW : used, y + lineH);
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int maxW = r - l, x = 0, y = 0, lineH = 0;
            for (int i = 0; i < getChildCount(); i++) {
                android.view.View c = getChildAt(i);
                if (c.getVisibility() == GONE) continue;
                int cw = c.getMeasuredWidth() + 12, ch = c.getMeasuredHeight() + 12;
                if (x + cw > maxW && x > 0) {
                    x = 0;
                    y += lineH;
                    lineH = 0;
                }
                c.layout(x, y, x + c.getMeasuredWidth(), y + c.getMeasuredHeight());
                x += cw;
                lineH = Math.max(lineH, ch);
            }
        }
    }

    private void rememberLandscapeColumn() {
        landscapeViews.clear();
        landscapeParams.clear();
        for (int i = 0; i < rightCol.getChildCount(); i++) {
            landscapeViews.add(rightCol.getChildAt(i));
            landscapeParams.add(rightCol.getChildAt(i).getLayoutParams());
        }
        arrange(getResources().getConfiguration().orientation
                == android.content.res.Configuration.ORIENTATION_PORTRAIT);
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration c) {
        super.onConfigurationChanged(c);
        arrange(c.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT);
    }

    /**
     * Landscape: controls in a column at the right. Portrait: the same controls in a bar at the
     * bottom (mode switch, shutter, last shot, gear) - only the views are moved, nothing restarts.
     */
    private void arrange(boolean p) {
        portrait = p;
        for (LinearLayout r : multiFieldRows) layoutFieldGroups(r, p);   // #61
        rightCol.removeAllViews();
        if (shutterBox != null) shutterBox.removeAllViews();
        if (shutterLabel != null) shutterLabel.setTextSize(p ? 13 : 16);
        row.setOrientation(p ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        previewArea.setLayoutParams(p ? new LinearLayout.LayoutParams(-1, 0, 1f) : new LinearLayout.LayoutParams(0, -1, 1f));
        rightCol.setLayoutParams(p ? new LinearLayout.LayoutParams(-1, dp(130)) : new LinearLayout.LayoutParams(dp(170), -1));
        rightCol.setOrientation(p ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        rightCol.setGravity(p ? Gravity.CENTER_VERTICAL : Gravity.CENTER_HORIZONTAL);
        if (!p) {
            for (int i = 0; i < landscapeViews.size(); i++) rightCol.addView(landscapeViews.get(i), landscapeParams.get(i));
        } else if (role != ROLE_CAMERA) {
            // the mode switch takes the width that is left: fixed widths (404 dp) pushed the gear off
            // narrower screens (Beam Pro 360 dp, 2026-11-24); shutter / thumb / gear keep their size
            rightCol.addView(tabs, new LinearLayout.LayoutParams(0, -2, 1f));
            // the shutter with its label below ("PHOTO #0143"; it was missing in portrait)
            if (shutterBox == null) {
                shutterBox = new LinearLayout(this);
                shutterBox.setOrientation(LinearLayout.VERTICAL);
                shutterBox.setGravity(Gravity.CENTER_HORIZONTAL);
            }
            shutterBox.addView(shutter, new LinearLayout.LayoutParams(dp(84), dp(84)));
            if (shutterLabel != null) shutterBox.addView(shutterLabel, new LinearLayout.LayoutParams(-2, -2));
            rightCol.addView(shutterBox, new LinearLayout.LayoutParams(dp(100), -2));
            rightCol.addView(thumb, new LinearLayout.LayoutParams(dp(64), dp(48)));
            rightCol.addView(gearView, new LinearLayout.LayoutParams(dp(56), -2));
        } else {
            rightCol.addView(rightInfo, new LinearLayout.LayoutParams(0, -2, 1f));
            rightCol.addView(thumb, new LinearLayout.LayoutParams(dp(90), dp(68)));
            rightCol.addView(gearView, new LinearLayout.LayoutParams(dp(64), -2));
        }
        android.widget.FrameLayout.LayoutParams sl = (android.widget.FrameLayout.LayoutParams) settingsPanel.getLayoutParams();
        sl.width = (int) (getResources().getDisplayMetrics().widthPixels * (p ? 0.96 : 0.62));
        settingsPanel.setLayoutParams(sl);
        relayout(true);
    }

    private TextView rightLabel(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(GREY);
        t.setTextSize(14);
        t.setGravity(Gravity.CENTER);
        rightCol.addView(t);
        return t;
    }

    private TextView gearButton() {
        TextView g = new TextView(this);
        g.setText("⚙");
        g.setTextSize(40);
        g.setTextColor(Color.WHITE);
        g.setGravity(Gravity.CENTER);
        g.setOnClickListener(v -> {
            boolean open = settingsPanel.getVisibility() != android.view.View.VISIBLE;
            settingsPanel.setVisibility(open ? android.view.View.VISIBLE : android.view.View.GONE);
            if (open) refreshSettings();
        });
        rightCol.addView(g);
        gearView = g;
        return g;
    }

    // STANDBY button left of the image (master only; user 2026-11-17): all cameras off at once
    private TextView standbyBtn;

    private void addStandbyButton() {
        standbyBtn = new TextView(this);
        standbyBtn.setGravity(Gravity.CENTER);
        standbyBtn.setTextColor(0xFFE6E6E6);
        standbyBtn.setBackground(rounded(0x66000000, 0xFFE6E6E6));
        standbyBtn.setOnClickListener(v -> {
            boolean busy = master.record || aeRunning || master.photoBusy()
                    || (syncCamera != null && syncCamera.burstBusy()) || ledPending || (led != null && led.isCapturing());
            if (busy) {
                showNote("Busy (recording / photo / AE) - standby later");
                return;
            }
            enterStandby();
        });
        previewArea.addView(standbyBtn, new android.widget.FrameLayout.LayoutParams(1, 1));
    }

    /** Places the STANDBY button in the strip left of the image (icon only when the strip is narrow). */
    private void placeStandbyButton(int imgX, int imgY, int imgH) {
        if (standbyBtn == null) return;
        boolean wide = imgX >= dp(100);
        int w = wide ? Math.min(imgX - dp(20), dp(110)) : dp(52), h = wide ? dp(86) : dp(52);
        standbyBtn.setText(wide ? "\u263E\nSTANDBY" : "\u263E");
        standbyBtn.setTextSize(wide ? 15 : 22);
        android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(w, h);
        lp.leftMargin = wide ? (imgX - w) / 2 : dp(8);
        lp.topMargin = imgY + (imgH - h) / 2;
        standbyBtn.setLayoutParams(lp);
        standbyBtn.setVisibility(standby || master == null || !master.running ? android.view.View.GONE
                : android.view.View.VISIBLE);
        standbyBtn.bringToFront();
    }

    private TextureView buildMasterUi() {
        buildFrame();
        addStandbyButton();
        // right column: mode switch, shutter, gear
        rightLabel("CONTROL");
        tabs = new LinearLayout(this);
        tabs.setBackground(rounded(0xFF3C3C3C, 0));
        tabs.setPadding(dp(3), dp(3), dp(3), dp(3));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(-1, -2);
        tlp.setMargins(0, dp(10), 0, dp(10));
        rightCol.addView(tabs, tlp);
        videoTab = tab(tabs, "VIDEO");
        photoTab = tab(tabs, "PHOTO");
        videoTab.setOnClickListener(v -> {
            master.setPhotoMode(false);
            savePhotoPrefs();
            leftPlus();
        });
        photoTab.setOnClickListener(v -> {
            master.setPhotoMode(true);
            savePhotoPrefs();
        });
        rightCol.addView(new android.view.View(this), new LinearLayout.LayoutParams(1, 0, 1f));
        shutter = new ShutterView(this);
        rightCol.addView(shutter, new LinearLayout.LayoutParams(dp(110), dp(110)));
        shutter.setOnClickListener(v -> onShutter());
        // the photo moment of an HDR burst is the touch-down: the frames before it have no touch shake
        shutter.setOnTouchListener((v, e) -> {
            boolean burstMode = master != null && master.photoMode && master.effFormat() == 3;
            if (e.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) {
                long ageNs = (android.os.SystemClock.uptimeMillis() - e.getEventTime()) * 1_000_000L;
                shutterDownNs = android.os.SystemClock.elapsedRealtimeNanos() - Math.max(0, ageNs);
                // HDR burst fires at once on touch-down (the ring holds only ~0.27 s of frames)
                if (burstMode) onShutter();
            }
            return burstMode;                                 // burst: no second shot on release
        });
        shutterLabel = rightLabel("REC");
        shutterLabel.setTextColor(Color.WHITE);
        shutterLabel.setTextSize(16);
        thumb = new android.widget.ImageView(this);
        thumb.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        thumb.setOnClickListener(v -> openViewer());
        LinearLayout.LayoutParams thl = new LinearLayout.LayoutParams(dp(120), dp(68));
        thl.setMargins(0, dp(10), 0, 0);
        rightCol.addView(thumb, thl);
        rightCol.addView(new android.view.View(this), new LinearLayout.LayoutParams(1, 0, 1f));
        gearButton();

        buildMasterSettings(settingsContent);
        rememberLandscapeColumn();

        if (role == ROLE_MASTER_CAMERA) {
            // tap to focus: the master focuses there and sends its focus distance to all cameras
            previewView.setOnTouchListener((v, e) -> {
                if (settingsPanel.getVisibility() == android.view.View.VISIBLE) {   // tap on the image: close the menu
                    if (e.getAction() == android.view.MotionEvent.ACTION_UP) settingsPanel.setVisibility(android.view.View.GONE);
                    return true;
                }
                if (e.getAction() != android.view.MotionEvent.ACTION_UP || syncCamera == null) return true;
                float u = e.getX() / previewView.getWidth(), w = e.getY() / previewView.getHeight();
                master.log.add(String.format(Locale.US, "tap focus at %.2f, %.2f ...", u, w));
                showFocusSquare(e.getX(), e.getY(), 0);
                syncCamera.tapFocus(u, w, displayRotationDeg(), (d, sharp) -> ui.post(() -> {
                    buzz(3);                                  // focus set: short click
                    showFocusSquare(Float.NaN, Float.NaN, sharp ? 1 : 2);
                    master.focusManual = true;
                    master.focusDiopters = d;
                    distEdit.setText(d > 0.001f ? String.format(Locale.US, "%.2f", 1 / d) : "inf");
                    master.lookChanged(String.format(Locale.US, "tap focus: %s%s", focusText(d),
                            sharp ? "" : " (not sharp?)"));
                }));
                return true;
            });
            return previewView;
        }
        // CONTROL only (no camera): there is no image here - say where to tap (item 38)
        previewView.setOnTouchListener((v, e) -> {
            if (e.getAction() != android.view.MotionEvent.ACTION_UP) return true;
            if (settingsPanel.getVisibility() == android.view.View.VISIBLE) {
                settingsPanel.setVisibility(android.view.View.GONE);
                return true;
            }
            showNote("Focus: tap the image on a camera phone - its distance is used by all phones "
                    + "(or the Focus chip here: slider / auto).");
            return true;
        });
        return null;
    }

    // FOCUS SQUARE: where the tap focused (the camera's focus area: 10 % of the image width), white
    // while focusing, green when sharp, yellow when not sure; gone ~1 s after (at most 4 s)
    private android.view.View focusSquare;
    private final Runnable hideFocusSquare = () -> {
        if (focusSquare != null) focusSquare.setVisibility(android.view.View.GONE);
    };

    /** state 0 = focusing (x, y = tap in the preview view), 1 = sharp, 2 = not sharp (x, y unused). */
    private void showFocusSquare(float x, float y, int state) {
        if (previewArea == null || previewView == null) return;
        if (focusSquare == null) {
            focusSquare = new android.view.View(this);
            previewArea.addView(focusSquare, new android.widget.FrameLayout.LayoutParams(1, 1));
        }
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setColor(Color.TRANSPARENT);
        g.setCornerRadius(dp(4));
        g.setStroke(dp(2), state == 1 ? 0xFF40E040 : state == 2 ? 0xFFFFC000 : Color.WHITE);
        focusSquare.setBackground(g);
        if (state == 0) {
            int side = Math.max(dp(48), Math.round(0.10f * Math.max(previewView.getWidth(), previewView.getHeight())));
            android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(side, side);
            lp.leftMargin = Math.round(previewView.getLeft() + x - side / 2f);
            lp.topMargin = Math.round(previewView.getTop() + y - side / 2f);
            focusSquare.setLayoutParams(lp);
        }
        focusSquare.setVisibility(android.view.View.VISIBLE);
        focusSquare.bringToFront();
        ui.removeCallbacks(hideFocusSquare);
        ui.postDelayed(hideFocusSquare, state == 0 ? 4000 : 1000);
    }

    private TextView tab(LinearLayout tabs, String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(14);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(4), dp(8), dp(4), dp(8));
        tabs.addView(t, new LinearLayout.LayoutParams(0, -2, 1f));
        return t;
    }

    // astro series running (master only role: estimated end of the series)
    private long astroUntilMs;

    private boolean astroRunning() {
        if (syncCamera != null) return syncCamera.astroBusy();
        return SystemClock.elapsedRealtime() < astroUntilMs;
    }

    private boolean astroSelected() {
        return master.photoMode && master.photoFormat == 3 && master.hdrMode == PhotoBurst.MODE_ASTRO;
    }

    // ---- V0.109 dev04 (#51): hardware keys as the shutter of the CONTROL ----
    private boolean hwKeys;
    private long lastHwKeyMs;

    private static boolean isShutterKey(int code) {
        switch (code) {
            case android.view.KeyEvent.KEYCODE_VOLUME_UP:
            case android.view.KeyEvent.KEYCODE_VOLUME_DOWN:
            case android.view.KeyEvent.KEYCODE_CAMERA:
            case android.view.KeyEvent.KEYCODE_HEADSETHOOK:
            case android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case android.view.KeyEvent.KEYCODE_MEDIA_PLAY:
            case android.view.KeyEvent.KEYCODE_ENTER:
            case android.view.KeyEvent.KEYCODE_NUMPAD_ENTER:
            case android.view.KeyEvent.KEYCODE_SPACE:
                return true;
            default:
                return false;
        }
    }

    @Override
    public boolean dispatchKeyEvent(android.view.KeyEvent ev) {
        int code = ev.getKeyCode();
        if (master == null || !hwKeys || code == android.view.KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(ev);
        boolean typing = getCurrentFocus() instanceof EditText;
        boolean textKey = code == android.view.KeyEvent.KEYCODE_ENTER || code == android.view.KeyEvent.KEYCODE_SPACE
                || code == android.view.KeyEvent.KEYCODE_NUMPAD_ENTER;
        String name = android.view.KeyEvent.keyCodeToString(code).replace("KEYCODE_", "");
        if (!isShutterKey(code) || (typing && textKey)) {
            if (ev.getAction() == android.view.KeyEvent.ACTION_DOWN && ev.getRepeatCount() == 0 && !typing) {
                master.log.add("key " + name + " (" + code + "): not a shutter key");
            }
            return super.dispatchKeyEvent(ev);
        }
        if (ev.getAction() != android.view.KeyEvent.ACTION_DOWN) return true;     // key up: consumed
        if (ev.getRepeatCount() > 0) return true;                                // held key: no repeats
        long ageMs = Math.max(0, SystemClock.uptimeMillis() - ev.getEventTime());
        long now = SystemClock.elapsedRealtime();
        String why = null;
        if (now - lastHwKeyMs < 300) why = "double press";
        else if (!master.running && !master.record) why = "cameras not running";
        lastHwKeyMs = now;
        if (why != null) {
            master.log.add("key " + name + ": ignored (" + why + ")");
            return true;
        }
        master.log.add("key " + name + " -> shutter (event " + ageMs + " ms old"
                + (ev.getDeviceId() > 0 && ev.getDevice() != null ? ", " + ev.getDevice().getName() : "") + ")");
        shutterDownNs = SystemClock.elapsedRealtimeNanos() - ageMs * 1_000_000L;
        onShutter();
        return true;
    }

    private void onShutter() {
        if (syncWait != null) {                               // dev12m: a second press cancels the wait for sync
            ui.removeCallbacks(syncWait);
            syncWait = null;
            showNote("waiting for sync cancelled - no photo");
            master.log.add("shutter: wait for sync cancelled");
            return;
        }
        if (timerEndMs > 0) {                                 // dev11: a second press cancels the self-timer
            cancelSelfTimer("self-timer cancelled");
            return;
        }
        if (master.photoMode && tlOn && !astroSelected()) {   // time-lapse: start / stop
            if (tlRunning) stopTimelapse("stopped by the user");
            else startTimelapse();
            return;
        }
        if (master.photoMode && astroRunning()) {             // STOP ASTRO
            master.astroStopSeq++;
            astroUntilMs = 0;
            if (syncCamera != null) syncCamera.stopAstro();
            master.log.add("astro series stopped by the user");
            return;
        }
        if (master.photoMode) {
            if (master.running) {
                // every phone must have saved the previous photo (else phones skip different photos and
                // the pairs do not match); dev09: all formats, not only HDR bursts
                if (!photoReady()) {
                    android.widget.Toast.makeText(this, "Still saving the previous photo - wait a moment",
                            android.widget.Toast.LENGTH_SHORT).show();
                    return;
                }
                int d = selfTimerS();
                if (d > 0) {                                  // dev11: self-timer
                    startSelfTimer(d * 1000L, () -> firePhoto(android.os.SystemClock.elapsedRealtimeNanos()));
                    master.log.add("self-timer " + d + " s");
                    return;
                }
                firePhoto(shutterDownNs > 0 ? shutterDownNs : android.os.SystemClock.elapsedRealtimeNanos());
            }
            return;
        }
        if (master.record) grabThumb();                       // last image of the recording
        if (!master.running && !master.record) {
            master.log.add("record: the cameras are not running");
            return;
        }
        int d = master.record ? 0 : selfTimerS();             // dev12: self-timer before the START only
        if (d > 0) {
            startSelfTimer(d * 1000L, () -> {
                if (master.record || !master.running) return;
                master.soundOffsetNs = MasterNode.AUTO;
                master.setRecord(true);
            });
            master.log.add("self-timer " + d + " s (video)");
            return;
        }
        // dev05: each phone uses its own sound offset (ownSoundNs); the CONTROL no longer sends one
        master.soundOffsetNs = MasterNode.AUTO;
        master.setRecord(!master.record);
    }

    /**
     * Every phone must have saved the previous photo (else the pairs do not match). dev09 (user 2026-12-06): all
     * formats (JPEG / RAW were not checked: a phone still saving skipped the next photo), wait up to 60 s.
     * Not with the remote shutter (the other app saves; nothing is reported).
     */
    private boolean photoReady() {
        if (remoteOn()) return true;
        boolean busy = master.photoBusy(60_000) || (syncCamera != null && syncCamera.photoBusy());
        if (busy) {                                       // dev02b: why (#144: a refused press, cause unknown)
            String r = master.photoBusyReason(60_000);
            String o = syncCamera != null ? syncCamera.photoBusyReason() : null;
            String why = "shutter refused (still saving): " + (r != null ? r : "") + (r != null && o != null ? "; " : "")
                    + (o != null ? o : "") + (r == null && o == null ? "?" : "");
            master.log.add(why);
            android.util.Log.w("SyncCamPhone", why);           // readable with adb logcat
        }
        return !busy;
    }

    /** dev11 (#57): the Wi-Fi asymmetry in use, for the info files. */
    private String asymText() {
        if (master != null) {
            return master.asymNs == MasterNode.AUTO ? "Wi-Fi asym: CONTROL = reference, cameras auto (own model)"
                    : String.format(Locale.US, "Wi-Fi asym: CONTROL = reference, cameras %d us (set)", master.asymNs / 1000);
        }
        if (camera != null) {
            return String.format(Locale.US, "Wi-Fi asym %d us (%s)", camera.effAsymNs() / 1000,
                    camera.asymNs == MasterNode.AUTO ? "auto, own model" : "set by the CONTROL");
        }
        return "Wi-Fi asym -";
    }

    /** The shutter's photo (at once, or at the end of the self-timer). */
    private void firePhoto(long touchNs) {
        if (!master.running || !master.photoMode) return;
        if (!photoReady()) {
            android.widget.Toast.makeText(this, "Still saving the previous photo - wait a moment",
                    android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        if (astroSelected() && syncCamera == null) {
            astroUntilMs = SystemClock.elapsedRealtime() + 2000 + 2500 + astroSeconds * 1000L + 30_000;
        }
        whenSynced(touchNs, this::takeOnePhoto);
    }

    // ------------------------------------------------------------------ dev12m: the shot waits for sync
    // (user 2026-12-15, Pixel 4 #154: pressed ~2 s after AE switched 8 fps -> 30 fps, the CAMERA still 10.8 ms off:
    // long block dropped, dark photo). Every camera phone must be within SYNC_SHOT_US (phase + clock) for
    // SYNC_STABLE_MS without a break, and SYNC_AFTER_PERIOD_MS must have passed since the frame time changed;
    // else the press waits (up to SYNC_WAIT_MS, then no photo). Shutter, self-timer, time-lapse.
    static final double SYNC_SHOT_US = 1000;
    static final long SYNC_STABLE_MS = 1500, SYNC_AFTER_PERIOD_MS = 3000, SYNC_WAIT_MS = 8000;
    private long syncOkSinceMs, periodSeenNs, periodChangedMs;
    private Runnable syncWait;

    /** CONTROL tick: is every camera in step right now (no held values)? */
    private void syncGateTick() {
        long now = SystemClock.elapsedRealtime();
        if (master.periodNs != periodSeenNs) {
            periodSeenNs = master.periodNs;
            periodChangedMs = now;
        }
        boolean ok = master.running;
        for (MasterNode.ClientInfo c : master.clients.values()) {
            if (c.lost) continue;
            if (c.offsetErrUs < 0) ok = false;
            else if (c.id.equals(master.refId)) ok &= c.offsetErrUs <= SYNC_SHOT_US;
            else ok &= c.phaseValid && Math.abs(c.phaseUs) + c.offsetErrUs <= SYNC_SHOT_US;
        }
        if (!ok) syncOkSinceMs = 0;
        else if (syncOkSinceMs == 0) syncOkSinceMs = now;
    }

    private boolean syncReady() {
        if (remoteOn()) return true;                      // the other app takes the photo
        long now = SystemClock.elapsedRealtime();
        return syncOkSinceMs > 0 && now - syncOkSinceMs >= SYNC_STABLE_MS && now - periodChangedMs >= SYNC_AFTER_PERIOD_MS;
    }

    /** Runs shot(touchNs) at once when in step, else when in step (then with the time of that moment). */
    private void whenSynced(long touchNs, java.util.function.LongConsumer shot) {
        if (syncReady()) {
            shot.accept(touchNs);
            return;
        }
        final long t0 = SystemClock.elapsedRealtime();
        showWarnNote("waiting for sync \u2026");
        master.log.add("shutter: waiting for sync");
        if (syncWait != null) ui.removeCallbacks(syncWait);
        syncWait = new Runnable() {
            @Override public void run() {
                if (syncWait != this) return;
                if (!master.running || !master.photoMode) {
                    syncWait = null;
                    return;
                }
                long w = SystemClock.elapsedRealtime() - t0;
                if (syncReady()) {
                    syncWait = null;
                    master.log.add(String.format(Locale.US, "shutter: in sync after %.1f s", w / 1000.0));
                    showNote(String.format(Locale.US, "in sync after %.1f s", w / 1000.0));
                    shot.accept(SystemClock.elapsedRealtimeNanos());   // the frames of NOW, not of the press
                    return;
                }
                if (w > SYNC_WAIT_MS) {
                    syncWait = null;
                    master.log.add("shutter: not in sync after 8 s - no photo");
                    showRedNote("Not in sync - photo not taken");
                    ui.removeCallbacks(hideNote);
                    ui.postDelayed(hideNote, 8000);
                    return;
                }
                ui.postDelayed(this, 100);
            }
        };
        ui.postDelayed(syncWait, 100);
    }

    // ------------------------------------------------------------------ V0.203 dev11: self-timer (user 2026-12-11)
    // PHOTO "Self-timer s" (0 = off, max 60): the shutter starts a countdown (large digits on all phones, a
    // vibration each second on the CONTROL but none at 0 - no shake at the shot, beeps at 3, 2, 1), then the
    // photo; a second press cancels. Time-lapse: only before the FIRST shot (its AE runs before it).
    private EditText selfTimerEdit, selfTimerEditV;     // dev12: the same value in PHOTO and VIDEO
    private boolean selfTimerSyncing;

    /** dev12: the two self-timer fields (PHOTO, VIDEO) always show the same value. */
    private void linkSelfTimer(EditText a, EditText b) {
        a.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int af) {
            }

            @Override public void onTextChanged(CharSequence s, int st, int bf, int c) {
            }

            @Override public void afterTextChanged(android.text.Editable s) {
                if (selfTimerSyncing || b == null || s.toString().equals(b.getText().toString())) return;
                selfTimerSyncing = true;
                b.setText(s.toString());
                selfTimerSyncing = false;
            }
        });
    }
    private long timerEndMs;                              // CONTROL: elapsedRealtime of the timed shot, 0 = none
    private Runnable timerFire;
    private TextView countView;
    private int countShown = -1;
    private android.media.ToneGenerator tone;

    private int selfTimerS() {
        return selfTimerEdit == null ? 0 : (int) Math.max(0, Math.min(60, Math.round(parse(selfTimerEdit, 0))));
    }

    private void startSelfTimer(long delayMs, Runnable action) {
        long now = SystemClock.elapsedRealtime();
        timerEndMs = now + delayMs;
        master.timerEnd = SystemClock.elapsedRealtimeNanos() + delayMs * 1_000_000L;
        timerFire = () -> {
            timerEndMs = 0;
            master.timerEnd = 0;
            master.lookChanged("self-timer: shot");
            action.run();
        };
        ui.postDelayed(timerFire, delayMs);
        master.lookChanged(String.format(Locale.US, "self-timer: %s in %d s", master.photoMode ? "photo" : "recording",
                delayMs / 1000));
        ui.removeCallbacks(countRun);
        ui.post(countRun);
    }

    private void cancelSelfTimer(String why) {
        if (timerFire != null) ui.removeCallbacks(timerFire);
        timerFire = null;
        timerEndMs = 0;
        master.timerEnd = 0;
        master.lookChanged(why);
        showNote(why);
    }

    /** End of the countdown on this phone (elapsedRealtime ms), 0 = none. */
    private long countEndMs() {
        if (master != null) {
            if (timerEndMs > 0) return timerEndMs;
            if (tlRunning && tlCount == 0 && tlDelayed) return tlNextMs;
            return 0;
        }
        if (camera != null && camera.timerEnd > 0) {
            long ms = msUntilMaster(camera.timerEnd);
            return ms > 0 ? SystemClock.elapsedRealtime() + ms : 0;
        }
        return 0;
    }

    /** Countdown display (all phones) + vibration and beeps (CONTROL), every 50 ms while one runs. */
    private final Runnable countRun = new Runnable() {
        @Override
        public void run() {
            long end = countEndMs();
            long r = end - SystemClock.elapsedRealtime();
            if (end <= 0 || r <= 0) {
                if (countView != null) countView.setVisibility(android.view.View.GONE);
                countShown = -1;
                return;
            }
            int s = (int) ((r + 999) / 1000);
            if (s != countShown) {
                countShown = s;
                if (countView != null) {
                    countView.setText(String.valueOf(s));
                    countView.setVisibility(android.view.View.VISIBLE);
                }
                if (master != null) {
                    buzz(4);                                   // s >= 1 here: never at 0 (no shake at the shot)
                    if (s <= 3) beep();
                }
            }
            ui.postDelayed(this, 50);
        }
    };

    private void beep() {
        try {
            // NOTIFICATION stream on purpose (user 2026-12-11): the phone's vibrate / silent mode switches the beeps off
            if (tone == null) tone = new android.media.ToneGenerator(android.media.AudioManager.STREAM_NOTIFICATION, 90);
            tone.startTone(android.media.ToneGenerator.TONE_PROP_BEEP, 150);
        } catch (Exception ignored) {
        }
    }

    /** One synchronised photo on all phones (shutter, time-lapse). */
    private void takeOnePhoto(long touchNs) {
        if (master.effFormat() == 3) {
            master.hdrPlan = computeHdrPlan();
            applyHdr(master.effHdrMode(), master.brightness, master.natural, master.hdrPlan);
        }
        master.takePhoto(touchNs);
        checkPhoto(master.photoSeq, master.photoTime, master.running);   // own camera: at once
        if (jpegActive() && master.periodNs > 40_000_000L) {
            showNote(String.format(Locale.US, "Hold still (%.2f s)", master.exposureNs / 1e9));   // dev08: long JPEG
        } else if (plusActive() && master.periodNs > 40_000_000L && master.hdrPlan != null) {
            // V0.203 dev07: night frames - the frames after the press still come (slots -1, +1, -2, +2 ...)
            int n = 1 + (master.hdrPlan.isEmpty() || master.hdrPlan.equals("-") ? 0 : master.hdrPlan.split(";").length);
            double s = ((n - 1 + 1) / 2 + 1) * master.periodNs / 1e9;
            showNote(String.format(Locale.US, "Hold still (%.1f s)", s));
        }
    }

    // ------------------------------------------------------------------ time-lapse (2026-11-21)
    // Interval + number of frames (0 = until stopped); focus and white balance locked at the start on all
    // phones; AE locked at the start, or before each shot (~3 s ahead) with at most 1/3 EV change per shot
    // (sunrise without frame-to-frame flicker). Every sequence in its own folder Timelapse_NNNN.
    private EditText tlIntervalEdit, tlFramesEdit;
    private boolean tlOn;                            // setting: the shutter starts a time-lapse
    private int tlAeMode;                            // 0 = AE locked at the start, 1 = before each shot, 2 = keep shutter
    private double tlShutterMs;                      // dev13: "keep shutter" - the shutter at the start of the series
    private boolean tlRunning, tlAeStarted, tlAeShot, tlFocusWas;
    private int tlCount, tlFrames;
    private long tlNextMs, tlIntervalMs;
    private long tlLastShotMs;                       // dev09: elapsedRealtime of the last shot
    private boolean tlDelayShown;                    // dev09: "interval too short" shown in this series
    private double tlLight;                          // exposure ms x ISO of the last shot
    private boolean tlDelayed;                       // dev11: this series started with the self-timer
    private long tlAeDoneMs;                         // dev08b: end of the last AE (the shot waits for its frames)
    private long tlSaveWaitMs;                       // dev08d: since when a due shot waits for saving (0 = not)
    static final double TL_MAX_STEP = Math.pow(2, 1 / 3.0);

    private void buildTimelapseUi(LinearLayout photo) {
        subhead(photo, "Time-lapse");
        seg(photo, "Time-lapse", new String[]{"Off", "On"}, () -> tlOn ? 1 : 0, k -> {
            tlOn = k == 1;
            if (!tlOn && tlRunning) stopTimelapse("switched off");
            savePhotoPrefs();
        });
        LinearLayout r = fieldRow(photo);
        tlIntervalEdit = field(r, "Interval s", "5");   // V0.211: default 5 s / 300 frames (user)
        tlFramesEdit = field(r, " frames (0 = until stopped)", "300");
        seg(photo, "Time-lapse AE", new String[]{"locked at start", "each shot (smoothed)", "keep shutter"}, () -> tlAeMode, k -> {
            tlAeMode = k;
            savePhotoPrefs();
        });
        hint(photo, "On: the shutter starts / stops the series (same format as single photos, not Astro). Focus and "
                + "white balance are locked at the start. Each shot: AE ~3 s before every photo, at most 1/3 EV "
                + "change per shot (e.g. a sunrise without flicker). Keep shutter: like each shot, but the shutter of the "
                + "start stays (the same motion blur in every frame) and the ISO follows; only at the ISO limits does the "
                + "shutter give way. Each series in its own folder Timelapse_NNNN.");
    }

    private void startTimelapse() {
        if (tlClearAtSeq > 0) {
            showNote("Time-lapse: the last photos of the previous series are still being saved");
            return;
        }
        if (!master.running) {
            showNote("Time-lapse: the cameras are not running");
            return;
        }
        tlIntervalMs = Math.round(Math.max(1, parse(tlIntervalEdit, 5)) * 1000);
        tlFrames = (int) Math.max(0, parse(tlFramesEdit, 300));
        long minMs = master.effFormat() == 3 ? 8000 : 2000;
        String warn = tlIntervalMs < minMs ? String.format(Locale.US, "\ninterval short for %s: shots may be skipped (>= %d s)",
                master.effFormat() == 3 ? "HDR" : "this format", minMs / 1000) : "";
        // focus locked: the master's measured distance on all phones (the same focus in both pictures)
        tlFocusWas = master.focusManual;
        if (!master.focusManual && syncCamera != null && syncCamera.lastFocusDiopters >= 0) {
            master.focusManual = true;
            master.focusDiopters = syncCamera.lastFocusDiopters;
        }
        // white balance locked (shared WB is locked after AE already; presets / K stay as they are)
        if (WB_NAMES[wbChoice].equals("auto")) lockWb();
        tlClearAtSeq = 0;
        master.timelapse = master.nextPhotoNumber();
        Downloads.sub = String.format(Locale.US, "Timelapse_%04d/", master.timelapse);
        tlRunning = true;
        tlCount = 0;
        tlDelayShown = false;
        tlLastShotMs = 0;
        tlSaveWaitMs = 0;
        int delayS = selfTimerS();                        // dev11: self-timer only before the first shot
        tlDelayed = delayS > 0;
        tlNextMs = SystemClock.elapsedRealtime() + 1000 + delayS * 1000L;
        if (tlDelayed) {
            master.timerEnd = SystemClock.elapsedRealtimeNanos() + (1000 + delayS * 1000L) * 1_000_000L;
            ui.removeCallbacks(countRun);
            ui.post(countRun);
        }
        tlAeStarted = false;
        tlLight = master.exposureNs / 1e6 * master.iso;
        if (programActive() && aeNeedLight > 0) tlLight = aeNeedLight;   // dev08b: the program's light need
        tlShutterMs = master.exposureNs / 1e6;                             // dev13: keep shutter
        master.lookChanged(String.format(Locale.US, "time-lapse started: every %.1f s, %s frames, AE %s, folder %s",
                tlIntervalMs / 1000.0, tlFrames == 0 ? "until stopped" : String.valueOf(tlFrames),
                tlAeMode == 2 ? "keep shutter " + exposureText(Math.round(tlShutterMs * 1e6))
                        : tlAeMode == 1 ? "each shot" : "locked", Downloads.sub));
        showNote("Time-lapse started" + warn);
    }

    private int tlClearAtSeq;                        // folder kept until every phone saved this photo
    private long tlClearMs;

    private void stopTimelapse(String why) {
        if (!tlRunning) return;
        tlRunning = false;
        master.timerEnd = 0;                             // dev11: a countdown before the first shot ends too
        master.focusManual = tlFocusWas;
        // the folder stays until every phone has saved the last photo (else it lands outside: 2026-11-21)
        tlClearAtSeq = tlCount > 0 ? master.photoSeq : 0;
        tlClearMs = SystemClock.elapsedRealtime();
        if (tlClearAtSeq == 0) clearTimelapseFolder();
        master.lookChanged("time-lapse " + why + " after " + tlCount + " photos");
        showNote("Time-lapse " + why + ": " + tlCount + " photos");
    }

    private void clearTimelapseFolder() {
        tlClearAtSeq = 0;
        master.timelapse = 0;
        Downloads.sub = "";
        master.lookChanged("time-lapse folder closed");
    }

    /** Master update loop: AE ahead of the shot, then the shot when the phones are ready. */
    private void timelapseTick() {
        // (the master's own camera too: lastPhotoSeq is set after its files are written - the Beam Pro's
        // in-app JPEG took long enough that its last photo landed outside the folder, 2026-11-21)
        if (!tlRunning && tlClearAtSeq > 0 && ((master.photoSavedEverywhere(tlClearAtSeq)
                && (syncCamera == null || syncCamera.lastPhotoSeq >= tlClearAtSeq))
                || SystemClock.elapsedRealtime() - tlClearMs > 60_000)) {
            clearTimelapseFolder();
        }
        if (!tlRunning) return;
        if (!master.running || !master.photoMode || astroSelected()) {
            stopTimelapse("stopped (cameras / mode changed)");
            return;
        }
        long now = SystemClock.elapsedRealtime();
        lastTouchMs = now;                               // no standby during a time-lapse
        if (tlAeMode >= 1 && (tlCount > 0 || (tlDelayed && selfTimerS() >= 4)) && !tlAeStarted && now >= tlNextMs - 3000 && !aeRunning) {
            tlAeStarted = true;
            tlAeShot = true;
            autoExposure();
        }
        if (now < tlNextMs || aeRunning) return;
        if (!photoReady()) {
            if (tlSaveWaitMs == 0) tlSaveWaitMs = now;          // dev08d: waiting for SAVING (not for the AE)
            return;
        }
        // dev08b: after the AE, the frames must show its final setting first (2026-12-11: shots right after
        // the AE were taken at its measuring ISO 3200; one phone old, the other new) - own frames fresh and
        // at least 8 frames (>= 0.6 s) for the cameras (network + their pipeline)
        if (tlAeDoneMs > 0 && (now - tlAeDoneMs < Math.max(600, 8 * master.periodNs / 1_000_000)
                || (!previewFresh() && now - tlAeDoneMs < freshTimeoutMs()))) return;
        // dev09: a shot delayed by saving (not by AE) -> tell the user once per series
        // dev08d: only the time spent waiting for saving counts (2026-12-11: the wait for the AE's frames after
        // the light changed showed this dialog although saving was done)
        long saveWait = tlSaveWaitMs > 0 ? now - tlSaveWaitMs : 0;
        tlSaveWaitMs = 0;
        if (tlCount > 0 && !tlDelayShown && saveWait > 500 && tlLastShotMs > 0) {
            tlDelayShown = true;
            double saveS = (now - tlLastShotMs) / 1000.0;
            master.log.add(String.format(Locale.US, "time-lapse: shot delayed, saving took %.1f s", saveS));
            infoDialog("Time-lapse: interval too short", String.format(Locale.US, "Interval shorter than the saving "
                    + "time (last photo: %.1f s). Each shot waits until all phones have saved the previous one; "
                    + "the series stays on its interval grid.", saveS));
        }
        if (tlCount == 0 && master.timerEnd != 0) {
            master.timerEnd = 0;                         // dev11: countdown over
            master.lookChanged("time-lapse: first shot");
        }
        whenSynced(SystemClock.elapsedRealtimeNanos(), this::takeOnePhoto);   // dev12m
        tlLastShotMs = now;
        tlCount++;
        tlAeStarted = false;
        // the next shot on the planned grid (a busy phone delays a shot, it does not shift the series)
        while (tlNextMs <= now) tlNextMs += tlIntervalMs;
        if (tlFrames > 0 && tlCount >= tlFrames) stopTimelapse("finished");
    }

    /**
     * Measured defaults of this phone model: {Wi-Fi asym us, sound offset ms} (Pico LED + buzzer
     * tests, 2026-11-14). Pixel 7a: 310 / -85, Pixel 4: 340 / -62; other models: the 7a values.
     */
    /** Empty field = MasterNode.AUTO (each camera its own model value), else value * scale. */
    private static long parseAuto(EditText e, double scale) {
        String s = e.getText().toString().trim();
        if (s.isEmpty()) return MasterNode.AUTO;
        try {
            return Math.round(Double.parseDouble(s) * scale);
        } catch (NumberFormatException x) {
            return MasterNode.AUTO;
        }
    }

    static int[] modelDefaults() {
        String m = android.os.Build.MODEL;
        if (m != null && m.matches("Pixel 4( XL)?")) return new int[]{340, -62};
        return new int[]{310, -85};
    }

    // ------------------------------------------------------------------ settings panel (master): tabs
    // (clean-up 2026-11-17: one long list with tap-to-cycle buttons -> tabs, every option visible as a
    // segmented row, the selected one highlighted; values and their meaning unchanged)
    private static final String[] TABS = {"PHOTO", "VIDEO", "WB · TONE · FOCUS", "SYSTEM"};   // dev08: HDR & ASTRO gone
    private static final int TAB_PHOTO = 0, TAB_VIDEO = 1, TAB_SYSTEM = 3;
    private final LinearLayout[] tabPages = new LinearLayout[TABS.length];
    private final TextView[] tabHeads = new TextView[TABS.length];
    private int tabSel;
    private final List<Runnable> segRefresh = new ArrayList<>();
    private LinearLayout plusRow, singleRow, astroRow, kelvinRow;

    private void selectTab(int t) {
        tabSel = t;
        for (int i = 0; i < TABS.length; i++) {
            if (tabPages[i] != null) tabPages[i].setVisibility(i == t ? android.view.View.VISIBLE : android.view.View.GONE);
            if (tabHeads[i] != null) {
                tabHeads[i].setBackground(rounded(i == t ? 0xFFE6E6E6 : 0x00000000, i == t ? 0 : 0xFF606060));
                tabHeads[i].setTextColor(i == t ? 0xFF141414 : Color.WHITE);
            }
        }
        if (settingsPanel != null) settingsPanel.scrollTo(0, 0);
        refreshSettings();
    }

    /** All segmented rows + the rows that only apply to some choices (master). */
    private void refreshSettings() {
        if (master == null) return;
        for (Runnable r : segRefresh) r.run();
        if (singleRow != null) singleRow.setVisibility(formatTile() == 0 ? android.view.View.VISIBLE : android.view.View.GONE);
        if (plusRow != null) plusRow.setVisibility(formatTile() == 1 ? android.view.View.VISIBLE : android.view.View.GONE);
        if (astroRow != null) astroRow.setVisibility(formatTile() == 2 ? android.view.View.VISIBLE : android.view.View.GONE);
        if (kelvinRow != null) kelvinRow.setVisibility(WB_NAMES[wbChoice].equals("K") ? android.view.View.VISIBLE : android.view.View.GONE);
    }

    /**
     * A row "label   [opt] [opt] ..." - all options visible, the selected one (sel) highlighted;
     * a tap calls pick(index) and refreshes all rows.
     */
    private LinearLayout seg(LinearLayout page, String label, String[] opts, java.util.function.IntSupplier sel,
                             java.util.function.IntConsumer pick) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(4), 0, dp(4));
        TextView l = new TextView(this);
        l.setText(label);
        l.setTextSize(13);
        l.setTextColor(0xFFD0D0D0);
        row.addView(l, new LinearLayout.LayoutParams(dp(128), -2));
        android.widget.HorizontalScrollView hs = new android.widget.HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        LinearLayout opt = new LinearLayout(this);
        hs.addView(opt);
        row.addView(hs, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView[] b = new TextView[opts.length];
        for (int i = 0; i < opts.length; i++) {
            TextView t = new TextView(this);
            t.setText(opts[i]);
            t.setTextSize(13);
            t.setSingleLine();
            t.setGravity(Gravity.CENTER);
            t.setPadding(dp(12), dp(7), dp(12), dp(7));
            final int k = i;
            t.setOnClickListener(v -> {
                if (master == null) return;
                pick.accept(k);
                refreshSettings();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.setMargins(0, 0, dp(6), 0);
            opt.addView(t, lp);
            b[i] = t;
        }
        page.addView(row);
        segRefresh.add(() -> {
            int s = sel.getAsInt();
            for (int i = 0; i < b.length; i++) {
                b[i].setBackground(rounded(i == s ? 0xFFE6E6E6 : 0xFF2C2C2C, 0));
                b[i].setTextColor(i == s ? 0xFF141414 : Color.WHITE);
            }
        });
        return row;
    }

    /** V0.203 dev09 (user 2026-12-11): the main choice (Format JPEG / HDR+ / Astro) in larger tiles. */
    private void bigSeg(LinearLayout row) {
        if (row.getChildCount() < 2) return;
        View l = row.getChildAt(0);
        if (l instanceof TextView) ((TextView) l).setTextSize(15);
        View hs = row.getChildAt(1);
        if (!(hs instanceof ViewGroup) || ((ViewGroup) hs).getChildCount() == 0) return;
        View o = ((ViewGroup) hs).getChildAt(0);
        if (!(o instanceof ViewGroup)) return;
        ViewGroup opt = (ViewGroup) o;
        for (int i = 0; i < opt.getChildCount(); i++) {
            View c = opt.getChildAt(i);
            if (!(c instanceof TextView)) continue;
            TextView t = (TextView) c;
            t.setTextSize(18);
            t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            t.setMinWidth(dp(92));
            t.setPadding(dp(18), dp(12), dp(18), dp(12));
            ViewGroup.LayoutParams lp = t.getLayoutParams();
            if (lp instanceof LinearLayout.LayoutParams) ((LinearLayout.LayoutParams) lp).setMargins(0, 0, dp(10), 0);
        }
    }

    /** One short grey explanation line. */
    private void hint(LinearLayout page, String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(11);
        t.setTextColor(0xFF9A9A9A);
        t.setPadding(dp(128), 0, 0, dp(6));
        page.addView(t);
    }

    private void subhead(LinearLayout page, String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(15);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(Color.WHITE);
        t.setPadding(0, dp(14), 0, dp(4));
        page.addView(t);
    }

    private LinearLayout fieldRow(LinearLayout page) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        page.addView(r);
        return r;
    }

    /**
     * Edit-field rows like the segmented rows: the first label in the label column, labels in the
     * same size / colour, the fields and buttons only as wide as needed (not across the panel).
     */
    private void styleFieldRows(LinearLayout page) {
        for (int i = 0; i < page.getChildCount(); i++) {
            if (!(page.getChildAt(i) instanceof LinearLayout)) continue;
            LinearLayout row = (LinearLayout) page.getChildAt(i);
            boolean hasField = false;
            for (int j = 0; j < row.getChildCount(); j++) hasField |= row.getChildAt(j) instanceof EditText;
            if (!hasField) {
                // V0.201: field rows inside a block (Max ISO in the JPEG / RAW block) were not styled
                if (row.getOrientation() == LinearLayout.VERTICAL) styleFieldRows(row);
                continue;
            }
            row.setPadding(0, dp(2), 0, dp(2));
            for (int j = 0; j < row.getChildCount(); j++) {
                android.view.View c = row.getChildAt(j);
                if (c instanceof EditText) {
                    c.setLayoutParams(new LinearLayout.LayoutParams(dp(96), -2));
                } else if (c instanceof Button) {
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
                    lp.setMargins(dp(12), 0, 0, 0);
                    c.setLayoutParams(lp);
                } else if (c instanceof TextView) {
                    TextView l = (TextView) c;
                    l.setTextSize(13);
                    l.setTextColor(0xFFD0D0D0);
                    if (j == 0) {
                        l.setLayoutParams(new LinearLayout.LayoutParams(dp(128), -2));
                    } else {
                        l.setPadding(dp(16), 0, dp(6), 0);
                    }
                }
            }
            splitFieldGroups(row);
        }
    }

    // V0.201 (#61, user 2026-12-09: "frames" of the time-lapse not visible in portrait): a row with several
    // fields (Interval s + frames, WB K + tint, LED test) is split into groups (label + field [+ button]),
    // side by side in landscape, one under the other in portrait. Switched in arrange() - no rebuild on rotation.
    private final java.util.List<LinearLayout> multiFieldRows = new java.util.ArrayList<>();

    private void splitFieldGroups(LinearLayout row) {
        java.util.List<java.util.List<android.view.View>> groups = new java.util.ArrayList<>();
        for (int j = 0; j < row.getChildCount(); j++) {
            android.view.View c = row.getChildAt(j);
            boolean label = c instanceof TextView && !(c instanceof EditText) && !(c instanceof Button);
            boolean startsGroup = groups.isEmpty()
                    || (label && j + 1 < row.getChildCount() && row.getChildAt(j + 1) instanceof EditText);
            if (startsGroup) groups.add(new java.util.ArrayList<>());
            groups.get(groups.size() - 1).add(c);
        }
        if (groups.size() < 2) return;
        row.removeAllViews();
        for (java.util.List<android.view.View> g : groups) {
            LinearLayout gl = new LinearLayout(this);
            gl.setGravity(Gravity.CENTER_VERTICAL);
            for (android.view.View v : g) gl.addView(v, v.getLayoutParams());
            row.addView(gl, new LinearLayout.LayoutParams(-2, -2));
        }
        multiFieldRows.add(row);
        layoutFieldGroups(row, portrait);
    }

    private void layoutFieldGroups(LinearLayout row, boolean p) {
        row.setOrientation(p ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        row.setGravity(p ? Gravity.START : Gravity.CENTER_VERTICAL);
        for (int i = 1; i < row.getChildCount(); i++) {       // the first group keeps its label column
            LinearLayout gl = (LinearLayout) row.getChildAt(i);
            android.view.View l = gl.getChildAt(0);
            if (!(l instanceof TextView) || l instanceof EditText || l instanceof Button) {
                continue;                                     // a group of buttons only
            }
            if (p) {                                          // portrait: label in the label column
                l.setPadding(0, 0, 0, 0);
                l.setLayoutParams(new LinearLayout.LayoutParams(dp(128), -2));
            } else {                                          // landscape: right after the previous field
                l.setPadding(dp(16), 0, dp(6), 0);
                l.setLayoutParams(new LinearLayout.LayoutParams(-2, -2));
            }
            ((TextView) l).setText(((TextView) l).getText().toString().trim());
        }
    }

    /** The master's settings panel: tabs PHOTO / VIDEO / WB · TONE · FOCUS / SYSTEM. */
    private void buildMasterSettings(LinearLayout root) {
        // tab bar in the top row, left of the close button
        LinearLayout top = (LinearLayout) root.getChildAt(0);
        top.setGravity(Gravity.CENTER_VERTICAL);
        android.widget.HorizontalScrollView ths = new android.widget.HorizontalScrollView(this);
        ths.setHorizontalScrollBarEnabled(false);
        LinearLayout tabBar = new LinearLayout(this);
        ths.addView(tabBar);
        top.addView(ths, 0, new LinearLayout.LayoutParams(0, -2, 1f));
        for (int i = 0; i < TABS.length; i++) {
            TextView t = new TextView(this);
            t.setText(TABS[i]);
            t.setTextSize(12);
            t.setTypeface(Typeface.DEFAULT_BOLD);
            t.setSingleLine();
            t.setPadding(dp(8), dp(7), dp(8), dp(7));
            final int k = i;
            t.setOnClickListener(v -> selectTab(k));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.setMargins(0, 0, dp(4), 0);
            tabBar.addView(t, lp);
            tabHeads[i] = t;
            LinearLayout p = new LinearLayout(this);
            p.setOrientation(LinearLayout.VERTICAL);
            p.setPadding(0, dp(8), 0, 0);
            root.addView(p);
            tabPages[i] = p;
        }
        LinearLayout photo = tabPages[0], video = tabPages[1], look = tabPages[2], sys = tabPages[3];

        // ---------------- PHOTO
        List<Lenses.Lens> ul = Lenses.usable(lenses);
        String[] lensNames = new String[ul.size()];
        for (int i = 0; i < ul.size(); i++) lensNames[i] = ul.get(i).label();
        LinearLayout lensRow = seg(photo, "Lens", lensNames, () -> {
            for (int i = 0; i < ul.size(); i++) if (ul.get(i).kind == master.lens) return i;
            return 0;
        }, k -> setMasterLens(ul.get(k).kind));
        // V0.110: the Front button follows SYSTEM "Front lens" (hidden / offered) at every refresh
        for (int i = 0; i < ul.size(); i++) {
            if (ul.get(i).kind != Lenses.FRONT || ul.size() < 2) continue;
            android.view.View fb = ((android.view.ViewGroup) ((android.view.ViewGroup) lensRow.getChildAt(1))
                    .getChildAt(0)).getChildAt(i);
            segRefresh.add(() -> fb.setVisibility(master.frontOff ? android.view.View.GONE : android.view.View.VISIBLE));
        }
        StringBuilder lensHint = new StringBuilder("Photo and video, copied to all cameras (a camera phone can then "
                + "choose another lens with its lens chip). Main at every start.");
        for (Lenses.Lens l : lenses) if (!l.ok) lensHint.append(" ").append(l.label()).append(": not usable (")
                .append(l.reason).append(").");
        hint(photo, lensHint.toString());
        seg(photo, "Aspect", PhotoCapture.ASPECTS, () -> master.photoAspect, this::setAspect);
        bigSeg(seg(photo, "Format", FORMAT_TILES, this::formatTile, this::setFormatTile));   // dev09: larger (user)
        selfTimerEdit = field(fieldRow(photo), "Self-timer s", "0");       // dev11
        hint(photo, "0 = off. Else the shutter starts a countdown (all phones show it; beeps at 3, 2, 1), then the "
                + "photo; press again to cancel. Time-lapse: only before the first shot.");
        // V0.203 dev08 (user 2026-12-11): three formats (JPEG / HDR+ / Astro) + "Save DNG" for all of them
        seg(photo, "Save DNG", new String[]{"off", "on"}, () -> saveDng ? 1 : 0, k -> setSaveDng(k == 1));
        hint(photo, "A JPEG is always saved. On: JPEG + the camera's raw DNG (one frame); HDR+ / Astro + the merged "
                + "compressed 16-bit DNG (~10-15 MB) for editing later.");
        // JPEG (one frame): its own limits, a lower ISO than HDR+ (one frame cannot average the noise away)
        singleRow = new LinearLayout(this);
        singleRow.setOrientation(LinearLayout.VERTICAL);
        photo.addView(singleRow);
        seg(singleRow, "Slowest shutter", SINGLE_SLOW_NAMES, () -> singleSlowest, k -> {
            singleSlowest = k;
            master.lookChanged("JPEG: slowest shutter " + SINGLE_SLOW_NAMES[k] + " - press AE");
            savePhotoPrefs();
        });
        singleIsoEdit = field(fieldRow(singleRow), "Max ISO", "400");
        hint(singleRow, "JPEG AE: shutter first (ISO 50) up to the slowest shutter, then the ISO up to Max ISO. Slower "
                + "than 1/31 s: all phones switch to longer frames (tripod; a few seconds to synchronise). Less light: "
                + "the photo gets darker (−x EV on the exposure chip) - HDR+ takes several frames with less noise.");
        // HDR+ (#63): equal frames of the stream around the press, as many as the scene needs
        plusRow = new LinearLayout(this);
        plusRow.setOrientation(LinearLayout.VERTICAL);
        photo.addView(plusRow);
        // V0.203 dev07: exposure program (Indoor / Night limits)
        seg(plusRow, "Indoor shutter", PLUS_IN_NAMES, () -> plusInIdx, k -> {
            plusInIdx = k;
            master.lookChanged("HDR+ indoor shutter " + PLUS_IN_NAMES[k] + " - press AE");
            savePhotoPrefs();
        });
        plusInIsoEdit = field(fieldRow(plusRow), "Indoor ISO", "400");
        seg(plusRow, "Night shutter", PLUS_NIGHT_NAMES, () -> plusNightIdx, k -> {
            plusNightIdx = k;
            master.lookChanged("HDR+ night shutter " + PLUS_NIGHT_NAMES[k] + " - press AE");
            savePhotoPrefs();
        });
        plusNightIsoEdit = field(fieldRow(plusRow), "Night ISO", "800");
        hint(plusRow, "HDR+ AE: shutter first (ISO 50) up to the Indoor shutter, then the ISO up to the Indoor ISO; in "
                + "less light shutter and ISO rise together up to the Night limits. Slower than 1/31 s: all phones "
                + "switch to longer frames (preview slower, a few seconds to synchronise). Night 1/31 s = never.");
        plusMaxEdit = field(fieldRow(plusRow), "Max frames", String.valueOf(PLUS_MAX));
        hint(plusRow, "HDR+: " + PLUS_MIN + " to Max frames (at most " + PLUS_MAX + ", at most 3 s of light) of the same "
                + "exposure, taken around the press and merged; more frames in darker scenes.");
        // V0.211: the test setting 'Long ratio' (V0.208 dev02) removed - always Max
        // Astro (tripod): its settings here (V0.203 dev08: the HDR & ASTRO tab is gone)
        astroRow = new LinearLayout(this);
        astroRow.setOrientation(LinearLayout.VERTICAL);
        photo.addView(astroRow);
        seg(astroRow, "Duration", new String[]{"1 min", "2 min"}, () -> astroSeconds >= 120 ? 1 : 0, k -> {
            astroSeconds = k == 1 ? 120 : 60;
            master.lookChanged("astro series: " + astroSeconds / 60 + " min of long frames (tripod)");
            savePhotoPrefs();
        });
        seg(astroRow, "Light frame steps", ASTRO_STEP_NAMES, () -> astroStepIdx, k -> {
            astroStepIdx = k;
            master.lookChanged("astro light frames: steps of at most " + ASTRO_STEP_NAMES[k] + " (press AE)");
            savePhotoPrefs();
        });
        hint(astroRow, "Frames between the short one and the 16 s frames, for lamps. 1.5 EV: more frames, smoother glows.");
        seg(astroRow, "Astro WB", ASTRO_WB, () -> astroWb, k -> {
            astroWb = k;
            if (astroPresetWb()) applyAstroWb();
            else master.lookChanged("astro WB: " + ASTRO_WB[astroWb]);
            savePhotoPrefs();
        });
        seg(astroRow, "Light colour", MergeCore.LIGHT_NAMES, () -> master.lightColour, k -> {
            master.lightColour = k;
            MergeCore.lightColour = k;
            master.lookChanged("astro light colour: " + MergeCore.LIGHT_NAMES[k]);
            savePhotoPrefs();
        });
        hint(astroRow, "Overexposed lights and car trails: White = white cores, Soft / Full = the colour of their glow.");
        seg(astroRow, "Brightness", new String[]{"natural", "bright"},
                () -> master.brightness == MergeCore.BRIGHT_BRIGHT ? 1 : 0, k -> {
            master.brightness = k == 1 ? MergeCore.BRIGHT_BRIGHT : MergeCore.BRIGHT_NATURAL;
            master.lookChanged("astro brightness: " + (k == 1 ? "bright" : "natural"));
            savePhotoPrefs();
        });
        int[] jq = PhotoCapture.JPEG_QUALITIES;
        String[] jqs = new String[jq.length];
        for (int i = 0; i < jq.length; i++) jqs[i] = String.valueOf(jq[i]);
        seg(photo, "JPEG quality", jqs, () -> {
            for (int i = 0; i < jq.length; i++) if (jq[i] == master.jpegQuality) return i;
            return -1;
        }, k -> {
            master.jpegQuality = jq[k];
            master.lookChanged("JPEG quality " + jq[k] + (jq[k] == 100 ? " (about 2x larger files)" : ""));
            savePhotoPrefs();
        });
        seg(photo, "Sharpening", MergeCore.SHARP_NAMES, () -> master.sharpLevel, k -> {
            master.sharpLevel = k;
            MergeCore.sharpLevel = k;
            master.lookChanged("Sharpening " + MergeCore.SHARP_NAMES[k]
                    + (k == 0 ? " (also the camera's own sharpening off)" : "") + " - astro: adaptive (no rings around lights)");
            savePhotoPrefs();
        });
        hint(photo, "Astro: adaptive, no dark rings around stars and lights. Off also switches off the camera's own sharpening.");
        seg(photo, "Local contrast", MergeCore.CLARITY_NAMES, () -> master.clarityLevel, k -> {
            master.clarityLevel = k;
            MergeCore.clarityLevel = k;
            master.lookChanged("Local contrast " + MergeCore.CLARITY_NAMES[k] + " - HDR+ / app processing, not in astro");
            savePhotoPrefs();
        });
        hint(photo, "Crisper text and texture (like Google), edge-aware: no halos. HDR+ only, never in astro.");
        aeClipEdit = field(fieldRow(photo), "AE: max clipped %", "0.1");
        hint(photo, "0.1 = almost nothing clips (a bare bulb makes the rest darker), 1 = small lights may clip.");
        buildTimelapseUi(photo);

        // V0.203 dev08: the HDR (bracketing) settings are gone with the HDR format; its Max ISO stays as a hidden
        // field (Astro's AE limit, as before)
        LinearLayout hdrHidden = new LinearLayout(this);
        hdrHidden.setVisibility(android.view.View.GONE);
        photo.addView(hdrHidden);
        longIsoEdit = field(fieldRow(hdrHidden), "Max ISO", "800");

        // ---------------- VIDEO
        LinearLayout hidden = new LinearLayout(this);        // exposure / ISO: the main-screen sliders
        hidden.setVisibility(android.view.View.GONE);
        video.addView(hidden);
        expEdit = field(hidden, "exp ms", "10");
        isoEdit = field(hidden, "ISO", "400");
        videoEdit = field(hidden, "video p", "2160");
        seg(video, "Resolution", new String[]{"1080p", "4K"}, () -> parse(videoEdit, 1080) >= 2000 ? 1 : 0, k -> {
            videoEdit.setText(k == 1 ? "2160" : "1080");
            if (master.running) sendState(true, master.align);
        });
        fpsEdit = field(fieldRow(video), "fps", "29.8");
        hint(video, "4K and photo mode: at most 29.9 fps.");
        selfTimerEditV = field(fieldRow(video), "Self-timer s", "0");      // dev12: same value as in PHOTO
        hint(video, "0 = off. Else the shutter starts the recording after a countdown (all phones show it; beeps at "
                + "3, 2, 1); stopping is immediate. The same setting as in PHOTO.");
        if (selfTimerEdit != null) {
            selfTimerEditV.setText(selfTimerEdit.getText().toString());
            linkSelfTimer(selfTimerEdit, selfTimerEditV);
            linkSelfTimer(selfTimerEditV, selfTimerEdit);
        }
        bitrateEdit = field(fieldRow(video), String.format(Locale.US, "video Mbit/s (0 = auto, max %d)",
                maxBr() / 1_000_000), "0");
        seg(video, "Bitrate mode", new String[]{"VBR", "CBR"}, () -> master.cbr ? 1 : 0, k -> {
            master.cbr = k == 1;
            master.lookChanged("video bitrate mode " + (master.cbr ? "CBR (constant)" : "VBR (variable)"));
            savePhotoPrefs();
        });
        hint(video, "VBR: an average target - the encoder uses less in easy scenes and may use more in noisy "
                + "ones (Beam Pro at 100: 52 Mbit/s sunny, 124 Mbit/s dim indoors). CBR: the bitrate is held (most "
                + "detail in busy scenes). A phone without CBR uses VBR (noted in the video's frame list).");
        seg(video, "Fill lost frames", new String[]{"off", "on"}, () -> master.fillLost ? 1 : 0, k -> {
            master.fillLost = k == 1;
            master.lookChanged("fill lost video frames " + (master.fillLost ? "on" : "off"));
            savePhotoPrefs();
        });
        hint(video, "On: if the camera loses a frame, the previous one is repeated - both eyes always have the same "
                + "number of frames; but a real frame that comes late (> 50 ms) is then discarded and replaced by the "
                + "copy. Off: every camera frame as it is; a lost frame leaves a gap (a note says where).");
        seg(video, "Preview", PREVIEW_NAMES, () -> previewIdx(master.previewW), k -> {
            master.previewW = PREVIEW_W[k];
            master.lookChanged("preview up to " + PREVIEW_NAMES[k] + " pixels wide");
            savePhotoPrefs();
        });
        hint(video, "Size of the live picture on the screens in VIDEO mode (the recorded video is not changed; photos "
                + "always use the full preview). Smaller = less load on the camera: fewer lost frames at 4K on some "
                + "phones (Xreal Beam Pro)."); 
        seg(video, "Codec", new String[]{"H.264", "HEVC"}, () -> master.hevc ? 1 : 0, k -> {
            master.hevc = k == 1;
            updateBitrateLabel();
            double mb = parse(bitrateEdit, 0);
            master.videoBitrate = mb <= 0 ? 0 : (int) Math.min(maxBr(), mb * 1e6);
            master.lookChanged("video codec " + (master.hevc ? "HEVC (H.265)" : "H.264"));
        });
        seg(video, "Conform to 30 fps", new String[]{"on", "off (real timing)"}, () -> master.conformFps > 0 ? 0 : 1, k -> {
            master.conformFps = k == 0 ? 30 : 0;
            master.lookChanged(master.conformFps > 0 ? "video conformed to 30 fps" : "video in real timing");
        });
        soundRow(video);                       // dev05: this phone's own value

        // ---------------- WB · TONE · FOCUS
        seg(look, "White balance", WB_NAMES, () -> wbChoice, k -> {
            wbChoice = k;
            applyWbChoice();
        });
        LinearLayout wbRow = fieldRow(look);
        lockWbButton = button(wbRow, "Lock WB");
        lockWbButton.setOnClickListener(v -> {
            if (WB_NAMES[wbChoice].equals("K")) applyKelvin();
            else lockWb();
        });
        Button calButton = button(wbRow, "Calibrate WB");
        calButton.setOnClickListener(v -> calibrateWb());
        kelvinRow = fieldRow(look);
        kelvinEdit = field(kelvinRow, "WB K", "5000");
        tintEdit = field(kelvinRow, " tint", "0");
        awbText = new TextView(this);
        awbText.setTextSize(12);
        look.addView(awbText);
        hint(look, "auto shared: measured on all phones at AE, the same on all. Lock WB: keep the current values.");
        seg(look, "Tone", SyncCamera.TONES, () -> master.tone, k -> {
            master.tone = k;
            master.lookChanged("tone curve " + SyncCamera.TONES[k]
                    + (k > 0 ? " (highlight roll-off; press AE again)" : " (camera default)"));
        });
        seg(look, "Focus", new String[]{"auto", "manual"}, () -> master.focusManual ? 1 : 0, k -> {
            master.focusManual = k == 1;
            if (master.focusManual) master.focusDiopters = metresToDiopters(parse(distEdit, 1.5));
            master.lookChanged(master.focusManual ? String.format(Locale.US, "focus manual %s",
                    focusText(master.focusDiopters)) : "focus auto");
        });
        distEdit = field(fieldRow(look), "Manual focus m", "1.5");

        // ---------------- SYSTEM
        // (item 13, 2026-11-17: no "Cameras" row - the cameras start by themselves, typed values apply
        // when editing ends, standby has its button on the main screen, alignment is in the tests)
        standbyEdit = field(fieldRow(sys), "Standby after s (min 10)", "120");
        hint(sys, "Or now: the STANDBY button left of the image. A tap wakes the cameras.");
        seg(sys, "Photo JPEG", new String[]{"camera", "app (from YUV)"}, () -> master.appJpeg ? 1 : 0, k -> {
            master.appJpeg = k == 1;
            savePhotoPrefs();
            master.lookChanged(master.appJpeg ? "photo JPEG made in the app from full-res YUV (restarts photo mode)"
                    : "photo JPEG from the camera");
        });
        hint(sys, "app: only for phones whose camera JPEG stalls the frame stream (e.g. Pixel 4).");
        seg(sys, "Burst single DNGs", new String[]{"off", "save (~300 MB)"}, () -> master.keepBurstFrames ? 1 : 0, k -> {
            master.keepBurstFrames = k == 1;
            master.lookChanged(master.keepBurstFrames ? "HDR+ also saves its single frames as DNGs (~40 MB each)"
                    : "HDR burst saves only the merged photo");
            savePhotoPrefs();
        });
        seg(sys, "DNG compression", new String[]{"off", "lossless"}, () -> master.dngCompress ? 1 : 0, k -> {
            master.dngCompress = k == 1;                  // V0.209 dev01 (#69)
            DngCompress.enabled = master.dngCompress;
            master.lookChanged(master.dngCompress ? "DNGs lossless compressed (same pixels, ~40 % of the size)"
                    : "DNGs uncompressed");
            savePhotoPrefs();
        });
        hint(sys, "lossless: identical raw data, about 40 % of the size (single frames ~17 %).");
        seg(sys, "GPU merge", MergeCore.GPU_NAMES, () -> master.gpuMode, k -> {
            master.gpuMode = k;
            MergeCore.gpuMode = k;
            master.lookChanged("GPU merge " + MergeCore.GPU_NAMES[k] + (k == 2 ? " (GPU + CPU, difference in the info file)" : ""));
            savePhotoPrefs();
        });
        hint(sys, "HDR+ / Astro merge and development on the graphics chip (much faster). "
                + "Check: both, the CPU result is used, the difference goes to the info file (slower).");
        seg(sys, "Anti-flicker", FLICKER_NAMES, () -> flicker, k -> {
            flicker = k;
            savePhotoPrefs();
            // the current exposure at once on a whole step (the next AE keeps to the steps)
            double[] fr = flickerRound(master.exposureNs / 1e6, master.iso, aeMaxExposureMs(), 50,
                    Math.max(master.iso, aeIsoCap()));
            if (expEdit != null && isoEdit != null) {
                expEdit.setText(String.format(Locale.US, "%.3f", fr[0]));
                isoEdit.setText(String.valueOf(Math.round(fr[1])));
            }
            if (master.effFormat() == 3) master.hdrPlan = computeHdrPlan();
            master.lookChanged("anti-flicker " + FLICKER_NAMES[k]);
            sendState(true, master.align);
        });
        hint(sys, "Lamps on 50 Hz / 60 Hz mains flicker; short exposures then show stripes. Photo and video "
                + "exposures of 10 ms (60 Hz: 8.3 ms) or longer become whole steps (10, 20, 30 ms ...); the ISO "
                + "keeps the brightness. Shorter exposures and astro stay as they are.");
        // V0.203 dev05 (user 2026-12-10): stereo HDR / HDR+ - the CONTROL's rendering for all phones, incl. the
        // black point and the shadow lift level; off = every phone develops alone (different phone models)
        seg(sys, "Same brightness on all phones", new String[]{"on", "off"}, () -> sameBrightness ? 0 : 1, k -> {
            sameBrightness = k == 0;
            master.lookChanged("same brightness on all phones: " + (sameBrightness ? "on" : "off"));
            savePhotoPrefs();
        });
        hint(sys, "Stereo HDR / HDR+: the CONTROL phone's rendering (white balance, brightness, shadow lift, black "
                + "point) is used by all phones, so the same objects get the same brightness in both images. Off: "
                + "every phone develops its own image (e.g. different phone models).");
        // V0.203 dev09 (user 2026-12-11): experimental, default off - so far only the Pixel 8 Pro needed it
        seg(sys, "JPEG AE learning (experimental)", new String[]{"off", "on"}, () -> jpegLearnOn ? 1 : 0, k -> {
            jpegLearnOn = k == 1;
            master.lookChanged("JPEG AE learning (experimental): " + (jpegLearnOn ? "on - press AE" : "off"));
            savePhotoPrefs();
            if (master.running) sendState(true, master.align);
        });
        hint(sys, "For phones whose JPEGs come out darker (or brighter) than the preview showed (e.g. Pixel 8 Pro "
                + "main lens). On: every phone compares its JPEGs with the AE target and learns a correction per lens; "
                + "the next JPEG AEs use the smallest one of all phones. Off: no learning, no correction.");
        // dev07 (user 2026-12-13): the OIS factor of the handheld long frames, set per phone model
        oisEdit = field(fieldRow(sys), "OIS factor (HDR+ handheld)", fmtDiv(OIS_GAIN));
        hint(sys, "HDR+ handheld long frames (Pixel 7a): how much the lens stabilisation reduces hand shake. Longest "
                + "long frame = 2 px blur x this factor / (measured shake in °/s x pixels per °), at most the Night "
                + "shutter. Higher = longer frames, more light, more risk of blur. Pixel 7a: 30 (test value).");
        longCalSection(sys);                 // V0.208 dev12
        subhead(sys, "Sync");   // V0.109: own heading (was under "Sync test (LED)")
        seg(sys, "Frame alignment", new String[]{"On", "Off (tests only)"}, () -> master.align ? 0 : 1,
                k -> sendState(master.running, k == 0));
        // V0.108: P + rate is the controller; the classic one of V0.107 stays as an option (user 2026-11-29)
        seg(sys, "Sync controller", new String[]{"P + rate", "Classic (V0.107)"}, () -> master.syncCtrl == 0 ? 1 : 0,
                k -> {
                    master.syncCtrl = k == 1 ? 0 : 2;
                    master.lookChanged("sync controller " + (k == 1 ? "classic" : "P + rate"));
                    savePhotoPrefs();
                });
        hint(sys, "P + rate (default): steady frame alignment, also between different phone models. Classic: the "
                + "controller of V0.107 (filter and overshoot steps).");
        tsOffsetRow(sys);                    // V0.109 (#48)
        // V0.206 dev01: leveller (all phones) + this phone's offsets
        subhead(sys, "Leveller");
        seg(sys, "Leveller", new String[]{"On", "Off"}, () -> master.leveller ? 0 : 1, k -> {
            master.leveller = k == 0;
            master.lookChanged("leveller " + (master.leveller ? "on" : "off"));
            savePhotoPrefs();
        });
        hint(sys, "A line on every phone's preview that stays on the real horizon (green within 0.5°), the level "
                + "and the pitch (↕) in degrees. The CONTROL also shows the left - right differences at the bottom "
                + "(yellow above 0.5°).");
        // dev05 (user 2026-12-13): the lines on / off for ALL phones (the CONTROL's preview copied to the cameras)
        seg(sys, "Moving line", new String[]{"On", "Off"}, () -> master.levelLine ? 0 : 1, k -> {
            master.levelLine = k == 0;
            master.lookChanged("leveller moving line " + (master.levelLine ? "on" : "off"));
            savePhotoPrefs();
        });
        seg(sys, "Dashed line", new String[]{"On", "Off"}, () -> master.levelDashed ? 0 : 1, k -> {
            master.levelDashed = k == 0;
            master.lookChanged("leveller dashed line " + (master.levelDashed ? "on" : "off"));
            savePhotoPrefs();
        });
        hint(sys, "Every phone shows what is chosen here. The level and pitch numbers always show while the leveller "
                + "is on; calibration always shows the dashed line and hides the moving one.");
        levelOffsetRow(sys);
        // V0.110 dev01 (a user's request 2026-12-05): skip the selfie camera when cycling the lenses
        subhead(sys, "Lens");
        seg(sys, "Front lens", new String[]{"offered", "hidden"}, () -> master.frontOff ? 1 : 0, k -> {
            master.frontOff = k == 1;
            savePhotoPrefs();
            if (master.frontOff && master.lens == Lenses.FRONT) setMasterLens(Lenses.MAIN);
            master.lookChanged("front lens " + (master.frontOff ? "hidden: the lens chips skip it" : "offered"));
        });
        hint(sys, "hidden: the lens chips of all phones and the Lens row (PHOTO) skip the front (selfie) camera, so "
                + "the back lenses are quicker to choose.");
        subhead(sys, "Shutter");             // V0.109 dev04 (#51)
        seg(sys, "Hardware keys as shutter", new String[]{"Off", "On"}, () -> hwKeys ? 1 : 0, k -> {
            hwKeys = k == 1;
            master.log.add("hardware keys as shutter: " + (hwKeys ? "on" : "off"));
            savePhotoPrefs();
        });
        hint(sys, "Volume up / down, camera key, headset or media button, Enter, Space act as the shutter of this "
                + "CONTROL phone: Bluetooth selfie remotes, USB keyboards, foot pedals. The photo time is still "
                + "chosen here and sent to all phones. Volume keys do not change the volume while it is on. Works "
                + "while this app is on screen. Every key is listed in the log (Info).");
        subhead(sys, "Remote trigger (experiment)");
        if (RemoteTrigger.available(this)) {
            LinearLayout rr = fieldRow(sys);
            remoteBtn = button(rr, "Start remote trigger (Google Camera)");
            remoteBtn.setOnClickListener(v -> {
                if (master.remoteMode == 1) stopRemote();
                else startRemote();
            });
            hint(sys, "Our cameras off, the clock sync keeps running; a floating 3D button over Google Camera presses "
                    + "its shutter on all phones at the same moment. Needs: display over other apps (CONTROL phone), "
                    + App.NAME + " enabled in Settings > Accessibility (all phones; first App info > Allow restricted settings).");
        } else {
            hint(sys, "Not available in this version of the app (built without the accessibility service and "
                    + "\"display over other apps\"). Everything else works as usual.");
        }
        subhead(sys, "LED test");
        LinearLayout ledRow = fieldRow(sys);
        asymEdit = field(ledRow, "Wi-Fi asym us", "");
        asymEdit.setHint("auto");              // empty: every camera its own model's value
        capEdit = field(ledRow, " LED s", "90");
        captureButton = button(ledRow, "LED capture");
        captureButton.setOnClickListener(v -> {
            if (!master.running) {
                master.log.add("LED capture: start the cameras first");
                return;
            }
            master.asymNs = parseAuto(asymEdit, 1e3);
            master.startCapture((int) Math.max(5, Math.min(600, parse(capEdit, 90))));
        });
        hint(sys, "Needs VIDEO or PHOTO JPEG with Save DNG off: DNG, HDR+ and Astro leave no room for the small LED image. Some cameras "
                + "refuse it in every mode (Xreal Beam Pro): a red note says so. Progress per phone in Info (LED test).");
        subhead(sys, "Info");
        sections.put("Info", sys);
        header = mono(13);
        header.setTextColor(Color.WHITE);
        sys.addView(header);
        table = mono(12);
        table.setTextColor(0xFFD0D0D0);
        table.setPadding(0, dp(6), 0, dp(6));
        sys.addView(table);
        graph = new GraphView(this);
        graph.setTitle("Clock sync residual, last 60 s (us)");
        sys.addView(graph, new LinearLayout.LayoutParams(-1, dp(150)));
        logView = mono(11);
        logView.setTextColor(0xFFB0B0B0);
        sys.addView(logView);
        resetBlock(sys, true);               // V0.110 dev04
        aboutBlock(sys);                     // V0.109 (#49)
        for (LinearLayout pg : tabPages) styleFieldRows(pg);
        selectTab(TAB_PHOTO);
    }

    // ------------------------------------------------------------------ quick sliders, AE, thumbnail

    private static final java.util.Set<String> SLIDERS =
            new java.util.HashSet<>(java.util.Arrays.asList("exposure", "iso", "wb", "focus"));
    private android.widget.ImageView thumb;
    private boolean aeRunning;
    private boolean ledPending;                      // LED test requested, analysis stream not yet there

    // STANDBY (power, measured 2026-11-17: the running camera pipeline costs ~2.5 W per phone):
    // after STANDBY_MS without a touch on the master all cameras stop (not while recording, AE,
    // a burst / astro series, the LED test); a tap on the master wakes them (that tap only wakes)
    // user setting "Standby after s" (Advanced): default 30 s, at least 10 s
    static final double STANDBY_DEFAULT_S = 120, STANDBY_MIN_S = 10;   // 120 s since V0.103 (user)
    private EditText standbyEdit;

    private long standbyMs() {
        double s = standbyEdit == null ? STANDBY_DEFAULT_S : parse(standbyEdit, STANDBY_DEFAULT_S);
        return Math.round(Math.max(STANDBY_MIN_S, s) * 1000);
    }
    private long lastTouchMs = SystemClock.elapsedRealtime();
    private boolean standby;
    private boolean standbyAlign;                    // Align state before standby (stop clears it)
    private TextView standbyView;

    @Override
    public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
        lastTouchMs = SystemClock.elapsedRealtime();
        if (standby && master != null) {
            if (ev.getActionMasked() == android.view.MotionEvent.ACTION_UP) wakeFromStandby();
            return true;                             // the waking tap does nothing else
        }
        return super.dispatchTouchEvent(ev);
    }

    /** Standby overlay over the preview (master: tap to wake; camera: wake on the master). */
    private void showStandbyOverlay(boolean on, String text) {
        if (previewArea == null) return;
        if (on && standbyView == null) {
            standbyView = new TextView(this);
            standbyView.setTextSize(20);
            standbyView.setTextColor(Color.WHITE);
            standbyView.setGravity(Gravity.CENTER);
            standbyView.setBackgroundColor(0xE0000000);
            previewArea.addView(standbyView, new android.widget.FrameLayout.LayoutParams(-1, -1));
        }
        if (standbyView == null) return;
        if (on) {
            standbyView.setText(text);
            standbyView.setVisibility(android.view.View.VISIBLE);
            standbyView.bringToFront();
        } else {
            standbyView.setVisibility(android.view.View.GONE);
        }
    }

    private void checkStandby() {
        if (master == null || standby || !master.running) return;
        boolean busy = master.record || aeRunning || master.photoBusy() || tlRunning
                || (syncCamera != null && syncCamera.burstBusy()) || ledPending || (led != null && led.isCapturing());
        if (busy) {
            lastTouchMs = Math.max(lastTouchMs, SystemClock.elapsedRealtime() - standbyMs() / 2);
            return;
        }
        if (SystemClock.elapsedRealtime() - lastTouchMs < standbyMs()) return;
        enterStandby();
    }

    /** All cameras off (power); a tap on the master wakes them. Also the STANDBY button. */
    private void enterStandby() {
        if (master == null || standby || !master.running) return;
        standby = true;
        standbyAlign = master.align;                 // a stop clears "Align" (MasterNode): restored on wake
        master.standby = true;                       // the camera phones show a note
        master.log.add("standby: cameras stopped (tap to wake)");
        sendState(false, master.align);
        showStandbyOverlay(true, "Standby\n(cameras off to save battery)\n\ntap to wake");
    }

    private void wakeFromStandby() {
        standby = false;
        startAeDone = false;                          // the light may have changed: AE once more (like at start)
        streamSinceMs = 0;
        lastTouchMs = SystemClock.elapsedRealtime();
        showStandbyOverlay(false, null);
        master.log.add("wake: cameras starting");
        master.standby = false;
        sendState(true, standbyAlign);
    }

    /** Longest exposure that fits the frame (period minus the readout margin; 29.8 fps: 1/31 s). */
    private double maxExposureMs() {
        return (master.periodNs - SyncCamera.EXPOSURE_MARGIN_NS) / 1e6;
    }

    // JPEG / RAW single photos (V0.102, faces smeared in #134-138 by the automatic Night at ISO 437):
    // the AE limits slowest shutter (longest = the frame time ~1/31 s, 1/60 s, 1/125 s) and Max ISO (800);
    // when the light is short there, a note + "-x EV" on the exposure chip - the user brightens with the
    // brightness / ISO slider (they may go beyond the limits, up to ISO 3200). Night only when the user
    // switches it on (and then only when the light is short) - no automatic Night until item 34.
    // V0.203 dev08 (user 2026-12-11): JPEG has its own exposure program like HDR+ (one level): shutter first
    // up to the slowest shutter (longer than a frame: the stream's frame time follows, as in HDR+), then ISO
    // up to Max ISO (default 400, lower than HDR+: one frame cannot average the noise away)
    static final String[] SINGLE_SLOW_NAMES = {"1/125 s", "1/60 s", "1/31 s", "1/15 s", "1/8 s", "1/4 s"};
    static final double[] SINGLE_SLOW_MS = {8.0, 1000.0 / 60, 1000.0 / 31, 1000.0 / 15, 125, 250};
    static final int SINGLE_ISO_MANUAL = 3200;      // sliders' limit for single photos
    private int singleSlowest = 2;
    private boolean nightOn = false;                 // Night of JPEG / RAW: user's choice, default off
    private EditText singleIsoEdit;
    private boolean aeShort;                         // the last AE reached the limits with too little light

    /** A single JPEG / RAW photo (not HDR / Astro, not Night). */
    private boolean singleFrame() {
        return master != null && master.photoMode && master.photoFormat < 3 && master.nightOut < 0;
    }

    /** The shutter limit of single photos (ms). */
    private double singleMaxExposureMs() {
        return Math.min(maxExposureMs(), SINGLE_SLOW_MS[singleSlowest]);
    }

    private int singleIsoMax() {
        return (int) Math.max(50, Math.min(SINGLE_ISO_MANUAL, parse(singleIsoEdit, 400)));
    }

    /** V0.203 dev08: a JPEG photo (one frame; with or without DNG). */
    private boolean jpegActive() {
        return master != null && master.photoMode && master.photoFormat < 3;
    }

    /** V0.203 dev08: an exposure program sets exposure, ISO and the frame time at the end of AE (JPEG, HDR+). */
    private boolean programActive() {
        return plusActive() || jpegActive();
    }

    /** {exposure ms, ISO} of the active program for a light need (exposure ms x ISO). */
    private double[] program(double ei) {
        if (plusActive() || astroSelected()) return plusProgram(ei);     // V0.205 dev01: Astro preview = HDR+ program
        double s1 = SINGLE_SLOW_MS[singleSlowest];
        if (ei <= s1 * 50) return new double[]{Math.max(0.125, ei / 50), 50};
        return new double[]{s1, ei / s1};
    }

    /** The active program's highest ISO (JPEG Max ISO / HDR+ Night ISO). */
    private double programIsoMax() {
        return plusActive() || astroSelected() ? plusNightIso() : singleIsoMax();
    }

    /** Longest exposure the AE uses: the shutter limit for single photos, else the frame time
     *  (with anti-flicker: down to a whole flicker step, e.g. 32.3 -> 30 ms). */
    private double aeMaxExposureMs() {
        // HDR+ (V0.203 dev04): its frames ARE the stream frames; dev07: the exposure program decides (Indoor /
        // Night limits), the AE measures within the current frame time, the frame time changes at its end
        if (programActive()) return flickerFloor(maxExposureMs());
        return flickerFloor(singleFrame() ? singleMaxExposureMs() : maxExposureMs());
    }

    /** HDR+ photo format (the stream exposure is the frames' exposure). */
    private boolean plusActive() {
        return master != null && master.photoMode && master.effFormat() == 3
                && master.effHdrMode() == PhotoBurst.MODE_PLUS;
    }

    // ANTI-FLICKER (item 32, V0.105): lamps on 50 / 60 Hz mains flicker at 100 / 120 Hz; our manual
    // exposure switches the camera's own antibanding off. Exposures of at least one flicker step
    // (10 / 8.33 ms) become whole steps (rows of the rolling shutter then catch whole cycles: no
    // stripes), the ISO keeps the brightness. Shorter exposures (daylight, highlight frames) and astro
    // stay as they are. Only the CONTROL phone rounds: the camera phones get its values.
    static final String[] FLICKER_NAMES = {"Off", "50 Hz", "60 Hz"};
    private int flicker = 0;
    private boolean sameBrightness = true;           // V0.203 dev05: stereo tone sharing (SYSTEM), default on

    private double flickerStepMs() {
        return flicker == 1 ? 10.0 : flicker == 2 ? 1000.0 / 120 : 0;
    }

    /** A limit (ms) down to a whole flicker step (unchanged when off or below one step). */
    private double flickerFloor(double maxMs) {
        double st = flickerStepMs();
        if (st <= 0 || maxMs < st) return maxMs;
        return Math.floor(maxMs / st + 1e-6) * st;
    }

    /** {exposure ms, ISO} with the exposure on the NEAREST flicker step (same light exposure x ISO):
     *  up only when it fits maxMs and the ISO stays >= isoMin, down only when the ISO stays <= isoMax. */
    private double[] flickerRound(double exp, double iso, double maxMs, double isoMin, double isoMax) {
        double st = flickerStepMs();
        if (st <= 0 || exp < st * 0.999) return new double[]{exp, iso};
        double ei = exp * iso;
        double dn = Math.max(st, Math.floor(exp / st + 1e-6) * st), up = dn + st;
        if (Math.abs(exp - dn) < 1e-3) return new double[]{dn, iso};
        boolean upOk = up <= maxMs + 1e-6 && ei / up >= isoMin - 0.5;
        boolean dnOk = ei / dn <= isoMax + 0.5;
        double e = upOk && (!dnOk || up / exp < exp / dn) ? up : dn;
        return new double[]{e, Math.max(isoMin, Math.min(Math.max(isoMax, isoMin), ei / e))};
    }

    /** How much light (EV) a single photo misses at the AE limits (the last AE), 0 = enough. */
    private double singleShortEv() {
        if (aeNeedLight <= 0) return 0;
        double have = SINGLE_SLOW_MS[singleSlowest] * singleIsoMax();
        return Math.max(0, Math.log(aeNeedLight / have) / Math.log(2));
    }

    private double aeNeedLight;                      // dev08: exposure ms x ISO the last AE asked for

    /** "-1.3 EV" while the current exposure is darker than the scene needs (after a short AE). */
    private String shortText() {
        if (!aeShort || !singleFrame() || aeNeedLight <= 0) return "";
        double ev = Math.log(aeNeedLight / (master.exposureNs / 1e6 * master.iso)) / Math.log(2);
        return ev >= 0.1 ? String.format(Locale.US, "  −%.1f EV", ev) : "";
    }

    /** ISO limit of the sliders: single photos up to 3200 (beyond the AE's Max ISO), else the AE limit. */
    private int manualIsoCap() {
        return singleFrame() ? SINGLE_ISO_MANUAL : aeIsoCap();
    }

    /**
     * Small slider popup next to a chip. The value is applied when the slider is released (and by
     * the optional extra button, e.g. "auto").
     */
    /** Manual exposure slider with anti-flicker: from one step up only whole steps (ms). */
    private double flickerSnap(double v) {
        double st = flickerStepMs();
        if (st <= 0 || v < st * 0.95) return v;
        return Math.max(st, Math.min(flickerFloor(maxExposureMs()), Math.round(v / st) * st));
    }

    private void showSlider(String what, android.view.View anchor) {
        final double min, max, start;
        final boolean log;
        final java.util.function.DoubleFunction<String> fmt;
        final java.util.function.DoubleConsumer apply;
        String extra = null;
        Runnable extraAction = null;
        switch (what) {
            case "exposure":
                min = 1000.0 / 8000;
                max = maxExposureMs();
                start = master.exposureNs / 1e6;
                log = true;
                fmt = v -> exposureText(Math.round(flickerSnap(v) * 1e6));
                apply = v -> {
                    expEdit.setText(String.format(Locale.US, "%.3f", flickerSnap(v)));
                    sendState(true, master.align);
                };
                break;
            case "iso":
                min = 50;
                max = manualIsoCap();
                start = master.iso;
                log = true;
                fmt = v -> "ISO " + Math.round(v);
                apply = v -> {
                    isoEdit.setText(String.valueOf(Math.round(v)));
                    sendState(true, master.align);
                };
                break;
            case "wb":
                min = 2000;
                max = 10000;
                start = Math.max(2000, Math.min(10000, parse(kelvinEdit, 5000)));
                log = false;
                fmt = v -> Math.round(v / 50) * 50 + " K";
                apply = v -> {
                    kelvinEdit.setText(String.valueOf(Math.round(v / 50) * 50));
                    wbChoice = java.util.Arrays.asList(WB_NAMES).indexOf("K");
                    applyKelvin();
                };
                extra = "auto";
                extraAction = () -> {
                    wbChoice = 0;
                    applyWbChoice();
                };
                break;
            default:                                               // focus, in diopters (0 = infinity)
                min = 0;
                max = 10;
                start = master.focusManual ? master.focusDiopters : metresToDiopters(parse(distEdit, 1.5));
                log = false;
                fmt = v -> "Focus " + focusText((float) v);
                apply = v -> {
                    master.focusManual = true;
                    master.focusDiopters = (float) v;
                    distEdit.setText(v > 0.001 ? String.format(Locale.US, "%.2f", 1 / v) : "inf");
                    master.lookChanged("focus " + focusText((float) v));
                };
                extra = "auto";
                extraAction = () -> {
                    master.focusManual = false;
                    master.lookChanged("focus auto");
                };
        }
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(10), dp(14), dp(10));
        box.setBackground(rounded(0xF0202020, GREY));
        TextView val = new TextView(this);
        val.setTextColor(Color.WHITE);
        val.setTextSize(18);
        val.setText(fmt.apply(start));
        box.addView(val);
        android.widget.SeekBar sb = new android.widget.SeekBar(this);
        sb.setMax(1000);
        final java.util.function.DoubleUnaryOperator toValue = p -> log ? min * Math.pow(max / min, p / 1000.0)
                : min + (max - min) * p / 1000.0;
        double p0 = log ? Math.log(start / min) / Math.log(max / min) * 1000 : (start - min) / (max - min) * 1000;
        sb.setProgress((int) Math.round(Math.max(0, Math.min(1000, p0))));
        sb.setMinimumHeight(dp(48));                                // tall touch strip, easy to grab
        sb.setPadding(dp(16), dp(14), dp(16), dp(14));
        sb.setScaleY(1.3f);                                         // bigger knob and line
        box.addView(sb, new LinearLayout.LayoutParams(dp(300), dp(48)));
        android.widget.PopupWindow pw = new android.widget.PopupWindow(box, -2, -2, true);
        pw.setOutsideTouchable(true);
        sb.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(android.widget.SeekBar s, int p, boolean user) {
                val.setText(fmt.apply(toValue.applyAsDouble(p)));
            }
            @Override public void onStartTrackingTouch(android.widget.SeekBar s) {
            }
            @Override public void onStopTrackingTouch(android.widget.SeekBar s) {
                apply.accept(toValue.applyAsDouble(s.getProgress()));
            }
        });
        if (extra != null) {
            Button b = new Button(this);
            b.setText(extra);
            b.setAllCaps(false);
            final Runnable ea = extraAction;
            b.setOnClickListener(v -> {
                ea.run();
                pw.dismiss();
            });
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-2, -2);
            blp.topMargin = dp(12);                                 // gap: a finger on the slider misses it
            blp.gravity = Gravity.END;
            box.addView(b, blp);
        }
        box.measure(0, 0);
        int[] loc = new int[2];
        anchor.getLocationOnScreen(loc);
        boolean photo = master.photoMode;
        int x = photo ? loc[0] + anchor.getWidth() + dp(8) : loc[0];
        int y = photo ? loc[1] : loc[1] - box.getMeasuredHeight() - dp(8);
        pw.showAtLocation(rootFrame, Gravity.TOP | Gravity.START, x, Math.max(0, y));
    }

    /**
     * "AE" (highlight priority): measures the master preview (with the tone curve applied) and sets
     * exposure / ISO so that the brightest areas just stay below white: at most ~0.5 % of the
     * pixels clipped (any channel >= 250) and the 99.5 % point near 235; a mean far too dark is
     * lifted only as far as the highlights allow. A few steps, then the values stay fixed (locked)
     * and are used by all cameras. Android's own AE is not used: it changes the frame timing.
     */
    private boolean aeByUser;                        // this AE was started by the user (AE button / panel)

    private void autoExposure() {
        if (previewView == null || !master.running || aeRunning) {
            aeByUser = false;
            return;
        }
        aeRunning = true;
        aeWaitStep = -1;
        aeQuick = false;
        if (aePanel != null) aePanel.dismiss();      // a new AE: the old brightness panel goes
        savePhotoPrefs();                            // keeps the AE clip setting
        aeStartMs = SystemClock.elapsedRealtime();
        master.aeAllow = aeClipFraction();
        master.aeActive = true;                      // the cameras measure their views too
        if (astroPresetWb()) {
            applyAstroWb();                          // astro: the chosen preset on all phones
        } else if (sharedWb() && !tlRunning) {
            // shared white balance: all phones back to their automatic white balance while AE
            // runs; at the end the values are combined and locked on all phones
            master.wbMode = SyncCamera.WB_AUTO;
            master.wbGains = null;
            master.lookChanged("WB auto shared: measuring");
        }
        sendState(true, master.align);
        // the cameras need a moment for their first measurement (and the AWB to settle)
        ui.postDelayed(() -> aeStep(0, 1.0), 700);
    }

    private static final double AE_HI_TARGET = 235, AE_MEAN_MIN = 70;

    /**
     * ISO limit for AE and the ISO slider: in photo mode the user's Max ISO (user 2026-11-18: "no image,
     * even the first one, should exceed the user ISO setting" - AE had put the preview at ISO 1848)
     */
    private int aeIsoCap() {
        if (master == null || !master.photoMode) return 3200;
        if (programActive()) return PLUS_MEASURE_ISO;   // dev07/08: measuring; the program sets the final ISO
        return (int) Math.max(50, Math.min(3200, parse(longIsoEdit, 800)));
    }

    private double aeIsoNeed = 0;                // ISO the scene needs at the longest exposure (last AE)

    /**
     * One AE measurement of THIS phone (its preview + RAW statistics): {wanted exposure factor,
     * clipped fraction, preview mean}, or null without a preview image. Used by the master for
     * itself and by every camera phone for the joint AE (the master combines them).
     */
    // dev18a used the RAW rule alone in quick steps (assuming a lagging preview) - wrong: the preview (tone curve)
    // was really blown where the RAW was not, quick and careful steps pulled apart (AE log 13:07), removed in dev18b
    private double[] aeMeasure(boolean photoMode, int photoFormat, double allow) {
        android.graphics.Bitmap bmp = previewView == null ? null : previewView.getBitmap(240, 135);
        if (bmp == null) return null;
        int w = bmp.getWidth(), h = bmp.getHeight();
        int[] px = new int[w * h];
        bmp.getPixels(px, 0, w, 0, 0, w, h);
        int[] hist = new int[256];
        double sum = 0;
        int clipped = 0;
        for (int c : px) {
            int r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
            int mx = Math.max(r, Math.max(g, b));
            hist[mx]++;
            if (mx >= 250) clipped++;
            sum += 0.299 * r + 0.587 * g + 0.114 * b;
        }
        int n = px.length;
        double clipFrac = clipped / (double) n, mean = sum / n;
        // the user's "AE: max clipped %" (it was ignored below 0.5 %: a fixed floor, user report
        // 2026-11-16). At least 2 preview pixels (240x135: a smaller fraction is just noise).
        double lim = Math.max(allow, 2.0 / n);
        int acc = 0, pHi = 255;
        for (int v = 0; v < 256; v++) {
            acc += hist[v];
            if (acc >= n * (1 - lim)) {
                pHi = v;
                break;
            }
        }
        // correction in linear light (the preview is display-encoded: ~gamma 2.2)
        // JPEG rule (preview): more than the allowed fraction blown -> darker; else the point
        // above which only that fraction lies goes to ~235
        double jpegRatio = clipFrac > lim
                ? (clipFrac > 0.05 ? blownStep(clipFrac) : clipFrac > Math.max(0.02, 10 * lim) ? 0.5 : 0.7)   // blown: darker
                : Math.pow(AE_HI_TARGET / Math.max(8.0, pHi), 2.2);
        double ratio, rule = clipFrac > lim ? 1 : 0;      // dev09: 0 highlight point, 1 blown, 2 dim scene kept
        float[] rs = photoMode && photoFormat == 3 && syncCamera != null ? syncCamera.rawStats : null;
        if (rs != null) {
            // HDR burst: expose for the RAW data (the preview hides sensor clipping): at most the
            // set fraction clipped (Settings > Photo, "AE: max clipped %"); otherwise the point
            // that may clip goes to 90 % of the sensor range. Never brighter than the JPEG rule
            // would expose (the burst must not clip more than an ordinary photo; tested
            // 2026-11-15: raw rule alone 1/107 s vs JPEG 1/125 s, white spot on a shelf). The
            // JPEG rule's "keep a dim scene" does not limit it: only the highlights count.
            float[] rawHist = syncCamera.rawHist;
            double q = rawHist != null ? histPoint(rawHist, 1 - allow) : rs[0];
            double rawRatio = rs[1] > Math.max(allow, 0.00002) ? (rs[1] > 5 * allow + 0.002 ? blownStep(rs[1]) : 0.6)
                    : 0.9 / Math.max(0.02, q);
            ratio = Math.min(rawRatio, jpegRatio);
            clipFrac = rs[1];
        } else {
            ratio = jpegRatio;
            if (clipFrac <= lim
                    && mean * Math.pow(ratio, 1 / 2.2) < AE_MEAN_MIN && ratio < 1) {
                ratio = 1;                                                                // keep a dim scene
                rule = 2;
            }
        }
        return new double[]{ratio, clipFrac, mean, rule};
    }

    /**
     * V0.203 dev18: how much darker when this fraction of the picture is blown (its real brightness unknown): dark ->
     * daylight room (7.5 EV) took 5 steps of 0.35 + 2 (14 s, AE log 2026-12-12 11:32) - half the picture clipped: 3 EV,
     * a fifth: 2 EV, else 1.5 EV as before. Too dark afterwards: the next step brightens up to 8x.
     */
    static double blownStep(double frac) {
        return frac > 0.5 ? 0.125 : frac > 0.2 ? 0.25 : 0.35;
    }

    private long aeStartMs;                          // master: start of the running AE

    /** Cameras whose AE measurement is from the running AE (the joint decision uses them). */
    private java.util.List<MasterNode.ClientInfo> aeClients() {
        java.util.List<MasterNode.ClientInfo> l = new java.util.ArrayList<>();
        for (MasterNode.ClientInfo c : master.clients.values()) {
            if (!c.lost && c.aeMs >= aeStartMs && !Double.isNaN(c.aeRatio) && c.aeLight > 0) l.add(c);
        }
        return l;
    }

    /** total = product of all corrections so far (for the result message). */
    private void aeStep(int i, double total) {
        // CONTROL only (no camera of its own): its preview is black - only the camera phones measure
        // (2026-11-22, Beam Pro as CONTROL: the black preview counted, AE said -3.0 EV instead of -1.3)
        boolean ownCam = syncCamera != null;
        long nowMs0 = SystemClock.elapsedRealtime();
        if (aeWaitStep != i) {
            aeWaitStep = i;
            aeWaitSinceMs = nowMs0;
        }
        // dev08b: measure only frames at the current exposure (long frames: the pipeline lags > 1 s)
        final boolean quick = aeQuick && ownCam;    // dev18: a rough step (the last correction was large); CONTROL
                                                    // without a camera of its own: always careful (cameras measure)
        if (ownCam && !previewFresh(quick) && nowMs0 - aeWaitSinceMs < freshTimeoutMs()) {
            ui.postDelayed(() -> aeStep(i, total), 100);
            return;
        }
        double[] me = ownCam ? aeMeasure(master.photoMode, master.photoFormat, aeClipFraction())
                : new double[]{Double.POSITIVE_INFINITY, 0, 0};
        if (me == null) {
            aeDone("AE: no preview image", 0, 0);
            return;
        }
        double ratio = me[0], clipFrac = me[1], mean = me[2];
        // JOINT AE: every camera measured its own view; converted to the master's current exposure
        // (exposure x ISO it measured at / the master's), the most cautious phone decides - no
        // phone clips more than allowed (a lamp seen by one phone only limits both)
        double lightM = master.exposureNs * (double) master.iso;
        // only measurements made AT the current exposure (2026-11-22, Beam Pro as CONTROL only: a camera's
        // reading at the dark start exposure, converted, asked for 2.4 EV too much - the preview's dark end
        // is not linear); wait for them up to 2.5 s per step, then the older ones count as before
        long nowMs = SystemClock.elapsedRealtime();
        if (aeWaitStep != i) {
            aeWaitStep = i;
            aeWaitSinceMs = nowMs;
        }
        int nJoint = 0, stale = 0;
        for (MasterNode.ClientInfo c : aeClients()) if (Math.abs(c.aeLight / lightM - 1) > 0.03) stale++;
        boolean waitFresh = stale > 0 && !quick && nowMs - aeWaitSinceMs < freshTimeoutMs();   // dev08b: long frames wait longer
        if (waitFresh || (!ownCam && aeClients().isEmpty() && nowMs - aeWaitSinceMs < 5000)) {
            ui.postDelayed(() -> aeStep(i, total), 250);
            return;
        }
        for (MasterNode.ClientInfo c : aeClients()) {
            if (quick && Math.abs(c.aeLight / lightM - 1) > 0.03) continue;   // dev18: rough step - only fresh ones
            double rc = c.aeRatio * c.aeLight / lightM;
            if (rc < ratio) ratio = rc;
            clipFrac = Math.max(clipFrac, c.aeClip);
            nJoint++;
        }
        aeJoint = nJoint;
        if (!ownCam && nJoint == 0) {
            aeDone("AE: no camera phone measured", 0, 0);
            return;
        }
        android.util.Log.i("SyncCamAE", String.format(Locale.US, "step %d%s own %.2f joint %.2f (%d cams) light %.0f clip %.3f",
                i, quick ? " quick" : "", me[0], ratio, nJoint, master.exposureNs / 1e6 * master.iso, clipFrac));
        ratio = Math.max(0.125, Math.min(8, ratio));
        double ei = master.exposureNs / 1e6 * master.iso;
        boolean converged = Math.abs(ratio - 1) < 0.12;
        // dev08b: the cameras' real limit (JPEG measuring: 6400 asked, the sliders' 3200 sent - AE never saw
        // "limit reached" and ran all 7 steps)
        final int isoCap = Math.min(aeIsoCap(), manualIsoCap());
        boolean atLimit = (ratio > 1 && master.iso >= isoCap - 1 && master.exposureNs / 1e6 >= aeMaxExposureMs() - 0.01)
                || (ratio < 1 && master.iso <= 50 && master.exposureNs / 1e6 <= 0.126);
        // beyond the AE limits (the brightness / ISO slider went above them): AE returns to the limits
        // first - it must not stop at the slider's ISO 3200 just because the brightness is right
        boolean within = master.iso <= isoCap + 1 && master.exposureNs / 1e6 <= aeMaxExposureMs() + 0.01;
        if (!within) {
            converged = false;
            atLimit = false;
        }
        if (quick && converged && !atLimit && i < 6) {
            // dev18: a rough measurement says "done": measure once more the careful way (settled frames, all phones)
            aeQuick = false;
            ui.postDelayed(() -> aeStep(i + 1, total), 100);
            return;
        }
        if ((converged && (i >= 1 || !sharedWb())) || atLimit || i >= 6) {
            // how much ISO the scene really needs at the longest exposure (beyond the cap: the night
            // frames make up for it by averaging)
            aeIsoNeed = master.exposureNs / 1e6 * master.iso * ratio / maxExposureMs();
            aeFinalLight = master.exposureNs / 1e6 * master.iso * ratio;      // dev07: HDR+ program at the end
            // dev09: the JPEGs may teach the correction only after a normal end (highlight rule, not a limit)
            aeLearnOk = converged && !atLimit && (me.length < 4 || me[3] == 0);
            aeDone(String.format(Locale.US, "AE: %s ISO %d  (%+.1f EV, %.1f %% clipped%s)",
                    exposureText(master.exposureNs), master.iso, Math.log(total) / Math.log(2), clipFrac * 100,
                    atLimit ? ", limit reached" : ""), clipFrac, mean);
            return;
        }
        ei *= ratio;
        // lowest noise: ISO 50 with a longer exposure first (up to the frame limit), then ISO
        double exp = ei / 50, iso = 50;
        if (programActive()) {
            // V0.203 dev07/08: the exposure program (HDR+ / JPEG), measured within the current frame time (ISO makes up)
            double[] pe = program(ei);
            exp = Math.min(pe[0], aeMaxExposureMs());
            iso = Math.max(50, Math.min(isoCap, ei / exp));
        } else if (exp > aeMaxExposureMs()) {
            exp = aeMaxExposureMs();
            iso = Math.min(isoCap, ei / exp);
        } else if (exp < 0.125) {
            exp = 0.125;
        }
        double[] fr = flickerRound(exp, iso, aeMaxExposureMs(), 50, isoCap);
        exp = fr[0];
        iso = fr[1];
        expEdit.setText(String.format(Locale.US, "%.3f", exp));
        isoEdit.setText(String.valueOf(Math.round(iso)));
        sendState(true, master.align);
        final double t = total * ratio;
        // the new exposure needs a few frames (dev07: at least 3 frames at long frame times); dev18 (user idea
        // 2026-12-12): far from the target (correction > 2x either way) the next step is a ROUGH one - 1 frame
        // time, the first frame at the new exposure, no waiting for the cameras; close to it: careful as before
        aeQuick = ratio < 0.5 || ratio > 2;
        long per = master.periodNs / 1_000_000;
        ui.postDelayed(() -> aeStep(i + 1, t), aeQuick ? Math.max(150, per) : Math.max(500, 3 * per));
    }

    private boolean sharedWb() {
        return master != null && WB_NAMES[wbChoice].equals("auto shared");
    }

    private static String modelOf(String name) {
        int k = name == null ? -1 : name.indexOf(" #");
        return k < 0 ? String.valueOf(name) : name.substring(0, k);
    }

    /**
     * Shared white balance: the automatic white balance of the master and of every camera of the
     * SAME model (different models: their gains are not comparable - the master's alone), averaged
     * (geometric mean of R/G and B/G), with the master's colour matrix, locked on all phones.
     */
    private String lockSharedWb() {
        if (syncCamera == null) return lockSharedWbCameras();
        if (syncCamera.lastGains == null || syncCamera.lastXform == null) {
            return "WB shared: no automatic white balance on the CONTROL phone yet";
        }
        android.hardware.camera2.params.RggbChannelVector g = syncCamera.lastGains;
        double lr = Math.log(g.getRed() / g.getGreenEven()), lb = Math.log(g.getBlue() / g.getGreenEven());
        int n = 1, other = 0;
        String myModel = modelOf(SyncNet.deviceName(this));
        for (MasterNode.ClientInfo c : aeClients()) {
            if (c.awb == null || c.awb.length < 4) continue;
            if (!modelOf(c.name).equals(myModel)) {
                other++;
                continue;
            }
            lr += Math.log(c.awb[0] / c.awb[1]);
            lb += Math.log(c.awb[3] / c.awb[1]);
            n++;
        }
        float r = (float) Math.exp(lr / n), b = (float) Math.exp(lb / n);
        int[] x = new int[18];
        syncCamera.lastXform.copyElements(x, 0);
        master.wbGains = new float[]{r, 1f, 1f, b};
        master.wbXform = x;
        master.wbMode = SyncCamera.WB_COPY;
        master.lookChanged(String.format(Locale.US, "WB shared: R %.2f B %.2f from %d phone%s", r, b, n, n > 1 ? "s" : ""));
        return String.format(Locale.US, "WB shared from %d phone%s%s", n, n > 1 ? "s" : "",
                other > 0 ? " (" + other + " other model: CONTROL's)" : "");
    }

    /**
     * CONTROL only (no camera of its own, 2026-11-22): the automatic white balance of the camera phones of
     * the first camera's model, averaged; no colour matrix is sent - every camera keeps its own (same model).
     */
    private String lockSharedWbCameras() {
        double lr = 0, lb = 0;
        int n = 0, other = 0;
        String model = null;
        for (MasterNode.ClientInfo c : aeClients()) {
            if (c.awb == null || c.awb.length < 4) continue;
            if (model == null) model = modelOf(c.name);
            if (!modelOf(c.name).equals(model)) {
                other++;
                continue;
            }
            lr += Math.log(c.awb[0] / c.awb[1]);
            lb += Math.log(c.awb[3] / c.awb[1]);
            n++;
        }
        if (n == 0) return "WB shared: no white balance from the camera phones yet";
        float r = (float) Math.exp(lr / n), b = (float) Math.exp(lb / n);
        master.wbGains = new float[]{r, 1f, 1f, b};
        master.wbXform = null;
        master.wbMode = SyncCamera.WB_COPY;
        master.lookChanged(String.format(Locale.US, "WB shared: R %.2f B %.2f from %d camera%s", r, b, n, n > 1 ? "s" : ""));
        return String.format(Locale.US, "WB shared from %d camera%s%s", n, n > 1 ? "s" : "",
                other > 0 ? " (" + other + " other model: not used)" : "");
    }

    /** Darkest-half level for the HDR plan: the darkest phone (converted to the master's exposure). */
    private float jointRawDark() {
        float d = syncCamera != null ? syncCamera.rawDark : Float.NaN;   // CONTROL only: the camera phones'
        double lightM = master.exposureNs * (double) master.iso;
        for (MasterNode.ClientInfo c : aeClients()) {
            if (c.rawDark < 0 || Float.isNaN(c.rawDark)) continue;
            float dc = (float) (c.rawDark * lightM / c.aeLight);
            if (Float.isNaN(d) || dc < d) d = dc;
        }
        return d;
    }

    /** Median level for the astro plan: the brightest phone (converted to the master's exposure). */
    private float jointRawMedian() {
        float m = syncCamera != null ? syncCamera.rawMedian : Float.NaN;
        double lightM = master.exposureNs * (double) master.iso;
        for (MasterNode.ClientInfo c : aeClients()) {
            if (c.rawMedian < 0 || Float.isNaN(c.rawMedian)) continue;
            float mc = (float) (c.rawMedian * lightM / c.aeLight);
            if (Float.isNaN(m) || mc > m) m = mc;
        }
        return m;
    }

    /** Level (0..1 of the sensor range) below which the fraction p of the sampled RAW values lie. */
    private static double histPoint(float[] hist, double p) {
        double n = 0;
        for (float h : hist) n += h;
        double acc = 0;
        for (int b = 0; b < hist.length; b++) {
            acc += hist[b];
            if (acc >= p * n) return b / (double) (hist.length - 1);
        }
        return 1;
    }

    private int aeJoint;                             // cameras used in the last AE step
    private boolean aeLearnOk;                       // dev09: the last AE ended normally (JPEGs may teach)
    private boolean jpegLearnOn;                     // dev09: SYSTEM "JPEG AE learning (experimental)", default off
    private double aeLearnLight;                     // dev09: exposure ms x ISO it set (0 = no learning)
    private String learnCam;
    private double learnSavedK = 1;

    /** dev09: the smallest learned JPEG correction of this phone and all cameras. */
    private double jpegKAll() {
        double k = syncCamera != null ? PhotoCapture.learnK : Double.MAX_VALUE;
        for (MasterNode.ClientInfo c : master.clients.values()) if (!c.lost && c.jpegK > 0) k = Math.min(k, c.jpegK);
        return k == Double.MAX_VALUE ? 1 : Math.max(PhotoCapture.LEARN_MIN, Math.min(PhotoCapture.LEARN_MAX, k));
    }

    /** dev09: this phone's learned JPEG correction per lens (prefs "device", jpegK_<camera id>). */
    private void syncLearn() {
        if (syncCamera == null) return;
        String id = syncCamera.cameraId();
        android.content.SharedPreferences dev = getSharedPreferences("device", MODE_PRIVATE);
        if (!id.equals(learnCam)) {
            learnCam = id;
            PhotoCapture.learnK = learnSavedK = dev.getFloat("jpegK_" + id, 1f);
        } else if (PhotoCapture.learnK != learnSavedK) {
            learnSavedK = PhotoCapture.learnK;
            if (!App.resetting) dev.edit().putFloat("jpegK_" + id, (float) learnSavedK).apply();
        }
        if (camera != null) camera.ownJpegK = PhotoCapture.learnK;
    }

    /** dev09: preview statistics at the shot (info file: preview vs JPEG). */
    private String previewStats(double allow) {
        android.graphics.Bitmap bmp = previewView == null ? null : previewView.getBitmap(240, 135);
        if (bmp == null) return "";
        int w = bmp.getWidth(), h = bmp.getHeight(), n = w * h;
        int[] px = new int[n];
        bmp.getPixels(px, 0, w, 0, 0, w, h);
        int[] hist = new int[256], lh = new int[256];
        int clipped = 0;
        for (int c : px) {
            int r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
            int mx = Math.max(r, Math.max(g, b));
            hist[mx]++;
            lh[Math.min(255, (int) Math.round(0.299 * r + 0.587 * g + 0.114 * b))]++;
            if (mx >= 250) clipped++;
        }
        double lim = Math.max(allow, 2.0 / n);
        int acc = 0, pHi = 255, med = 0;
        for (int v = 0; v < 256; v++) {
            acc += hist[v];
            if (acc >= n * (1 - lim)) {
                pHi = v;
                break;
            }
        }
        acc = 0;
        for (int v = 0; v < 256; v++) {
            acc += lh[v];
            if (acc >= n / 2) {
                med = v;
                break;
            }
        }
        return String.format(Locale.US, "preview at the shot: median %d, highlight point %d (%.2f %% above), clipped %.2f %%%n",
                med, pHi, lim * 100, clipped * 100.0 / n);
    }
    private int aeWaitStep = -1;                     // AE step waiting for fresh camera measurements
    private boolean aeQuick;                         // dev18: the next AE step is a rough one (far from the target)
    private long aeWaitSinceMs;

    private void aeDone(String msg, double clipFrac, double mean) {
        aeRunning = false;
        if (aeJoint > 0) msg += " (joint, " + (aeJoint + (syncCamera != null ? 1 : 0)) + " phones)";
        if (astroPresetWb()) msg += "\nastro WB: " + ASTRO_WB[astroWb];
        else if (sharedWb() && !tlRunning) msg += "\n" + lockSharedWb();
        master.aeActive = false;
        aeLearnLight = 0;
        master.jpegK = 1;
        if (jpegLearnOn && jpegActive() && aeFinalLight > 0) {
            // V0.203 dev09: the JPEG correction learned by the phones (the smallest: no JPEG too bright)
            double k = jpegKAll();
            master.jpegK = k;
            aeFinalLight *= k;
            if (Math.abs(k - 1) > 0.03) msg += String.format(Locale.US, "\nJPEG correction (learned) %+.1f EV",
                    Math.log(k) / Math.log(2));
        }
        if (tlAeShot) {                                  // time-lapse: at most 1/3 EV per shot
            tlAeShot = false;
            // dev08b: smooth the AE's RESULT (exposure program: aeFinalLight; dev08 smoothed the measuring
            // setting and the program got the result x the last correction - 1.2x too bright)
            boolean prog = programActive() && aeFinalLight > 0;
            double want = prog ? aeFinalLight : master.exposureNs / 1e6 * master.iso;
            double lim = Math.max(tlLight / TL_MAX_STEP, Math.min(tlLight * TL_MAX_STEP, want));
            if (prog) aeFinalLight = lim;                        // the program sets exposure + ISO from it
            if (Math.abs(lim / want - 1) > 0.01) {
                aeLearnOk = false;                               // dev09: limited on purpose, not a JPEG error
                if (!prog && tlAeMode != 2) setLight(lim);
                msg += String.format(Locale.US, "\ntime-lapse: smoothed to %+.2f EV", Math.log(lim / want) / Math.log(2));
            }
            tlLight = lim;
            if (tlAeMode == 2 && tlShutterMs > 0) {
                // dev13 KEEP SHUTTER: the start's shutter, the ISO follows the light; only at the ISO limits does the
                // shutter give way (too bright at ISO 50 -> shorter, too dark at Max ISO -> longer up to the frame)
                double isoMax = Math.min(manualIsoCap(), programActive() ? programIsoMax() : aeIsoCap());
                double eMax = aeMaxExposureMs();
                double e = Math.min(tlShutterMs, eMax), iso = lim / e;
                String why = "";
                if (iso > isoMax) {
                    iso = isoMax;
                    e = Math.min(eMax, lim / iso);
                    why = " (Max ISO reached: shutter longer)";
                } else if (iso < 50) {
                    iso = 50;
                    e = Math.max(0.125, lim / 50);
                    why = " (ISO 50 reached: shutter shorter)";
                }
                expEdit.setText(String.format(Locale.US, "%.3f", e));
                isoEdit.setText(String.valueOf(Math.round(iso)));
                sendState(true, master.align);
                aeNeedLight = lim;
                aeFinalLight = 0;                                // not the exposure program: it would move the shutter
                aeLearnOk = false;
                msg += String.format(Locale.US, "\ntime-lapse keep shutter: %s ISO %d%s", exposureText(Math.round(e * 1e6)),
                        Math.round(iso), why);
            }
        }
        tlAeDoneMs = SystemClock.elapsedRealtime();
        updateNight();
        double fl = aeFinalLight;
        aeFinalLight = 0;
        if (fl > 0) aeNeedLight = fl;
        if (programActive() && fl > 0) msg += "\n" + applyPlusProgram(fl);   // V0.203 dev07/08: exposure + frame time
        else if (astroSelected() && fl > 0) msg += "\n" + applyAstroPreview(fl);   // V0.205 dev01
        if (jpegActive() && fl > 0 && aeLearnOk) aeLearnLight = master.exposureNs / 1e6 * master.iso;   // dev09
        if (master.effFormat() == 3) {
            master.hdrPlan = computeHdrPlan();
            msg += "\n" + (master.nightOut >= 0 ? PhotoCapture.FORMATS[master.nightOut] + " Night"
                    : PhotoBurst.MODES[master.hdrMode]) + planText;
        }
        // single JPEG / RAW photo at its limits with too little light: say so (V0.102)
        aeShort = singleFrame() && singleShortEv() >= 0.1;
        if (aeShort) {
            msg = String.format(Locale.US, "Not enough light: −%.1f EV at %s ISO %d.\nUse HDR+ (several frames), or "
                    + "brighten with the brightness slider / raise the JPEG limits (Settings > PHOTO).", singleShortEv(),
                    exposureText(master.exposureNs), master.iso) + "\n" + msg;
        }
        master.log.add(msg + String.format(Locale.US, ", mean %.0f", mean));
        PhotoBurst.aeNote = msg;                         // dev12i: the whole text -> the next photo's info file
        // dev09: the learn flag with the final values (aeShort / aeLearnLight are set after the program's state)
        master.jpegLearn = jpegLearnOn && jpegActive() && !aeShort && aeLearnLight > 0;
        if (master.jpegLearn) sendState(master.running, master.align);
        // dev12i (user 2026-12-15): ONE short line (ISO / shutter are in the tiles), the rest in the info file
        if (aeShort) showWarnNote(String.format(Locale.US, "Not enough light \u2212%.1f EV: use HDR+", singleShortEv()));
        else {
            String line = aeLine();
            if (line != null) showNote(line);
        }
        aeFramesChanged = false;
        // item 22: the brightness panel right after AE (photo mode, not astro) - ONLY when the user
        // pressed AE (not after the automatic AE at the start / after standby, user 2026-11-20)
        aeBaseExpMs = master.exposureNs / 1e6;
        aeBaseIso = master.iso;
        boolean byUser = aeByUser;
        aeByUser = false;
        if (byUser && !(master.photoMode && astroSelected())) showAePanel();     // photo and video (2026-11-21)
    }

    private boolean aeFramesChanged;

    /** dev12i: the note after AE - frames of the burst plan in one line; null = no note (single photo). */
    private String aeLine() {
        if (master.effFormat() != 3) return null;
        int hm = effHdrMode();
        if (hm == PhotoBurst.MODE_SINGLE) return null;
        if (hm == PhotoBurst.MODE_ASTRO) return "Astro" + (planText.startsWith(":") ? planText : "");
        String label = master.nightOut >= 0 ? PhotoCapture.FORMATS[master.nightOut] + " Night" : PhotoBurst.MODES[master.hdrMode];
        String e0 = String.valueOf(Math.min(master.exposureNs, master.periodNs - SyncCamera.EXPOSURE_MARGIN_NS));
        int nS = 1, nL = 0;                              // the reference frame is not in the plan
        String plan = master.hdrPlan;
        if (plan != null && !plan.equals("-")) {
            for (String en : plan.split(";")) {
                if (en.isEmpty()) continue;
                if (en.split(":")[0].equals(e0)) nS++;
                else nL++;
            }
        }
        String s = label + ": " + (nL > 0 ? nS + " short + " + nL + " long frames" : nS + (nS == 1 ? " frame" : " frames"));
        if (plusActive() && nL == 0 && longCalAll() == null) s += " (long frames off)";
        if (aeFramesChanged) s += " - synchronising";
        aeFramesChanged = false;
        return s;
    }

    // ------------------------------------------------------------------ item 22: brightness after AE
    // A panel after AE (and on a long press on the AE chip): the reference exposure by SHUTTER (log, +-3
    // EV around the AE result, ISO only above the frame-time limit) or by the CLIPPED % (0 and a log
    // scale 0.01 .. 10 %; releasing re-runs AE with that limit). Closes after 8 s without a touch.
    private TextView aeChip;
    private double aeBaseExpMs = -1;
    private int aeBaseIso;
    private boolean aePanelClip;                     // false: shutter, true: clipped %
    private android.widget.PopupWindow aePanel;
    static final double[] CLIP_STEPS = {0, 0.01, 0.03, 0.1, 0.3, 1, 3, 10};   // %
    private final Runnable aePanelClose = () -> {
        if (aePanel != null) aePanel.dismiss();
    };

    private void aePanelTouched() {
        ui.removeCallbacks(aePanelClose);
        ui.postDelayed(aePanelClose, 8000);
    }

    /** Exposure / ISO for a light level (exposure ms x ISO): ISO 50 with a longer exposure first (like AE). */
    private void setLight(double ei) {
        setLight(ei, false);
    }

    /** beyond: the brightness slider - above the AE limits the ISO rises further (single photos: up to
     *  3200), then the shutter (up to the frame time). */
    private void setLight(double ei, boolean beyond) {
        double[] ex = lightToExposure(ei, beyond);
        expEdit.setText(String.format(Locale.US, "%.3f", ex[0]));
        isoEdit.setText(String.valueOf(Math.round(ex[1])));
        sendState(true, master.align);
    }

    /** {exposure ms, ISO} for a light level: ISO 50 with a longer exposure first, then ISO (AE limits). */
    private double[] lightToExposure(double ei, boolean beyond) {
        double exp = ei / 50, iso = 50;
        if (exp > aeMaxExposureMs()) {
            exp = aeMaxExposureMs();
            iso = Math.min(aeIsoCap(), ei / exp);
            if (beyond && ei / exp > iso) {
                iso = Math.min(manualIsoCap(), ei / exp);
                exp = Math.min(maxExposureMs(), Math.max(exp, ei / iso));
            }
        } else if (exp < 0.125) {
            exp = 0.125;
            iso = Math.max(50, ei / exp);
        }
        return flickerRound(exp, iso, beyond ? flickerFloor(maxExposureMs()) : aeMaxExposureMs(), 50,
                Math.max(iso, beyond ? manualIsoCap() : aeIsoCap()));
    }

    private void showAePanel() {
        if (master == null) return;
        if (aePanel != null) aePanel.dismiss();
        if (aeBaseExpMs <= 0) {
            aeBaseExpMs = master.exposureNs / 1e6;
            aeBaseIso = master.iso;
        }
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(10), dp(14), dp(10));
        box.setBackground(rounded(0xF0202020, GREY));
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText(master.effFormat() == 3 ? "Reference brightness" : "Brightness");
        title.setTextColor(Color.WHITE);
        title.setTextSize(17);
        head.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));
        Button bShut = new Button(this), bClip = new Button(this);
        bShut.setText("Shutter");
        bClip.setText("Clipped %");
        bShut.setAllCaps(false);
        bClip.setAllCaps(false);
        head.addView(bShut);
        head.addView(bClip);
        box.addView(head);
        TextView val = new TextView(this);
        val.setTextColor(Color.WHITE);
        val.setTextSize(18);
        box.addView(val);
        android.widget.SeekBar sb = new android.widget.SeekBar(this);
        box.addView(sb, new LinearLayout.LayoutParams(dp(340), -2));
        TextView ends = new TextView(this);
        ends.setTextColor(0xFFBBBBBB);
        ends.setTextSize(13);
        box.addView(ends);
        final double baseEi = aeBaseExpMs * aeBaseIso;
        Runnable setup = () -> {
            bShut.setTextColor(aePanelClip ? 0xFF888888 : Color.WHITE);
            bClip.setTextColor(aePanelClip ? Color.WHITE : 0xFF888888);
            if (!aePanelClip) {
                sb.setMax(600);                          // -3 .. +3 EV in 0.01 EV
                double ev = Math.log(master.exposureNs / 1e6 * master.iso / baseEi) / Math.log(2);
                sb.setProgress((int) Math.round(Math.max(0, Math.min(600, (ev + 3) * 100))));
                ends.setText(String.format(Locale.US, "-3 EV  ...  AE %s ISO %d  ...  +3 EV",
                        exposureText(Math.round(aeBaseExpMs * 1e6)), aeBaseIso));
            } else {
                sb.setMax(CLIP_STEPS.length - 1);
                double cur = aeClipFraction() * 100;
                int k = 0;
                for (int i = 0; i < CLIP_STEPS.length; i++) if (Math.abs(CLIP_STEPS[i] - cur) < Math.abs(CLIP_STEPS[k] - cur)) k = i;
                sb.setProgress(k);
                ends.setText("0 %  ...  0.01  0.03  0.1  0.3  1  3  ...  10 %   (release: AE again)");
            }
        };
        java.util.function.IntFunction<String> text = pr -> {
            if (!aePanelClip) {
                double ev = pr / 100.0 - 3;
                double ei = baseEi * Math.pow(2, ev);
                double[] ex = lightToExposure(ei, true);
                double exp = ex[0], iso = ex[1];
                return String.format(Locale.US, "%s  ISO %d   (%+.1f EV)", exposureText(Math.round(exp * 1e6)),
                        Math.round(iso), ev);
            }
            double c = CLIP_STEPS[pr];
            return c == 0 ? "max clipped 0 % (nothing clips)" : String.format(Locale.US, "max clipped %s %%",
                    c < 0.1 ? String.format(Locale.US, "%.2f", c) : c < 1 ? String.format(Locale.US, "%.1f", c)
                            : String.format(Locale.US, "%.0f", c));
        };
        setup.run();
        val.setText(text.apply(sb.getProgress()));
        bShut.setOnClickListener(v -> {
            aePanelClip = false;
            setup.run();
            val.setText(text.apply(sb.getProgress()));
            aePanelTouched();
        });
        bClip.setOnClickListener(v -> {
            aePanelClip = true;
            setup.run();
            val.setText(text.apply(sb.getProgress()));
            aePanelTouched();
        });
        sb.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(android.widget.SeekBar s, int pr, boolean user) {
                val.setText(text.apply(pr));
                aePanelTouched();
                if (user && !aePanelClip) setLight(baseEi * Math.pow(2, pr / 100.0 - 3), true);     // live
            }

            @Override public void onStartTrackingTouch(android.widget.SeekBar s) {
                aePanelTouched();
            }

            @Override public void onStopTrackingTouch(android.widget.SeekBar s) {
                aePanelTouched();
                if (!aePanelClip) {
                    // the HDR / night plan for the new reference
                    updateNight();
                    if (master.effFormat() == 3) {
                        master.hdrPlan = computeHdrPlan();
                        master.lookChanged("brightness " + val.getText() + planText);
                    }
                } else {
                    double c = CLIP_STEPS[s.getProgress()];
                    if (aeClipEdit != null) aeClipEdit.setText(c == 0 ? "0" : String.valueOf(c));
                    savePhotoPrefs();
                    aeByUser = true;
                    autoExposure();                       // AE again with this limit (the panel reopens after it)
                }
            }
        });
        // not focusable, no outside-touch dismiss: a tap beside the panel goes through (user 2026-11-22:
        // AE pressed while the panel was open only closed it - the ISO stayed at the slider's 3200);
        // it closes after 8 s, with a new AE, or with Back (onBackPressed)
        aePanel = new android.widget.PopupWindow(box, -2, -2, false);
        aePanel.setOutsideTouchable(false);
        box.measure(0, 0);
        android.view.View anchor = aeChip != null ? aeChip : rootFrame;
        int[] loc = new int[2];
        anchor.getLocationOnScreen(loc);
        int x = loc[0] + anchor.getWidth() + dp(8);
        int y = Math.max(0, loc[1] + anchor.getHeight() - box.getMeasuredHeight());
        aePanel.showAtLocation(rootFrame, Gravity.TOP | Gravity.START, x, y);
        aePanelTouched();
    }

    private TextView noteView;
    private final Runnable hideNote = () -> {
        if (noteView != null) noteView.setVisibility(android.view.View.GONE);
    };

    /** Short message over the upper part of the image (below the sync bar), gone after 2.5 s. */

    /**
     * Two cameras with the same side (both LEFT or both RIGHT): their files would not form stereo
     * pairs. Returns the warning, or null.
     */
    private String sideConflict() {
        if (master == null) return null;
        List<String> left = new ArrayList<>(), right = new ArrayList<>();
        String own = SyncNet.deviceName(this);
        if (role == ROLE_MASTER_CAMERA) {
            if (Downloads.side == Downloads.SIDE_LEFT) left.add(own);
            if (Downloads.side == Downloads.SIDE_RIGHT) right.add(own);
        }
        for (MasterNode.ClientInfo c : master.clients.values()) {
            if (c.lost) continue;
            if (c.side == Downloads.SIDE_LEFT) left.add(c.name);
            if (c.side == Downloads.SIDE_RIGHT) right.add(c.name);
        }
        java.util.Collections.sort(left);
        java.util.Collections.sort(right);
        StringBuilder sb = new StringBuilder();
        if (left.size() > 1) sb.append("Both LEFT: ").append(String.join(", ", left));
        if (right.size() > 1) sb.append(sb.length() > 0 ? "\n" : "").append("Both RIGHT: ").append(String.join(", ", right));
        return sb.length() == 0 ? null : sb + "\n(the file names will not pair)";
    }

    // same-side warning only when it arises (user 2026-11-22): red note on the CONTROL phone, and the text
    // to all cameras (STATE 55); a camera shows it when it is named
    private String sideWarnSeen = "-";

    private void checkSideWarning() {
        if (master != null) {
            String sc = sideConflict();
            String w = sc == null ? "-" : sc;
            if (!w.equals(master.sideWarn)) {
                master.sideWarn = w;
                master.lookChanged(sc == null ? "sides ok" : "same side: " + sc.replace("\n", " "));
                if (sc != null) showRedNote(sc);
            }
        } else if (camera != null) {
            String w = camera.sideWarn;
            if (!w.equals(sideWarnSeen)) {
                sideWarnSeen = w;
                if (!"-".equals(w) && w.contains(SyncNet.deviceName(this))) showRedNote(w);
            }
        }
    }

    private void showNote(String msg) {
        if (previewArea == null) return;
        if (noteView == null) {
            noteView = new TextView(this);
            noteView.setTextSize(15);
            noteView.setTextColor(Color.WHITE);
            noteView.setPadding(dp(12), dp(6), dp(12), dp(6));
            noteView.setBackground(rounded(0xB0000000, 0));
            android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(-2, -2,
                    Gravity.TOP | Gravity.CENTER_HORIZONTAL);
            lp.topMargin = dp(64);
            previewArea.addView(noteView, lp);
        }
        noteView.setText(msg);
        noteView.setBackground(rounded(0xB0000000, 0));
        noteView.setVisibility(android.view.View.VISIBLE);
        noteView.bringToFront();
        ui.removeCallbacks(hideNote);
        ui.postDelayed(hideNote, 2500);
    }

    /** Thumbnail of the last photo / recording, from the preview. */
    private void grabThumb() {
        if (previewView == null || thumb == null) return;
        // getBitmap() ignores the view transform: the image comes in the phone's natural
        // (portrait) orientation - turn it like the preview
        int rot = displayRotationDeg();
        int w = previewView.getWidth() / 8, h = previewView.getHeight() / 8;
        boolean side = rot == 90 || rot == 270;
        android.graphics.Bitmap raw = previewView.getBitmap(side ? h : w, side ? w : h);
        if (raw == null) return;
        android.graphics.Matrix m = new android.graphics.Matrix();
        if (side) m.postRotate(rot - 180);
        else if (rot == 180) m.postRotate(180);
        android.graphics.Bitmap bm = android.graphics.Bitmap.createBitmap(raw, 0, 0, raw.getWidth(), raw.getHeight(), m, true);
        // photo: only the part that is saved (the same crop as the black bars of the mask)
        boolean photoNow = master != null ? master.photoMode : camera != null && camera.photoMode;
        if (photoNow && mask.aspect > 0) {
            int bw = bm.getWidth(), bh = bm.getHeight();
            int cw = bw, ch = (int) Math.round(bw / mask.aspect);
            if (ch > bh) {
                ch = bh;
                cw = (int) Math.round(bh * mask.aspect);
            }
            bm = android.graphics.Bitmap.createBitmap(bm, (bw - cw) / 2, (bh - ch) / 2, Math.max(1, cw), Math.max(1, ch));
        }
        shownJpeg = null;                     // only the preview grab until the file is saved
        thumb.setImageBitmap(bm);
    }

    // ---- full-screen photo viewer (tap on the thumbnail)

    private PhotoViewer viewer;
    private Button[] fmtButtons;
    private Button keepButton, appJpegButton, jpegQButton, sharpButton;
    private EditText aeClipEdit;
    private android.net.Uri shownJpeg;        // the saved JPEG behind the shown thumbnail, or null

    private void openViewer() {
        if (viewer != null || thumb == null) return;
        android.graphics.drawable.Drawable d = thumb.getDrawable();
        android.graphics.Bitmap bm = d instanceof android.graphics.drawable.BitmapDrawable
                ? ((android.graphics.drawable.BitmapDrawable) d).getBitmap() : null;
        viewer = new PhotoViewer(this, shownJpeg != null ? bm : null, shownJpeg, () -> {
            if (viewer != null) rootFrame.removeView(viewer);
            viewer = null;
        });
        rootFrame.addView(viewer, new android.widget.FrameLayout.LayoutParams(-1, -1));
    }

    @Override
    public void onBackPressed() {
        if (viewer != null) viewer.close();
        else if (aePanel != null && aePanel.isShowing()) aePanel.dismiss();
        else super.onBackPressed();
    }

    /** Photo chip label: megapixels of this phone's photo stream (e.g. "12 MP"), or "photo". */
    private String photoMp() {
        android.util.Size z = syncCamera != null ? syncCamera.photoStreamSize() : null;
        return z == null ? "photo" : Math.round(z.getWidth() * (double) z.getHeight() / 1e6) + " MP";
    }

    /** Highest video bitrate of the selected codec (encoder limit, at most 200 Mbit/s). */
    private int maxBr() {
        return VideoRecorder.maxBitrate(master != null && master.hevc ? android.media.MediaFormat.MIMETYPE_VIDEO_HEVC
                : android.media.MediaFormat.MIMETYPE_VIDEO_AVC);
    }

    private void updateBitrateLabel() {
        TextView label = (TextView) ((LinearLayout) bitrateEdit.getParent()).getChildAt(0);
        label.setText(String.format(Locale.US, "video Mbit/s (0 = auto, max %d)", maxBr() / 1_000_000));
    }

    // Format tiles (V0.203 dev08, user 2026-12-11): JPEG / HDR+ / Astro + "Save DNG". Internally: JPEG = format 0
    // (DNG on: 2 = RAW+JPEG), HDR+ / Astro = the burst format 3 with MODE_PLUS / MODE_ASTRO. RAW only, the
    // bracketing HDR and Night of JPEG / RAW are gone (their code stays for the bench).
    static final String[] FORMAT_TILES = {"JPEG", "HDR+", "Astro"};
    private boolean saveDng;                         // dev08: "Save DNG" (all formats)

    private int formatTile() {
        if (master == null || master.photoFormat < 3) return 0;
        return master.hdrMode == PhotoBurst.MODE_ASTRO ? 2 : 1;
    }

    private void setFormatTile(int k) {
        if (k == 0) {
            setFormat(saveDng ? 2 : 0);
            return;
        }
        master.hdrMode = k == 2 ? PhotoBurst.MODE_ASTRO : PhotoBurst.MODE_PLUS;
        setFormat(3);
    }

    private void setSaveDng(boolean on) {
        saveDng = on;
        master.burstDng = on;
        if (master.photoFormat < 3) master.photoFormat = on ? 2 : 0;
        master.lookChanged("Save DNG " + (on ? "on" : "off") + ": " + formatLabel());
        savePhotoPrefs();
        refreshPhotoButtons();
    }

    /** "JPEG", "JPEG + DNG", "HDR+", "HDR+ + DNG", "Astro" ... */
    String formatLabel() {
        if (master == null) return "JPEG";
        if (master.photoFormat < 3) return master.photoFormat == 0 ? "JPEG" : "JPEG + DNG";
        return burstLabel() + (master.burstDng ? " + DNG" : "");
    }

    private void setFormat(int k) {
        int was = formatTile();
        master.photoFormat = k;
        updateNight();
        if (master.effFormat() == 3) master.hdrPlan = computeHdrPlan();
        master.lookChanged("photo format " + formatLabel());
        savePhotoPrefs();
        refreshPhotoButtons();
        leftPlus(was != formatTile());
    }

    /** V0.203 dev07/08: the exposure program left (or another one chosen) while the stream runs long frames -
     *  normal frame time again, AE once more. */
    private void leftPlus() {
        leftPlus(false);
    }

    private void leftPlus(boolean formatChanged) {
        if (master == null || nightPeriodNs == 0 || ((programActive() || astroSelected()) && !formatChanged)) return;
        nightPeriodNs = 0;
        sendState(master.running, master.align);          // the fps field again
        master.log.add("long frames left: normal frames again, AE");
        if (master.running) ui.postDelayed(this::autoExposure, 1500);
    }

    /** Photo / video mode, format, aspect and bracketing survive app restarts and updates. */
    /** Frame times in master time, with this phone's timestamp offset (V0.109). */
    private LedCapture.Clock frameClock() {
        final CameraNode c = camera;
        if (c == null) return t -> t + tsOffsetNs;
        return t -> {
            long m = c.toMaster(t);
            return m == Long.MIN_VALUE ? m : m + tsOffsetNs;
        };
    }

    /** V0.109: the timestamp offset field (ms, any role) -> tsOffsetNs + stored on this phone. */
    private void saveTsOffset() {
        if (tsOffsetEdit == null || App.resetting) return;
        double ms = Math.max(-TS_OFFSET_MAX_MS, Math.min(TS_OFFSET_MAX_MS, parse(tsOffsetEdit, 0)));
        tsOffsetNs = Math.round(ms * 1e6);
        if (camera != null) camera.tsOffsetUs = Math.round(ms * 1e3);
        getSharedPreferences("device", MODE_PRIVATE).edit()
                .putFloat(tsKey(curLens != null ? curLens.kind : Lenses.MAIN), (float) ms).apply();
    }

    /** dev03 (#53): each lens has its own timestamp offset (main lens: the V0.109 dev01 key). */
    private static String tsKey(int kind) {
        return kind == Lenses.MAIN || kind < 0 ? "tsOffsetMs" : "tsOffsetMs_" + kind;
    }

    /** dev03 (#53): the offset of the lens now in use -> tsOffsetNs, STATUS and the field. */
    private void loadTsOffset() {
        int kind = curLens != null ? curLens.kind : Lenses.MAIN;
        tsOffsetNs = Math.round(getSharedPreferences("device", MODE_PRIVATE).getFloat(tsKey(kind), 0f) * 1e6);
        if (camera != null) camera.tsOffsetUs = Math.round(tsOffsetNs / 1e3);
        if (tsOffsetEdit != null) tsOffsetEdit.setText(fmtMs(tsOffsetNs));
        if (tsOffsetLabel != null) tsOffsetLabel.setText(tsOffsetLabelText());
    }

    private String tsOffsetLabelText() {
        return "Lens in use: " + (curLens != null ? curLens.label() : "Main") + ". Each lens keeps its own value.";
    }

    private TextView tsOffsetLabel;

    // ------------------------------------------------------------------ V0.110 dev04: reset (user 2026-12-05)
    // Two separate buttons. "Reset settings" (CONTROL / MONO only): the CONTROL settings (prefs "master"), with the
    // option to clear them on the camera phones too (so a CAMERA that later becomes CONTROL is reset as well).
    // "Reset calibrations" (every phone, THIS phone only): what this phone measured or learnt itself.

    private void resetBlock(LinearLayout page, boolean control) {
        subhead(page, "Reset & backup");
        // dev08 (user 2026-12-06): two columns, settings left / calibrations right, Save first (used before Reset)
        LinearLayout row = new LinearLayout(this);
        page.addView(row);
        LinearLayout left = column(row), right = column(row);
        if (control) {
            colButton(left, "Save settings").setOnClickListener(v -> saveBackup(Backup.SETTINGS));
            colButton(left, "Load settings").setOnClickListener(v -> pickBackup(Backup.SETTINGS));
            colButton(left, "Reset settings").setOnClickListener(v -> confirmResetSettings());
        }
        LinearLayout cal = control ? right : left;            // camera phone: one column, calibrations
        colButton(cal, "Save calibrations").setOnClickListener(v -> saveBackup(Backup.CALIBRATIONS));
        colButton(cal, "Load calibrations").setOnClickListener(v -> pickBackup(Backup.CALIBRATIONS));
        colButton(cal, "Reset calibrations").setOnClickListener(v -> confirmResetCalibrations());
        TextView t = new TextView(this);
        t.setText((control ? "Settings: everything set on this CONTROL. " : "")
                + "Calibrations: what this phone measured itself (this phone only). Files: Download/"
                + App.FOLDER + "/Backup.");
        t.setTextSize(11);
        t.setTextColor(0xFF9A9A9A);
        t.setPadding(0, dp(2), 0, dp(6));
        page.addView(t);
    }

    private LinearLayout column(LinearLayout row) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        row.addView(c, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return c;
    }

    private Button colButton(LinearLayout col, String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        col.addView(b, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return b;
    }

    /** dev08: messages of the settings panel as a dialog (a note on the preview is hidden behind the panel). */
    private void infoDialog(String title, String msg) {
        new android.app.AlertDialog.Builder(this).setTitle(title).setMessage(msg).setPositiveButton("OK", null).show();
    }

    /** dev08: shown after the restart that follows a reset / load (set before recreate()). */
    static volatile String afterRestart;

    private void confirmResetSettings() {
        android.widget.CheckBox cb = new android.widget.CheckBox(this);
        cb.setText("also on the camera phones");
        cb.setChecked(true);
        android.widget.FrameLayout box = new android.widget.FrameLayout(this);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        box.addView(cb);
        new android.app.AlertDialog.Builder(this)
                .setTitle("Reset settings?")
                .setMessage("All settings of this CONTROL go back to the defaults (calibrations are kept).")
                .setView(box)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Reset settings", (d, w) -> {
                    int n = cb.isChecked() && master != null ? master.sendReset() : -1;
                    App.resetting = true;
                    getSharedPreferences("master", MODE_PRIVATE).edit().clear().commit();
                    if (master != null) master.log.add("settings reset" + (n >= 0 ? ", sent to " + n + " camera phones" : ""));
                    afterRestart = "Settings reset" + (n >= 0
                            ? " (sent to " + n + " camera phone" + (n == 1 ? ")" : "s)") : "");
                    // the RESET message is sent 3x within ~60 ms: let it go before the restart closes the socket
                    ui.postDelayed(this::recreate, n > 0 ? 300 : 0);
                })
                .show();
    }

    private void confirmResetCalibrations() {
        new android.app.AlertDialog.Builder(this)
                .setTitle("Reset calibrations - THIS phone only")
                .setMessage("Deleted on this phone:\n"
                        + "- clock memory and the saved clock drift per CONTROL phone\n"
                        + "- learnt frame rate per CONTROL phone and the sensor line step\n"
                        + "- timestamp offsets (all lenses) and the sound offset\n"
                        + "- leveller offsets (level, pitch)\n"
                        + "- Long-frame test (HDR+ long frames off until it is run again)\n"
                        + "- telephoto start zoom\n"
                        + "- white balance calibration\n"
                        + "- astro sync correction\n"
                        + "- positions of the floating remote buttons\n\n"
                        + "The other phones keep theirs. The sync starts again from zero (red at first). "
                        + "Settings are not changed.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Reset this phone", (d, w) -> {
                    App.resetting = true;
                    Backup.clearCalibrations(this);    // "device": only the calibrations (folder choice kept)
                    if (master != null) master.log.add("calibrations reset (this phone)");
                    afterRestart = "Calibrations reset on this phone";
                    recreate();
                })
                .show();
    }

    // ------------------------------------------------------------------ V0.110 dev07 (#55): backup files
    private static final int REQ_LOAD = 55;
    private String loadKind = Backup.SETTINGS;

    private void saveBackup(String kind) {
        if (kind.equals(Backup.SETTINGS)) savePhotoPrefs();      // the values on screen
        try {
            String path = Backup.save(this, kind);
            if (master != null) master.log.add(kind + " saved: " + path);
            infoDialog((kind.equals(Backup.SETTINGS) ? "Settings" : "Calibrations") + " saved", path);
        } catch (Exception e) {
            infoDialog("Could not save the " + kind, String.valueOf(e.getMessage()));
        }
    }

    private void pickBackup(String kind) {
        loadKind = kind;
        android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(android.content.Intent.CATEGORY_OPENABLE);
        i.setType("*/*");                                     // files copied from a PC may have any type
        i.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI,
                android.provider.DocumentsContract.buildDocumentUri("com.android.externalstorage.documents",
                        Downloads.TREE_DOC_ID + "/Backup"));
        try {
            startActivityForResult(i, REQ_LOAD);
        } catch (Exception e) {
            infoDialog("Load " + kind, "No file picker on this phone");
        }
    }

    @Override
    protected void onActivityResult(int req, int result, android.content.Intent data) {
        super.onActivityResult(req, result, data);
        if (req != REQ_LOAD || result != RESULT_OK || data == null || data.getData() == null) return;
        Backup.Parsed p;
        try {
            p = Backup.read(this, data.getData());
        } catch (Exception e) {
            infoDialog("Could not read the file", String.valueOf(e.getMessage()));
            return;
        }
        String kind = loadKind;
        if (!Backup.SETTINGS.equals(p.kind) && !Backup.CALIBRATIONS.equals(p.kind)) {
            infoDialog("Load " + loadKind, "This is not a SyncCamPhone backup file.");
            return;
        }
        if (!kind.equals(p.kind)) {
            infoDialog("Load " + kind, "This is a " + p.kind + " file - use \"Load " + p.kind + "\".");
            return;
        }
        String here = SyncNet.deviceName(this);
        boolean other = !p.phone.equals(here);
        String msg = "From " + (p.phone.isEmpty() ? "?" : p.phone) + ", " + p.date + " (" + p.app + ").\n\n"
                + (kind.equals(Backup.SETTINGS) ? "The current settings of this phone are replaced."
                : "The current calibrations of THIS phone are replaced. The sync starts again.")
                + (other && kind.equals(Backup.CALIBRATIONS) ? "\n\nWARNING: this file is from " + p.phone
                + ", this phone is " + here + ". Calibrations belong to one phone. Load anyway?" : "");
        new android.app.AlertDialog.Builder(this)
                .setTitle("Load " + kind + "?")
                .setMessage(msg)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Load", (d, w) -> {
                    App.resetting = true;                      // nothing writes the old values back meanwhile
                    int n = Backup.apply(this, p);
                    if (master != null) master.log.add(kind + " loaded from " + p.phone + " " + p.date + " (" + n + " values)");
                    afterRestart = (kind.equals(Backup.SETTINGS) ? "Settings" : "Calibrations") + " loaded (" + n
                            + " values)\nfrom " + p.phone + ", " + p.date;
                    recreate();
                })
                .show();
    }

    private int resetShown;

    /** Camera phone: the CONTROL's "Reset settings" arrived (CameraNode cleared the prefs). */
    private void checkResetNote() {
        int n = camera.resetCount;
        if (n == resetShown) return;
        resetShown = n;
        showWarnNote("Settings reset by the CONTROL");
    }

    /** V0.109 (#49): version, authors, licence and the GitHub page (tap opens it). */
    private void aboutBlock(LinearLayout page) {
        subhead(page, "About");
        TextView t = new TextView(this);
        t.setText(App.TITLE + "\nAuthors: " + App.AUTHORS + "\n" + App.COPYRIGHT + " · MIT License\n" + App.URL);
        t.setTextSize(14);
        t.setTextColor(0xFFD0D0D0);
        t.setLineSpacing(0, 1.2f);
        t.setPadding(0, dp(4), 0, dp(24));
        t.setOnClickListener(v -> {
            try {
                startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW,
                        android.net.Uri.parse("https://" + App.URL)));
            } catch (Exception ignored) {
            }
        });
        page.addView(t);
    }

    // ------------------------------------------------------------------ V0.110 dev05: sound offset per phone
    // (user 2026-12-05) A typed value was never saved (back to "auto" at every start) and the CONTROL's value went to
    // all cameras. Now each phone keeps its own value (prefs "device" soundOffsetMs; none = auto = this model's
    // measured value); nothing is sent between phones. A change shows a dialog: set it on same-model phones too.
    private static final String SOUND_KEY = "soundOffsetMs";
    private static final double SOUND_MAX_MS = 1000;

    private void soundRow(LinearLayout page) {
        android.content.SharedPreferences dev = getSharedPreferences("device", MODE_PRIVATE);
        soundEdit = field(fieldRow(page), "Sound offset ms",
                dev.contains(SOUND_KEY) ? fmtSound(dev.getFloat(SOUND_KEY, 0f)) : "");
        soundEdit.setHint("auto (" + modelDefaults()[1] + ")");
        hint(page, "This phone only. Empty = auto: the value measured for this model. - = sound earlier.");
    }

    private static String fmtSound(double ms) {
        return String.format(Locale.US, "%.1f", ms).replace(".0", "");
    }

    /** The sound offset of THIS phone (ns): its typed value, else its model's measured value. */
    private long ownSoundNs() {
        android.content.SharedPreferences dev = getSharedPreferences("device", MODE_PRIVATE);
        return dev.contains(SOUND_KEY) ? Math.round(dev.getFloat(SOUND_KEY, 0f) * 1e6) : modelDefaults()[1] * 1_000_000L;
    }

    private void saveSoundOffset() {
        if (soundEdit == null || App.resetting) return;
        android.content.SharedPreferences dev = getSharedPreferences("device", MODE_PRIVATE);
        String txt = soundEdit.getText().toString().trim();
        Float now = null;
        if (!txt.isEmpty()) {
            try {
                now = (float) Math.max(-SOUND_MAX_MS, Math.min(SOUND_MAX_MS, Double.parseDouble(txt.replace(',', '.'))));
            } catch (NumberFormatException e) {
                now = null;
            }
        }
        Float old = dev.contains(SOUND_KEY) ? dev.getFloat(SOUND_KEY, 0f) : null;
        if (now == null ? old == null : now.equals(old)) return;
        if (now == null) dev.edit().remove(SOUND_KEY).apply();
        else dev.edit().putFloat(SOUND_KEY, now).apply();
        soundEdit.setText(now == null ? "" : fmtSound(now));
        String val = now == null ? "auto (" + modelDefaults()[1] + " ms, measured for this model)" : fmtSound(now) + " ms";
        if (master != null) master.log.add("sound offset of this phone: " + val);
        new android.app.AlertDialog.Builder(this)
                .setTitle("Sound offset: " + val)
                .setMessage("Saved on THIS phone only.\n\nOther phones of the same model: set the same value there "
                        + "too (CONTROL: VIDEO tab; camera phone: gear panel).")
                .setPositiveButton("OK", null)
                .show();
    }

    /** V0.109: "Timestamp offset ms" row + hint (CONTROL: SYSTEM > Sync; CAMERA: its own settings panel). */
    // V0.206 dev01: the leveller's offsets - this phone only, typed by the user (no calibration, user 2026-12-13)
    private EditText levelOffEdit, pitchOffEdit;

    private void levelOffsetRow(LinearLayout page) {
        LinearLayout r = fieldRow(page);
        levelOffEdit = field(r, "Level offset °", fmtDeg(Leveller.I.levelOffset));
        pitchOffEdit = field(r, "Pitch offset °", fmtDeg(Leveller.I.pitchOffset));
        hint(page, "This phone only. Subtracted from what its sensor reads: type the value the leveller shows when "
                + "the phone is really level (e.g. aimed at a sea horizon), and it shows 0 from then on.");
        LinearLayout br = new LinearLayout(this);
        page.addView(br);
        button(br, "Calibrate from sensor…").setOnClickListener(v -> startLevelCalib());
        hint(page, "Shows a fixed dashed line on the preview: turn the phone until a real horizon lies on it, touch "
                + "CAPTURE, then choose level, pitch or both. Only the chosen offset changes; the other keeps its value.");
    }

    // V0.206 dev02: calibration from the sensor (user 2026-12-13): the values at the instant the finger touches
    // CAPTURE (before the press can move the phone), the sensor's own values (not the displayed ones); the user
    // chooses level, pitch or both - the other offset keeps its (typed) value
    private LinearLayout calibBar;
    private float[] calibSnap;

    private void buildCalibBar() {
        calibBar = new LinearLayout(this);
        calibBar.setGravity(Gravity.CENTER);
        calibBar.setVisibility(android.view.View.GONE);
        TextView cap = new TextView(this);
        cap.setText("CAPTURE");
        cap.setTextSize(18);
        cap.setTypeface(Typeface.DEFAULT_BOLD);
        cap.setTextColor(0xFF141414);
        cap.setPadding(dp(28), dp(14), dp(28), dp(14));
        cap.setBackground(rounded(0xFFFFD040, 0));
        cap.setOnTouchListener((v, e) -> {
            if (e.getAction() == android.view.MotionEvent.ACTION_DOWN) {
                calibSnap = Leveller.I.raw();             // the instant before the press moves the phone
            } else if (e.getAction() == android.view.MotionEvent.ACTION_UP && calibSnap != null) {
                float[] s = calibSnap;
                calibSnap = null;
                showCalibChoice(s);
            }
            return true;
        });
        TextView cancel = new TextView(this);
        cancel.setText("Cancel");
        cancel.setTextSize(16);
        cancel.setTextColor(Color.WHITE);
        cancel.setPadding(dp(22), dp(14), dp(22), dp(14));
        cancel.setBackground(rounded(0xCC333333, 0xFF888888));
        cancel.setOnClickListener(v -> endLevelCalib());
        calibBar.addView(cap);
        android.view.View gap = new android.view.View(this);
        calibBar.addView(gap, new LinearLayout.LayoutParams(dp(16), 1));
        calibBar.addView(cancel);
        android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(-2, -2,
                Gravity.CENTER_HORIZONTAL | Gravity.CENTER_VERTICAL);
        lp.topMargin = dp(150);                            // below the line and the numbers
        previewArea.addView(calibBar, lp);
    }

    private void startLevelCalib() {
        if (!Leveller.I.running()) {
            android.widget.Toast.makeText(this, "The leveller is off (CONTROL: SYSTEM > Leveller)",
                    android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        if (settingsPanel != null) settingsPanel.setVisibility(android.view.View.GONE);
        levelView.calib = true;
        levelView.invalidate();
        calibBar.setVisibility(android.view.View.VISIBLE);
        calibBar.bringToFront();
    }

    private void endLevelCalib() {
        calibSnap = null;
        if (calibBar != null) calibBar.setVisibility(android.view.View.GONE);
        if (levelView != null) {
            levelView.calib = false;
            levelView.invalidate();
        }
    }

    /** s = the sensor's own {level, pitch} at the touch: which offset(s) to set. */
    private void showCalibChoice(float[] s) {
        Leveller lv = Leveller.I;
        boolean hasL = !Float.isNaN(s[0]), hasP = !Float.isNaN(s[1]);
        if (!hasL && !hasP) {
            android.widget.Toast.makeText(this, "No sensor value - try again", android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        java.util.List<String> items = new java.util.ArrayList<>();
        java.util.List<Integer> what = new java.util.ArrayList<>();   // 1 level, 2 pitch, 3 both, 0 cancel
        if (hasL) {
            items.add(String.format(Locale.US, "Level only (offset %.2f° → %.2f°)", lv.levelOffset, s[0]));
            what.add(1);
        }
        if (hasP) {
            items.add(String.format(Locale.US, "Pitch only (offset %.2f° → %.2f°)", lv.pitchOffset, s[1]));
            what.add(2);
        }
        if (hasL && hasP) {
            items.add("Both");
            what.add(3);
        }
        items.add("Cancel (nothing changes)");
        what.add(0);
        new android.app.AlertDialog.Builder(this)
                .setTitle(String.format(Locale.US, "Sensor at CAPTURE: level %s, pitch %s",
                        hasL ? String.format(Locale.US, "%+.2f°", s[0]) : "-",
                        hasP ? String.format(Locale.US, "%+.2f°", s[1]) : "-"))
                .setItems(items.toArray(new String[0]), (d, i) -> {
                    int k = what.get(i);
                    if (k == 0) return;                        // stays in calibration mode: capture again
                    if ((k & 1) != 0) levelOffEdit.setText(String.format(Locale.US, "%.2f", s[0]));
                    if ((k & 2) != 0) pitchOffEdit.setText(String.format(Locale.US, "%.2f", s[1]));
                    saveLevelOffsets();
                    endLevelCalib();
                    showNote(String.format(Locale.US, "Offsets now: level %.2f°, pitch %.2f°", lv.levelOffset,
                            lv.pitchOffset));
                })
                .show();
    }

    private static String fmtDeg(float d) {
        return d == 0 ? "0" : String.format(Locale.US, "%.2f", d);
    }

    private void saveLevelOffsets() {
        if (levelOffEdit == null || App.resetting) return;
        float lo = (float) Math.max(-45, Math.min(45, parse(levelOffEdit, 0)));
        float po = (float) Math.max(-45, Math.min(45, parse(pitchOffEdit, 0)));
        Leveller.I.levelOffset = lo;
        Leveller.I.pitchOffset = po;
        getSharedPreferences("device", MODE_PRIVATE).edit().putFloat("levelOffset", lo).putFloat("pitchOffset", po).apply();
    }

    // ------------------------------------------------------------------ V0.208 dev12: Long-frame test (SYSTEM)
    // dev12h (user 2026-12-15): READ-ONLY - measured values are never typed (they would skip the check)
    private TextView longCalResult, longCalLabel;

    private void longCalSection(LinearLayout page) {
        subhead(page, "Long-frame test (HDR+)");
        LinearLayout br = new LinearLayout(this);
        page.addView(br);
        button(br, "Run the test").setOnClickListener(v -> runLongTest(true));
        button(br, "Reset").setOnClickListener(v -> {
            LongCal.save(null, "reset " + hhmm());
            longCalTick();
        });
        longCalResult = new TextView(this);              // the result, large (seen while the menu is open)
        longCalResult.setTextSize(18);
        longCalResult.setTypeface(Typeface.DEFAULT_BOLD);
        page.addView(longCalResult);
        longCalLabel = new TextView(this);
        longCalLabel.setTextSize(13);
        longCalLabel.setTextColor(0xFFB0B0B0);
        page.addView(longCalLabel);
        hint(page, "HDR+ long frames need this test on every phone (once per phone; again after a system update). "
                + "On the CONTROL it runs on all phones. Photo mode, HDR+ format, phones still (any light: the phones run 30 fps for the test by themselves): "
                + "about 25 s, the preview stops several times for up to 3 s. Each phone measures when its long frames "
                + "land and how long they last, then checks the values with real long blocks; only checked values are "
                + "kept. The phones then time their long frames so that they land together (also different models). "
                + "A failed test or a long block that does not keep to the values clears them: no long frames until "
                + "the test is run again. Reset = no long frames on this phone. The measured values are in the info "
                + "files (Info/longtest_*.csv).");
        longCalTick();
    }

    /** dev12k: 30 fps asked for - the test starts when this phone runs it (at least 5 s: the cameras too) */
    private void ltWait() {
        if (!ltFast || master == null) return;
        long t = SystemClock.elapsedRealtime() - ltFastSinceMs;
        SyncCamera.Settings s = syncCamera == null ? null : syncCamera.activeSettings();
        boolean ready = master.periodNs <= LT_MAX_PERIOD_NS && (s == null || s.periodNs <= LT_MAX_PERIOD_NS) && t >= 5000;
        if (!ready && t < 15_000) {
            ui.postDelayed(this::ltWait, 250);
            return;
        }
        runLongTest(true);                               // (ltFast: no second switch)
    }

    /** dev12k: back to the frame time of the HDR+ program after the test */
    private void ltRestore() {
        if (!ltFast) return;
        ltFast = false;
        if (master != null) {
            sendState(master.running, master.align);
            master.log.add("Long-frame test done: frame time of the program again");
        }
    }

    static final long LT_SYNC_MAX_MS = SyncCamera.LT_TIMEOUT_NS / 1_000_000L + 8000;

    private static String hhmm() {
        return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new java.util.Date());
    }

    /** Runs this phone's test; all = the CONTROL also starts it on every camera. dev12g: a failed test clears the
     *  values (no long frames with unchecked values). */
    // dev12k (user 2026-12-15): the test needs ~30 fps; in a dark scene the HDR+ program runs slower frames
    // (e.g. 15 fps) - the CONTROL switches all phones to 30 fps for the test and back afterwards (any light)
    static final long LT_MAX_PERIOD_NS = 40_000_000L;
    private boolean ltFast;                           // sendState: at least 30 fps while true
    private long ltFastSinceMs;

    private void runLongTest(boolean all) {
        long now = SystemClock.elapsedRealtime();
        if (all && master != null && !ltFast && master.periodNs > LT_MAX_PERIOD_NS) {
            ltFast = true;
            ltFastSinceMs = now;
            syncTestUntilMs = now + LT_SYNC_MAX_MS + 15_000;
            sendState(master.running, master.align);
            LongCal.status = String.format(Locale.US, "running: frame time %.1f ms -> 30 fps for the test ...",
                    master.periodNs / 1e6);
            longCalTick();
            ui.postDelayed(this::ltWait, 500);
            return;
        }
        syncTestUntilMs = now + (LT_SYNC_MAX_MS);   // dev12j: SYNC shows TEST
        if (all && master != null) {
            master.longTestSeq++;
            if (master.running && !standby) sendState(true, master.align);
        }
        if (syncCamera == null) {
            LongCal.status = "no camera on this phone";
            if (ltFast) ui.postDelayed(this::ltRestore, LT_SYNC_MAX_MS);   // the cameras' tests: at most this long
            return;
        }
        String why = syncCamera.startLongTest(this, (cal, msg) -> {
            syncTestUntilMs = SystemClock.elapsedRealtime() + 6000;        // dev12j: ~4 s to get back in step
            if (ltFast) {                                // dev12k: the cameras finish a moment later, then back
                syncTestUntilMs = SystemClock.elapsedRealtime() + 12_000;
                ui.postDelayed(this::ltRestore, 5000);
            }
            LongCal.save(cal, (cal != null ? "measured " : "TEST FAILED (values cleared) ") + hhmm() + ": " + msg);
            ui.post(() -> {
                longCalTick();
                if (cal != null) showNote("Long-frame test: passed");
                else showRedNote("Long-frame test FAILED on this phone - see SYSTEM > Long-frame test");
            });
        });
        if (why != null) {
            syncTestUntilMs = 0;
            if (ltFast) ltRestore();
        }
        LongCal.status = why == null ? "running (about 25 s, keep the phones still) ..." : "not run: " + why;
        if (why != null) showRedNote("Long-frame test not run: " + why);
        longCalTick();
    }

    /** The SYSTEM label (this phone + the cameras) and the fields when the values changed (not while typing). */
    // dev12g (#3, #4, #5): problems of the bursts on the screens
    private String alertSeen = "";
    private final java.util.Map<String, String> camAlertSeen = new java.util.HashMap<>();
    private String longOffShown = "";
    private long longOffMs;

    private void alertTick() {
        StringBuilder red = new StringBuilder();
        String a = PhotoBurst.alert;                     // this phone's own
        if (!a.equals(alertSeen)) {
            alertSeen = a;
            String t = PhotoBurst.alertText(a);
            if (t != null) red.append(t);
        }
        if (master != null) {
            for (MasterNode.ClientInfo ci : master.clients.values()) {
                String ca = master.camAlerts.get(ci.id);
                if (ca == null || ca.equals("-")) {
                    camAlertSeen.put(ci.id, "-");
                    continue;
                }
                String seen = camAlertSeen.put(ci.id, ca);
                if (seen == null || seen.equals(ca)) continue;   // first sight after a start: an old one
                int k = ca.indexOf('^');
                if (k < 0) continue;
                if (red.length() > 0) red.append('\n');
                red.append(ci.name).append(": ").append(ca.substring(k + 1).replace('^', '\n'));
            }
        }
        if (red.length() > 0) {
            showRedNote(red.toString());
            ui.removeCallbacks(hideNote);
            ui.postDelayed(hideNote, 10000);
            return;
        }
        // CONTROL: HDR+ selected but the long frames are off until every phone passed the Long-frame test
        if (master == null) return;
        String w = plusActive() && longCalAll() == null
                ? "HDR+ long frames off: Long-frame test needed on " + longCalWhy : "";
        long now = SystemClock.uptimeMillis();
        if (!w.isEmpty() && (!w.equals(longOffShown) || now - longOffMs > 60_000)) {
            longOffMs = now;
            showWarnNote(w);
        }
        longOffShown = w;
    }

    private void longCalTick() {
        alertTick();
        if (longCalLabel == null) return;
        LongCal c = LongCal.own;
        String st = LongCal.status == null ? "" : LongCal.status;
        StringBuilder sb = new StringBuilder();
        if (syncCamera != null) sb.append("This phone: ").append(c == null ? "test needed" : "ok (latency " + c.lat + ")");
        if (master != null) {
            for (MasterNode.ClientInfo ci : master.clients.values()) {
                if (ci.lost) continue;
                LongCal lc = LongCal.parse(LongCal.cams.get(ci.id));
                sb.append(sb.length() > 0 ? "\n" : "").append(ci.name).append(": ")
                        .append(lc == null ? "test needed" : "ok (latency " + lc.lat + ")");
            }
        }
        LongAgg la = longCalAll();
        sb.append(sb.length() > 0 ? "\n" : "").append(la != null ? "HDR+ long frames ON" : "HDR+ long frames OFF");
        // why this phone has no values (failed test, guard, reset), small
        if (c == null && !st.startsWith("running") && !st.startsWith("not tested")) {
            int cut = st.indexOf(" | ");                 // dev12n: the reason only (details in Info/longtest_*.csv)
            sb.append("\n").append(cut > 0 ? st.substring(0, cut) : st);
        }
        String t = sb.toString();
        if (!t.contentEquals(longCalLabel.getText())) longCalLabel.setText(t);
        // the result line
        String r;
        int col;
        if (st.startsWith("running")) {
            r = "RUNNING - keep the phones still";
            col = 0xFFFFFFFF;
        } else if (la != null) {
            r = "\u2714 PASSED" + (st.startsWith("measured ") && st.length() >= 25 ? " " + st.substring(20, 25) : "");
            col = 0xFF66BB6A;
        } else if (c == null && st.startsWith("TEST FAILED")) {
            r = "\u2718 FAILED" + (st.length() >= 45 ? " " + st.substring(40, 45) : "");
            col = 0xFFEF5350;
        } else {
            r = "\u2718 TEST NEEDED" + (longCalWhy.isEmpty() || longCalWhy.equals("no camera") ? "" : " on " + longCalWhy);
            col = 0xFFEF5350;
        }
        if (!r.contentEquals(longCalResult.getText())) longCalResult.setText(r);
        longCalResult.setTextColor(col);
    }

    private void tsOffsetRow(LinearLayout page) {
        tsOffsetEdit = field(fieldRow(page), "Timestamp offset ms", fmtMs(tsOffsetNs));
        hint(page, "This phone only. + = its pictures are really later than its timestamps say. Only for pairs of "
                + "different models, measured with a fast LED or a rotating display (e.g. Beam Pro with Pixel 8a: "
                + "5.6 ms). 0 for two phones of the same model.");
        tsOffsetLabel = new TextView(this);
        tsOffsetLabel.setText(tsOffsetLabelText());
        tsOffsetLabel.setTextSize(12);
        tsOffsetLabel.setTextColor(0xFFB0B0B0);
        page.addView(tsOffsetLabel);
    }

    private static String fmtMs(long ns) {
        return ns == 0 ? "0" : String.format(Locale.US, "%.1f", ns / 1e6);
    }

    private void savePhotoPrefs() {
        saveTsOffset();
        saveSoundOffset();
        saveLevelOffsets();                                 // V0.206 dev01
        if (master == null || App.resetting) return;
        getSharedPreferences("master", MODE_PRIVATE).edit()
                .putBoolean("cbr", master.cbr)
                .putInt("previewW", master.previewW)
                .putBoolean("fillLost", master.fillLost)
                .putInt("syncCtrl108", master.syncCtrl)
                .putFloat("piKp", (float) master.piKp)
                .putFloat("piKi", (float) master.piKi)
                .putFloat("uiMin", (float) master.uiMinUs)
                .putFloat("uiMax", (float) master.uiMaxUs)
                .putFloat("qUs", (float) master.qUs)
                .putFloat("rateWin", (float) master.rateWinS)
                .putBoolean("tlOn", tlOn)
                .putBoolean("hwKeys", hwKeys)
                .putBoolean("frontOff", master.frontOff)
                .putInt("tlAe", tlAeMode)
                .putString("tlInterval", tlIntervalEdit != null ? tlIntervalEdit.getText().toString() : "5")
                .putString("tlFrames", tlFramesEdit != null ? tlFramesEdit.getText().toString() : "300")
                .putBoolean("photoMode", master.photoMode)
                .putInt("photoFormat", master.photoFormat)
                .putInt("photoAspect", master.photoAspect)
                .putInt("hdrMode", master.hdrMode)
                .putInt("hdrMax", hdrMaxFrames)
                .putString("plusMax", plusMaxEdit != null ? plusMaxEdit.getText().toString() : String.valueOf(PLUS_MAX))
                .putInt("plusIn", plusInIdx)                                   // V0.203 dev07
                .putInt("plusNight", plusNightIdx)
                .putString("oisGain", oisEdit != null ? oisEdit.getText().toString() : fmtDiv(OIS_GAIN))   // dev07
                .putString("plusInIso", plusInIsoEdit != null ? plusInIsoEdit.getText().toString() : "400")
                .putString("plusNightIso", plusNightIsoEdit != null ? plusNightIsoEdit.getText().toString() : "800")
                .putInt("brightness", master.brightness)
                .putBoolean("brightV2", true)
                .putBoolean("natural", master.natural)
                .putInt("slowest", slowest)
                .putInt("jpegSlow", singleSlowest)                             // dev08
                .putString("jpegIso", singleIsoEdit != null ? singleIsoEdit.getText().toString() : "400")
                .putString("selfTimer", selfTimerEdit != null ? selfTimerEdit.getText().toString() : "0")   // dev11
                .putString("asymUs", asymEdit != null ? asymEdit.getText().toString() : "")    // dev11 (#57)
                .putBoolean("saveDng", saveDng)
                .putBoolean("jpegLearn", jpegLearnOn)                          // dev09
                .putString("longIso", longIsoEdit != null ? longIsoEdit.getText().toString() : "800")
                .putBoolean("keepBurstFrames", master.keepBurstFrames)
                .putBoolean("dngCompress", master.dngCompress)                 // V0.209 dev01 (#69)
                .putBoolean("appJpeg", master.appJpeg)
                .putInt("jpegQuality", master.jpegQuality)
                .putInt("sharpLevel", master.sharpLevel)
                .putInt("lightColour", master.lightColour)                     // V0.205 dev05
                .putBoolean("leveller", master.leveller)                       // V0.206 dev01
                .putBoolean("levelLine", master.levelLine).putBoolean("levelDashed", master.levelDashed)   // dev05
                .putInt("clarityLevel", master.clarityLevel)
                .putInt("gpuMode", master.gpuMode)
                .putInt("flicker", flicker)
                .putBoolean("sameBrightness", sameBrightness)
                .putInt("astroTime", astroSeconds)
                .putInt("astroWb", astroWb)
                .putInt("astroStep", astroStepIdx)
                .putString("aeClip", aeClipEdit != null ? aeClipEdit.getText().toString() : "0.1")
                .putString("standbyS", standbyEdit != null ? standbyEdit.getText().toString() : "120")
                .putBoolean("standbyV2", true)
                .apply();
    }

    /** Labels of the photo setting tiles (the selected format is marked). */
    private void refreshPhotoButtons() {
        if (master == null) return;
        if (fmtButtons != null) {
            for (int i = 0; i < fmtButtons.length; i++) {
                String name = i == 3 ? burstLabel() : PhotoCapture.FORMATS[i];
                fmtButtons[i].setText((i == master.photoFormat ? "\u2713 " : "") + name);
            }
        }
        if (keepButton != null) keepButton.setText("Save burst single DNGs: " + (master.keepBurstFrames ? "ON" : "OFF"));
        if (slowButton != null) slowButton.setText("Slowest shutter: " + slowestText());
        if (motionButton != null) motionButton.setText("Movement: " + (master.natural ? "natural blur" : "sharp"));
        if (brightButton != null) brightButton.setText("Brightness: " + (master.brightness == 1 ? "bright" : "night look"));
        if (jpegQButton != null) jpegQButton.setText("JPEG quality: " + master.jpegQuality);
        if (sharpButton != null) sharpButton.setText("Sharpening: " + MergeCore.SHARP_NAMES[master.sharpLevel]);
        if (astroButton != null) astroButton.setText("Astro: " + astroSeconds / 60 + " min");
        if (astroWbButton != null) astroWbButton.setText("Astro WB: " + ASTRO_WB[astroWb]);
        if (appJpegButton != null) appJpegButton.setText(master.appJpeg ? "Photo JPEG: app (from full-res YUV)" : "Photo JPEG: camera");
        refreshSettings();
    }

    /** The HDR burst tile / chip name with its long-frame mode. */
    String burstLabel() {
        if (master == null) return "HDR";
        if (master.hdrMode == PhotoBurst.MODE_ASTRO) return "Astro";
        if (master.hdrMode == PhotoBurst.MODE_PLUS) return "HDR+";
        return "HDR ≤" + hdrMaxFrames;
    }

    // ---- HDR plan (master): longer frames for the dark parts, from the fast frame's RAW statistics

    static final double DARK_TARGET = 0.04;   // dark-half level in the longest frame (lamp test: 1/31 s ISO 201 good)
    // HDR: at most 3 EV between the exposures (2026-11-17, was 4 EV: the noise jumps x4.2 where a longer
    // frame reaches its clip limit, x2.9 with 3 EV); the user limits the number of longer frames
    // (hdrMaxFrames 1..3 = at most 3 / 6 / 9 EV) - "up to 1" replaces the old 2-frame mode (5 EV)
    static final double MAX_STEP = 8;
    static final int NIGHT_MAX = Integer.getInteger("nightMax", 15);   // averaging frames in dark scenes
    // NOISE RULE (item 19, 2026-11-18): the ISO the scene needs at the longest exposure (last AE) / this
    // = the number of frames to average (noise of N frames at ISO x ~ one frame at ISO x / N); a flat
    // dim room at ISO 1848 (#54) gets ~9 frames, ISO 400 two, daylight one
    static final double NIGHT_ISO = 200;

    private int noiseFrames() {
        if (aeIsoNeed <= 0) return 1;
        return (int) Math.max(1, Math.min(NIGHT_MAX, Math.ceil(aeIsoNeed / NIGHT_ISO - 0.3)));
    }

    /** HDR mode used for the burst: the night mode of JPEG / RAW uses Auto. */
    private int effHdrMode() {
        return master.effHdrMode();
    }

    /** After AE / a format change: JPEG and RAW switch to the night mode (averaging burst) when too dark. */
    private void updateNight() {
        int was = master.nightOut;
        boolean wasSingle = singleFrame();
        double eiWas = master.exposureNs / 1e6 * master.iso;
        // Night only when the user switched it on, and then only when the light is short at the limits
        master.nightOut = master.photoMode && master.photoFormat < 3 && nightOn && singleShortEv() > 0.1
                && noiseFrames() >= 2 ? master.photoFormat : -1;
        if (was != master.nightOut) {
            master.lookChanged(master.nightOut >= 0
                    ? String.format(Locale.US, "too dark for one frame (ISO %.0f needed): %s Night - %d frames averaged",
                    aeIsoNeed, PhotoCapture.FORMATS[master.photoFormat], noiseFrames())
                    : "normal " + PhotoCapture.FORMATS[master.photoFormat]);
        }
        // the exposure limits changed (single photo: shutter limit + ISO 3200; Night / HDR: frame time +
        // Max ISO): the same light with the new limits - a single photo gets all the light the scene needs
        boolean single = singleFrame();
        if (single != wasSingle && !aeRunning && master.exposureNs > 0) {
            setLight(single && aeIsoNeed > 0 ? aeIsoNeed * maxExposureMs() : eiWas);
        }
    }
    // astro light frames (between the short reference and the long frames): steps of at most 4 / 3 /
    // 1.5 EV (setting; item 7 test 2026-11-17: the lamp glows were stitched from frames 8x apart)
    static final double[] ASTRO_STEPS = {16, 8, 2.83};
    static final String[] ASTRO_STEP_NAMES = {"4 EV", "3 EV", "1.5 EV"};
    private int astroStepIdx = 1;
    private int hdrMaxFrames = 3;
    // HDR+ frames (#63): user's Max frames (default and limit PLUS_MAX = the Night limit: memory, ring)
    static final int PLUS_MIN = 3, PLUS_MAX = 15;
    private EditText plusMaxEdit;

    private int plusMaxFrames() {
        return (int) Math.max(PLUS_MIN, Math.min(PLUS_MAX, parse(plusMaxEdit, PLUS_MAX)));
    }

    // ---- V0.203 dev07 (#63 option A phase 1, user 2026-12-10): HDR+ exposure program + night frames ----
    // Daylight: shutter first at ISO 50 up to the Indoor shutter; Indoor: ISO up to the Indoor ISO (stream stays
    // ~30 fps); low light: shutter AND ISO together, linear in EV, both reach the Night limits at the same time;
    // darker: Night shutter + Night ISO, the image darker (light rule). The stream's frame time follows the
    // shutter in steps (only at the end of an AE): one re-sync per step change.
    static final String[] PLUS_IN_NAMES = {"1/125 s", "1/60 s", "1/31 s"};
    static final double[] PLUS_IN_MS = {8.0, 1000.0 / 60, 1000.0 / 31};
    static final String[] PLUS_NIGHT_NAMES = {"1/31 s", "1/15 s", "1/8 s", "1/4 s", "1/3 s"};
    static final double[] PLUS_NIGHT_MS = {1000.0 / 31, 1000.0 / 15, 125, 250, 1000.0 / 3};
    static final long[] NIGHT_STEPS_NS = {66_666_667L, 125_000_000L, 250_000_000L, 333_333_333L};
    static final int PLUS_MEASURE_ISO = 6400;        // AE measuring limit (the night frames come at the end)
    static final double PLUS_MAX_CAPTURE_S = 3.0;     // HDR+ frames: at most 3 s of light (user, like Google)
    private int plusInIdx = 2, plusNightIdx = 3;
    private EditText plusInIsoEdit, plusNightIsoEdit;
    private long nightPeriodNs;                       // > 0: HDR+ night frame time (overrides the fps field)
    private double aeFinalLight;                      // exposure ms x ISO the finished AE asks for (0 = none)

    private double plusInIso() {
        return Math.max(50, Math.min(PLUS_MEASURE_ISO, parse(plusInIsoEdit, 400)));
    }

    private double plusNightIso() {
        return Math.max(plusInIso(), Math.min(PLUS_MEASURE_ISO, parse(plusNightIsoEdit, 800)));
    }

    /** {exposure ms, ISO} for a light need (exposure ms x ISO); the ISO beyond the Night limits = need / exposure. */
    private double[] plusProgram(double ei) {
        double s1 = PLUS_IN_MS[plusInIdx], s2 = Math.max(s1, PLUS_NIGHT_MS[plusNightIdx]);
        double i1 = plusInIso(), i2 = plusNightIso();
        if (ei <= s1 * 50) return new double[]{Math.max(0.125, ei / 50), 50};
        if (ei <= s1 * i1) return new double[]{s1, ei / s1};
        // V0.208 dev03 (fix A, user 2026-12-13: #150/#151 got no long frames - the 1/12 s stream had 125 ms
        // periods, the long block needs the measured ~33.5 ms grid): with long frames possible the shutter
        // stays at the Indoor shutter (stream ~30 fps), the ISO rises up to the Night ISO (cap in
        // applyPlusProgram), beyond it the short frames are darker and the long block brings the light
        if (plusActive() && longCalAll() != null) return new double[]{s1, ei / s1};   // dev12: every phone tested
        double ls = Math.log(s2 / s1), li = Math.log(i2 / i1), lt = ls + li;
        double l = Math.log(ei / (s1 * i1));
        if (lt <= 1e-9 || l >= lt) return new double[]{s2, ei / s2};
        double f = l / lt;
        double e = s1 * Math.exp(f * ls);
        return new double[]{e, ei / e};
    }

    /** The user's frame time (fps field). */
    private long userPeriodNs() {
        return Math.round(1e9 / Math.max(1, Math.min(60, parse(fpsEdit, 30))));
    }

    /** Frame time for an exposure: the shortest step that holds it; a shorter step than now only with room
     *  (exposure <= 80 % of it: no flapping). */
    private long plusPeriodFor(double expMs) {
        long base = userPeriodNs(), m = SyncCamera.EXPOSURE_MARGIN_NS;
        long want = NIGHT_STEPS_NS[NIGHT_STEPS_NS.length - 1];
        // fits = up to the frame time itself (the exposure is then trimmed to frame - margin: 1/4 s -> 248.8 ms)
        if (expMs * 1e6 <= base) want = base;
        else for (long p : NIGHT_STEPS_NS) if (p > base && expMs * 1e6 <= p) { want = p; break; }
        long cur = master.periodNs;
        // dev07b: only between NIGHT steps - back to the normal frame time whenever the exposure fits it (dev07
        // kept 1/4 s frames for a 1/31 s exposure: 32 ms > 80 % of 33.6 ms)
        if (want < cur && want > base && expMs * 1e6 > 0.8 * (want - m)) want = cur;
        return want;
    }

    // V0.205 dev01 (item 1, user 2026-12-12: "it is impossible to focus now"): after AE in Astro the PREVIEW gets
    // the HDR+ program (up to 1/4 s frames at the Night ISO, ~8x brighter than 1/31 s) so that focusing works.
    // The Astro plan keeps its own base (ANCHOR) = what the AE gave before: exposure up to the normal frame time,
    // ISO up to Max ISO (#113: 1/31 s ISO 800) - the shortest light frames stay as short as before
    private long astroAnchorNs, astroProgNs;
    private int astroAnchorIso, astroProgIso;

    private String applyAstroPreview(double fl) {
        double normMax = flickerFloor((userPeriodNs() - SyncCamera.EXPOSURE_MARGIN_NS) / 1e6);
        double e0 = Math.min(Math.max(0.125, fl / 50), normMax);
        double i0 = Math.max(50, Math.min(aeIsoCap(), fl / e0));
        astroAnchorNs = Math.round(e0 * 1e6);
        astroAnchorIso = (int) Math.round(i0);
        String s = applyPlusProgram(fl);
        astroProgNs = master.exposureNs;
        astroProgIso = master.iso;
        return s + String.format(Locale.US, "; Astro plan base %s ISO %d", exposureText(astroAnchorNs), astroAnchorIso);
    }

    /** End of an AE in HDR+: the program's exposure / ISO, the frame time for it (all phones). */
    private String applyPlusProgram(double ei) {
        double[] pe = program(ei);
        double e = pe[0], iso = Math.min(pe[1], programIsoMax());
        long p = plusPeriodFor(e);
        double fm = flickerFloor((p - SyncCamera.EXPOSURE_MARGIN_NS) / 1e6);
        if (e > fm) e = fm;
        double[] fr = flickerRound(e, iso, fm, 50, Math.max(iso, programIsoMax()));
        e = fr[0];
        iso = Math.max(50, fr[1]);
        double shortEv = Math.max(0, Math.log(ei / (e * iso)) / Math.log(2));
        plusPreviewGain = Math.min(PREVIEW_GAIN_MAX, Math.pow(2, shortEv));   // dev12l: the light the AE wanted
        long old = master.periodNs;
        nightPeriodNs = p == userPeriodNs() ? 0 : p;
        expEdit.setText(String.format(Locale.US, "%.3f", e));
        isoEdit.setText(String.valueOf(Math.round(iso)));
        sendState(true, master.align);
        String s = String.format(Locale.US, "%s: %s ISO %d", plusActive() ? "HDR+" : astroSelected()
                ? "Astro preview (for focusing)" : "JPEG", exposureText(Math.round(e * 1e6)), Math.round(iso));
        if (shortEv >= 0.1 && !astroSelected()) s += String.format(Locale.US, plusActive() ? " (light short %.1f EV: darker image, more frames)"
                : " (light short %.1f EV: darker photo)", shortEv);
        aeFramesChanged = p != old;                      // dev12m: the one-line note says so
        if (p != old) s += String.format(Locale.US, ", frames %s - synchronising", p == userPeriodNs()
                ? "normal" : "1/" + Math.round(1e9 / p) + " s");
        return s;
    }
    private int slowest;                      // 0 longest (frame time - margin), 1 = 1/60 s, 2 = 1/125 s
    private Button slowButton, motionButton, brightButton, astroButton;
    private int astroSeconds = 60;                 // astro series: 60 or 120 s of long frames
    static final int ASTRO_MAX_FRAMES = 16;
    // astro white balance (user choice, 2026-11-16: "neutral sky" default): the camera's own presets,
    // so every phone uses its correct values for that light (also different models); "auto" = shared
    static final String[] ASTRO_WB = {"neutral sky", "warm", "daylight", "auto (shared)"};
    static final int[] ASTRO_WB_PRESET = {android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT,
            android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT,
            android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT, 0};
    private int astroWb = 0;
    private Button astroWbButton;

    /** Astro with a fixed white balance preset (not "auto"). */
    private boolean astroPresetWb() {
        return master != null && master.photoFormat == 3 && master.hdrMode == PhotoBurst.MODE_ASTRO
                && ASTRO_WB_PRESET[astroWb] != 0;
    }

    private void applyAstroWb() {
        master.wbMode = SyncCamera.WB_PRESET;
        master.awbPreset = ASTRO_WB_PRESET[astroWb];
        master.lookChanged("astro WB: " + ASTRO_WB[astroWb]);
    }
    private EditText longIsoEdit;
    private String planText = "";

    private long slowestNs() {
        long frameMax = master.periodNs - SyncCamera.EXPOSURE_MARGIN_NS;
        return slowest == 1 ? Math.min(frameMax, 16_666_667L) : slowest == 2 ? Math.min(frameMax, 8_000_000L) : frameMax;
    }

    private String slowestText() {
        if (master == null) return "longest";
        long ns = slowestNs();
        return (slowest == 0 ? "longest " : "") + String.format(Locale.US, "1/%.0f s", 1e9 / ns);
    }

    /**
     * The plan of longer frames for the current scene ("exp:iso;..." or "-"), also sets planText.
     * Light needed: the dark half of the fast frame (8x8 block means) up to DARK_TARGET; per frame
     * exposure first (up to the slowest shutter), then ISO (up to the max). Auto: steps of at most
     * 4 EV (one frame per step); the longest frame twice when its ISO is high (less noise).
     */
    private String computeHdrPlan() {
        planText = "";
        int hm = effHdrMode();
        // CONTROL only (no camera of its own, 2026-11-24: Night / HDR plan was always empty): the plan from the
        // camera phones' measurements; astro still needs the own camera's histogram
        if (master.effFormat() != 3 || hm == PhotoBurst.MODE_SINGLE || (syncCamera == null && hm == PhotoBurst.MODE_ASTRO)) {
            return "-";
        }
        if (hm == PhotoBurst.MODE_ASTRO) return computeAstroPlan();
        float dark = jointRawDark();                    // joint: the darkest phone
        long e0 = Math.min(master.exposureNs, master.periodNs - SyncCamera.EXPOSURE_MARGIN_NS);
        int i0 = master.iso;
        // (no RAW statistics yet, e.g. right after the night switch: no contrast frames, the noise
        // rule still applies)
        double need = Float.isNaN(dark) || master.nightOut >= 0 ? 1 : DARK_TARGET / Math.max(dark, 1e-5);
        int nNoise = noiseFrames();
        StringBuilder dbg = new StringBuilder();       // DEVELOPMENT (dev02): why this plan
        dbg.append(String.format(Locale.US, "own dark %.5f, light %.0f (exp %d x ISO %d)",
                syncCamera != null ? syncCamera.rawDark : Float.NaN, master.exposureNs / 1e6 * master.iso,
                master.exposureNs, master.iso));
        for (MasterNode.ClientInfo c : aeClients()) {
            dbg.append(String.format(Locale.US, "; %s dark %.5f at light %.0f -> %.5f", c.name, c.rawDark,
                    c.aeLight / 1e6, c.aeLight > 0 ? c.rawDark * master.exposureNs * (double) master.iso / c.aeLight
                            : Double.NaN));
        }
        dbg.append(String.format(Locale.US, "; joint dark %.5f -> need x%.2f; noise frames %d (ISO need %.0f); night %d",
                dark, need, nNoise, aeIsoNeed, master.nightOut));
        PhotoBurst.planDebug = dbg.toString();
        if (hm == PhotoBurst.MODE_PLUS) return plusPlan(e0, i0, need, nNoise);
        if (need < 2) {
            if (nNoise >= 2) {
                // NOISE RULE (item 19): a dim but flat scene - N frames like the reference, averaged
                StringBuilder pl = new StringBuilder();
                for (int k = 1; k < nNoise; k++) {
                    if (pl.length() > 0) pl.append(';');
                    pl.append(e0).append(':').append(i0);
                }
                planText = String.format(Locale.US, " (x%d averaged: noise, ISO %.0f needed)", nNoise, aeIsoNeed);
                return pl.toString();
            }
            planText = " (no longer frames needed)";
            return "-";
        }
        // (the old "longest frame twice" now counts against the user's limit of longer frames)
        int isoMax = (int) Math.max(i0, parse(longIsoEdit, 800));
        if (camChars != null) {
            android.util.Range<Integer> r = camChars.get(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
            if (r != null) isoMax = Math.min(isoMax, r.getUpper());
        }
        long eMax = Math.max(e0, Math.round(flickerFloor(slowestNs() / 1e6) * 1e6));   // anti-flicker: whole steps
        java.util.List<Double> ratios = new java.util.ArrayList<>();
        // at most maxN longer frames, steps of at most MAX_STEP: beyond maxN steps the range is
        // limited (the shadows stay darker - the user's choice), never a bigger step
        int maxN = master.hdrMode == PhotoBurst.MODE_TWO ? 1 : Math.max(1, Math.min(3, hdrMaxFrames));
        double reach = Math.min(need, Math.pow(MAX_STEP, maxN));
        int n = reach <= MAX_STEP * 1.0001 ? 1 : (int) Math.ceil(Math.log(reach) / Math.log(MAX_STEP) - 1e-6);
        n = Math.min(maxN, n);
        for (int k = 1; k <= n; k++) ratios.add(Math.pow(reach, k / (double) n));
        StringBuilder plan = new StringBuilder(), txt = new StringBuilder();
        long lastE = -1;
        int lastI = -1;
        for (double r : ratios) {
            double light = e0 * (double) i0 * r;
            long e = Math.min(eMax, Math.max(e0, Math.round(light / i0)));
            int iso = (int) Math.max(i0, Math.min(isoMax, Math.round(light / e)));
            if (flicker > 0) {                                   // item 32: longer frames on whole steps
                double[] fr = flickerRound(e / 1e6, iso, eMax / 1e6, 50, isoMax);
                e = Math.min(eMax, Math.round(fr[0] * 1e6));
                iso = (int) Math.round(fr[1]);
            }
            if (e == lastE && iso == lastI) continue;           // limits reached: same frame again
            lastE = e;
            lastI = iso;
            if (plan.length() > 0) plan.append(';');
            plan.append(e).append(':').append(iso);
            txt.append(String.format(Locale.US, " + 1/%.0f s ISO %d", 1e9 / e, iso));
        }
        int planned = plan.length() == 0 ? 0 : plan.toString().split(";").length;
        // NIGHT FRAMES (like Google, 2026-11-17): the longest frame at its limits (frame time, max ISO)
        // and still too little light -> N frames of it, aligned and averaged (noise / sqrt(N)); N = the
        // missing light, 2..NIGHT_MAX; not counted as "extra frames" (those are for the dynamic range)
        double got = lastE > 0 ? lastE * (double) lastI / (e0 * (double) i0) : 1;
        double missing = need / Math.max(1, got);
        int nNight = 1;
        String why = "";
        PhotoBurst.planDebug += String.format(Locale.US, "; longer frames give x%.2f, missing x%.2f, eMax %d isoMax %d",
                got, missing, eMax, isoMax);
        if (hm == PhotoBurst.MODE_AUTO && lastE >= eMax && lastI >= isoMax && missing > 1.3) {
            nNight = (int) Math.max(2, Math.min(NIGHT_MAX, Math.ceil(missing)));
            why = "too dark";
        }
        if (hm == PhotoBurst.MODE_AUTO && nNoise > nNight) {           // item 19: the noise decides
            nNight = nNoise;
            why = "noise";
        }
        if (nNight >= 2 && lastE > 0) {
            for (int k = 1; k < nNight; k++) plan.append(';').append(lastE).append(':').append(lastI);
            txt.append(String.format(Locale.US, " (x%d averaged: %s)", nNight, why));
            planText = txt.toString();
            return plan.toString();
        }
        if (hm == PhotoBurst.MODE_AUTO && lastI > 400 && planned < maxN) {
            plan.append(';').append(lastE).append(':').append(lastI);   // a second long frame: less noise
            txt.append(String.format(Locale.US, " + 1/%.0f s ISO %d", 1e9 / lastE, lastI));
        }
        planText = txt.toString();
        return plan.length() == 0 ? "-" : plan.toString();
    }

    /**
     * HDR+ (#63 phase 1): N frames with the reference's exposure + ISO (the stream neighbours, slots -1, +1,
     * -2, +2 ...), N - 1 plan entries. N = the light the shadows miss (need: dark half up to DARK_TARGET,
     * averaging N frames ~ one frame with N x the light) or the noise rule, whichever is larger, at least
     * PLUS_MIN (denoising also in daylight), at most the user's Max frames.
     */
    private String plusPlan(long e0, int i0, double need, int nNoise) {
        // V0.203 dev07: at most 3 s of frames (user), and enough frames for the light rule: N x b >= 1 (the
        // brightest 0.1 % of the RAW at b of white: N frames = one exposure N x longer reaches white)
        int max = (int) Math.max(PLUS_MIN, Math.min(plusMaxFrames(), Math.floor(PLUS_MAX_CAPTURE_S * 1e9 / master.periodNs)));
        float[] rs = syncCamera != null ? syncCamera.rawStats : null;
        double b = rs != null && rs.length > 2 ? rs[2] : Double.NaN;
        int nLight = !Double.isNaN(b) && b > 1e-4 && b < MergeCore.LIGHT_WHITE ? (int) Math.ceil(MergeCore.LIGHT_WHITE / b) : 1;
        String lp = plusLongPlan(e0, i0, need, max);          // V0.207 dev06 (L1)
        if (lp != null) return lp;
        int n = (int) Math.max(PLUS_MIN, Math.min(max, Math.max(Math.max(Math.ceil(need - 0.2), nNoise), nLight)));
        StringBuilder pl = new StringBuilder();
        for (int k = 1; k < n; k++) {
            if (pl.length() > 0) pl.append(';');
            pl.append(e0).append(':').append(i0);
        }
        planText = String.format(Locale.US, " (%d frames of 1/%.0f s ISO %d; shadows need x%.1f, noise %d, white %d%s)", n,
                1e9 / e0, i0, need, nNoise, nLight, n == max && Math.max(Math.max(need, nNoise), nLight) > max
                        ? ", limit " + max + " reached" : "");
        PhotoBurst.planDebug += String.format(Locale.US, "; HDR+ %d frames (max %d)", n, max);
        return pl.toString();
    }

    // ---- V0.207 dev06 (L1, user 2026-12-13): HDR+ LONG FRAMES. When the short frames can not give the shadows their
    // light (the light rule asks for more frames than allowed) and the stream runs at normal frame time: 4 short
    // frames (the reference + 3 neighbours, for the bright parts) + a block of long frames right after them. Light
    // ratio per long frame up to 8x (exposure x ISO: the extra time first lowers the ISO to the base). Longest
    // exposure from the BLUR (V0.208 dev01, user: 3.4 deg/s x 1/4 s = 0.85 deg = ~60 px, far too much): rotation
    // RMS over the last second x exposure x pixels per degree / OIS_GAIN <= BLUR_PX. OIS_GAIN = how much the
    // optical stabilisation reduces the hand blur - a FIRST GUESS, to be measured from the logged rotation and
    // the sharpness of the saved long frames. Tripod (rotation below the gyro's still level): 1 s; handheld at
    // most 1/4 s. Budget 3 s handheld / 4 s tripod including the 7a's one extra frame per block; at most PLUS_MAX
    // frames in all. V0.208: only when every phone is a Pixel 7a (the only model measured).
    static final int PLUS_SHORT_WITH_LONG = 4;
    static final double LONG_RATIO_MIN = 2;
    static final String[] LONG_RATIO_NAMES = {"8×", "32×", "Max"};   // V0.208 dev02 TEST setting
    static final double[] LONG_RATIO_MAXES = {8, 32, Double.POSITIVE_INFINITY};
    private int longRatioIdx = 2;                               // V0.211: always Max (Long ratio setting removed)
    static final double STILL_TRIPOD_DEG = 0.5;           // deg/s median: tripod (dev04: a still tripod reads ~0.2 = gyro noise, #154; handheld >= 1.2)
    static final double BLUR_PX = 2, OIS_GAIN = 30;        // default of the SYSTEM field (dev07)
    private EditText oisEdit;                              // dev07 (user): SYSTEM "OIS factor", per phone model

    /** dev07: the user's OIS factor (SYSTEM), 1..200, default OIS_GAIN. */
    private double oisGain() {
        return Math.max(1, Math.min(200, parse(oisEdit, OIS_GAIN)));
    }
        // dev06: 30 (#158 bench: 134 ms frames at 1.3-4 deg/s show no shake blur; 10 was a guess)
    static final double LONG_TRIPOD_S = 1.0;               // handheld: the user's HDR+ Night shutter (dev01b)

    /** Pixels of the RAW image per degree (horizontal), NaN if unknown. */
    private double rawPxPerDeg() {
        if (camChars == null || syncCamera == null) return Double.NaN;
        float[] fl = camChars.get(android.hardware.camera2.CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        android.util.SizeF ps = camChars.get(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        int w = syncCamera.rawWidth();
        if (fl == null || fl.length == 0 || ps == null || w <= 0) return Double.NaN;
        double fov = Math.toDegrees(2 * Math.atan(Math.max(ps.getWidth(), ps.getHeight()) / (2.0 * fl[0])));
        return w / fov;
    }

    /** V0.208 dev12: the Long-frame tests of all phones together. */
    static final class LongAgg {
        LongCal ref;                       // this phone's (a CONTROL without camera: the first camera's)
        int latMax;
        boolean tail;
    }

    private volatile String longCalWhy = "";

    /** V0.208 dev12 (user 2026-12-14: no per-model values in the app): the Long-frame test results of this phone
     *  and every connected camera, null = one has none (longCalWhy: which). */
    private LongAgg longCalAll() {
        LongAgg a = new LongAgg();
        if (syncCamera != null) {
            if (LongCal.own == null) {
                longCalWhy = "this phone";
                return null;
            }
            a.ref = LongCal.own;
            a.latMax = LongCal.own.lat;
            a.tail = LongCal.own.tail;
        }
        if (master != null) {
            for (MasterNode.ClientInfo c : master.clients.values()) {
                if (c.lost) continue;
                LongCal lc = LongCal.parse(LongCal.cams.get(c.id));
                if (lc == null) {
                    longCalWhy = String.valueOf(c.name);
                    return null;
                }
                if (a.ref == null) a.ref = lc;
                a.latMax = Math.max(a.latMax, lc.lat);
                a.tail |= lc.tail;
            }
        }
        if (a.ref == null) {
            longCalWhy = "no camera";
            return null;
        }
        return a;
    }
    static final double LONG_BUDGET_HAND_S = 3.0, LONG_BUDGET_TRIPOD_S = 8.0;   // dev04 (user): tripod 8 s

    /** dev03: no long block - the reason goes to plan_debug (info file); null. */
    private static String longOff(String why) {
        PhotoBurst.planDebug += "; HDR+ long block off: " + why;
        return null;
    }

    /** The HDR+ plan with a long block ("e0:i0" x 3, then "exp:iso" or "-k:iso" = k periods), or null. */
    private String plusLongPlan(long e0, int i0, double need, int maxShort) {
        long p = master.periodNs;
        // dev03: the reason in the info file when there is no long block (#150/#151 were silent)
        LongAgg la = longCalAll();
        if (la == null) return longOff("no Long-frame test on " + longCalWhy + " (SYSTEM > Long-frame test)");
        LongCal lm = la.ref;
        if (p > 40_000_000L) return longOff(String.format(Locale.US, "stream period %.1f ms > 40 ms (press AE again)", p / 1e6));
        if (Math.ceil(need - 0.2) <= maxShort) return longOff(String.format(Locale.US, "shadows need x%.1f, short frames enough", need));
        double ratio = Math.min(LONG_RATIO_MAXES[longRatioIdx], need);
        if (ratio < LONG_RATIO_MIN) return longOff(String.format(Locale.US, "ratio %.1f < %.0f", ratio, LONG_RATIO_MIN));
        double rot = Stillness.I.lastSecondMedian();         // dev01b: median (RMS logged)
        double rotRms = Stillness.I.lastSecond();
        double handS = PLUS_NIGHT_MS[plusNightIdx] / 1000.0;  // dev01b (user): the HDR+ Night shutter + Night ISO
        long one = p - SyncCamera.EXPOSURE_MARGIN_NS;
        double rotDeg = Math.toDegrees(rot), ppd = rawPxPerDeg();
        boolean tripod = !Double.isNaN(rot) && rotDeg < STILL_TRIPOD_DEG;
        double blurS = Double.isNaN(ppd) || Double.isNaN(rot) ? one / 1e9 : BLUR_PX * oisGain() / (Math.max(rotDeg, 1e-3) * ppd);
        double limS = tripod ? LONG_TRIPOD_S : Math.max(one / 1e9, Math.min(handS, blurS));
        int isoMax = (int) Math.max(i0, Math.round(plusNightIso())), isoBase = 50;
        if (camChars != null) {
            android.util.Range<Integer> r = camChars.get(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
            if (r != null) {
                isoMax = Math.min(isoMax, r.getUpper());
                isoBase = r.getLower();
            }
        }
        double light = ratio * e0 * (double) i0;                 // ns x ISO per long frame
        double eWant = Math.min(limS * 1e9, light / isoBase);    // the longest time first, down to the base ISO
        long entry;
        double eAct;
        int k = (int) Math.floor(lm.lengthNs(eWant) / p);           // dev12g: the length table
        if (eWant <= one || k < 2) {
            eAct = Math.max(e0, Math.min(one, eWant));
            entry = Math.round(eAct);
            k = 1;
        } else {
            eAct = lm.exposureNs(k, p);
            entry = -k;                                           // each phone: k x its real period - overhead
        }
        // dev02: "Max" = as long as allowed at the short frames' ISO (raising the ISO adds no light, only clips more)
        int isoTop = Double.isInfinite(LONG_RATIO_MAXES[longRatioIdx]) ? Math.max(isoBase, i0) : isoMax;
        int iso = (int) Math.max(isoBase, Math.min(isoTop, Math.round(light / eAct)));
        double got = eAct * iso / (e0 * (double) i0);
        if (got < LONG_RATIO_MIN) return longOff(String.format(Locale.US, "long frame only x%.1f (%s, limit %.3f s)",
                got, tripod ? "tripod" : "handheld", limS));
        // dev02 (user: less noise): the whole budget, at most PLUS_MAX - 4 long frames (dev01: ceil(need / got))
        int nL = PLUS_MAX - PLUS_SHORT_WITH_LONG;
        double budget = (tripod ? LONG_BUDGET_TRIPOD_S : LONG_BUDGET_HAND_S) * 1e9;
        // a block of n long frames costs (n + 1) k periods with a tail (the frame after it is stretched too: 7a,
        // Pixel 4), n k without (Pixel 10 Pro); dev12: any phone's Long-frame test with a tail
        int nB = k >= 2 ? (int) Math.floor(budget / (k * (double) p)) - (la.tail ? 1 : 0) : (int) Math.floor(budget / p);
        nL = Math.max(1, Math.min(nL, nB));
        StringBuilder pl = new StringBuilder();
        for (int j = 1; j < PLUS_SHORT_WITH_LONG; j++) {
            if (pl.length() > 0) pl.append(';');
            pl.append(e0).append(':').append(i0);
        }
        for (int j = 0; j < nL; j++) pl.append(';').append(entry).append(':').append(iso);
        String still = Double.isNaN(rot) ? "no gyroscope" : String.format(Locale.US,
                "%s, rotation median %.2f / RMS %.2f deg/s, %.1f px/deg, OIS x%.0f, blur limit %.3f s, Night shutter %.3f s, Night ISO %d",
                tripod ? "tripod" : "handheld", rotDeg, Math.toDegrees(rotRms), ppd, oisGain(), blurS, handS, isoMax);
        planText = String.format(Locale.US, " (%d frames of 1/%.0f s ISO %d + %d long of 1/%.1f s ISO %d%s; shadows need x%.1f; %s)",
                PLUS_SHORT_WITH_LONG, 1e9 / e0, i0, nL, 1e9 / eAct, iso, k >= 2 ? " = " + k + " periods" : "", need, still);
        PhotoBurst.planDebug += String.format(Locale.US, "; HDR+ long block: %d x %.3f ms ISO %d (x%.1f each, k %d, ratio limit %s), %s",
                nL, eAct / 1e6, iso, got, k, LONG_RATIO_NAMES[longRatioIdx], still);
        return pl.toString();
    }

    static final double ASTRO_SKY_MAX = 0.12;      // median of a long frame at most this (moon, city light)

    /**
     * Astro series (tripod): long frames of up to 16 s (each phone clamps to its own maximum) for
     * the set time (1 or 2 min), at the ISO where the sensor's read noise reaches its floor (dark-frame
     * test 2026-11-16: Pixel 7a 800, Pixel 4 400; at most the max-ISO setting), lowered when the
     * long frame's median would exceed ASTRO_SKY_MAX. When the long frames would clip more than the
     * allowed fraction (lights), short highlight frames follow: the current (AE) exposure and
     * steps of at most MAX_STEP up towards the long frame. Measured on the current preview RAW
     * (press AE first).
     */
    private String computeAstroPlan() {
        float med = jointRawMedian();                   // joint: the brightest sky of all phones
        float[] hist = syncCamera.rawHist;
        if (Float.isNaN(med) || hist == null) return "-";
        long e0 = Math.min(master.exposureNs, master.periodNs - SyncCamera.EXPOSURE_MARGIN_NS);
        int i0 = master.iso;
        long eL = 16_000_000_000L;
        int isoMin = 50;
        if (camChars != null) {
            android.util.Range<Long> er = camChars.get(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
            if (er != null) eL = Math.min(eL, er.getUpper());
            android.util.Range<Integer> ir = camChars.get(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
            if (ir != null) isoMin = ir.getLower();
        }
        int iso = android.os.Build.MODEL.contains("Pixel 4") ? 400 : 800;
        iso = (int) Math.max(isoMin, Math.min(iso, parse(longIsoEdit, 800)));
        double scale = eL * (double) iso / (e0 * (double) i0);
        if (med * scale > ASTRO_SKY_MAX) {                  // bright sky: lower ISO first, then exposure
            double f = ASTRO_SKY_MAX / (med * scale);
            int iso2 = (int) Math.max(isoMin, Math.round(iso * f));
            f *= iso / (double) iso2;
            iso = iso2;
            if (f < 1) eL = Math.max(1_000_000_000L, Math.round(eL * f));
            scale = eL * (double) iso / (e0 * (double) i0);
        }
        // at most ASTRO_MAX_FRAMES: a camera whose longest exposure is short (Xreal Beam Pro 0.385 s, front
        // cameras 1 s) would otherwise get 60-155 frames of ~25 MB each (storage, merge time)
        int n = (int) Math.max(1, Math.min(ASTRO_MAX_FRAMES, Math.round(astroSeconds * 1e9 / eL)));
        // V0.205 dev01: the short light frames start from the AE's base (anchor), not from the brighter focusing preview
        // (the preview still measures the sky and the clipping: scale above is relative to it)
        long eA = e0;
        int iA = i0;
        if (astroAnchorNs > 0 && astroAnchorIso > 0 && master.exposureNs == astroProgNs && master.iso == astroProgIso) {
            eA = astroAnchorNs;
            iA = astroAnchorIso;
        }
        double scaleA = eL * (double) iso / (eA * (double) iA);
        StringBuilder plan = new StringBuilder();
        for (int k = 0; k < n; k++) {
            if (k > 0) plan.append(';');
            plan.append(eL).append(':').append(iso);
        }
        // lights: the fraction of the preview samples that would clip in a long frame
        double tot = 0, clip = 0;
        for (int b = 0; b < hist.length; b++) {
            tot += hist[b];
            if (b / (double) (hist.length - 1) * scale >= 0.98) clip += hist[b];
        }
        int shorts = 0;
        if (tot > 0 && clip / tot > aeClipFraction() && scaleA > 1.5) {
            int m = (int) Math.ceil(Math.log(scaleA) / Math.log(ASTRO_STEPS[astroStepIdx]) - 1e-6);
            for (int j = 0; j < m; j++) {
                double light = eA * (double) iA * Math.pow(scaleA, j / (double) m);
                long e = Math.max(100_000L, Math.round(light / iso));
                plan.append(';').append(e).append(':').append(iso);
                shorts++;
            }
        }
        planText = String.format(Locale.US, ": %d x %.1f s ISO %d%s", n, eL / 1e9, iso,
                shorts > 0 ? " + " + shorts + " short frame" + (shorts > 1 ? "s" : "") + " for lights" : "");
        return plan.toString();
    }

    /** AE: allowed clipped fraction of the image (setting in %, default 0.1 %). */
    private double aeClipFraction() {
        return aeClipEdit == null ? 0.001 : Math.max(0.0, Math.min(10.0, parse(aeClipEdit, 0.1))) / 100.0;
    }

    private void loadPhotoPrefs() {
        android.content.SharedPreferences sp = getSharedPreferences("master", MODE_PRIVATE);
        master.cbr = sp.getBoolean("cbr", false);
        master.previewW = PREVIEW_W[previewIdx(sp.getInt("previewW", 1920))];
        master.fillLost = sp.getBoolean("fillLost", false);
        // V0.108: a new key, so every phone starts with P + rate (2); classic (0) only when chosen. The test
        // values of the PI / q / rate fields (removed) are back at their defaults.
        master.syncCtrl = sp.getInt("syncCtrl108", 2) == 0 ? 0 : 2;
        master.piKp = 30;
        master.piKi = 1000;
        master.uiMinUs = -10;
        master.uiMaxUs = 10;
        master.qUs = 0;
        master.rateWinS = 30;
        tlOn = sp.getBoolean("tlOn", false);
        hwKeys = sp.getBoolean("hwKeys", false);
        master.frontOff = sp.getBoolean("frontOff", false);
        tlAeMode = Math.max(0, Math.min(2, sp.getInt("tlAe", 0)));
        if (tlIntervalEdit != null) tlIntervalEdit.setText(sp.getString("tlInterval", "5"));
        if (tlFramesEdit != null) tlFramesEdit.setText(sp.getString("tlFrames", "300"));
        master.photoMode = sp.getBoolean("photoMode", false);
        // V0.203 dev08: JPEG / HDR+ / Astro + Save DNG - saved RAW and RAW+JPEG become JPEG + DNG, HDR becomes HDR+;
        // a saved burst format kept its DNG before: Save DNG on for it (new installs: JPEG, DNG off)
        int pf = Math.max(0, Math.min(PhotoCapture.FORMATS.length - 1, sp.getInt("photoFormat", 0)));
        saveDng = sp.contains("saveDng") ? sp.getBoolean("saveDng", false) : pf != 0;
        jpegLearnOn = sp.getBoolean("jpegLearn", false);                   // dev09: experimental, default off
        master.photoFormat = pf == 3 ? 3 : saveDng ? 2 : 0;
        master.burstDng = saveDng;
        master.photoAspect = Math.max(0, Math.min(PhotoCapture.ASPECTS.length - 1, sp.getInt("photoAspect", 2)));   // V0.211: default 16:9 (user)
        master.hdrMode = Math.max(0, Math.min(PhotoBurst.MODES.length - 1, sp.getInt("hdrMode", PhotoBurst.MODE_AUTO)));
        hdrMaxFrames = Math.max(1, Math.min(3, sp.getInt("hdrMax", 3)));
        if (master.hdrMode == PhotoBurst.MODE_SINGLE) master.hdrMode = PhotoBurst.MODE_AUTO;   // "1 frame" removed
        // ASTRO is never remembered (user 2026-11-17: shots taken by mistake in astro): start in HDR
        if (master.hdrMode == PhotoBurst.MODE_ASTRO) master.hdrMode = PhotoBurst.MODE_AUTO;
        if (master.hdrMode == PhotoBurst.MODE_TWO) {                                         // -> "up to 1"
            master.hdrMode = PhotoBurst.MODE_AUTO;
            if (!sp.contains("hdrMax")) hdrMaxFrames = 1;
        }
        master.hdrMode = PhotoBurst.MODE_PLUS;               // dev08: the only burst format at the start (HDR gone)
        // "natural" is the default since 2026-11-17 (also replaces the old saved default "night look" once)
        int br = sp.getBoolean("brightV2", false) ? sp.getInt("brightness", MergeCore.BRIGHT_NATURAL)
                : (sp.getInt("brightness", 0) == MergeCore.BRIGHT_BRIGHT ? MergeCore.BRIGHT_BRIGHT : MergeCore.BRIGHT_NATURAL);
        master.brightness = br == MergeCore.BRIGHT_BRIGHT ? br : MergeCore.BRIGHT_NATURAL;   // dev08: astro natural/bright
        master.natural = false;                              // dev08: HDR bracketing gone
        slowest = Math.max(0, Math.min(2, sp.getInt("slowest", 0)));
        // dev08: new JPEG limits (default 1/31 s, ISO 400); the old "slowest" 1/31, 1/60, 1/125 s mapped once
        int oldSl = sp.getInt("singleSlowest", 0);
        singleSlowest = Math.max(0, Math.min(SINGLE_SLOW_NAMES.length - 1, sp.getInt("jpegSlow", oldSl == 1 ? 1 : oldSl == 2 ? 0 : 2)));
        if (singleIsoEdit != null) singleIsoEdit.setText(sp.getString("jpegIso", "400"));
        if (selfTimerEdit != null) selfTimerEdit.setText(sp.getString("selfTimer", "0"));   // dev11
        if (asymEdit != null) asymEdit.setText(sp.getString("asymUs", ""));   // dev11 (#57): kept across restarts
        if (plusMaxEdit != null) plusMaxEdit.setText(sp.getString("plusMax", String.valueOf(PLUS_MAX)));
        plusInIdx = Math.max(0, Math.min(PLUS_IN_NAMES.length - 1, sp.getInt("plusIn", 2)));          // V0.203 dev07
        plusNightIdx = Math.max(0, Math.min(PLUS_NIGHT_NAMES.length - 1, sp.getInt("plusNight", 3)));
        longRatioIdx = 2;                                    // V0.211: always Max (setting removed)
        if (plusInIsoEdit != null) plusInIsoEdit.setText(sp.getString("plusInIso", "400"));
        if (plusNightIsoEdit != null) plusNightIsoEdit.setText(sp.getString("plusNightIso", "800"));
        if (oisEdit != null) oisEdit.setText(sp.getString("oisGain", fmtDiv(OIS_GAIN)));   // dev07
        nightOn = false;                                     // dev08: Night of JPEG / RAW gone (HDR+)
        if (longIsoEdit != null) longIsoEdit.setText(sp.getString("longIso", "800"));
        master.keepBurstFrames = sp.getBoolean("keepBurstFrames", false);
        master.dngCompress = sp.getBoolean("dngCompress", true);       // V0.209 dev01 (#69)
        DngCompress.enabled = master.dngCompress;
        master.appJpeg = sp.getBoolean("appJpeg", false);
        astroSeconds = sp.getInt("astroTime", 60) >= 120 ? 120 : 60;
        astroWb = Math.max(0, Math.min(ASTRO_WB.length - 1, sp.getInt("astroWb", 0)));
        astroStepIdx = Math.max(0, Math.min(ASTRO_STEPS.length - 1, sp.getInt("astroStep", 1)));
        int jq = sp.getInt("jpegQuality", 95);
        master.jpegQuality = jq == 90 || jq == 100 ? jq : 95;
        master.sharpLevel = Math.max(0, Math.min(MergeCore.SHARP_NAMES.length - 1,
                sp.getInt("sharpLevel", MergeCore.SHARP_DEFAULT)));
        MergeCore.sharpLevel = master.sharpLevel;
        master.lightColour = Math.max(0, Math.min(MergeCore.LIGHT_NAMES.length - 1,
                sp.getInt("lightColour", MergeCore.LIGHT_DEFAULT)));
        MergeCore.lightColour = master.lightColour;
        master.leveller = sp.getBoolean("leveller", true);              // V0.206 dev01
        master.levelLine = sp.getBoolean("levelLine", true);           // V0.206 dev05
        master.levelDashed = sp.getBoolean("levelDashed", true);
        master.clarityLevel = Math.max(0, Math.min(MergeCore.CLARITY_NAMES.length - 1,
                sp.getInt("clarityLevel", MergeCore.CLARITY_DEFAULT)));
        MergeCore.clarityLevel = master.clarityLevel;
        master.gpuMode = Math.max(0, Math.min(MergeCore.GPU_NAMES.length - 1, sp.getInt("gpuMode", 1)));
        MergeCore.gpuMode = master.gpuMode;
        flicker = Math.max(0, Math.min(FLICKER_NAMES.length - 1, sp.getInt("flicker", 0)));
        sameBrightness = sp.getBoolean("sameBrightness", true);
        if (aeClipEdit != null) aeClipEdit.setText(sp.getString("aeClip", "0.1"));
        // the old default 30 s becomes 120 s once (V0.103); a value the user typed later is kept
        String sb = sp.getString("standbyS", "120");
        if (!sp.getBoolean("standbyV2", false) && sb.trim().equals("30")) sb = "120";
        if (standbyEdit != null) standbyEdit.setText(sb);
        refreshPhotoButtons();
    }

    /** Aspect label in the current orientation: landscape 4:3, 3:2, 16:9, 1:1 - portrait 3:4, 2:3, 9:16, 1:1. */
    private String aspectLabel(int k) {
        String a = PhotoCapture.ASPECTS[Math.max(0, Math.min(PhotoCapture.ASPECTS.length - 1, k))];
        if (!portrait || a.equals("1:1")) return a;
        String[] s = a.split(":");
        return s[1] + ":" + s[0];
    }

    private void setAspect(int k) {
        master.photoAspect = k;
        master.lookChanged("photo aspect " + PhotoCapture.ASPECTS[k]);
        savePhotoPrefs();
    }

    private TextureView buildCameraUi() {
        buildFrame();
        rightLabel("CAMERA");
        rightInfo = mono(13);
        rightInfo.setTextColor(Color.WHITE);
        rightInfo.setPadding(0, dp(12), 0, 0);
        rightCol.addView(rightInfo);
        thumb = new android.widget.ImageView(this);
        thumb.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        thumb.setOnClickListener(v -> openViewer());
        LinearLayout.LayoutParams thl = new LinearLayout.LayoutParams(dp(120), dp(68));
        thl.setMargins(0, dp(10), 0, 0);
        rightCol.addView(thumb, thl);
        rightCol.addView(new android.view.View(this), new LinearLayout.LayoutParams(1, 0, 1f));
        TextView ctl = rightLabel("controlled by CONTROL");
        ctl.setTextSize(12);
        gearButton();
        rememberLandscapeColumn();
        // V0.109: this phone's own setting (#48) - the CONTROL controls everything else
        section(settingsContent, "Sync");
        tsOffsetRow(settingsContent);
        soundRow(settingsContent);           // dev05
        section(settingsContent, "Leveller");                // V0.206 dev01: this phone's offsets
        levelOffsetRow(settingsContent);
        styleFieldRows(settingsContent);
        section(settingsContent, "Info");
        header = mono(13);
        header.setTextColor(Color.WHITE);
        settingsContent.addView(header);
        table = mono(13);
        table.setTextColor(0xFFD0D0D0);
        settingsContent.addView(table);
        resetBlock(settingsContent, false);  // V0.110 dev04
        aboutBlock(settingsContent);         // V0.109 (#49)
        // item 38: tap to focus here too; the distance goes to the CONTROL phone, which sets it for all
        previewView.setOnTouchListener((v, e) -> {
            if (settingsPanel.getVisibility() == android.view.View.VISIBLE) {
                if (e.getAction() == android.view.MotionEvent.ACTION_UP) settingsPanel.setVisibility(android.view.View.GONE);
                return true;
            }
            if (e.getAction() != android.view.MotionEvent.ACTION_UP || syncCamera == null || camera == null) return true;
            float u = e.getX() / previewView.getWidth(), w = e.getY() / previewView.getHeight();
            showFocusSquare(e.getX(), e.getY(), 0);
            syncCamera.tapFocus(u, w, displayRotationDeg(), (d, sharp) -> ui.post(() -> {
                buzz(3);
                showFocusSquare(Float.NaN, Float.NaN, sharp ? 1 : 2);
                camera.focusTapD = d;
                camera.focusTapSharp = sharp ? 1 : 0;
                camera.focusSeq = (int) (SystemClock.elapsedRealtime() & 0x3fffffff) | 1;
            }));
            return true;
        });
        return previewView;
    }

    /**
     * Sizes the preview to the aspect of the stream (whole image visible), positions the overlays
     * and rotates the camera image to the display. force = also when nothing seems to have changed.
     */
    private void relayout(boolean force) {
        if (previewArea == null) return;
        int aw = previewArea.getWidth(), ah = previewArea.getHeight();
        if (aw == 0 || ah == 0) return;
        android.util.Size ps = syncCamera != null ? syncCamera.previewSize() : null;
        boolean photo = master != null ? master.photoMode : camera != null && camera.photoMode;
        int asp = master != null ? master.photoAspect : camera != null ? camera.photoAspect : 0;
        int rot = displayRotationDeg();
        // height of the chip rows (they may wrap to another row: the layout is checked again)
        bottomBar.measure(android.view.View.MeasureSpec.makeMeasureSpec(Math.max(1, aw - dp(16)),
                android.view.View.MeasureSpec.EXACTLY), android.view.View.MeasureSpec.makeMeasureSpec(0,
                android.view.View.MeasureSpec.UNSPECIFIED));
        int barH = bottomBar.getMeasuredHeight();
        String key = aw + "x" + ah + " " + ps + " " + photo + " " + asp + " " + rot + " " + portrait + " " + barH;
        if (!force && key.equals(layoutKey)) return;
        layoutKey = key;
        // aspect of the image on the screen (portrait: the sensor image turned upright)
        double sensorAspect = ps != null ? ps.getWidth() / (double) ps.getHeight() : photo ? 4.0 / 3 : 16.0 / 9;
        double aspect = portrait ? 1 / sensorAspect : sensorAspect;
        int vh = ah, vw = (int) Math.round(ah * aspect);
        if (vw > aw) {
            vw = aw;
            vh = (int) Math.round(aw / aspect);
        }
        int x, y;
        if (portrait) {
            // full width; video at the bottom (SYNC in the strip above), photo below the SYNC strip
            x = (aw - vw) / 2;
            int strip = dp(64);
            y = photo ? Math.min(strip, ah - vh) : ah - vh;
        } else {
            x = (aw - vw) / 2;
            y = (ah - vh) / 2;
        }
        Leveller.I.rotation = rot / 90;                   // V0.206 dev01: level in the displayed image
        for (android.view.View v : new android.view.View[]{previewView, mask, levelView}) {
            android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(vw, vh);
            lp.leftMargin = x;
            lp.topMargin = y;
            v.setLayoutParams(lp);
        }
        double cropAspect = PhotoCapture.ASPECT_VALUES[Math.max(0, Math.min(3, asp))];
        mask.aspect = photo ? (portrait ? 1 / cropAspect : cropAspect) : 0;
        mask.invalidate();
        // photo and video share one layout: status on top, chips over the lower edge of the image
        // (the old left column with small vertical chips was hard to hit)
        leftCol.setVisibility(android.view.View.GONE);
        topBar.setVisibility(android.view.View.VISIBLE);
        bottomBar.setVisibility(android.view.View.VISIBLE);
        android.widget.FrameLayout.LayoutParams bl;
        // portrait photo: chips below the image - only when they fit there (CONTROL only, Beam Pro
        // 2026-11-22: the last row was hidden behind the shutter bar); else over the image's lower edge
        boolean below = y + vh + dp(8) + barH <= ah;
        if (portrait && photo && below) {
            bl = new android.widget.FrameLayout.LayoutParams(-1, -2, Gravity.TOP | Gravity.START);
            bl.setMargins(dp(8), y + vh + dp(8), dp(8), 0);
        } else {                                      // video: over the lower edge of the image
            bl = new android.widget.FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM | Gravity.START);
            bl.setMargins(dp(8), 0, dp(8), dp(8));
        }
        bottomBar.setLayoutParams(bl);
        // the leveller's difference line above the chips when they lie over the image
        levelView.bottomInset = portrait && photo && below ? 0 : Math.max(0, y + vh - (ah - dp(8) - barH));
        levelView.invalidate();
        placeStandbyButton(x, y, vh);
        if (ps != null) configureTransform(vw, vh, ps, rot);
    }

    /** Standard Camera2 TextureView transform: sensor image upright in a landscape view. */
    private void configureTransform(int vw, int vh, android.util.Size ps, int rotDeg) {
        android.graphics.Matrix m = new android.graphics.Matrix();
        android.graphics.RectF view = new android.graphics.RectF(0, 0, vw, vh);
        android.graphics.RectF buf = new android.graphics.RectF(0, 0, ps.getHeight(), ps.getWidth());
        float cx = view.centerX(), cy = view.centerY();
        if (rotDeg == 90 || rotDeg == 270) {
            buf.offset(cx - buf.centerX(), cy - buf.centerY());
            m.setRectToRect(view, buf, android.graphics.Matrix.ScaleToFit.FILL);
            float s = Math.max((float) vh / ps.getHeight(), (float) vw / ps.getWidth());
            m.postScale(s, s, cx, cy);
            m.postRotate(rotDeg - 180, cx, cy);
        } else if (rotDeg == 180) {
            m.postRotate(180, cx, cy);
        }
        previewView.setTransform(m);
    }

    /** Chips: quick view of the settings; tap = open the matching settings section. */
    private void setChips(ViewGroup parent, List<TextView> chips, List<String[]> items, boolean vertical) {
        if (chips.size() != items.size()) {
            for (TextView t : chips) parent.removeView(t);
            chips.clear();
            for (String[] it : items) {
                TextView t = chip(it[0]);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(vertical ? -1 : -2, -2);
                lp.setMargins(vertical ? 0 : dp(4), vertical ? dp(8) : 0, dp(4), 0);
                parent.addView(t, lp);
                chips.add(t);
            }
        }
        for (int i = 0; i < items.size(); i++) {
            final String[] it = items.get(i);
            TextView t = chips.get(i);
            t.setText(it[0]);
            if ("ae".equals(it[1])) {
                aeChip = t;
                t.setOnLongClickListener(v -> {           // item 22: the brightness panel without a new AE
                    showAePanel();
                    return true;
                });
            } else {
                t.setOnLongClickListener(null);
            }
            t.setOnClickListener(it[1] == null ? null : v -> {
                if (it[1].equals("aspect")) setAspect((master.photoAspect + 1) % PhotoCapture.ASPECTS.length);
                else if (SLIDERS.contains(it[1])) showSlider(it[1], v);
                else if (it[1].equals("ae")) {
                    aeByUser = true;
                    autoExposure();
                }
                else if (it[1].equals("format")) setFormatTile((formatTile() + 1) % FORMAT_TILES.length);
                else if (it[1].equals("lens")) setMasterLens(nextLens(master.lens));
                else if (it[1].equals("lensOwn")) {
                    int k = nextLens(curLens != null ? curLens.kind : Lenses.MAIN);
                    ownLens = camera != null && k == camera.lens ? -1 : k;
                }
                else openSettings(it[1]);
            });
        }
    }

    private String wbChipText() {
        if (astroPresetWb() && master.wbMode == SyncCamera.WB_PRESET) return "WB astro " + ASTRO_WB[astroWb];
        if (sharedWb()) return master.wbMode == SyncCamera.WB_COPY ? "WB shared ✓" : "WB shared (AE)";
        if (master.wbMode == SyncCamera.WB_AUTO) return "WB auto";
        if (master.wbMode == SyncCamera.WB_PRESET) return "WB " + WB_NAMES[wbChoice];
        if (WB_NAMES[wbChoice].equals("K")) return "WB " + kelvinEdit.getText() + " K";
        return master.wbGains != null ? "WB copy ✓" : "WB copy ?";
    }

    /**
     * Astro plan "exposureNs:iso;..." -> {"16 s ×4 + 2", "ISO 400"} (the longest frames x count + the
     * short frames for lights), or {"Astro", "press AE"} without a plan.
     */
    static String[] astroChips(String plan) {
        if (plan == null || plan.isEmpty() || plan.equals("-")) return new String[]{"Astro", "press AE"};
        long maxE = 0;
        int nLong = 0, n = 0, isoL = 0;
        String[] fr = plan.split(";");
        for (String f : fr) {
            String[] p = f.split(":");
            if (p.length < 2) continue;
            long e = Long.parseLong(p[0].trim());
            n++;
            if (e > maxE) {
                maxE = e;
                nLong = 1;
                isoL = Integer.parseInt(p[1].trim());
            } else if (e == maxE) {
                nLong++;
            }
        }
        if (n == 0) return new String[]{"Astro", "press AE"};
        String e = exposureText(maxE) + " ×" + nLong + (n > nLong ? " + " + (n - nLong) : "");
        return new String[]{e, "ISO " + isoL};
    }

    private static String exposureText(long ns) {
        double s = ns / 1e9;
        return s >= 0.25 ? String.format(Locale.US, "%.1f s", s) : String.format(Locale.US, "1/%.0f s", 1 / s);
    }

    /** Main screen of the master (every tick). */
    private void updateMasterMain(long worst, String detail) {
        boolean photo = master.photoMode;
        relayout(false);
        levelTick(master.leveller && !standby, master.levelLine, master.levelDashed);
        videoTab.setBackground(photo ? null : rounded(0xFFE6E6E6, 0));
        videoTab.setTextColor(photo ? Color.WHITE : 0xFF141414);
        photoTab.setBackground(photo ? rounded(0xFFE6E6E6, 0) : null);
        photoTab.setTextColor(photo ? 0xFF141414 : Color.WHITE);
        boolean astroRun = photo && astroRunning(), astroSel = photo && astroSelected();
        shutter.mode = astroRun ? 1 : photo ? 2 : master.record ? 1 : 0;
        shutter.invalidate();
        boolean tl = photo && tlOn && !astroSel;
        shutterLabel.setText(astroRun ? "STOP ASTRO" : tl ? (tlRunning ? String.format(Locale.US, "STOP %d%s",
                tlCount, tlFrames > 0 ? "/" + tlFrames : "") : "TIME-LAPSE") : photo ? String.format(Locale.US, "%s #%04d",
                astroSel ? "ASTRO" : "PHOTO", master.nextPhotoNumber()) : master.record ? "STOP" : "REC");
        shutterLabel.setTextColor(astroRun || astroSel ? 0xFFFFD040 : tl ? 0xFF64B5F6 : Color.WHITE);
        showSync(syncView, worst, detail);
        showSync(leftSync, worst, "");
        if (Downloads.side == Downloads.SIDE_MONO && role == ROLE_MASTER_CAMERA) {
            syncView.setText("\u25CF MONO");                // single phone: no sync to show
            syncView.setTextColor(0xFFB0B0B0);
            leftSync.setText("");
        }
        if (standbyBtn != null) {
            standbyBtn.setVisibility(standby || !master.running ? android.view.View.GONE : android.view.View.VISIBLE);
        }
        if (master.record) {
            long s = Math.max(0, (SystemClock.elapsedRealtimeNanos() - master.recStart) / 1_000_000_000L);
            recView.setText(String.format(Locale.US, "● REC %02d:%02d:%02d", s / 3600, s / 60 % 60, s % 60));
        } else {
            recView.setText("");
        }
        double fps = 1e9 / master.periodNs;
        String focus = master.focusManual ? "Focus " + focusText(master.focusDiopters) : "Focus auto";
        List<String[]> items = new ArrayList<>();
        if (photo) {
            // like the video chip: what is set; tap = the Photo settings (aspect, format)
            items.add(new String[]{aspectLabel(master.photoAspect) + "  ·  " + photoMp() + " "
                    + formatLabel() + (selfTimerS() > 0 ? "  ·  \u23F1 " + selfTimerS() + " s" : ""), "Photo"});   // dev11
        } else {
            items.add(new String[]{(master.videoHeight == 2160 ? "4K" : "1080p")
                    + String.format(Locale.US, "  %.1f%s fps  ·  %s", fps, master.conformFps > 0
                    ? String.format(Locale.US, " → %d", master.conformFps) : "", master.videoBitrate > 0
                    ? (master.hevc ? "HEVC " : "") + master.videoBitrate / 1_000_000 + " Mb/s"
                    : String.format(Locale.US, (master.hevc ? "HEVC " : "") + "auto %.0f Mb/s",
                    Math.min(maxBr(), (master.videoHeight == 2160 ? 3840.0 * 2160 : 1920.0 * 1080)
                            * Math.round(fps) * 0.32) / 1e6))
                    + (selfTimerS() > 0 ? "  ·  \u23F1 " + selfTimerS() + " s" : ""), "Video"});   // dev12
        }
        if (pickable().size() > 1) items.add(new String[]{lensFor(master.lens).shortLabel(), "lens"});
        String[] ast = photo && master.photoFormat == 3 && master.hdrMode == PhotoBurst.MODE_ASTRO
                ? astroChips(master.hdrPlan) : null;
        // astro: the frames of the series (the preview's exposure / ISO are only for the screen)
        items.add(new String[]{ast != null ? ast[0] : exposureText(master.exposureNs) + (photo ? shortText() : ""), "exposure"});
        items.add(new String[]{ast != null ? ast[1] : "ISO " + master.iso, "iso"});
        items.add(new String[]{wbChipText(), "wb"});
        items.add(new String[]{focus, "focus"});
        items.add(new String[]{aeRunning ? "AE …" : "AE", "ae"});
        setChips(bottomBar, bottomChips, items, false);
        String photoStatus = syncCamera != null ? syncCamera.photoStatus : camerasPhotoStatus();
        if (showAstroCountdown()) return;
        if (photo && !photoStatus.isEmpty()) {                 // short: "photo #1: +12 us" (no path)
            int cut = photoStatus.indexOf(" -> ");
            syncView.append("     " + (cut > 0 ? photoStatus.substring(0, cut) : photoStatus).replace(" us", " µs"));
        }
    }

    /**
     * CONTROL only (no camera of its own, 2026-11-22): the last photo as the camera phones report it,
     * "photo #142: L -14 us, R -11 us" ("saving" until all have it); "" before the first photo.
     */
    private String camerasPhotoStatus() {
        int seq = master.photoSeq;
        if (seq <= 0) return "";
        StringBuilder sb = new StringBuilder("photo #" + seq + ":");
        int done = 0, all = 0;
        List<MasterNode.ClientInfo> cs = new ArrayList<>(master.clients.values());
        cs.sort((p, q) -> Integer.compare(p.side, q.side));
        for (MasterNode.ClientInfo c : cs) {
            if (c.lost) continue;
            all++;
            if (c.photoSeq < seq) continue;
            done++;
            String sd = c.side == Downloads.SIDE_LEFT ? "L" : c.side == Downloads.SIDE_RIGHT ? "R" : modelOf(c.name);
            sb.append(done > 1 ? ", " : " ").append(sd).append(String.format(Locale.US, " %+.0f us", c.photoErrUs));
        }
        if (all == 0) return "";
        // "saving" only shortly after the photo (a restarted camera no longer reports it)
        boolean recent = SystemClock.elapsedRealtime() - master.lastPhotoMs < 20_000;
        if (done < all && !recent && done == 0) return "";
        if (done < all && recent) sb.append(done == 0 ? " saving" : " ...");
        return sb.toString();
    }

    /**
     * ASTRO series running (or just finished): one countdown instead of the sync values (the frame
     * stream is stopped, they mean nothing then) - same on the master and the cameras.
     */
    private boolean showAstroCountdown() {
        String cd = syncCamera != null ? syncCamera.astroCountdown() : null;
        String head = "\u2605 ASTRO  ";
        if (cd == null) {                                  // HDR burst: hold still / merging / saved
            cd = syncCamera != null ? syncCamera.burstNotice() : null;
            head = "\u25cf HDR  ";
        }
        if (cd == null) return false;
        SpannableStringBuilder sb = new SpannableStringBuilder();
        sb.append(head);
        int s = sb.length();
        sb.append(cd);
        sb.setSpan(new ForegroundColorSpan(0xFFFFD040), s, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        syncView.setText(sb);
        leftSync.setText("");
        if (rightInfo != null && camera != null) rightInfo.setText("");
        return true;
    }

    /** Main screen of a camera phone (every tick). */
    private void updateCameraMain(long q, String detail) {
        relayout(false);
        levelTick(camera.leveller && !camera.standby, camera.levelLine, camera.levelDashed);
        showSync(syncView, q, detail);
        showSync(leftSync, q, "");
        recView.setText(camera.record && camera.running ? "● REC" : "");
        android.os.BatteryManager bm = getSystemService(android.os.BatteryManager.class);
        int batt = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY);
        long free = new android.os.StatFs(android.os.Environment.getExternalStorageDirectory().getPath())
                .getAvailableBytes();
        VideoRecorder r = syncCamera.recorder();
        double mbPerMin = r != null ? r.bitrate * 60.0 / 8e6 : 600;
        long cerr = camera.clockErrNs;
        if (!showAstroCountdown()) rightInfo.setText(String.format(Locale.US, "Battery %d %%%nFree %.0f GB%n≈ %.0f min video%n%n"
                        + "Phase %s%nClock %s%nRTT   %s", batt, free / 1e9, free / 1e6 / mbPerMin,
                aligner.phaseValid ? String.format(Locale.US, "%+.0f µs", aligner.phaseNs / 1e3) : "-",
                cerr < 0 ? "-" : String.format(Locale.US, "±%d µs", cerr / 1000),
                String.format(Locale.US, "%.1f ms", camera.estimator.compute(SystemClock.elapsedRealtimeNanos())
                        .minRttNs / 1e6)));
        List<String[]> items = new ArrayList<>();
        items.add(new String[]{(camera.photoMode ? "PHOTO " + aspectLabel(camera.photoAspect)
                : (camera.videoHeight == 2160 ? "4K" : "1080p")) + String.format(Locale.US, "  %.1f fps",
                camera.periodNs > 0 ? 1e9 / camera.periodNs : 0), null});
        String[] astC = camera.photoMode && camera.photoFormat == 3 && camera.hdrMode == PhotoBurst.MODE_ASTRO
                ? astroChips(camera.hdrPlan) : null;
        items.add(new String[]{astC != null ? astC[0] + "  " + astC[1]
                : exposureText(Math.max(1, camera.exposureNs)) + "  ISO " + camera.iso, null});
        items.add(new String[]{lookText(syncCamera), null});
        if (curLens != null && pickable().size() > 1) {
            items.add(new String[]{"Lens " + curLens.shortLabel() + (ownLens >= 0 ? " (own)" : ""), "lensOwn"});
        }
        setChips(bottomBar, bottomChips, items, false);
    }

    private static String fmtDiv(double v) {
        return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v);
    }

    // dev12l (user 2026-12-15: "in a dark room or village I cannot focus any more, the screen is dark"): HDR+ keeps
    // 1/31 s frames for the long block; the LIVE PICTURE is shown as bright as the AE wanted (only on the screen:
    // RAW, photos, AE statistics unchanged), at most 6 EV
    static final double PREVIEW_GAIN_MAX = 64;
    private double plusPreviewGain = 1;
    private float previewGainShown = 1f;

    private void applyPreviewGain(float g) {
        if (previewView == null || Float.isNaN(g)) return;
        g = Math.max(1f, Math.min((float) PREVIEW_GAIN_MAX, g));
        if (Math.abs(g - previewGainShown) < 0.02f * previewGainShown) return;
        previewGainShown = g;
        if (g <= 1.01f) {
            previewView.setLayerPaint(null);
            return;
        }
        float k = (float) Math.pow(g, 1 / 2.2);         // linear light -> the display's (gamma) values
        android.graphics.ColorMatrix cm = new android.graphics.ColorMatrix(new float[]{
                k, 0, 0, 0, 0,
                0, k, 0, 0, 0,
                0, 0, k, 0, 0,
                0, 0, 0, 1, 0});
        android.graphics.Paint pt = new android.graphics.Paint();
        pt.setColorFilter(new android.graphics.ColorMatrixColorFilter(cm));
        previewView.setLayerPaint(pt);
    }

    private static double parse(EditText e, double fallback) {
        try {
            return Double.parseDouble(e.getText().toString().trim().replace(',', '.'));
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private void sendState(boolean running, boolean align) {
        double fps = Math.max(1, Math.min(60, parse(fpsEdit, 30)));
        // V0.203 dev07: HDR+ night frames override the fps field (leaving HDR+ / PHOTO: the user's fps again)
        if ((programActive() || astroSelected()) && nightPeriodNs > 0) fps = 1e9 / nightPeriodNs;   // V0.205 dev01: + Astro
        else nightPeriodNs = 0;
        if (ltFast && fps < 30) fps = 30;                 // dev12k: the Long-frame test runs at 30 fps
        double exp = Math.max(0.01, parse(expEdit, 10));
        // never above the user's Max ISO (item 19, user: "no image, even the first one")
        int iso = (int) Math.max(50, Math.min(manualIsoCap(), parse(isoEdit, 400)));
        if (running != master.running) {
            graph.clear();
            graphShowsPhase = running;
            graph.setTitle(running ? "Phase error vs reference, last 60 s (us)"
                    : "Clock sync residual, last 60 s (us)");
        }
        master.asymNs = parseAuto(asymEdit, 1e3);
        master.videoHeight = parse(videoEdit, 1080) >= 2000 ? 2160 : 1080;
        double mbps = Math.max(0, parse(bitrateEdit, 0));
        master.videoBitrate = mbps <= 0 ? 0 : (int) Math.min(maxBr(), Math.max(1, mbps) * 1e6);
        if (mbps * 1e6 > maxBr()) {
            bitrateEdit.setText(String.valueOf(maxBr() / 1_000_000));
            master.log.add("video bitrate limited to " + maxBr() / 1_000_000 + " Mbit/s");
        }
        if (running && (master.videoHeight == 2160 || master.photoMode) && fps > 29.9) {
            master.log.add((master.photoMode ? "photo mode" : "4K")
                    + ": frames cannot be shorter than 33.333 ms - use fps <= 29.9");
        }
        // V0.203 dev09: the phones learn from JPEGs taken at the last JPEG AE's result only (not after the
        // brightness slider, manual values, a limit or the dim-scene rule)
        master.jpegLearn = jpegLearnOn && jpegActive() && !aeRunning && !aeShort && aeLearnLight > 0
                && Math.abs(exp * iso / aeLearnLight - 1) < 0.03;
        master.setState(running, align, Math.round(1e9 / fps), Math.round(exp * 1e6), iso);
    }

    // ------------------------------------------------------------------ periodic update

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            // V0.203 dev05: sync colours scaled with the frame time (1/4 s frames: green below ~0.74 ms)
            long pNs = master != null ? master.periodNs : syncCamera != null ? syncCamera.activePeriodNs() : 0;
            colorScale = pNs > 0 ? Math.max(1.0, pNs / 33.6e6) : 1.0;
            if (master != null) updateMaster();
            if (camera != null) updateCamera();
            imeTick();                                        // dev11
            ui.postDelayed(this, 250);
        }
    };

    private static volatile double colorScale = 1.0;

    private static int colorFor(double us, boolean lost) {
        if (lost) return GREY;
        us = Math.abs(us) / colorScale;
        if (us < 100) return GREEN;
        if (us < 1000) return YELLOW;
        return RED;
    }

    private static void dot(SpannableStringBuilder sb, int color) {
        int start = sb.length();
        sb.append("● ");
        sb.setSpan(new ForegroundColorSpan(color), start, start + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    private static String phaseText(double us) {
        return Math.abs(us) < 10000 ? String.format(Locale.US, "%+.0f", us)
                : String.format(Locale.US, "%+.1fm", us / 1000);
    }

    private static String ledLine(String who, int y, int peak, int progressS, int durationS) {
        String cap = progressS >= 0 ? String.format(Locale.US, "capturing %d/%d s", progressS, durationS) : "";
        return String.format(Locale.US, "%-14s y=%-4s pk=%-4d %s%n", who, y >= 0 ? Integer.toString(y) : "-",
                peak, cap);
    }

    /** Starts / stops the local LED capture when the master's capture number changes. */
    private void checkCapture(int seq, int seconds, boolean running, String info) {
        if (led == null) return;
        if (!running) {
            if (led.isCapturing()) led.stop();
            seenCaptureSeq = seq;
            return;
        }
        if (seenCaptureSeq < 0) {           // first state after start: do not replay an old capture
            seenCaptureSeq = seq;
            return;
        }
        if (seq != seenCaptureSeq) {
            // the analysis stream is only set up for the LED test: the session restarts with it
            // first, then the capture starts
            if (!ledPending) ledPendingSinceMs = SystemClock.elapsedRealtime();
            ledPending = true;
            if (syncCamera.isStreaming() && syncCamera.hasAnalysis()) {
                seenCaptureSeq = seq;
                ledPending = false;
                led.start(seconds, info);
            } else if (SystemClock.elapsedRealtime() - ledPendingSinceMs > 10_000) {
                // V0.109 (#52): the camera cannot add the LED image in this mode (RAW / Night / HDR, or the
                // session fails, e.g. Xreal Beam Pro): give up and go back to the normal session
                seenCaptureSeq = seq;
                ledPending = false;
                String why = "LED capture not possible here: this camera cannot add the LED image in this mode"
                        + " (use VIDEO or PHOTO JPEG; the Xreal Beam Pro refuses it)";
                showRedNote(why);
                if (master != null) master.log.add(why);
                led.result = why;
            }
        }
    }

    private int seenPhotoSeq = -1;

    /** Takes the synchronized photo when the master's photo number changes. */
    private android.graphics.Bitmap shownThumb;

    /** Shows the thumbnail of the last saved photo (replaces the quick preview grab). */
    private void refreshThumb() {
        android.graphics.Bitmap b = syncCamera != null ? syncCamera.lastThumb : null;
        if (b != null && b != shownThumb && thumb != null) {
            shownThumb = b;
            shownJpeg = syncCamera.lastJpeg;
            thumb.setImageBitmap(b);
        }
    }

    /** Short vibration: 1 = photo taken, 2 = recording start / stop, 3 = focus set. */
    private void buzz(int kind) {
        try {
            android.os.Vibrator v = getSystemService(android.os.Vibrator.class);
            if (v == null || !v.hasVibrator()) return;
            if (kind == 3) {                                  // focus: a light click
                v.vibrate(android.os.Build.VERSION.SDK_INT >= 29
                        ? android.os.VibrationEffect.createPredefined(android.os.VibrationEffect.EFFECT_CLICK)
                        : android.os.VibrationEffect.createOneShot(20, 150));
                return;
            }
            if (kind == 4) {                                  // dev11: self-timer second (short, light)
                v.vibrate(android.os.VibrationEffect.createOneShot(25, 120));
                return;
            }
            v.vibrate(kind == 1 ? android.os.VibrationEffect.createOneShot(40, 200)
                    : android.os.VibrationEffect.createWaveform(new long[]{0, 35, 90, 35}, -1));
        } catch (Exception ignored) {
        }
    }

    /** ms from now until master time t (on this phone's clock); 0 if unknown. */
    private long msUntilMaster(long t) {
        long now = android.os.SystemClock.elapsedRealtimeNanos();
        long nowMaster = camera != null ? camera.toMaster(now) : now;
        if (nowMaster == Long.MIN_VALUE || t <= 0) return 0;
        return Math.max(0, (t - nowMaster) / 1_000_000L);
    }

    /** HDR settings + plan of the master -> this phone's camera (before a photo is taken). */
    private void applyHdr(int mode, int bright, boolean nat, String plan) {
        if (master != null) PhotoCapture.jpegQuality = master.jpegQuality;
        else if (camera != null) PhotoCapture.jpegQuality = camera.jpegQuality;
        if (master != null) MergeCore.sharpLevel = master.sharpLevel;
        else if (camera != null) MergeCore.sharpLevel = camera.sharpLevel;
        if (master != null) MergeCore.lightColour = master.lightColour;
        else if (camera != null) MergeCore.lightColour = camera.lightColour;
        if (master != null) MergeCore.clarityLevel = master.clarityLevel;
        else if (camera != null) MergeCore.clarityLevel = camera.clarityLevel;
        if (master != null) MergeCore.gpuMode = master.gpuMode;
        else if (camera != null) MergeCore.gpuMode = camera.gpuMode;
        if (syncCamera == null) return;
        // stereo: the master publishes its rendering, cameras develop with it (same look)
        if (master != null) {
            master.toneShare = role == ROLE_MASTER_CAMERA && sameBrightness;
            final MasterNode mn = master;
            if (syncCamera.toneBus == null) {
                syncCamera.toneBus = new SyncCamera.ToneBus() {
                    @Override public void publish(int seq, String tone) {
                        mn.sendTone(seq, tone);
                    }

                    @Override public void publishBlack(int seq, int level) {
                        mn.sendToneBlack(seq, level);
                    }

                    @Override public void publishEarly(int seq, String tone) {
                        mn.sendToneEarly(seq, tone);
                    }

                    @Override public long masterNowNs() {
                        return android.os.SystemClock.elapsedRealtimeNanos();
                    }

                    @Override public long earlyNetNs() {
                        return mn.tone0SentNs;
                    }

                    @Override public String await(int seq, long timeoutMs) {
                        return null;
                    }
                };
            }
            syncCamera.toneRole = 1;
            LongCheck.role = 1;                                // V0.208 dev11
        } else if (camera != null) {
            final CameraNode cn = camera;
            if (syncCamera.toneBus == null) {
                syncCamera.toneBus = new SyncCamera.ToneBus() {
                    @Override public void publish(int seq, String tone) {
                    }

                    @Override public String await(int seq, long timeoutMs) {
                        long until = android.os.SystemClock.elapsedRealtime() + timeoutMs;
                        while (android.os.SystemClock.elapsedRealtime() < until) {
                            if (cn.toneSeq == seq && cn.toneText != null) return cn.toneText;
                            try {
                                Thread.sleep(20);
                            } catch (InterruptedException e) {
                                return null;
                            }
                        }
                        return null;
                    }

                    @Override public String awaitEarly(int seq, long timeoutMs) {     // V0.203 dev17
                        long until = android.os.SystemClock.elapsedRealtime() + timeoutMs;
                        while (android.os.SystemClock.elapsedRealtime() < until) {
                            if (cn.toneSeq == seq && cn.toneText != null) return cn.toneText;   // full (older master)
                            if (cn.tone0Seq == seq && cn.tone0Text != null) return "E" + cn.tone0Text;
                            try {
                                Thread.sleep(10);
                            } catch (InterruptedException e) {
                                return null;
                            }
                        }
                        return null;
                    }

                    @Override public long masterNowNs() {
                        return cn.toMaster(android.os.SystemClock.elapsedRealtimeNanos());
                    }

                    @Override public long earlyNetNs() {
                        return cn.tone0AtNs;
                    }

                    @Override public int awaitBlack(int seq, long timeoutMs) {
                        long until = android.os.SystemClock.elapsedRealtime() + timeoutMs;
                        while (android.os.SystemClock.elapsedRealtime() < until) {
                            if (cn.blackSeq == seq) return cn.blackLevel;
                            try {
                                Thread.sleep(20);
                            } catch (InterruptedException e) {
                                return -1;
                            }
                        }
                        return -1;
                    }
                };
            }
            syncCamera.toneRole = camera.toneShare ? 2 : 0;
            LongCheck.role = 2;
        }
        syncCamera.hdrMode = mode;
        syncCamera.brightness = bright;
        syncCamera.natural = nat;
        try {
            syncCamera.setPlan(plan);
        } catch (Exception e) {
            syncCamera.setPlan("-");
        }
    }

    // ------------------------------------------------------------------ item 20: remote trigger (experiment)
    private Button remoteBtn;
    private boolean remoteSvc;                       // RemoteService started on this phone
    private int remoteSeenSeq = -1;
    private boolean remoteAlign = true;

    private boolean remoteOn() {
        return master != null ? master.remoteMode == 1 : camera != null && camera.remoteMode == 1;
    }

    /** Master: checks the permissions, then cameras off + foreground service + floating button. */
    private void startRemote() {
        if (!android.provider.Settings.canDrawOverlays(this)) {
            showNote("Allow \"display over other apps\" for " + App.NAME + ", then start again");
            startActivity(new android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:" + getPackageName())));
            return;
        }
        if (!TapService.enabled()) {
            showNote("Enable " + App.NAME + " in Settings > Accessibility (if greyed out: App info > menu > Allow restricted settings)");
            startActivity(new android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS));
            return;
        }
        if (android.os.Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 20);
        }
        remoteSeenSeq = master.photoSeq;
        remoteAlign = master.align;                      // a stop clears "Align" (MasterNode): restored on stop
        master.remoteMode = 1;
        sendState(false, master.align);                  // all cameras off (the clock sync goes on)
        RemoteTrigger.onFloatTap = () -> {
            long t = SystemClock.elapsedRealtimeNanos() + RemoteTrigger.LEAD_NS;   // master time = this clock
            master.remoteShot(t);
            remoteSeenSeq = master.photoSeq;
            StringBuilder d = new StringBuilder();
            int[] st = remoteSyncState(d);
            RemoteTrigger.log(String.format(Locale.US, "master #%d: clock sync %d of %d phones good:%s", master.photoSeq,
                    st[0], st[1], d));
            RemoteTrigger.tapAt(t, "master #" + master.photoSeq);
        };
        startService(new android.content.Intent(this, RemoteService.class).putExtra(RemoteService.EXTRA_BUTTON, true));
        remoteSvc = true;
        remoteBtn.setText("Stop remote trigger");
        master.log.add("remote trigger started");
        showNote("Remote trigger on: open Google Camera on all phones, then tap the floating 3D button");
    }

    private void stopRemote() {
        if (master != null) {
            master.remoteMode = 0;
            RemoteTrigger.onFloatTap = null;
            sendState(true, remoteAlign);                // cameras on, frame alignment as before (bug: was off)
            if (remoteBtn != null) remoteBtn.setText("Start remote trigger (Google Camera)");
            master.log.add("remote trigger stopped");
        }
        if (RemoteTrigger.available(this)) stopService(new android.content.Intent(this, RemoteService.class));
        remoteSvc = false;
    }

    /** Camera phones: follow the master's remote mode; a new photo number = press the shutter at its time. */
    private void remoteCamera() {
        if (camera == null) return;
        if (camera.remoteMode == 1 && !remoteSvc) {
            remoteSvc = true;
            remoteSeenSeq = camera.photoSeq;
            if (!RemoteTrigger.available(this)) {       // dev10: a build without the remote trigger (3DDualCam)
                showRedNote("Remote trigger is not available in this version of the app on this phone");
                return;
            }
            startService(new android.content.Intent(this, RemoteService.class));
            if (!TapService.enabled()) showNote("Remote trigger: enable " + App.NAME + " in Settings > Accessibility on this phone");
        } else if (camera.remoteMode != 1 && remoteSvc) {
            stopRemote();
        }
    }

    private void remoteShot(int seq, long photoTime) {
        if (seq == remoteSeenSeq) return;
        remoteSeenSeq = seq;
        if (master != null) return;                      // (the master taps in its own button handler)
        long now = SystemClock.elapsedRealtimeNanos();
        long nowMaster = camera.toMaster(now);
        if (nowMaster == Long.MIN_VALUE) {
            RemoteTrigger.log("camera #" + seq + ": no clock sync - not pressed");
            return;
        }
        RemoteTrigger.tapAt(now + (photoTime - nowMaster), "camera #" + seq);
    }

    private void checkPhoto(int seq, long photoTime, boolean running) {
        if (remoteOn()) {                                // item 20: the other app's shutter, not ours
            remoteShot(seq, photoTime);
            return;
        }
        refreshThumb();
        if (syncCamera == null) return;
        if (master != null) applyHdr(master.hdrMode, master.brightness, master.natural, master.hdrPlan);
        else if (camera != null) applyHdr(camera.hdrMode, camera.brightness, camera.natural, camera.hdrPlan);
        if (seenPhotoSeq < 0 && master == null) {     // first state: do not replay an old photo
            seenPhotoSeq = seq;
            return;
        }
        if (seq == seenPhotoSeq) return;
        seenPhotoSeq = seq;
        if (!running) return;
        LedCapture.Clock clock = frameClock();
        SyncCamera.Settings a = syncCamera.activeSettings();
        String info = a == null ? "" : String.format(Locale.US, "exposure %d ns, ISO %d, period %d ns",
                a.exposureNs, a.iso, a.periodNs);
        info += ", " + asymText();                       // dev11 (#57)
        if (a != null && a.photoMode && a.raw()) {         // V0.204 dev02 (fix B): which sensor delivered the RAW
            String rs = syncCamera.rawSensor();
            info += rs != null ? ", RAW from sensor " + rs + " (" + (curLens != null ? Lenses.KIND_NAMES[curLens.kind] : "lens")
                    + ", own RAW)" : ", RAW from the main sensor" + (curLens != null && curLens.kind != Lenses.MAIN
                    ? " (" + Lenses.KIND_NAMES[curLens.kind] + " view = main sensor crop)" : "");
        }
        // V0.203 dev09: JPEG AE learning (this phone's JPEG vs the AE target) + preview statistics in the info file
        syncLearn();
        PhotoCapture.learnOk = master != null ? master.jpegLearn : camera.jpegLearn;
        PhotoCapture.learnApplied = master != null ? master.jpegK : camera.jpegKApplied;
        double allow = master != null ? aeClipFraction() : camera.aeAllow;
        PhotoCapture.learnAllow = allow;
        PhotoCapture.nextPreviewLine = (master != null ? master.photoFormat : camera.photoFormat) != 3 ? previewStats(allow) : "";
        syncCamera.takePhoto(this, SyncNet.deviceName(this), info, seq, photoTime, clock, deviceDegrees,
                master != null ? master.photoAspect : camera.photoAspect);
        // buzz only after the frame (T + exposure + a frame): no shake in the photo
        boolean burstFmt = (master != null ? master.effFormat() : camera.photoFormat) == 3;
        ui.postDelayed(() -> buzz(1), msUntilMaster(photoTime) + (burstFmt ? 300 : 150));
        // quick thumbnail from the preview on every phone at the same moment; the saved / merged
        // photo replaces it when it is ready
        ui.postDelayed(this::grabThumb, msUntilMaster(photoTime) + 100);
    }

    private int stopBuzzId = -1;
    private long shutterDownNs;                               // elapsedRealtime of the last touch-down

    /** Starts / stops local video recording to follow the master's record state. */
    private void checkRecord(boolean want, int id, long startMaster, long stopMaster, long soundOffsetNs,
                             int conformFps, int bitrate, boolean hevc, String info) {
        if (syncCamera == null) return;
        if (want && id != startedRecordId && syncCamera.isStreaming() && !syncCamera.isRecording()) {
            startedRecordId = id;
            VideoRecorder.nextNumber = id;                // 3D_vid_NNNN-l.mp4: the master's number
            if (camera != null) camera.maxVid = Math.max(camera.maxVid, id);
            LedCapture.Clock clock = frameClock();
            syncCamera.startRecording(this, SyncNet.deviceName(this), "record #" + id + ", " + info + ", " + asymText(), clock,
                    deviceDegrees, startMaster, soundOffsetNs, conformFps, bitrate, hevc);
            buzz(2);                                    // the first frame is ~1.5 s later: no shake
        } else if (!want && syncCamera.isRecording()) {
            syncCamera.setRecordingStop(stopMaster);   // ends by itself after the stop time
            if (stopBuzzId != id) {
                stopBuzzId = id;
                ui.postDelayed(() -> buzz(2), msUntilMaster(stopMaster) + 300);   // after the last frame
            }
        }
        if (camera != null) {
            VideoRecorder r = syncCamera.recorder();
            camera.recFrames = r != null && r.isRecording() ? r.frames : -1;
        }
    }

    static final int[] PREVIEW_W = {1920, 1280, 960, 720};
    static final String[] PREVIEW_NAMES = {"1920", "1280", "960", "720"};

    private static int previewIdx(int w) {
        for (int i = 0; i < PREVIEW_W.length; i++) if (PREVIEW_W[i] == w) return i;
        return 0;
    }

    private String videoThumbFor = "";

    /** After a recording on this phone: its first frame becomes the thumbnail (tap = viewer, starts at it). */
    private void checkVideoThumb() {
        VideoRecorder r = syncCamera != null ? syncCamera.recorder() : null;
        if (r == null || r.isRecording() || r.result.isEmpty() || r.result.equals(videoThumbFor) || thumb == null) return;
        videoThumbFor = r.result;
        new Thread(() -> {
            android.graphics.Bitmap b = PhotoViewer.lastVideoFrame(this);
            if (b != null) ui.post(() -> {
                thumb.setImageBitmap(b);
                shownJpeg = null;                    // the viewer then opens at the newest item (this video)
            });
        }, "video-thumb").start();
    }

    private String ownMissingShown = "-";
    private String ownClashShown = "-";              // dev11 (B)

    /** "3D_img_0005-r.jpg -> 3D_img_0005-r (1).jpg" -> the note text. */
    private static String clashText(String c) {
        int a = c.indexOf(" -> ");
        if (a < 0) return c;
        return c.substring(0, a) + " already existed, saved as " + c.substring(a + 4)
                + ". The next number continues after the existing files.";
    }
    private final java.util.Set<String> missingShownNo = new java.util.HashSet<>();   // "who number" already shown

    /** "#29: 1 frame ..." -> "29" (the video number of a missing-frame key). */
    private static String videoNo(String key) {
        int c = key.indexOf(':');
        return c > 1 && key.startsWith("#") ? key.substring(1, c) : key;
    }

    /** "#5: 1 frame missing at 0:07.2" after a recording with missing frames, else "-" (item 41). */
    private static String missingKey(VideoRecorder r) {
        // the snapshot taken when the recording ended: at the next start the new number was briefly paired
        // with the old counts, which showed the previous note again (user 2026-11-26)
        return r == null ? "-" : r.doneKey;
    }

    private static String recText(VideoRecorder r) {
        if (r == null) return "no encoder";
        if (r.isRecording()) {
            return r.isStarted() ? String.format(Locale.US, "REC %d frames%s", r.frames,
                    r.audioFrames > 0 ? " + sound" : r.frames > 45 ? "  NO SOUND (microphone?)" : "") : "starting...";
        }
        return r.result.isEmpty() ? "ready" : "saved " + r.result;
    }

    private String captureInfo(long periodNs, long exposureNs, int iso) {
        return String.format(Locale.US, "role %s, period %d ns, exposure %d ns, ISO %d, asym %d ns",
                master != null ? "control" : camera.isReference() ? "camera (ref)" : "camera",
                periodNs, exposureNs, iso, master != null ? 0 : camera.effAsymNs());
    }

    // AE AT START (user 2026-11-18): the cameras start at the fixed 10 ms / ISO 400 - in a dim room an
    // almost black screen until AE was pressed. Once, ~0.7 s after the master's preview runs.
    private boolean startAeDone;
    private long streamSinceMs;

    private void startAe() {
        if (startAeDone || !master.running || standby) return;
        long now = SystemClock.elapsedRealtime();
        // CONTROL only (no camera of its own): when a camera phone streams (it measures for the AE)
        boolean streaming = syncCamera != null ? syncCamera.isStreaming() : anyCameraStreaming();
        if (!streaming) {
            streamSinceMs = 0;
            return;
        }
        if (streamSinceMs == 0) {
            streamSinceMs = now;
            return;
        }
        if (now - streamSinceMs < (syncCamera != null ? 700 : 3000) || aeRunning) return;
        startAeDone = true;
        master.log.add("AE at start / after standby");
        autoExposure();
    }

    private boolean anyCameraStreaming() {
        for (MasterNode.ClientInfo c : master.clients.values()) if (!c.lost && c.streaming) return true;
        return false;
    }

    /** Item 20: camera phones with a good clock fit (connected, uncertainty < 1 ms, >= 8 points). */
    private int[] remoteSyncState(StringBuilder detail) {
        int good = 0, total = 0;
        long now = SystemClock.elapsedRealtime();
        for (MasterNode.ClientInfo c : master.clients.values()) {
            if (c.lost) continue;
            total++;
            boolean ok = now - c.lastSeenMs < 3000 && c.used >= 8 && c.offsetErrUs < 1000;
            if (ok) good++;
            if (detail != null) detail.append(String.format(Locale.US, " %s: %s (+-%.0f us, %d points, %.1f s ago)",
                    c.name, ok ? "ok" : "NOT ok", c.offsetErrUs, c.used, (now - c.lastSeenMs) / 1000.0));
        }
        return new int[]{good, total};
    }

    private void updateMaster() {
        syncGateTick();                                  // dev12m
        timelapseTick();
        // dev12l: HDR+ photo with the short frames darker than the AE wanted -> the live picture brighter
        master.previewGain = master.photoMode && plusActive() ? (float) plusPreviewGain : 1f;
        applyPreviewGain(master.previewGain);
        LongAgg la = longCalAll();                       // V0.208 dev12: the latency all phones plan with
        master.longLatMax = la == null ? 0 : la.latMax;
        LongCal.latMax = master.longLatMax;
        longCalTick();
        syncLearn();                                     // dev09: a new learned JPEG correction -> saved
        checkSideWarning();
        VideoRecorder.cbrWanted = master.cbr;
        VideoRecorder.fillWanted = master.fillLost;
        if (syncCamera != null) syncCamera.setPreviewMax(master.previewW);
        if (master.remoteMode == 1) {
            int[] st = remoteSyncState(null);
            RemoteService.setSync(st[0], st[1]);
        }
        checkStandby();
        startAe();
        if (syncCamera != null) syncCamera.statsWanted = aeRunning;
        applyCameraState(master.running, master.periodNs, master.exposureNs, master.iso, master.videoHeight,
                master.photoMode, master.effFormat(), master.appJpeg, master.tone);
        checkPhoto(master.photoSeq, master.photoTime, master.running);
        if (syncCamera != null) {
            syncCamera.keepBurstFrames = master.keepBurstFrames;
            syncCamera.burstDng = master.burstDng;
            DngCompress.enabled = master.dngCompress;        // V0.209 dev01 (#69)
            syncCamera.nightOut = master.photoMode ? master.nightOut : -1;
        }
        applyHdr(master.effHdrMode(), master.brightness, master.natural, master.hdrPlan);
        if (syncCamera != null) syncCamera.setLook(master.look());
        lockWbButton.setText(WB_NAMES[wbChoice].equals("K") ? "Set K" : "Lock WB" + (master.wbMode == SyncCamera.WB_COPY
                ? (master.wbGains != null ? " ✓" : " ?") : ""));
        if (syncCamera != null) {
            double awbK = estimateK(syncCamera.lastGains);
            double nowK = estimateK(syncCamera.appliedGains);
            awbText.setText(String.format(Locale.US, "  AWB ≈ %s, now ≈ %s",
                    Double.isNaN(awbK) ? "-" : String.format(Locale.US, "%.0f K", awbK),
                    Double.isNaN(nowK) ? "-" : String.format(Locale.US, "%.0f K", nowK)));
        }
        checkCapture(master.captureSeq, master.captureSeconds, master.running,
                captureInfo(master.periodNs, master.exposureNs, master.iso));
        checkRecord(master.record && master.running, master.recordId, master.recStart, master.recStop,
                ownSoundNs(), master.conformFps, master.videoBitrate, master.hevc, captureInfo(master.periodNs, master.exposureNs, master.iso));
        syncCameraToNode();
        master.updateReference(role == ROLE_MASTER_CAMERA ? aligner : null);
        master.checkLost();
        checkVideoThumb();
        // item 41: missing video frames (own camera and camera phones) -> a note on the CONTROL phone
        // each video's note only ONCE (by its number): the key went "-" while recording and back, which showed
        // the previous video's note again at the next start (user 2026-11-26)
        if (syncCamera != null) {
            String k = missingKey(syncCamera.recorder());
            if (!k.equals("-") && !k.equals(ownMissingShown)) {
                if (missingShownNo.add("self " + videoNo(k))) showWarnNote("This phone, video " + k);
                ownMissingShown = k;
            }
        }
        // dev11 (B): a file number already existed on a phone (Android saved "... (1)")
        String oc = Downloads.clash;
        if (!oc.equals("-") && !oc.equals(ownClashShown)) {
            ownClashShown = oc;
            showWarnNote("This phone: " + clashText(oc));
        }
        for (MasterNode.ClientInfo c : master.clients.values()) {
            if (!c.clashNew) continue;
            c.clashNew = false;
            showWarnNote(c.name + ": " + clashText(c.clash));
        }
        for (MasterNode.ClientInfo c : master.clients.values()) {
            if (!c.vidMissingNew) continue;
            c.vidMissingNew = false;
            if (missingShownNo.add(c.id + " " + videoNo(c.vidMissing))) showWarnNote(c.name + ", video " + c.vidMissing);
        }
        // item 38: a tap focus on a camera phone -> that distance for all phones (like the CONTROL's own tap)
        for (MasterNode.ClientInfo c : master.clients.values()) {
            if (!c.focusNew) continue;
            c.focusNew = false;
            float d = c.focusD;
            master.focusManual = true;
            master.focusDiopters = d;
            if (distEdit != null) distEdit.setText(d > 0.001f ? String.format(Locale.US, "%.2f", 1 / d) : "inf");
            master.lookChanged(String.format(Locale.US, "tap focus on %s: %s%s", c.name, focusText(d),
                    c.focusSharp ? "" : " (not sharp?)"));
        }

        String conflict = sideConflict();
        header.setText("CONTROL" + (role == ROLE_MASTER_CAMERA ? " + " + Downloads.SIDE_NAMES[Downloads.side] + " camera" : "")
                + "  " + SyncNet.localAddresses() + (conflict != null ? "   !! " + conflict : ""));
        // (the red same-side warning: checkSideWarning; the header keeps the "!!" marker)


        // sync display: the worst camera
        long worst = 0;
        boolean measuringAny = false;
        int nCams = 0;
        StringBuilder det = new StringBuilder();
        for (MasterNode.ClientInfo c : master.clients.values()) {
            if (c.lost) continue;
            nCams++;
            long q = held(c.id, quality(c.id.equals(master.refId), c.phaseValid && master.running, c.phaseUs,
                    c.offsetErrUs), c.offsetErrUs >= 0);
            if (q <= -2) measuringAny = true;
            worst = q == -1 || worst < 0 ? -1 : Math.max(worst, qValue(q));
            det.append(trim(c.name.replace("Pixel 7a ", ""), 8)).append(c.side == Downloads.SIDE_LEFT ? " L"
                    : c.side == Downloads.SIDE_RIGHT ? " R" : c.side == Downloads.SIDE_MONO ? " M" : "")
                    .append(q == -1 ? " … " : String.format(Locale.US,
                    q <= -2 ? " %d? " : " %d ", Math.round(qValue(q) / 1e3)));
        }
        if (nCams == 0 || !master.running) worst = -1;
        long shown = worst >= 0 && measuringAny ? -2 - worst : worst;
        updateMasterMain(shown, !master.running ? "(cameras stopped)" : nCams == 0 ? "(no camera)"
                : det.toString().trim());
        if (syncCamera != null && syncCamera.recorder() != null) syncCamera.recorder().noteSync(worst);

        SpannableStringBuilder sb = new SpannableStringBuilder();
        String fmt = "%-14s %5s %5s %5s %6s %7s%n";
        sb.append("  ").append(String.format(Locale.US, fmt, "Camera", "±us", "scat", "RTTms", "ppm", "phaseus"));
        if (role == ROLE_MASTER_CAMERA) {
            dot(sb, syncCamera.isStreaming() ? GREEN : GREY);
            sb.append(String.format(Locale.US, fmt, "self (ref)", "0", "-", "-", "-",
                    syncCamera.isStreaming() ? "ref" : "-"));
        }
        List<MasterNode.ClientInfo> list = new ArrayList<>(master.clients.values());
        list.sort((a, b) -> a.name.compareTo(b.name));
        for (MasterNode.ClientInfo c : list) {
            boolean isRef = c.id.equals(master.refId);
            String phase = isRef ? "ref" : c.phaseValid
                    ? phaseText(c.phaseUs) + (c.aligned || !master.align ? "" : "*") : "-";
            double colorValue = master.running && c.phaseValid && !isRef ? c.phaseUs : c.offsetErrUs;
            dot(sb, colorFor(colorValue, c.lost));
            sb.append(String.format(Locale.US, fmt, trim(c.name, 14),
                    String.format(Locale.US, "%.0f", c.offsetErrUs),
                    String.format(Locale.US, "%.0f", c.scatterUs),
                    String.format(Locale.US, "%.1f", c.minRttMs),
                    String.format(Locale.US, "%+.2f", c.driftPpm), phase));
        }
        if (list.isEmpty()) sb.append("  waiting for cameras...\n");
        else sb.append("  ± = clock fit error, scat = per ping, * = aligning\n");
        // V0.109 (#48): the timestamp offsets in use (a forgotten value is visible here)
        StringBuilder ofs = new StringBuilder("  timestamp offset ms:");
        if (role == ROLE_MASTER_CAMERA) ofs.append(" self ").append(fmtMs(tsOffsetNs));
        for (MasterNode.ClientInfo c : list) {
            ofs.append(ofs.length() > 23 ? ", " : " ").append(trim(c.name, 14)).append(' ')
                    .append(fmtMs(c.tsOffsetUs * 1000L));
        }
        if (role == ROLE_MASTER_CAMERA || !list.isEmpty()) sb.append(ofs).append('\n');
        if (role == ROLE_MASTER_CAMERA) {
            sb.append("  own camera: ").append(syncCamera.status()).append('\n');
            sb.append("  WB / focus: ").append(lookText(syncCamera)).append('\n');
        }

        // LED test: position / brightness of the brightest spot and capture progress
        sb.append("  LED test (y = row of brightest spot, pk = peak 0-255)\n");
        if (led != null) {
            sb.append("  ").append(ledLine("self", led.ledY, led.peak, led.progressS(), (int) led.durationS()));
        }
        for (MasterNode.ClientInfo c : list) {
            sb.append("  ").append(ledLine(trim(c.name, 14), c.ledY, c.ledPeak, c.capProgressS,
                    master.captureSeconds));
        }
        if (led != null && !led.result.isEmpty()) sb.append("  ").append(led.result).append('\n');

        if (master.photoMode) {
            sb.append("  Photo (frame - photo time)\n");
            if (syncCamera != null) sb.append("  self           ").append(syncCamera.photoStatus).append('\n');
            for (MasterNode.ClientInfo c : list) {
                sb.append(String.format(Locale.US, "  %-14s %s%n", trim(c.name, 14), c.photoSeq > 0
                        ? String.format(Locale.US, "#%d %+.0f us", c.photoSeq, c.photoErrUs) : "-"));
            }
        }
        sb.append("  Video\n");
        if (syncCamera != null) sb.append("  self           ").append(recText(syncCamera.recorder())).append('\n');
        for (MasterNode.ClientInfo c : list) {
            sb.append(String.format(Locale.US, "  %-14s %s%n", trim(c.name, 14),
                    c.recFrames >= 0 ? "REC " + c.recFrames + " frames" : "-"));
        }
        table.setText(sb);

        MasterNode.Point p;
        while ((p = master.points.poll()) != null) graph.add(p.key, p.timeMs, p.value);
        graph.invalidate();

        String line;
        while ((line = master.log.poll()) != null) {
            logLines.addLast(String.format(Locale.US, "%tT %s", System.currentTimeMillis(), line));
            while (logLines.size() > 8) logLines.pollFirst();
        }
        logView.setText(String.join("\n", logLines));
    }

    private long camAeLastMs, camLightSinceMs;
    private double camLastLight = -1;
    private long freshSinceMs;

    /**
     * V0.203 dev08b: the preview shows the current exposure - the frame results report it (exposure x ISO
     * within 6 %) for 2 frames (at least 300 ms). 2026-12-11: at 1/4 s frames the AE measured frames of
     * the previous step (pipeline lag > its 0.75 s wait) and stopped at ISO 105 instead of 400.
     */
    private boolean previewFresh() {
        return previewFresh(false);
    }

    /** quick (dev18, rough AE steps): the first frame at the new exposure is enough (no settling time). */
    private boolean previewFresh(boolean quick) {
        if (syncCamera == null) return true;
        double want = syncCamera.activeLight(), got = syncCamera.frameLight();
        long now = SystemClock.elapsedRealtime();
        if (want <= 0 || got <= 0 || Math.abs(got / want - 1) > 0.06) {
            freshSinceMs = 0;
            return false;
        }
        if (freshSinceMs == 0) freshSinceMs = now;
        // dev18: the RAW statistics (AE's highlight rule) must be from a frame after the new exposure arrived
        if (syncCamera.statsWanted && syncCamera.rawStats != null && syncCamera.rawStatsMs <= freshSinceMs) return false;
        if (quick) return true;
        return now - freshSinceMs >= Math.max(300, 2 * syncCamera.activePeriodMs());
    }

    /** dev08b: longest wait for fresh frames, then measure anyway (as before). */
    private long freshTimeoutMs() {
        return Math.max(2500, 12 * (syncCamera == null ? 33 : syncCamera.activePeriodMs()));
    }

    /**
     * Camera phone: its values for the master's joint AE / white balance. While the master's AE
     * runs, a measurement every ~0.4 s once the exposure has been stable for 0.4 s (the preview
     * must show the current exposure); its AWB gains and dark / median levels always.
     */
    private void cameraAeReport() {
        if (camera == null || syncCamera == null) return;
        syncCamera.statsWanted = camera.aeActive;    // RAW statistics often only while the master's AE runs
        android.hardware.camera2.params.RggbChannelVector g = syncCamera.lastGains;
        if (g != null) camera.awb = new float[]{g.getRed(), g.getGreenEven(), g.getGreenOdd(), g.getBlue()};
        long now = SystemClock.elapsedRealtime();
        double light = syncCamera.activeLight();
        if (light != camLastLight) {
            camLastLight = light;
            camLightSinceMs = now;
        }
        if (!camera.aeActive || light <= 0 || now - camLightSinceMs < 400 || now - camAeLastMs < 400) return;
        // dev08b: and only once the frames show it (long frames: the pipeline lags > 1 s)
        if (!previewFresh() && now - camLightSinceMs < freshTimeoutMs()) return;
        double[] m = aeMeasure(camera.photoMode, camera.userFormat(), camera.aeAllow);
        if (m == null) return;
        camAeLastMs = now;
        camera.aeRatio = m[0];
        camera.aeClip = m[1];
        camera.aeLight = light;
        camera.rawDark = syncCamera.rawDark;
        camera.rawMedian = syncCamera.rawMedian;
        camera.aeSeq++;
    }

    /** Tells the camera node whether the local camera is streaming (for its status). */
    private void syncCameraToNode() {
        if (camera != null && syncCamera != null) camera.streaming = syncCamera.isStreaming();
    }

    private int seenAstroStop = -1;
    private int seenLongTest = -1;                          // V0.208 dev12

    private void updateCamera() {
        applyPreviewGain(camera.previewGain);            // dev12l
        if (camera.timerEnd > 0 && countShown < 0) {     // dev11: the CONTROL's self-timer countdown
            ui.removeCallbacks(countRun);
            ui.post(countRun);
        }
        checkResetNote();                    // dev04
        remoteCamera();
        checkVideoThumb();
        if (syncCamera != null) camera.vidMissing = missingKey(syncCamera.recorder());   // item 41
        VideoRecorder.cbrWanted = camera.cbr;
        VideoRecorder.fillWanted = camera.fillLost;
        if (syncCamera != null) syncCamera.setPreviewMax(camera.previewW);
        checkSideWarning();
        Downloads.sub = camera.timelapse > 0 ? String.format(Locale.US, "Timelapse_%04d/", camera.timelapse) : "";
        if (camera.longTestSeq >= 0) {                      // V0.208 dev12: the CONTROL started the Long-frame test
            if (seenLongTest >= 0 && camera.longTestSeq > seenLongTest) runLongTest(false);
            seenLongTest = camera.longTestSeq;
        }
        longCalTick();
        if (camera.astroStopSeq >= 0) {                     // the master stopped the astro series
            if (seenAstroStop >= 0 && camera.astroStopSeq != seenAstroStop && syncCamera != null) syncCamera.stopAstro();
            seenAstroStop = camera.astroStopSeq;
        }
        showStandbyOverlay(camera.standby && SystemClock.elapsedRealtime() - camera.lastStateMs < 5000,
                "Standby\n(cameras off to save battery)\n\ntap the CONTROL phone to wake");
        boolean stateFresh = SystemClock.elapsedRealtime() - camera.lastStateMs < 5000;
        applyCameraState(stateFresh && camera.running, camera.periodNs, camera.exposureNs, camera.iso,
                camera.videoHeight, camera.photoMode, camera.photoFormat, camera.appJpeg, camera.tone);
        if (camera.photoSeq >= 0) checkPhoto(camera.photoSeq, camera.photoTime, stateFresh && camera.running);
        syncCamera.keepBurstFrames = camera.keepBurstFrames;
        syncCamera.burstDng = camera.burstDng;
        DngCompress.enabled = camera.dngCompress;            // V0.209 dev01 (#69)
        syncCamera.nightOut = camera.nightOut;
        applyHdr(camera.hdrMode, camera.brightness, camera.natural, camera.hdrPlan);
        SyncCamera.Look lk = camera.look;
        if (lk != null) syncCamera.setLook(lk);
        // dev09: a photo this phone could not take (not "busy") counts as handled, so the CONTROL does not wait
        camera.photoSeqDone = Math.max(syncCamera.lastPhotoSeq, syncCamera.failedPhotoSeq);
        cameraAeReport();
        syncLearn();                                     // dev09: learned JPEG correction -> saved + STATUS
        camera.photoErrNs = syncCamera.lastPhotoErrNs;
        syncCameraToNode();
        if (camera.captureSeq >= 0) {
            checkCapture(camera.captureSeq, camera.captureSeconds, stateFresh && camera.running,
                    captureInfo(camera.periodNs, camera.exposureNs, camera.iso));
            checkRecord(stateFresh && camera.running && camera.record, camera.recordId, camera.recStart,
                    stateFresh ? camera.recStop : 0, ownSoundNs(), camera.conformFps, camera.videoBitrate, camera.hevc,
                    captureInfo(camera.periodNs, camera.exposureNs, camera.iso));
        }

        boolean connected = SystemClock.elapsedRealtime() - camera.lastPongMs < 2000;
        SpannableStringBuilder h = new SpannableStringBuilder("CAMERA  " + camera.name() + "  ");
        dot(h, connected ? GREEN : RED);
        h.append(connected ? "connected" : "searching CONTROL phone...");
        h.append("   ").append(Downloads.SIDE_NAMES[Downloads.side]).append(" camera");
        header.setText(h);

        long cerr = camera.clockErrNs;
        long q = !connected || !syncCamera.isStreaming() ? -1
                : held("self", quality(camera.isReference(), aligner.phaseValid, aligner.phaseNs / 1e3,
                cerr < 0 ? -1 : cerr / 1e3), cerr >= 0);
        updateCameraMain(q, camera.name().replace("Pixel 7a ", "") + " · clock " + camera.clockSource
                + (aligner.aligned ? " · aligned" : camera.align && !camera.isReference() ? " · aligning" : ""));
        if (syncCamera.recorder() != null) syncCamera.recorder().noteSync(qValue(q));

        ClockEstimator.Result r = camera.estimator.compute(SystemClock.elapsedRealtimeNanos());
        SpannableStringBuilder sb = new SpannableStringBuilder();
        String m = camera.master == null ? "-" : camera.master.getHostAddress();
        sb.append(String.format(Locale.US, "Control       %s (%s)%n", m, camera.masterSource));
        if (r.valid) {
            sb.append(String.format(Locale.US, "Clock         ±%.0fus fit,%.0fus/ping,%+.1fppm%n",
                    r.offsetErrNs / 1e3, r.scatterNs / 1e3, r.driftPpm));
            sb.append(String.format(Locale.US, "RTT min/med   %.1f / %.1f ms (%.0f s)%n",
                    r.minRttNs / 1e6, r.medRttNs / 1e6, r.windowS));
        } else {
            sb.append("Clock         -\n");
        }
        sb.append("Camera        ").append(syncCamera.status()).append('\n');
        if (camera.isReference()) {
            sb.append("Phase         this camera is the reference\n");
        } else if (aligner.phaseValid) {
            sb.append("Phase error   ");
            dot(sb, colorFor(aligner.phaseNs / 1e3, false));
            sb.append(String.format(Locale.US, "%+.0f us  %s%n", aligner.phaseNs / 1e3,
                    !camera.align ? "(align off)" : aligner.aligned ? "aligned" : "aligning..."));
        } else {
            sb.append("Phase error   -\n");
        }
        sb.append(String.format(Locale.US, "Steps         %d (last %+.0f us)%n", aligner.steps,
                aligner.lastStepNs / 1e3));
        sb.append("Re-attached   ").append(String.valueOf(camera.reattachCount)).append("x\n");
        int prog = led.progressS();
        sb.append(String.format(Locale.US, "LED           y=%s pk=%d %s%n",
                led.ledY >= 0 ? Integer.toString(led.ledY) : "-", led.peak,
                prog >= 0 ? String.format(Locale.US, "capturing %d/%d s", prog, led.durationS()) : ""));
        if (!led.result.isEmpty()) sb.append("     ").append(led.result).append('\n');
        sb.append("Video         ").append(recText(syncCamera.recorder())).append('\n');
        sb.append("WB / focus    ").append(lookText(syncCamera)).append('\n');
        double nowK = estimateK(syncCamera.appliedGains);
        if (!Double.isNaN(nowK)) sb.append(String.format(Locale.US, "WB now        ≈ %.0f K%n", nowK));
        if (!syncCamera.photoStatus.isEmpty()) sb.append("Photo         ").append(syncCamera.photoStatus).append('\n');
        sb.append("Log  ").append(camera.logPath).append('\n');
        table.setText(sb);
    }

    /** Current white balance gains and focus distance measured by this camera. */
    private static String lookText(SyncCamera c) {
        android.hardware.camera2.params.RggbChannelVector g = c.appliedGains;
        float d = c.lastFocusDiopters;
        return (g == null ? "WB -" : String.format(Locale.US, "R %.3f G %.3f B %.3f%s", g.getRed(),
                g.getGreenEven(), g.getBlue(), c.appliedAwbOff ? " fixed" : "")) + ", focus "
                + (d < 0 ? "-" : focusText(d));
    }

    private static String trim(String s, int n) {
        return s.length() <= n ? s : s.substring(0, n);
    }
}
