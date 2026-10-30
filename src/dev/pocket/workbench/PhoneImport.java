package dev.pocket.workbench;

import android.app.Activity;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiConsumer;

/** Copies files the user picks from phone storage into a folder of the Debian filesystem. */
final class PhoneImport {
    static final int REQUEST = 4108;
    static final String STATE = "phoneImport";
    private static final String DESTINATION = "phoneImportDestination";
    private static final ExecutorService COPIER = Executors.newSingleThreadExecutor();
    private static volatile boolean copying;

    private PhoneImport() {}
    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences(RuntimeService.PREFS, 0); }

    static boolean isCopying() { return copying; }

    /** Opens the system picker; results are written into the absolute Debian folder {@code guestFolder}. */
    static void pick(MainActivity activity, String guestFolder) {
        if (copying) { activity.message("An import is already running."); return; }
        if (!new AppRuntime(activity).ready()) { activity.message("Install the Workbench runtime first."); return; }
        if (guestFolder == null || !guestFolder.startsWith("/")) { activity.message("Open a folder first."); return; }
        prefs(activity).edit().putString(DESTINATION, guestFolder).commit();
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
            .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { activity.startActivityForResult(intent, REQUEST); }
        catch (RuntimeException error) { activity.message("Could not open the file picker: " + error.getMessage()); }
    }

    static boolean onActivityResult(MainActivity activity, int requestCode, int resultCode, Intent data) {
        if (requestCode != REQUEST) return false;
        Context context = activity.getApplicationContext();
        String destination = prefs(context).getString(DESTINATION, "");
        prefs(context).edit().remove(DESTINATION).apply();
        if (resultCode != Activity.RESULT_OK || data == null || destination.isEmpty()) return true;
        List<Uri> selected = new ArrayList<>();
        ClipData clips = data.getClipData();
        if (clips != null) for (int i = 0; i < clips.getItemCount(); i++) {
            Uri uri = clips.getItemAt(i).getUri();
            if (uri != null && !selected.contains(uri)) selected.add(uri);
        } else if (data.getData() != null) selected.add(data.getData());
        for (Uri uri : selected) if (!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
            activity.message("Only files chosen in the picker can be imported.");
            return true;
        }
        if (selected.isEmpty() || copying) return true;
        copying = true;
        publish(context, "copying", destination, selected.size() + (selected.size() == 1 ? " file" : " files"));
        COPIER.execute(() -> copy(context, destination, selected, null, (ok, outcome) ->
            new Handler(Looper.getMainLooper()).post(() -> Toast.makeText(context, outcome, Toast.LENGTH_LONG).show())));
        return true;
    }

    /**
     * Saves files shared from another app into the absolute Debian folder {@code guestFolder}, never
     * overwriting. The caller keeps its read grant alive until {@code done} runs on the main thread.
     */
    static void importShared(Context context, String guestFolder, List<SharedSource> sources, BiConsumer<Boolean, String> done) {
        Context app = context.getApplicationContext();
        Handler main = new Handler(Looper.getMainLooper());
        if (copying) { main.post(() -> done.accept(false, "An import is already running.")); return; }
        if (!new AppRuntime(app).ready()) { main.post(() -> done.accept(false, "Install the Workbench runtime first.")); return; }
        copying = true;
        publish(app, "copying", guestFolder, sources.size() + (sources.size() == 1 ? " file" : " files"));
        COPIER.execute(() -> copy(app, guestFolder, null, sources, (ok, outcome) -> main.post(() -> done.accept(ok, outcome))));
    }

    /** Copies picker URIs or prepared sources, then publishes and reports the user-facing outcome. */
    private static void copy(Context context, String destination, List<Uri> selected, List<SharedSource> prepared, BiConsumer<Boolean, String> report) {
        List<File> created = new ArrayList<>();
        String outcome;
        String state;
        try {
            File rootfs = new AppRuntime(context).rootfs.getCanonicalFile();
            File folder = new File(rootfs, destination.substring(1)).getCanonicalFile();
            // Guest symlinks are absolute guest paths; resolving them on Android must not leave Debian.
            if (!destination.startsWith("/") || !folder.toPath().startsWith(rootfs.toPath()) || !folder.isDirectory())
                throw new IOException(destination + " is not a folder inside Debian.");
            List<SharedSource> sources = prepared;
            if (sources == null) {
                sources = new ArrayList<>();
                for (Uri uri : selected) sources.add(SharedSource.of(context, uri));
            }
            List<String> names = new ArrayList<>();
            for (SharedSource source : sources) {
                String name = source.safeName("imported-file", 200);
                File target = reserve(folder, name);
                created.add(target);
                try (InputStream input = source.open(context);
                     FileOutputStream output = new FileOutputStream(target)) {
                    byte[] buffer = new byte[65536];
                    int count;
                    while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                    output.getFD().sync();
                }
                names.add(target.getName());
            }
            created.clear();
            state = "done";
            outcome = names.size() == 1 ? "Imported " + names.get(0) : "Imported " + names.size() + " files";
        } catch (Exception error) {
            state = "failed";
            outcome = "Import failed: " + (error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
        } finally {
            for (File file : created) file.delete();
            copying = false;
        }
        publish(context, state, destination, outcome);
        report.accept(state.equals("done"), outcome);
    }

    /** Creates a new empty file, adding " (n)" before the extension instead of overwriting. */
    private static File reserve(File folder, String name) throws IOException {
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name, extension = dot > 0 ? name.substring(dot) : "";
        for (int n = 0; n < 1000; n++) {
            File candidate = new File(folder, n == 0 ? name : stem + " (" + n + ")" + extension);
            if (!candidate.getParentFile().equals(folder)) throw new IOException("Invalid file name");
            if (candidate.createNewFile()) return candidate;
        }
        throw new IOException("Too many files named " + name);
    }

    private static void publish(Context context, String state, String destination, String message) {
        try {
            prefs(context).edit().putString(STATE, new JSONObject().put("state", state).put("destination", destination)
                .put("message", message).put("at", System.currentTimeMillis()).toString()).apply();
        } catch (JSONException ignored) {}
    }
}
