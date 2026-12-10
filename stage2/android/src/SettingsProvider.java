package dev.amautomix.diagnostics;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.FileNotFoundException;
import java.util.concurrent.ConcurrentHashMap;

/** Cross-process bridge for launcher settings and rootless diagnostic log export. */
public final class SettingsProvider extends ContentProvider {
    public static final String AUTHORITY = "dev.amautomix.experimental.settings";
    private static final ConcurrentHashMap<String, File> PENDING_LOG_EXPORTS = new ConcurrentHashMap<>();

    public static File prepareLogExport(Context context, String token) {
        if (context == null || token == null || token.isEmpty()) return null;
        File file = new File(context.getCacheDir(), "export_" + token + ".log");
        PENDING_LOG_EXPORTS.put(token, file);
        return file;
    }

    public static void clearLogExport(String token) {
        if (token != null) PENDING_LOG_EXPORTS.remove(token);
    }

    @Override public boolean onCreate() { return true; }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (uri == null) throw new FileNotFoundException("null uri");
        var segments = uri.getPathSegments();
        if (segments == null || segments.size() != 2 || !"log_export".equals(segments.get(0))) {
            throw new FileNotFoundException("unsupported path: " + uri);
        }
        String token = segments.get(1);
        File target = token != null ? PENDING_LOG_EXPORTS.get(token) : null;
        if (target == null) {
            throw new FileNotFoundException("unknown export token");
        }
        return ParcelFileDescriptor.open(target,
                ParcelFileDescriptor.MODE_WRITE_ONLY
                        | ParcelFileDescriptor.MODE_CREATE
                        | ParcelFileDescriptor.MODE_TRUNCATE);
    }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        if (getContext() == null) return null;
        var preferences = getContext().getSharedPreferences(ModuleSettings.PREFS, 0);
        if ("get".equals(method)) {
            return ModuleSettings.toBundle(ModuleSettings.read(preferences));
        }
        if ("put".equals(method) && extras != null) {
            var incoming = ModuleSettings.fromBundle(extras).withExclusive(false);
            var current = ModuleSettings.read(preferences);
            if (incoming.updatedAt() >= current.updatedAt()) {
                ModuleSettings.write(preferences, incoming);
            }
            var reply = new Bundle();
            reply.putBoolean("ok", true);
            return reply;
        }
        return null;
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection,
                                  String[] selectionArgs, String sortOrder) { return null; }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection,
                                String[] selectionArgs) { return 0; }
}
