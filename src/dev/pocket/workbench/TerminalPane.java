package dev.pocket.workbench;

import android.app.AlertDialog;
import android.content.*;
import android.graphics.Typeface;
import android.view.*;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Shared terminal chrome and process ownership for full-page and embedded terminals. */
final class TerminalPane extends LinearLayout {
    private static final HashMap<String, Holder> SESSIONS = new HashMap<>();
    private static final String TAILSCALE_DAEMON = "command:tailscale:daemon";
    private final String sessionKey, displayTitle;
    private final Runnable onEnd;
    private final Holder holder;
    private final GhosttyTerminalView terminal;
    private final TextView status;
    private Button control;
    private ImageButton keyboardControl;
    private boolean controlArmed;
    private int fontPixels;
    private String lastStatus = "";
    private final int[] chrome;

    static String chatKey(String project, String engine) { return "chat:" + engine + ":" + project; }
    static boolean hasLiveSession(String key) { Holder h = SESSIONS.get(key); return h != null && h.session.isRunning(); }
    static final class SessionInfo {
        final String key, project, title;
        final boolean chat, closing;
        SessionInfo(String key, Holder holder) {
            this.key = key; project = holder.project; title = holder.title;
            chat = holder.chat; closing = holder.session.isFinishing();
        }
    }
    static List<SessionInfo> activeSessions() {
        ArrayList<SessionInfo> active = new ArrayList<>();
        for (java.util.Map.Entry<String, Holder> entry : SESSIONS.entrySet())
            if (entry.getValue().session.isRunning()) active.add(new SessionInfo(entry.getKey(), entry.getValue()));
        return active;
    }
    static boolean isSessionEnding(String key) { Holder h = SESSIONS.get(key); return h != null && h.session.isFinishing(); }
    /** The last {@code lines} non-blank screen rows of a live session, or null; read on the UI thread. */
    static String screenTail(String key, int lines) {
        Holder h = SESSIONS.get(key);
        if (h == null || !h.session.isRunning()) return null;
        String[] rows = h.session.rows(0, h.session.rowCount() - 1).split("\n", -1);
        int end = rows.length;
        while (end > 0 && rows[end - 1].trim().isEmpty()) end--;
        return String.join("\n", java.util.Arrays.asList(rows).subList(Math.max(0, end - lines), end));
    }
    /** Requests an owned PTY's exit; completion runs on the UI thread only after it is reaped. */
    static boolean endSession(String key, Runnable onReaped) {
        Holder h = SESSIONS.get(key);
        if (h == null || !h.session.isRunning()) { onReaped.run(); return false; }
        h.completions.add(onReaped);
        endOwnedSession(key, h);
        return true;
    }
    static void closeSession(String key) { Holder h = SESSIONS.get(key); if (h != null) endOwnedSession(key, h); }
    static boolean hasChatSession(String project) {
        for (Holder h : SESSIONS.values()) if (h.chat && h.project.equals(project) && h.session.isRunning()) return true;
        return false;
    }
    static boolean hasProjectSession(String project) { return hasLiveSession(project) || hasChatSession(project); }
    static boolean hasTailscaleDaemonSession() { return hasLiveSession(TAILSCALE_DAEMON); }
    static void endTailscaleDaemonSession() { Holder h = SESSIONS.get(TAILSCALE_DAEMON); if (h != null) endOwnedSession(TAILSCALE_DAEMON, h); }
    private static void changed(Context context) {
        context.getSharedPreferences(RuntimeService.PREFS, 0).edit().putLong("terminalRevision", System.nanoTime()).apply();
    }
    private static void endOwnedSession(String key, Holder owned) {
        if (SESSIONS.get(key) != owned || owned.ending) return;
        owned.ending = true;
        if (!owned.session.isRunning()) { owned.onFinished(); return; }
        owned.session.finish();
        changed(owned.context);
        TerminalPane pane = owned.pane.get();
        if (pane != null) pane.updateStatus();
    }

    private static final class Holder implements GhosttySession.Events {
        final Context context;
        final String key, project, title;
        final boolean chat;
        final LocalPty transport;
        final GhosttySession session;
        WeakReference<TerminalPane> pane = new WeakReference<>(null);
        final ArrayList<Runnable> completions = new ArrayList<>();
        boolean ending, connected;
        Holder(Context context, String project, String key, String title, String command, boolean chat) {
            this.context = context.getApplicationContext();
            this.project = project;
            this.key = key;
            this.title = title;
            this.chat = chat;
            transport = new LocalPty(this.context, project, command);
            session = new GhosttySession(transport, 5000, this);
        }
        public void onScreen() {
            TerminalPane p = pane.get();
            if (p != null) {
                p.terminal.onScreenUpdated();
                if (!connected && transport.isConnected()) { connected = true; p.updateStatus(); }
            }
        }
        public void onTitle() { TerminalPane p = pane.get(); if (p != null) p.updateStatus(); }
        public void onFinished() {
            if ((ending || chat) && SESSIONS.get(key) == this) SESSIONS.remove(key);
            if (chat) {
                String engine = key.substring(5, key.indexOf(':', 5));
                SharedPreferences prefs = context.getSharedPreferences(RuntimeService.PREFS, 0);
                SharedPreferences.Editor edit = prefs.edit().putBoolean("chatSynced:" + engine + ":" + project, false)
                    .remove("chatSyncError:" + engine + ":" + project);
                if (engine.equals(prefs.getString("chatTerminalView:" + project, ""))) edit.remove("chatTerminalView:" + project);
                edit.apply();
            }
            changed(context);
            TerminalPane p = pane.get();
            if (p != null) p.updateStatus();
            // A handoff owns navigation when it supplied a completion callback.
            boolean handoff = !completions.isEmpty();
            ArrayList<Runnable> ready = new ArrayList<>(completions);
            completions.clear();
            for (Runnable completion : ready) completion.run();
            if (!handoff && p != null && (ending || chat)) p.onEnd.run();
        }
        public void onClipboard(String text) {
            TerminalPane p = pane.get();
            if (p != null) new AlertDialog.Builder(p.getContext()).setTitle("Copy from terminal?").setMessage("The terminal program requested access to your clipboard.")
                .setNegativeButton("Cancel", null).setPositiveButton("Copy", (d, w) -> p.getContext().getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("terminal", text))).show();
        }
    }

    TerminalPane(Context context, String project, String key, String title, String command, boolean chat, Runnable back, Runnable onEnd) {
        super(context);
        sessionKey = key;
        displayTitle = title;
        this.onEnd = onEnd;
        chrome = WorkbenchUi.terminalColors(context);
        setOrientation(VERTICAL);
        setBackgroundColor(chrome[0]);
        Holder existing = SESSIONS.get(key);
        if (existing == null || !existing.session.isRunning()) {
            if (existing != null) existing.session.finish();
            existing = new Holder(context, project, key, title, command, chat);
            SESSIONS.put(key, existing);
            changed(context);
        }
        holder = existing;
        LinearLayout top = new LinearLayout(context);
        top.setGravity(Gravity.CENTER_VERTICAL);
        if (back != null) top.addView(icon(R.drawable.ic_arrow_back, "Back", back), new LinearLayout.LayoutParams(dp(48), dp(48)));
        TextView heading = new TextView(context);
        heading.setText(title); heading.setTextColor(chrome[1]); heading.setTextSize(16); heading.setSingleLine(true);
        heading.setEllipsize(android.text.TextUtils.TruncateAt.END); heading.setPadding(dp(back != null ? 4 : 12), 0, dp(8), 0);
        top.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
        top.addView(icon(R.drawable.ic_content_copy, "Copy screen", () -> {
            String text = holder.session.rows(0, holder.session.rowCount() - 1);
            context.getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("terminal", text));
            Toast.makeText(context, "Screen copied", Toast.LENGTH_SHORT).show();
        }), new LinearLayout.LayoutParams(dp(48), dp(48)));
        top.addView(icon(R.drawable.ic_power, "End session", this::endSession), new LinearLayout.LayoutParams(dp(48), dp(48)));
        addView(top);
        status = new TextView(context);
        status.setTextColor(chrome[2]); status.setTextSize(12); status.setPadding(dp(12), 0, dp(12), dp(6)); status.setVisibility(GONE); addView(status);
        fontPixels = dp(13);
        terminal = new GhosttyTerminalView(context, new GhosttyTerminalView.Client() {
            public boolean readControlKey() { boolean pressed = controlArmed; controlArmed = false; if (control != null) control.setText("Ctrl"); return pressed; }
            public boolean readAltKey() { return false; }
            public float onScale(float scale) {
                if (scale > 1.12f || scale < 0.89f) { fontPixels = Math.max(dp(8), Math.min(dp(24), fontPixels + (scale > 1 ? dp(1) : -dp(1)))); terminal.setTextSize(fontPixels); return 1f; }
                return scale;
            }
            public void onSingleTapUp(MotionEvent event) { showKeyboard(); }
        });
        terminal.setFocusable(true); terminal.setFocusableInTouchMode(true);
        terminal.setContentDescription(chat ? title + " terminal" : "Terminal");
        terminal.setTextSize(fontPixels); terminal.setTypeface(TerminalFonts.get(context));
        terminal.setTapHandler(this::openLink);
        addView(terminal, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout keys = new LinearLayout(context);
        control = button("Ctrl", () -> { controlArmed = !controlArmed; control.setText(controlArmed ? "Ctrl •" : "Ctrl"); terminal.requestFocus(); });
        addKey(keys, control); addKey(keys, button("Esc", () -> key(KeyEvent.KEYCODE_ESCAPE)));
        addKey(keys, button("Tab", () -> key(KeyEvent.KEYCODE_TAB))); addKey(keys, button("←", () -> key(KeyEvent.KEYCODE_DPAD_LEFT)));
        addKey(keys, button("↓", () -> key(KeyEvent.KEYCODE_DPAD_DOWN))); addKey(keys, button("↑", () -> key(KeyEvent.KEYCODE_DPAD_UP)));
        addKey(keys, button("→", () -> key(KeyEvent.KEYCODE_DPAD_RIGHT))); addKey(keys, keyboardButton()); keys.setGravity(Gravity.CENTER);
        HorizontalScrollView keyStrip = new HorizontalScrollView(context); keyStrip.setFillViewport(true); keyStrip.setHorizontalScrollBarEnabled(false);
        keyStrip.addView(keys, new HorizontalScrollView.LayoutParams(-2, -2)); addView(keyStrip);
        terminal.attach(holder.session);
        updateStatus();
    }
    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow(); holder.pane = new WeakReference<>(this); terminal.onScreenUpdated(); terminal.requestFocus(); updateStatus();
    }
    @Override protected void onDetachedFromWindow() {
        if (holder.pane.get() == this) holder.pane.clear();
        getContext().getSystemService(InputMethodManager.class).hideSoftInputFromWindow(terminal.getWindowToken(), 0);
        terminal.clearFocus(); super.onDetachedFromWindow();
    }
    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }
    private Button button(String label, Runnable action) {
        Button b = new Button(getContext()); b.setText(label); b.setTextSize(12); b.setAllCaps(false); b.setTextColor(chrome[1]); b.setMinHeight(dp(48));
        b.setBackgroundTintList(android.content.res.ColorStateList.valueOf(chrome[3])); b.setOnClickListener(v -> action.run()); return b;
    }
    private ImageButton icon(int drawable, String description, Runnable action) {
        ImageButton b = new ImageButton(getContext()); b.setImageResource(drawable); b.setContentDescription(description);
        b.setImageTintList(android.content.res.ColorStateList.valueOf(chrome[1]));
        android.util.TypedValue ripple = new android.util.TypedValue();
        getContext().getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true);
        b.setBackgroundResource(ripple.resourceId); b.setOnClickListener(v -> action.run()); return b;
    }
    private ImageButton keyboardButton() {
        keyboardControl = new ImageButton(getContext()); keyboardControl.setImageResource(R.drawable.ic_keyboard); keyboardControl.setContentDescription("Show or hide keyboard");
        keyboardControl.setImageTintList(android.content.res.ColorStateList.valueOf(chrome[1])); keyboardControl.setBackgroundTintList(android.content.res.ColorStateList.valueOf(chrome[3]));
        keyboardControl.setOnClickListener(v -> toggleKeyboard()); return keyboardControl;
    }
    private void addKey(LinearLayout row, View key) { int padding = key instanceof ImageButton ? 12 : 4; key.setPadding(dp(padding), dp(4), dp(padding), dp(4)); row.addView(key, new LinearLayout.LayoutParams(dp(48), dp(48))); }
    private void key(int code) { terminal.requestFocus(); terminal.onKeyDown(code, new KeyEvent(KeyEvent.ACTION_DOWN, code)); terminal.onKeyUp(code, new KeyEvent(KeyEvent.ACTION_UP, code)); }
    private void showKeyboard() { terminal.requestFocus(); getContext().getSystemService(InputMethodManager.class).showSoftInput(terminal, InputMethodManager.SHOW_IMPLICIT); }
    private void toggleKeyboard() { WindowInsets insets = terminal.getRootWindowInsets(); if (insets != null && insets.isVisible(WindowInsets.Type.ime())) getContext().getSystemService(InputMethodManager.class).hideSoftInputFromWindow(terminal.getWindowToken(), 0); else showKeyboard(); }
    private static final Pattern URL = Pattern.compile("https?://[^\\s<>\"']+");
    private boolean openLink(String hyperlink, String line, int offset) {
        String target = hyperlink;
        if (target == null || target.isEmpty()) { Matcher matches = URL.matcher(line); target = null; while (matches.find()) if (offset >= matches.start() && offset < matches.end()) { target = matches.group(); break; } }
        if (target == null) return false;
        android.net.Uri uri = android.net.Uri.parse(target);
        if (!("https".equals(uri.getScheme()) || "http".equals(uri.getScheme())) || uri.getHost() == null) return false;
        new AlertDialog.Builder(getContext()).setTitle("Open link?").setMessage("Open " + uri.getHost() + " in your browser?").setNegativeButton("Cancel", null).setPositiveButton("Open", (dialog, which) -> {
            try { getContext().startActivity(new Intent(Intent.ACTION_VIEW, uri)); } catch (ActivityNotFoundException error) { Toast.makeText(getContext(), "No browser is available for this link.", Toast.LENGTH_LONG).show(); }
        }).show(); return true;
    }
    private void updateStatus() {
        String value = !holder.session.isRunning() ? "Session ended" : holder.session.isFinishing() ? "Ending session…" : holder.transport.isConnected() ? "" : "Connecting…";
        if (!value.equals(lastStatus)) { lastStatus = value; status.setText(value); status.setVisibility(value.isEmpty() ? GONE : VISIBLE); }
    }
    private void endSession() {
        new AlertDialog.Builder(getContext()).setTitle("End this session?").setMessage("Stops the shell and anything running in it.")
            .setNegativeButton("Cancel", null).setPositiveButton("End session", (d, w) -> endOwnedSession(sessionKey, holder)).show();
    }
}
