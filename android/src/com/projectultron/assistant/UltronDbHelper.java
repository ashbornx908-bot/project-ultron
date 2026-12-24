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
 */
public class UltronDbHelper extends SQLiteOpenHelper {
    private static final String DB_NAME = "ultron_local.db";
    private static final int DB_VERSION = 1;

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
        // Append-only enforcement on audit_log (Part 5 & 7)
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
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldV, int newV) {
        // Preserve existing user memories on schema upgrade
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

    public int forgetFact(String subject) {
        return getWritableDatabase().delete("facts", "subject=?", new String[]{subject.trim().toLowerCase()});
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

    public JSONArray listFactsJson(int limit) {
        JSONArray arr = new JSONArray();
        Cursor c = getReadableDatabase().rawQuery(
            "SELECT subject, relation, object, updated_at FROM facts ORDER BY updated_at DESC LIMIT ?",
            new String[]{String.valueOf(limit)}
        );
        try {
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("subject", c.getString(0));
                o.put("relation", c.getString(1));
                o.put("object", c.getString(2));
                o.put("updated_at", c.getDouble(3));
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
