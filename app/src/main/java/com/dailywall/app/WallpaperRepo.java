package com.dailywall.app;

import android.app.WallpaperManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Rect;
import android.util.DisplayMetrics;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;

/**
 * Picks the picture of the day from a pool of sources (a different source every day), caches it,
 * keeps tomorrow's picture ready so the midnight change needs no network, and applies wallpapers.
 * All methods block.
 */
final class WallpaperRepo {

    static final String SRC_BING = "bing";            // Bing image of the day: landscapes and wildlife
    static final String SRC_SPOTLIGHT = "spotlight";  // Windows Spotlight: curated photos
    static final String SRC_WIKIMEDIA = "wikimedia";  // Wikimedia Commons picture of the day, filtered

    /** The sources take turns in this order, one per day. */
    static final List<String> POOL = Arrays.asList(SRC_BING, SRC_SPOTLIGHT, SRC_WIKIMEDIA);

    static final int TARGET_BOTH = 0, TARGET_HOME = 1, TARGET_LOCK = 2;

    /** Largest enlargement of the visible crop we accept; above this pictures look soft. */
    static final float MAX_UPSCALE = 1.75f;

    /** How many recent pictures are remembered so none is shown twice. */
    private static final int HISTORY = 60;

    private static final String UA = "DailyWall/1.4 (Android wallpaper app)";
    private static final String BROWSER_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64)";
    private static final String TAG = "DailyWall";

    /** Guards today's and the kept picture files and their stored details. */
    private static final Object LOCK = new Object();
    /** One download of tomorrow's picture at a time (the app and the job may both ask). */
    private static final Object NEXT_LOCK = new Object();

    private WallpaperRepo() {}

    /** A picture and where it came from. Stored in prefs under a prefix: cur_, next_ or pin_. */
    static final class Pic {
        String source = "", key = "", title = "", explanation = "", credit = "", link = "";
        int width, height;
        float upscale;

        boolean fits() {
            return upscale > 0f && upscale <= MAX_UPSCALE;
        }
    }

    /** Screen size in pixels, as the wallpaper will be shown. */
    private static final class Screen {
        final int w, h;

        Screen(Context c) {
            DisplayMetrics dm = c.getResources().getDisplayMetrics();
            w = dm.widthPixels;
            h = dm.heightPixels;
        }

        boolean portrait() {
            return w < h;
        }
    }

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("dailywall", Context.MODE_PRIVATE);
    }

    static File imageFile(Context c) {
        return new File(c.getFilesDir(), "today.jpg");
    }

    static File pinnedFile(Context c) {
        return new File(c.getFilesDir(), "pinned.jpg");
    }

    private static File nextFile(Context c) {
        return new File(c.getFilesDir(), "next.jpg");
    }

    static String today() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }

    static Pic current(Context c) {
        return load(prefs(c), "cur_");
    }

    static Pic pinned(Context c) {
        return load(prefs(c), "pin_");
    }

    static boolean isPinned(Context c) {
        return prefs(c).getBoolean("pinned", false) && pinnedFile(c).exists();
    }

    static boolean autoChange(Context c) {
        return prefs(c).getBoolean("auto", true);
    }

    /** True if the cached picture is today's picture and fits the screen. */
    static boolean isCurrent(Context c) {
        return today().equals(prefs(c).getString("cur_date", null)) && current(c).fits()
                && imageFile(c).exists();
    }

    /** True if the picture currently shown was already set as wallpaper today. */
    static boolean isApplied(Context c) {
        SharedPreferences p = prefs(c);
        return isCurrent(c) && today().equals(p.getString("applied", null))
                && p.getString("cur_key", "").equals(p.getString("applied_key", null));
    }

    // ---------------------------------------------------------------------------------------
    // Daily change

    /**
     * Makes sure today has its own picture (from a different source than yesterday) and, if daily
     * changes are on and nothing was set today, sets it as wallpaper. Does nothing while a picture
     * is kept.
     */
    static void daily(Context c) throws IOException {
        synchronized (LOCK) {
            if (isPinned(c)) {
                Log.i(TAG, "pinned: keeping wallpaper");
                return;
            }
            if (!isCurrent(c) && !promoteNext(c)) newDay(c);
            if (autoChange(c) && !today().equals(prefs(c).getString("applied", null))) apply(c);
        }
    }

    /**
     * Midnight alarm: switch to the picture prepared earlier, without network. Returns false if
     * none was ready, so the caller can wait for a connection instead.
     */
    static boolean midnight(Context c) {
        synchronized (LOCK) {
            if (isPinned(c)) {
                Log.i(TAG, "pinned: keeping wallpaper");
                return true;
            }
            if (!autoChange(c)) return true;
            try {
                if (!isCurrent(c) && !promoteNext(c)) {
                    Log.i(TAG, "midnight: no picture ready, waiting for network");
                    return false;
                }
                if (!today().equals(prefs(c).getString("applied", null))) apply(c);
                return true;
            } catch (IOException e) {
                Log.w(TAG, "midnight change failed", e);
                return false;
            }
        }
    }

    /** Uses the prepared picture as today's, if it is from a different source and not seen yet. */
    private static boolean promoteNext(Context c) {
        SharedPreferences p = prefs(c);
        Pic next = load(p, "next_");
        String last = p.getString("cur_source", "");
        if (!nextFile(c).exists() || next.source.isEmpty() || next.source.equals(last)
                || history(p).contains(next.key) || !next.fits()) {
            return false;
        }
        if (!nextFile(c).renameTo(imageFile(c))) return false;
        makeCurrent(c, next);
        Log.i(TAG, "midnight: promoted " + next.source);
        return true;
    }

    /** Downloads a new picture for today, trying the sources in turn after yesterday's. */
    private static void newDay(Context c) throws IOException {
        String last = prefs(c).getString("cur_source", "");
        IOException error = null;
        for (String src : rotation(last, true)) {
            try {
                fetchInto(c, src);
                return;
            } catch (IOException | JSONException e) {
                Log.w(TAG, "day change: " + src + " failed", e);
                error = e instanceof IOException ? (IOException) e : new IOException(e);
            }
        }
        throw error != null ? error : new IOException("No source available");
    }

    /** Shows a new picture from the chosen source right away (does not set it as wallpaper). */
    static void pickSource(Context c, String src) throws IOException, JSONException {
        synchronized (LOCK) {
            fetchInto(c, src);
        }
    }

    /**
     * Downloads tomorrow's picture ahead of time from the next source in turn, so the change at
     * midnight is instant and works offline. Does nothing if it is already prepared.
     */
    static void prepareNext(Context c) {
        synchronized (NEXT_LOCK) {
            SharedPreferences p = prefs(c);
            if (isPinned(c) || !autoChange(c)) return;
            String cur = p.getString("cur_source", "");
            Pic ready = load(p, "next_");
            if (nextFile(c).exists() && !ready.source.isEmpty() && !ready.source.equals(cur)
                    && !history(p).contains(ready.key)) {
                Log.i(TAG, "next ready (cached): " + ready.source + " " + ready.key);
                return;
            }
            Screen screen = new Screen(c);
            File tmp = new File(c.getFilesDir(), "next.tmp");
            for (String src : rotation(cur, false)) {
                try {
                    Pic pic = fetch(src, tmp, screen, history(p));
                    synchronized (LOCK) {
                        if (src.equals(p.getString("cur_source", "")) || history(p).contains(pic.key)) continue;
                        if (!tmp.renameTo(nextFile(c))) continue;
                        SharedPreferences.Editor e = p.edit();
                        save(e, "next_", pic);
                        e.commit();
                    }
                    Log.i(TAG, "next ready: " + src + " " + pic.key);
                    return;
                } catch (IOException | JSONException e) {
                    Log.w(TAG, "preparing next from " + src + " failed", e);
                }
            }
        }
    }

    /** The pool in daily order, starting after the given source. The given source goes last, or is left out. */
    private static List<String> rotation(String after, boolean includeAfter) {
        int start = POOL.indexOf(after) + 1;
        List<String> out = new ArrayList<>();
        for (int i = 0; i < POOL.size(); i++) {
            String s = POOL.get((start + i) % POOL.size());
            if (!s.equals(after)) out.add(s);
        }
        if (includeAfter && POOL.contains(after)) out.add(after);
        return out;
    }

    /** Downloads a new picture from src and makes it today's picture. */
    private static void fetchInto(Context c, String src) throws IOException, JSONException {
        File tmp = new File(c.getFilesDir(), "download.tmp");
        Pic pic = fetch(src, tmp, new Screen(c), history(prefs(c)));
        if (!tmp.renameTo(imageFile(c))) throw new IOException("Could not save picture");
        makeCurrent(c, pic);
    }

    private static void makeCurrent(Context c, Pic pic) {
        SharedPreferences p = prefs(c);
        Set<String> h = history(p);
        h.add(pic.key);
        List<String> keep = new ArrayList<>(h);
        if (keep.size() > HISTORY) keep = keep.subList(keep.size() - HISTORY, keep.size());
        SharedPreferences.Editor e = p.edit();
        save(e, "cur_", pic);
        e.putString("cur_date", today()).putString("history", String.join("\n", keep)).commit();
        Log.i(TAG, String.format(Locale.US, "current: %s %s %dx%d upscale %.2f",
                pic.source, pic.key, pic.width, pic.height, pic.upscale));
    }

    private static Set<String> history(SharedPreferences p) {
        Set<String> s = new LinkedHashSet<>();
        for (String k : p.getString("history", "").split("\n")) {
            if (!k.isEmpty()) s.add(k);
        }
        return s;
    }

    private static void save(SharedPreferences.Editor e, String prefix, Pic pic) {
        e.putString(prefix + "source", pic.source)
                .putString(prefix + "key", pic.key)
                .putString(prefix + "title", pic.title)
                .putString(prefix + "explanation", pic.explanation)
                .putString(prefix + "credit", pic.credit)
                .putString(prefix + "link", pic.link)
                .putInt(prefix + "width", pic.width)
                .putInt(prefix + "height", pic.height)
                .putFloat(prefix + "upscale", pic.upscale);
    }

    private static Pic load(SharedPreferences p, String prefix) {
        Pic pic = new Pic();
        pic.source = p.getString(prefix + "source", "");
        pic.key = p.getString(prefix + "key", "");
        pic.title = p.getString(prefix + "title", "");
        pic.explanation = p.getString(prefix + "explanation", "");
        pic.credit = p.getString(prefix + "credit", "");
        pic.link = p.getString(prefix + "link", "");
        pic.width = p.getInt(prefix + "width", 0);
        pic.height = p.getInt(prefix + "height", 0);
        pic.upscale = p.getFloat(prefix + "upscale", 0f);
        return pic;
    }

    // ---------------------------------------------------------------------------------------
    // Keep a picture

    /** Keeps the picture on screen as the wallpaper until unpin() is called. */
    static void pin(Context c) throws IOException {
        synchronized (LOCK) {
            boolean alreadySet = isApplied(c);
            Files.copy(imageFile(c).toPath(), pinnedFile(c).toPath(), StandardCopyOption.REPLACE_EXISTING);
            SharedPreferences.Editor e = prefs(c).edit();
            save(e, "pin_", current(c));
            e.putBoolean("pinned", true).putString("pin_since", today())
                    .putString("pin_date", prefs(c).getString("cur_date", today())).commit();
            if (!alreadySet) setWallpaper(c, pinnedFile(c), current(c).key);
            Log.i(TAG, "pinned " + current(c).key);
        }
    }

    /** Lets the daily pictures take over again. */
    static void unpin(Context c) {
        synchronized (LOCK) {
            prefs(c).edit().putBoolean("pinned", false).commit();
            //noinspection ResultOfMethodCallIgnored
            pinnedFile(c).delete();
            Log.i(TAG, "unpinned");
        }
    }

    // ---------------------------------------------------------------------------------------
    // Sources. Each skips pictures already shown (keys in `seen`).

    private static Pic fetch(String src, File dest, Screen screen, Set<String> seen)
            throws IOException, JSONException {
        Pic pic;
        if (SRC_WIKIMEDIA.equals(src)) pic = fetchWikimedia(dest, screen, seen);
        else if (SRC_SPOTLIGHT.equals(src)) pic = fetchSpotlight(dest, screen, seen);
        else pic = fetchBing(dest, screen, seen);
        pic.source = src;
        return pic;
    }

    /** Bing image of the day: editor-framed portrait version on phones. Walks back up to 7 days. */
    private static Pic fetchBing(File dest, Screen screen, Set<String> seen) throws IOException, JSONException {
        JSONArray images = new JSONObject(get("https://www.bing.com/HPImageArchive.aspx?format=js&idx=0&n=8&mkt=en-US", UA))
                .getJSONArray("images");
        String[] suffixes = screen.portrait()
                ? new String[]{"_1080x1920.jpg", "_UHD.jpg"}
                : new String[]{"_UHD.jpg", "_1920x1080.jpg"};
        for (int i = 0; i < images.length(); i++) {
            JSONObject img = images.getJSONObject(i);
            Pic pic = new Pic();
            pic.key = "bing:" + img.getString("urlbase");
            if (seen.contains(pic.key)) continue;
            // "copyright" looks like: "Lake Louise, Banff National Park, Canada (© Photographer/Agency)"
            String copyright = img.optString("copyright");
            int cut = copyright.lastIndexOf(" (©");
            pic.explanation = cut > 0 ? copyright.substring(0, cut) : copyright;
            pic.credit = cut > 0 ? copyright.substring(cut + 2, copyright.length() - 1) : "";
            pic.title = img.optString("title");
            if (pic.title.isEmpty()) pic.title = pic.explanation;
            pic.link = img.optString("copyrightlink");
            if (!pic.link.startsWith("http")) pic.link = "";
            String base = "https://www.bing.com" + img.getString("urlbase");
            for (String suffix : suffixes) {
                if (downloadIfFits(base + suffix, dest, pic, screen, UA)) return pic;
            }
        }
        throw new IOException("No new Bing picture fits this screen");
    }

    /** Windows Spotlight: portrait or landscape asset matching the screen. */
    private static Pic fetchSpotlight(File dest, Screen screen, Set<String> seen) throws IOException, JSONException {
        Locale loc = Locale.getDefault();
        String country = loc.getCountry().isEmpty() ? "US" : loc.getCountry();
        String locale = loc.getLanguage() + "-" + country;
        String url = "https://fd.api.iris.microsoft.com/v4/api/selection?placement=88000820&bcnt=4"
                + "&country=" + country + "&locale=" + locale + "&fmt=json";
        JSONArray items = spotlightItems(url);
        if (items == null || items.length() == 0) {
            // Fall back to the US feed if this country has nothing.
            items = spotlightItems("https://fd.api.iris.microsoft.com/v4/api/selection?placement=88000820&bcnt=4&country=US&locale=en-US&fmt=json");
        }
        if (items == null) throw new IOException("Windows Spotlight returned no pictures");

        for (int i = 0; i < items.length(); i++) {
            JSONObject entry = items.optJSONObject(i);
            if (entry == null) continue;
            JSONObject ad;
            try {
                ad = new JSONObject(entry.optString("item")).optJSONObject("ad");
            } catch (JSONException e) {
                continue;
            }
            if (ad == null) continue;

            List<String> urls = new ArrayList<>();
            String portrait = asset(ad, "portraitImage"), landscape = asset(ad, "landscapeImage");
            if (screen.portrait()) {
                if (portrait != null) urls.add(portrait);
                if (landscape != null) urls.add(landscape);
            } else {
                if (landscape != null) urls.add(landscape);
                if (portrait != null) urls.add(portrait);
            }
            if (urls.isEmpty()) continue;

            Pic pic = new Pic();
            pic.key = "spotlight:" + (landscape != null ? landscape : portrait);
            if (seen.contains(pic.key)) continue;
            String[] hover = ad.optString("iconHoverText").split("[\\r\\n]+");
            pic.title = ad.optString("title").trim();
            if (pic.title.isEmpty() && hover.length > 0) pic.title = hover[0].trim();
            pic.explanation = ad.optString("description").trim();
            if (pic.explanation.isEmpty() && hover.length > 1) {
                StringBuilder sb = new StringBuilder();
                for (int k = 1; k < hover.length; k++) sb.append(hover[k].trim()).append(' ');
                pic.explanation = sb.toString().trim();
            }
            if (pic.explanation.isEmpty() && hover.length > 0) pic.explanation = hover[0].trim();
            pic.credit = ad.optString("copyright").trim();
            pic.link = ad.optString("ctaUri");
            if (!pic.link.startsWith("http")) pic.link = "";

            for (String u : urls) {
                if (downloadIfFits(u, dest, pic, screen, BROWSER_UA)) return pic;
            }
        }
        throw new IOException("No new Windows Spotlight picture fits this screen");
    }

    private static JSONArray spotlightItems(String url) {
        try {
            JSONObject batch = new JSONObject(get(url, BROWSER_UA)).optJSONObject("batchrsp");
            return batch != null ? batch.optJSONArray("items") : null;
        } catch (IOException | JSONException e) {
            Log.w(TAG, "spotlight request failed: " + url, e);
            return null;
        }
    }

    private static String asset(JSONObject ad, String key) {
        JSONObject o = ad.optJSONObject(key);
        String u = o != null ? o.optString("asset") : "";
        return u.startsWith("https://") ? u : null;
    }

    /** Wikimedia Commons picture of the day, photos only, near-screen shapes. Walks back 10 days. */
    private static Pic fetchWikimedia(File dest, Screen screen, Set<String> seen) throws IOException, JSONException {
        Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        for (int back = 0; back < 10; back++) {
            String path = String.format(Locale.US, "%04d/%02d/%02d",
                    cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH));
            cal.add(Calendar.DAY_OF_MONTH, -1);
            JSONObject im;
            try {
                im = new JSONObject(get("https://en.wikipedia.org/api/rest_v1/feed/featured/" + path, UA))
                        .optJSONObject("image");
            } catch (IOException e) {
                Log.w(TAG, "feed " + path + " failed", e);
                continue;
            }
            if (im == null) {
                Log.i(TAG, "wikimedia " + path + ": no image in feed");
                continue;
            }

            String fileTitle = im.optString("title");
            Pic pic = new Pic();
            pic.key = "wikimedia:" + fileTitle;
            if (seen.contains(pic.key)) continue;

            JSONObject orig = im.optJSONObject("image");
            JSONObject thumb = im.optJSONObject("thumbnail");
            if (orig == null) {
                Log.i(TAG, "wikimedia " + path + ": no original");
                continue;
            }
            int w = orig.optInt("width"), h = orig.optInt("height");
            String src = orig.optString("source");
            // Wikimedia appends tracking parameters (?utm_source=...); judge the file name without them.
            int q = src.indexOf('?');
            String lower = (q >= 0 ? src.substring(0, q) : src).toLowerCase(Locale.US);

            // Photos only: JPEG files. SVG/PNG/TIFF are usually maps, diagrams or scans.
            if (!(lower.endsWith(".jpg") || lower.endsWith(".jpeg"))) {
                Log.i(TAG, "wikimedia " + path + ": skip, not a JPEG photo: " + src);
                continue;
            }
            // No panoramas or thin strips.
            float aspect = h > 0 ? (float) w / h : 0f;
            if (aspect < 0.5f || aspect > 1.8f) {
                Log.i(TAG, "wikimedia " + path + ": skip, shape " + w + "x" + h + ": " + src);
                continue;
            }

            String url = src;
            if (Math.max(w, h) > 8192 && thumb != null && w > 3840) {
                url = thumb.optString("source").replaceFirst("/\\d+px-", "/3840px-");
            }

            pic.title = fileTitle.replaceFirst("^File:", "").replaceFirst("\\.[A-Za-z0-9]+$", "").replace('_', ' ');
            JSONObject desc = im.optJSONObject("description");
            pic.explanation = desc != null ? desc.optString("text") : "";
            JSONObject artist = im.optJSONObject("artist");
            pic.credit = artist != null ? artist.optString("text").trim() : "";
            JSONObject license = im.optJSONObject("license");
            if (license != null && !license.optString("type").isEmpty()) {
                pic.credit = (pic.credit.isEmpty() ? "" : pic.credit + " | ") + license.optString("type");
            }
            pic.link = im.optString("file_page", "https://commons.wikimedia.org/wiki/" + fileTitle.replace(' ', '_'));
            if (downloadIfFits(url, dest, pic, screen, UA)) return pic;
        }
        throw new IOException("No new Wikimedia photo in the last 10 days fits this screen");
    }

    /** Downloads url to dest and keeps it only if its visible crop needs at most MAX_UPSCALE. */
    private static boolean downloadIfFits(String url, File dest, Pic pic, Screen screen, String ua) {
        try {
            download(url, dest, ua);
        } catch (IOException e) {
            Log.w(TAG, "download failed: " + url, e);
            return false;
        }
        if (!fillSize(dest, pic, screen)) return false;
        Log.i(TAG, "candidate " + pic.width + "x" + pic.height + " upscale " + pic.upscale + ": " + url);
        return pic.fits();
    }

    /** Reads the picture size and computes the enlargement its screen crop needs. */
    private static boolean fillSize(File f, Pic pic, Screen screen) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getPath(), o);
        if (o.outWidth <= 0 || o.outHeight <= 0) return false;
        pic.width = o.outWidth;
        pic.height = o.outHeight;
        Rect crop = cropRect(o.outWidth, o.outHeight, screen.w, screen.h);
        pic.upscale = Math.max((float) screen.w / crop.width(), (float) screen.h / crop.height());
        return true;
    }

    /** Centred crop of a bw x bh picture to the sw x sh screen ratio. */
    static Rect cropRect(int bw, int bh, int sw, int sh) {
        if ((long) bw * sh > (long) bh * sw) {
            int w = (int) ((long) bh * sw / sh);
            return new Rect((bw - w) / 2, 0, (bw + w) / 2, bh);
        }
        int h = (int) ((long) bw * sh / sw);
        return new Rect(0, (bh - h) / 2, bw, (bh + h) / 2);
    }

    // ---------------------------------------------------------------------------------------
    // Wallpaper

    /** Sets the picture on screen as wallpaper. If a picture was kept, the daily pictures take over again. */
    static void apply(Context c) throws IOException {
        synchronized (LOCK) {
            if (prefs(c).getBoolean("pinned", false)) unpin(c);
            setWallpaper(c, imageFile(c), current(c).key);
        }
    }

    /** Sets a picture file as wallpaper, centred and cropped to the screen. */
    private static void setWallpaper(Context c, File file, String key) throws IOException {
        DisplayMetrics dm = c.getResources().getDisplayMetrics();
        int screenW = Math.min(dm.widthPixels, dm.heightPixels);
        int screenH = Math.max(dm.widthPixels, dm.heightPixels);
        Bitmap bmp = decode(file, screenH);
        if (bmp == null) throw new IOException("Picture could not be decoded");

        Rect crop = cropRect(bmp.getWidth(), bmp.getHeight(), screenW, screenH);

        SharedPreferences p = prefs(c);
        int target = p.getInt("target", TARGET_BOTH);
        int flags = target == TARGET_HOME ? WallpaperManager.FLAG_SYSTEM
                : target == TARGET_LOCK ? WallpaperManager.FLAG_LOCK
                : WallpaperManager.FLAG_SYSTEM | WallpaperManager.FLAG_LOCK;
        try {
            WallpaperManager.getInstance(c).setBitmap(bmp, crop, true, flags);
        } finally {
            bmp.recycle();
        }
        p.edit().putString("applied", today()).putString("applied_key", key).commit();
        Log.i(TAG, "wallpaper set: " + key);
    }

    /** Decodes with power-of-two downsampling so the short side stays at least minSide pixels. */
    static Bitmap decode(File f, int minSide) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getPath(), o);
        if (o.outWidth <= 0 || o.outHeight <= 0) return null;
        int sample = 1;
        while (Math.min(o.outWidth, o.outHeight) / (sample * 2) >= minSide) sample *= 2;
        o = new BitmapFactory.Options();
        o.inSampleSize = sample;
        return BitmapFactory.decodeFile(f.getPath(), o);
    }

    // ---------------------------------------------------------------------------------------
    // HTTP

    private static HttpURLConnection open(String url, String ua) throws IOException {
        HttpURLConnection con = (HttpURLConnection) new URL(url).openConnection();
        con.setConnectTimeout(15000);
        con.setReadTimeout(30000);
        con.setRequestProperty("User-Agent", ua);
        int code = con.getResponseCode();
        if (code != 200) {
            con.disconnect();
            throw new IOException("HTTP " + code + " for " + url);
        }
        return con;
    }

    private static String get(String url, String ua) throws IOException {
        HttpURLConnection con = open(url, ua);
        try (InputStream in = con.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            copy(in, out);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            con.disconnect();
        }
    }

    private static void download(String url, File dest, String ua) throws IOException {
        HttpURLConnection con = open(url, ua);
        try (InputStream in = con.getInputStream(); OutputStream out = new FileOutputStream(dest)) {
            copy(in, out);
        } finally {
            con.disconnect();
        }
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }
}
