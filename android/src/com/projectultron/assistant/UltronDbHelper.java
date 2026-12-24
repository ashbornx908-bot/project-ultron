package com.projectultron.assistant;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Native SQLite database implementing the exact Project Ultron blueprint schema:
 * - memories (id, content, category, importance, created_at)
 * - facts (subject, relation, object, updated_at)
 * - audit_log (append-only via SQLite triggers)
 * - reminders (persistent automation queue, v2.0.0)
 */
public class UltronDbHelper extends SQLiteOpenHelper {
    private static final String DB_NAME = "ultron_local.db";
    private static final int DB_VERSION = 2;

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

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldV, int newV) {
        if (oldV < 2) {
            createRemindersTable(db);
        }
    }

    public long addMemory(String content, String category, double importance) {
        if (SafetyGate.containsSecret(content)) {
            throw new IllegalArgumentException("Blocked: refusing to store API key or secret in memory.");
        }
        ContentValues cv = new ContentValues();
        cv.put("content", SafetyGate.redactSecrets(content.trim()));
        cv.put("category", category == null || category.isEmpty() ? "general" : category);
        cv.put("importance", importance);
        cv.put("created_at", System.currentTimeMillis() / 1000.0);
        return getWritableDatabase().insert("memories", null, cv);
    }

    public boolean forgetMemory(long id) {
        return getWritableDatabase().delete("memories", "id=?", new String[]{String.valueOf(id)}) > 0;
    }

    public void rememberFact(String subject, String relation, String obj) {
        if (SafetyGate.containsSecret(obj)) {
            throw new IllegalArgumentException("Blocked: refusing to store secret in facts.");
        }
        ContentValues cv = new ContentValues();
        cv.put("subject", subject.trim().toLowerCase());
        cv.put("relation", relation.trim().toLowerCase());
        cv.put("object", SafetyGate.redactSecrets(obj.trim()));
        cv.put("updated_at", System.currentTimeMillis() / 1000.0);
        getWritableDatabase().insertWithOnConflict("facts", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }

    public String recallFact(String subject) {
        Cursor c = getReadableDatabase().rawQuery(
            "SELECT object FROM facts WHERE subject=? ORDER BY updated_at DESC LIMIT 1",
            new String[]{subject.trim().toLowerCase()}
        );
        try {
            return c.moveToFirst() ? c.getString(0) : null;
        } finally {
            c.close();
        }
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

    public boolean deleteReminder(long id) {
        return getWritableDatabase().delete("reminders", "id=?", new String[]{String.valueOf(id)}) > 0;
    }

    public JSONArray popDueReminders() {
        long now = System.currentTimeMillis();
        JSONArray due = new JSONArray();
        SQLiteDatabase db = getWritableDatabase();
        Cursor c = db.rawQuery(
            "SELECT id, text, due_at_ms FROM reminders WHERE fired=0 AND due_at_ms <= ? ORDER BY due_at_ms ASC",
            new String[]{String.valueOf(now)}
        );
        try {
            while (c.moveToNext()) {
                long id = c.getLong(0);
                JSONObject o = new JSONObject();
                o.put("id", id);
                o.put("text", c.getString(1));
                o.put("due_at_ms", c.getLong(2));
                due.put(o);

                ContentValues cv = new ContentValues();
                cv.put("fired", 1);
                db.update("reminders", cv, "id=?", new String[]{String.valueOf(id)});
            }
        } catch (Exception ignored) {
        } finally {
            c.close();
        }
        return due;
    }

    public JSONArray listRemindersJson() {
        JSONArray arr = new JSONArray();
        Cursor c = getReadableDatabase().rawQuery(
            "SELECT id, text, due_at_ms, fired FROM reminders ORDER BY fired ASC, due_at_ms ASC LIMIT 50",
            null
        );
        try {
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("id", c.getLong(0));
                o.put("text", c.getString(1));
                o.put("due_at_ms", c.getLong(2));
                o.put("fired", c.getInt(3) == 1);
                arr.put(o);
            }
        } catch (Exception ignored) {
        } finally {
            c.close();
        }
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
                JSONObject o = new JSONObject();
                o.put("id", c.getLong(0));
                o.put("content", c.getString(1));
                o.put("category", c.getString(2));
                o.put("importance", c.getDouble(3));
                o.put("created_at", c.getDouble(4));
                arr.put(o);
            }
        } catch (Exception ignored) {
        } finally {
            c.close();
        }
        return arr;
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
                JSONObject o = new JSONObject();
                o.put("id", c.getLong(0));
                o.put("agent_id", c.getString(1));
                o.put("tool_name", c.getString(2));
                o.put("args_summary", c.getString(3));
                o.put("approved_by", c.getString(4));
                o.put("status", c.getString(5));
                o.put("created_at", c.getDouble(6));
                arr.put(o);
            }
        } catch (Exception ignored) {
        } finally {
            c.close();
        }
        return arr;
    }

    public String searchContext(String query, int limit) {
        String low = query == null ? "" : query.toLowerCase();
        String[] words = low.split("\\s+");
        StringBuilder sb = new StringBuilder();
        JSONArray mems = listMemoriesJson(80);
        int added = 0;
        for (int i = 0; i < mems.length() && added < limit; i++) {
            try {
                JSONObject m = mems.getJSONObject(i);
                String text = m.getString("content");
                String tl = text.toLowerCase();
                for (String w : words) {
                    if (w.length() >= 3 && tl.contains(w)) {
                        sb.append("- ").append(text).append("\n");
                        added++;
                        break;
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return sb.toString().trim();
    }
}
