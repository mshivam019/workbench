package dev.pocket.workbench;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** One file chosen in a picker or shared from another app; names are unsanitized display names. */
final class SharedSource {
    final String name;
    final String mime;
    /** Reported size in bytes, or -1 when the provider does not say. */
    final long size;
    private final Uri uri;
    private final byte[] text;

    private SharedSource(String name, String mime, long size, Uri uri, byte[] text) {
        this.name = name; this.mime = mime; this.size = size; this.uri = uri; this.text = text;
    }

    /** Only content URIs carry a grant from the picker or sharing app; anything else is refused. */
    static SharedSource of(Context context, Uri uri) throws IOException {
        if (uri == null || !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme()))
            throw new IOException("Only files chosen in a picker or shared by another app can be used.");
        String name = null;
        long size = -1;
        try (Cursor cursor = context.getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (nameColumn >= 0 && !cursor.isNull(nameColumn)) name = cursor.getString(nameColumn);
                if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) size = cursor.getLong(sizeColumn);
            }
        } catch (RuntimeException ignored) { /* Name and size stay unknown; reading still enforces limits. */ }
        String mime = null;
        try { mime = context.getContentResolver().getType(uri); } catch (RuntimeException ignored) {}
        return new SharedSource(name, mime, size, uri, null);
    }

    /** Plain text shared without a file, saved as a UTF-8 text file. */
    static SharedSource text(String name, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        return new SharedSource(name, "text/plain", bytes.length, null, bytes);
    }

    InputStream open(Context context) throws IOException {
        if (text != null) return new ByteArrayInputStream(text);
        InputStream input = context.getContentResolver().openInputStream(uri);
        if (input == null) throw new IOException("Could not read " + (name == null ? "the file" : name));
        return input;
    }

    /** Display name with path separators and control characters removed, at most {@code maxBytes} UTF-8 bytes. */
    String safeName(String fallback, int maxBytes) {
        String cleaned = (name == null ? "" : name).replaceAll("[\\p{Cntrl}/\\\\]", "_").trim();
        if (cleaned.isEmpty() || cleaned.equals(".") || cleaned.equals("..")) cleaned = fallback;
        int end = cleaned.length();
        while (cleaned.substring(0, end).getBytes(StandardCharsets.UTF_8).length > maxBytes) end--;
        return cleaned.substring(0, end);
    }
}
