package com.crunchy3d.synccamphone;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.hardware.camera2.CameraManager;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * Start screen: choose the role of this phone. Follows the phone's orientation (landscape: two
 * halves, CAMERA at the right edge - dev08). The lens is no longer chosen here: the master chooses it
 * for all phones
 * (Lenses, 2026-11-20); the lenses found on this phone are listed.
 */
public class MainActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        boolean land = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        LinearLayout inner = new LinearLayout(this);
        inner.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(land ? 16 : 24);
        inner.setPadding(pad, pad, pad, pad);
        scroll.addView(inner);

        TextView title = new TextView(this);
        title.setText(App.TITLE);
        title.setTextSize(24);
        title.setPadding(0, 0, 0, dp(4));
        inner.addView(title);
        TextView name = new TextView(this);
        name.setText(SyncNet.deviceName(this));
        name.setPadding(0, 0, 0, dp(land ? 12 : 24));
        inner.addView(name);

        if (land) landButtons(inner);
        else portraitButtons(inner);

        TextView hint = new TextView(this);
        hint.setText(lensLine() + "\n\nHotspot on one phone (CONTROL or CAMERA, its Wi-Fi off); "
                + "the other phones connect to it.");   // V0.211 (user)
        hint.setTextSize(13);
        hint.setPadding(0, dp(land ? 8 : 20), 0, 0);
        inner.addView(hint);

        setContentView(scroll);
        // camera, sound, and reading photos / videos in Download (the file numbering continues
        // after the highest number there, also for files of an earlier install)
        List<String> need = new ArrayList<>();
        need.add(Manifest.permission.CAMERA);
        need.add(Manifest.permission.RECORD_AUDIO);
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            need.add(Manifest.permission.READ_MEDIA_IMAGES);
            need.add(Manifest.permission.READ_MEDIA_VIDEO);
        } else {
            need.add(Manifest.permission.READ_EXTERNAL_STORAGE);
        }
        List<String> ask = new ArrayList<>();
        for (String p : need) if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) ask.add(p);
        if (!ask.isEmpty()) requestPermissions(ask.toArray(new String[0]), 1);
        askFolder();
    }

    // dev11 (A): a build without the photo read permission (Google Play: 3DDualCam) asks once for the folder
    // Download/SyncCamPhone, so the file numbers continue after photos saved by other versions of the app
    private static final int REQ_TREE = 7;
    private static boolean folderAsked;               // once per app start

    private void askFolder() {
        if (folderAsked || Downloads.buildCanRead(this) || Downloads.tree(this) != null || !Downloads.folderExists()
                || getSharedPreferences("device", MODE_PRIVATE).getBoolean(Downloads.PREF_TREE_NEVER, false)) return;
        folderAsked = true;
        new android.app.AlertDialog.Builder(this)
                .setTitle("File numbers")
                .setMessage("Photos and videos of other versions of " + App.NAME + " may already be in Download/"
                        + App.FOLDER + ". To continue their numbers (instead of starting again at 0001), allow this "
                        + "app to read that folder once.\n\nNext screen: the folder " + App.FOLDER
                        + " is open - tap \"Use this folder\", then \"Allow\".")
                .setPositiveButton("Choose folder", (d, w) -> {
                    try {
                        startActivityForResult(Downloads.treeIntent(), REQ_TREE);
                    } catch (Exception e) {
                        android.widget.Toast.makeText(this, "No folder dialog on this phone", android.widget.Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton("Not now", null)
                .setNeutralButton("Don't ask again", (d, w) -> getSharedPreferences("device", MODE_PRIVATE).edit()
                        .putBoolean(Downloads.PREF_TREE_NEVER, true).apply())
                .show();
    }

    @Override
    protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req, result, data);
        if (req != REQ_TREE || result != RESULT_OK || data == null) return;
        boolean ok;
        try {
            ok = Downloads.acceptTree(this, data.getData());
        } catch (Exception e) {
            ok = false;
        }
        android.widget.Toast.makeText(this, ok ? "Folder allowed: the file numbers continue"
                : "Please choose the folder Download/" + App.FOLDER, android.widget.Toast.LENGTH_LONG).show();
        if (!ok) {
            folderAsked = false;
            askFolder();
        }
    }

    /** "Lenses: Main 1x, Ultra-wide 0.5x, Front" (+ the ones the sync cannot use). */
    private String lensLine() {
        StringBuilder sb = new StringBuilder("Lenses: ");
        List<Lenses.Lens> all = Lenses.detect(getSystemService(CameraManager.class));
        boolean first = true;
        for (Lenses.Lens l : all) {
            if (!l.ok) continue;
            sb.append(first ? "" : ", ").append(l.label());
            first = false;
        }
        if (first) sb.append("none found");
        for (Lenses.Lens l : all) if (!l.ok) sb.append("\n").append(l.label()).append(": not usable (").append(l.reason).append(')');
        return sb.toString();
    }

    /** Portrait: the buttons one below the other (CONTROL + CAMERA | CAMERA side by side). */
    private void portraitButtons(LinearLayout inner) {
        // dev08 (user 2026-11-29): CONTROL + CAMERA and CAMERA side by side (touch is more precise horizontally)
        LinearLayout pair = new LinearLayout(this);
        pair.setOrientation(LinearLayout.HORIZONTAL);
        addButton(pair, "CONTROL + CAMERA", SyncActivity.ROLE_MASTER_CAMERA, false);
        addButton(pair, "CAMERA", SyncActivity.ROLE_CAMERA, false);
        for (int k = 0; k < 2; k++) {
            LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(0, dp(64), 1f);
            hp.setMargins(k == 0 ? 0 : dp(4), 0, k == 0 ? dp(4) : 0, 0);
            pair.getChildAt(k).setLayoutParams(hp);
        }
        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        pp.setMargins(0, dp(4), 0, dp(4));
        inner.addView(pair, pp);
        addButton(inner, "CONTROL only", SyncActivity.ROLE_MASTER_ONLY, false);
        inner.addView(monoButton(), buttonParams(false));
        inner.addView(probeButton(), buttonParams(false));
    }

    /**
     * Landscape (V0.109 dev08, user 2026-12-05): two halves. Left: CONTROL + CAMERA, CONTROL only.
     * Right: CAMERA, MONO, Probe. CAMERA ends at the right edge, so it stays clickable when another
     * phone covers all but the rightmost quarter of this screen (overlapping stereo pair).
     */
    private void landButtons(LinearLayout inner) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout colA = new LinearLayout(this);
        colA.setOrientation(LinearLayout.VERTICAL);
        LinearLayout colB = new LinearLayout(this);
        colB.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams la = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        la.setMargins(0, 0, dp(4), 0);
        LinearLayout.LayoutParams lb = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lb.setMargins(dp(4), 0, 0, 0);
        row.addView(colA, la);
        row.addView(colB, lb);
        inner.addView(row);
        addButton(colA, "CONTROL + CAMERA", SyncActivity.ROLE_MASTER_CAMERA, true);
        addButton(colA, "CONTROL only", SyncActivity.ROLE_MASTER_ONLY, true);
        addButton(colB, "CAMERA", SyncActivity.ROLE_CAMERA, true);
        colB.addView(monoButton(), buttonParams(true));
        colB.addView(probeButton(), buttonParams(true));
    }

    /** A single phone (no stereo pair): master + camera with MONO file names, no position question. */
    private Button monoButton() {
        Button mono = new Button(this);
        mono.setText("MONO camera");
        mono.setAllCaps(false);
        mono.setOnClickListener(v -> {
            Intent i = new Intent(this, SyncActivity.class);
            i.putExtra(SyncActivity.EXTRA_ROLE, SyncActivity.ROLE_MASTER_CAMERA);
            i.putExtra(SyncActivity.EXTRA_SIDE, Downloads.SIDE_MONO);
            startActivity(i);
        });
        return mono;
    }

    private Button probeButton() {
        Button probe = new Button(this);
        probe.setText("Probe (camera tests)");
        probe.setAllCaps(false);
        probe.setOnClickListener(v -> startActivity(new Intent(this, ProbeActivity.class)));
        return probe;
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics()));
    }

    private LinearLayout.LayoutParams buttonParams(boolean land) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                dp(land ? 56 : 64));
        lp.setMargins(0, dp(4), 0, dp(4));
        return lp;
    }

    private void addButton(LinearLayout parent, String text, int role, boolean land) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setOnClickListener(v -> {
            Intent i = new Intent(this, SyncActivity.class);
            i.putExtra(SyncActivity.EXTRA_ROLE, role);
            if (role == SyncActivity.ROLE_MASTER_ONLY) {
                startActivity(i);
                return;
            }
            // every start: the phones may have changed places (file names end with -l / -r)
            // dev08: LEFT and RIGHT side by side, like the phones
            LinearLayout sides = new LinearLayout(this);
            sides.setOrientation(LinearLayout.HORIZONTAL);
            sides.setPadding(dp(16), dp(8), dp(16), 0);
            final android.app.AlertDialog[] dlg = new android.app.AlertDialog[1];
            String[] sideText = {"LEFT\nfiles -l", "RIGHT\nfiles -r"};
            for (int k = 0; k < 2; k++) {
                final int which = k;
                Button sb = new Button(this);
                sb.setText(sideText[k]);
                sb.setAllCaps(false);
                sb.setTextSize(18);
                sb.setOnClickListener(w -> {
                    if (dlg[0] != null) dlg[0].dismiss();
                    i.putExtra(SyncActivity.EXTRA_SIDE, which);
                    startActivity(i);
                });
                LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(0, dp(80), 1f);
                sp.setMargins(k == 0 ? 0 : dp(4), 0, k == 0 ? dp(4) : 0, 0);
                sides.addView(sb, sp);
            }
            dlg[0] = new android.app.AlertDialog.Builder(this)
                    .setTitle("Position of this camera")
                    .setView(sides)
                    .setNegativeButton("Cancel", null)
                    .show();
            // dev08 (user 2026-12-05): landscape -> the dialog as wide as the screen, so RIGHT is on the
            // right half and still clickable when only the rightmost quarter of the screen is visible
            if (land && dlg[0].getWindow() != null)
                dlg[0].getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        });
        parent.addView(b, buttonParams(land));
    }
}
