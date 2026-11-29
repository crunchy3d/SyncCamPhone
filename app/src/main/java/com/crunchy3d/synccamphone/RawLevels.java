package com.crunchy3d.synccamphone;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;

/**
 * 2026-11-29 (dev03): black and white level of the RAW frames as they really are. The Pixel 10 Pro's
 * characteristics describe a 12-bit mode (black 256, white 4095) while its RAW stream is 10-bit (black 64,
 * white ~1023): the dark level came out negative (HDR planned 15 frames at ISO 800) and clipped highlights
 * were not recognised (purple). The per-frame levels of the capture result are used; the characteristics
 * only when a phone does not report them, the white level then scaled like the black level (here 1/4).
 */
final class RawLevels {
    final float[] black = new float[4];
    final int white;
    final String source;

    private RawLevels(float[] b, int w, String s) {
        System.arraycopy(b, 0, black, 0, 4);
        white = w;
        source = s;
    }

    float black0() {
        return black[0];
    }

    static RawLevels of(CameraCharacteristics chars, CaptureResult r) {
        Integer sw = chars == null ? null : chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL);
        android.hardware.camera2.params.BlackLevelPattern bp =
                chars == null ? null : chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN);
        float[] sb = new float[4];
        for (int i = 0; i < 4; i++) sb[i] = bp != null ? bp.getOffsetForIndex(i % 2, i / 2) : 64;
        int sWhite = sw != null ? sw : 1023;
        float[] db = r == null ? null : r.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL);
        Integer dw = r == null ? null : r.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL);
        float[] b = db != null && db.length >= 4 ? db : sb;
        int w;
        String src;
        if (dw != null && dw > b[0]) {
            w = dw;
            src = "frame";
        } else if (db != null && db[0] > 0 && sb[0] > 1.5f * db[0]) {
            double f = sb[0] / db[0];                     // e.g. 256 / 64 = 4: the stream has fewer bits
            w = (int) Math.round((sWhite + 1) / f - 1);
            src = String.format(java.util.Locale.US, "characteristics / %.2f", f);
        } else {
            w = sWhite;
            src = db != null ? "frame black, characteristics white" : "characteristics";
        }
        return new RawLevels(b, w, src);
    }

    @Override
    public String toString() {
        return String.format(java.util.Locale.US, "black %.0f/%.0f/%.0f/%.0f white %d (%s)", black[0], black[1],
                black[2], black[3], white, source);
    }
}
