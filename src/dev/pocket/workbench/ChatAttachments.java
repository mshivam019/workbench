package dev.pocket.workbench;

import android.app.Activity;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ext.SdkExtensions;
import android.provider.MediaStore;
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
import java.util.function.Consumer;

/** Only explicit picker results or files shared to Workbench can enter the private attachment store. */
final class ChatAttachments {
    static final int REQUEST = 4107;
    static final int PHOTOS_REQUEST = 4109;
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
        try {
            JSONArray items = new JSONArray(prefs(c).getString(key(project), "[]"));
            // Saved drafts and retried receipts may predate picker MIME normalization.
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.getJSONObject(i);
                item.put("mime", AttachmentPolicy.mime(item.optString("name"), item.optString("mime")));
            }
            return items;
        }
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

    /** The system photo picker exists on Android 13+, and on 11–12 through the SDK extension. */
    static boolean photoPickerAvailable() {
        return Build.VERSION.SDK_INT >= 33 || SdkExtensions.getExtensionVersion(Build.VERSION_CODES.R) >= 2;
    }

    static void pick(MainActivity activity) { launch(activity, false); }
    static void pickPhotos(MainActivity activity) { launch(activity, true); }

    private static void launch(MainActivity activity, boolean photos) {
        String project = activity.project();
        if (project.isEmpty() || isCopying(activity, project)) return;
        int remaining = MAX_FILES - draft(activity, project).length();
        if (remaining <= 0) {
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
        Intent intent;
        if (photos && photoPickerAvailable()) {
            intent = new Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*");
            // The picker rejects a maximum of 1; omitting it selects a single photo.
            if (remaining > 1) intent.putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, Math.min(remaining, MediaStore.getPickImagesMaxLimit()));
        } else {
            intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType(photos ? "image/*" : "*/*")
                .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        }
        try { activity.startActivityForResult(intent, photos ? PHOTOS_REQUEST : REQUEST); }
        catch (RuntimeException error) {
            prefs(activity).edit().remove(PICK_PROJECT).apply();
            fail(activity, project, "Could not open the " + (photos ? "photo" : "document") + " picker: " + detail(error));
        }
    }

    static boolean onActivityResult(MainActivity activity, int requestCode, int resultCode, Intent data) {
        if (requestCode != REQUEST && requestCode != PHOTOS_REQUEST) return false;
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
        String refused = begin(context, project, selected.size());
        if (refused != null) { fail(context, project, refused); return true; }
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
        COPIER.execute(() -> {
            try {
                List<SharedSource> sources = new ArrayList<>();
                for (Uri uri : selected) sources.add(SharedSource.of(context, uri));
                copy(context, project, sources, null);
            } catch (IOException error) {
                fail(context, project, "Nothing from this selection was attached. " + detail(error));
            } finally {
                for (Uri uri : grants) try {
                    context.getContentResolver().releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (SecurityException ignored) {}
                end(context, project);
            }
        });
        return true;
    }

    /**
     * Adds files shared from another app to {@code project}'s draft. The caller must keep its read
     * grant alive until {@code done} runs on the main thread with an error message, or null on success.
     */
    static void attachShared(Context context, String project, List<SharedSource> sources, Consumer<String> done) {
        Context app = context.getApplicationContext();
        Handler main = new Handler(Looper.getMainLooper());
        String refused = new AppRuntime(app).ready() ? begin(app, project, sources.size()) : "Install the private runtime before attaching files.";
        if (refused != null) { main.post(() -> done.accept(refused)); return; }
        COPIER.execute(() -> {
            boolean ok;
            try { ok = copy(app, project, sources, null); }
            finally { end(app, project); }
            String error = ok ? null : error(app, project);
            main.post(() -> done.accept(error));
        });
    }

    /** Reserves the project's single import slot; returns why the selection is refused, or null. */
    private static synchronized String begin(Context context, String project, int count) {
        if (COPYING.contains(project)) return "An attachment import is already running.";
        if (count == 0) return "No readable files were selected.";
        if (count + draft(context, project).length() > MAX_FILES) return "Choose at most 8 attachments in total. Nothing was imported.";
        reserve(context, project);
        return null;
    }

    private static void reserve(Context context, String project) {
        COPYING.add(project);
        prefs(context).edit().remove(errorKey(project)).putBoolean("attachmentCopying:" + project, true).apply();
    }

    private static synchronized void end(Context context, String project) {
        COPYING.remove(project);
        prefs(context).edit().putBoolean("attachmentCopying:" + project, false).apply();
    }

    /** Replace only the reviewed draft entry. History and the picker's original are never edited. */
    static synchronized void useText(Context context, String project, JSONObject entry, String text) {
        Context app = context.getApplicationContext();
        String path = entry.optString("path");
        JSONArray current = draft(app, project);
        for (int i = 0; i < current.length(); i++) {
            JSONObject original = current.optJSONObject(i);
            if (original == null || !path.equals(original.optString("path"))) continue;
            if (COPYING.contains(project)) { fail(app, project, "Wait for the current import to finish."); return; }
            reserve(app, project);
            COPIER.execute(() -> {
                try {
                    String name = original.optString("name", "attachment") + ".txt";
                    if (copy(app, project, List.of(SharedSource.text(name, text)), path)
                            && !original.optBoolean("fromHistory")) privateFile(app, path).delete();
                } catch (IOException ignored) { /* The draft was saved; the old copy is already unavailable. */ }
                finally { end(app, project); }
            });
            return;
        }
        fail(app, project, "This attachment is no longer in the draft.");
    }

    /** Reuse immutable chat receipts without giving the composer ownership of their files. */
    static synchronized boolean restore(Context context, String project, JSONArray attachments) {
        if (isCopying(context, project) || draft(context, project).length() != 0) return false;
        try {
            JSONArray restored = new JSONArray(attachments.toString());
            for (int i = 0; i < restored.length(); i++) restored.getJSONObject(i).put("fromHistory", true);
            prefs(context).edit().putString(key(project), restored.toString()).remove(errorKey(project)).apply();
            return true;
        } catch (JSONException error) {
            fail(context, project, "Could not restore the attachment list.");
            return false;
        }
    }

    /** Copies every source or none of them; failures are saved as the draft error. */
    private static boolean copy(Context context, String project, List<SharedSource> sources, String replace) {
        List<File> created = new ArrayList<>();
        try {
            JSONArray additions = new JSONArray();
            long total = 0;
            JSONArray existing = draft(context, project);
            int replacementIndex = -1;
            for (int i = 0; i < existing.length(); i++) {
                JSONObject item = existing.getJSONObject(i);
                if (replace != null && replace.equals(item.getString("path"))) replacementIndex = i;
                else total += item.getLong("size");
            }
            if (replace != null && replacementIndex < 0) throw new IOException("The draft changed. Review it again.");
            File root = new File(new AppRuntime(context).rootfs.getCanonicalFile(), ROOT.substring(1));
            if (!root.isDirectory() && !root.mkdirs()) throw new IOException("Could not create private attachment storage.");
            if (!root.getCanonicalFile().equals(root.getAbsoluteFile())) throw new IOException("Private attachment storage must not use symbolic links.");
            for (SharedSource source : sources) {
                // Leave room for the UUID and avoid byte-length overflow in filesystem names.
                String name = source.safeName("attachment", 160);
                if (source.size > MAX_FILE_BYTES || (source.size >= 0 && source.size > MAX_TOTAL_BYTES - total))
                    throw new IOException(name + " exceeds the 20 MiB per-file or 40 MiB total limit.");
                String mime = AttachmentPolicy.mime(name, source.mime);
                File target = new File(root, UUID.randomUUID() + "-" + name);
                if (!target.createNewFile()) throw new IOException("Could not create a private attachment copy.");
                created.add(target);
                long size = 0;
                try (InputStream input = source.open(context);
                     FileOutputStream output = new FileOutputStream(target)) {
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
                JSONArray next = existing;
                if (replacementIndex >= 0) next.put(replacementIndex, additions.getJSONObject(0));
                else for (int i = 0; i < additions.length(); i++) next.put(additions.getJSONObject(i));
                if (!prefs(context).edit().putString(key(project), next.toString()).remove(errorKey(project)).commit())
                    throw new IOException("Could not save the attachment draft. Please select the files again.");
            }
            created.clear();
            return true;
        } catch (Exception error) {
            fail(context, project, "Nothing from this selection was attached. " + detail(error));
            return false;
        } finally {
            for (File file : created) file.delete();
        }
    }

    static synchronized void remove(Context context, String project, String path) {
        if (COPYING.contains(project)) return;
        JSONArray current = draft(context, project), next = new JSONArray();
        boolean owned = false;
        for (int i = 0; i < current.length(); i++) {
            JSONObject entry = current.optJSONObject(i);
            if (entry == null) continue;
            if (path.equals(entry.optString("path"))) owned = !entry.optBoolean("fromHistory");
            else next.put(entry);
        }
        if (prefs(context).edit().putString(key(project), next.toString()).remove(errorKey(project)).commit()) {
            if (!owned) return;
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
    private static String detail(Exception error) {
        return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }
}
