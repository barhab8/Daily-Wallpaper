package com.dailywall.app;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.text.format.DateFormat;
import android.text.method.ScrollingMovementMethod;
import android.util.Log;
import android.util.TypedValue;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.animation.OvershootInterpolator;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    // Shared across activity instances so a screen recreation never interrupts a download.
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();

    private static final int ERR_NONE = 0, ERR_LOAD = 1, ERR_SOURCE = 2;

    private ImageView image, imageOld;
    private View scrimBottom, scrimFull, loadingView, topBar, panel, progressInline, row, status, keptBox, link;
    private TextView date, title, explanation, credit, less, keptTitle;
    private Button apply;
    private ImageButton keep;

    private boolean expanded, chromeHidden, busy;
    /** True while a picture is kept but the user is looking at a picture from another source. */
    private boolean browsing;
    /** True while the kept picture is on screen. */
    private boolean showingPinned;
    private int error = ERR_NONE;
    private String errorSource = "";
    private String linkUrl = "";
    /** Key of the picture on screen (or being decoded), to skip decoding it again. */
    private String shownKey = "";
    private Runnable applyAction = this::applyNow;
    private int topPad, bottomPad, panelStart, panelEnd, topEnd;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Window w = getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
        } else {
            w.getDecorView().setSystemUiVisibility(baseUiFlags());
        }
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            w.setAttributes(lp);
        }
        setContentView(R.layout.activity_main);

        image = findViewById(R.id.image);
        imageOld = findViewById(R.id.image_old);
        scrimBottom = findViewById(R.id.scrim_bottom);
        scrimFull = findViewById(R.id.scrim_full);
        loadingView = findViewById(R.id.loading_view);
        topBar = findViewById(R.id.top_bar);
        panel = findViewById(R.id.panel);
        progressInline = findViewById(R.id.progress_inline);
        date = findViewById(R.id.date);
        title = findViewById(R.id.title);
        explanation = findViewById(R.id.explanation);
        credit = findViewById(R.id.credit);
        less = findViewById(R.id.less);
        row = findViewById(R.id.row);
        apply = findViewById(R.id.apply);
        status = findViewById(R.id.status);
        keptBox = findViewById(R.id.kept_box);
        keptTitle = findViewById(R.id.kept_title);
        keep = findViewById(R.id.keep);
        link = findViewById(R.id.link);

        // Edge to edge: buttons below the status bar, the panel above the navigation bar. The
        // insets ignore whether the bars are showing, so nothing moves when they hide.
        topPad = topBar.getPaddingTop();
        topEnd = topBar.getPaddingEnd();
        bottomPad = panel.getPaddingBottom();
        panelStart = panel.getPaddingLeft();
        panelEnd = panel.getPaddingRight();
        findViewById(R.id.root).setOnApplyWindowInsetsListener((v, insets) -> {
            int l, t, r, b;
            if (Build.VERSION.SDK_INT >= 30) {
                Insets i = insets.getInsetsIgnoringVisibility(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                l = i.left; t = i.top; r = i.right; b = i.bottom;
            } else {
                l = insets.getStableInsetLeft(); t = insets.getStableInsetTop();
                r = insets.getStableInsetRight(); b = insets.getStableInsetBottom();
                if (Build.VERSION.SDK_INT >= 28) {
                    DisplayCutout cut = insets.getDisplayCutout();
                    if (cut != null) {
                        l = Math.max(l, cut.getSafeInsetLeft());
                        r = Math.max(r, cut.getSafeInsetRight());
                    }
                }
            }
            topBar.setPadding(topBar.getPaddingLeft(), topPad + t, topEnd + r, topBar.getPaddingBottom());
            panel.setPadding(panelStart + l, panel.getPaddingTop(), panelEnd + r, bottomPad + b);
            return insets;
        });

        DailyJobService.schedule(this, WallpaperRepo.autoChange(this));
        DailyReceiver.scheduleMidnight(this);

        // Tap the picture to see it clean, tap again to bring everything back.
        image.setOnClickListener(v -> setChromeHidden(!chromeHidden));
        // Tap the story to read all of it.
        explanation.setOnClickListener(v -> {
            if (error == ERR_NONE) setExpanded(!expanded);
        });
        less.setOnClickListener(v -> setExpanded(false));
        scrimFull.setOnClickListener(v -> setExpanded(false));

        findViewById(R.id.settings).setOnClickListener(v -> showSettings());
        findViewById(R.id.source).setOnClickListener(v -> pickSource());
        apply.setOnClickListener(v -> applyAction.run());
        keep.setOnClickListener(v -> toggleKeep());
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

    @Override
    public void onBackPressed() {
        if (expanded) setExpanded(false);
        else if (chromeHidden) setChromeHidden(false);
        else super.onBackPressed();
    }

    // ---------------------------------------------------------------------------------------
    // Loading

    /** Shows what is cached right away, then makes sure today's picture is there. */
    private void load() {
        error = ERR_NONE;
        if (WallpaperRepo.isPinned(this) && !browsing) {
            showPinned();
            return;
        }
        browsing = browsing && WallpaperRepo.isPinned(this);
        busy = !WallpaperRepo.isCurrent(this);
        showCached();
        worker.execute(() -> {
            boolean failed = false;
            try {
                WallpaperRepo.daily(this);
            } catch (Exception e) {
                Log.w("DailyWall", "load failed", e);
                failed = true;
            }
            // Get tomorrow's picture ready in the background.
            DailyJobService.runSoon(this);
            boolean f = failed;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                busy = false;
                if (WallpaperRepo.isPinned(this) && !browsing) {
                    showPinned();
                    return;
                }
                if (f && !WallpaperRepo.isCurrent(this)) error = ERR_LOAD;
                else if (f) Toast.makeText(getApplicationContext(), R.string.error_apply, Toast.LENGTH_LONG).show();
                showCached();
            });
        });
    }

    private void showCached() {
        showingPinned = false;
        File f = WallpaperRepo.imageFile(this);
        WallpaperRepo.Pic pic = f.exists() ? WallpaperRepo.current(this) : null;
        render(pic, f, WallpaperRepo.prefs(this).getString("cur_date", ""));
    }

    private void showPinned() {
        showingPinned = true;
        SharedPreferences p = WallpaperRepo.prefs(this);
        String since = p.getString("pin_since", "");
        render(WallpaperRepo.pinned(this), WallpaperRepo.pinnedFile(this), p.getString("pin_date", since));
    }

    // ---------------------------------------------------------------------------------------
    // Screen

    /** Fills the screen with a picture and its details, or with the first-launch view if there is none. */
    private void render(WallpaperRepo.Pic pic, File file, String picDate) {
        boolean nothing = pic == null || !file.exists();
        boolean firstLaunch = nothing && error == ERR_NONE;
        loadingView.setVisibility(firstLaunch ? View.VISIBLE : View.GONE);
        topBar.setVisibility(firstLaunch || chromeHidden ? View.INVISIBLE : View.VISIBLE);
        panel.setVisibility(firstLaunch || chromeHidden ? View.INVISIBLE : View.VISIBLE);
        if (firstLaunch) return;

        progressInline.setVisibility(busy ? View.VISIBLE : View.GONE);

        if (error == ERR_LOAD) {
            // Dark screen with a short message and a retry button.
            image.setVisibility(View.INVISIBLE);
            showMessage(getString(R.string.error_load_title), getString(R.string.error_load_text),
                    R.string.try_again, R.drawable.ic_retry, this::load);
            return;
        }
        image.setVisibility(View.VISIBLE);
        if (!nothing) showImage(pic, file);
        if (error == ERR_SOURCE) {
            // The photo on screen stays; offer another source.
            showMessage(getString(R.string.error_source_title, errorSource), getString(R.string.error_source_text),
                    R.string.choose_source, 0, this::pickSource);
            return;
        }
        if (nothing) return;

        date.setVisibility(View.VISIBLE);
        String src = sourceName(pic.source);
        String when = friendlyDate(picDate, true);
        date.setText(src.isEmpty() ? when : getString(R.string.date_source, when, src));
        title.setText(pic.title);
        explanation.setText(pic.explanation);
        explanation.setVisibility(pic.explanation.isEmpty() ? View.GONE : View.VISIBLE);
        credit.setText(pic.credit);
        credit.setVisibility(pic.credit.isEmpty() ? View.GONE : View.VISIBLE);
        linkUrl = pic.link;
        link.setVisibility(linkUrl.isEmpty() ? View.GONE : View.VISIBLE);
        keep.setVisibility(View.VISIBLE);

        boolean canKeep = showingPinned || (!busy && WallpaperRepo.isCurrent(this));
        keep.setEnabled(canKeep);
        keep.setAlpha(canKeep ? 1f : 0.4f);
        setHeart(showingPinned);

        View shown;
        if (busy) {
            shown = null;
        } else if (showingPinned) {
            keptTitle.setText(getString(R.string.kept_since,
                    friendlyDate(WallpaperRepo.prefs(this).getString("pin_since", ""), false)));
            shown = keptBox;
        } else if (WallpaperRepo.isApplied(this)) {
            shown = status;
        } else {
            setApply(R.string.apply, 0, this::applyNow);
            shown = apply;
        }
        showInRow(shown);
    }

    /** An error or a prompt in place of the picture's details. */
    private void showMessage(String head, String text, int button, int icon, Runnable action) {
        if (expanded) setExpanded(false);
        date.setVisibility(View.GONE);
        title.setText(head);
        explanation.setText(text);
        explanation.setVisibility(View.VISIBLE);
        credit.setVisibility(View.GONE);
        keep.setVisibility(View.GONE);
        link.setVisibility(View.GONE);
        linkUrl = "";
        setApply(button, icon, action);
        showInRow(busy ? null : apply);
    }

    private void setApply(int text, int icon, Runnable action) {
        apply.setText(text);
        apply.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0);
        applyAction = action;
    }

    /** Shows one of the row's start items (or none), fading between them. */
    private void showInRow(View shown) {
        for (View v : new View[]{apply, status, keptBox}) {
            v.animate().cancel();
            if (v == shown) {
                if (v.getVisibility() != View.VISIBLE) {
                    v.setAlpha(0f);
                    v.setVisibility(View.VISIBLE);
                }
                v.animate().alpha(1f).setDuration(150).start();
            } else if (v.getVisibility() == View.VISIBLE) {
                v.animate().alpha(0f).setDuration(150).withEndAction(() -> v.setVisibility(View.GONE)).start();
            } else {
                v.setVisibility(View.GONE);
            }
        }
    }

    private void setHeart(boolean kept) {
        keep.setBackgroundResource(kept ? R.drawable.bg_circle_kept : R.drawable.bg_circle);
        keep.setImageResource(kept ? R.drawable.ic_heart_filled : R.drawable.ic_heart);
        keep.setContentDescription(getString(kept ? R.string.unkeep : R.string.keep));
    }

    /** Decodes the picture off the main thread; a new picture crossfades over the old one. */
    private void showImage(WallpaperRepo.Pic pic, File file) {
        String key = file.getName() + "/" + pic.key;
        if (key.equals(shownKey)) return;
        shownKey = key;
        if (expanded) setExpanded(false);
        int side = Math.max(getResources().getDisplayMetrics().widthPixels,
                getResources().getDisplayMetrics().heightPixels);
        worker.execute(() -> {
            Bitmap bmp = WallpaperRepo.decode(file, side);
            runOnUiThread(() -> {
                if (isDestroyed() || bmp == null || !key.equals(shownKey)) return;
                android.graphics.drawable.Drawable old = image.getDrawable();
                image.setImageBitmap(bmp);
                if (old != null) {
                    imageOld.animate().cancel();
                    imageOld.setImageDrawable(old);
                    imageOld.setAlpha(1f);
                    imageOld.setVisibility(View.VISIBLE);
                    imageOld.animate().alpha(0f).setDuration(300).withEndAction(() -> {
                        imageOld.setVisibility(View.GONE);
                        imageOld.setImageDrawable(null);
                    }).start();
                }
            });
        });
    }

    private void setExpanded(boolean on) {
        if (expanded == on) return;
        expanded = on;
        scrimFull.animate().cancel();
        if (on) {
            explanation.setEllipsize(null);
            explanation.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            explanation.setLineSpacing(0f, 1.3f);
            explanation.setMaxLines(12);
            explanation.setMovementMethod(new ScrollingMovementMethod());
            scrimFull.setVisibility(View.VISIBLE);
            scrimFull.animate().alpha(1f).setDuration(200).start();
        } else {
            explanation.setMovementMethod(null);
            explanation.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            explanation.setLineSpacing(0f, 1.2f);
            explanation.setMaxLines(2);
            explanation.setEllipsize(TextUtils.TruncateAt.END);
            explanation.scrollTo(0, 0);
            scrimFull.animate().alpha(0f).setDuration(200)
                    .withEndAction(() -> scrimFull.setVisibility(View.GONE)).start();
        }
        row.setVisibility(on ? View.GONE : View.VISIBLE);
        less.setVisibility(on ? View.VISIBLE : View.GONE);
    }

    /** Hides the buttons, the text and the system bars to show the picture alone. */
    private void setChromeHidden(boolean hide) {
        if (loadingView.getVisibility() == View.VISIBLE) return;
        chromeHidden = hide;
        float lift = 8 * getResources().getDisplayMetrics().density;
        for (View v : new View[]{topBar, panel, scrimBottom}) {
            v.animate().cancel();
            if (hide) {
                v.animate().alpha(0f).translationY(v == panel ? lift : 0f).setDuration(200)
                        .withEndAction(() -> v.setVisibility(View.INVISIBLE)).start();
            } else {
                v.setVisibility(View.VISIBLE);
                v.animate().alpha(1f).translationY(0f).setDuration(200).start();
            }
        }
        Window w = getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = w.getInsetsController();
            if (c == null) return;
            if (hide) {
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                c.hide(WindowInsets.Type.systemBars());
            } else {
                c.show(WindowInsets.Type.systemBars());
            }
        } else {
            w.getDecorView().setSystemUiVisibility(baseUiFlags() | (hide ? View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY : 0));
        }
    }

    @SuppressWarnings("deprecation")
    private static int baseUiFlags() {
        return View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
    }

    /** "Today", "Yesterday" or a short local date such as "Sat, Dec 5". */
    private String friendlyDate(String ymd, boolean relative) {
        if (ymd == null || ymd.isEmpty()) return "";
        try {
            SimpleDateFormat in = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
            Date d = in.parse(ymd);
            if (d == null) return ymd;
            if (relative) {
                if (ymd.equals(WallpaperRepo.today())) return getString(R.string.today);
                Calendar cal = Calendar.getInstance();
                cal.add(Calendar.DAY_OF_YEAR, -1);
                if (ymd.equals(in.format(cal.getTime()))) return getString(R.string.yesterday);
            }
            Locale loc = Locale.getDefault();
            return new SimpleDateFormat(DateFormat.getBestDateTimePattern(loc, "EEEMMMd"), loc).format(d);
        } catch (Exception e) {
            return ymd;
        }
    }

    private String sourceName(String src) {
        if (WallpaperRepo.SRC_BING.equals(src)) return getString(R.string.name_bing);
        if (WallpaperRepo.SRC_SPOTLIGHT.equals(src)) return getString(R.string.name_spotlight);
        if (WallpaperRepo.SRC_WIKIMEDIA.equals(src)) return getString(R.string.name_wikimedia);
        return "";
    }

    // ---------------------------------------------------------------------------------------
    // Bottom sheets

    private Dialog sheet(int layout) {
        Dialog d = new Dialog(this, R.style.Sheet);
        d.setContentView(layout);
        Window w = d.getWindow();
        if (w != null) {
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.BOTTOM);
        }
        return d;
    }

    private View addOption(LinearLayout options, String text, String sub, boolean selected) {
        View v = getLayoutInflater().inflate(R.layout.sheet_option, options, false);
        ((TextView) v.findViewById(R.id.opt_title)).setText(text);
        TextView s = v.findViewById(R.id.opt_sub);
        if (sub != null) {
            s.setText(sub);
            s.setVisibility(View.VISIBLE);
        }
        markOption(v, selected);
        options.addView(v);
        return v;
    }

    private static void markOption(View v, boolean selected) {
        v.setSelected(selected);
        v.findViewById(R.id.opt_check).setVisibility(selected ? View.VISIBLE : View.INVISIBLE);
    }

    /** Lets the user swap today's picture for one from a source of their choice. */
    private void pickSource() {
        Dialog d = sheet(R.layout.sheet_source);
        LinearLayout options = d.findViewById(R.id.options);
        String cur = (showingPinned ? WallpaperRepo.pinned(this) : WallpaperRepo.current(this)).source;
        int[][] labels = {{R.string.name_bing, R.string.sub_bing},
                {R.string.name_spotlight, R.string.sub_spotlight},
                {R.string.name_wikimedia, R.string.sub_wikimedia}};
        for (int i = 0; i < WallpaperRepo.POOL.size(); i++) {
            String src = WallpaperRepo.POOL.get(i);
            addOption(options, getString(labels[i][0]), getString(labels[i][1]), src.equals(cur))
                    .setOnClickListener(v -> {
                        d.dismiss();
                        loadSource(src);
                    });
        }
        d.show();
    }

    private void loadSource(String src) {
        error = ERR_NONE;
        busy = true;
        if (showingPinned) {
            // Keep the kept picture on screen while the other one loads.
            showPinned();
        } else {
            showCached();
        }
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
                busy = false;
                if (success) {
                    browsing = WallpaperRepo.isPinned(this);
                    showCached();
                } else {
                    error = ERR_SOURCE;
                    errorSource = sourceName(src);
                    if (showingPinned) showPinned();
                    else showCached();
                }
            });
        });
    }

    private void showSettings() {
        SharedPreferences p = WallpaperRepo.prefs(this);
        Dialog d = sheet(R.layout.sheet_settings);
        LinearLayout options = d.findViewById(R.id.options);
        int[] targets = {WallpaperRepo.TARGET_BOTH, WallpaperRepo.TARGET_HOME, WallpaperRepo.TARGET_LOCK};
        int[] labels = {R.string.target_both, R.string.target_home, R.string.target_lock};
        int cur = p.getInt("target", WallpaperRepo.TARGET_BOTH);
        View[] rows = new View[targets.length];
        for (int i = 0; i < targets.length; i++) {
            int t = targets[i];
            rows[i] = addOption(options, getString(labels[i]), null, t == cur);
            rows[i].setOnClickListener(v -> {
                p.edit().putInt("target", t).apply();
                for (View r : rows) markOption(r, r == v);
            });
        }

        Switch daily = d.findViewById(R.id.daily);
        daily.setChecked(WallpaperRepo.autoChange(this));
        daily.setOnCheckedChangeListener((b, on) -> {
            p.edit().putBoolean("auto", on).commit();
            DailyJobService.schedule(this, on);
            DailyReceiver.scheduleMidnight(this);
        });
        d.findViewById(R.id.daily_row).setOnClickListener(v -> daily.toggle());
        d.findViewById(R.id.done).setOnClickListener(v -> d.dismiss());
        d.show();
    }

    // ---------------------------------------------------------------------------------------
    // Actions

    /** Heart: keep the picture on screen as the wallpaper, or let the daily pictures back. */
    private void toggleKeep() {
        boolean release = showingPinned;
        // Answer the tap at once; the work follows.
        setHeart(!release);
        keep.animate().cancel();
        if (release) {
            keep.setScaleX(0.9f);
            keep.setScaleY(0.9f);
            keep.animate().scaleX(1f).scaleY(1f).setDuration(150).start();
        } else {
            keep.animate().scaleX(1.2f).scaleY(1.2f).setDuration(100).withEndAction(() ->
                    keep.animate().scaleX(1f).scaleY(1f).setDuration(150)
                            .setInterpolator(new OvershootInterpolator()).start()).start();
        }
        keep.setEnabled(false);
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
                browsing = false;
                if (!success) Toast.makeText(getApplicationContext(), R.string.error_apply, Toast.LENGTH_LONG).show();
                load();
            });
        });
    }

    private void applyNow() {
        busy = true;
        showInRow(null);
        progressInline.setVisibility(View.VISIBLE);
        worker.execute(() -> {
            boolean ok = true;
            try {
                if (!WallpaperRepo.isCurrent(this)) WallpaperRepo.daily(this);
                WallpaperRepo.apply(this);
            } catch (Exception e) {
                Log.w("DailyWall", "apply failed", e);
                ok = false;
            }
            boolean success = ok;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                busy = false;
                browsing = false;
                if (!success) Toast.makeText(getApplicationContext(), R.string.error_apply, Toast.LENGTH_LONG).show();
                showCached();
            });
        });
    }
}
