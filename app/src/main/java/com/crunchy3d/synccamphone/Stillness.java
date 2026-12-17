package com.crunchy3d.synccamphone;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;

/**
 * V0.207 dev06 (L1, long frames): how still the phone is, from the GYROSCOPE (rotation blurs a long exposure; the
 * accelerometer only shows the tilt). A ring of |rotation rate| samples (~200 Hz, ~10 s): the MEDIAN over the last
 * second before the press decides the longest exposure (handheld / tripod), and the RMS over each frame's
 * exposure is logged in the info file. The event timestamps are elapsedRealtimeNanos, like SENSOR_TIMESTAMP.
 * One instance per process (the activity starts / stops it with the leveller tick).
 */
final class Stillness implements SensorEventListener {
    static final Stillness I = new Stillness();

    private static final int RING = 2048;         // ~10 s at 200 Hz
    private final long[] ts = new long[RING];
    private final float[] w = new float[RING];   // |rotation rate|, rad/s
    private int n;
    private SensorManager sm;
    private boolean running;

    private Stillness() {
    }

    synchronized void setActive(Context ctx, boolean on) {
        if (on == running) return;
        if (sm == null) sm = (SensorManager) ctx.getApplicationContext().getSystemService(Context.SENSOR_SERVICE);
        if (sm == null) return;
        if (on) {
            Sensor s = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
            if (s == null) return;
            n = 0;
            running = sm.registerListener(this, s, 5000);   // dev01b: ~200 Hz (a 1/190 s frame gets samples too)
        } else {
            sm.unregisterListener(this);
            running = false;
        }
    }

    @Override public synchronized void onSensorChanged(SensorEvent e) {
        float x = e.values[0], y = e.values[1], z = e.values[2];
        ts[n % RING] = e.timestamp;
        w[n % RING] = (float) Math.sqrt(x * x + y * y + z * z);
        n++;
    }

    @Override public void onAccuracyChanged(Sensor s, int a) {
    }

    /** RMS rotation rate (rad/s) over [fromNs, toNs] (elapsedRealtime), NaN if fewer than 2 samples. */
    synchronized double rms(long fromNs, long toNs) {
        double s = 0;
        int c = 0;
        for (int i = Math.max(0, n - RING); i < n; i++) {
            long t = ts[i % RING];
            if (t < fromNs || t > toNs) continue;
            double v = w[i % RING];
            s += v * v;
            c++;
        }
        return c < 2 ? Double.NaN : Math.sqrt(s / c);
    }

    /**
     * dev01b: MEDIAN rotation rate (rad/s) over [fromNs, toNs], NaN if fewer than 20 samples - the hand tremor, not
     * the short jolt of the finger on the shutter (#139: RMS 2.52 deg/s with steady hands).
     */
    synchronized double median(long fromNs, long toNs) {
        float[] v = new float[RING];
        int c = 0;
        for (int i = Math.max(0, n - RING); i < n; i++) {
            long t = ts[i % RING];
            if (t >= fromNs && t <= toNs) v[c++] = w[i % RING];
        }
        if (c < 20) return Double.NaN;
        java.util.Arrays.sort(v, 0, c);
        return v[c / 2];
    }

    /** Median rotation rate over the last second (rad/s), NaN without a gyroscope. */
    double lastSecondMedian() {
        long now = android.os.SystemClock.elapsedRealtimeNanos();
        return median(now - 1_000_000_000L, now);
    }

    /** RMS rotation rate over the last second (rad/s), NaN without a gyroscope. */
    double lastSecond() {
        long now = android.os.SystemClock.elapsedRealtimeNanos();
        return rms(now - 1_000_000_000L, now);
    }
}
