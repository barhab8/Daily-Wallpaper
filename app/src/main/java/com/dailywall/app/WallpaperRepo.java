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
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/** Fetches the picture of the day (4K only), caches it, and applies it as wallpaper. All methods block. */
final class WallpaperRepo {

    static final String SRC_NATURE = "bing";      // Bing image of the day: mostly nature and landscapes
    static final String SRC_MIXED = "wikimedia";  // Wikimedia Commons picture of the day: anything

    static final int TARGET_BOTH = 0, TARGET_HOME = 1, TARGET_LOCK = 2;

    /** 4K means at least 3840 pixels on the long side (3840 x 2160 for a landscape picture). */
    static final int MIN_4K = 3840;

    private static final String UA = "DailyWall/1.1 (Android wallpaper app)";
    private static final String TAG = "DailyWall";

    private WallpaperRepo() {}

    /** Metadata of a downloaded picture. */
    private static final class Pic {
        String title = "", explanation = "", credit = "", link = "";
        int width, height;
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

    /** True if the cached picture is today's 4K picture from the selected source. */
    static boolean isCurrent(Context c) {
        SharedPreferences p = prefs(c);
        return today().equals(p.getString("date", null))
                && p.getString("source", SRC_NATURE).equals(p.getString("fetched_source", null))
                && Math.max(p.getInt("width", 0), p.getInt("height", 0)) >= MIN_4K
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
        File tmp = new File(c.getFilesDir(), "download.tmp");
        Pic pic = SRC_MIXED.equals(src) ? fetchWikimedia(tmp) : fetchBing(tmp);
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
                .commit();
        return true;
    }

    /** Bing image of the day. Walks back up to 7 days until it finds a 4K picture. */
    private static Pic fetchBing(File dest) throws IOException, JSONException {
        JSONArray images = new JSONObject(get("https://www.bing.com/HPImageArchive.aspx?format=js&idx=0&n=8&mkt=en-US"))
                .getJSONArray("images");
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
            String url = "https://www.bing.com" + img.getString("urlbase") + "_UHD.jpg";
            if (downloadIf4K(url, dest, pic)) return pic;
        }
        throw new IOException("No 4K picture in the last week of Bing images");
    }

    /** Wikimedia Commons picture of the day. Walks back up to 10 days until it finds a 4K picture. */
    private static Pic fetchWikimedia(File dest) throws IOException, JSONException {
        Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        for (int back = 0; back < 10; back++) {
            String path = String.format(Locale.US, "%04d/%02d/%02d",
                    cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH));
            cal.add(Calendar.DAY_OF_MONTH, -1);
            JSONObject im;
            try {
                im = new JSONObject(get("https://en.wikipedia.org/api/rest_v1/feed/featured/" + path))
                        .optJSONObject("image");
            } catch (IOException e) {
                Log.w(TAG, "feed " + path + " failed", e);
                continue;
            }
            if (im == null) continue;

            JSONObject orig = im.optJSONObject("image");
            JSONObject thumb = im.optJSONObject("thumbnail");
            if (orig == null) continue;
            int w = orig.optInt("width"), h = orig.optInt("height");
            if (Math.max(w, h) < MIN_4K) continue; // smaller than 4K: skip this day

            String src = orig.optString("source");
            String lower = src.toLowerCase(Locale.US);
            if (lower.matches(".*\\.(webm|ogv|ogg|mpg|mpeg|mp4)$")) continue; // videos

            String url;
            boolean jpg = lower.endsWith(".jpg") || lower.endsWith(".jpeg");
            boolean png = lower.endsWith(".png");
            if ((jpg && Math.max(w, h) <= 8192) || (png && Math.max(w, h) <= 4096)) {
                url = src; // original file is a reasonable size
            } else if (w >= MIN_4K && thumb != null) {
                // Huge originals, SVG, TIFF: ask Wikimedia for a 3840 px wide rendering.
                url = thumb.optString("source").replaceFirst("/\\d+px-", "/" + MIN_4K + "px-");
            } else {
                continue;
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
            if (downloadIf4K(url, dest, pic)) return pic;
        }
        throw new IOException("No 4K picture in the last 10 Wikimedia pictures of the day");
    }

    /** Downloads url to dest and keeps it only if the real image is at least 4K. */
    private static boolean downloadIf4K(String url, File dest, Pic pic) {
        try {
            download(url, dest);
        } catch (IOException e) {
            Log.w(TAG, "download failed: " + url, e);
            return false;
        }
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(dest.getPath(), o);
        pic.width = o.outWidth;
        pic.height = o.outHeight;
        if (Math.max(o.outWidth, o.outHeight) >= MIN_4K) return true;
        Log.i(TAG, "skipping non-4K picture " + o.outWidth + "x" + o.outHeight + ": " + url);
        return false;
    }

    /** Sets the cached picture as wallpaper, centred and cropped to the screen. */
    static void apply(Context c) throws IOException {
        DisplayMetrics dm = c.getResources().getDisplayMetrics();
        int screenW = Math.min(dm.widthPixels, dm.heightPixels);
        int screenH = Math.max(dm.widthPixels, dm.heightPixels);
        Bitmap bmp = decode(imageFile(c), screenH);
        if (bmp == null) throw new IOException("Picture could not be decoded");

        // Centre crop to the portrait screen ratio.
        int bw = bmp.getWidth(), bh = bmp.getHeight();
        Rect crop;
        if ((long) bw * screenH > (long) bh * screenW) {
            int w = (int) ((long) bh * screenW / screenH);
            crop = new Rect((bw - w) / 2, 0, (bw + w) / 2, bh);
        } else {
            int h = (int) ((long) bw * screenH / screenW);
            crop = new Rect(0, (bh - h) / 2, bw, (bh + h) / 2);
        }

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

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection con = (HttpURLConnection) new URL(url).openConnection();
        con.setConnectTimeout(15000);
        con.setReadTimeout(30000);
        con.setRequestProperty("User-Agent", UA);
        int code = con.getResponseCode();
        if (code != 200) {
            con.disconnect();
            throw new IOException("HTTP " + code + " for " + url);
        }
        return con;
    }

    private static String get(String url) throws IOException {
        HttpURLConnection con = open(url);
        try (InputStream in = con.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            copy(in, out);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            con.disconnect();
        }
    }

    private static void download(String url, File dest) throws IOException {
        HttpURLConnection con = open(url);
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
