package com.projectultron.assistant;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Build;
import android.widget.RemoteViews;

/**
 * Native Android Home Screen Widget displaying Ultron status, live Battery %,
 * and one-tap MIC button opening MainActivity straight into voice listening.
 */
public class UltronWidgetProvider extends AppWidgetProvider {
    @Override
    public void onUpdate(Context ctx, AppWidgetManager mgr, int[] appWidgetIds) {
        IntentFilter ifilter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        Intent batt = ctx.registerReceiver(null, ifilter);
        int pct = -1;
        boolean chg = false;
        if (batt != null) {
            int lvl = batt.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = batt.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
            if (lvl >= 0 && scale > 0) pct = (int) ((lvl * 100f) / scale);
            int st = batt.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            chg = (st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL);
        }

        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            piFlags |= PendingIntent.FLAG_IMMUTABLE;
        }

        Intent openIntent = new Intent(ctx, MainActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPi = PendingIntent.getActivity(ctx, 101, openIntent, piFlags);

        Intent micIntent = new Intent(ctx, MainActivity.class);
        micIntent.putExtra("auto_voice", true);
        micIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent micPi = PendingIntent.getActivity(ctx, 102, micIntent, piFlags);

        String status = pct >= 0
            ? ("Battery " + pct + "%" + (chg ? " (charging)" : "") + " · Ready")
            : "Tap MIC to speak";

        for (int widgetId : appWidgetIds) {
            RemoteViews rv = new RemoteViews(ctx.getPackageName(), R.layout.widget_ultron);
            rv.setTextViewText(R.id.widget_status, status);
            rv.setOnClickPendingIntent(R.id.widget_root, openPi);
            rv.setOnClickPendingIntent(R.id.widget_mic_btn, micPi);
            mgr.updateAppWidget(widgetId, rv);
        }
    }
}
