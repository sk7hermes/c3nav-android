package de.c3nav.droid;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.util.Log;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Persistent on-disk HTTP cache for the c3nav web app (HTML, API responses,
 * static assets and map tiles). Metadata lives in SQLite, response bodies in
 * files below the app's private storage, so everything survives app restarts
 * and works without a network connection.
 */
public class MapCache {
    private static final String TAG = "c3navCache";
    private static final String TABLE = "entries";
    private static final int DB_VERSION = 1;

    public static class Entry {
        public String url;
        public String sha;
        public String contentType;
        public String encoding;
        public String etag;
        public String mapUpdate;
        public int status;
        public long size;
        public long storedAt;
    }

    public static class Stats {
        public long count;
        public long bytes;
    }

    private final Object lock = new Object();
    private final File bodyDir;
    private final DbHelper helper;

    public MapCache(Context context) {
        Context app = context.getApplicationContext();
        bodyDir = new File(app.getFilesDir(), "http-cache");
        if (!bodyDir.exists() && !bodyDir.mkdirs()) {
            Log.w(TAG, "could not create cache directory " + bodyDir);
        }
        helper = new DbHelper(app);
        helper.setWriteAheadLoggingEnabled(true);
    }

    private static class DbHelper extends SQLiteOpenHelper {
        DbHelper(Context context) {
            super(context, "http-cache.db", null, DB_VERSION);
        }

        @Override
        public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE " + TABLE + " ("
                    + "url TEXT PRIMARY KEY,"
                    + "sha TEXT NOT NULL,"
                    + "content_type TEXT,"
                    + "encoding TEXT,"
                    + "etag TEXT,"
                    + "map_update TEXT,"
                    + "status INTEGER NOT NULL,"
                    + "size INTEGER NOT NULL,"
                    + "stored_at INTEGER NOT NULL)");
        }

        @Override
        public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
            db.execSQL("DROP TABLE IF EXISTS " + TABLE);
            onCreate(db);
        }
    }

    public Entry get(String url) {
        synchronized (lock) {
            Cursor c = null;
            try {
                c = helper.getReadableDatabase().query(TABLE,
                        new String[]{"url", "sha", "content_type", "encoding", "etag", "map_update", "status", "size", "stored_at"},
                        "url=?", new String[]{url}, null, null, null);
                if (!c.moveToFirst()) return null;
                Entry e = new Entry();
                e.url = c.getString(0);
                e.sha = c.getString(1);
                e.contentType = c.isNull(2) ? null : c.getString(2);
                e.encoding = c.isNull(3) ? null : c.getString(3);
                e.etag = c.isNull(4) ? null : c.getString(4);
                e.mapUpdate = c.isNull(5) ? null : c.getString(5);
                e.status = c.getInt(6);
                e.size = c.getLong(7);
                e.storedAt = c.getLong(8);
                if (!new File(bodyDir, e.sha).exists()) {
                    deleteLocked(url, e.sha);
                    return null;
                }
                return e;
            } finally {
                if (c != null) c.close();
            }
        }
    }

    public File getBodyFile(Entry e) {
        return new File(bodyDir, e.sha);
    }

    public void put(String url, byte[] data, String contentType, String encoding, String etag, String mapUpdate) throws IOException {
        put(url, new ByteArrayInputStream(data), contentType, encoding, etag, mapUpdate);
    }

    public void put(String url, InputStream in, String contentType, String encoding, String etag, String mapUpdate) throws IOException {
        File temp = File.createTempFile("dl-", ".tmp", bodyDir);
        boolean ok = false;
        try {
            long size = 0;
            FileOutputStream out = new FileOutputStream(temp);
            try {
                byte[] buf = new byte[16384];
                int r;
                while ((r = in.read(buf)) != -1) {
                    out.write(buf, 0, r);
                    size += r;
                }
                out.flush();
            } finally {
                out.close();
            }
            String sha = sha256(url);
            File body = new File(bodyDir, sha);
            ContentValues values = new ContentValues();
            values.put("url", url);
            values.put("sha", sha);
            values.put("content_type", contentType);
            values.put("encoding", encoding);
            values.put("etag", etag);
            values.put("map_update", mapUpdate);
            values.put("status", 200);
            values.put("size", size);
            values.put("stored_at", System.currentTimeMillis());
            synchronized (lock) {
                if (body.exists() && !body.delete()) {
                    Log.w(TAG, "could not replace cached body for " + url);
                }
                if (!temp.renameTo(body)) {
                    FileInputStream fis = new FileInputStream(temp);
                    FileOutputStream fos = new FileOutputStream(body);
                    try {
                        byte[] buf = new byte[16384];
                        int r;
                        while ((r = fis.read(buf)) != -1) fos.write(buf, 0, r);
                        fos.flush();
                    } finally {
                        fis.close();
                        fos.close();
                    }
                }
                helper.getWritableDatabase().insertWithOnConflict(TABLE, null, values, SQLiteDatabase.CONFLICT_REPLACE);
                ok = true;
            }
        } finally {
            // renameTo() moved the file on success, so temp is only still
            // there when the fallback copy path was used or an error occurred.
            if (temp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                temp.delete();
            }
        }
    }

    public void updateAfterRevalidation(String url, String etag, String mapUpdate) {
        synchronized (lock) {
            ContentValues values = new ContentValues();
            values.put("stored_at", System.currentTimeMillis());
            if (etag != null) values.put("etag", etag);
            if (mapUpdate != null) values.put("map_update", mapUpdate);
            helper.getWritableDatabase().update(TABLE, values, "url=?", new String[]{url});
        }
    }

    public Stats stats() {
        synchronized (lock) {
            Stats s = new Stats();
            Cursor c = null;
            try {
                c = helper.getReadableDatabase().rawQuery("SELECT COUNT(*), COALESCE(SUM(size), 0) FROM " + TABLE, null);
                if (c.moveToFirst()) {
                    s.count = c.getLong(0);
                    s.bytes = c.getLong(1);
                }
            } finally {
                if (c != null) c.close();
            }
            return s;
        }
    }

    public void clear() {
        synchronized (lock) {
            helper.getWritableDatabase().delete(TABLE, null, null);
            File[] files = bodyDir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (!f.getName().startsWith("dl-")) {
                        //noinspection ResultOfMethodCallIgnored
                        f.delete();
                    }
                }
            }
        }
    }

    private void deleteLocked(String url, String sha) {
        helper.getWritableDatabase().delete(TABLE, "url=?", new String[]{url});
        //noinspection ResultOfMethodCallIgnored
        new File(bodyDir, sha).delete();
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
