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
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.Calendar;

/**
 * Proactive Daily Creator Briefing (v5.0.0):
 * Fires a scheduled daily OS notification containing live top trending topics (Google Trends RSS),
 * pending reminders count, and phone battery health.
 */
public class BriefingReceiver extends BroadcastReceiver {
    public static final String PREFS = "ultron_secure_prefs";
    public static final String KEY_BRIEFING_ON = "briefing_enabled";
    public static final String KEY_BRIEFING_HOUR = "briefing_hour";
    public static final String KEY_BRIEFING_MIN = "briefing_min";
    public static final String KEY_TREND_GEO = "trend_geo";

    private static final int REQ_CODE = 8842;

    public static void scheduleDaily(Context ctx, int hour, int minute) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        ReminderReceiver.ensureChannel(ctx);

        Calendar cal = Calendar.getInstance();
        cal.set(Calendar.HOUR_OF_DAY, Math.max(0, Math.min(23, hour)));
        cal.set(Calendar.MINUTE, Math.max(0, Math.min(59, minute)));
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        if (cal.getTimeInMillis() <= System.currentTimeMillis() + 1000L) {
            cal.add(Calendar.DAY_OF_YEAR, 1);
        }

        Intent i = new Intent(ctx, BriefingReceiver.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getBroadcast(ctx, REQ_CODE, i, flags);

        am.setInexactRepeating(
            AlarmManager.RTC_WAKEUP,
            cal.getTimeInMillis(),
            AlarmManager.INTERVAL_DAY,
            pi
        );
    }

    public static void cancelDaily(Context ctx) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        Intent i = new Intent(ctx, BriefingReceiver.class);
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
                String geo = sp.getString(KEY_TREND_GEO, "IN");

                // Battery snapshot
                Intent batt = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                int pct = -1;
                if (batt != null) {
                    int lvl = batt.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                    int sc = batt.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
                    if (lvl >= 0 && sc > 0) pct = (int) ((lvl * 100f) / sc);
                }

                // Pending reminders count
                int pendingCount = 0;
                UltronDbHelper db = new UltronDbHelper(ctx);
                try {
                    JSONArray rems = db.listRemindersJson();
                    for (int i = 0; i < rems.length(); i++) {
                        if (!rems.getJSONObject(i).optBoolean("fired", false)) pendingCount++;
                    }
                    db.logAudit("BRIEFING", "daily_briefing", "geo=" + geo + ", rems=" + pendingCount, "AlarmManager", "ok");
                } finally {
                    db.close();
                }

                // Live trending topics
                StringBuilder body = new StringBuilder();
                body.append("Battery: ").append(pct >= 0 ? pct + "%" : "N/A")
                    .append(" · Pending reminders: ").append(pendingCount).append("\n");
                String trendsRaw = YouTubeAnalyzer.fetchGoogleTrendsJson(geo);
                JSONObject tr = new JSONObject(trendsRaw);
                if (tr.optBoolean("ok", false)) {
                    JSONArray topics = tr.optJSONArray("topics");
                    body.append("Top Trends (").append(geo).append("):\n");
                    if (topics != null) {
                        for (int i = 0; i < Math.min(3, topics.length()); i++) {
                            JSONObject t = topics.getJSONObject(i);
                            body.append(i + 1).append(". ").append(t.optString("topic")).append("\n");
                        }
                    }
                } else {
                    body.append("Offline — open STUDIO -> GROWTH when connected for trends.");
                }

                ReminderReceiver.ensureChannel(ctx);
                Intent open = new Intent(ctx, MainActivity.class);
                open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) piFlags |= PendingIntent.FLAG_IMMUTABLE;
                PendingIntent pi = PendingIntent.getActivity(ctx, 8843, open, piFlags);

                Notification.Builder nb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(ctx, ReminderReceiver.CHANNEL_ID)
                    : new Notification.Builder(ctx);
                nb.setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle("Ultron Daily Creator Briefing")
                    .setContentText(pendingCount + " pending reminders · Top trends ready")
                    .setStyle(new Notification.BigTextStyle().bigText(body.toString().trim()))
                    .setAutoCancel(true)
                    .setContentIntent(pi);

                NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.notify(8842, nb.build());
            } catch (Exception ignored) {
            } finally {
                pr.finish();
            }
        }).start();
    }
}
