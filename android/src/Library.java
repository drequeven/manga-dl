package local.mangadl.reader;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.*;
import org.json.*;
import java.util.*;

// Persist message IDs, never TDLib's process-local file IDs.
final class Library extends SQLiteOpenHelper {
    Library(Context context) { super(context,"library.db",null,2); }

    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE topics(chat INTEGER,topic INTEGER,title TEXT,PRIMARY KEY(chat,topic)) WITHOUT ROWID");
        db.execSQL("CREATE TABLE docs(chat INTEGER,topic INTEGER,msg INTEGER,name TEXT,caption TEXT,PRIMARY KEY(chat,topic,msg)) WITHOUT ROWID");
        db.execSQL("CREATE TABLE heads(chat INTEGER,scope INTEGER,latest INTEGER,PRIMARY KEY(chat,scope)) WITHOUT ROWID");
        db.execSQL("CREATE TABLE saved(path TEXT PRIMARY KEY,title TEXT,name TEXT) WITHOUT ROWID");
        onUpgrade(db,1,2);
    }
    public void onUpgrade(SQLiteDatabase db,int oldVersion,int newVersion) {
        if (oldVersion<2) {
            db.execSQL("CREATE TABLE pending(chat INTEGER,scope INTEGER,latest INTEGER,cursor INTEGER,PRIMARY KEY(chat,scope)) WITHOUT ROWID");
            db.execSQL("CREATE TABLE groups_cache(chat INTEGER PRIMARY KEY,title TEXT)");
        }
    }
    Map<Long,String> groups() {
        Map<Long,String> titles=new LinkedHashMap<>();
        try (Cursor rows=getReadableDatabase().rawQuery("SELECT chat,title FROM groups_cache ORDER BY title",null)) {
            while (rows.moveToNext()) titles.put(rows.getLong(0),rows.getString(1));
        }
        return titles;
    }
    void remember(long chat,String title) {
        getWritableDatabase().execSQL("INSERT OR REPLACE INTO groups_cache VALUES(?,?)",new Object[]{chat,title});
    }
    long[] pending(long chat,int scope) {
        try (Cursor row=getReadableDatabase().rawQuery("SELECT latest,cursor FROM pending WHERE chat=? AND scope=?",new String[]{""+chat,""+scope})) {
            return row.moveToFirst()?new long[]{row.getLong(0),row.getLong(1)}:new long[]{0,0};
        }
    }
    Map<Integer,String> topics(long chat) {
        Map<Integer,String> map = new HashMap<>();
        try (Cursor rows = getReadableDatabase().rawQuery("SELECT topic,title FROM topics WHERE chat=?",new String[]{""+chat})) {
            while (rows.moveToNext()) map.put(rows.getInt(0),rows.getString(1));
        }
        return map;
    }
    void names(long chat,Map<Integer,String> names) {
        SQLiteDatabase db=getWritableDatabase();
        db.beginTransaction();
        try {
            for (Map.Entry<Integer,String> e:names.entrySet())
                db.execSQL("INSERT OR REPLACE INTO topics VALUES(?,?,?)",new Object[]{chat,e.getKey(),e.getValue()});
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }
    long latest(long chat,int scope) {
        try (Cursor rows=getReadableDatabase().rawQuery("SELECT latest FROM heads WHERE chat=? AND scope=?",new String[]{""+chat,""+scope})) {
            return rows.moveToFirst()?rows.getLong(0):0;
        }
    }

    // A page is atomic. The high-water mark advances only after all missing pages arrive.
    void insert(long chat,int scope,List<JSONObject> messages,long latest,long cursor,boolean done) throws JSONException {
        SQLiteDatabase db=getWritableDatabase();
        db.beginTransaction();
        try {
            for (JSONObject msg:messages) {
                JSONObject content=msg.getJSONObject("content");
                if (!"messageDocument".equals(content.optString("@type"))) continue;
                String name=content.getJSONObject("document").optString("file_name");
                if (!name.toLowerCase(Locale.ROOT).contains(".cbz")) continue;
                String caption=content.getJSONObject("caption").optString("text");
                int topic=scope<0 ? Main.topicOf(msg) : scope;
                db.execSQL("INSERT OR REPLACE INTO docs VALUES(?,?,?,?,?)",
                    new Object[]{chat,topic,msg.getLong("id"),name,caption.startsWith("Parte ")?caption.substring(0,Math.min(32,caption.length())):""});
            }
            if (done) {
                db.execSQL("INSERT OR REPLACE INTO heads VALUES(?,?,?)",new Object[]{chat,scope,latest});
                db.execSQL("DELETE FROM pending WHERE chat=? AND scope=?",new Object[]{chat,scope});
            } else {
                db.execSQL("INSERT OR REPLACE INTO pending VALUES(?,?,?,?)",new Object[]{chat,scope,latest,cursor});
            }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }
    List<Chapter> chapters(long chat,int topic) {
        Map<String,Chapter> books=new LinkedHashMap<>();
        try (Cursor rows=getReadableDatabase().rawQuery("SELECT name,caption,msg FROM docs WHERE chat=? AND topic=? ORDER BY msg DESC",new String[]{""+chat,""+topic})) {
            while (rows.moveToNext()) Chapter.add(books,rows.getString(0),rows.getString(1),rows.getLong(2));
        }
        List<Chapter> list=new ArrayList<>();
        for (Chapter c:books.values()) if (c.parts.size()==c.total) list.add(c);
        list.sort(Comparator.comparing(c->c.order));
        return list;
    }
    void pin(String path,String key,String name) {
        String[] ids=key.split("/");
        getWritableDatabase().execSQL("INSERT OR REPLACE INTO saved VALUES(?,COALESCE((SELECT title FROM topics WHERE chat=? AND topic=?),?),?)",
            new Object[]{path,ids[0],ids[1],key,name});
    }
    void unpin(String path) {
        getWritableDatabase().execSQL("DELETE FROM saved WHERE path=?",new Object[]{path});
    }
    List<String[]> favorites() {
        List<String[]> result=new ArrayList<>();
        try (Cursor rows=getReadableDatabase().rawQuery("SELECT path,title,name FROM saved ORDER BY title,name",null)) {
            while(rows.moveToNext()) result.add(new String[]{rows.getString(0),rows.getString(1),rows.getString(2)});
        }
        return result;
    }
    void reset(boolean logout) {
        SQLiteDatabase db=getWritableDatabase();
        db.beginTransaction();
        try {
            for (String table:new String[]{"docs","topics","heads","pending","groups_cache"}) db.delete(table,null,null);
            if (logout) db.delete("saved",null,null);
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        db.execSQL("VACUUM");
    }
}
