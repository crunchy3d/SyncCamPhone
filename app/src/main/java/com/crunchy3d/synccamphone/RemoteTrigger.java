package com.crunchy3d.synccamphone;

import android.content.Context;
import android.os.SystemClock;

import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Item 20 (2026-11-19, experiment): REMOTE TRIGGER of another camera app (Google Camera). Our cameras are
 * off, only the Wi-Fi clock sync runs (RemoteService keeps the app alive in the background); a tap on the
 * floating button (master) gives a common moment T; at T every phone's TapService clicks the other
 * app's shutter. The tap times are logged (Android/data/com.crunchy3d.synccamphone/files/remote_taps.txt).
 */
final class RemoteTrigger {
    static final long LEAD_NS = 400_000_000L;         // T = tap on the button + 0.4 s (Wi-Fi delivery)
    static volatile Runnable onFloatTap;              // master: what the floating button does
    static volatile Context appCtx;

    private RemoteTrigger() {
    }

    private static Boolean available;

    /**
     * V0.109 dev10 (user 2026-12-05): false if this build has no remote trigger - an app that includes
     * SyncCamPhone for Google Play (3DDualCam) removes TapService, RemoteService and the "display over other
     * apps" permission from the merged manifest. The SYSTEM tab then shows "not available" instead of a
     * button that opens a settings screen where the app is not listed.
     */
    static synchronized boolean available(Context c) {
        if (available != null) return available;
        boolean ok = false;
        try {
            android.content.pm.PackageManager pm = c.getPackageManager();
            String pkg = c.getPackageName();
            pm.getServiceInfo(new android.content.ComponentName(pkg, TapService.class.getName()), 0);
            pm.getServiceInfo(new android.content.ComponentName(pkg, RemoteService.class.getName()), 0);
            String[] req = pm.getPackageInfo(pkg, android.content.pm.PackageManager.GET_PERMISSIONS).requestedPermissions;
            if (req != null) for (String p : req)
                if (android.Manifest.permission.SYSTEM_ALERT_WINDOW.equals(p)) ok = true;
        } catch (Exception e) {                       // NameNotFoundException: a component was removed
            ok = false;
        }
        available = ok;
        return ok;
    }

    /** At the local time targetNs (elapsedRealtimeNanos): click the shutter; the timing is logged. */
    static void tapAt(long targetNs, String tag) {
        new Thread(() -> {
            try {
                // the shutter is looked up ~150 ms before (the search takes a few ms), clicked at T
                long pre = (targetNs - 150_000_000L - SystemClock.elapsedRealtimeNanos()) / 1_000_000L;
                if (pre > 0) Thread.sleep(pre);
                TapService.prepare();
                long wait = (targetNs - 3_000_000L - SystemClock.elapsedRealtimeNanos()) / 1_000_000L;
                if (wait > 0) Thread.sleep(wait);
                while (SystemClock.elapsedRealtimeNanos() < targetNs) Thread.onSpinWait();
                long t0 = SystemClock.elapsedRealtimeNanos();
                String how = TapService.tap();
                long t1 = SystemClock.elapsedRealtimeNanos();
                log(String.format(Locale.US, "%s: tap %+.2f ms after T (call %.1f ms) - %s", tag,
                        (t0 - targetNs) / 1e6, (t1 - t0) / 1e6, how));
            } catch (Throwable e) {
                log(tag + ": tap failed: " + e);
            }
        }, "remote-tap").start();
    }

    static synchronized void log(String s) {
        android.util.Log.i("CamSyncRemote", s);
        Context c = appCtx;
        if (c == null) return;
        try {
            File f = new File(c.getExternalFilesDir(null), "remote_taps.txt");
            try (FileWriter w = new FileWriter(f, true)) {
                w.write(new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date()) + "  " + s + "\n");
            }
        } catch (Exception ignored) {
        }
    }
}
