package dev.pocket.workbench;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import org.json.JSONArray;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Launcher shortcuts, the Quick Settings tile and share hand-offs enter MainActivity through here. */
final class AppLaunch {
    static final String OPEN_PROJECT = "dev.pocket.workbench.OPEN_PROJECT";
    static final String TERMINAL = "dev.pocket.workbench.TERMINAL";
    static final String EXTRA_PATH = "path";
    static final String EXTRA_TAB = "tab";
    private static final int SHORTCUT_PROJECTS = 3;
    /** SharedPreferences keeps listeners weakly; this reference keeps shortcut updates alive. */
    private static SharedPreferences.OnSharedPreferenceChangeListener watcher;

    private AppLaunch() {}

    static void created(MainActivity activity, Bundle state) {
        watch(activity.getApplicationContext(), activity.prefs);
        // A restored activity already handled its launch intent before it was recreated.
        if (state == null) handle(activity, activity.getIntent());
    }

    static void handle(MainActivity activity, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (TERMINAL.equals(action)) {
            if (!new AppRuntime(activity).ready()) { activity.message("Install the Workbench runtime first."); return; }
            activity.startActivity(new Intent(activity, TerminalActivity.class).putExtra("project", MainActivity.HOME).putExtra("title", "Debian shell"));
        } else if (OPEN_PROJECT.equals(action)) {
            String path = intent.getStringExtra(EXTRA_PATH);
            // MainActivity is exported, so only paths already listed in Workbench are opened.
            if (path == null || !projects(activity.prefs).contains(path)) { activity.message("This project is no longer in Workbench."); return; }
            if (activity.busy()) { activity.message("Wait for the current command to finish."); return; }
            String tab = intent.getStringExtra(EXTRA_TAB);
            if (tab != null && List.of("Chat", "Files", "Changes", "Run").contains(tab)) activity.select(tab);
            activity.openProject(path);
            ShortcutManager shortcuts = activity.getSystemService(ShortcutManager.class);
            if (shortcuts != null) shortcuts.reportShortcutUsed(shortcutId(path));
        }
    }

    /** Projects listed on Home, recently opened first, without ones removed from Home. */
    static List<String> projects(SharedPreferences prefs) {
        Set<String> hidden = prefs.getStringSet("hiddenProjects", Collections.emptySet());
        Set<String> paths = new LinkedHashSet<>();
        for (String list : new String[]{"recent", "projects"}) {
            try {
                JSONArray values = new JSONArray(prefs.getString(list, "[]"));
                for (int i = 0; i < values.length(); i++) {
                    String path = values.optString(i);
                    if (path.startsWith("/") && !hidden.contains(path)) paths.add(path);
                }
            } catch (org.json.JSONException ignored) { /* Unreadable lists contribute nothing. */ }
        }
        return new ArrayList<>(paths);
    }

    private static String shortcutId(String path) { return "project:" + path; }

    private static synchronized void watch(Context context, SharedPreferences prefs) {
        if (watcher != null) return;
        watcher = (changed, key) -> { if ("recent".equals(key) || "hiddenProjects".equals(key)) publish(context, changed); };
        prefs.registerOnSharedPreferenceChangeListener(watcher);
        publish(context, prefs);
    }

    /** Publishes the three most recent projects as dynamic launcher shortcuts. */
    private static void publish(Context context, SharedPreferences prefs) {
        ShortcutManager manager = context.getSystemService(ShortcutManager.class);
        if (manager == null) return;
        Set<String> hidden = prefs.getStringSet("hiddenProjects", Collections.emptySet());
        List<ShortcutInfo> shortcuts = new ArrayList<>();
        try {
            JSONArray recent = new JSONArray(prefs.getString("recent", "[]"));
            for (int i = 0; i < recent.length() && shortcuts.size() < SHORTCUT_PROJECTS; i++) {
                String path = recent.optString(i);
                if (!path.startsWith("/") || hidden.contains(path)) continue;
                String name = path.substring(path.lastIndexOf('/') + 1);
                if (name.isEmpty()) continue;
                shortcuts.add(new ShortcutInfo.Builder(context, shortcutId(path))
                    .setShortLabel(name).setLongLabel(name)
                    .setIcon(Icon.createWithResource(context, R.drawable.shortcut_project))
                    .setRank(shortcuts.size())
                    .setIntent(new Intent(OPEN_PROJECT).setClass(context, MainActivity.class).putExtra(EXTRA_PATH, path))
                    .build());
            }
        } catch (org.json.JSONException ignored) { /* Keep the previous shortcuts. */ return; }
        try { manager.setDynamicShortcuts(shortcuts); }
        catch (IllegalStateException | IllegalArgumentException ignored) { /* Rate-limited or rejected by the launcher. */ }
    }
}
