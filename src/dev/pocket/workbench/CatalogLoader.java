package dev.pocket.workbench;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Reads CLI model catalogs and per-model reasoning levels outside the single command queue, so a
 * slow CLI startup never blocks project actions and vice versa. One global cache per CLI.
 */
final class CatalogLoader {
    private static final String SCRIPT = "python3 /root/.local/share/workbench/providers.py";
    private static final long STALE_MS = 12L * 60 * 60 * 1000;
    private static final int MAX_OUTPUT = 4 * 1024 * 1024;
    private static final ExecutorService RUNNER = Executors.newSingleThreadExecutor();
    private static boolean prefetched;

    private CatalogLoader() {}
    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences(RuntimeService.PREFS, 0); }

    static String cacheKey(String engine) { return "catalogCache:" + engine; }
    static String attemptKey(String engine) { return "catalogAttempt:" + engine; }
    static String loadingKey(String engine) { return "catalogLoading:" + engine; }
    static String effortKey(String engine, String model) { return "effort:" + engine + ":" + model; }
    static String effortLoadingKey(String engine, String model) { return "effortLoading:" + engine + ":" + model; }

    static boolean loading(Context c, String engine) { return prefs(c).getBoolean(loadingKey(engine), false); }

    /** Loads the given CLIs' catalogs together; CLIs already loading are skipped. */
    static void load(Context context, Collection<String> engines) {
        Context app = context.getApplicationContext();
        if (!new AppRuntime(app).ready()) return;
        List<String> wanted = new ArrayList<>();
        synchronized (CatalogLoader.class) {
            SharedPreferences.Editor edit = prefs(app).edit();
            for (String engine : engines) if (!wanted.contains(engine) && !loading(app, engine)) { wanted.add(engine); edit.putBoolean(loadingKey(engine), true); }
            edit.commit();
        }
        if (wanted.isEmpty()) return;
        RUNNER.execute(() -> {
            AppLog.event("catalog_load_start");
            JSONObject catalogs = new JSONObject();
            List<String> fresh = new ArrayList<>();
            // An open chat already has the CLI running: ask it instead of starting the CLI again.
            for (String engine : wanted) {
                JSONObject resident = NativeAgentSession.catalog(engine);
                try { if (resident != null && resident.optBoolean("ok")) { catalogs.put(engine, resident); AppLog.event("catalog_from_resident_chat"); continue; } }
                catch (JSONException ignored) {}
                fresh.add(engine);
            }
            if (!fresh.isEmpty()) try {
                JSONObject loaded = run(app, new JSONObject().put("op", "catalogs").put("engines", new JSONArray(fresh)).put("project", MainActivity.HOME)).optJSONObject("catalogs");
                if (loaded != null) for (String engine : fresh) if (loaded.has(engine)) catalogs.put(engine, loaded.getJSONObject(engine));
            } catch (Exception ignored) { /* each CLI below records a failed attempt */ }
            SharedPreferences.Editor edit = prefs(app).edit();
            for (String engine : wanted) {
                JSONObject result = catalogs == null ? null : catalogs.optJSONObject(engine);
                boolean good = result != null && result.optBoolean("ok");
                try {
                    if (result == null) result = new JSONObject();
                    if (!good) {
                        result.put("ok", false);
                        if (result.optString("error").isEmpty()) result.put("error", "Could not read this CLI's model catalog. Refresh to retry; the previous catalog was kept.");
                    }
                    result.put("engine", engine).put("refreshedAt", System.currentTimeMillis());
                } catch (JSONException ignored) {}
                edit.putString(attemptKey(engine), result.toString());
                if (good && result.optBoolean("available", true) && result.optString("setupRequired").isEmpty()) edit.putString(cacheKey(engine), result.toString());
                edit.remove(loadingKey(engine));
            }
            edit.apply();
            AppLog.event("catalog_load_done");
        });
    }

    /** Reasoning levels for one selected model, for CLIs whose catalog defers them. */
    static void loadEffort(Context context, String engine, String model) {
        Context app = context.getApplicationContext();
        String flag = effortLoadingKey(engine, model);
        synchronized (CatalogLoader.class) {
            if (prefs(app).getBoolean(flag, false)) return;
            prefs(app).edit().putBoolean(flag, true).commit();
        }
        RUNNER.execute(() -> {
            JSONObject result;
            try { result = run(app, new JSONObject().put("op", "effort").put("engine", engine).put("model", model).put("project", MainActivity.HOME)); }
            catch (Exception failure) { result = new JSONObject(); try { result.put("ok", false); } catch (JSONException ignored) {} }
            prefs(app).edit().putString(effortKey(engine, model), result.toString()).remove(flag).apply();
        });
    }

    /** Once per process: refresh every installed CLI whose cached catalog is missing or stale. */
    static void prefetch(Context context) {
        synchronized (CatalogLoader.class) { if (prefetched) return; prefetched = true; }
        SharedPreferences prefs = prefs(context);
        SharedPreferences.Editor edit = prefs.edit();
        // Loading flags cannot survive the process that set them; per-project catalogs predate the global cache.
        for (String key : prefs.getAll().keySet())
            if (key.startsWith("catalogLoading:") || key.startsWith("effortLoading:") || key.equals("providers")
                    || ((key.startsWith("catalogCache:") || key.startsWith("catalogAttempt:") || key.startsWith("effort:")) && key.contains(":/")))
                edit.remove(key);
        edit.commit();
        JSONArray installed;
        try { installed = new JSONObject(prefs.getString("engineInventory", "{}")).optJSONArray("engines"); }
        catch (JSONException invalid) { return; }
        if (installed == null) return;
        List<String> stale = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (int i = 0; i < installed.length(); i++) {
            String engine = installed.optString(i);
            long refreshed = 0;
            try { refreshed = new JSONObject(prefs.getString(cacheKey(engine), "{}")).optLong("refreshedAt"); } catch (JSONException ignored) {}
            if (now - refreshed > STALE_MS) stale.add(engine);
        }
        if (!stale.isEmpty()) load(context, stale);
    }

    private static JSONObject run(Context app, JSONObject request) throws Exception {
        AppRuntime runtime = new AppRuntime(app);
        runtime.prepare();
        Process process = runtime.shell(MainActivity.HOME, SCRIPT).start();
        try (OutputStream input = process.getOutputStream()) { input.write(request.toString().getBytes(StandardCharsets.UTF_8)); }
        // Diagnostics are not shown (they can contain credentials), but must be drained so the CLI never blocks.
        Thread drain = new Thread(() -> {
            try (InputStream errors = process.getErrorStream()) { byte[] sink = new byte[8192]; while (errors.read(sink) != -1) {} }
            catch (java.io.IOException ignored) {}
        }, "workbench-catalog-stderr");
        drain.start();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (InputStream stream = process.getInputStream()) {
            byte[] buffer = new byte[16384];
            int count;
            while ((count = stream.read(buffer)) != -1) {
                if (output.size() + count > MAX_OUTPUT) throw new java.io.IOException("Catalog output exceeded its limit.");
                output.write(buffer, 0, count);
            }
        } finally {
            if (!process.waitFor(5, TimeUnit.MINUTES)) process.destroyForcibly();
        }
        return new JSONObject(output.toString("UTF-8"));
    }
}
