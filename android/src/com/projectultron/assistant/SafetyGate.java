package com.projectultron.assistant;

import java.util.regex.Pattern;

/**
 * Deterministic security controls ported from core/safety.py (SEC-01..SEC-08).
 */
public final class SafetyGate {
    private static final Pattern[] BLOCKED_SHELL = new Pattern[]{
        Pattern.compile("\\brm\\s+(-[a-zA-Z]*r[a-zA-Z]*f|-[a-zA-Z]*f[a-zA-Z]*r)\\b", Pattern.CASE_INSENSITIVE),
        Pattern.compile("\\brm\\s+-rf\\b", Pattern.CASE_INSENSITIVE),
        Pattern.compile("\\bmkfs(\\.\\w+)?\\b", Pattern.CASE_INSENSITIVE),
        Pattern.compile("\\bdd\\s+if=", Pattern.CASE_INSENSITIVE),
        Pattern.compile("\\bcurl\\b.*\\|\\s*(ba)?sh\\b", Pattern.CASE_INSENSITIVE),
        Pattern.compile("\\bwget\\b.*\\|\\s*(ba)?sh\\b", Pattern.CASE_INSENSITIVE),
        Pattern.compile("\\bsudo\\b", Pattern.CASE_INSENSITIVE),
    };

    private static final Pattern[] SECRET_PATTERNS = new Pattern[]{
        Pattern.compile("AIza[0-9A-Za-z\\-_]{20,}"),
        Pattern.compile("sk-[0-9A-Za-z\\-_]{16,}"),
        Pattern.compile("ghp_[0-9A-Za-z]{20,}"),
    };

    private SafetyGate() {}

    public static boolean isDangerousCommand(String cmd) {
        if (cmd == null) return false;
        for (Pattern p : BLOCKED_SHELL) {
            if (p.matcher(cmd).find()) return true;
        }
        return false;
    }

    public static boolean containsSecret(String text) {
        if (text == null || text.isEmpty()) return false;
        for (Pattern p : SECRET_PATTERNS) {
            if (p.matcher(text).find()) return true;
        }
        return false;
    }

    public static String redactSecrets(String text) {
        if (text == null || text.isEmpty()) return "";
        String out = text;
        for (Pattern p : SECRET_PATTERNS) {
            out = p.matcher(out).replaceAll("[REDACTED]");
        }
        return out;
    }

    public static String wrapUntrustedData(String text, String source) {
        String safe = redactSecrets(text).replaceAll("(?i)</?\\s*external_data[^>]*>", "[escaped-tag]");
        return "<external_data source=\"" + source + "\" trust=\"untrusted\">\n" + safe + "\n</external_data>";
    }
}
