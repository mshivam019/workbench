package dev.pocket.workbench;

import android.app.Activity;
import android.os.Bundle;
import android.view.WindowInsets;
import android.widget.LinearLayout;

/** Full-page host for the same terminal used inside Chat. */
public final class TerminalActivity extends Activity {
    static boolean hasLiveSession(String project) { return TerminalPane.hasProjectSession(project); }
    static boolean hasTailscaleDaemonSession() { return TerminalPane.hasTailscaleDaemonSession(); }
    static void endTailscaleDaemonSession() { TerminalPane.endTailscaleDaemonSession(); }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        AppLog.init(this); AppLog.event("terminal_screen_create");
        String project = getIntent().getStringExtra("project");
        if (project == null) project = MainActivity.HOME;
        String key = getIntent().getStringExtra("sessionKey");
        if (key == null) key = project;
        if (getIntent().getBooleanExtra("requireExisting", false) && !TerminalPane.hasLiveSession(key)) {
            android.widget.Toast.makeText(this, "This terminal session has ended.", android.widget.Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        String title = getIntent().getStringExtra("title");
        if (title == null) title = project.substring(project.lastIndexOf('/') + 1);
        String command = getIntent().getStringExtra("command");
        if (command == null) command = "exec /bin/bash -l";
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(WorkbenchUi.terminalColors(this)[0]);
        int padding = Math.round(8 * getResources().getDisplayMetrics().density);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets i = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
            view.setPadding(padding, i.top, padding, i.bottom);
            return insets;
        });
        root.addView(new TerminalPane(this, project, key, title, command, false, this::finish, this::finish), new LinearLayout.LayoutParams(-1, -1));
        setContentView(root); root.requestApplyInsets();
    }
    @Override protected void onStop() { AppLog.event("terminal_screen_stop"); super.onStop(); }
}
