package dev.pocket.workbench;

import android.app.Activity;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Only explicit document-picker results can enter the private attachment store. */
final class ChatAttachments {
    static final int REQUEST = 4107;
    static final int MAX_FILES = 8;
    static final long MAX_FILE_BYTES = 20L * 1024 * 1024;
    static final long MAX_TOTAL_BYTES = 40L * 1024 * 1024;
    static final String ROOT = "/root/.local/share/workbench/attachments/";
    private static final String PICK_PROJECT = "attachmentPickerProject";
    private static final ExecutorService COPIER = Executors.newSingleThreadExecutor();
    private static final Set<String> COPYING = new HashSet<>();

    private ChatAttachments() {}
    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences(RuntimeService.PREFS, 0); }
    private static String key(String project) { return "attachmentDraft:" + project; }
    private static String errorKey(String project) { return "attachmentError:" + project; }

    static synchronized JSONArray draft(Context c, String project) {
        try { return new JSONArray(prefs(c).getString(key(project), "[]")); }
        catch (JSONException ignored) { return new JSONArray(); }
    }
    static synchronized boolean isCopying(Context c, String project) {
        if (COPYING.contains(project)) return true;
        if (prefs(c).getBoolean("attachmentCopying:" + project, false)) {
            prefs(c).edit().putBoolean("attachmentCopying:" + project, false)
                .putString(errorKey(project), "The attachment import was interrupted. Your saved draft is intact; select the new files again.").apply();
        }
        return false;
    }
    static String error(Context c, String project) { return prefs(c).getString(errorKey(project), ""); }
    private static void fail(Context c, String project, String message) {
        prefs(c).edit().putString(errorKey(project), message).apply();
    }

    static void pick(MainActivity activity) {
        String project = activity.project();
        if (project.isEmpty() || isCopying(activity, project)) return;
        if (draft(activity, project).length() >= MAX_FILES) {
            fail(activity, project, "Remove an attachment before adding more (maximum 8).");
            return;
        }
        if (!new AppRuntime(activity).ready()) {
            fail(activity, project, "Install the private runtime before attaching files.");
            return;
        }
        if (!prefs(activity).edit().putString(PICK_PROJECT, project).remove(errorKey(project)).commit()) {
            fail(activity, project, "Could not save the attachment picker destination. Try again.");
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
            .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try { activity.startActivityForResult(intent, REQUEST); }
        catch (RuntimeException error) {
            prefs(activity).edit().remove(PICK_PROJECT).apply();
            fail(activity, project, "Could not open the document picker: " + detail(error));
        }
    }

    static boolean onActivityResult(MainActivity activity, int requestCode, int resultCode, Intent data) {
        if (requestCode != REQUEST) return false;
        Context context = activity.getApplicationContext();
        String project = prefs(context).getString(PICK_PROJECT, "");
        prefs(context).edit().remove(PICK_PROJECT).apply();
        if (resultCode != Activity.RESULT_OK || project.isEmpty()) return true;
        List<Uri> selected = new ArrayList<>();
        if (data != null) {
            ClipData clips = data.getClipData();
            if (clips != null) {
                for (int i = 0; i < clips.getItemCount(); i++) {
                    Uri uri = clips.getItemAt(i).getUri();
                    if (uri != null && !selected.contains(uri)) selected.add(uri);
                }
            } else if (data.getData() != null) selected.add(data.getData());
        }
        synchronized (ChatAttachments.class) {
            if (COPYING.contains(project)) { fail(context, project, "An attachment import is already running."); return true; }
            if (selected.isEmpty()) { fail(context, project, "The picker returned no readable documents."); return true; }
            if (selected.size() + draft(context, project).length() > MAX_FILES) {
                fail(context, project, "Choose at most 8 attachments in total. Nothing was imported.");
                return true;
            }
            for (Uri uri : selected) if (!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
                fail(context, project, "Only documents explicitly selected from the document picker can be attached.");
                return true;
            }
            COPYING.add(project);
            prefs(context).edit().remove(errorKey(project)).putBoolean("attachmentCopying:" + project, true).apply();
        }
        List<Uri> grants = new ArrayList<>();
        Set<Uri> alreadyGranted = new HashSet<>();
        for (android.content.UriPermission permission : context.getContentResolver().getPersistedUriPermissions())
            if (permission.isReadPermission()) alreadyGranted.add(permission.getUri());
        if (data != null && (data.getFlags() & Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0) {
            for (Uri uri : selected) try {
                if (alreadyGranted.contains(uri)) continue;
                context.getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                grants.add(uri);
            } catch (SecurityException ignored) { /* The temporary read grant still permits this import. */ }
        }
        COPIER.execute(() -> copySelection(context, project, selected, grants));
        return true;
    }

    private static void copySelection(Context context, String project, List<Uri> selected, List<Uri> grants) {
        List<File> created = new ArrayList<>();
        try {
            JSONArray additions = new JSONArray();
            long total = 0;
            JSONArray existing = draft(context, project);
            for (int i = 0; i < existing.length(); i++) total += existing.getJSONObject(i).getLong("size");
            File root = new File(new AppRuntime(context).rootfs.getCanonicalFile(), ROOT.substring(1));
            if (!root.isDirectory() && !root.mkdirs()) throw new IOException("Could not create private attachment storage.");
            if (!root.getCanonicalFile().equals(root.getAbsoluteFile())) throw new IOException("Private attachment storage must not use symbolic links.");
            for (Uri uri : selected) {
                String name = "attachment";
                long reported = -1;
                try (Cursor cursor = context.getContentResolver().query(uri,
                        new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
                    if (cursor != null && cursor.moveToFirst()) {
                        int nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                        int sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE);
                        if (nameColumn >= 0 && !cursor.isNull(nameColumn)) name = cursor.getString(nameColumn);
                        if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) reported = cursor.getLong(sizeColumn);
                    }
                }
                name = safeName(name);
                if (reported > MAX_FILE_BYTES || (reported >= 0 && reported > MAX_TOTAL_BYTES - total))
                    throw new IOException(name + " exceeds the 20 MiB per-file or 40 MiB total limit.");
                String mime = context.getContentResolver().getType(uri);
                if (mime == null || !mime.matches("[A-Za-z0-9!#$&^_.+-]+/[A-Za-z0-9!#$&^_.+-]+")) mime = "application/octet-stream";
                File target = new File(root, UUID.randomUUID() + "-" + name);
                if (!target.createNewFile()) throw new IOException("Could not create a private attachment copy.");
                created.add(target);
                long size = 0;
                try (InputStream input = context.getContentResolver().openInputStream(uri);
                     FileOutputStream output = new FileOutputStream(target)) {
                    if (input == null) throw new IOException("The selected document could not be opened: " + name);
                    byte[] buffer = new byte[32768];
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        size += count;
                        if (size > MAX_FILE_BYTES || size > MAX_TOTAL_BYTES - total)
                            throw new IOException(name + " exceeds the 20 MiB per-file or 40 MiB total limit.");
                        output.write(buffer, 0, count);
                    }
                    output.getFD().sync();
                }
                total += size;
                additions.put(new JSONObject().put("path", ROOT + target.getName()).put("name", name).put("mime", mime).put("size", size));
            }
            synchronized (ChatAttachments.class) {
                JSONArray next = draft(context, project);
                for (int i = 0; i < additions.length(); i++) next.put(additions.getJSONObject(i));
                if (!prefs(context).edit().putString(key(project), next.toString()).remove(errorKey(project)).commit())
                    throw new IOException("Could not save the attachment draft. Please select the files again.");
            }
            created.clear();
        } catch (Exception error) {
            fail(context, project, "Nothing from this selection was attached. " + detail(error));
        } finally {
            for (File file : created) file.delete();
            for (Uri uri : grants) try {
                context.getContentResolver().releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) {}
            synchronized (ChatAttachments.class) {
                COPYING.remove(project);
                prefs(context).edit().putBoolean("attachmentCopying:" + project, false).apply();
            }
        }
    }

    static synchronized void remove(Context context, String project, String path) {
        if (COPYING.contains(project)) return;
        JSONArray current = draft(context, project), next = new JSONArray();
        for (int i = 0; i < current.length(); i++) {
            JSONObject entry = current.optJSONObject(i);
            if (entry != null && !path.equals(entry.optString("path"))) next.put(entry);
        }
        if (prefs(context).edit().putString(key(project), next.toString()).remove(errorKey(project)).commit()) {
            Context app = context.getApplicationContext();
            COPIER.execute(() -> { try { privateFile(app, path).delete(); } catch (IOException ignored) {} });
        } else fail(context, project, "Could not remove the attachment from the saved draft.");
    }

    /** Called only after the durable job launch accepts this exact attachment snapshot. */
    static synchronized void sent(Context context, String project, JSONArray accepted) {
        Set<String> paths = new HashSet<>();
        for (int i = 0; i < accepted.length(); i++) paths.add(accepted.optJSONObject(i).optString("path"));
        JSONArray current = draft(context, project), next = new JSONArray();
        for (int i = 0; i < current.length(); i++) {
            JSONObject entry = current.optJSONObject(i);
            if (entry != null && !paths.contains(entry.optString("path"))) next.put(entry);
        }
        prefs(context).edit().putString(key(project), next.toString()).remove(errorKey(project)).apply();
    }

    static File privateFile(Context context, String path) throws IOException {
        if (!path.startsWith(ROOT)) throw new IOException("Not a private attachment.");
        File rootfs = new AppRuntime(context).rootfs.getCanonicalFile();
        File root = new File(rootfs, ROOT.substring(1));
        File file = new File(rootfs, path.substring(1));
        if (!file.getCanonicalFile().equals(file.getAbsoluteFile()) || !file.getParentFile().equals(root)
                || Files.isSymbolicLink(file.toPath()) || !file.isFile()) throw new IOException("Private attachment is no longer available.");
        return file;
    }
    private static String safeName(String value) {
        String cleaned = (value == null ? "" : value).replaceAll("[\\p{Cntrl}/\\\\]", "_").trim();
        if (cleaned.isEmpty() || cleaned.equals(".") || cleaned.equals("..")) cleaned = "attachment";
        // Leave room for the UUID and avoid byte-length overflow in filesystem names.
        int end = cleaned.length();
        while (cleaned.substring(0, end).getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 160) end--;
        return cleaned.substring(0, end);
    }
    private static String detail(Exception error) {
        return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }
}
