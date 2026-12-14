package com.markobl.calllogsync;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.os.Bundle;
import android.os.Handler;
import android.provider.CallLog;
import android.os.Build;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.util.Log;

import androidx.annotation.NonNull;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class Sync {

    /* Shared with the Apps Script endpoint. Keep this value identical there. */
    private static final String HMAC_SECRET =
        "17b6d646db268cc2ea2840ffc5e688fcd179f1de99255a48e0412479249d7a07";

    private static String sign(byte[] payload) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(HMAC_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] raw = mac.doFinal(payload);
        char[] hex = "0123456789abcdef".toCharArray();
        StringBuilder sb = new StringBuilder(raw.length * 2);
        for (byte b : raw) {
            sb.append(hex[(b >> 4) & 0xf]).append(hex[b & 0xf]);
        }
        return sb.toString();
    }

    public static boolean isEnabled(@NonNull final Context context) {
        SharedPreferences settings = Config.getSharedPreferences(context);
        return settings.getBoolean("sync-enabled", false);
    }

    public static void setEnabled(@NonNull final Context context, boolean enabled) {
        SharedPreferences settings = Config.getSharedPreferences(context);
        SharedPreferences.Editor edit = settings.edit();
        edit.putBoolean("sync-enabled", enabled);
        edit.apply();
    }

    public  static long getLastCallLogId(Context context)
    {
        Bundle queryArgs = new Bundle();

        queryArgs.putInt(ContentResolver.QUERY_ARG_LIMIT, 1);
        queryArgs.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, "_id DESC");

        final Cursor managedCursor = context.getContentResolver().query(CallLog.Calls.CONTENT_URI, null, queryArgs, null);
        final int idIndex = managedCursor.getColumnIndex("_id");

        long id = -1;
        while (managedCursor.moveToNext())
            id = Math.max(managedCursor.getLong(idIndex), id);

        managedCursor.close();

        return id;
    }

    public static void syncCallHistory(@NonNull final Context context, @NonNull final Config config, final long lastCallLogId, @NonNull final SyncResultRunner syncResultRunner) {
        try {

            long lastId = lastCallLogId;
            /* -1 means "never synced": start from 0 so the first run uploads the
               whole history in 2000-row chunks, not just the latest call. */
            if (lastId < 0) lastId = 0;

            Bundle queryArgs = new Bundle();
            queryArgs.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, "_id ASC");
            queryArgs.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "_id > " + lastId);
            /* Chunked upload: a 100k-row history in one request used to fail
               and still mark the watermark as sent. 2000 rows per request. */
            queryArgs.putInt(ContentResolver.QUERY_ARG_LIMIT, 2000);

            final Cursor managedCursor = context.getContentResolver().query(CallLog.Calls.CONTENT_URI, null, queryArgs, null);
            final int idIndex = managedCursor.getColumnIndex("_id");
            final int numberIndex = managedCursor.getColumnIndex(CallLog.Calls.NUMBER);
            final int typeIndex = managedCursor.getColumnIndex(CallLog.Calls.TYPE);
            final int dateIndex = managedCursor.getColumnIndex(CallLog.Calls.DATE);
            final int durationIndex = managedCursor.getColumnIndex(CallLog.Calls.DURATION);
            final int simIndex = managedCursor.getColumnIndex("subscription_id");

            /* Map subscription id -> physical SIM slot (0 or 1). The server can
               then keep logs from one SIM only via ?sim=<slot> in the URL. */
            final Map<String, Integer> simSlot = new HashMap<>();
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                    SubscriptionManager sm = SubscriptionManager.from(context);
                    List<SubscriptionInfo> infos = sm.getActiveSubscriptionInfoList();
                    if (infos != null) {
                        for (SubscriptionInfo info : infos) {
                            simSlot.put(String.valueOf(info.getSubscriptionId()), info.getSimSlotIndex());
                        }
                    }
                }
            } catch (Exception ex) {
                Log.e("SYNC", "SIM map: " + ex);
            }

            final boolean test = config.additionalHeaders.containsKey("Test-Run");

            final JSONArray json = new JSONArray();

            int count = 0;
            while (managedCursor.moveToNext()) {


                final long id = managedCursor.getLong(idIndex);
                lastId = Math.max(lastId, id);

                final String number = managedCursor.getString(numberIndex);
                final StringBuilder numberBuilder = new StringBuilder();
                for(int i = 0; i < number.length(); i++)
                {
                    char c = number.charAt(i);
                    if(c == '+')
                    {
                        numberBuilder.append("00");
                    }
                    else if ((c >= '0' && c <= '9') || c == '#' || c == '*')
                    {
                        numberBuilder.append(c);
                    }
                }

                final int type = managedCursor.getInt(typeIndex);
                final long date = managedCursor.getLong(dateIndex);
                final long duration = managedCursor.getLong(durationIndex);
                final String finalNumber = numberBuilder.toString();
                if(finalNumber.length() == 0)
                    continue;

                count++;
                try {
                    JSONObject item = new JSONObject();
                    item.put("ID", id);
                    item.put("NUMBER", finalNumber);
                    item.put("TYPE", type);
                    item.put("DATE", date);
                    item.put("DURATION", duration);

                    int slot = -1;
                    if (simIndex >= 0) {
                        String sub = managedCursor.getString(simIndex);
                        Integer mapped = simSlot.get(sub);
                        if (mapped != null) slot = mapped;
                    }
                    item.put("SIM", slot);

                    json.put(item);
                } catch (JSONException ex) {
                    Log.e("SYNC", "" + ex);
                }
            }

            final Boolean more = count >= 2000;
            managedCursor.close();

            if (count == 0 && !test)
            {
                syncResultRunner.run(new SyncResult());
                return;
            }

            final long LastId = lastId;
            final int Count = count;

            Thread t = new Thread(() -> {

                Handler mainHandler = new Handler(context.getMainLooper());

                try {
                    byte[] data = json.toString().getBytes(StandardCharsets.UTF_8);
                    String sig = sign(data);
                    /* UI SIM choice wins over any sim= already in the stored URL. */
                    String endpoint = config.endpoint.toString().replaceAll("([?&])sim=[^&]*&?", "$1");
                    while (endpoint.endsWith("?") || endpoint.endsWith("&"))
                        endpoint = endpoint.substring(0, endpoint.length() - 1);
                    if (config.simSlot >= 0)
                        endpoint += (endpoint.contains("?") ? "&" : "?") + "sim=" + config.simSlot;
                    /* Unique batch id: a retry after a lost response returns the
                       first ack instead of writing the same rows twice. */
                    endpoint += (endpoint.contains("?") ? "&" : "?") + "batch=" + UUID.randomUUID();
                    endpoint += "&sig=" + sig;
                    URL url = new URL(endpoint);

                    HttpURLConnection connection = (HttpURLConnection) url.openConnection();
                    connection.setRequestMethod("POST");
                    connection.setRequestProperty("Content-Type", "application/json;charset=UTF-8");
                    connection.setRequestProperty("Content-Length", Long.toString(data.length));
                    connection.setRequestProperty("Accept", "application/json");
                    connection.setRequestProperty("Device-Name", config.deviceName);
                    connection.setRequestProperty("Device-Token", config.deviceToken);
                    connection.setRequestProperty("Device-Number", config.deviceNumber);

                    for(Map.Entry<String, String> entry : config.additionalHeaders.entrySet())
                        connection.setRequestProperty(entry.getKey(), entry.getValue());

                    connection.setInstanceFollowRedirects(true);
                    connection.setDoOutput(true);
                    connection.setConnectTimeout(25000);
                    connection.setReadTimeout(25000);
                    connection.connect();

                    OutputStream outputStream = connection.getOutputStream();
                    outputStream.write(data);
                    outputStream.flush();

                    int responseCode = connection.getResponseCode();

                    InputStream responseStream;
                    if (responseCode >= 100 && responseCode <= 399)
                        responseStream = connection.getInputStream();
                    else
                        responseStream = connection.getErrorStream();

                    BufferedReader responseReader = new BufferedReader(new InputStreamReader(responseStream));

                    StringBuilder response = new StringBuilder();
                    String responseLine;
                    while ((responseLine = responseReader.readLine()) != null) {
                        response.append(responseLine);
                    }

                    /* Apps Script returns HTTP 200 even for script errors, so
                       the body must be checked before advancing the watermark. */
                    boolean bodyOk = true;
                    try {
                        JSONObject o = new JSONObject(response.toString());
                        if (o.has("status") && !"success".equals(o.optString("status"))) bodyOk = false;
                    } catch (Exception ignored) { }

                    if (responseCode == 200 && bodyOk) {
                        mainHandler.post(() -> syncResultRunner.run(new SyncResult(response.toString(), LastId, more, Count)));
                        //syncResultRunner.run(new SyncResult(response.toString(), LastId, more, Count));
                    } else {
                        mainHandler.post(() -> syncResultRunner.run(new SyncResult(response.toString(), responseCode)));
                        //syncResultRunner.run(new SyncResult(response.toString(), responseCode));
                    }
                } catch (Exception ex) {
                    Log.e("SYNC", "" + ex);
                    mainHandler.post(() -> syncResultRunner.run(new SyncResult(ex)));
                    //syncResultRunner.run(new SyncResult(ex));
                }
            });

            t.start();
            /* Do not block the UI thread while testing the endpoint: a phone
               with a long history used to freeze and get killed by Android. */
            if (!config.additionalHeaders.containsKey("Test-Run")) t.join();
        }
        catch (Exception ex)
        {
            Log.e("SYNC", "" + ex);
            syncResultRunner.run(new SyncResult(ex));
        }
    }
}
