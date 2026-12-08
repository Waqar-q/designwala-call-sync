package com.markobl.calllogsync;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import java.util.Calendar;

/**
 * Sends the call log once a day at a FIXED time (11:15 local). The time is
 * compiled in: staff cannot change it from the app UI. Uses an exact alarm
 * that is allowed while the device is dozing, so battery optimisation can
 * stay ON. No 15-minute periodic worker is registered.
 */
public class DailySyncScheduler extends BroadcastReceiver {

    public static final String ACTION = "com.designwala.callsync.DAILY_SYNC";
    private static final int HOUR = 11;
    private static final int MINUTE = 15;
    private static final int REQUEST_CODE = 100;

    public static void schedule(Context context) {
        Intent i = new Intent(context, DailySyncScheduler.class);
        i.setAction(ACTION);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getBroadcast(context, REQUEST_CODE, i, flags);

        Calendar c = Calendar.getInstance();
        c.set(Calendar.HOUR_OF_DAY, HOUR);
        c.set(Calendar.MINUTE, MINUTE);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        if (c.getTimeInMillis() <= System.currentTimeMillis()) c.add(Calendar.DAY_OF_YEAR, 1);

        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 23)
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, c.getTimeInMillis(), pi);
            else
                am.set(AlarmManager.RTC_WAKEUP, c.getTimeInMillis(), pi);
        } catch (Exception ex) {
            Log.e("DW_SYNC", "alarm: " + ex);
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        /* Schedule tomorrow first, so a failed run cannot stop future days. */
        schedule(context);
        if (!Sync.isEnabled(context)) return;

        final PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        final PowerManager.WakeLock lock = pm == null ? null
            : pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "designwala:call-sync");
        if (lock != null) lock.acquire(2 * 60 * 1000L);

        final Context app = context.getApplicationContext();
        new Thread(() -> {
            try {
                Config config = Config.load(app);
                if (config.endpoint == null) return;
                long lastId = Config.getLastCallLogId(app);
                Sync.syncCallHistory(app, config, lastId, result -> {
                    if (result.syncResultType == SyncResultType.SUCCESS) {
                        Config.setLastCallLogId(app, result.lastCallLogId);
                    }
                });
                /* Push any new call-recording files to the office PC. */
                try { RecordingSync.sync(app); } catch (Exception ex) {
                    Log.e("DW_SYNC", "recordings: " + ex);
                }
            } catch (Exception ex) {
                Log.e("DW_SYNC", "daily sync: " + ex);
            } finally {
                new Handler(Looper.getMainLooper()).postDelayed(() -> {
                    if (lock != null && lock.isHeld()) lock.release();
                }, 90 * 1000L);
            }
        }).start();
    }
}
