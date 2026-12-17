package com.crunchy3d.synccamphone;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;

import java.util.Locale;

/**
 * V0.210 dev09: this phone's battery / heat / screen state for the info file of each photo (user 2026-12-16: the
 * CONTROL phone drained more battery - which part: screen, heat or work). The charge counter (mAh) is finer than %.
 */
final class BatteryNote {
    private BatteryNote() {
    }

    static String line(Context ctx) {
        StringBuilder b = new StringBuilder("# battery:");
        try {
            Intent bi = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            BatteryManager bm = (BatteryManager) ctx.getSystemService(Context.BATTERY_SERVICE);
            if (bi != null) {
                int lv = bi.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), sc = bi.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                int t = bi.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
                int mv = bi.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1);
                int pl = bi.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
                b.append(String.format(Locale.US, " level %.0f %%", 100.0 * lv / Math.max(1, sc)));
                if (t != Integer.MIN_VALUE) b.append(String.format(Locale.US, ", %.1f C", t / 10.0));
                if (mv > 0) b.append(String.format(Locale.US, ", %.2f V", mv / 1000.0));
                b.append(", ").append(pl == 0 ? "not charging" : pl == BatteryManager.BATTERY_PLUGGED_USB ? "USB"
                        : pl == BatteryManager.BATTERY_PLUGGED_AC ? "charger" : pl == BatteryManager.BATTERY_PLUGGED_WIRELESS
                        ? "wireless" : "plugged " + pl);
            }
            if (bm != null) {
                long ch = bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER);      // uAh
                long cur = bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);       // uA (+ = in)
                long avg = bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE);
                if (ch > 0 && ch != Long.MIN_VALUE) b.append(String.format(Locale.US, ", charge %.1f mAh", ch / 1000.0));
                if (cur != 0 && cur != Long.MIN_VALUE) b.append(String.format(Locale.US, ", current now %.0f mA", cur / 1000.0));
                if (avg != 0 && avg != Long.MIN_VALUE) b.append(String.format(Locale.US, ", average %.0f mA", avg / 1000.0));
            }
        } catch (Throwable e) {
            b.append(" ? (").append(e.getMessage()).append(')');
        }
        try {
            android.content.ContentResolver cr = ctx.getContentResolver();
            int br = android.provider.Settings.System.getInt(cr, android.provider.Settings.System.SCREEN_BRIGHTNESS, -1);
            int md = android.provider.Settings.System.getInt(cr, android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE, -1);
            b.append(String.format(Locale.US, "; screen brightness %d of 255%s", br,
                    md == android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC ? " (auto)" : ""));
        } catch (Throwable ignored) {
        }
        try {
            android.os.PowerManager pm = (android.os.PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                b.append("; thermal status ").append(pm.getCurrentThermalStatus());
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    float h = pm.getThermalHeadroom(0);
                    if (!Float.isNaN(h)) b.append(String.format(Locale.US, ", headroom %.2f (1 = throttling)", h));
                }
                if (pm.isPowerSaveMode()) b.append(", BATTERY SAVER on");
            }
        } catch (Throwable ignored) {
        }
        b.append(String.format(Locale.US, "; up %.1f h", android.os.SystemClock.elapsedRealtime() / 3.6e6));
        return b.toString();
    }
}
