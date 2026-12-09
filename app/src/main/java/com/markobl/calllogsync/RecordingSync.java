package com.markobl.calllogsync;

import android.content.ContentUris;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Log;

import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * Uploads new call-recording files found in shared storage to the office PC.
 * It does not record audio itself: whatever recorder the employee uses
 * (built-in dialer, JemRec, etc.) saves a file, and this class syncs it.
 */
public class RecordingSync {

    private static final String PREF_LAST = "lastRecordingSync";
    private static final String[] FOLDER_HINTS = {
        "recording", "call recorder", "callrecord", "jemrec", "call log"
    };

    private static boolean isRecordingFile(String path) {
        if (path == null) return false;
        String p = path.toLowerCase();
        for (String hint : FOLDER_HINTS) if (p.contains(hint)) return true;
        return false;
    }

    public static boolean sync(Context context) {
        String token = Config.load(context).recToken;
        if (token == null || token.isEmpty()) return true;  // nothing configured
        long last = Config.getSharedPreferences(context).getLong(PREF_LAST, 0);
        long now = System.currentTimeMillis();
        boolean allOk = true;
        int sent = 0;

        String[] projection;
        String pathColumn;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            pathColumn = MediaStore.Audio.Media.RELATIVE_PATH;
            projection = new String[]{
                MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.DISPLAY_NAME,
                MediaStore.Audio.Media.DATE_MODIFIED,
                pathColumn
            };
        } else {
            pathColumn = MediaStore.Audio.Media.DATA;
            projection = new String[]{
                MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.DISPLAY_NAME,
                MediaStore.Audio.Media.DATE_MODIFIED,
                pathColumn
            };
        }

        Cursor c = null;
        try {
            c = context.getContentResolver().query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, projection, null, null,
                MediaStore.Audio.Media.DATE_MODIFIED + " DESC");
            if (c == null) return false;
            while (c.moveToNext()) {
                String path = c.getString(3);
                if (!isRecordingFile(path)) continue;
                long modified = c.getLong(2) * 1000L;
                if (modified <= last) continue;
                String name = c.getString(1);
                long id = c.getLong(0);
                Uri uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id);
                if (upload(context, uri, name)) sent++;
                else allOk = false;
            }
        } catch (Exception ex) {
            Log.e("DW_REC", "scan: " + ex);
            allOk = false;
        } finally {
            if (c != null) c.close();
        }

        /* Only advance the watermark when nothing failed, so a failed upload
           is retried on the next run instead of being lost. */
        if (allOk) Config.getSharedPreferences(context).edit().putLong(PREF_LAST, now).apply();
        Log.i("DW_REC", "recordings sent: " + sent);
        return allOk;
    }

    /** Send a small "what can the app see" report to the PC for debugging. */
    public static void diag(Context context) {
        JSONObject j = new JSONObject();
        HttpURLConnection conn = null;
        try {
            String perm = Build.VERSION.SDK_INT >= 33
                ? "android.permission.READ_MEDIA_AUDIO" : android.Manifest.permission.READ_EXTERNAL_STORAGE;
            j.put("audioPermission", ContextCompat.checkSelfPermission(context, perm)
                == PackageManager.PERMISSION_GRANTED);
            String token = Config.load(context).recToken;
            j.put("tokenPresent", token != null && !token.isEmpty());
            j.put("watermark", Config.getSharedPreferences(context).getLong(PREF_LAST, 0));

            String col = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                ? MediaStore.Audio.Media.RELATIVE_PATH : MediaStore.Audio.Media.DATA;
            String[] proj = {MediaStore.Audio.Media.DISPLAY_NAME, col};
            Cursor c = context.getContentResolver().query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, proj, null, null,
                MediaStore.Audio.Media.DATE_MODIFIED + " DESC");
            JSONArray sample = new JSONArray(), candidates = new JSONArray();
            int scanned = 0;
            if (c != null) {
                try {
                    while (c.moveToNext() && scanned < 500) {
                        scanned++;
                        String name = c.getString(0);
                        String path = c.getString(1);
                        JSONObject f = new JSONObject();
                        f.put("name", name);
                        f.put("path", path);
                        if (sample.length() < 40) sample.put(f);
                        if (isRecordingFile(path)) candidates.put(f);
                    }
                } finally { c.close(); }
            }
            j.put("scanned", scanned);
            j.put("sample", sample);
            j.put("candidates", candidates);

            String url = BuildConfig.RECORD_URL.replace("/upload", "/diag")
                + "?device=" + URLEncoder.encode(Config.load(context).deviceToken, "UTF-8");
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("x-record-token", token);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setDoOutput(true);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            byte[] data = j.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream out = conn.getOutputStream()) { out.write(data); out.flush(); }
            Log.i("DW_REC", "diag -> " + conn.getResponseCode());
        } catch (Exception ex) {
            Log.e("DW_REC", "diag failed: " + ex);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static boolean upload(Context context, Uri uri, String name) {
        HttpURLConnection conn = null;
        try {
            String device = Config.load(context).deviceToken;
            if (device == null || device.length() > 12) device = "device";
            String url = BuildConfig.RECORD_URL
                + "?device=" + URLEncoder.encode(device, "UTF-8")
                + "&name=" + URLEncoder.encode(name, "UTF-8");
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("x-record-token", Config.load(context).recToken);
            conn.setRequestProperty("Content-Type", "application/octet-stream");
            conn.setDoOutput(true);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(60000);
            try (InputStream in = context.getContentResolver().openInputStream(uri);
                 OutputStream out = conn.getOutputStream()) {
                if (in == null) return false;
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                out.flush();
            }
            int code = conn.getResponseCode();
            Log.i("DW_REC", name + " -> " + code);
            return code >= 200 && code < 300;
        } catch (Exception ex) {
            Log.e("DW_REC", "upload: " + ex);
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
