package com.projectultron.assistant;

import android.app.Notification;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.speech.tts.TextToSpeech;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Opt-in UPI Payment Soundbox (v6.3.0, Automation Directory Blueprint #2).
 *
 * Privacy & safety guarantees:
 *  - Strictly disabled unless the user enables BOTH Android Notification Access AND the Soundbox toggle.
 *  - Only inspects notifications from known UPI/banking apps or SMS with explicit payment credit wording.
 *  - Strictly ignores OTPs, verification codes, PINs, and unrelated personal chats.
 *  - Logs parsed amount/sender locally to SQLite `payments` table and speaks a short alert.
 */
public class UltronNotificationService extends NotificationListenerService {
    public static final String PREFS = "ultron_secure_prefs";
    public static final String KEY_SOUNDBOX_ON = "soundbox_enabled";
    private static volatile UltronNotificationService instance = null;
    private static final Set<String> PAYMENT_PACKAGES = new HashSet<>(Arrays.asList(
        "com.google.android.apps.nbu.paisa.user", // Google Pay
        "com.phonepe.app",                        // PhonePe
        "net.one97.paytm",                        // Paytm
        "in.org.npci.upiapp",                     // BHIM
        "in.amazon.mShop.android.shopping",       // Amazon Pay
        "com.whatsapp",                           // WhatsApp Pay (payment wording only)
        "com.google.android.apps.messaging",      // Google Messages bank alerts
        "com.samsung.android.messaging"           // Samsung Messages bank alerts
    ));

    private TextToSpeech tts;
    private boolean ttsReady = false;
    private long lastSpokenMs = 0L;
    private String lastSignature = "";

    public static boolean isConnected() {
        return instance != null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        tts = new TextToSpeech(this, status -> {
            if (status == TextToSpeech.SUCCESS) {
                tts.setLanguage(new Locale("en", "IN"));
                tts.setPitch(0.85f);
                ttsReady = true;
            }
        });
    }

    @Override
    public void onDestroy() {
        instance = null;
        if (tts != null) {
            try { tts.stop(); tts.shutdown(); } catch (Exception ignored) {}
        }
        super.onDestroy();
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) return;
        SharedPreferences sp = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!sp.getBoolean(KEY_SOUNDBOX_ON, false)) return;

        String pkg = sbn.getPackageName();
        if (pkg == null || pkg.equals(getPackageName())) return;
        String pkgLow = pkg.toLowerCase(Locale.ROOT);
        boolean allowedPkg = PAYMENT_PACKAGES.contains(pkg)
            || pkgLow.contains("bank") || pkgLow.contains("upi") || pkgLow.contains("pay") || pkgLow.contains("sms");
        if (!allowedPkg) return;

        Notification n = sbn.getNotification();
        if (n == null || n.extras == null) return;
        Bundle ex = n.extras;
        CharSequence titleCs = ex.getCharSequence(Notification.EXTRA_TITLE);
        CharSequence textCs = ex.getCharSequence(Notification.EXTRA_TEXT);
        CharSequence bigCs = ex.getCharSequence(Notification.EXTRA_BIG_TEXT);
        String title = titleCs == null ? "" : titleCs.toString();
        String body = (bigCs != null && bigCs.length() > 0) ? bigCs.toString() : (textCs == null ? "" : textCs.toString());

        PaymentParser.ParsedPayment pay = PaymentParser.parseIncomingUpi(title, body);
        if (pay == null) return;

        // Deduplicate identical alerts within 10s
        String sig = pay.amount + "|" + pay.sender + "|" + pkg;
        long now = System.currentTimeMillis();
        if (sig.equals(lastSignature) && (now - lastSpokenMs) < 10_000L) return;
        lastSignature = sig;
        lastSpokenMs = now;

        UltronDbHelper db = new UltronDbHelper(this);
        try {
            db.addPayment(pay.amount, pay.sender, pkg, title + " — " + body);
            db.logAudit("SOUNDBOX", "upi_received", PaymentParser.formatInr(pay.amount) + " from " + pay.sender, "NotificationListener", "ok");
        } finally {
            db.close();
        }

        if (ttsReady && tts != null) {
            String spoken = "Received " + PaymentParser.formatInr(pay.amount) + " from " + pay.sender + ", Boss.";
            tts.speak(spoken, TextToSpeech.QUEUE_ADD, null, "pay_" + now);
        }
    }
}
