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
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.RadioGroup;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    // Shared across activity instances so a screen recreation never interrupts a download.
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();

    private ImageView image;
    private ProgressBar progress;
    private TextView title, explanation, credit, status;
    private View topBar, panel, link, apply;
    private ImageButton keep;
    private boolean expanded;
    /** True while a picture is kept but the user is looking at a picture from another source. */
    private boolean browsing;
    /** True while the kept picture is on screen. */
    private boolean showingPinned;
    private String linkUrl = "";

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
        apply = findViewById(R.id.apply);
        keep = findViewById(R.id.keep);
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

        DailyJobService.schedule(this, WallpaperRepo.autoChange(this));
        DailyReceiver.scheduleMidnight(this);

        // Tap the picture to see it clean, tap again to bring the text back.
        image.setOnClickListener(v -> {
            int vis = panel.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE;
            panel.setVisibility(vis);
            topBar.setVisibility(vis);
        });

        // Tap the explanation to read all of it.
        explanation.setOnClickListener(v -> setExpanded(!expanded));

        findViewById(R.id.settings).setOnClickListener(v -> showSettings());
        findViewById(R.id.source).setOnClickListener(v -> pickSource());
        apply.setOnClickListener(v -> applyNow());
        keep.setOnClickListener(v -> toggleKeep());
        status.setOnClickListener(v -> load());
        link.setOnClickListener(v -> {
            if (linkUrl.isEmpty()) return;
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(linkUrl)));
            } catch (Exception ignored) {
                // No browser installed.
            }
        });

        SharedPreferences p = WallpaperRepo.prefs(this);
        if (!p.getBoolean("hint_shown", false)) {
            Toast.makeText(this, R.string.hint_tap, Toast.LENGTH_LONG).show();
            p.edit().putBoolean("hint_shown", true).apply();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Also catches a day change that happened while the app was in the background.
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

        RadioGroup target = v.findViewById(R.id.target_group);
        int t = p.getInt("target", WallpaperRepo.TARGET_BOTH);
        target.check(t == WallpaperRepo.TARGET_HOME ? R.id.tgt_home : t == WallpaperRepo.TARGET_LOCK ? R.id.tgt_lock : R.id.tgt_both);
        target.setOnCheckedChangeListener((g, id) -> p.edit().putInt("target",
                id == R.id.tgt_home ? WallpaperRepo.TARGET_HOME
                        : id == R.id.tgt_lock ? WallpaperRepo.TARGET_LOCK : WallpaperRepo.TARGET_BOTH).apply());

        Switch daily = v.findViewById(R.id.daily);
        daily.setChecked(WallpaperRepo.autoChange(this));
        daily.setOnCheckedChangeListener((b, on) -> {
            p.edit().putBoolean("auto", on).commit();
            DailyJobService.schedule(this, on);
            DailyReceiver.scheduleMidnight(this);
        });

        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle(R.string.settings)
                .setView(v)
                .setPositiveButton(R.string.done, null)
                .show();
    }

    /** Lets the user swap today's picture for one from a source of their choice. */
    private void pickSource() {
        String[] labels = {getString(R.string.source_bing), getString(R.string.source_spotlight),
                getString(R.string.source_wikimedia)};
        int cur = WallpaperRepo.POOL.indexOf(WallpaperRepo.current(this).source);
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle(R.string.pick_source)
                .setSingleChoiceItems(labels, cur, (d, which) -> {
                    d.dismiss();
                    String src = WallpaperRepo.POOL.get(which);
                    busy(R.string.loading);
                    worker.execute(() -> {
                        boolean ok = true;
                        try {
                            WallpaperRepo.pickSource(this, src);
                        } catch (Exception e) {
                            Log.w("DailyWall", "pick " + src + " failed", e);
                            ok = false;
                        }
                        boolean success = ok;
                        runOnUiThread(() -> {
                            if (isDestroyed()) return;
                            progress.setVisibility(View.GONE);
                            browsing = WallpaperRepo.isPinned(this);
                            showCached();
                            if (!success) status.setText(R.string.error_source);
                        });
                    });
                })
                .show();
    }

    /** Shows what is cached right away, then makes sure today's picture is there. */
    private void load() {
        if (WallpaperRepo.isPinned(this) && !browsing) {
            showPinned();
            return;
        }
        browsing = browsing && WallpaperRepo.isPinned(this);
        showCached();
        if (!WallpaperRepo.isCurrent(this)) busy(R.string.loading);
        worker.execute(() -> {
            String error = null;
            try {
                WallpaperRepo.daily(this);
            } catch (Exception e) {
                Log.w("DailyWall", "load failed", e);
                error = getString(R.string.error_load);
            }
            // Get tomorrow's picture ready in the background.
            DailyJobService.runSoon(this);
            String err = error;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                progress.setVisibility(View.GONE);
                if (WallpaperRepo.isPinned(this) && !browsing) showPinned();
                else showCached();
                if (err != null) status.setText(err);
            });
        });
    }

    private void busy(int text) {
        progress.setVisibility(View.VISIBLE);
        status.setText(text);
    }

    private void showCached() {
        boolean current = WallpaperRepo.isCurrent(this);
        String date = WallpaperRepo.prefs(this).getString("cur_date", "");
        String s = WallpaperRepo.isApplied(this) ? getString(R.string.status_applied, date)
                : current ? getString(R.string.status_today, date) : "";
        showingPinned = false;
        render(current ? WallpaperRepo.current(this) : null, WallpaperRepo.imageFile(this), s);
        apply.setVisibility(View.VISIBLE);
        keep.setEnabled(current);
        keep.setAlpha(current ? 1f : 0.4f);
        keep.setImageResource(R.drawable.ic_heart);
        keep.setContentDescription(getString(R.string.keep));
    }

    private void showPinned() {
        String since = WallpaperRepo.prefs(this).getString("pin_since", "");
        showingPinned = true;
        render(WallpaperRepo.pinned(this), WallpaperRepo.pinnedFile(this), getString(R.string.status_pinned, since));
        apply.setVisibility(View.GONE);
        keep.setEnabled(true);
        keep.setAlpha(1f);
        keep.setImageResource(R.drawable.ic_heart_filled);
        keep.setContentDescription(getString(R.string.unkeep));
    }

    /** Fills the screen with a picture and its details, or with the intro if pic is null. */
    private void render(WallpaperRepo.Pic pic, File file, String statusText) {
        title.setText(pic != null ? pic.title : getString(R.string.app_name));
        explanation.setText(pic != null ? pic.explanation : getString(R.string.intro));
        setExpanded(false);

        String c = "";
        if (pic != null) {
            StringBuilder sb = new StringBuilder();
            if (pic.width > 0) sb.append(String.format(Locale.US, "%d×%d", pic.width, pic.height));
            for (String part : new String[]{sourceName(pic.source), pic.credit}) {
                if (part.isEmpty()) continue;
                if (sb.length() > 0) sb.append("  ·  ");
                sb.append(part);
            }
            c = sb.toString();
        }
        credit.setText(c);
        credit.setVisibility(c.isEmpty() ? View.GONE : View.VISIBLE);
        linkUrl = pic != null ? pic.link : "";
        link.setVisibility(linkUrl.isEmpty() ? View.GONE : View.VISIBLE);
        status.setText(statusText);

        if (pic == null || !file.exists()) return;
        int side = Math.max(getResources().getDisplayMetrics().widthPixels,
                getResources().getDisplayMetrics().heightPixels);
        worker.execute(() -> {
            Bitmap bmp = WallpaperRepo.decode(file, side);
            runOnUiThread(() -> {
                if (!isDestroyed() && bmp != null) image.setImageBitmap(bmp);
            });
        });
    }

    private String sourceName(String src) {
        if (WallpaperRepo.SRC_BING.equals(src)) return getString(R.string.name_bing);
        if (WallpaperRepo.SRC_SPOTLIGHT.equals(src)) return getString(R.string.name_spotlight);
        if (WallpaperRepo.SRC_WIKIMEDIA.equals(src)) return getString(R.string.name_wikimedia);
        return "";
    }

    /** Heart: keep the picture on screen as the wallpaper, or let the daily pictures back. */
    private void toggleKeep() {
        boolean release = showingPinned;
        busy(R.string.applying);
        worker.execute(() -> {
            boolean ok = true;
            try {
                if (release) WallpaperRepo.unpin(this);
                else WallpaperRepo.pin(this);
            } catch (Exception e) {
                Log.w("DailyWall", "keep failed", e);
                ok = false;
            }
            boolean success = ok;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                progress.setVisibility(View.GONE);
                browsing = false;
                Toast.makeText(getApplicationContext(),
                        !success ? R.string.error_apply : release ? R.string.released : R.string.kept,
                        Toast.LENGTH_LONG).show();
                load();
            });
        });
    }

    private void applyNow() {
        busy(R.string.applying);
        worker.execute(() -> {
            int msg;
            try {
                if (!WallpaperRepo.isCurrent(this)) WallpaperRepo.daily(this);
                WallpaperRepo.apply(this);
                msg = R.string.applied;
            } catch (Exception e) {
                Log.w("DailyWall", "apply failed", e);
                msg = R.string.error_apply;
            }
            int m = msg;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                progress.setVisibility(View.GONE);
                browsing = false;
                showCached();
                if (m != R.string.applied) status.setText(m);
                Toast.makeText(getApplicationContext(), m, Toast.LENGTH_SHORT).show();
            });
        });
    }
}
