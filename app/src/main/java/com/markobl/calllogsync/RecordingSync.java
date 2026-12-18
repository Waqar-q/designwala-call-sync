package com.markobl.calllogsync;

import android.content.ContentUris;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.provider.CallLog;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Finds call recordings in ANY folder and uploads them to the office PC.
 *
 * Edge cases handled deliberately:
 *  - overlapping runs are blocked (one uploader at a time)
 *  - at most MAX_PER_RUN files per pass, so a huge library cannot drain the battery
 *  - a 401 stops the pass immediately instead of hammering every file
 *  - zero-byte files are skipped and remembered (no retry loop)
 *  - already-uploaded files are remembered and never sent again
 *  - works on any internet connection (Wi-Fi or mobile data) via HTTPS
 */
public class RecordingSync {

    private static final String PREF_LAST = "lastRecordingSync";
    private static final String PREF_LAST_RUN = "lastRecordingSyncAt";
    private static final String PREF_TREE = "recordingTreeUri";
    private static final String PREF_DONE = "recordingDoneKeys";
    private static final int MAX_PER_RUN = 100;
    private static final int DONE_CAP = 3000;
    private static final String[] HINTS = {"record", "call", "rec", "jemrec", "audio log", "voice"};
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);

    public static String getTree(Context context) {
        return Config.getSharedPreferences(context).getString(PREF_TREE, "");
    }
    public static void setTree(Context context, String uri) {
        Config.getSharedPreferences(context).edit().putString(PREF_TREE, uri).apply();
    }

    /** Last completed pass, including passes that stopped at the per-run cap. */
    public static long getLastSyncAt(Context context) {
        android.content.SharedPreferences sp = Config.getSharedPreferences(context);
        long at = sp.getLong(PREF_LAST_RUN, 0);
        return at > 0 ? at : sp.getLong(PREF_LAST, 0);
    }

    /** Stable identity used for the PC folder and the diag report. */
    static String deviceId(Context context) {
        Config config = Config.load(context);
        String device = config.deviceName == null || config.deviceName.isEmpty()
            ? "device" : config.deviceName;
        if (config.deviceNumber != null && !config.deviceNumber.isEmpty())
            device = device + "_" + config.deviceNumber;
        return device;
    }

    private static NetworkCapabilities activeCaps(Context context) {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return null;
            Network n = cm.getActiveNetwork();
            return n == null ? null : cm.getNetworkCapabilities(n);
        } catch (Exception ex) { return null; }
    }

    /** True on Wi-Fi, mobile data, Ethernet - any network with internet. */
    private static boolean hasInternet(Context context) {
        NetworkCapabilities nc = activeCaps(context);
        return nc != null && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
    }

    private static boolean onWifi(Context context) {
        NetworkCapabilities nc = activeCaps(context);
        return nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
    }

    private static String networkKind(Context context) {
        NetworkCapabilities nc = activeCaps(context);
        if (nc == null) return "none";
        if (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return "wifi";
        if (nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return "mobile";
        if (nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return "ethernet";
        return "other";
    }

    private static boolean isCharging(Context context) {
        try {
            BatteryManager bm = (BatteryManager) context.getSystemService(Context.BATTERY_SERVICE);
            return bm != null && bm.isCharging();
        } catch (Exception ex) { return false; }
    }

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

    /** Current subscription-id -> physical slot map (needs READ_PHONE_STATE). */
    private static java.util.Map<String, Integer> simSlots(Context context) {
        java.util.Map<String, Integer> out = new java.util.HashMap<>();
        try {
            SubscriptionManager sm = SubscriptionManager.from(context);
            java.util.List<SubscriptionInfo> infos = sm.getActiveSubscriptionInfoList();
            if (infos != null) for (SubscriptionInfo i : infos)
                out.put(String.valueOf(i.getSubscriptionId()), i.getSimSlotIndex());
        } catch (Exception ex) { Log.e("DW_REC", "sim slots: " + ex); }
        return out;
    }

    /** Call windows for ONE SIM slot only; null means no SIM filter. */
    private static List<long[]> officeWindows(Context context, int slot) {
        if (slot < 0) return null;
        java.util.Map<String, Integer> slots = simSlots(context);
        List<long[]> out = new ArrayList<>();
        try {
            String[] proj = {CallLog.Calls.DATE, CallLog.Calls.DURATION, "subscription_id"};
            Cursor c = context.getContentResolver().query(CallLog.Calls.CONTENT_URI, proj,
                null, null, CallLog.Calls.DATE + " DESC");
            if (c == null) return out;
            int n = 0;
            while (c.moveToNext() && n < 5000) {
                n++;
                Integer s = slots.get(String.valueOf(c.getLong(2)));
                if (s == null || s != slot) continue;
                long start = c.getLong(0), dur = c.getLong(1);
                out.add(new long[]{start - 600000L, start + dur * 1000L + 600000L});
            }
            c.close();
        } catch (Exception ex) { Log.e("DW_REC", "office windows: " + ex); }
        return out;
    }

    /** Recording time parsed from the filename, or -1 when it has no date+time. */
    private static long nameTime(String name) {
        if (name == null) return -1;
        java.util.regex.Matcher m = java.util.regex.Pattern
            .compile("(\\d{4})-(\\d{2})-(\\d{2})[ _T](\\d{2})[-:](\\d{2})[-:](\\d{2})")
            .matcher(name);
        if (!m.find()) return -1;
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.set(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)) - 1,
            Integer.parseInt(m.group(3)), Integer.parseInt(m.group(4)),
            Integer.parseInt(m.group(5)), Integer.parseInt(m.group(6)));
        cal.set(java.util.Calendar.MILLISECOND, 0);
        return cal.getTimeInMillis();
    }

    /** Recording time from the filename (Vivo names carry date+time). */
    private static long fileTime(String name, long modified) {
        long t = nameTime(name);
        return t > 0 ? t : modified;
    }

    private static boolean inWindows(List<long[]> windows, long t) {
        if (windows == null) return true;
        for (long[] w : windows) if (t >= w[0] && t <= w[1]) return true;
        return false;
    }

    private static boolean looksLikeRecording(String path, String name, long modified,
                                              List<long[]> windows) {
        String s = ((path == null ? "" : path) + " " + (name == null ? "" : name)).toLowerCase();
        for (String h : HINTS) if (s.contains(h)) return true;
        for (long[] w : windows) if (modified >= w[0] && modified <= w[1]) return true;
        return false;
    }

    /** One pass. Returns false only when something should be retried later. */
    public static boolean sync(Context context) {
        String token = Config.load(context).recToken;
        if (token == null || token.isEmpty()) return true;
        if (!hasInternet(context)) { Log.i("DW_REC", "no internet - skipping"); return true; }
        if (!RUNNING.compareAndSet(false, true)) { Log.i("DW_REC", "already running - skipping"); return true; }
        try {
            long last = Config.getSharedPreferences(context).getLong(PREF_LAST, 0);
            long now = System.currentTimeMillis();
            Set<String> done = new HashSet<>(Config.getSharedPreferences(context)
                .getStringSet(PREF_DONE, new HashSet<String>()));
            /* SIM choice from Settings: when set, only recordings that line up
               with a call on that SIM are uploaded. Personal-SIM recordings are
               never touched. */
            int simSlot = Config.load(context).simSlot;
            List<long[]> office = officeWindows(context, simSlot);
            String net = networkKind(context);
            boolean lanFirst = "wifi".equals(net) || "ethernet".equals(net);
            Pass pass = new Pass(context, token, done, office, lanFirst, isCharging(context));
            List<long[]> windows = callWindows(context);

            /* 1. All audio in MediaStore, any folder. */
            String col = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                ? MediaStore.Audio.Media.RELATIVE_PATH : MediaStore.Audio.Media.DATA;
            String[] proj = {
                MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME,
                MediaStore.Audio.Media.DATE_MODIFIED, col, MediaStore.Audio.Media.SIZE
            };
            Cursor c = null;
            try {
                c = context.getContentResolver().query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    proj, null, null, MediaStore.Audio.Media.DATE_MODIFIED + " DESC");
                if (c != null) {
                    int scanned = 0;
                    while (c.moveToNext() && scanned < 2000 && !pass.stop) {
                        scanned++;
                        long modified = c.getLong(2) * 1000L;
                        if (modified <= last) continue;
                        long size = c.getLong(4);
                        String name = c.getString(1);
                        String path = c.getString(3);
                        if (!looksLikeRecording(path, name, modified, windows)) continue;
                        Uri uri = ContentUris.withAppendedId(
                            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, c.getLong(0));
                        pass.tryUri(context, uri, name, modified,
                            fileTime(name, modified), size);
                    }
                    c.close();
                }
            } catch (Exception ex) { Log.e("DW_REC", "scan: " + ex); pass.allOk = false; }
            finally { if (c != null && !c.isClosed()) c.close(); }

            /* 2. User-granted folder (Vivo: Recordings/Record/Call).
               One cursor query per directory returns every child's name,
               timestamp and size; per-file DocumentFile calls blocked the
               SAF provider for minutes on Vivo's 1,600-file folder. */
            String tree = getTree(context);
            if (tree != null && !tree.isEmpty() && !pass.stop) {
                try {
                    Uri treeUri = Uri.parse(tree);
                    List<Entry> entries = new ArrayList<>();
                    collectEntries(context, treeUri,
                        DocumentsContract.getTreeDocumentId(treeUri), entries, 0);
                    Log.i("DW_REC", "tree files=" + entries.size());
                    java.util.Collections.sort(entries, (a, b) ->
                        a.time == b.time ? b.name.compareTo(a.name)
                            : Long.compare(b.time, a.time));
                    for (Entry e : entries) {
                        if (pass.stop) break;
                        pass.tryUri(context, e.uri, e.name, 0, e.time, e.size);
                    }
                } catch (Exception ex) { Log.e("DW_REC", "tree: " + ex); pass.allOk = false; }
            }

            android.content.SharedPreferences prefs = Config.getSharedPreferences(context);
            if (pass.allOk) prefs.edit().putLong(PREF_LAST_RUN, now).apply();
            if (pass.allOk && !pass.hitLimit) {
                prefs.edit().putLong(PREF_LAST, now).apply();
            }
            if (done.size() > DONE_CAP) done.clear();
            prefs.edit().putStringSet(PREF_DONE, new HashSet<>(done)).apply();
            Log.i("DW_REC", "sent=" + pass.sent + " ok=" + pass.allOk
                + " limit=" + pass.hitLimit + " auth=" + pass.authFailed
                + " simSkipped=" + pass.simSkipped + " simFilter=" + (office != null));
            return pass.allOk;
        } finally {
            RUNNING.set(false);
        }
    }

    /** One SAF query per folder: id, name, mime, modified, size. */
    private static void collectEntries(Context context, Uri treeUri, String parentDocId,
                                       List<Entry> out, int depth) {
        if (depth > 4) return;
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId);
        String[] proj = {
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_SIZE
        };
        try (Cursor c = context.getContentResolver().query(children, proj, null, null, null)) {
            if (c == null) return;
            while (c.moveToNext()) {
                String docId = c.getString(0);
                String name = c.getString(1);
                String mime = c.getString(2);
                if (docId == null || name == null) continue;
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    collectEntries(context, treeUri, docId, out, depth + 1);
                    continue;
                }
                long lm = c.isNull(3) ? 0 : c.getLong(3);
                long size = c.isNull(4) ? 0 : c.getLong(4);
                long t = nameTime(name);
                if (t <= 0) t = lm;
                out.add(new Entry(DocumentsContract.buildDocumentUriUsingTree(treeUri, docId),
                    name, t, size));
            }
        }
    }

    private static final class Entry {
        final Uri uri;
        final String name;
        final long time;
        final long size;

        Entry(Uri uri, String name, long time, long size) {
            this.uri = uri;
            this.name = name;
            this.time = time;
            this.size = size;
        }
    }

    private static final class Pass {
        final Context context;
        final String token;
        final Set<String> done;
        final List<long[]> office;
        final boolean lanFirst;
        final boolean charging;
        boolean lanFailed = false;
        int sent = 0;
        int simSkipped = 0;
        boolean allOk = true;
        boolean hitLimit = false;
        boolean authFailed = false;
        boolean stop = false;

        Pass(Context context, String token, Set<String> done, List<long[]> office,
             boolean lanFirst, boolean charging) {
            this.context = context;
            this.token = token;
            this.done = done;
            this.office = office;
            this.lanFirst = lanFirst;
            this.charging = charging;
        }

        /** Office LAN on the charger drains an existing backlog 5x faster;
           mobile data / non-LAN stays at the battery-friendly 100. */
        private int maxPerRun() {
            return lanFirst && !lanFailed && charging ? 500 : MAX_PER_RUN;
        }

        String deviceId() {
            return RecordingSync.deviceId(context);
        }

        /** Shared path for MediaStore and SAF entries (time is the SIM-match time). */
        void tryUri(Context context, Uri uri, String name, long uploadModified,
                    long time, long size) {
            if (stop) return;
            String device = deviceId();
            String key = device + "|" + name;
            if (done.contains(key)) return;
            if (!inWindows(office, time)) { simSkipped++; return; }
            if (sent >= maxPerRun()) { hitLimit = true; stop = true; return; }
            if (size <= 0) { done.add(key); Log.i("DW_REC", "skip empty: " + name); return; }
            int code = 0;
            for (int attempt = 0; attempt < 4; attempt++) {
                code = 0;
                /* Office Wi-Fi / Ethernet: upload straight to the LAN PC (fast,
                   no internet round-trip). Any LAN failure falls back to the
                   public HTTPS endpoint for the rest of this pass. */
                if (lanFirst && !lanFailed) {
                    code = sendUri(context, uri, name, uploadModified, device,
                        BuildConfig.RECORD_URL_LAN, 5000);
                    if (code == 0) {
                        lanFailed = true;
                        Log.i("DW_REC", "LAN unreachable - falling back to HTTPS");
                    }
                }
                if (code == 0) {
                    code = sendUri(context, uri, name, uploadModified, device,
                        BuildConfig.RECORD_URL, 15000);
                }
                if (code != 429) break;
                Log.i("DW_REC", "rate limited - retrying in 3s");
                try {
                    Thread.sleep(3000L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (code == 200) {
                sent++;
                done.add(key);
            } else if (code == 401) {
                authFailed = true;
                allOk = false;
                stop = true;
            } else {
                allOk = false;
                stop = true;   // network/server problem: let the retry handle it
            }
        }

        private int sendUri(Context context, Uri uri, String name, long modified,
                            String device, String baseUrl, int connectTimeout) {
            try (InputStream in = context.getContentResolver().openInputStream(uri)) {
                if (in == null) return 0;
                return upload(in, name, modified, device, baseUrl, connectTimeout);
            } catch (Exception ex) {
                Log.e("DW_REC", "open: " + name + " " + ex);
                return 0;
            }
        }

        private int upload(InputStream in, String name, long modified, String device,
                           String baseUrl, int connectTimeout) {
            HttpURLConnection conn = null;
            try {
                String url = baseUrl
                    + "?device=" + URLEncoder.encode(device, "UTF-8")
                    + "&name=" + URLEncoder.encode(name, "UTF-8")
                    + "&mtime=" + modified;
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setRequestMethod("POST");
                conn.setRequestProperty("x-record-token", token);
                conn.setRequestProperty("Content-Type", "application/octet-stream");
                conn.setDoOutput(true);
                conn.setConnectTimeout(connectTimeout);
                conn.setReadTimeout(60000);
                try (OutputStream out = conn.getOutputStream()) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    out.flush();
                }
                int code = conn.getResponseCode();
                Log.i("DW_REC", name + " -> " + code
                    + (baseUrl.equals(BuildConfig.RECORD_URL_LAN) ? " LAN" : " HTTPS"));
                return code;
            } catch (Exception ex) {
                Log.e("DW_REC", "upload: " + ex);
                return 0;
            } finally {
                if (conn != null) conn.disconnect();
            }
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
            j.put("hasInternet", hasInternet(context));
            j.put("network", networkKind(context));
            j.put("treeUri", getTree(context));
            j.put("device", deviceId(context));
            try {
                Cursor cc = context.getContentResolver().query(CallLog.Calls.CONTENT_URI,
                    new String[]{"_id"}, null, null, null);
                if (cc != null) { j.put("callCount", cc.getCount()); cc.close(); }
            } catch (Exception ignored) { }
            j.put("watermark", Config.getSharedPreferences(context).getLong(PREF_LAST, 0));
            j.put("lastRun", getLastSyncAt(context));
            j.put("doneKeys", Config.getSharedPreferences(context).getStringSet(PREF_DONE, new HashSet<String>()).size());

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
                + "?device=" + URLEncoder.encode(deviceId(context), "UTF-8");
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
