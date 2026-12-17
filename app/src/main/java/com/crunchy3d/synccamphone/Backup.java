package com.crunchy3d.synccamphone;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * V0.110 dev07 (#55, user 2026-12-06): settings and calibrations saved as text files in
 * Download/SyncCamPhone/Backup and loaded back (any file, chosen in Android's file picker).
 * File: "#" comment lines, "key=value" header lines (kind, app, phone, date), then one value per line:
 * "@prefsFile|key|type|value" (type b / i / l / f / s, key and value URL-encoded).
 * Settings = prefs "master" (what "Reset settings" clears). Calibrations = what this phone measured itself (what
 * "Reset calibrations" clears), without the 30-min clock memory (tied to the phone's running time).
 */
final class Backup {
    private Backup() {}

    static final String SETTINGS = "settings", CALIBRATIONS = "calibrations";
    /** Prefs files that belong to the calibrations completely. */
    private static final String[] CAL_FILES = {"drift", "rate", "astroSync", "wb", "remote"};
    static final String SOUND_KEY = "soundOffsetMs";

    /** The calibration keys of prefs "device" (it also holds the download folder choice, which is kept). */
    static boolean deviceCalKey(String k) {
        return k.startsWith("tsOffsetMs") || k.startsWith("teleZoom_") || k.equals(SOUND_KEY)
                || k.equals("levelOffset") || k.equals("pitchOffset")              // V0.211: leveller offsets
                || k.equals("longCalTable") || k.equals("longCalStatus2");         // V0.211: Long-frame test
    }

    private static boolean belongs(String kind, String file, String key) {
        if (SETTINGS.equals(kind)) return "master".equals(file);
        if ("device".equals(file)) return deviceCalKey(key);
        for (String f : CAL_FILES) if (f.equals(file)) return true;
        return false;
    }

    /** "Reset calibrations": everything this phone measured itself (+ the 30-min clock memory). */
    static void clearCalibrations(Context ctx) {
        for (String f : CAL_FILES) ctx.getSharedPreferences(f, Context.MODE_PRIVATE).edit().clear().commit();
        ctx.getSharedPreferences("clock", Context.MODE_PRIVATE).edit().clear().commit();
        SharedPreferences dev = ctx.getSharedPreferences("device", Context.MODE_PRIVATE);
        SharedPreferences.Editor e = dev.edit();
        for (String k : dev.getAll().keySet()) if (deviceCalKey(k)) e.remove(k);
        e.commit();
    }

    static void clearSettings(Context ctx) {
        ctx.getSharedPreferences("master", Context.MODE_PRIVATE).edit().clear().commit();
    }

    /** Writes the file; returns its path as shown to the user. */
    static String save(Context ctx, String kind) throws IOException {
        String phone = SyncNet.deviceName(ctx);
        StringBuilder sb = new StringBuilder();
        sb.append("# ").append(App.NAME).append(' ').append(kind).append(" - load with SYSTEM > Reset & backup\n");
        sb.append("kind=").append(kind).append('\n');
        sb.append("app=").append(App.VERSION).append('\n');
        sb.append("phone=").append(phone).append('\n');
        sb.append("date=").append(new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date())).append('\n');
        String[] files = SETTINGS.equals(kind) ? new String[]{"master"}
                : new String[]{"device", "drift", "rate", "astroSync", "wb", "remote"};
        int n = 0;
        for (String f : files) {
            for (Map.Entry<String, ?> en : ctx.getSharedPreferences(f, Context.MODE_PRIVATE).getAll().entrySet()) {
                if (!belongs(kind, f, en.getKey())) continue;
                Object v = en.getValue();
                String t = v instanceof Boolean ? "b" : v instanceof Integer ? "i" : v instanceof Long ? "l"
                        : v instanceof Float ? "f" : v instanceof String ? "s" : null;
                if (t == null) continue;
                sb.append('@').append(f).append('|').append(enc(en.getKey())).append('|').append(t).append('|')
                        .append(enc(String.valueOf(v))).append('\n');
                n++;
            }
        }
        sb.append("# ").append(n).append(" values\n");
        String tag = phone.replaceAll("[^A-Za-z0-9]+", "-");
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(new Date());
        Downloads.Out out = Downloads.open(ctx, "Backup/" + kind + "_" + tag + "_" + stamp + ".txt", "text/plain");
        try (OutputStream os = out.stream) {
            os.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        }
        return out.path;
    }

    static final class Parsed {
        String kind = "", app = "", phone = "", date = "";
        final List<String[]> rows = new ArrayList<>();   // {file, key, type, value}
    }

    static Parsed read(Context ctx, Uri u) throws IOException {
        Parsed p = new Parsed();
        InputStream in = ctx.getContentResolver().openInputStream(u);
        if (in == null) throw new IOException("cannot open the file");
        try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            int lines = 0;
            while ((line = r.readLine()) != null) {
                if (++lines > 10_000) break;                  // not one of our files
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                if (line.startsWith("@")) {
                    String[] f = line.substring(1).split("\\|", -1);
                    if (f.length == 4) p.rows.add(new String[]{f[0], dec(f[1]), f[2], dec(f[3])});
                } else if (line.startsWith("kind=")) p.kind = line.substring(5);
                else if (line.startsWith("app=")) p.app = line.substring(4);
                else if (line.startsWith("phone=")) p.phone = line.substring(6);
                else if (line.startsWith("date=")) p.date = line.substring(5);
            }
        }
        return p;
    }

    /** Replaces the settings or calibrations of this phone with the file's values; returns the number loaded. */
    static int apply(Context ctx, Parsed p) {
        if (SETTINGS.equals(p.kind)) clearSettings(ctx);
        else clearCalibrations(ctx);
        Map<String, SharedPreferences.Editor> eds = new java.util.HashMap<>();
        int n = 0;
        for (String[] r : p.rows) {
            if (!belongs(p.kind, r[0], r[1])) continue;
            SharedPreferences.Editor e = eds.get(r[0]);
            if (e == null) {
                e = ctx.getSharedPreferences(r[0], Context.MODE_PRIVATE).edit();
                eds.put(r[0], e);
            }
            try {
                switch (r[2]) {
                    case "b": e.putBoolean(r[1], Boolean.parseBoolean(r[3])); break;
                    case "i": e.putInt(r[1], Integer.parseInt(r[3])); break;
                    case "l": e.putLong(r[1], Long.parseLong(r[3])); break;
                    case "f": e.putFloat(r[1], Float.parseFloat(r[3])); break;
                    case "s": e.putString(r[1], r[3]); break;
                    default: continue;
                }
                n++;
            } catch (NumberFormatException ignored) {
            }
        }
        for (SharedPreferences.Editor e : eds.values()) e.commit();
        return n;
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            return s;
        }
    }

    private static String dec(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }
}
