package com.projectultron.assistant;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Reschedules unfired SQLite reminders with AlarmManager after device reboot.
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        if (intent == null || !Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        UltronDbHelper db = new UltronDbHelper(ctx);
        try {
            JSONArray list = db.listRemindersJson();
            long now = System.currentTimeMillis();
            for (int i = 0; i < list.length(); i++) {
                JSONObject r = list.getJSONObject(i);
                if (!r.optBoolean("fired", false)) {
                    long due = r.optLong("due_at_ms", 0L);
                    if (due > now) {
                        ReminderReceiver.schedule(ctx, r.getLong("id"), r.getString("text"), due);
                    }
                }
            }
            android.content.SharedPreferences sp = ctx.getSharedPreferences(BriefingReceiver.PREFS, Context.MODE_PRIVATE);
            if (sp.getBoolean(BriefingReceiver.KEY_BRIEFING_ON, false)) {
                BriefingReceiver.scheduleDaily(
                    ctx,
                    sp.getInt(BriefingReceiver.KEY_BRIEFING_HOUR, 8),
                    sp.getInt(BriefingReceiver.KEY_BRIEFING_MIN, 30)
                );
            }
            if (sp.getBoolean(SentryWatchReceiver.KEY_SENTRY_ON, false)
                || sp.getBoolean(SentryWatchReceiver.KEY_FULL_ON, false)) {
                SentryWatchReceiver.schedule(ctx);
            }
            if (sp.getBoolean(StudyModeReceiver.KEY_STUDY_ON, false)) {
                StudyModeReceiver.scheduleDaily(
                    ctx,
                    sp.getInt(StudyModeReceiver.KEY_STUDY_HOUR, 18),
                    sp.getInt(StudyModeReceiver.KEY_STUDY_MIN, 0)
                );
            }
            if (db.listWebWatchesJson().length() > 0) {
                PriceWatchReceiver.scheduleHalfDaily(ctx);
            }
        } catch (Exception ignored) {
        } finally {
            db.close();
        }
    }
}
