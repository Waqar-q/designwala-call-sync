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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * One fixed daily sync at 11:15, compiled into the app. If it fails (e.g. the
 * office Wi-Fi/internet is off), it retries every 15 minutes until it succeeds
 * or MAX_RETRIES is reached; then it waits for the next 11:15.
 */
public class DailySyncScheduler extends BroadcastReceiver {

    public static final String ACTION = "com.designwala.callsync.DAILY_SYNC";
    public static final String EXTRA_RETRY = "retry";
    private static final int DAILY_CODE = 100;
    private static final int RETRY_CODE = 101;
    private static final int RETRY_INTERVAL_MIN = 15;
    private static final int MAX_RETRIES = 24;   // 6 hours of retries
    private static final String PREF_ATTEMPT = "syncRetryAttempt";

    /* Hourly at :15. Watermarks make each pass incremental, so an hour with
       no new calls/files returns almost immediately (no battery cost). */
    public static void scheduleDaily(Context context) {
        schedule(context, nextHour(), false);
    }

    private static long nextHour() {
        Calendar c = Calendar.getInstance();
        c.set(Calendar.MINUTE, 15);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        if (c.getTimeInMillis() <= System.currentTimeMillis())
            c.add(Calendar.HOUR_OF_DAY, 1);
        return c.getTimeInMillis();
    }

    private static void schedule(Context context, long atMillis, boolean retry) {
        Intent i = new Intent(context, DailySyncScheduler.class);
        i.setAction(ACTION);
        i.putExtra(EXTRA_RETRY, retry);
        int code = retry ? RETRY_CODE : DAILY_CODE;
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getBroadcast(context, code, i, flags);
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 23)
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi);
            else
                am.set(AlarmManager.RTC_WAKEUP, atMillis, pi);
        } catch (Exception ex) {
            Log.e("DW_SYNC", "alarm: " + ex);
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        final boolean retry = intent != null && intent.getBooleanExtra(EXTRA_RETRY, false);
        int attempt = retry
            ? Config.getSharedPreferences(context).getInt(PREF_ATTEMPT, 0)
            : 0;

        if (!Sync.isEnabled(context)) {
            Config.getSharedPreferences(context).edit().putInt(PREF_ATTEMPT, 0).apply();
            scheduleDaily(context);
            return;
        }

        final PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        final PowerManager.WakeLock lock = pm == null ? null
            : pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "designwala:call-sync");
        if (lock != null) lock.acquire(3 * 60 * 1000L);

        final Context app = context.getApplicationContext();
        final int thisAttempt = attempt;
        new Thread(() -> {
            final boolean[] callOk = {false};
            final boolean[] catchUp = {false};
            try {
                Config config = Config.load(app);
                if (config.endpoint == null) { callOk[0] = false; }
                else {
                    long lastId = Config.getLastCallLogId(app);
                    callOk[0] = true;
                    /* Cheap no-op check: nothing new on the phone, no network. */
                    long deviceMax = Sync.getLastCallLogId(app);
                    boolean moreLeft = deviceMax > lastId;
                    /* Chunked: 2000 rows per request, up to 80 batches per run
                       (a 113k backlog finishes in two runs, not one giant post). */
                    for (int batch = 0; batch < 80 && moreLeft; batch++) {
                        final CountDownLatch latch = new CountDownLatch(1);
                        final boolean[] ok = {false};
                        final boolean[] more = {false};
                        final long[] nextId = {lastId};
                        Sync.syncCallHistory(app, config, lastId, result -> {
                            if (result.syncResultType == SyncResultType.SUCCESS) {
                                nextId[0] = result.lastCallLogId;
                                more[0] = Boolean.TRUE.equals(result.more);
                                ok[0] = true;
                            } else if (result.syncResultType == SyncResultType.NOTHING_TO_SYNC) {
                                ok[0] = true;
                                more[0] = false;
                            }
                            latch.countDown();
                        });
                        /* The result callback is posted to the main thread. */
                        try { latch.await(120, TimeUnit.SECONDS); }
                        catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                        if (!ok[0]) { callOk[0] = false; break; }
                        Config.setLastCallLogId(app, nextId[0]);
                        lastId = nextId[0];
                        if (!more[0]) break;
                    }
                    /* More than 160k rows? Finish the backlog in 5 minutes
                       instead of waiting for the next hour. */
                    catchUp[0] = moreLeft;
                }
            } catch (Exception ex) {
                Log.e("DW_SYNC", "call logs: " + ex);
            }

            boolean recOk;
            try { recOk = RecordingSync.sync(app); }
            catch (Exception ex) { Log.e("DW_SYNC", "recordings: " + ex); recOk = false; }

            try { RecordingSync.diag(app); } catch (Exception ex) {
                Log.e("DW_SYNC", "diag: " + ex);
            }
            boolean ok = callOk[0] && recOk;
            if (ok && catchUp[0]) {
                schedule(app, System.currentTimeMillis() + 5 * 60 * 1000L, true);
                Log.i("DW_SYNC", "backlog remains - catch-up in 5 min");
            } else if (ok) {
                Config.getSharedPreferences(app).edit().putInt(PREF_ATTEMPT, 0).apply();
                scheduleDaily(app);
            } else if (thisAttempt < MAX_RETRIES) {
                int next = thisAttempt + 1;
                Config.getSharedPreferences(app).edit().putInt(PREF_ATTEMPT, next).apply();
                schedule(app, System.currentTimeMillis() + RETRY_INTERVAL_MIN * 60 * 1000L, true);
                Log.w("DW_SYNC", "sync failed - retry " + next + "/" + MAX_RETRIES + " in 15 min");
            } else {
                Config.getSharedPreferences(app).edit().putInt(PREF_ATTEMPT, 0).apply();
                scheduleDaily(app);
                Log.w("DW_SYNC", "sync failed after " + MAX_RETRIES + " retries - waiting for next 11:15");
            }

            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                if (lock != null && lock.isHeld()) lock.release();
            }, 90 * 1000L);
        }).start();
    }
}
