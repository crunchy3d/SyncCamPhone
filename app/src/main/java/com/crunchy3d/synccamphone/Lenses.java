package com.crunchy3d.synccamphone;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.util.Range;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The lenses of this phone, found automatically from the Camera2 characteristics (no per-model
 * table): the main back camera; an ultra-wide / telephoto inside it (logical multi-camera: reached
 * with CONTROL_ZOOM_RATIO, e.g. Pixel 7a ultra-wide at 0.53) or as a separate back camera (some other
 * brands); the front camera. Each lens is checked for what the frame sync needs (manual sensor,
 * REALTIME timestamps, per-frame control); a lens without them is listed with the reason, not used.
 * Lens kinds are the same on all phones: the master sends the kind, every phone uses its own lens of
 * that kind (Pixel 7a and Pixel 4 tests 2026-11-20: main, ultra-wide (zoom 0.53) and front camera all
 * PASS the phase steering test).
 */
final class Lenses {
    private Lenses() {}

    // V0.109 dev03 (#53): SECOND = a hidden second main camera (not in the public camera list, same focal length:
    // Xreal Beam Pro camera 2 = the right lens; then the main lens is called "Left" and this one "Right")
    static final int MAIN = 0, WIDE = 1, TELE = 2, FRONT = 3, SECOND = 4;
    static final String[] KIND_NAMES = {"Main", "Ultra-wide", "Telephoto", "Front", "Right"};
    private static final int[] ORDER = {MAIN, SECOND, WIDE, TELE, FRONT};

    /** The same view for the lens-mismatch notes: Left (main) and Right (second main) differ on purpose. */
    static boolean sameView(int a, int b) {
        return a == b || ((a == MAIN || a == SECOND) && (b == MAIN || b == SECOND));
    }

    static final class Lens {
        int kind;
        String cameraId;
        float zoom = 1f;          // CONTROL_ZOOM_RATIO on that camera (1 = none)
        float factor = 1f;
        float maxZoom;            // dev05: the camera's highest zoom ratio (telephoto zoom search), 0 = none        // field of view relative to the main lens (shown as "0.5x")
        boolean ok = true;
        String reason = "";
        // zoom lens inside a logical camera: the physical sensor that must deliver its frames (the
        // driver may refuse to switch, e.g. Pixel 7a ultra-wide with full-size photo streams)
        String expectPhysical;
        // dev05: every physical camera with that lens's focal length (its crop modes too: Pixel 10 Pro tele 4 + 6)
        final java.util.Set<String> expectIds = new java.util.HashSet<>();
        // V0.204 dev02 (fix B): the lens's own full sensor for the RAW stream (HDR+ / Astro / DNG) - the
        // logical camera's RAW always comes from the main sensor; null = no physical RAW (separate camera)
        String rawPhys;
        String name;              // dev03: "Left" / "Right" on a phone with a second main camera

        String label() {
            if (name != null) return name + " " + factorText(factor);
            if (kind == FRONT) return "Front";
            return KIND_NAMES[kind] + " " + factorText(factor);
        }

        String shortLabel() {
            if (name != null) return name.charAt(0) + " " + factorText(factor);
            return kind == FRONT ? "Front" : factorText(factor);
        }
    }

    static String factorText(float f) {
        if (Math.abs(f - Math.round(f)) < 0.05f) return Math.round(f) + "×";
        return String.format(Locale.US, "%.1f×", Math.floor(f * 10 + 0.25) / 10);
    }

    private static float focal(CameraCharacteristics c) {
        float[] f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        return f != null && f.length > 0 ? f[0] : Float.NaN;
    }

    /** Focal length as 35 mm equivalent (sensor diagonal), for comparing different sensors. */
    private static float equiv(CameraCharacteristics c) {
        float f = focal(c);
        android.util.SizeF s = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (Float.isNaN(f) || s == null) return f;
        double diag = Math.hypot(s.getWidth(), s.getHeight());
        return (float) (f * 43.27 / diag);
    }

    private static float area(CameraCharacteristics c) {
        android.util.SizeF s = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        return s == null ? Float.NaN : s.getWidth() * s.getHeight();
    }

    /** dev05: the physical cameras of the logical camera mc with the focal length of pid (same lens). */
    private static void sameLens(CameraManager cm, CameraCharacteristics mc, String pid, Lens l) throws Exception {
        l.expectPhysical = pid;
        float f = focal(cm.getCameraCharacteristics(pid));
        for (String q : mc.getPhysicalCameraIds()) {
            float fq = focal(cm.getCameraCharacteristics(q));
            if (!Float.isNaN(fq) && Math.abs(fq - f) < 0.1f * f) l.expectIds.add(q);
        }
        l.expectIds.add(pid);
        // V0.204 dev02: of that lens's sensors the full one (largest area; not a crop mode, e.g. 10 Pro 9 / 6) with RAW
        float bestA = -1;
        for (String q : l.expectIds) {
            CameraCharacteristics qc = cm.getCameraCharacteristics(q);
            if (!CameraInfo.has(qc.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),
                    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)) continue;
            android.hardware.camera2.params.StreamConfigurationMap m =
                    qc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            android.util.Size[] rs = m != null ? m.getOutputSizes(android.graphics.ImageFormat.RAW_SENSOR) : null;
            if (rs == null || rs.length == 0) continue;
            float a = area(qc);
            if (Float.isNaN(a)) a = 0;
            if (a > bestA) {
                bestA = a;
                l.rawPhys = q;
            }
        }
    }

    private static String syncProblem(CameraCharacteristics c) {
        List<String> p = new ArrayList<>();
        if (!CameraInfo.has(c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)) p.add("no manual sensor");
        Integer ts = c.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE);
        if (ts == null || ts != CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME) p.add("timestamps not REALTIME");
        Integer lat = c.get(CameraCharacteristics.SYNC_MAX_LATENCY);
        if (lat == null || lat == CameraMetadata.SYNC_MAX_LATENCY_UNKNOWN) p.add("frame timing latency unknown");
        return String.join(", ", p);
    }

    static List<Lens> detect(CameraManager cm) {
        List<Lens> out = new ArrayList<>();
        try {
            String mainId = null, frontId = null;
            for (String id : cm.getCameraIdList()) {
                Integer facing = cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
                if (facing == null) continue;
                if (facing == CameraMetadata.LENS_FACING_BACK && mainId == null) mainId = id;
                if (facing == CameraMetadata.LENS_FACING_FRONT && frontId == null) frontId = id;
            }
            if (mainId != null) {
                CameraCharacteristics mc = cm.getCameraCharacteristics(mainId);
                Lens main = lens(MAIN, mainId, 1f, 1f, mc);
                out.add(main);
                float mainEq = equiv(mc);
                Range<Float> zr = android.os.Build.VERSION.SDK_INT >= 30
                        ? mc.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) : null;
                boolean haveWide = false, haveTele = false;
                // lenses inside the main (logical) camera, reached with the zoom ratio
                if (zr != null && zr.getLower() < 0.95f) {
                    Lens w = lens(WIDE, mainId, zr.getLower(), zr.getLower(), mc);
                    if (android.os.Build.VERSION.SDK_INT >= 28) {      // the shortest focal length
                        float mf = Float.MAX_VALUE;
                        String wid = null;
                        for (String pid : mc.getPhysicalCameraIds()) {
                            float f = focal(cm.getCameraCharacteristics(pid));
                            if (!Float.isNaN(f) && f < mf) {
                                mf = f;
                                wid = pid;
                            }
                        }
                        if (wid != null) sameLens(cm, mc, wid, w);
                    }
                    out.add(w);
                    haveWide = true;
                }
                if (android.os.Build.VERSION.SDK_INT >= 28 && zr != null) {
                    Set<String> phys = mc.getPhysicalCameraIds();
                    float best = 0;
                    String bestId = null;
                    float mainF = focal(mc);
                    for (String pid : phys) {
                        CameraCharacteristics pc = cm.getCameraCharacteristics(pid);
                        // a real telephoto has its own focal length; the same focal length with a
                        // smaller sensor area is the main sensor's crop mode (Pixel 7a camera 4: 2x)
                        if (Math.abs(focal(pc) - mainF) < 0.1f * mainF) continue;
                        // dev05: a crop mode of another lens (same focal length, smaller sensor: Pixel 10 Pro
                        // camera 6 = the telephoto's centre, ~9x) is not a lens of its own
                        float fp = focal(pc), ap = area(pc);
                        boolean crop = false;
                        for (String q : phys) {
                            if (q.equals(pid)) continue;
                            CameraCharacteristics qc = cm.getCameraCharacteristics(q);
                            if (Math.abs(focal(qc) - fp) < 0.1f * fp && area(qc) > 1.1f * ap) crop = true;
                        }
                        if (crop) continue;
                        float r = equiv(pc) / mainEq;                                  // 35 mm equivalent
                        if (!Float.isNaN(r) && r > 1.4f && r > best) {
                            best = r;
                            bestId = pid;
                        }
                    }
                    if (best > 0) {
                        // dev05: the driver changes to the telephoto sensor at its nominal factor (Pixel 10 Pro:
                        // field of view 4.51x, zoom 4.5 = main sensor, 5.0 = telephoto) -> the next whole factor
                        float z = Math.min(zr.getUpper(), Math.max(best, (float) Math.ceil(best - 0.1f)));
                        Lens tl = lens(TELE, mainId, z, z, mc);
                        tl.maxZoom = zr.getUpper();
                        sameLens(cm, mc, bestId, tl);
                        out.add(tl);
                        haveTele = true;
                    }
                }
                // other brands: each lens a separate back camera
                for (String id : cm.getCameraIdList()) {
                    if (id.equals(mainId)) continue;
                    CameraCharacteristics c = cm.getCameraCharacteristics(id);
                    Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                    if (facing == null || facing != CameraMetadata.LENS_FACING_BACK) continue;
                    float r = equiv(c) / mainEq;
                    if (Float.isNaN(r)) continue;
                    if (r < 0.8f && !haveWide) {
                        out.add(lens(WIDE, id, 1f, r, c));
                        haveWide = true;
                    } else if (r > 1.4f && !haveTele) {
                        out.add(lens(TELE, id, 1f, r, c));
                        haveTele = true;
                    }
                }
            }
            // dev03 (#53): a hidden back camera (opens by ID only) with the main lens's focal length and sensor
            if (mainId != null) {
                java.util.List<String> pub = java.util.Arrays.asList(cm.getCameraIdList());
                // dev06: the sensors inside a public (logical) camera are not a second lens (Pixel 10 Pro: physical
                // camera 2 = its own main sensor); only a camera outside all of them (Beam Pro camera 2) is
                java.util.Set<String> inside = new java.util.HashSet<>();
                if (android.os.Build.VERSION.SDK_INT >= 28) {
                    for (String id : pub) inside.addAll(cm.getCameraCharacteristics(id).getPhysicalCameraIds());
                }
                CameraCharacteristics mc = cm.getCameraCharacteristics(mainId);
                float mf = focal(mc), me = equiv(mc);
                for (int i = 0; i < 10; i++) {
                    String id = Integer.toString(i);
                    if (pub.contains(id) || inside.contains(id)) continue;
                    CameraCharacteristics c;
                    try {
                        c = cm.getCameraCharacteristics(id);
                    } catch (Exception e) {
                        continue;
                    }
                    Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                    if (facing == null || facing != CameraMetadata.LENS_FACING_BACK) continue;
                    if (CameraInfo.has(c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),
                            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)) continue;
                    float f = focal(c), e = equiv(c);
                    if (Float.isNaN(f) || Math.abs(f - mf) > 0.1f * mf) continue;
                    if (!Float.isNaN(e) && !Float.isNaN(me) && Math.abs(e - me) > 0.1f * me) continue;
                    Lens r = lens(SECOND, id, 1f, 1f, c);
                    r.name = "Right";
                    for (Lens l : out) if (l.kind == MAIN) l.name = "Left";
                    out.add(r);
                    break;
                }
            }
            if (frontId != null) out.add(lens(FRONT, frontId, 1f, 1f, cm.getCameraCharacteristics(frontId)));
        } catch (Exception ignored) {
        }
        return out;
    }

    private static Lens lens(int kind, String id, float zoom, float factor, CameraCharacteristics c) {
        Lens l = new Lens();
        l.kind = kind;
        l.cameraId = id;
        l.zoom = zoom;
        l.factor = factor;
        l.reason = syncProblem(c);
        l.ok = l.reason.isEmpty();
        return l;
    }

    /** This phone's usable lens of that kind, or null. */
    static Lens find(List<Lens> list, int kind) {
        for (Lens l : list) if (l.kind == kind && l.ok) return l;
        return null;
    }

    /** The usable lenses (order: main, ultra-wide, telephoto, front). */
    static List<Lens> usable(List<Lens> list) {
        List<Lens> u = new ArrayList<>();
        for (int k : ORDER) {
            Lens l = find(list, k);
            if (l != null) u.add(l);
        }
        return u;
    }
}
