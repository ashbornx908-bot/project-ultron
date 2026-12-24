package com.projectultron.assistant;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/**
 * Fires real Android OS notifications for scheduled Ultron reminders even when
 * the app is closed or swiped away (v3.0.0).
 */
public class ReminderReceiver extends BroadcastReceiver {
    public static final String CHANNEL_ID = "ultron_reminders";
    public static final String EXTRA_ID = "reminder_id";
    public static final String EXTRA_TEXT = "reminder_text";

    public static void ensureChannel(Context ctx) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID,
                "Ultron Reminders",
                NotificationManager.IMPORTANCE_HIGH
            );
            ch.setDescription("Scheduled reminders from Project Ultron");
            ch.enableVibration(true);
            nm.createNotificationChannel(ch);
        }
    }

    public static void schedule(Context ctx, long id, String text, long triggerAtMs) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        ensureChannel(ctx);
        Intent i = new Intent(ctx, ReminderReceiver.class)
            .putExtra(EXTRA_ID, id)
            .putExtra(EXTRA_TEXT, text);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pi = PendingIntent.getBroadcast(ctx, (int) (id % Integer.MAX_VALUE), i, flags);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (am.canScheduleExactAlarms()) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi);
                } else {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi);
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi);
            } else {
                am.set(AlarmManager.RTC_WAKEUP, triggerAtMs, pi);
            }
        } catch (SecurityException se) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi);
            } else {
                am.set(AlarmManager.RTC_WAKEUP, triggerAtMs, pi);
            }
        }
    }

    public static void cancel(Context ctx, long id) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        Intent i = new Intent(ctx, ReminderReceiver.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pi = PendingIntent.getBroadcast(ctx, (int) (id % Integer.MAX_VALUE), i, flags);
        am.cancel(pi);
    }

    @Override
    public void onReceive(Context ctx, Intent intent) {
        long id = intent.getLongExtra(EXTRA_ID, 0L);
        String text = intent.getStringExtra(EXTRA_TEXT);
        if (text == null || text.isEmpty()) text = "Scheduled reminder";

        ensureChannel(ctx);
        try {
            UltronDbHelper db = new UltronDbHelper(ctx);
            db.markReminderFired(id);
            db.logAudit("SCHEDULER", "bg_reminder_fire", "#" + id + " " + text, "AlarmManager", "ok");
            db.close();
        } catch (Exception ignored) {}

        Intent openApp = new Intent(ctx, MainActivity.class);
        openApp.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            piFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent contentIntent = PendingIntent.getActivity(ctx, (int) (id % Integer.MAX_VALUE), openApp, piFlags);

        Notification.Builder nb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
            ? new Notification.Builder(ctx, CHANNEL_ID)
            : new Notification.Builder(ctx);
        nb.setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Project Ultron Reminder")
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(contentIntent);

        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify((int) (2000 + (id % 50000)), nb.build());
        }
    }
}
