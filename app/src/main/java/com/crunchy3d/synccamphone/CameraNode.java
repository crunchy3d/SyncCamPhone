package com.crunchy3d.synccamphone;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;

import java.io.BufferedWriter;
import java.io.OutputStreamWriter;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

/**
 * Camera side: finds the master, pings it continuously and reports clock status.
 * Re-attaches automatically when Wi-Fi reconnects or the master stops answering, and logs
 * every ping (t1..t4) to Download/CamSyncProbe/clock_*.csv for offline analysis.
 */
final class CameraNode {

    // 10 pings per second once settled (was 20: Wi-Fi power; the clock filter keeps the lowest 10 %
    // of 120 s = still ~120 samples)
    static final long PING_INTERVAL_MS = 100;
    static final long FAST_PING_INTERVAL_MS = 10; // 100 pings per second ...
    static final long FAST_PING_MS = 10_000;      // ... for the first 10 s after (re)attach
    static final long STATUS_INTERVAL_MS = 500;
    static final long NO_REPLY_REBIND_MS = 5000;

    final ClockEstimator estimator = new ClockEstimator();
    volatile InetAddress master;
    volatile String masterName = "";
    volatile String masterSource = "";
    volatile long lastPongMs;
    volatile int reattachCount;
    volatile String logPath = "";

    // control state received from the master (STATE message)
    volatile int stateSeq = -1;
    volatile boolean running, align;
    volatile long periodNs, exposureNs;
    volatile int iso;
    volatile String refId = "";
    volatile PhaseAligner.Ref ref;
    private PhaseAligner.Ref pendingRef;
    private long pendingRefMs;

    /**
     * 2026-11-29: at an HDR photo the CONTROL once sent a grid 785 us off (corrected 0.7 s later); the camera
     * followed it and back. A grid that disagrees with the current one by > 100 us is used only after it has
     * been repeated for 1.5 s (STATE is resent continuously).
     */
    private void acceptRef(PhaseAligner.Ref n) {
        PhaseAligner.Ref cur = ref;
        long nowMs = SystemClock.elapsedRealtime();
        // V0.203 dev05: a new frame time (fps change) is no jump of the grid: used at once
        if (n == null || cur == null || gridDiff(cur, n) <= 100_000
                || Math.abs(n.period - cur.period) > 0.01 * cur.period) {
            ref = n;
            pendingRef = null;
            return;
        }
        if (pendingRef == null || gridDiff(pendingRef, n) > 100_000) {
            pendingRef = n;
            pendingRefMs = nowMs;
            logEvent("grid jump " + Math.round(gridSigned(cur, n) / 1e3) + " us held");
        } else if (nowMs - pendingRefMs >= 1500) {
            ref = n;
            pendingRef = null;
            logEvent("grid jump accepted");
        }
    }

    private static double gridSigned(PhaseAligner.Ref a, PhaseAligner.Ref b) {
        double p = a.period > 0 ? a.period : b.period;
        if (p <= 0) return 0;
        double d = (double) (b.t0 - a.t0);
        return d - p * Math.rint(d / p);
    }

    private static double gridDiff(PhaseAligner.Ref a, PhaseAligner.Ref b) {
        // 2026-11-29: was > 1 us, which also held normal grids while the period estimate settled at the start;
        // only a different frame rate is a real change
        if (Math.abs(a.period - b.period) > 100_000) return Double.MAX_VALUE;
        return Math.abs(gridSigned(a, b));
    }
    volatile long lastStateMs;
    volatile int captureSeq = -1, captureSeconds;
    volatile long asymNs;                     // Wi-Fi asymmetry correction from the master
    volatile boolean record;
    volatile int recordId;
    volatile int videoHeight = 1080;
    volatile long recStart, recStop;          // master time of the first / last recorded frame
    volatile long soundOffsetNs;
    volatile boolean photoMode;
    volatile int photoSeq = -1;
    /** Called (network thread) when a state with a new photo number arrives: no wait for the UI tick. */
    volatile Runnable onNewPhoto;
    volatile long photoTime;
    volatile int photoSeqDone = -1;
    volatile int maxImg, maxVid;              // highest 3D_/2D_ img / vid number found on this phone
    // joint AE / WB (SyncNet STATUS 29-35, STATE 43-44)
    volatile boolean aeActive;
    volatile boolean standby;                 // the master put the cameras to sleep
    volatile double aeAllow = 0.001;
    volatile int aeSeq;
    volatile double aeRatio = Double.NaN, aeLight, aeClip;
    volatile float rawDark = Float.NaN, rawMedian = Float.NaN;
    volatile float[] awb;
    private int prevPhotoSeq = -1;           // set by the activity
    volatile SyncCamera.Look look;            // white balance + focus from the master
    volatile int photoAspect;
    volatile int photoFormat;
    volatile int conformFps;
    volatile int videoBitrate;
    volatile boolean hevc;
    volatile boolean appJpeg;
    volatile int tone;
    volatile boolean keepBurstFrames;
    volatile int jpegQuality = 95;
    volatile int sharpLevel = MergeCore.SHARP_DEFAULT;
    volatile int lightColour = MergeCore.LIGHT_DEFAULT;  // V0.205 dev05 (STATE 70): astro light colour
    volatile boolean leveller = true;                    // V0.206 dev01 (STATE 71): the CONTROL's leveller setting
    volatile boolean levelLine = true, levelDashed = true;   // V0.206 dev05 (STATE 72, 73): the CONTROL's line choice
    volatile int clarityLevel = MergeCore.CLARITY_DEFAULT;
    volatile int astroStopSeq = -1;
    volatile int longTestSeq = -1;            // V0.208 dev12: +1 from the CONTROL = run the Long-frame test
    volatile boolean dngCompress = true;      // V0.209 dev01 (#69): lossless compressed DNGs (STATE 78)
    volatile float previewGain = 1f;          // V0.208 dev12l: the CONTROL's brightening of the live picture
    volatile int nightOut = -1;               // night mode: the user's format (photoFormat is then 3)
    volatile int gpuMode;                     // MergeCore.GPU_NAMES
    volatile int remoteMode;                  // item 20: remote trigger of another camera app
    volatile int lens;                        // the master's lens (Lenses kind)
    volatile long timerEnd;                   // V0.203 dev11 (STATE 69): the CONTROL's self-timer, master ns
    volatile boolean jpegLearn;               // V0.203 dev09 (STATE 67/68): JPEG AE learning
    volatile double jpegKApplied = 1, ownJpegK = 1;
    volatile boolean burstDng = true;         // V0.203 dev08 (STATE 66): HDR+ / Astro save the merged DNG
    volatile boolean frontOff;                // V0.110 (STATE 65): the CONTROL hides the front lens from the chips
    volatile boolean fillLost;                // fill lost video frames (STATE 57)
    volatile int syncCtrl;                    // DEVELOPMENT (#46): 0 classic, 1 PI (STATE 58), divisors 59 / 60
    volatile double piKp = 30, piKi = 1000;
    volatile double uiMinUs = -10, uiMaxUs = 10;     // STATE 61 / 62
    volatile double qUs;                             // STATE 63: line step of the frame duration, 0 = auto
    volatile double rateWinS = 30;                   // STATE 64: P + rate window (s)
    volatile int previewW = 1920;             // preview width limit (STATE 56)
    volatile boolean cbr;                     // constant video bitrate
    volatile int timelapse;                   // 0, or the folder number of the running time-lapse
    volatile String sideWarn = "-";           // the CONTROL phone's same-side warning, or "-"
    // item 38 (2026-11-24): tap focus on a camera phone (CONTROL without a camera): the measured distance
    // goes to the CONTROL phone (STATUS 37-39), which sets it for all phones
    volatile int focusSeq;
    volatile float focusTapD;
    volatile int focusTapSharp;
    volatile String vidMissing = "-";       // item 41: "#5 1 frame missing at 0:07.2" (STATUS 40)
    volatile long tsOffsetUs;               // V0.109: this phone's timestamp offset (STATUS 41, Info table)
    volatile int lensInUse = -1;              // the lens this camera uses (sent in STATUS 36)

    /** The format the user chose (the AE meters for it). */
    int userFormat() {
        return nightOut >= 0 ? nightOut : photoFormat;
    }
    volatile int hdrMode = PhotoBurst.MODE_AUTO, brightness;
    volatile boolean natural;
    volatile String hdrPlan = "-";
    volatile boolean toneShare;
    volatile int toneSeq = -1;                // the master's rendering of HDR burst #toneSeq
    volatile String toneText;
    volatile int tone0Seq = -1;               // V0.203 dev17: the early part (before the master's fusion)
    volatile String tone0Text;
    volatile long tone0AtNs = Long.MIN_VALUE;   // V0.210 dev07 (#68i-b): first arrival of the early part (master clock)
    volatile int blackSeq = -1, blackLevel = -1;   // V0.203 dev05: the master's black point of HDR burst #blackSeq
    // dev04: the CONTROL's "Reset settings" also on the camera phones: this phone's stored CONTROL settings
    // (prefs "master") are cleared; the activity shows a note when resetCount changes
    volatile int resetCount;
    private String lastResetId = "";
    volatile long photoErrNs;
    volatile int recFrames = -1;              // set by the activity, -1 = not recording

    // local camera, set by the activity (for the status message)
    volatile PhaseAligner aligner;
    volatile LedCapture led;
    volatile boolean streaming;

    // cached clock fit for fast per-frame conversion: offset(t) = a + b * (t - tc)
    private volatile double[] conversion;

    private final Context ctx;
    private final String id, name;
    private volatile DatagramSocket socket;
    private volatile Network boundNetwork;
    private volatile long lastRebindMs;
    private Thread rxThread, txThread;
    private volatile boolean netActive;
    private WifiManager.MulticastLock multicastLock;
    private WifiManager.WifiLock wifiLock;
    private ConnectivityManager.NetworkCallback networkCallback;

    private final Object logLock = new Object();
    private BufferedWriter log;

    CameraNode(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.id = SyncNet.deviceId(ctx);
        this.name = SyncNet.deviceName(ctx);
    }

    String name() {
        return name;
    }

    @SuppressWarnings("deprecation")
    void start() {
        WifiManager wm = ctx.getSystemService(WifiManager.class);
        multicastLock = wm.createMulticastLock(App.NAME);
        multicastLock.acquire();
        int mode = Build.VERSION.SDK_INT >= 29 ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
        wifiLock = wm.createWifiLock(mode, App.NAME);
        wifiLock.acquire();
        openLog();
        loadPrior();

        netActive = true;
        rebind(SyncNet.wifiNetwork(ctx), "start");

        // Re-attach whenever a (new) Wi-Fi network appears, e.g. after the hotspot restarted.
        NetworkRequest req = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build();
        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network n) {
                if (!n.equals(boundNetwork)) rebind(n, "Wi-Fi connected");
            }
            @Override public void onLost(Network n) {
                logEvent("Wi-Fi lost");
            }
        };
        ctx.getSystemService(ConnectivityManager.class).registerNetworkCallback(req, networkCallback);

        rxThread = new Thread(this::receiveLoop, "camera-rx");
        txThread = new Thread(this::sendLoop, "camera-tx");
        rxThread.start();
        txThread.start();
    }

    void stop() {
        netActive = false;
        try {
            ctx.getSystemService(ConnectivityManager.class).unregisterNetworkCallback(networkCallback);
        } catch (Exception ignored) {
        }
        DatagramSocket s = socket;
        if (s != null) s.close();
        if (txThread != null) txThread.interrupt();
        if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        synchronized (logLock) {
            try {
                if (log != null) log.close();
            } catch (Exception ignored) {
            }
            log = null;
        }
    }

    String id() {
        return id;
    }

    /**
     * Converts a local elapsedRealtime timestamp (ns) to master time (MIN_VALUE if unknown).
     * The ping offset is biased by the Wi-Fi delay asymmetry; asymNs (from the master) removes it.
     */
    /** Rate of the master clock against ours (c1 of the conversion, dimensionless), 0 if unknown. */
    double clockRate() {
        double[] c = conversion;
        return c == null ? 0 : c[1];
    }

    long toMaster(long localNs) {
        double[] c = conversion;
        if (c == null) return Long.MIN_VALUE;
        return localNs + Math.round(c[0] + c[1] * (localNs - c[2])) - effAsymNs();
    }

    /** The asymmetry correction in use: the master's manual value, or this phone model's own. */
    long effAsymNs() {
        long a = asymNs;
        return a == MasterNode.AUTO ? SyncActivity.modelDefaults()[0] * 1000L : a;
    }

    // Clock fit remembered across app restarts (valid while neither phone rebooted): used until
    // the fresh fit has 30 s of data, if the first fresh pings agree with it within 2 ms.
    private static final long PRIOR_MAX_AGE_NS = 30L * 60 * 1_000_000_000L;
    private volatile double[] prior;          // {offsetNs at tc, drift (ns/ns), tc}
    private volatile String priorMaster = "";
    private volatile String priorMasterName = "";     // the CONTROL phone's name (model + ANDROID_ID tail)
    private volatile long priorSavedNs;
    private long lastPriorSaveMs;
    volatile long clockErrNs = -1;            // uncertainty of the conversion in use (-1 = none)
    volatile String clockSource = "-";

    private void loadPrior() {
        android.content.SharedPreferences p = ctx.getSharedPreferences("clock", Context.MODE_PRIVATE);
        long saved = p.getLong("saved", 0), now = SystemClock.elapsedRealtimeNanos();
        if (saved <= 0 || saved > now || now - saved > PRIOR_MAX_AGE_NS) return;   // rebooted or old
        prior = new double[]{Double.longBitsToDouble(p.getLong("a", 0)), Double.longBitsToDouble(p.getLong("b", 0)),
                p.getLong("tc", 0)};
        priorMaster = p.getString("master", "");
        priorMasterName = p.getString("masterName", "");
        priorSavedNs = saved;
        logEvent("clock prior loaded, age " + (now - saved) / 1_000_000_000L + " s");
    }

    private void savePrior(ClockEstimator.Result r, long now) {
        InetAddress m = master;
        if (m == null || App.resetting) return;
        ctx.getSharedPreferences("clock", Context.MODE_PRIVATE).edit()
                .putLong("a", Double.doubleToLongBits(r.offsetNs))
                .putLong("b", Double.doubleToLongBits(r.driftPpm * 1e-6))
                .putLong("tc", now).putLong("saved", now).putString("master", m.getHostAddress())
                .putString("masterName", masterName).apply();
    }

    private void updateConversion() {
        long now = SystemClock.elapsedRealtimeNanos();
        ClockEstimator.Result r = estimator.compute(now);
        double[] fit = r.valid && r.used >= 8 ? new double[]{r.offsetNs, r.driftPpm * 1e-6, now} : null;
        double[] pr = prior;
        // 2026-11-29: the prior was always dropped: at the start the master is only the guessed Wi-Fi gateway
        // (192.168.88.1), the real CONTROL comes with its beacon <1 s later. Decide only once the beacon is
        // there, and compare the CONTROL phone's name (stable), not its IP address (changes with the network).
        if (pr != null && !masterName.isEmpty()) {
            InetAddress m = master;
            boolean sameMaster = !priorMasterName.isEmpty() ? priorMasterName.equals(masterName)
                    : m != null && m.getHostAddress().equals(priorMaster);
            double predicted = pr[0] + pr[1] * (now - pr[2]);
            // 2026-11-29: a fit of the first ~0.2 s (8 slow pings, Wi-Fi waking up) disagreed by 9 ms and dropped
            // a good prior: judge the disagreement only with a fit of >= 10 s
            if (!sameMaster || (fit != null && r.windowS >= 10 && Math.abs(fit[0] - predicted) > 2_000_000)) {
                logEvent("clock prior dropped (" + (sameMaster ? "disagrees by "
                        + Math.round((fit[0] - predicted) / 1e3) + " us" : "other master") + ")");
                prior = pr = null;
            }
        }
        double ageS = (now - priorSavedNs) / 1e9;
        long priorErr = (long) (20_000 + 0.02e-6 * ageS * 1e9);  // ~20 us + 0.02 ppm (user: age slowly)
        // 2026-11-28 (user): no hard switch from the remembered fit to the fresh one (the young fit jumped by
        // up to 100 us and the PI moved the camera with it): both are combined, weighted by 1/uncertainty^2.
        // The remembered one counts fully at first; its uncertainty grows with its age, so the fresh fit takes
        // over smoothly as its window grows.
        if (pr != null && fit == null) {
            conversion = pr;
            clockErrNs = priorErr;
            clockSource = "remembered";
        } else if (pr != null) {
            // 2026-11-29: the young fit claimed ~8 us after a few seconds but jumped by 80-130 us at 10 s; its
            // real uncertainty is far larger while the window is short: + 30 us * 10 s / window
            // 2026-11-29: scaled with the Wi-Fi quality: 30 us per 1 ms of the fastest round trip (min 30 us);
            // with 3.5-5 ms round trips the fastest pings scattered by +-200 us and the young fit moved the clock
            double young = Math.max(30_000, 0.03 * r.minRttNs) * 10 / Math.max(1, r.windowS);
            double sf = Math.max(1_000, Math.hypot(r.offsetErrNs, young)), sp = Math.max(1_000, priorErr);
            double wf = 1 / (sf * sf), wp = 1 / (sp * sp), w = wf + wp;
            double offP = pr[0] + pr[1] * (now - pr[2]);
            double off = (wp * offP + wf * fit[0]) / w;
            double drift = (wp * pr[1] + wf * fit[1]) / w;
            conversion = new double[]{off, drift, now};
            clockErrNs = (long) (1 / Math.sqrt(w));
            clockSource = String.format(java.util.Locale.US, "fit %d s + remembered %.0f%%",
                    Math.round(r.windowS), 100 * wp / w);
        } else {
            conversion = fit;
            clockErrNs = fit == null ? -1 : (long) r.offsetErrNs;
            clockSource = fit == null ? "-" : "fit " + Math.round(r.windowS) + " s";
        }
        long nowMs = SystemClock.elapsedRealtime();
        if (fit != null && r.windowS >= 60 && nowMs - lastPriorSaveMs > 10_000) {
            savePrior(r, now);
            saveDrift(r);
            lastPriorSaveMs = nowMs;
        }
    }

    // V0.110 dev03 (#47 + #11, user 2026-12-05): the drift per CONTROL phone, kept for good (prefs "drift", key =
    // the CONTROL's name); the clock fit starts from it at every start (ClockEstimator.savedDrift)
    private String driftFor = "";

    private void loadDrift(String name) {
        if (name == null || name.isEmpty() || name.equals(driftFor)) return;
        driftFor = name;
        sharedDrift = Double.NaN;
        android.content.SharedPreferences p = ctx.getSharedPreferences("drift", Context.MODE_PRIVATE);
        String key = "d_" + name;
        if (p.contains(key)) {
            estimator.savedDrift = p.getFloat(key, 0f);
            logEvent(String.format(java.util.Locale.US, "saved drift for %s: %.3f ppm", name,
                    estimator.savedDrift / 1e3));
        } else {
            estimator.savedDrift = Double.NaN;
            logEvent("no saved drift for " + name + " (first pairing)");
        }
    }

    // dev04 (user 2026-12-05): the value saved is the drift of the last <= 10 min of this session (not the
    // 120 s fit, which is good only to +-1-2 ppm on a busy Wi-Fi); no averaging over sessions, never aged.
    // dev06 (user 2026-12-05): a restart, Wi-Fi change or lost contact empties the window, so the pieces (each
    // connection of >= 60 s) of the last 10 min are combined, weighted by their length (prefs "drift" key
    // "s_<CONTROL>" = "id:drift:spanS:endWallMs;..."). Nothing in the last 10 min: the last value stays.
    private static final long PIECES_MS = 600_000;
    private long lastDriftLogMs;
    private int pieceResets = -1;
    private long pieceId;
    /** dev06: the drift last saved (ns/s, NaN = none this session), sent to the CONTROL in STATUS 43. */
    volatile double sharedDrift = Double.NaN;

    private void saveDrift(ClockEstimator.Result r) {
        if (App.resetting || driftFor.isEmpty() || !driftFor.equals(masterName)) return;
        double d = estimator.longDrift();
        if (Double.isNaN(d)) return;
        double span = Math.min(600, estimator.longSpanS());
        long wall = System.currentTimeMillis();
        if (estimator.resets != pieceResets) {           // a new connection = a new piece
            pieceResets = estimator.resets;
            pieceId = wall;
        }
        android.content.SharedPreferences p = ctx.getSharedPreferences("drift", Context.MODE_PRIVATE);
        StringBuilder keep = new StringBuilder();
        double sw = span, swd = span * d;
        int n = 1;
        for (String piece : p.getString("s_" + driftFor, "").split(";")) {
            String[] q = piece.split(":");
            if (q.length < 4) continue;
            try {
                long id = Long.parseLong(q[0]), end = Long.parseLong(q[3]);
                double pd = Double.parseDouble(q[1]), ps = Double.parseDouble(q[2]);
                if (id == pieceId || end < wall - PIECES_MS || end > wall) continue;
                keep.append(piece).append(';');
                sw += ps;
                swd += ps * pd;
                n++;
            } catch (NumberFormatException ignored) {
            }
        }
        keep.append(pieceId).append(':').append(String.format(java.util.Locale.US, "%.1f:%.0f", d, span))
                .append(':').append(wall);
        double comb = swd / sw;
        p.edit().putFloat("d_" + driftFor, (float) comb).putString("s_" + driftFor, keep.toString()).apply();
        sharedDrift = comb;
        long nowMs = SystemClock.elapsedRealtime();
        if (nowMs - lastDriftLogMs >= 60_000) {
            lastDriftLogMs = nowMs;
            logEvent(String.format(java.util.Locale.US, "drift saved %.3f ppm (%d piece%s of the last 10 min; "
                    + "this one %.3f ppm over %.0f s; 120 s fit %.3f)", comb / 1e3, n, n == 1 ? "" : "s", d / 1e3,
                    span, r.driftPpm));
        }
    }

    // ------------------------------------------------------------------ socket handling

    /** (Re)creates the UDP socket bound to the given Wi-Fi network. */
    private synchronized void rebind(Network n, String reason) {
        if (!netActive) return;
        DatagramSocket old = socket;
        socket = null;
        if (old != null) old.close();
        try {
            DatagramSocket s = new DatagramSocket(null);
            s.setReuseAddress(true);
            s.setBroadcast(true);
            s.bind(new InetSocketAddress(SyncNet.PORT));
            // The hotspot has no internet, so Android may prefer mobile data: bind to Wi-Fi explicitly.
            if (n != null) {
                try {
                    n.bindSocket(s);
                } catch (Exception ignored) {
                }
            }
            InetAddress gw = SyncNet.wifiGateway(ctx, n);
            if (gw != null && !gw.equals(master)) {
                master = gw;
                masterSource = "Wi-Fi gateway";
            }
            boundNetwork = n;
            socket = s;
        } catch (Exception e) {
            logEvent("socket error: " + e.getMessage());
        }
        estimator.reset();
        conversion = null;
        lastRebindMs = SystemClock.elapsedRealtime();
        if (!"start".equals(reason)) reattachCount++;
        logEvent("attach (" + reason + "), master " + (master == null ? "-" : master.getHostAddress()));
    }

    private void receiveLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        // 2026-11-28: was 512 bytes. A STATE with an HDR plan + photo time grew past 512 on the Pixel 10 Pro:
        // the cut message failed to parse, the state went stale and the camera stopped for good.
        byte[] buf = new byte[8192];
        DatagramPacket p = new DatagramPacket(buf, buf.length);
        while (netActive) {
            DatagramSocket s = socket;
            if (s == null) {
                SystemClock.sleep(50);
                continue;
            }
            try {
                p.setLength(buf.length);
                s.receive(p);
                long t4 = SystemClock.elapsedRealtimeNanos();
                String[] f = SyncNet.parse(p);
                if (f == null) continue;
                if (SyncNet.PONG.equals(f[0]) && f.length >= 5) {
                    long t1 = Long.parseLong(f[2]), t2 = Long.parseLong(f[3]), t3 = Long.parseLong(f[4]);
                    estimator.add(t1, t2, t3, t4);
                    lastPongMs = SystemClock.elapsedRealtime();
                    logSample(t1, t2, t3, t4);
                } else if (SyncNet.TONEB.equals(f[0]) && f.length >= 3) {
                    blackLevel = Integer.parseInt(f[2]);
                    blackSeq = Integer.parseInt(f[1]);
                } else if (SyncNet.TONE.equals(f[0]) && f.length >= 3) {
                    // the payload itself contains '|': everything after the sequence number
                    StringBuilder tb = new StringBuilder();
                    for (int i = 2; i < f.length; i++) tb.append(i > 2 ? "|" : "").append(f[i]);
                    toneText = tb.toString();
                    toneSeq = Integer.parseInt(f[1]);
                } else if (SyncNet.TONE0.equals(f[0]) && f.length >= 3) {     // V0.203 dev17: the early part
                    StringBuilder tb = new StringBuilder();
                    for (int i = 2; i < f.length; i++) tb.append(i > 2 ? "|" : "").append(f[i]);
                    int sq = Integer.parseInt(f[1]);
                    if (sq != tone0Seq) tone0AtNs = toMaster(t4);         // #68i-b: the first of the 3 copies
                    tone0Text = tb.toString();
                    tone0Seq = sq;
                } else if (SyncNet.RESET.equals(f[0]) && f.length >= 2) {
                    if (!f[1].equals(lastResetId)) {      // sent 3x: once is enough
                        lastResetId = f[1];
                        ctx.getSharedPreferences("master", Context.MODE_PRIVATE).edit().clear().commit();
                        logEvent("settings reset by the CONTROL");
                        resetCount++;
                    }
                } else if (SyncNet.STATE.equals(f[0]) && f.length >= SyncNet.STATE_FIELDS) {
                    handleState(f);
                } else if (SyncNet.BEACON.equals(f[0]) && f.length >= 2) {
                    InetAddress from = p.getAddress();
                    if (!from.equals(master)) {
                        estimator.reset();
                        conversion = null;
                        master = from;
                        logEvent("master from beacon: " + from.getHostAddress());
                    }
                    masterName = f[1];
                    masterSource = "beacon";
                    loadDrift(masterName);
                }
            } catch (Exception e) {
                if (!netActive) return;
                android.util.Log.w("SyncCamera", "camera node: receive/parse failed", e);
                SystemClock.sleep(20);   // socket replaced or closed during rebind
            }
        }
    }

    private void handleState(String[] f) {
        int seq = Integer.parseInt(f[1]);
        if (seq != stateSeq) {
            logEvent("state " + String.join("|", f));
            stateSeq = seq;
        }
        running = "1".equals(f[2]);
        periodNs = Long.parseLong(f[3]);
        exposureNs = Long.parseLong(f[4]);
        iso = Integer.parseInt(f[5]);
        align = "1".equals(f[6]);
        refId = f[7];
        acceptRef("1".equals(f[8]) ? new PhaseAligner.Ref(Long.parseLong(f[9]), Double.parseDouble(f[10])) : null);
        captureSeconds = Integer.parseInt(f[12]);
        captureSeq = Integer.parseInt(f[11]);
        asymNs = Long.parseLong(f[13]);
        record = "1".equals(f[14]);
        recordId = Integer.parseInt(f[15]);
        videoHeight = Integer.parseInt(f[16]);
        recStart = Long.parseLong(f[17]);
        recStop = Long.parseLong(f[18]);
        soundOffsetNs = Long.parseLong(f[19]);
        photoMode = "1".equals(f[20]);
        photoSeq = Integer.parseInt(f[21]);
        photoTime = Long.parseLong(f[22]);
        look = new SyncCamera.Look(Integer.parseInt(f[23]), Integer.parseInt(f[24]), SyncNet.floats(f[25]),
                SyncNet.ints(f[26]), "1".equals(f[27]), Float.parseFloat(f[28]));
        photoAspect = Integer.parseInt(f[29]);
        photoFormat = Integer.parseInt(f[30]);
        conformFps = Integer.parseInt(f[31]);
        videoBitrate = Integer.parseInt(f[32]);
        hevc = "1".equals(f[33]);
        appJpeg = "1".equals(f[34]);
        tone = Integer.parseInt(f[35]);
        keepBurstFrames = "1".equals(f[36]);
        hdrMode = f.length > 37 ? Integer.parseInt(f[37]) : PhotoBurst.MODE_AUTO;
        brightness = f.length > 38 ? Integer.parseInt(f[38]) : 0;
        natural = f.length > 39 && "1".equals(f[39]);
        hdrPlan = f.length > 40 ? f[40] : "-";
        toneShare = f.length > 41 && "1".equals(f[41]);
        jpegQuality = f.length > 42 ? Math.max(50, Math.min(100, Integer.parseInt(f[42]))) : 95;
        aeActive = f.length > 44 && "1".equals(f[43]);
        if (f.length > 44) aeAllow = Double.parseDouble(f[44]);
        standby = f.length > 45 && "1".equals(f[45]);
        sharpLevel = f.length > 46 ? Math.max(0, Math.min(MergeCore.SHARP_AMOUNTS.length - 1, Integer.parseInt(f[46])))
                : MergeCore.SHARP_DEFAULT;
        clarityLevel = f.length > 47 ? Math.max(0, Math.min(MergeCore.CLARITY_AMOUNTS.length - 1,
                Integer.parseInt(f[47]))) : MergeCore.CLARITY_DEFAULT;
        lightColour = f.length > 70 ? Math.max(0, Math.min(MergeCore.LIGHT_NAMES.length - 1, Integer.parseInt(f[70])))
                : MergeCore.LIGHT_DEFAULT;
        leveller = f.length <= 71 || !"0".equals(f[71]);
        levelLine = f.length <= 72 || !"0".equals(f[72]);
        levelDashed = f.length <= 73 || !"0".equals(f[73]);
        if (f.length > 74) LongCheck.control = f[74];         // V0.208 dev11: the CONTROL's long block landing
        if (f.length > 75) LongCal.latMax = Integer.parseInt(f[75]);   // V0.208 dev12
        if (f.length > 76) longTestSeq = Integer.parseInt(f[76]);
        previewGain = f.length > 77 ? Float.parseFloat(f[77]) : 1f;   // V0.208 dev12l
        dngCompress = f.length <= 78 || !"0".equals(f[78]);           // V0.209 dev01 (#69)
        if (f.length > 48) astroStopSeq = Integer.parseInt(f[48]);
        nightOut = f.length > 49 ? Integer.parseInt(f[49]) : -1;
        gpuMode = f.length > 50 ? Math.max(0, Math.min(MergeCore.GPU_NAMES.length - 1, Integer.parseInt(f[50]))) : 0;
        remoteMode = f.length > 51 ? Integer.parseInt(f[51]) : 0;
        lens = f.length > 52 ? Integer.parseInt(f[52]) : 0;
        cbr = f.length > 53 && "1".equals(f[53]);
        timelapse = f.length > 54 ? Integer.parseInt(f[54]) : 0;
        sideWarn = f.length > 55 ? f[55] : "-";
        previewW = f.length > 56 ? Integer.parseInt(f[56]) : 1920;
        fillLost = f.length > 57 && "1".equals(f[57]);
        syncCtrl = f.length > 58 ? Integer.parseInt(f[58]) : 0;               // DEVELOPMENT (#46)
        if (f.length > 60) {
            piKp = Double.parseDouble(f[59]);
            piKi = Double.parseDouble(f[60]);
        }
        if (f.length > 62) {
            uiMinUs = Double.parseDouble(f[61]);
            uiMaxUs = Double.parseDouble(f[62]);
        }
        qUs = f.length > 63 ? Double.parseDouble(f[63]) : 0;
        rateWinS = f.length > 64 ? Double.parseDouble(f[64]) : 30;
        frontOff = f.length > 65 && "1".equals(f[65]);
        burstDng = f.length <= 66 || "1".equals(f[66]);
        jpegLearn = f.length > 68 && "1".equals(f[67]);
        try {
            timerEnd = f.length > 69 ? Long.parseLong(f[69]) : 0;
        } catch (NumberFormatException e) {
            timerEnd = 0;
        }
        try {
            jpegKApplied = f.length > 68 ? Double.parseDouble(f[68]) : 1;
        } catch (NumberFormatException e) {
            jpegKApplied = 1;
        }           // older CONTROL: always (as before)
        lastStateMs = SystemClock.elapsedRealtime();
        Runnable np = onNewPhoto;
        if (np != null && photoSeq != prevPhotoSeq) np.run();
        prevPhotoSeq = photoSeq;
    }

    /** True if this camera is the phase reference (it must not steer itself). */
    boolean isReference() {
        return id.equals(refId);
    }

    private void sendLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        long seq = 0;
        long lastFlush = SystemClock.elapsedRealtime();
        long lastConversion = 0;
        long lastStatusMs = 0;
        while (netActive) {
            if (SystemClock.elapsedRealtime() - lastConversion >= 200) {
                updateConversion();
                lastConversion = SystemClock.elapsedRealtime();
            }
            long nowMs = SystemClock.elapsedRealtime();
            if (nowMs - Math.max(lastPongMs, lastRebindMs) > NO_REPLY_REBIND_MS) {
                rebind(SyncNet.wifiNetwork(ctx), "no reply for 5 s");
            }
            InetAddress m = master;
            DatagramSocket s = socket;
            if (m != null && s != null) {
                try {
                    seq++;
                    long t1 = SystemClock.elapsedRealtimeNanos();
                    byte[] out = SyncNet.msg(SyncNet.PING, seq, t1);
                    s.send(new DatagramPacket(out, out.length, m, SyncNet.PORT));
                    if (nowMs - lastStatusMs >= STATUS_INTERVAL_MS) {
                        lastStatusMs = nowMs;
                        sendStatus(s, m);
                    }
                } catch (Exception ignored) {
                }
            }
            if (nowMs - lastFlush > 5000) {
                flushLog();
                lastFlush = nowMs;
            }
            try {
                Thread.sleep(nowMs - lastRebindMs < FAST_PING_MS ? FAST_PING_INTERVAL_MS : PING_INTERVAL_MS);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void sendStatus(DatagramSocket s, InetAddress m) throws Exception {
        ClockEstimator.Result r = estimator.compute(SystemClock.elapsedRealtimeNanos());
        if (!r.valid) return;
        PhaseAligner a = aligner;
        boolean phaseValid = a != null && a.phaseValid;
        boolean ownValid = a != null && a.ownValid;
        if (streaming && a != null) {
            // "# <t> phase <phaseNs|nan> <aligned> <steps> <lastStepNs> <clockOffsetNs> <clockErrNs>
            //  <driftNsPerS|nan> <rawPhaseNs|nan> <coarseSteps> (phase = filtered once aligned)"
            logEvent(String.format(java.util.Locale.US, "phase %s %d %d %.0f %.0f %.0f %s %s %.0f",
                    phaseValid ? String.format(java.util.Locale.US, "%.0f", a.phaseNs) : "nan",
                    a.aligned ? 1 : 0, a.steps, a.lastStepNs, r.offsetNs, r.offsetErrNs,
                    a.driftValid ? String.format(java.util.Locale.US, "%.0f", a.driftNsPerS) : "nan",
                    Double.isNaN(a.rawPhaseNs) ? "nan" : String.format(java.util.Locale.US, "%.0f", a.rawPhaseNs),
                    (double) a.coarseSteps));   // + unfiltered phase, coarse steps (#5 filter)
        }
        byte[] out = SyncNet.msg(SyncNet.STATUS, id, name.replace('|', '/'),
                Math.round(r.offsetNs), clockErrNs >= 0 ? clockErrNs : Math.round(r.offsetErrNs),
                Math.round(r.scatterNs),
                Math.round(r.minRttNs), Math.round(r.medRttNs), Math.round(r.driftPpm * 1e3),
                Math.round(r.residualNs), r.used, Math.round(r.windowS),
                streaming ? 1 : 0, phaseValid ? 1 : 0, phaseValid ? Math.round(a.phaseNs) : 0,
                ownValid ? 1 : 0, ownValid ? a.ownT0 : 0, ownValid ? a.ownPeriodNs : 0,
                a != null ? a.steps : 0, a != null && a.aligned ? 1 : 0,
                led != null ? led.progressS() : -1, led != null ? led.ledY : -1, led != null ? led.peak : 0,
                recFrames, photoSeqDone, photoErrNs,
                Downloads.side, Math.max(Math.max(maxImg, photoSeqDone), Downloads.clashImg),
                Math.max(maxVid, Downloads.clashVid),
                aeSeq, Double.isNaN(aeRatio) ? 1.0 : aeRatio, aeLight, aeClip,
                Float.isNaN(rawDark) ? -1f : rawDark, Float.isNaN(rawMedian) ? -1f : rawMedian, SyncNet.join(awb),
                lensInUse, focusSeq, focusTapD, focusTapSharp, vidMissing, tsOffsetUs, Downloads.clash,
                Double.isNaN(sharedDrift) ? "-" : String.format(java.util.Locale.US, "%.1f", sharedDrift),
                String.format(java.util.Locale.US, "%.4f", ownJpegK), Leveller.I.statusField(),
                LongCheck.own,                                    // 46: V0.208 dev11 long block landing
                LongCal.own == null ? "-" : LongCal.own.field(),    // 47: V0.208 dev12 Long-frame test
                PhotoBurst.alert.isEmpty() ? "-" : PhotoBurst.alert.replace('|', '^').replace('\n', '^'));  // 48: dev12g
        s.send(new DatagramPacket(out, out.length, m, SyncNet.PORT));
    }

    // ------------------------------------------------------------------ raw log

    private void openLog() {
        try {
            Downloads.Out out = Downloads.open(ctx, "Info/" + Downloads.fileName("clock", "csv"), "text/csv");
            synchronized (logLock) {
                log = new BufferedWriter(new OutputStreamWriter(out.stream, StandardCharsets.US_ASCII), 1 << 16);
                log.write("# " + App.TITLE + " clock log, " + name + ", all times elapsedRealtime ns\n");
                log.write("# t1 = camera send, t2 = master receive, t3 = master send, t4 = camera receive\n");
                log.write("t1,t2,t3,t4\n");
            }
            logPath = out.path;
        } catch (Exception e) {
            logPath = "(log failed: " + e.getMessage() + ")";
        }
    }

    private void logSample(long t1, long t2, long t3, long t4) {
        synchronized (logLock) {
            if (log == null) return;
            try {
                log.write(t1 + "," + t2 + "," + t3 + "," + t4 + "\n");
            } catch (Exception ignored) {
            }
        }
    }

    private void logEvent(String text) {
        synchronized (logLock) {
            if (log == null) return;
            try {
                log.write("# " + SystemClock.elapsedRealtimeNanos() + " " + text + "\n");
            } catch (Exception ignored) {
            }
        }
    }

    private void flushLog() {
        synchronized (logLock) {
            try {
                if (log != null) log.flush();
            } catch (Exception ignored) {
            }
        }
    }
}
