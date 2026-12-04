package com.dailywall.app;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.text.method.ScrollingMovementMethod;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    private ImageView image;
    private ProgressBar progress;
    private TextView title, explanation, credit, link, status;
    private Button sourceBtn, targetBtn;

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
        link = findViewById(R.id.link);
        status = findViewById(R.id.status);
        sourceBtn = findViewById(R.id.source);
        targetBtn = findViewById(R.id.target);
        Switch daily = findViewById(R.id.daily);
        View panel = findViewById(R.id.panel);

        explanation.setMovementMethod(new ScrollingMovementMethod());

        // Keep the text panel above the navigation bar (edge-to-edge layout).
        int pad = panel.getPaddingBottom();
        panel.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(v.getPaddingLeft(), v.getPaddingTop(), v.getPaddingRight(),
                    pad + insets.getSystemWindowInsetBottom());
            return insets;
        });

        SharedPreferences p = WallpaperRepo.prefs(this);

        daily.setChecked(p.getBoolean("auto", true));
        DailyJobService.schedule(this, daily.isChecked());
        daily.setOnCheckedChangeListener((b, on) -> {
            p.edit().putBoolean("auto", on).apply();
            DailyJobService.schedule(this, on);
        });

        sourceBtn.setOnClickListener(v -> {
            boolean nature = WallpaperRepo.SRC_NATURE.equals(p.getString("source", WallpaperRepo.SRC_NATURE));
            p.edit().putString("source", nature ? WallpaperRepo.SRC_MIXED : WallpaperRepo.SRC_NATURE).apply();
            updateButtons();
            load();
        });

        targetBtn.setOnClickListener(v -> {
            p.edit().putInt("target", (p.getInt("target", WallpaperRepo.TARGET_BOTH) + 1) % 3).apply();
            updateButtons();
        });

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

        updateButtons();
        load();
    }

    @Override
    protected void onDestroy() {
        worker.shutdownNow();
        super.onDestroy();
    }

    private void updateButtons() {
        SharedPreferences p = WallpaperRepo.prefs(this);
        boolean nature = WallpaperRepo.SRC_NATURE.equals(p.getString("source", WallpaperRepo.SRC_NATURE));
        sourceBtn.setText(nature ? R.string.source_nature : R.string.source_mixed);
        int t = p.getInt("target", WallpaperRepo.TARGET_BOTH);
        targetBtn.setText(t == WallpaperRepo.TARGET_HOME ? R.string.target_home
                : t == WallpaperRepo.TARGET_LOCK ? R.string.target_lock : R.string.target_both);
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
        title.setText(p.getString("title", getString(R.string.app_name)));
        explanation.setText(p.getString("explanation", getString(R.string.intro)));
        String c = p.getString("credit", "");
        credit.setText(c);
        credit.setVisibility(c.isEmpty() ? View.GONE : View.VISIBLE);
        link.setVisibility(p.getString("link", "").isEmpty() ? View.GONE : View.VISIBLE);
        String date = p.getString("date", "");
        status.setText(WallpaperRepo.isApplied(this) ? getString(R.string.status_applied, date)
                : WallpaperRepo.isCurrent(this) ? getString(R.string.status_today, date) : "");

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
