package com.crunchy3d.synccamphone;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Writes files to Download/CamSyncProbe (API 29+) or the app's external files dir. A name may
 * start with a sub-folder ("Frames/...", "Info/...", "Mono/...").
 *
 * Stereo naming: every camera phone is told at start whether it is the LEFT or RIGHT camera of a
 * stereo pair (or MONO). Images / videos: 3D_img_0001-l.jpg / .dng, 3D_vid_0001-r.mp4 (stereo
 * software pairs them by the -l / -r ending); single burst frames Frames/3D_img_0001_frame0-l.dng;
 * information Info/3D_img_0001_info-l.txt; mono phones Mono/2D_img_0001.jpg (and Mono/Frames,
 * Mono/Info). The number is the master's photo / record number: it continues after the highest
 * number found on any phone (deleting all files starts at 0001 again).
 */
final class Downloads {
    private Downloads() {}

    static final int SIDE_LEFT = 0, SIDE_RIGHT = 1, SIDE_MONO = 2;
    static final String[] SIDE_NAMES = {"LEFT", "RIGHT", "MONO"};
    static volatile int side = SIDE_MONO;

    private static String stem(String kind, int n) {
        return String.format(Locale.US, "%s_%s_%04d", side == SIDE_MONO ? "2D" : "3D", kind, n);
    }

    private static String suffix() {
        return side == SIDE_LEFT ? "-l" : side == SIDE_RIGHT ? "-r" : "";
    }

    // time-lapse (2026-11-21): every sequence in its own folder "Timelapse_NNNN/" (NNNN = its first photo)
    static volatile String sub = "";

    private static String dir() {
        return (side == SIDE_MONO ? "Mono/" : "") + sub;
    }

    /** Image / video: "3D_img_0001-l.jpg" (kind "img" or "vid"). */
    static String mainName(String kind, int n, String ext) {
        return dir() + stem(kind, n) + suffix() + "." + ext;
    }

    /** Single burst frame k: "Frames/3D_img_0001_frame0-l.dng". */
    static String frameName(int n, int k) {
        return dir() + "Frames/" + stem("img", n) + "_frame" + k + suffix() + ".dng";
    }

    /** Side file: "Info/3D_img_0001_info-l.txt" (what = "info", "frames", ...). */
    static String infoName(String kind, int n, String what, String ext) {
        return dir() + "Info/" + stem(kind, n) + "_" + what + suffix() + "." + ext;
    }

    private static final java.util.regex.Pattern NUMBERED =
            java.util.regex.Pattern.compile("^[23]D_(img|vid)_(\\d+)");

    /**
     * Highest image and video number in Download/CamSyncProbe and its sub-folders: {img, vid}
     * (0 = none). Files of an earlier install are visible only with the photo / video permission.
     */
    static int[] maxNumbers(Context ctx) {
        int[] mx = {0, 0};
        StringBuilder diag = new StringBuilder();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                Uri u = MediaStore.Files.getContentUri("external");
                boolean own = Build.VERSION.SDK_INT >= 30;
                try (android.database.Cursor c = ctx.getContentResolver().query(u,
                        own ? new String[]{MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.OWNER_PACKAGE_NAME}
                                : new String[]{MediaStore.MediaColumns.DISPLAY_NAME},
                        MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ? OR " + MediaStore.MediaColumns.RELATIVE_PATH
                                + " LIKE ?",
                        new String[]{Environment.DIRECTORY_DOWNLOADS + "/" + App.FOLDER + "%",
                                Environment.DIRECTORY_DOWNLOADS + "/" + App.OLD_FOLDER + "%"}, null)) {
                    // dev11 diagnostics: which apps' files this app sees, and the highest number per app
                    java.util.TreeMap<String, int[]> per = new java.util.TreeMap<>();
                    while (c != null && c.moveToNext()) {
                        note(c.getString(0), mx);
                        String o = own ? String.valueOf(c.getString(1)) : "?";
                        int[] p = per.get(o);
                        if (p == null) per.put(o, p = new int[]{0, 0, 0});
                        p[0]++;
                        int[] one = {0, 0};
                        note(c.getString(0), one);
                        p[1] = Math.max(p[1], one[0]);
                        p[2] = Math.max(p[2], one[1]);
                    }
                    for (java.util.Map.Entry<String, int[]> e : per.entrySet())
                        diag.append(' ').append(e.getKey()).append(": ").append(e.getValue()[0]).append(" files, img ")
                                .append(e.getValue()[1]).append(" vid ").append(e.getValue()[2]).append(';');
                }
            } else {
                scanDir(ctx.getExternalFilesDir(null), mx);
            }
        } catch (Exception ignored) {
            // no permission / no files: numbering from the session only
        }
        Uri tree = tree(ctx);                 // dev11 (A): the folder the user allowed (builds without read permission)
        if (tree != null) {
            try {
                scanTree(ctx, tree, android.provider.DocumentsContract.getTreeDocumentId(tree), mx, 0);
            } catch (Exception ignored) {
                // access revoked / folder gone: as without it
            }
        }
        android.util.Log.i("SyncCamPhone", "numbers at start (" + ctx.getPackageName() + "): img " + mx[0] + " vid "
                + mx[1] + "; MediaStore by owner:" + (diag.length() > 0 ? diag : " none") + " folder access: "
                + (tree != null ? "yes" : "no"));
        return mx;
    }

    // ------------------------------------------------------------------ dev11 (A): folder access without permission
    // A build without the photo / video read permission (Google Play: 3DDualCam) sees only the files it saved
    // itself. The user can allow the folder Download/SyncCamPhone once (Android's folder dialog, no permission):
    // then all file names are visible and the numbering continues as in the full version.
    static final String PREF_TREE = "folderTree", PREF_TREE_NEVER = "folderTreeNever";
    static final String TREE_DOC_ID = "primary:" + Environment.DIRECTORY_DOWNLOADS + "/" + App.FOLDER;

    /** True if the manifest of this build asks for the photo read permission (the full version). */
    static boolean buildCanRead(Context ctx) {
        String want = Build.VERSION.SDK_INT >= 33 ? android.Manifest.permission.READ_MEDIA_IMAGES
                : android.Manifest.permission.READ_EXTERNAL_STORAGE;
        try {
            String[] req = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(),
                    android.content.pm.PackageManager.GET_PERMISSIONS).requestedPermissions;
            if (req != null) for (String p : req) if (want.equals(p)) return true;
        } catch (Exception ignored) {
        }
        return false;
    }

    /** Download/SyncCamPhone exists (a directory is visible also without the read permission). */
    static boolean folderExists() {
        return new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), App.FOLDER).isDirectory();
    }

    /** The allowed folder, if its access is still granted. */
    static Uri tree(Context ctx) {
        String s = ctx.getSharedPreferences("device", Context.MODE_PRIVATE).getString(PREF_TREE, null);
        if (s == null) return null;
        Uri u = Uri.parse(s);
        for (android.content.UriPermission p : ctx.getContentResolver().getPersistedUriPermissions())
            if (p.getUri().equals(u) && p.isReadPermission()) return u;
        return null;
    }

    /** Folder dialog result: keeps it if it is Download/SyncCamPhone. */
    static boolean acceptTree(Context ctx, Uri u) {
        if (u == null) return false;
        String id = android.provider.DocumentsContract.getTreeDocumentId(u);
        if (id == null || !id.equalsIgnoreCase(TREE_DOC_ID)) return false;
        ctx.getContentResolver().takePersistableUriPermission(u, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
        ctx.getSharedPreferences("device", Context.MODE_PRIVATE).edit().putString(PREF_TREE, u.toString()).apply();
        return true;
    }

    /** Folder dialog, opened at Download/SyncCamPhone. */
    static android.content.Intent treeIntent() {
        android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI, android.provider.DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents", TREE_DOC_ID));
        return i;
    }

    private static void scanTree(Context ctx, Uri tree, String docId, int[] mx, int depth) {
        Uri kids = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
        try (android.database.Cursor c = ctx.getContentResolver().query(kids, new String[]{
                android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE}, null, null, null)) {
            while (c != null && c.moveToNext()) {
                if (android.provider.DocumentsContract.Document.MIME_TYPE_DIR.equals(c.getString(2))) {
                    if (depth < 4) scanTree(ctx, tree, c.getString(0), mx, depth + 1);
                } else {
                    note(c.getString(1), mx);
                }
            }
        }
    }

    // ------------------------------------------------------------------ dev11 (B): Android renamed a file
    // A number can exist on this phone without the app seeing it (no read permission, files of another app or of an
    // earlier install): Android then saves "3D_img_0005-r (1).jpg". The phone reports it (STATUS 42 / own note on the
    // CONTROL) and looks for the next free number (test names, deleted at once), so CONTROL continues after it.
    static volatile int clashImg, clashVid;   // highest number known to exist on this phone (from renames / tests)
    static volatile String clash = "-";       // last renamed main file: "3D_img_0005-r.jpg -> 3D_img_0005-r (1).jpg"
    private static final java.util.regex.Pattern MAIN =
            java.util.regex.Pattern.compile("^([23]D_(img|vid)_)(\\d+)((-[lr])?\\.\\w+)$");

    private static String displayName(Context ctx, Uri u) {
        try (android.database.Cursor c = ctx.getContentResolver().query(u,
                new String[]{MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null)) {
            return c != null && c.moveToFirst() ? c.getString(0) : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static void renamed(Context ctx, ContentValues v, String want, String got) {
        int[] mx = {0, 0};
        note(want, mx);
        if (mx[0] == 0 && mx[1] == 0) return;                // not a numbered file (clock logs etc.)
        clashImg = Math.max(clashImg, mx[0]);
        clashVid = Math.max(clashVid, mx[1]);
        java.util.regex.Matcher m = MAIN.matcher(want);
        if (!m.matches()) return;                            // Info / Frames: the main file reports it
        clash = want + " -> " + got;
        android.util.Log.w("SyncCamPhone", "file name existed: " + clash);
        final ContentValues base = new ContentValues(v);
        new Thread(() -> probe(ctx, base, m.group(1), Integer.parseInt(m.group(3)), m.group(4), mx[0] > 0), "probe-numbers").start();
    }

    /** Next free number after n: test names n+1, n+2, n+4 ... then halving (each test file deleted at once). */
    private static void probe(Context ctx, ContentValues base, String pre, int n, String post, boolean img) {
        int taken = n, step = 1, free = -1;
        for (int k = 0; k < 20 && free < 0; k++, step *= 2) {   // up to n + 2^19
            int t = n + step;
            if (exists(ctx, base, pre, t, post)) taken = t;
            else free = t;
        }
        if (free < 0) return;
        while (free - taken > 1) {                            // the first free number after the last taken one
            int mid = (taken + free) >>> 1;
            if (exists(ctx, base, pre, mid, post)) taken = mid;
            else free = mid;
        }
        if (img) clashImg = Math.max(clashImg, taken);
        else clashVid = Math.max(clashVid, taken);
        android.util.Log.i("SyncCamPhone", "numbers: " + String.format(Locale.US, "%s%04d%s", pre, taken, post)
                + " is the highest found -> next " + free);
    }

    private static boolean exists(Context ctx, ContentValues base, String pre, int n, String post) {
        String name = String.format(Locale.US, "%s%04d%s", pre, n, post);
        ContentValues v = new ContentValues(base);
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        // dev12: NOT pending - Android does not check the name of a pending file against existing files (dev11
        // test: every tested number looked free). An empty normal file, deleted a few ms later.
        Uri u = null;
        try {
            u = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (u == null) return false;
            String got = displayName(ctx, u);
            return got != null && !got.equals(name);
        } catch (IllegalStateException e) {
            return true;                                      // "(1)" .. "(31)" all used: certainly taken
        } catch (Exception e) {
            return false;
        } finally {
            if (u != null) try {
                ctx.getContentResolver().delete(u, null, null);
            } catch (Exception ignored) {
            }
        }
    }

    private static void scanDir(File d, int[] mx) {
        File[] fs = d == null ? null : d.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) scanDir(f, mx);
            else note(f.getName(), mx);
        }
    }

    private static void note(String name, int[] mx) {
        if (name == null) return;
        java.util.regex.Matcher m = NUMBERED.matcher(name);
        if (!m.find()) return;
        try {
            int n = Integer.parseInt(m.group(2));
            int k = m.group(1).equals("img") ? 0 : 1;
            mx[k] = Math.max(mx[k], n);
        } catch (NumberFormatException ignored) {
            // more digits than an int: ignored
        }
    }

    /** "Frames/x.dng" -> {"/Frames", "x.dng"}; "x.dng" -> {"", "x.dng"}. */
    private static String[] split(String name) {
        int s = name.lastIndexOf('/');
        return s < 0 ? new String[]{"", name} : new String[]{"/" + name.substring(0, s), name.substring(s + 1)};
    }

    static final class Out {
        final OutputStream stream;
        final String path;
        final Uri uri;                     // for reading the file back (photo viewer)

        Out(OutputStream stream, String path, Uri uri) {
            this.stream = stream;
            this.path = path;
            this.uri = uri;
        }
    }

    /** e.g. "timing_cam0_Pixel-7a_20261114_001500.txt" */
    static String fileName(String base, String ext) {
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        String model = Build.MODEL.replaceAll("[^A-Za-z0-9]+", "-");
        return base + "_" + model + "_" + stamp + "." + ext;
    }

    static Out open(Context ctx, String name, String mime) throws IOException {
        String[] sn = split(name);
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, sn[1]);
            v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + App.FOLDER + sn[0]);
            Uri uri = insert(ctx, v, sn[1]);
            OutputStream os = ctx.getContentResolver().openOutputStream(uri);
            if (os == null) throw new IOException("cannot open output");
            return new Out(os, "Download/" + App.FOLDER + sn[0] + "/"
                    + v.getAsString(MediaStore.MediaColumns.DISPLAY_NAME), uri);
        }
        File f = local(ctx, name);
        return new Out(new FileOutputStream(f), f.getAbsolutePath(), Uri.fromFile(f));
    }

    private static File local(Context ctx, String name) {
        File f = new File(ctx.getExternalFilesDir(null), name);
        File p = f.getParentFile();
        if (p != null) p.mkdirs();
        return f;
    }

    /**
     * MediaStore insert; if Android refuses the name (it numbers duplicates "(1)" .. "(31)" and
     * then throws IllegalStateException), the name gets a time stamp instead.
     */
    private static Uri insert(Context ctx, ContentValues v, String name) throws IOException {
        Uri uri;
        try {
            uri = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        } catch (IllegalStateException e) {
            int dot = name.lastIndexOf('.');
            String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            String alt = dot > 0 ? name.substring(0, dot) + "_" + stamp + name.substring(dot) : name + "_" + stamp;
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, alt);
            uri = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        }
        if (uri == null) throw new IOException("MediaStore insert failed");
        String got = displayName(ctx, uri);                  // dev11 (B): renamed by Android?
        if (got != null && !got.equals(name)) {
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, got);    // the path reported to the user is the real one
            renamed(ctx, v, name, got);
        }
        return uri;
    }

    static final class Fd {
        final ParcelFileDescriptor pfd;
        final String path;

        Fd(ParcelFileDescriptor pfd, String path) {
            this.pfd = pfd;
            this.path = path;
        }
    }

    /** Read/write file descriptor (MediaMuxer needs to seek). */
    static Fd openFd(Context ctx, String name, String mime) throws IOException {
        String[] sn = split(name);
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, sn[1]);
            v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + App.FOLDER + sn[0]);
            Uri uri = insert(ctx, v, sn[1]);
            ParcelFileDescriptor pfd = ctx.getContentResolver().openFileDescriptor(uri, "rw");
            if (pfd == null) throw new IOException("cannot open output");
            return new Fd(pfd, "Download/" + App.FOLDER + sn[0] + "/"
                    + v.getAsString(MediaStore.MediaColumns.DISPLAY_NAME));
        }
        File f = local(ctx, name);
        return new Fd(ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_CREATE
                | ParcelFileDescriptor.MODE_READ_WRITE | ParcelFileDescriptor.MODE_TRUNCATE), f.getAbsolutePath());
    }

    static String mimeFor(String ext) {
        return ext.equals("csv") ? "text/csv" : "text/plain";
    }
}
