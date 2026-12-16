package org.ameelio.pdfviewer;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.Log;
import org.json.JSONArray;
import org.json.JSONException;

/**
 * Remembers the last page read per filename. This is the only thing the app persists: no URIs,
 * paths, timestamps or search queries. Bounded to {@link #MAX_ENTRIES}, least recently saved first.
 */
class ReadingPositionStore {

    private static final String TAG = "ReadingPositionStore";
    static final String PREFS_NAME = "reading_positions";
    private static final String KEY_ENTRIES = "entries";
    static final int MAX_ENTRIES = 100;

    private final SharedPreferences preferences;

    ReadingPositionStore(Context context) {
        preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    /** Returns the saved page index, or 0 if the file is unknown. */
    int load(String fileName) {
        if (fileName == null) {
            return 0;
        }
        JSONArray entries = readEntries();
        for (int i = 0; i < entries.length(); i++) {
            JSONArray entry = entries.optJSONArray(i);
            if (entry != null && fileName.equals(entry.optString(0))) {
                return Math.max(0, entry.optInt(1));
            }
        }
        return 0;
    }

    void save(String fileName, int page) {
        if (fileName == null || page < 0) {
            return;
        }
        JSONArray entries = readEntries();
        for (int i = entries.length() - 1; i >= 0; i--) {
            JSONArray entry = entries.optJSONArray(i);
            if (entry == null || fileName.equals(entry.optString(0))) {
                entries.remove(i);
            }
        }
        // Most recently saved goes last, so the oldest is at the front.
        entries.put(new JSONArray().put(fileName).put(page));
        while (entries.length() > MAX_ENTRIES) {
            entries.remove(0);
        }
        preferences.edit().putString(KEY_ENTRIES, entries.toString()).apply();
    }

    private JSONArray readEntries() {
        try {
            return new JSONArray(preferences.getString(KEY_ENTRIES, "[]"));
        } catch (JSONException e) {
            Log.w(TAG, "Discarding unreadable reading positions");
            return new JSONArray();
        }
    }

    /** Returns the file's display name, or null if it cannot be determined. */
    static String fileNameFor(ContentResolver resolver, Uri uri) {
        if (ContentResolver.SCHEME_FILE.equals(uri.getScheme())) {
            return uri.getLastPathSegment();
        }
        try (Cursor cursor = resolver.query(
                uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) {
                return cursor.getString(0);
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not read file name: " + e.getClass().getSimpleName());
        }
        return null;
    }
}
