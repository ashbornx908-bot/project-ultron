package com.projectultron.assistant;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.BatteryManager;
import android.os.Build;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;

/**
 * SENTRY-WATCH Low-Battery Background Watchdog (v6.3.0, Field Manual §06).
 * Checks battery every 15 minutes; if <= threshold% and not charging (with 2h cooldown),
 * fires a crimson OS notification + optional outbound MacroDroid webhook event=low_battery.
 */
public class SentryWatchReceiver extends BroadcastReceiver {
    public static final String PREFS = "ultron_secure_prefs";
    public static final String KEY_SENTRY_ON = "sentry_watch_enabled";
    public static final String KEY_SENTRY_PCT = "sentry_battery_threshold";
    public static final String KEY_SENTRY_LAST_ALERT = "sentry_last_alert_ms";
    private static final int REQ_CODE = 8901;
    private static final long COOLDOWN_MS = 2 * 60 * 60 * 1000L; // 2h

    public static void schedule(Context ctx) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        ReminderReceiver.ensureChannel(ctx);
        Intent i = new Intent(ctx, SentryWatchReceiver.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getBroadcast(ctx, REQ_CODE, i, flags);
        am.setInexactRepeating(
            AlarmManager.RTC_WAKEUP,
            System.currentTimeMillis() + 60_000L,
            AlarmManager.INTERVAL_FIFTEEN_MINUTES,
            pi
        );
    }

    public static void cancel(Context ctx) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        Intent i = new Intent(ctx, SentryWatchReceiver.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getBroadcast(ctx, REQ_CODE, i, flags);
        am.cancel(pi);
    }

    @Override
    public void onReceive(Context ctx, Intent intent) {
        final PendingResult pr = goAsync();
        new Thread(() -> {
            try {
                SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                if (!sp.getBoolean(KEY_SENTRY_ON, false)) return;

                Intent batt = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                if (batt == null) return;
                int lvl = batt.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int sc = batt.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
                int status = batt.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL;
                if (lvl < 0 || sc <= 0 || charging) return;

                int pct = (int) ((lvl * 100f) / sc);
                int threshold = Math.max(5, Math.min(50, sp.getInt(KEY_SENTRY_PCT, 20)));
                if (pct > threshold) return;

                long now = System.currentTimeMillis();
                if (now - sp.getLong(KEY_SENTRY_LAST_ALERT, 0L) < COOLDOWN_MS) return;
                sp.edit().putLong(KEY_SENTRY_LAST_ALERT, now).apply();

                String msg = "Boss, power reserves are down to " + pct + "%. Connect charger.";
                ReminderReceiver.ensureChannel(ctx);
                Intent open = new Intent(ctx, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                int pFlags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) pFlags |= PendingIntent.FLAG_IMMUTABLE;
                PendingIntent openPi = PendingIntent.getActivity(ctx, REQ_CODE, open, pFlags);

                Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    ? new Notification.Builder(ctx, ReminderReceiver.CHANNEL_ID)
                    : new Notification.Builder(ctx);
                b.setSmallIcon(android.R.drawable.ic_lock_idle_low_battery)
                    .setContentTitle("SENTRY-WATCH // LOW POWER")
                    .setContentText(msg)
                    .setAutoCancel(true)
                    .setContentIntent(openPi);
                NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.notify(REQ_CODE, b.build());

                // Optional MacroDroid outbound event=low_battery webhook (Field Manual §06)
                String mdUrl = sp.getString("macrodroid_url", "").trim();
                if (!mdUrl.isEmpty()) {
                    try {
                        String sep = mdUrl.contains("?") ? "&" : "?";
                        String full = mdUrl + sep + "event=low_battery&msg=" + URLEncoder.encode(String.valueOf(pct), "UTF-8");
                        HttpURLConnection conn = (HttpURLConnection) new URL(full).openConnection();
                        conn.setRequestMethod("GET");
                        conn.setConnectTimeout(6000);
                        conn.setReadTimeout(6000);
                        conn.getResponseCode();
                        conn.disconnect();
                    } catch (Exception ignored) {}
                }

                UltronDbHelper db = new UltronDbHelper(ctx);
                try {
                    db.logAudit("SENTRY-WATCH", "low_battery_alert", pct + "% (thr " + threshold + "%)", "AlarmManager", "ok");
                } finally { db.close(); }
            } catch (Exception ignored) {
            } finally {
                pr.finish();
            }
        }).start();
    }
}
