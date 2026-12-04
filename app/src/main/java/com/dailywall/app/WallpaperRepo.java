package com.dailywall.app;

import android.app.WallpaperManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Rect;
import android.util.DisplayMetrics;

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

/** Fetches the picture of the day, caches it, and applies it as wallpaper. All methods block. */
final class WallpaperRepo {

    static final String SRC_NATURE = "bing";      // Bing image of the day: mostly nature and landscapes
    static final String SRC_MIXED = "wikimedia";  // Wikimedia Commons picture of the day: anything

    static final int TARGET_BOTH = 0, TARGET_HOME = 1, TARGET_LOCK = 2;

    private static final String UA = "DailyWall/1.0 (Android wallpaper app)";

    private WallpaperRepo() {}

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("dailywall", Context.MODE_PRIVATE);
    }

    static File imageFile(Context c) {
        return new File(c.getFilesDir(), "today.jpg");
    }

    static String today() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }

    /** True if the cached picture is today's picture from the selected source. */
    static boolean isCurrent(Context c) {
        SharedPreferences p = prefs(c);
        return today().equals(p.getString("date", null))
                && p.getString("source", SRC_NATURE).equals(p.getString("fetched_source", null))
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
        String[] info = SRC_MIXED.equals(src) ? fetchWikimedia() : fetchBing();

        File tmp = new File(c.getFilesDir(), "download.tmp");
        download(info[4], tmp);
        if (!tmp.renameTo(imageFile(c))) throw new IOException("Could not save picture");

        p.edit()
                .putString("date", today())
                .putString("fetched_source", src)
                .putString("title", info[0])
                .putString("explanation", info[1])
                .putString("credit", info[2])
                .putString("link", info[3])
                .commit();
        return true;
    }

    /** Returns {title, explanation, credit, link, imageUrl}. */
    private static String[] fetchBing() throws IOException, JSONException {
        JSONObject img = new JSONObject(get("https://www.bing.com/HPImageArchive.aspx?format=js&idx=0&n=1&mkt=en-US"))
                .getJSONArray("images").getJSONObject(0);
        // "copyright" looks like: "Lake Louise, Banff National Park, Canada (© Photographer/Agency)"
        String copyright = img.optString("copyright");
        int i = copyright.lastIndexOf(" (©");
        String explanation = i > 0 ? copyright.substring(0, i) : copyright;
        String credit = i > 0 ? copyright.substring(i + 2, copyright.length() - 1) : "";
        String title = img.optString("title");
        if (title.isEmpty()) title = explanation;
        String link = img.optString("copyrightlink");
        if (!link.startsWith("http")) link = "";
        String url = "https://www.bing.com" + img.getString("urlbase") + "_UHD.jpg";
        return new String[]{title, explanation, credit, link, url};
    }

    /** Returns {title, explanation, credit, link, imageUrl}. Walks back a few days if today is not published yet. */
    private static String[] fetchWikimedia() throws IOException, JSONException {
        Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        for (int back = 0; back < 3; back++) {
            String path = String.format(Locale.US, "%04d/%02d/%02d",
                    cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH));
            cal.add(Calendar.DAY_OF_MONTH, -1);
            JSONObject im = new JSONObject(get("https://en.wikipedia.org/api/rest_v1/feed/featured/" + path))
                    .optJSONObject("image");
            if (im == null) continue;

            String fileTitle = im.optString("title");
            String title = fileTitle.replaceFirst("^File:", "").replaceFirst("\\.[A-Za-z0-9]+$", "").replace('_', ' ');
            JSONObject desc = im.optJSONObject("description");
            String explanation = desc != null ? desc.optString("text") : "";
            JSONObject artist = im.optJSONObject("artist");
            String credit = artist != null ? artist.optString("text") : "";
            JSONObject license = im.optJSONObject("license");
            if (license != null && !license.optString("type").isEmpty()) credit += " | " + license.optString("type");
            String link = im.optString("file_page", "https://commons.wikimedia.org/wiki/" + fileTitle.replace(' ', '_'));

            String url = null;
            JSONObject orig = im.optJSONObject("image");
            if (orig != null) {
                String s = orig.optString("source");
                String lower = s.toLowerCase(Locale.US);
                int w = orig.optInt("width");
                boolean bitmap = lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png");
                if (bitmap && w > 0 && w <= 4096) url = s;
            }
            JSONObject thumb = im.optJSONObject("thumbnail");
            if (url == null && thumb != null) {
                // Huge originals, SVGs and videos: ask Wikimedia for a 1920px rendering instead.
                url = thumb.getString("source").replaceFirst("/\\d+px-", "/1920px-");
            }
            if (url == null) continue;
            return new String[]{title, explanation, credit.trim(), link, url};
        }
        throw new IOException("No picture of the day found");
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

        int target = prefs(c).getInt("target", TARGET_BOTH);
        int flags = target == TARGET_HOME ? WallpaperManager.FLAG_SYSTEM
                : target == TARGET_LOCK ? WallpaperManager.FLAG_LOCK
                : WallpaperManager.FLAG_SYSTEM | WallpaperManager.FLAG_LOCK;
        try {
            WallpaperManager.getInstance(c).setBitmap(bmp, crop, true, flags);
        } finally {
            bmp.recycle();
        }
        SharedPreferences p = prefs(c);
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
