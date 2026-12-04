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
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Fetches the picture of the day in the version that fits this screen best (portrait-framed on
 * phones), caches it, and applies it as wallpaper. All methods block.
 */
final class WallpaperRepo {

    static final String SRC_NATURE = "bing";          // Bing image of the day: landscapes and wildlife
    static final String SRC_SPOTLIGHT = "spotlight";  // Windows Spotlight: curated photos
    static final String SRC_MIXED = "wikimedia";      // Wikimedia Commons picture of the day, filtered

    static final int TARGET_BOTH = 0, TARGET_HOME = 1, TARGET_LOCK = 2;

    /** Largest enlargement of the visible crop we accept; above this pictures look soft. */
    static final float MAX_UPSCALE = 1.75f;

    private static final String UA = "DailyWall/1.2 (Android wallpaper app)";
    private static final String BROWSER_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64)";
    private static final String TAG = "DailyWall";

    private WallpaperRepo() {}

    /** Metadata of a downloaded picture. */
    private static final class Pic {
        String title = "", explanation = "", credit = "", link = "";
        int width, height;
        float upscale;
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

    static String today() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }

    /** True if the cached picture is today's picture from the selected source and fits the screen. */
    static boolean isCurrent(Context c) {
        SharedPreferences p = prefs(c);
        float up = p.getFloat("upscale", 0f);
        return today().equals(p.getString("date", null))
                && p.getString("source", SRC_NATURE).equals(p.getString("fetched_source", null))
                && up > 0f && up <= MAX_UPSCALE
                && imageFile(c).exists();
    }

    /** True if the picture currently shown was already set as wallpaper today. */
    static boolean isApplied(Context c) {
        SharedPreferences p = prefs(c);
        return isCurrent(c) && today().equals(p.getString("applied", null))
                && p.getString("fetched_source", "").equals(p.getString("applied_source", null));
    }

    /** Downloads today's picture unless already cached. Returns true if a new picture was stored. */
    static boolean refresh(Context c) throws IOException, JSONException {
        if (isCurrent(c)) return false;
        SharedPreferences p = prefs(c);
        String src = p.getString("source", SRC_NATURE);
        Screen screen = new Screen(c);
        File tmp = new File(c.getFilesDir(), "download.tmp");
        Pic pic;
        if (SRC_MIXED.equals(src)) pic = fetchWikimedia(tmp, screen);
        else if (SRC_SPOTLIGHT.equals(src)) pic = fetchSpotlight(tmp, screen);
        else pic = fetchBing(tmp, screen);
        if (!tmp.renameTo(imageFile(c))) throw new IOException("Could not save picture");

        p.edit()
                .putString("date", today())
                .putString("fetched_source", src)
                .putString("title", pic.title)
                .putString("explanation", pic.explanation)
                .putString("credit", pic.credit)
                .putString("link", pic.link)
                .putInt("width", pic.width)
                .putInt("height", pic.height)
                .putFloat("upscale", pic.upscale)
                .commit();
        return true;
    }

    /** Bing image of the day: editor-framed portrait version on phones. Walks back up to 7 days. */
    private static Pic fetchBing(File dest, Screen screen) throws IOException, JSONException {
        JSONArray images = new JSONObject(get("https://www.bing.com/HPImageArchive.aspx?format=js&idx=0&n=8&mkt=en-US", UA))
                .getJSONArray("images");
        String[] suffixes = screen.portrait()
                ? new String[]{"_1080x1920.jpg", "_UHD.jpg"}
                : new String[]{"_UHD.jpg", "_1920x1080.jpg"};
        for (int i = 0; i < images.length(); i++) {
            JSONObject img = images.getJSONObject(i);
            // "copyright" looks like: "Lake Louise, Banff National Park, Canada (© Photographer/Agency)"
            String copyright = img.optString("copyright");
            int cut = copyright.lastIndexOf(" (©");
            Pic pic = new Pic();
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
        throw new IOException("No Bing picture in the last week fits this screen");
    }

    /** Windows Spotlight: portrait or landscape asset matching the screen. */
    private static Pic fetchSpotlight(File dest, Screen screen) throws IOException, JSONException {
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

            Pic pic = new Pic();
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
        throw new IOException("No Windows Spotlight picture fits this screen");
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
    private static Pic fetchWikimedia(File dest, Screen screen) throws IOException, JSONException {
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

            Pic pic = new Pic();
            String fileTitle = im.optString("title");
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
        throw new IOException("No Wikimedia photo in the last 10 days fits this screen");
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
        return pic.upscale <= MAX_UPSCALE;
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

    /** Sets the cached picture as wallpaper, centred and cropped to the screen. */
    static void apply(Context c) throws IOException {
        DisplayMetrics dm = c.getResources().getDisplayMetrics();
        int screenW = Math.min(dm.widthPixels, dm.heightPixels);
        int screenH = Math.max(dm.widthPixels, dm.heightPixels);
        Bitmap bmp = decode(imageFile(c), screenH);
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
        p.edit().putString("applied", today())
                .putString("applied_source", p.getString("fetched_source", "")).commit();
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
