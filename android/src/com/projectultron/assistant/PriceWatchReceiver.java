package com.projectultron.assistant;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * No-API Price & Web Watch (v6.3.0, Automation Directory Blueprint #5).
 * Periodically polls saved URLs, extracts INR/USD prices or checks keyword presence,
 * and fires a real Android Notification when a target price drop or keyword matches.
 */
public class PriceWatchReceiver extends BroadcastReceiver {
    private static final int REQ_CODE = 8955;

    public static void scheduleHalfDaily(Context ctx) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        ReminderReceiver.ensureChannel(ctx);
        Intent i = new Intent(ctx, PriceWatchReceiver.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getBroadcast(ctx, REQ_CODE, i, flags);
        am.setInexactRepeating(
            AlarmManager.RTC_WAKEUP,
            System.currentTimeMillis() + 60_000L,
            AlarmManager.INTERVAL_HALF_DAY,
            pi
        );
    }

    public static String checkAllNow(Context ctx) {
        UltronDbHelper db = new UltronDbHelper(ctx);
        int checked = 0, alerts = 0;
        try {
            JSONArray list = db.listWebWatchesJson();
            for (int i = 0; i < list.length(); i++) {
                JSONObject w = list.getJSONObject(i);
                if (!w.optBoolean("active", true)) continue;
                long id = w.getLong("id");
                String label = w.optString("label", "Watch");
                String url = w.optString("url", "");
                double target = w.optDouble("target_price", 0.0);
                String kw = w.optString("keyword", "").trim();
                if (!url.startsWith("http")) continue;

                try {
                    String body = fetchSnippet(url);
                    checked++;
                    double price = PaymentParser.extractLowestPrice(body);
                    db.updateWebWatchCheck(id, price);

                    boolean hitPrice = (target > 0 && price > 0 && price <= target);
                    boolean hitKw = (!kw.isEmpty() && body.toLowerCase().contains(kw.toLowerCase()));
                    if (hitPrice || hitKw) {
                        alerts++;
                        String msg = hitPrice
                            ? (label + " hit " + PaymentParser.formatInr(price) + " (target ≤ " + PaymentParser.formatInr(target) + ")!")
                            : (label + " matched keyword '" + kw + "'!");
                        postAlert(ctx, (int) (REQ_CODE + (id % 1000)), "PRICE / WEB ALERT", msg);
                        db.logAudit("PRICE_WATCH", "alert_triggered", msg, "auto-tier1", "ok");
                    }
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {
        } finally { db.close(); }
        return "Checked " + checked + " watch(es); " + alerts + " alert(s) triggered.";
    }

    private static String fetchSnippet(String urlStr) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod("GET");
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 ProjectUltron/6.3");
        conn.setConnectTimeout(7000);
        conn.setReadTimeout(9000);
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
            char[] buf = new char[4096];
            int n, total = 0;
            while ((n = br.read(buf)) != -1 && total < 120_000) {
                sb.append(buf, 0, n);
                total += n;
            }
        } finally {
            conn.disconnect();
        }
        return sb.toString();
    }

    private static void postAlert(Context ctx, int notifId, String title, String msg) {
        ReminderReceiver.ensureChannel(ctx);
        Intent open = new Intent(ctx, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        int pFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) pFlags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent openPi = PendingIntent.getActivity(ctx, notifId, open, pFlags);

        Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            ? new Notification.Builder(ctx, ReminderReceiver.CHANNEL_ID)
            : new Notification.Builder(ctx);
        b.setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(msg)
            .setAutoCancel(true)
            .setContentIntent(openPi);
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(notifId, b.build());
    }

    @Override
    public void onReceive(Context ctx, Intent intent) {
        final PendingResult pr = goAsync();
        new Thread(() -> {
            try { checkAllNow(ctx); } finally { pr.finish(); }
        }).start();
    }
}
