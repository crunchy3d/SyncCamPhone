package com.crunchy3d.synccamphone;

import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.DngCreator;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Range;
import android.util.Size;
import android.util.SizeF;
import android.view.Surface;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * V0.204 dev01 PHYSICAL RAW TEST (fix B: HDR+ / Astro with the wide / telephoto lens). Our RAW stream
 * comes from the logical camera, and the Pixel driver then always takes it from the main sensor
 * (10 Pro at 5x: a crop of the main sensor's centre, 2026-12-12). Android can ask a logical camera for
 * a stream of one physical sensor (OutputConfiguration.setPhysicalCameraId). For every back logical
 * camera and each of its physical sensors with RAW this test:
 * (1) lists the sensor's RAW sizes, focal length and zoom factor;
 * (2) asks whether preview + that sensor's RAW stream is a supported session;
 * (3) baseline: the logical RAW stream at the lens's zoom (what HDR+ does now) - which sensor delivers;
 * (4) the physical RAW stream at the lens's zoom: 3 auto + 2 manual (20 ms, ISO 400) captures - frames
 *     arrive / lost, size, active sensor, the sensor's own metadata (timestamp, exposure, ISO, WB,
 *     noise profile, black level), timestamps vs the logical result; one DNG per sensor;
 * (5) the same at zoom 1 (the sensor is not the active one);
 * (6) opening the sensor directly by its ID.
 * Report + DNGs: Download/SyncCamPhone/PhysRaw/.
 */
final class PhysRawTest {
    interface Listener {
        void onProgress(String message);

        void onDone(String report);

        void onError(String message);
    }

    private final Context ctx;
    private final CameraManager cm;
    private final SurfaceTexture tex;
    private final Listener listener;
    private final StringBuilder rep = new StringBuilder();
    private final String model = Build.MODEL.replaceAll("[^A-Za-z0-9]+", "-");
    private volatile boolean cancelled;
    private HandlerThread camThread;
    private Handler h;
    private Thread worker;

    private CameraDevice dev;
    private CameraCaptureSession ses;
    private ImageReader rawReader;
    private Surface preview;
    private final LinkedBlockingQueue<Image> imgQ = new LinkedBlockingQueue<>();
    private volatile String lastActive = "-";
    private volatile Float lastZoom;
    private int dngs;

    PhysRawTest(Context ctx, CameraManager cm, SurfaceTexture tex, Listener listener) {
        this.ctx = ctx;
        this.cm = cm;
        this.tex = tex;
        this.listener = listener;
    }

    void start() {
        camThread = new HandlerThread("physraw-cam");
        camThread.start();
        h = new Handler(camThread.getLooper());
        worker = new Thread(this::run, "physraw");
        worker.start();
    }

    void cancel() {
        cancelled = true;
        if (worker != null) worker.interrupt();
    }

    // ------------------------------------------------------------------ main sequence

    private void run() {
        try {
            rep.append(String.format(Locale.US, "# %s Physical RAW test, %s %s, Android %s (%s)%n# app %s%n",
                    App.TITLE, Build.MANUFACTURER, Build.MODEL, Build.VERSION.RELEASE, Build.ID, App.VERSION));
            List<String> logicals = new ArrayList<>();
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics c = cm.getCameraCharacteristics(id);
                Integer f = c.get(CameraCharacteristics.LENS_FACING);
                if (f == null || f != CameraMetadata.LENS_FACING_BACK) continue;
                if (CameraInfo.has(c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),
                        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)) logicals.add(id);
                else rep.append("camera ").append(id).append(": back, not a logical multi-camera (a lens of its own)\n");
            }
            if (logicals.isEmpty()) rep.append("No back logical multi-camera: wide / tele are separate cameras - "
                    + "their RAW comes directly (no physical stream needed).\n");
            for (String l : logicals) testLogical(l);
            rep.append("\nDONE\n");
            save();
            listener.onDone(rep.toString());
        } catch (InterruptedException e) {
            rep.append("\nSTOPPED\n");
            save();
            listener.onError("stopped\n\n" + rep);
        } catch (Throwable e) {
            rep.append("\nERROR ").append(e).append('\n');
            save();
            listener.onError(e + "\n\n" + rep);
        } finally {
            closeCase();
            camThread.quitSafely();
        }
    }

    private void progress(String s) {
        if (cancelled) return;
        listener.onProgress(s + "\n\n" + tail());
    }

    private String tail() {
        int n = rep.length();
        return n > 1500 ? "..." + rep.substring(n - 1500) : rep.toString();
    }

    private static float equiv(CameraCharacteristics c) {
        float[] f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        SizeF s = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (f == null || f.length == 0 || s == null) return Float.NaN;
        double d = Math.hypot(s.getWidth(), s.getHeight());
        return (float) (f[0] * 43.27 / d);
    }

    private static Size largestRaw(CameraCharacteristics c) {
        StreamConfigurationMap m = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (m == null) return null;
        Size[] rs = m.getOutputSizes(ImageFormat.RAW_SENSOR);
        if (rs == null || rs.length == 0) return null;
        Size b = rs[0];
        for (Size z : rs) if ((long) z.getWidth() * z.getHeight() > (long) b.getWidth() * b.getHeight()) b = z;
        return b;
    }

    /** The zoom at which the app would show this sensor (tele: the next whole factor, as Lenses). */
    private static float zoomFor(float r, Range<Float> zr) {
        if (zr == null || Float.isNaN(r)) return 1f;
        float z = r > 1.4f ? Math.max(r, (float) Math.ceil(r - 0.1f)) : r < 0.8f ? r : 1f;
        return Math.max(zr.getLower(), Math.min(zr.getUpper(), z));
    }

    private void testLogical(String l) throws Exception {
        CameraCharacteristics lc = cm.getCameraCharacteristics(l);
        float lEq = equiv(lc);
        Range<Float> zr = Build.VERSION.SDK_INT >= 30 ? lc.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) : null;
        List<String> phys = new ArrayList<>(lc.getPhysicalCameraIds());
        java.util.Collections.sort(phys);
        Size lRaw = largestRaw(lc);
        rep.append(String.format(Locale.US, "%n===== logical camera %s: physical %s, zoom range %s, logical RAW %s, 35mm eq %.1f mm%n",
                l, phys, zr, lRaw, lEq));
        List<String> test = new ArrayList<>();
        for (String p : phys) {
            CameraCharacteristics pc = cm.getCameraCharacteristics(p);
            float[] f = pc.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            Size raw = largestRaw(pc);
            float r = equiv(pc) / lEq;
            boolean rawCap = CameraInfo.has(pc.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),
                    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW);
            rep.append(String.format(Locale.US, "  sensor %s: focal %s mm, pixel array %s, factor %.2fx, RAW cap %s, largest RAW %s (zoom used %.2f)%n",
                    p, f != null ? Arrays.toString(f) : "-", pc.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE),
                    r, rawCap ? "yes" : "NO", raw, zoomFor(r, zr)));
            if (raw != null) test.add(p);
        }
        for (String p : test) {
            if (cancelled) throw new InterruptedException();
            CameraCharacteristics pc = cm.getCameraCharacteristics(p);
            float z = zoomFor(equiv(pc) / lEq, zr);
            Size raw = largestRaw(pc);
            boolean notOne = Math.abs(z - 1f) > 0.01f;
            if (notOne) runCase(l, null, lc, lRaw, z, "BASELINE logical RAW (as HDR+ now) at zoom " + fmt(z) + " [sensor " + p + "]");
            runCase(l, p, pc, raw, z, "PHYSICAL RAW of sensor " + p + " at zoom " + fmt(z));
            if (notOne) runCase(l, p, pc, raw, 1f, "PHYSICAL RAW of sensor " + p + " at zoom 1 (not the active lens)");
        }
        rep.append("\n-- opening each sensor directly by its ID:\n");
        for (String p : phys) {
            if (cancelled) throw new InterruptedException();
            rep.append("  sensor ").append(p).append(": ").append(directOpen(p)).append('\n');
        }
    }

    private static String fmt(float z) {
        return String.format(Locale.US, "%.2f", z);
    }

    // ------------------------------------------------------------------ one case

    private void runCase(String l, String p, CameraCharacteristics pc, Size raw, float z, String label) throws Exception {
        progress("Physical RAW test: " + label);
        rep.append("\n-- ").append(label).append('\n');
        if (raw == null) {
            rep.append("   no RAW size\n");
            return;
        }
        try {
            if (!openDev(l)) return;
            tex.setDefaultBufferSize(1280, 960);
            preview = new Surface(tex);
            rawReader = ImageReader.newInstance(raw.getWidth(), raw.getHeight(), ImageFormat.RAW_SENSOR, 6);
            rawReader.setOnImageAvailableListener(r -> {
                try {
                    Image img = r.acquireNextImage();
                    if (img != null) imgQ.offer(img);
                } catch (Exception ignored) {
                    // reader full / closed
                }
            }, h);
            OutputConfiguration oPrev = new OutputConfiguration(preview);
            OutputConfiguration oRaw = new OutputConfiguration(rawReader.getSurface());
            if (p != null) oRaw.setPhysicalCameraId(p);
            final CountDownLatch cfg = new CountDownLatch(1);
            final CameraCaptureSession[] got = new CameraCaptureSession[1];
            SessionConfiguration sc = new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                    Arrays.asList(oPrev, oRaw), h::post, new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession s) {
                    got[0] = s;
                    cfg.countDown();
                }

                @Override public void onConfigureFailed(CameraCaptureSession s) {
                    cfg.countDown();
                }
            });
            String sup;
            try {
                sup = dev.isSessionConfigurationSupported(sc) ? "yes" : "NO";
            } catch (Throwable e) {
                sup = "unknown (" + e.getClass().getSimpleName() + ")";
            }
            rep.append("   session supported (query): ").append(sup).append('\n');
            dev.createCaptureSession(sc);
            if (!cfg.await(5, TimeUnit.SECONDS) || got[0] == null) {
                rep.append("   session: CONFIGURATION FAILED\n");
                return;
            }
            ses = got[0];
            rep.append("   session: configured\n");
            CaptureRequest.Builder pb = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            pb.addTarget(preview);
            if (Build.VERSION.SDK_INT >= 30) pb.set(CaptureRequest.CONTROL_ZOOM_RATIO, z);
            lastActive = "-";
            ses.setRepeatingRequest(pb.build(), new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r, TotalCaptureResult res) {
                    String a = res.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID);
                    lastActive = a == null ? "-" : a;
                    if (Build.VERSION.SDK_INT >= 30) lastZoom = res.get(CaptureResult.CONTROL_ZOOM_RATIO);
                }
            }, h);
            Thread.sleep(1500);
            rep.append("   preview: active sensor ").append(lastActive).append(", zoom ").append(lastZoom).append('\n');
            rep.append("   k mode   | result | RAW buffer | image           | active | sensor result: exp ms / ISO / WB r,b / noise / black | img-log us | img-sensor us\n");
            dngs = 0;
            for (int k = 0; k < 5; k++) {
                if (cancelled) throw new InterruptedException();
                capture(l, p, pc, z, k, k >= 3);
            }
        } finally {
            closeCase();
        }
    }

    @SuppressWarnings("deprecation")
    private void capture(String l, String p, CameraCharacteristics pc, float z, int k, boolean manual) throws Exception {
        Image old;
        while ((old = imgQ.poll()) != null) old.close();
        CaptureRequest.Builder b = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
        b.addTarget(preview);
        b.addTarget(rawReader.getSurface());
        if (Build.VERSION.SDK_INT >= 30) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, z);
        if (manual) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, 20_000_000L);
            b.set(CaptureRequest.SENSOR_SENSITIVITY, 400);
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, 50_000_000L);
        }
        final CountDownLatch done = new CountDownLatch(1);
        final TotalCaptureResult[] res = new TotalCaptureResult[1];
        final String[] fail = new String[1];
        final boolean[] lost = new boolean[1];
        final Surface rs = rawReader.getSurface();
        ses.capture(b.build(), new CameraCaptureSession.CaptureCallback() {
            @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r, TotalCaptureResult t) {
                res[0] = t;
                done.countDown();
            }

            @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest r, CaptureFailure f) {
                fail[0] = "FAIL " + f.getReason();
                done.countDown();
            }

            @Override public void onCaptureBufferLost(CameraCaptureSession s, CaptureRequest r, Surface t, long n) {
                if (t == rs) lost[0] = true;
            }
        }, h);
        boolean ok = done.await(4, TimeUnit.SECONDS);
        Image img = imgQ.poll(lost[0] ? 300 : 2500, TimeUnit.MILLISECONDS);
        if (img == null && lost[0] == false) img = imgQ.poll(500, TimeUnit.MILLISECONDS);
        TotalCaptureResult t = res[0];
        String rr = !ok ? "TIMEOUT" : fail[0] != null ? fail[0] : "ok";
        String active = t != null ? String.valueOf(t.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)) : "-";
        CaptureResult pr = null;
        String prNote;
        if (t != null) {
            Map<String, CaptureResult> pm = t.getPhysicalCameraResults();
            String want = p != null ? p : active;
            pr = pm != null ? pm.get(want) : null;
            prNote = pr != null ? sensorResult(pr) : "none (physical results for " + (pm != null ? pm.keySet() : "-") + ")";
        } else prNote = "-";
        long imgTs = img != null ? img.getTimestamp() : 0;
        Long lts = t != null ? t.get(CaptureResult.SENSOR_TIMESTAMP) : null;
        Long pts = pr != null ? pr.get(CaptureResult.SENSOR_TIMESTAMP) : null;
        rep.append(String.format(Locale.US, "   %d %-6s | %-6s | %-10s | %-15s | %-6s | %s | %s | %s%n", k,
                manual ? "manual" : "auto", rr, lost[0] ? "LOST" : img != null ? "arrived" : "missing",
                img != null ? img.getWidth() + "x" + img.getHeight() : "-", active, prNote,
                img != null && lts != null ? String.valueOf((imgTs - lts) / 1000) : "-",
                img != null && pts != null ? String.valueOf((imgTs - pts) / 1000) : "-"));
        if (img != null) {
            if (k == 0 && p != null && Math.abs(z - 1f) > 0.01f || k == 0 && p != null && dngs == 0 && isMainLike(l, p)) {
                writeDng(l, p, pc, pr != null ? pr : t, img, z);
            }
            img.close();
        }
        Thread.sleep(150);
    }

    /** The main sensor itself (zoom 1 is its own zoom): one DNG too, as the reference. */
    private boolean isMainLike(String l, String p) {
        try {
            return Math.abs(equiv(cm.getCameraCharacteristics(p)) / equiv(cm.getCameraCharacteristics(l)) - 1f) < 0.2f;
        } catch (Exception e) {
            return false;
        }
    }

    private static String sensorResult(CaptureResult r) {
        Long e = r.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        Integer iso = r.get(CaptureResult.SENSOR_SENSITIVITY);
        android.hardware.camera2.params.RggbChannelVector g = r.get(CaptureResult.COLOR_CORRECTION_GAINS);
        android.util.Pair<Double, Double>[] np = r.get(CaptureResult.SENSOR_NOISE_PROFILE);
        float[] bl = r.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL);
        return String.format(Locale.US, "%s / %s / %s / %s / %s",
                e != null ? String.format(Locale.US, "%.2f", e / 1e6) : "-", iso != null ? iso : "-",
                g != null ? String.format(Locale.US, "%.2f,%.2f", g.getRed(), g.getBlue()) : "-",
                np != null ? "yes" : "no", bl != null && bl.length > 0 ? String.format(Locale.US, "%.1f", bl[0]) : "-");
    }

    private void writeDng(String l, String p, CameraCharacteristics pc, CaptureResult r, Image img, float z) {
        if (r == null) return;
        String name = String.format(Locale.US, "PhysRaw/physraw_%s_cam%s_sensor%s_zoom%s.dng", model, l, p,
                fmt(z).replace('.', '_'));
        try (DngCreator d = new DngCreator(pc, r)) {
            Downloads.Out out = Downloads.open(ctx, name, "image/x-adobe-dng");
            try (OutputStream os = out.stream) {
                d.writeImage(os, img);
            }
            dngs++;
            rep.append("     DNG: ").append(out.path).append('\n');
        } catch (Throwable e) {
            rep.append("     DNG failed: ").append(e).append('\n');
        }
    }

    // ------------------------------------------------------------------ camera helpers

    private boolean openDev(String id) throws InterruptedException {
        final CountDownLatch c = new CountDownLatch(1);
        final String[] err = new String[1];
        try {
            cm.openCamera(id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice d) {
                    dev = d;
                    c.countDown();
                }

                @Override public void onDisconnected(CameraDevice d) {
                    err[0] = "disconnected";
                    d.close();
                    c.countDown();
                }

                @Override public void onError(CameraDevice d, int e) {
                    err[0] = "error " + e;
                    d.close();
                    c.countDown();
                }
            }, h);
        } catch (Exception e) {
            rep.append("   open camera ").append(id).append(": ").append(e).append('\n');
            return false;
        }
        if (!c.await(4, TimeUnit.SECONDS) || dev == null) {
            rep.append("   open camera ").append(id).append(": ").append(err[0] != null ? err[0] : "timeout").append('\n');
            return false;
        }
        return true;
    }

    private String directOpen(String id) throws InterruptedException {
        final CountDownLatch c = new CountDownLatch(1);
        final String[] res = new String[1];
        try {
            cm.openCamera(id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice d) {
                    res[0] = "OPENS";
                    d.close();
                    c.countDown();
                }

                @Override public void onDisconnected(CameraDevice d) {
                    res[0] = "disconnected";
                    d.close();
                    c.countDown();
                }

                @Override public void onError(CameraDevice d, int e) {
                    res[0] = "error " + e;
                    d.close();
                    c.countDown();
                }
            }, h);
        } catch (Throwable e) {
            return "refused (" + e.getClass().getSimpleName() + ": " + e.getMessage() + ")";
        }
        if (!c.await(4, TimeUnit.SECONDS)) return "timeout";
        Thread.sleep(300);
        return res[0];
    }

    private void closeCase() {
        try {
            if (ses != null) ses.close();
        } catch (Exception ignored) {
            // closing anyway
        }
        ses = null;
        if (dev != null) dev.close();
        dev = null;
        Image old;
        while ((old = imgQ.poll()) != null) old.close();
        if (rawReader != null) rawReader.close();
        rawReader = null;
        if (preview != null) preview.release();
        preview = null;
        try {
            Thread.sleep(400);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private void save() {
        try {
            Downloads.Out out = Downloads.open(ctx, "PhysRaw/" + Downloads.fileName("physraw_report", "txt"),
                    "text/plain");
            try (OutputStream os = out.stream) {
                os.write(rep.toString().getBytes(StandardCharsets.UTF_8));
            }
            rep.append("Saved: ").append(out.path).append('\n');
        } catch (Exception e) {
            rep.append("(report save failed: ").append(e.getMessage()).append(")\n");
        }
    }
}
