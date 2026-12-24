package com.projectultron.assistant;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import org.json.JSONArray;
import org.json.JSONObject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Native SQLite database v3 implementing the Project Ultron blueprint schema:
 * - memories (with 128-dim local word + char-trigram cosine-similarity embeddings)
 * - facts (subject, relation, object triples)
 * - audit_log (append-only via SQLite triggers)
 * - reminders (persistent queue synced with AlarmManager OS notifications)
 */
public class UltronDbHelper extends SQLiteOpenHelper {
    private static final String DB_NAME = "ultron_local.db";
    private static final int DB_VERSION = 4;
    private static final int EMBED_DIM = 128;

    public UltronDbHelper(Context ctx) {
        super(ctx, DB_NAME, null, DB_VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS memories (" +
            "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
            "content TEXT NOT NULL, " +
            "category TEXT DEFAULT 'general', " +
            "embedding TEXT, " +
            "importance REAL DEFAULT 0.6, " +
            "created_at REAL NOT NULL)"
        );
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS facts (" +
            "subject TEXT NOT NULL, " +
            "relation TEXT NOT NULL, " +
            "object TEXT NOT NULL, " +
            "updated_at REAL NOT NULL, " +
            "PRIMARY KEY (subject, relation))"
        );
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS audit_log (" +
            "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
            "agent_id TEXT NOT NULL, " +
            "tool_name TEXT NOT NULL, " +
            "args_summary TEXT, " +
            "approved_by TEXT NOT NULL, " +
            "status TEXT NOT NULL, " +
            "created_at REAL NOT NULL)"
        );
        db.execSQL(
            "CREATE TRIGGER IF NOT EXISTS prevent_audit_update " +
            "BEFORE UPDATE ON audit_log BEGIN " +
            "SELECT RAISE(ABORT, 'audit_log is append-only'); END"
        );
        db.execSQL(
            "CREATE TRIGGER IF NOT EXISTS prevent_audit_delete " +
            "BEFORE DELETE ON audit_log BEGIN " +
            "SELECT RAISE(ABORT, 'audit_log is append-only'); END"
        );
        createRemindersTable(db);
        createAutomationV4Tables(db);
    }

    private void createRemindersTable(SQLiteDatabase db) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS reminders (" +
            "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
            "text TEXT NOT NULL, " +
            "due_at_ms INTEGER NOT NULL, " +
            "fired INTEGER DEFAULT 0, " +
            "created_at_ms INTEGER NOT NULL)"
        );
    }

    private void createAutomationV4Tables(SQLiteDatabase db) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS payments (" +
            "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
            "amount REAL NOT NULL, " +
            "sender TEXT, " +
            "app_pkg TEXT, " +
            "raw_summary TEXT, " +
            "created_at_ms INTEGER NOT NULL)"
        );
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS web_watches (" +
            "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
            "label TEXT NOT NULL, " +
            "url TEXT NOT NULL, " +
            "target_price REAL DEFAULT 0, " +
            "keyword TEXT, " +
            "last_price REAL DEFAULT -1, " +
            "last_checked_ms INTEGER DEFAULT 0, " +
            "active INTEGER DEFAULT 1)"
        );
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS workflows (" +
            "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
            "name TEXT NOT NULL, " +
            "action_json TEXT NOT NULL, " +
            "created_at_ms INTEGER NOT NULL)"
        );
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldV, int newV) {
        if (oldV < 2) createRemindersTable(db);
        if (oldV < 3) {
            try {
                db.execSQL("ALTER TABLE memories ADD COLUMN embedding TEXT");
            } catch (Exception ignored) {}
        }
        if (oldV < 4) createAutomationV4Tables(db);
    }

    /** 128-dim word + character-trigram SHA-256 feature-hashing embedding (handles bike/biking, code/coding). */
    public static double[] computeEmbedding(String text) {
        double[] vec = new double[EMBED_DIM];
        if (text == null || text.trim().isEmpty()) return vec;
        String[] tokens = text.toLowerCase(Locale.ROOT).split("[^a-z0-9_]+");
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (String tok : tokens) {
                if (tok.isEmpty()) continue;
                hashInto(md, vec, "w:" + tok, 1.5);
                if (tok.length() >= 4) {
                    for (int i = 0; i + 3 <= tok.length(); i++) {
                        hashInto(md, vec, "g:" + tok.substring(i, i + 3), 0.6);
                    }
                }
            }
        } catch (Exception ignored) {}
        double sumSq = 0.0;
        for (double v : vec) sumSq += v * v;
        double norm = Math.sqrt(sumSq);
        if (norm > 0.0) {
            for (int i = 0; i < EMBED_DIM; i++) vec[i] /= norm;
        }
        return vec;
    }

    private static void hashInto(MessageDigest md, double[] vec, String feature, double weight) {
        byte[] d = md.digest(feature.getBytes(StandardCharsets.UTF_8));
        int idx = (((d[0] & 0xFF) << 8) | (d[1] & 0xFF)) % EMBED_DIM;
        double sign = ((d[2] & 1) == 0) ? 1.0 : -1.0;
        vec[idx] += sign * weight;
    }

    public static double cosineSimilarity(double[] a, double[] b) {
        if (a == null || b == null || a.length != b.length) return 0.0;
        double dot = 0.0, na = 0.0, nb = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        if (na == 0.0 || nb == 0.0) return 0.0;
        return dot / (Math.sqrt(na) * Math.sqrt(nb));
    }

    private static String encodeVec(double[] v) {
        JSONArray a = new JSONArray();
        try { for (double x : v) a.put(x); } catch (Exception ignored) {}
        return a.toString();
    }

    private static double[] decodeVec(String s) {
        if (s == null || s.isEmpty()) return null;
        try {
            JSONArray a = new JSONArray(s);
            double[] v = new double[a.length()];
            for (int i = 0; i < a.length(); i++) v[i] = a.getDouble(i);
            return v;
        } catch (Exception e) { return null; }
    }

    public long addMemory(String content, String category, double importance) {
        if (SafetyGate.containsSecret(content)) {
            throw new IllegalArgumentException("Blocked: refusing to store API key or secret in memory.");
        }
        String clean = SafetyGate.redactSecrets(content.trim());
        ContentValues cv = new ContentValues();
        cv.put("content", clean);
        cv.put("category", category == null || category.isEmpty() ? "general" : category);
        cv.put("embedding", encodeVec(computeEmbedding(clean)));
        cv.put("importance", importance);
        cv.put("created_at", System.currentTimeMillis() / 1000.0);
        return getWritableDatabase().insert("memories", null, cv);
    }

    public boolean forgetMemory(long id) {
        return getWritableDatabase().delete("memories", "id=?", new String[]{String.valueOf(id)}) > 0;
    }

    public boolean updateMemory(long id, String newContent) {
        if (SafetyGate.containsSecret(newContent)) {
            throw new IllegalArgumentException("Blocked: refusing to store API key or secret in memory.");
        }
        String clean = SafetyGate.redactSecrets(newContent.trim());
        ContentValues cv = new ContentValues();
        cv.put("content", clean);
        cv.put("embedding", encodeVec(computeEmbedding(clean)));
        return getWritableDatabase().update("memories", cv, "id=?", new String[]{String.valueOf(id)}) > 0;
    }

    public void rememberFact(String subject, String relation, String obj) {
        if (SafetyGate.containsSecret(obj)) {
            throw new IllegalArgumentException("Blocked: refusing to store secret in facts.");
        }
        ContentValues cv = new ContentValues();
        cv.put("subject", subject.trim().toLowerCase(Locale.ROOT));
        cv.put("relation", relation.trim().toLowerCase(Locale.ROOT));
        cv.put("object", SafetyGate.redactSecrets(obj.trim()));
        cv.put("updated_at", System.currentTimeMillis() / 1000.0);
        getWritableDatabase().insertWithOnConflict("facts", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }

    public String recallFact(String subject) {
        Cursor c = getReadableDatabase().rawQuery(
            "SELECT object FROM facts WHERE subject=? ORDER BY updated_at DESC LIMIT 1",
            new String[]{subject.trim().toLowerCase(Locale.ROOT)}
        );
        try { return c.moveToFirst() ? c.getString(0) : null; }
        finally { c.close(); }
    }

    /** Semantic cosine similarity + lexical boost RAG search (Blueprint Part 6). */
    public JSONArray searchMemoriesJson(String query, int topK) {
        double[] qVec = computeEmbedding(query);
        String[] qTokens = (query == null ? "" : query.toLowerCase(Locale.ROOT)).split("[^a-z0-9_]+");
        List<JSONObject> scored = new ArrayList<>();
        Cursor c = getReadableDatabase().rawQuery(
            "SELECT id, content, category, embedding, importance FROM memories", null
        );
        try {
            while (c.moveToNext()) {
                String content = c.getString(1);
                double[] emb = decodeVec(c.getString(3));
                if (emb == null) emb = computeEmbedding(content);
                double sim = cosineSimilarity(qVec, emb);
                String cl = content.toLowerCase(Locale.ROOT);
                int hits = 0, valid = 0;
                for (String qt : qTokens) {
                    if (qt.length() >= 3) { valid++; if (cl.contains(qt)) hits++; }
                }
                double boost = valid > 0 ? ((double) hits / valid) : 0.0;
                double score = 0.72 * sim + 0.28 * boost;
                JSONObject o = new JSONObject();
                o.put("id", c.getLong(0));
                o.put("content", content);
                o.put("category", c.getString(2));
                o.put("score", Math.round(score * 1000.0) / 1000.0);
                scored.add(o);
            }
        } catch (Exception ignored) {
        } finally { c.close(); }

        Collections.sort(scored, (a, b) -> Double.compare(b.optDouble("score", 0), a.optDouble("score", 0)));
        JSONArray out = new JSONArray();
        for (int i = 0; i < Math.min(topK, scored.size()); i++) out.put(scored.get(i));
        return out;
    }

    public String searchContext(String query, int limit) {
        JSONArray hits = searchMemoriesJson(query, limit);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < hits.length(); i++) {
            JSONObject h = hits.optJSONObject(i);
            if (h != null && h.optDouble("score", 0) >= 0.15) {
                sb.append("- ").append(h.optString("content")).append("\n");
            }
        }
        return sb.toString().trim();
    }

    public long addReminder(String text, long dueAtMs) {
        if (SafetyGate.containsSecret(text)) {
            throw new IllegalArgumentException("Refusing to store secret in reminder.");
        }
        ContentValues cv = new ContentValues();
        cv.put("text", SafetyGate.redactSecrets(text.trim()));
        cv.put("due_at_ms", dueAtMs);
        cv.put("fired", 0);
        cv.put("created_at_ms", System.currentTimeMillis());
        return getWritableDatabase().insert("reminders", null, cv);
    }

    public void markReminderFired(long id) {
        ContentValues cv = new ContentValues();
        cv.put("fired", 1);
        getWritableDatabase().update("reminders", cv, "id=?", new String[]{String.valueOf(id)});
    }

    public boolean deleteReminder(long id) {
        return getWritableDatabase().delete("reminders", "id=?", new String[]{String.valueOf(id)}) > 0;
    }

    public boolean updateReminder(long id, String newText) {
        if (SafetyGate.containsSecret(newText)) {
            throw new IllegalArgumentException("Refusing to store secret in reminder.");
        }
        ContentValues cv = new ContentValues();
        cv.put("text", SafetyGate.redactSecrets(newText.trim()));
        return getWritableDatabase().update("reminders", cv, "id=?", new String[]{String.valueOf(id)}) > 0;
    }

    public JSONArray popDueReminders() {
        long now = System.currentTimeMillis();
        JSONArray due = new JSONArray();
        Cursor c = getWritableDatabase().rawQuery(
            "SELECT id, text, due_at_ms FROM reminders WHERE fired=0 AND due_at_ms <= ? ORDER BY due_at_ms ASC",
            new String[]{String.valueOf(now)}
        );
        try {
            while (c.moveToNext()) {
                long id = c.getLong(0);
                due.put(new JSONObject().put("id", id).put("text", c.getString(1)).put("due_at_ms", c.getLong(2)));
                markReminderFired(id);
            }
        } catch (Exception ignored) {
        } finally { c.close(); }
        return due;
    }

    public JSONArray listRemindersJson() {
        JSONArray arr = new JSONArray();
        Cursor c = getReadableDatabase().rawQuery(
            "SELECT id, text, due_at_ms, fired FROM reminders ORDER BY fired ASC, due_at_ms ASC LIMIT 50", null
        );
        try {
            while (c.moveToNext()) {
                arr.put(new JSONObject()
                    .put("id", c.getLong(0))
                    .put("text", c.getString(1))
                    .put("due_at_ms", c.getLong(2))
                    .put("fired", c.getInt(3) == 1));
            }
        } catch (Exception ignored) {
        } finally { c.close(); }
        return arr;
    }

    public JSONArray listMemoriesJson(int limit) {
        JSONArray arr = new JSONArray();
        Cursor c = getReadableDatabase().rawQuery(
            "SELECT id, content, category, importance, created_at FROM memories ORDER BY id DESC LIMIT ?",
            new String[]{String.valueOf(limit)}
        );
        try {
            while (c.moveToNext()) {
                arr.put(new JSONObject()
                    .put("id", c.getLong(0))
                    .put("content", c.getString(1))
                    .put("category", c.getString(2))
                    .put("importance", c.getDouble(3))
                    .put("created_at", c.getDouble(4)));
            }
        } catch (Exception ignored) {
        } finally { c.close(); }
        return arr;
    }

    public JSONArray listFactsJson() {
        JSONArray arr = new JSONArray();
        Cursor c = getReadableDatabase().rawQuery(
            "SELECT subject, relation, object FROM facts ORDER BY updated_at DESC LIMIT 500", null
        );
        try {
            while (c.moveToNext()) {
                arr.put(new JSONObject()
                    .put("subject", c.getString(0))
                    .put("relation", c.getString(1))
                    .put("object", c.getString(2)));
            }
        } catch (Exception ignored) {
        } finally { c.close(); }
        return arr;
    }

    public JSONArray listMemoriesByWorkspace(String workspace, int limit) {
        if (workspace == null || workspace.trim().isEmpty() || "all".equalsIgnoreCase(workspace.trim())) {
            return listMemoriesJson(limit);
        }
        JSONArray arr = new JSONArray();
        Cursor c = getReadableDatabase().rawQuery(
            "SELECT id, content, category, importance, created_at FROM memories WHERE lower(category)=? ORDER BY id DESC LIMIT ?",
            new String[]{workspace.trim().toLowerCase(Locale.ROOT), String.valueOf(limit)}
        );
        try {
            while (c.moveToNext()) {
                arr.put(new JSONObject()
                    .put("id", c.getLong(0))
                    .put("content", c.getString(1))
                    .put("category", c.getString(2))
                    .put("importance", c.getDouble(3))
                    .put("created_at", c.getDouble(4)));
            }
        } catch (Exception ignored) {
        } finally { c.close(); }
        return arr;
    }

    /** Blueprint Part 6: Compress older non-digest memories into a concise digest fact. */
    public String compressMemories(int keepRecent) {
        List<Long> ids = new ArrayList<>();
        List<String> snippets = new ArrayList<>();
        Cursor c = getReadableDatabase().rawQuery(
            "SELECT id, content FROM memories WHERE category != 'digest' ORDER BY id ASC", null
        );
        try {
            while (c.moveToNext()) {
                ids.add(c.getLong(0));
                snippets.add(c.getString(1));
            }
        } finally { c.close(); }

        if (ids.size() <= keepRecent) {
            return "Nothing to compress yet (" + ids.size() + " memories <= " + keepRecent + ").";
        }
        int cut = ids.size() - keepRecent;
        StringBuilder sb = new StringBuilder("Compressed digest: ");
        int start = Math.max(0, cut - 5);
        for (int i = start; i < cut; i++) {
            String s = snippets.get(i);
            if (s.length() > 60) s = s.substring(0, 60) + "...";
            if (i > start) sb.append(" | ");
            sb.append(s);
        }
        addMemory(sb.toString(), "digest", 0.9);
        SQLiteDatabase db = getWritableDatabase();
        for (int i = 0; i < cut; i++) {
            db.delete("memories", "id=?", new String[]{String.valueOf(ids.get(i))});
        }
        return "Compressed " + cut + " old memories into 1 digest.";
    }

    /** Returns old non-digest memories (ids + texts) eligible for AI semantic compression. */
    public JSONObject getOldMemoriesForAiCompress(int keepRecent) throws Exception {
        List<Long> ids = new ArrayList<>();
        List<String> texts = new ArrayList<>();
        Cursor c = getReadableDatabase().rawQuery(
            "SELECT id, content FROM memories WHERE category != 'digest' ORDER BY id ASC", null
        );
        try {
            while (c.moveToNext()) {
                ids.add(c.getLong(0));
                texts.add(c.getString(1));
            }
        } finally { c.close(); }

        JSONArray idArr = new JSONArray();
        JSONArray txtArr = new JSONArray();
        int cut = Math.max(0, ids.size() - keepRecent);
        for (int i = 0; i < cut; i++) {
            idArr.put(ids.get(i));
            txtArr.put(texts.get(i));
        }
        return new JSONObject()
            .put("total", ids.size())
            .put("cut", cut)
            .put("ids", idArr)
            .put("texts", txtArr);
    }

    /** Replace the specified memory IDs with a single high-importance AI digest memory. */
    public String replaceOldWithAiDigest(JSONArray ids, String digestText) {
        if (ids == null || ids.length() == 0) return "Nothing to compress.";
        String clean = (digestText == null || digestText.trim().isEmpty())
            ? "Compressed digest."
            : SafetyGate.redactSecrets(digestText.trim());
        addMemory(clean, "digest", 0.95);
        SQLiteDatabase db = getWritableDatabase();
        int removed = 0;
        for (int i = 0; i < ids.length(); i++) {
            long id = ids.optLong(i, -1);
            if (id > 0) removed += db.delete("memories", "id=?", new String[]{String.valueOf(id)});
        }
        return "AI-compressed " + removed + " old memories into 1 semantic digest.";
    }

    /** Returns knowledge graph nodes & edges from facts triples for Canvas visualization. */
    public JSONObject getFactsGraphJson() throws Exception {
        JSONArray facts = listFactsJson();
        JSONObject wsCounts = new JSONObject();
        Cursor c = getReadableDatabase().rawQuery(
            "SELECT category, COUNT(*) FROM memories GROUP BY category", null
        );
        try {
            while (c.moveToNext()) {
                wsCounts.put(c.getString(0), c.getInt(1));
            }
        } finally { c.close(); }
        return new JSONObject().put("facts", facts).put("workspaces", wsCounts);
    }

    public String exportBackupJson() throws Exception {
        return new JSONObject()
            .put("version", 3)
            .put("exported_at", System.currentTimeMillis() / 1000.0)
            .put("memories", listMemoriesJson(1000))
            .put("facts", listFactsJson())
            .put("reminders", listRemindersJson())
            .toString();
    }

    public String importBackupJson(String raw) throws Exception {
        JSONObject root = new JSONObject(raw);
        int memCount = 0, factCount = 0, remCount = 0;
        JSONArray mems = root.optJSONArray("memories");
        if (mems != null) {
            for (int i = 0; i < mems.length(); i++) {
                JSONObject m = mems.getJSONObject(i);
                try {
                    addMemory(m.getString("content"), m.optString("category", "restored"), m.optDouble("importance", 0.6));
                    memCount++;
                } catch (Exception ignored) {}
            }
        }
        JSONArray facts = root.optJSONArray("facts");
        if (facts != null) {
            for (int i = 0; i < facts.length(); i++) {
                JSONObject f = facts.getJSONObject(i);
                try {
                    rememberFact(f.getString("subject"), f.optString("relation", "is"), f.getString("object"));
                    factCount++;
                } catch (Exception ignored) {}
            }
        }
        JSONArray rems = root.optJSONArray("reminders");
        if (rems != null) {
            for (int i = 0; i < rems.length(); i++) {
                JSONObject r = rems.getJSONObject(i);
                if (!r.optBoolean("fired", false)) {
                    try {
                        addReminder(r.getString("text"), r.getLong("due_at_ms"));
                        remCount++;
                    } catch (Exception ignored) {}
                }
            }
        }
        return "Restored " + memCount + " memories, " + factCount + " facts, and " + remCount + " pending reminders.";
    }

    public long logAudit(String agentId, String toolName, String argsSummary, String approvedBy, String status) {
        ContentValues cv = new ContentValues();
        cv.put("agent_id", agentId);
        cv.put("tool_name", toolName);
        cv.put("args_summary", SafetyGate.redactSecrets(argsSummary == null ? "" : argsSummary));
        cv.put("approved_by", approvedBy);
        cv.put("status", status);
        cv.put("created_at", System.currentTimeMillis() / 1000.0);
        return getWritableDatabase().insert("audit_log", null, cv);
    }

    public JSONArray listAuditJson(int limit) {
        JSONArray arr = new JSONArray();
        Cursor c = getReadableDatabase().rawQuery(
            "SELECT id, agent_id, tool_name, args_summary, approved_by, status, created_at " +
            "FROM audit_log ORDER BY id DESC LIMIT ?",
            new String[]{String.valueOf(limit)}
        );
        try {
            while (c.moveToNext()) {
                arr.put(new JSONObject()
                    .put("id", c.getLong(0))
                    .put("agent_id", c.getString(1))
                    .put("tool_name", c.getString(2))
                    .put("args_summary", c.getString(3))
                    .put("approved_by", c.getString(4))
                    .put("status", c.getString(5))
                    .put("created_at", c.getDouble(6)));
            }
        } catch (Exception ignored) {
        } finally { c.close(); }
        return arr;
    }

    // ---- v6.3.0 UPI Payment Soundbox ----
    public long addPayment(double amount, String sender, String appPkg, String rawSummary) {
        ContentValues cv = new ContentValues();
        cv.put("amount", amount);
        cv.put("sender", SafetyGate.redactSecrets(sender == null ? "sender" : sender));
        cv.put("app_pkg", appPkg == null ? "" : appPkg);
        cv.put("raw_summary", SafetyGate.redactSecrets(rawSummary == null ? "" : rawSummary));
        cv.put("created_at_ms", System.currentTimeMillis());
        return getWritableDatabase().insert("payments", null, cv);
    }

    public JSONObject listPaymentsSummaryJson(int limit) {
        JSONArray items = new JSONArray();
        double todayTotal = 0.0;
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0);
        cal.set(java.util.Calendar.MINUTE, 0);
        cal.set(java.util.Calendar.SECOND, 0);
        cal.set(java.util.Calendar.MILLISECOND, 0);
        long startOfDay = cal.getTimeInMillis();

        Cursor c = getReadableDatabase().rawQuery(
            "SELECT id, amount, sender, app_pkg, created_at_ms FROM payments ORDER BY id DESC LIMIT ?",
            new String[]{String.valueOf(limit)}
        );
        try {
            while (c.moveToNext()) {
                double amt = c.getDouble(1);
                long ts = c.getLong(4);
                if (ts >= startOfDay) todayTotal += amt;
                items.put(new JSONObject()
                    .put("id", c.getLong(0))
                    .put("amount", amt)
                    .put("sender", c.getString(2))
                    .put("app_pkg", c.getString(3))
                    .put("created_at_ms", ts));
            }
        } catch (Exception ignored) {
        } finally { c.close(); }

        try {
            return new JSONObject().put("today_total", Math.round(todayTotal * 100.0) / 100.0).put("items", items);
        } catch (Exception e) { return new JSONObject(); }
    }

    // ---- v6.3.0 No-API Price & Web Watch ----
    public long addWebWatch(String label, String url, double targetPrice, String keyword) {
        ContentValues cv = new ContentValues();
        cv.put("label", SafetyGate.redactSecrets(label == null ? "Watch" : label.trim()));
        cv.put("url", url == null ? "" : url.trim());
        cv.put("target_price", targetPrice);
        cv.put("keyword", keyword == null ? "" : keyword.trim());
        cv.put("last_price", -1.0);
        cv.put("last_checked_ms", 0L);
        cv.put("active", 1);
        return getWritableDatabase().insert("web_watches", null, cv);
    }

    public boolean deleteWebWatch(long id) {
        return getWritableDatabase().delete("web_watches", "id=?", new String[]{String.valueOf(id)}) > 0;
    }

    public void updateWebWatchCheck(long id, double lastPrice) {
        ContentValues cv = new ContentValues();
        cv.put("last_price", lastPrice);
        cv.put("last_checked_ms", System.currentTimeMillis());
        getWritableDatabase().update("web_watches", cv, "id=?", new String[]{String.valueOf(id)});
    }

    public JSONArray listWebWatchesJson() {
        JSONArray arr = new JSONArray();
        Cursor c = getReadableDatabase().rawQuery(
            "SELECT id, label, url, target_price, keyword, last_price, last_checked_ms, active FROM web_watches ORDER BY id DESC LIMIT 30",
            null
        );
        try {
            while (c.moveToNext()) {
                arr.put(new JSONObject()
                    .put("id", c.getLong(0))
                    .put("label", c.getString(1))
                    .put("url", c.getString(2))
                    .put("target_price", c.getDouble(3))
                    .put("keyword", c.getString(4))
                    .put("last_price", c.getDouble(5))
                    .put("last_checked_ms", c.getLong(6))
                    .put("active", c.getInt(7) == 1));
            }
        } catch (Exception ignored) {
        } finally { c.close(); }
        return arr;
    }

    // ---- v6.3.0 Deterministic 1-Tap Workflows ----
    public long addWorkflow(String name, String actionJson) {
        ContentValues cv = new ContentValues();
        cv.put("name", SafetyGate.redactSecrets(name == null ? "Workflow" : name.trim()));
        cv.put("action_json", actionJson == null ? "{}" : actionJson);
        cv.put("created_at_ms", System.currentTimeMillis());
        return getWritableDatabase().insert("workflows", null, cv);
    }

    public boolean deleteWorkflow(long id) {
        return getWritableDatabase().delete("workflows", "id=?", new String[]{String.valueOf(id)}) > 0;
    }

    public JSONArray listWorkflowsJson() {
        JSONArray arr = new JSONArray();
        Cursor c = getReadableDatabase().rawQuery(
            "SELECT id, name, action_json, created_at_ms FROM workflows ORDER BY id DESC LIMIT 25", null
        );
        try {
            while (c.moveToNext()) {
                arr.put(new JSONObject()
                    .put("id", c.getLong(0))
                    .put("name", c.getString(1))
                    .put("action_json", c.getString(2))
                    .put("created_at_ms", c.getLong(3)));
            }
        } catch (Exception ignored) {
        } finally { c.close(); }
        return arr;
    }
}
