package com.crunchy3d.synccamphone;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.view.Surface;

import java.util.Locale;

/**
 * V0.206 dev01 LEVELLER (user 2026-12-13: for stereo the horizontal position of the cameras is very important).
 * Level (roll) = rotation of the phone around the lens axis, measured in the displayed image (+ = the phone is
 * turned clockwise as the user sees the screen); pitch = elevation of the lens axis (+ = pointing up). From the
 * accelerometer only (dev04: the fused gravity sensor starts wrong), smoothed. Both minus USER-TYPED offsets per
 * phone (no calibration: lenses stick out of most phones, and the sensors sit differently in each body - the user
 * zeroes the level e.g. on a sea horizon). Level is undefined when the lens points nearly straight up or down.
 * One instance per process (the activity starts / stops it; the capture classes read note()).
 */
final class Leveller implements SensorEventListener {
    static final Leveller I = new Leveller();

    static final float LEVEL_OK_DEG = 0.5f;       // green within this (own level), yellow differences above it
    static final float MAX_PITCH_DEG = 75f;       // level shown only while |pitch| < this
    // dev04 (user 2026-12-13): ACCELEROMETER ONLY. The Pixel's fused gravity sensor restarts 2-7 deg wrong (it
    // seems to take its start from a sample disturbed by the finger) and needs 10-15 s to settle, measured on both
    // 7a on a tripod - useless for a leveller. The raw accelerometer is right from its first reading after the touch.
    private static final double TAU_S = 0.5;      // exponential smoothing time constant (independent of the rate)

    private SensorManager sm;
    private boolean running;
    private long lastNs;                          // previous event's timestamp
    private static final long SHOW_NS = 250_000_000L;   // dev05: screen update every 250 ms (4 per second)
    private long shownNs;                         // timestamp of the last screen update (0 = none since start)
    private float gx = Float.NaN, gy, gz;         // smoothed acceleration (device axes)
    volatile int rotation = Surface.ROTATION_0;   // display rotation (set by the activity)
    volatile float levelOffset, pitchOffset;      // user-typed, degrees
    private volatile float level = Float.NaN, pitch = Float.NaN;
    private volatile float rawLevel = Float.NaN, rawPitch = Float.NaN;   // dev02: the sensor's own values (no offsets)
    volatile Runnable onChange;                   // UI: redraw (posted by the listener's owner)

    private Leveller() {
    }

    /** Starts / stops the sensor (setting on and the activity in front, not in standby). */
    synchronized void setActive(Context ctx, boolean on) {
        if (on == running) return;
        if (sm == null) sm = (SensorManager) ctx.getApplicationContext().getSystemService(Context.SENSOR_SERVICE);
        if (sm == null) return;
        if (on) {
            Sensor s = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
            if (s == null) return;
            gx = Float.NaN;
            shownNs = 0;                                  // the first value shows at once
            running =sm.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME);   // ~50 Hz: more samples to average
        } else {
            sm.unregisterListener(this);
            running = false;
            level = pitch = Float.NaN;
            rawLevel = rawPitch = Float.NaN;
            Runnable r = onChange;
            if (r != null) r.run();
        }
    }

    boolean running() {
        return running;
    }

    @Override public void onSensorChanged(SensorEvent e) {
        float x = e.values[0], y = e.values[1], z = e.values[2];
        if (Float.isNaN(gx)) {
            gx = x;
            gy = y;
            gz = z;
        } else {
            double dt = Math.max(0, Math.min(0.5, (e.timestamp - lastNs) * 1e-9));
            float k = (float) (1 - Math.exp(-dt / TAU_S));
            gx += k * (x - gx);
            gy += k * (y - gy);
            gz += k * (z - gz);
        }
        lastNs = e.timestamp;
        // device axes -> display axes (x right, y up on the screen as it is turned now)
        float sx, sy;
        switch (rotation) {
            case Surface.ROTATION_90:
                sx = -gy;
                sy = gx;
                break;
            case Surface.ROTATION_180:
                sx = -gx;
                sy = -gy;
                break;
            case Surface.ROTATION_270:
                sx = gy;
                sy = -gx;
                break;
            default:
                sx = gx;
                sy = gy;
        }
        double g = Math.sqrt(gx * gx + gy * gy + gz * gz);
        if (g < 1) return;
        // the reading points UP (reaction to gravity); the back camera looks along -z
        float p = (float) Math.toDegrees(Math.asin(Math.max(-1, Math.min(1, -gz / g))));
        float l = Math.abs(p) < MAX_PITCH_DEG ? (float) Math.toDegrees(Math.atan2(-sx, sy)) : Float.NaN;
        rawPitch = p;
        rawLevel = l;
        pitch = p - pitchOffset;
        level = Float.isNaN(l) ? Float.NaN : wrap(l - levelOffset);
        // dev05 (user 2026-12-13): the screen only 4x per second (sampling stays ~50 Hz for the smoothing);
        // the values themselves (calibration, info files, STATUS) are always the newest
        if (shownNs != 0 && e.timestamp - shownNs < SHOW_NS) return;
        shownNs = e.timestamp;
        Runnable r = onChange;
        if (r != null) r.run();
    }

    @Override public void onAccuracyChanged(Sensor s, int a) {
    }

    private static float wrap(float d) {
        while (d > 180) d -= 360;
        while (d < -180) d += 360;
        return d;
    }

    /** Level in degrees (+ = turned clockwise), NaN = not available. */
    float level() {
        return level;
    }

    /** Pitch in degrees (+ = lens pointing up), NaN = not available. */
    float pitch() {
        return pitch;
    }

    /**
     * V0.206 dev02: the sensor's own {level, pitch} now (smoothed, full precision, WITHOUT the offsets) - what a
     * calibration stores as the new offset (user: based on the internal sensor value, not the displayed one).
     */
    float[] raw() {
        return new float[]{rawLevel, rawPitch};
    }

    /** For the info files: this phone's level and pitch now (the capture classes call it at the start). */
    String note() {
        if (!running) return "level: leveller off";
        float l = level, p = pitch;
        return String.format(Locale.US, "level %s deg, pitch %s deg (offsets %.2f / %.2f deg, %s)",
                Float.isNaN(l) ? "-" : String.format(Locale.US, "%+.2f", l),
                Float.isNaN(p) ? "-" : String.format(Locale.US, "%+.2f", p), levelOffset, pitchOffset,
                "accelerometer");
    }

    /** STATUS fields: "level;pitch" ("-" = not available). */
    String statusField() {
        float l = level, p = pitch;
        return (Float.isNaN(l) ? "-" : String.format(Locale.US, "%.2f", l)) + ";"
                + (Float.isNaN(p) ? "-" : String.format(Locale.US, "%.2f", p));
    }

    /** Parses statusField(): {level, pitch} (NaN = not available). */
    static float[] parse(String s) {
        float[] r = {Float.NaN, Float.NaN};
        if (s == null) return r;
        String[] a = s.split(";");
        for (int i = 0; i < 2 && i < a.length; i++) {
            try {
                if (!"-".equals(a[i])) r[i] = Float.parseFloat(a[i]);
            } catch (NumberFormatException ignored) {
            }
        }
        return r;
    }
}
