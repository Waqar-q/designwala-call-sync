package com.markobl.calllogsync;

import android.content.ContentUris;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.provider.CallLog;
import android.provider.MediaStore;
import android.util.Log;

import androidx.core.content.ContextCompat;
import androidx.documentfile.provider.DocumentFile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Finds call recordings in ANY folder and uploads them to the office PC.
 * Sources:
 *   1. All audio in MediaStore - a file is accepted if its name/path looks like
 *      a recording OR its timestamp falls inside a recent call.
 *   2. A folder the user grants via the Android folder picker (covers folders
 *      the OEM recorder keeps outside MediaStore).
 * Uploads only over Wi-Fi (the target is a private LAN address).
 */
public class RecordingSync {

    private static final String PREF_LAST = "lastRecordingSync";
    private static final String PREF_TREE = "recordingTreeUri";
    private static final String[] HINTS = {
        "record", "call", "rec", "jemrec", "audio log", "voice"
    };

    public static String getTree(Context context) {
        return Config.getSharedPreferences(context).getString(PREF_TREE, "");
    }
    public static void setTree(Context context, String uri) {
        Config.getSharedPreferences(context).edit().putString(PREF_TREE, uri).apply();
    }

    private static boolean onWifi(Context context) {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            Network n = cm.getActiveNetwork();
            NetworkCapabilities nc = cm.getNetworkCapabilities(n);
            return nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        } catch (Exception ex) { return false; }
    }

    /** Call windows: {startMillis, endMillis} for recent calls. */
    private static List<long[]> callWindows(Context context) {
        List<long[]> out = new ArrayList<>();
        try {
            String[] proj = {CallLog.Calls.DATE, CallLog.Calls.DURATION};
            Cursor c = context.getContentResolver().query(CallLog.Calls.CONTENT_URI, proj,
                null, null, CallLog.Calls.DATE + " DESC");
            if (c == null) return out;
            int n = 0;
            while (c.moveToNext() && n < 300) {
                long start = c.getLong(0);
                long dur = c.getLong(1);
                out.add(new long[]{start - 60000L, start + dur * 1000L + 300000L});
                n++;
            }
            c.close();
        } catch (Exception ex) { Log.e("DW_REC", "call windows: " + ex); }
        return out;
    }

    private static boolean looksLikeRecording(String path, String name, long modified,
                                              List<long[]> windows) {
        String s = ((path == null ? "" : path) + " " + (name == null ? "" : name)).toLowerCase();
        for (String h : HINTS) if (s.contains(h)) return true;
        for (long[] w : windows) if (modified >= w[0] && modified <= w[1]) return true;
        return false;
    }

    public static boolean sync(Context context) {
        String token = Config.load(context).recToken;
        if (token == null || token.isEmpty()) return true;
        if (!onWifi(context)) { Log.i("DW_REC", "not on Wi-Fi - skipping"); return true; }

        long last = Config.getSharedPreferences(context).getLong(PREF_LAST, 0);
        long now = System.currentTimeMillis();
        boolean allOk = true;
        int sent = 0;
        List<long[]> windows = callWindows(context);
        String watermarkKey = PREF_LAST;

        /* 1. All audio in MediaStore, any folder. */
        String col = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
            ? MediaStore.Audio.Media.RELATIVE_PATH : MediaStore.Audio.Media.DATA;
        String[] proj = {
            MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.DATE_MODIFIED, col
        };
        Cursor c = null;
        try {
            c = context.getContentResolver().query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                proj, null, null, MediaStore.Audio.Media.DATE_MODIFIED + " DESC");
            if (c != null) {
                int scanned = 0;
                while (c.moveToNext() && scanned < 2000) {
                    scanned++;
                    long modified = c.getLong(2) * 1000L;
                    if (modified <= last) continue;
                    String name = c.getString(1);
                    String path = c.getString(3);
                    if (!looksLikeRecording(path, name, modified, windows)) continue;
                    Uri uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, c.getLong(0));
                    InputStream in = null;
                    try { in = context.getContentResolver().openInputStream(uri); }
                    catch (Exception ex) { Log.e("DW_REC", "open: " + ex); }
                    if (in != null && uploadStream(context, in, name, token, modified)) sent++;
                    else allOk = false;
                }
                c.close();
            }
        } catch (Exception ex) { Log.e("DW_REC", "scan: " + ex); allOk = false; }
        finally { if (c != null && !c.isClosed()) c.close(); }

        /* 2. User-granted folder (can include OEM folders outside MediaStore). */
        String tree = getTree(context);
        if (tree != null && !tree.isEmpty()) {
            try {
                DocumentFile root = DocumentFile.fromTreeUri(context, Uri.parse(tree));
                if (root != null) sent += scanTree(context, root, last, token, windows, 0);
            } catch (Exception ex) { Log.e("DW_REC", "tree: " + ex); allOk = false; }
        }

        if (allOk) Config.getSharedPreferences(context).edit().putLong(watermarkKey, now).apply();
        Log.i("DW_REC", "recordings sent: " + sent + " ok=" + allOk);
        return allOk;
    }

    private static int scanTree(Context context, DocumentFile dir, long last, String token,
                                List<long[]> windows, int depth) {
        if (depth > 4) return 0;
        int sent = 0;
        DocumentFile[] files = dir.listFiles();
        for (DocumentFile f : files) {
            if (f.isDirectory()) { sent += scanTree(context, f, last, token, windows, depth + 1); continue; }
            long modified = f.lastModified();
            if (modified <= last) continue;
            String name = f.getName();
            if (name == null) continue;
            if (!looksLikeRecording(f.getUri().toString(), name, modified, windows)) continue;
            try (InputStream in = context.getContentResolver().openInputStream(f.getUri())) {
                if (in != null && uploadStream(context, in, name, token, modified)) sent++;
            } catch (Exception ex) { Log.e("DW_REC", "tree file: " + ex); }
        }
        return sent;
    }

    private static boolean uploadStream(Context context, InputStream in, String name,
                                        String token, long modified) {
        HttpURLConnection conn = null;
        try {
            /* Stable identity: Device Name / Number, not the random token,
               which changes when the app is reset or reinstalled. */
            Config config = Config.load(context);
            String device = config.deviceName;
            if (device == null || device.isEmpty()) device = "device";
            if (config.deviceNumber != null && !config.deviceNumber.isEmpty())
                device = device + "_" + config.deviceNumber;
            String url = BuildConfig.RECORD_URL
                + "?device=" + URLEncoder.encode(device, "UTF-8")
                + "&name=" + URLEncoder.encode(name, "UTF-8")
                + "&mtime=" + modified;
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("x-record-token", token);
            conn.setRequestProperty("Content-Type", "application/octet-stream");
            conn.setDoOutput(true);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(60000);
            try (OutputStream out = conn.getOutputStream()) {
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

    /** Small "what can the app see" report for debugging. */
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
            j.put("onWifi", onWifi(context));
            j.put("treeUri", getTree(context));
            j.put("watermark", Config.getSharedPreferences(context).getLong(PREF_LAST, 0));

            String col = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                ? MediaStore.Audio.Media.RELATIVE_PATH : MediaStore.Audio.Media.DATA;
            String[] proj = {MediaStore.Audio.Media.DISPLAY_NAME, col, MediaStore.Audio.Media.DATE_MODIFIED};
            Cursor c = context.getContentResolver().query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                proj, null, null, MediaStore.Audio.Media.DATE_MODIFIED + " DESC");
            JSONArray sample = new JSONArray(), candidates = new JSONArray();
            int scanned = 0;
            List<long[]> windows = callWindows(context);
            if (c != null) {
                try {
                    while (c.moveToNext() && scanned < 500) {
                        scanned++;
                        JSONObject f = new JSONObject();
                        String name = c.getString(0), path = c.getString(1);
                        f.put("name", name); f.put("path", path);
                        if (sample.length() < 40) sample.put(f);
                        if (looksLikeRecording(path, name, c.getLong(2) * 1000L, windows)) candidates.put(f);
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
}
