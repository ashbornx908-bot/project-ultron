package com.projectultron.assistant;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Live Trending Topics Researcher & Deterministic YouTube Packaging Analyzer (v4.0.0).
 * - Fetches live Google Trends Daily RSS (default geo=IN, customizable) wrapped in <external_data> tags.
 * - Scores Title CTR, Description SEO, Tags Coverage, and Duration/Format Fit (0-100).
 * - Pure stdlib Java so it compiles and unit-tests cleanly anywhere.
 */
public final class YouTubeAnalyzer {
    private static final Set<String> POWER_WORDS = new HashSet<>(Arrays.asList(
        "how", "why", "secret", "best", "top", "ultimate", "guide", "tested", "real",
        "truth", "mistakes", "fast", "free", "easy", "new", "vs", "explained", "hack",
        "build", "stop", "never", "proven", "complete", "2026", "2025", "ai", "shorts"
    ));

    private YouTubeAnalyzer() {}

    /** Fetch real public Google Trends Daily RSS items for a country code (e.g. IN, US, GB). */
    public static String fetchGoogleTrendsJson(String geo) {
        String code = (geo == null || geo.trim().isEmpty()) ? "IN" : geo.trim().toUpperCase(Locale.ROOT);
        if (!code.matches("^[A-Z]{2}$")) code = "IN";
        try {
            String urlStr = "https://trends.google.com/trending/rss?geo=" + code;
            HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", "ProjectUltronAndroid/4.0");
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(10000);

            BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder xml = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) xml.append(line).append('\n');
            br.close();

            JSONArray items = new JSONArray();
            Matcher itemM = Pattern.compile("<item>([\\s\\S]*?)</item>").matcher(xml.toString());
            int count = 0;
            while (itemM.find() && count < 15) {
                String block = itemM.group(1);
                String title = extractTag(block, "title");
                String traffic = extractTag(block, "ht:approx_traffic");
                String pubDate = extractTag(block, "pubDate");
                if (!title.isEmpty()) {
                    items.put(new JSONObject()
                        .put("rank", count + 1)
                        .put("topic", SafetyGate.redactSecrets(unescapeXml(title)))
                        .put("traffic", traffic.isEmpty() ? "trending" : traffic)
                        .put("published", pubDate));
                    count++;
                }
            }
            return new JSONObject()
                .put("ok", true)
                .put("geo", code)
                .put("source", "Google Trends Daily RSS")
                .put("count", items.length())
                .put("topics", items)
                .toString();
        } catch (Exception e) {
            try {
                return new JSONObject()
                    .put("ok", false)
                    .put("geo", code)
                    .put("error", "Could not reach Google Trends RSS: " + e.getMessage())
                    .toString();
            } catch (Exception ignored) {
                return "{\"ok\":false}";
            }
        }
    }

    /**
     * Live YouTube Search Autocomplete Keyword Miner (v6.0.0).
     * Queries public YouTube suggest endpoint to see what viewers actually search right now.
     */
    public static String fetchYouTubeSuggestionsJson(String query, String geo) {
        String q = query == null ? "" : query.trim();
        String gl = (geo == null || geo.trim().isEmpty()) ? "IN" : geo.trim().toUpperCase(Locale.ROOT);
        if (q.isEmpty()) return "{\"ok\":false,\"error\":\"Enter a niche or keyword first.\"}";
        try {
            String enc = java.net.URLEncoder.encode(q, "UTF-8");
            String urlStr = "https://suggestqueries.google.com/complete/search?client=firefox&ds=yt&hl=en&gl=" + gl + "&q=" + enc;
            HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", "ProjectUltronAndroid/6.0");
            conn.setConnectTimeout(7000);
            conn.setReadTimeout(8000);

            BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String ln;
            while ((ln = br.readLine()) != null) sb.append(ln);
            br.close();

            JSONArray root = new JSONArray(sb.toString());
            JSONArray suggs = root.length() > 1 ? root.getJSONArray(1) : new JSONArray();
            return new JSONObject()
                .put("ok", true)
                .put("query", q)
                .put("geo", gl)
                .put("source", "YouTube Search Autocomplete")
                .put("keywords", suggs)
                .toString();
        } catch (Exception e) {
            try {
                return new JSONObject().put("ok", false).put("error", e.getMessage()).toString();
            } catch (Exception ignored) { return "{\"ok\":false}"; }
        }
    }

    private static String extractTag(String block, String tag) {
        Matcher m = Pattern.compile("<" + Pattern.quote(tag) + "[^>]*>([\\s\\S]*?)</" + Pattern.quote(tag) + ">").matcher(block);
        if (!m.find()) return "";
        String val = m.group(1).trim();
        if (val.startsWith("<![CDATA[") && val.endsWith("]]>")) {
            val = val.substring(9, val.length() - 3).trim();
        }
        return val;
    }

    private static String unescapeXml(String s) {
        return s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'");
    }

    /**
     * Heuristic YouTube Algorithm & Packaging Scorecard (0-100).
     * Transparent breakdown: Title CTR (35), Description SEO (25), Tags (20), Format/Retention Fit (20).
     */
    public static JSONObject analyzeVideoPackaging(
        String title,
        String description,
        String tagsCsv,
        double durationSec,
        boolean isShort
    ) throws Exception {
        String t = title == null ? "" : title.trim();
        String d = description == null ? "" : description.trim();
        String tagsRaw = tagsCsv == null ? "" : tagsCsv.trim();
        JSONArray tips = new JSONArray();

        // 1. Title CTR (max 35)
        int titleScore = 0;
        int tLen = t.length();
        if (tLen >= 35 && tLen <= 68) {
            titleScore += 15;
        } else if (tLen >= 20 && tLen <= 85) {
            titleScore += 9;
            tips.put("Aim for a title length between 35–68 characters so it doesn't truncate on mobile.");
        } else {
            titleScore += 4;
            tips.put("Title is too short or too long (" + tLen + " chars). Target 45–65 characters.");
        }
        if (Pattern.compile("\\d").matcher(t).find()) titleScore += 5;
        else tips.put("Consider adding a specific number/year (e.g., '5 Tips', '2026') to lift CTR.");

        int powerHits = 0;
        for (String w : t.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (POWER_WORDS.contains(w)) powerHits++;
        }
        if (powerHits >= 1) titleScore += Math.min(10, powerHits * 5);
        else tips.put("Add a curiosity/value word (e.g., 'How', 'Best', 'Tested', 'Truth', 'Guide').");

        boolean shouty = tLen > 8 && t.equals(t.toUpperCase(Locale.ROOT));
        if (!shouty && !t.isEmpty()) titleScore += 5;
        else if (shouty) tips.put("Avoid ALL CAPS titles; use Title Case with 1–2 emphasized words.");

        // 2. Description SEO (max 25)
        int descScore = 0;
        if (d.length() >= 150) descScore += 10;
        else if (d.length() >= 50) { descScore += 5; tips.put("Expand description past 150 chars with a strong first-2-lines hook."); }
        else tips.put("Description is very brief — write at least 150 chars summarizing the viewer payoff.");

        if (d.contains("#")) descScore += 5;
        else tips.put("Add 2–3 relevant #hashtags at the end of your description.");

        if (d.contains("0:00") || d.toLowerCase(Locale.ROOT).contains("chapter") || isShort) descScore += 5;
        else tips.put("Add YouTube Chapters starting at 0:00 for long-form watch-time & search indexing.");

        String[] titleWords = t.toLowerCase(Locale.ROOT).split("[^a-z0-9]+");
        String dLow = d.toLowerCase(Locale.ROOT);
        int matched = 0;
        for (String w : titleWords) {
            if (w.length() >= 4 && dLow.contains(w)) matched++;
        }
        if (matched >= 2 || (titleWords.length == 1 && matched == 1)) descScore += 5;
        else tips.put("Repeat your main title keywords naturally in the first 150 characters of the description.");

        // 3. Tags Coverage (max 20)
        int tagScore = 0;
        String[] tags = tagsRaw.isEmpty() ? new String[0] : tagsRaw.split(",");
        int validTags = 0, longTail = 0;
        for (String raw : tags) {
            String tg = raw.trim();
            if (!tg.isEmpty()) {
                validTags++;
                if (tg.contains(" ")) longTail++;
            }
        }
        if (validTags >= 8) tagScore += 12;
        else if (validTags >= 4) { tagScore += 7; tips.put("Add 8–15 focused tags including close phrasing variations."); }
        else tips.put("Include at least 8 relevant tags (mix broad + specific long-tail phrases).");

        if (longTail >= 3) tagScore += 8;
        else if (longTail >= 1) { tagScore += 4; tips.put("Include 3+ multi-word long-tail search tags (e.g., 'android ai app tutorial')."); }

        // 4. Format & Retention Fit (max 20)
        int formatScore = 10;
        if (isShort) {
            if (durationSec >= 15 && durationSec <= 59) formatScore = 20;
            else if (durationSec > 0 && durationSec <= 180) { formatScore = 14; tips.put("Classic Shorts perform strongest at 20–55s with a <2s visual hook."); }
            else tips.put("Verify Shorts duration (aim for 20–55 seconds).");
        } else {
            if (durationSec >= 480 && durationSec <= 1080) formatScore = 20;
            else if (durationSec >= 180) { formatScore = 15; tips.put("Long-form sweet spot is often 8–18 min (enables mid-rolls if monetized)."); }
            else if (durationSec > 0) tips.put("Videos under 3 min compete with Shorts — consider tightening into a Short or expanding depth.");
        }

        int total = Math.max(0, Math.min(100, titleScore + descScore + tagScore + formatScore));
        String grade = total >= 85 ? "A" : (total >= 70 ? "B" : (total >= 55 ? "C" : "D"));

        return new JSONObject()
            .put("total_score", total)
            .put("grade", grade)
            .put("title_ctr_score", titleScore)
            .put("title_ctr_max", 35)
            .put("description_seo_score", descScore)
            .put("description_seo_max", 25)
            .put("tags_score", tagScore)
            .put("tags_max", 20)
            .put("format_fit_score", formatScore)
            .put("format_fit_max", 20)
            .put("tips", tips)
            .put("note", "Heuristic packaging score (not private YouTube Studio analytics or guaranteed reach).");
    }
}
