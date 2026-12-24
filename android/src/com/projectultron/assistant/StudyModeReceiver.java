package com.projectultron.assistant;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import java.util.Calendar;

/**
 * Scheduled Weekday Auto Study Mode (v6.4.0, Normal Automation Guide §02 #2).
 * Fires Mon-Fri at the configured hour:min: sets media volume to 20%, enables DND (if granted),
 * and posts a notification to launch the user's Notes/Study app.
 */
public class StudyModeReceiver extends BroadcastReceiver {
    public static final String PREFS = "ultron_secure_prefs";
    public static final String KEY_STUDY_ON = "study_sched_enabled";
    public static final String KEY_STUDY_HOUR = "study_sched_hour";
    public static final String KEY_STUDY_MIN = "study_sched_min";
    public static final String KEY_STUDY_APP = "study_sched_app";
    private static final int REQ_CODE = 8977;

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

        Intent i = new Intent(ctx, StudyModeReceiver.class);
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

    public static void cancel(Context ctx) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        Intent i = new Intent(ctx, StudyModeReceiver.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getBroadcast(ctx, REQ_CODE, i, flags);
        am.cancel(pi);
    }

    @Override
    public void onReceive(Context ctx, Intent intent) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!sp.getBoolean(KEY_STUDY_ON, false)) return;

        int dow = Calendar.getInstance().get(Calendar.DAY_OF_WEEK);
        if (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY) return; // Weekdays only

        AutomationEngine auto = new AutomationEngine(ctx);
        auto.setMediaVolumePercent(20);
        String dndMsg = auto.setDoNotDisturb(true);
        String app = sp.getString(KEY_STUDY_APP, "Notes").trim();

        ReminderReceiver.ensureChannel(ctx);
        Intent open = new Intent(ctx, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        int pFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) pFlags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent openPi = PendingIntent.getActivity(ctx, REQ_CODE, open, pFlags);

        Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            ? new Notification.Builder(ctx, ReminderReceiver.CHANNEL_ID)
            : new Notification.Builder(ctx);
        b.setSmallIcon(android.R.drawable.ic_menu_edit)
            .setContentTitle("STUDY MODE ACTIVE (WEEKDAY)")
            .setContentText("Volume set to 20% · " + dndMsg + (app.isEmpty() ? "" : " · Open " + app))
            .setAutoCancel(true)
            .setContentIntent(openPi);
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(REQ_CODE, b.build());

        UltronDbHelper db = new UltronDbHelper(ctx);
        try {
            db.logAudit("STUDY_MODE", "weekday_trigger", dndMsg, "AlarmManager", "ok");
        } finally { db.close(); }
    }
}
