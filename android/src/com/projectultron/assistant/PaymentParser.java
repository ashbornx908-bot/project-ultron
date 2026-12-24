package com.projectultron.assistant;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java deterministic parsers for Blueprint #2 (UPI Payment Soundbox)
 * and Blueprint #5 (No-API Price & Web Watch), v6.3.0.
 * Strictly ignores OTP/verification/password notifications for safety.
 */
public final class PaymentParser {
    private static final Pattern OTP_BLOCK = Pattern.compile(
        "\\b(otp|one[\\s-]?time\\s*password|verification\\s*code|cvv|pin\\s+is|login\\s+code)\\b",
        Pattern.CASE_INSENSITIVE
    );
    private static final Pattern CREDIT_HINT = Pattern.compile(
        "\\b(received|credited|paid\\s+you|sent\\s+you|deposited|payment\\s+received)\\b",
        Pattern.CASE_INSENSITIVE
    );
    private static final Pattern AMOUNT_RE = Pattern.compile(
        "(?:₹|rs\\.?|inr)\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)",
        Pattern.CASE_INSENSITIVE
    );
    private static final Pattern SENDER_FROM = Pattern.compile(
        "\\bfrom\\s+([A-Za-z][A-Za-z0-9\\s.&'-]{1,28}?)(?:\\s+(?:on|via|to|for|using|ref|upi)\\b|[.,!]|$)",
        Pattern.CASE_INSENSITIVE
    );
    private static final Pattern SENDER_PAID = Pattern.compile(
        "^([A-Za-z][A-Za-z0-9\\s.&'-]{1,28}?)\\s+(?:paid|sent)\\s+(?:you|₹|rs|inr)",
        Pattern.CASE_INSENSITIVE
    );

    private PaymentParser() {}

    public static final class ParsedPayment {
        public final double amount;
        public final String sender;
        public ParsedPayment(double amount, String sender) {
            this.amount = amount;
            this.sender = sender;
        }
    }

    /** Parse an incoming UPI/payment notification text. Returns null for OTPs, debits, or unrelated alerts. */
    public static ParsedPayment parseIncomingUpi(String title, String body) {
        String combined = ((title == null ? "" : title) + " " + (body == null ? "" : body)).trim();
        if (combined.isEmpty()) return null;
        if (OTP_BLOCK.matcher(combined).find()) return null;
        if (!CREDIT_HINT.matcher(combined).find()) return null;

        Matcher amtM = AMOUNT_RE.matcher(combined);
        if (!amtM.find()) return null;
        double amount;
        try {
            amount = Double.parseDouble(amtM.group(1).replace(",", ""));
        } catch (Exception e) {
            return null;
        }
        if (amount <= 0.0 || amount > 10_000_000.0) return null;

        String sender = "sender";
        Matcher m1 = SENDER_FROM.matcher(combined);
        if (m1.find()) sender = m1.group(1).trim();
        else {
            Matcher m2 = SENDER_PAID.matcher(title == null ? "" : title.trim());
            if (m2.find()) sender = m2.group(1).trim();
        }
        return new ParsedPayment(amount, sender);
    }

    /** Extract the lowest plausible INR/USD price number from a web page HTML/text snippet. */
    public static double extractLowestPrice(String html) {
        if (html == null || html.isEmpty()) return -1.0;
        String stripped = html.replaceAll("<script[\\s\\S]*?</script>", " ")
            .replaceAll("<style[\\s\\S]*?</style>", " ")
            .replaceAll("<[^>]+>", " ");
        Matcher m = Pattern.compile("(?:₹|rs\\.?|inr|\\$)\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)", Pattern.CASE_INSENSITIVE).matcher(stripped);
        double best = -1.0;
        int checked = 0;
        while (m.find() && checked < 60) {
            checked++;
            try {
                double val = Double.parseDouble(m.group(1).replace(",", ""));
                if (val >= 1.0 && val <= 5_000_000.0 && (best < 0 || val < best)) {
                    best = val;
                }
            } catch (Exception ignored) {}
        }
        return best;
    }

    public static String formatInr(double amount) {
        if (Math.abs(amount - Math.rint(amount)) < 0.01) {
            return String.format(Locale.US, "₹%.0f", amount);
        }
        return String.format(Locale.US, "₹%.2f", amount);
    }
}
