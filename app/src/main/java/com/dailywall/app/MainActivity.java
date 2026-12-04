package com.dailywall.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.text.method.ScrollingMovementMethod;
import android.util.Log;
import android.view.View;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.RadioGroup;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    // Shared across activity instances so a screen recreation never interrupts a download.
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();

    private ImageView image;
    private ProgressBar progress;
    private TextView title, explanation, credit, status;
    private View topBar, panel, link;
    private boolean expanded;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        setContentView(R.layout.activity_main);

        image = findViewById(R.id.image);
        progress = findViewById(R.id.progress);
        title = findViewById(R.id.title);
        explanation = findViewById(R.id.explanation);
        credit = findViewById(R.id.credit);
        status = findViewById(R.id.status);
        link = findViewById(R.id.link);
        topBar = findViewById(R.id.top_bar);
        panel = findViewById(R.id.panel);

        // Edge-to-edge: keep the top bar below the status bar and the panel above the navigation bar.
        int topPad = topBar.getPaddingTop(), bottomPad = panel.getPaddingBottom();
        findViewById(R.id.root).setOnApplyWindowInsetsListener((v, insets) -> {
            topBar.setPadding(topBar.getPaddingLeft(), topPad + insets.getSystemWindowInsetTop(),
                    topBar.getPaddingRight(), topBar.getPaddingBottom());
            panel.setPadding(panel.getPaddingLeft(), panel.getPaddingTop(), panel.getPaddingRight(),
                    bottomPad + insets.getSystemWindowInsetBottom());
            return insets;
        });

        SharedPreferences p = WallpaperRepo.prefs(this);
        DailyJobService.schedule(this, p.getBoolean("auto", true));

        // Tap the picture to see it clean, tap again to bring the text back.
        image.setOnClickListener(v -> {
            int vis = panel.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE;
            panel.setVisibility(vis);
            topBar.setVisibility(vis);
        });

        // Tap the explanation to read all of it.
        explanation.setOnClickListener(v -> setExpanded(!expanded));

        findViewById(R.id.settings).setOnClickListener(v -> showSettings());
        findViewById(R.id.apply).setOnClickListener(v -> applyNow());
        status.setOnClickListener(v -> load());
        link.setOnClickListener(v -> {
            String url = p.getString("link", "");
            if (!url.isEmpty()) {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                } catch (Exception ignored) {
                    // No browser installed.
                }
            }
        });

        if (!p.getBoolean("hint_shown", false)) {
            Toast.makeText(this, R.string.hint_tap, Toast.LENGTH_LONG).show();
            p.edit().putBoolean("hint_shown", true).apply();
        }
        load();
    }

    private void setExpanded(boolean on) {
        expanded = on;
        if (on) {
            explanation.setEllipsize(null);
            explanation.setMaxLines(12);
            explanation.setMovementMethod(new ScrollingMovementMethod());
        } else {
            explanation.setMovementMethod(null);
            explanation.setMaxLines(3);
            explanation.setEllipsize(android.text.TextUtils.TruncateAt.END);
            explanation.scrollTo(0, 0);
        }
    }

    private void showSettings() {
        SharedPreferences p = WallpaperRepo.prefs(this);
        View v = getLayoutInflater().inflate(R.layout.dialog_settings, null);

        RadioGroup source = v.findViewById(R.id.source_group);
        String cur = p.getString("source", WallpaperRepo.SRC_NATURE);
        source.check(WallpaperRepo.SRC_MIXED.equals(cur) ? R.id.src_mixed
                : WallpaperRepo.SRC_SPOTLIGHT.equals(cur) ? R.id.src_spotlight : R.id.src_nature);
        source.setOnCheckedChangeListener((g, id) -> {
            p.edit().putString("source", id == R.id.src_mixed ? WallpaperRepo.SRC_MIXED
                    : id == R.id.src_spotlight ? WallpaperRepo.SRC_SPOTLIGHT : WallpaperRepo.SRC_NATURE).apply();
            load();
        });

        RadioGroup target = v.findViewById(R.id.target_group);
        int t = p.getInt("target", WallpaperRepo.TARGET_BOTH);
        target.check(t == WallpaperRepo.TARGET_HOME ? R.id.tgt_home : t == WallpaperRepo.TARGET_LOCK ? R.id.tgt_lock : R.id.tgt_both);
        target.setOnCheckedChangeListener((g, id) -> p.edit().putInt("target",
                id == R.id.tgt_home ? WallpaperRepo.TARGET_HOME
                        : id == R.id.tgt_lock ? WallpaperRepo.TARGET_LOCK : WallpaperRepo.TARGET_BOTH).apply());

        Switch daily = v.findViewById(R.id.daily);
        daily.setChecked(p.getBoolean("auto", true));
        daily.setOnCheckedChangeListener((b, on) -> {
            p.edit().putBoolean("auto", on).apply();
            DailyJobService.schedule(this, on);
        });

        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle(R.string.settings)
                .setView(v)
                .setPositiveButton(R.string.done, null)
                .show();
    }

    /** Shows the cached picture right away, then fetches today's picture if needed. */
    private void load() {
        showCached();
        if (WallpaperRepo.isCurrent(this)) return;
        progress.setVisibility(View.VISIBLE);
        status.setText(R.string.loading);
        worker.execute(() -> {
            String error = null;
            try {
                WallpaperRepo.refresh(this);
            } catch (Exception e) {
                Log.w("DailyWall", "load failed", e);
                error = getString(R.string.error_load);
            }
            String err = error;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                progress.setVisibility(View.GONE);
                showCached();
                if (err != null) status.setText(err);
            });
        });
    }

    private void showCached() {
        SharedPreferences p = WallpaperRepo.prefs(this);
        boolean current = WallpaperRepo.isCurrent(this);
        title.setText(current ? p.getString("title", "") : getString(R.string.app_name));
        explanation.setText(current ? p.getString("explanation", "") : getString(R.string.intro));
        setExpanded(false);

        String c = current ? p.getString("credit", "") : "";
        int w = p.getInt("width", 0), h = p.getInt("height", 0);
        if (current && w > 0) {
            String res = String.format(Locale.US, "%d×%d", w, h);
            c = c.isEmpty() ? res : res + "  ·  " + c;
        }
        credit.setText(c);
        credit.setVisibility(c.isEmpty() ? View.GONE : View.VISIBLE);
        link.setVisibility(current && !p.getString("link", "").isEmpty() ? View.VISIBLE : View.GONE);

        String date = p.getString("date", "");
        status.setText(WallpaperRepo.isApplied(this) ? getString(R.string.status_applied, date)
                : current ? getString(R.string.status_today, date) : "");

        if (!WallpaperRepo.imageFile(this).exists()) return;
        int side = Math.max(getResources().getDisplayMetrics().widthPixels,
                getResources().getDisplayMetrics().heightPixels);
        worker.execute(() -> {
            Bitmap bmp = WallpaperRepo.decode(WallpaperRepo.imageFile(this), side);
            runOnUiThread(() -> {
                if (!isDestroyed() && bmp != null) image.setImageBitmap(bmp);
            });
        });
    }

    private void applyNow() {
        progress.setVisibility(View.VISIBLE);
        status.setText(R.string.applying);
        worker.execute(() -> {
            int msg;
            try {
                WallpaperRepo.refresh(this);
                WallpaperRepo.apply(this);
                msg = R.string.applied;
                runOnUiThread(this::showCached);
            } catch (Exception e) {
                Log.w("DailyWall", "apply failed", e);
                msg = R.string.error_apply;
            }
            int m = msg;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                progress.setVisibility(View.GONE);
                if (m != R.string.applied) status.setText(m);
                Toast.makeText(getApplicationContext(), m, Toast.LENGTH_SHORT).show();
            });
        });
    }
}
