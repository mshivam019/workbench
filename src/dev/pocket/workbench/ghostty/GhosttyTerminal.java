package dev.pocket.workbench.ghostty;

// Copyright Safzan Pirani. Licensed under Apache-2.0; see LICENSE and NOTICE.

/**
 * One libghostty-vt terminal. The host's output goes in through {@link #write}; a screen to draw
 * comes out through {@link #snapshot}; keys, mouse, paste and focus come back as the bytes to send
 * to the host. Holds native memory until {@link #close}. Not thread-safe: callers serialise every
 * call (the session feeds it from its reader thread and the view snapshots it on the UI thread,
 * both under one lock).
 */
public final class GhosttyTerminal implements AutoCloseable {

    // Event bits from takeEvents().
    public static final int EVENT_BELL = 1;
    public static final int EVENT_TITLE = 1 << 1;
    /** An OSC 52 clipboard write: {@link #takeClipboard}. */
    public static final int EVENT_CLIPBOARD = 1 << 2;
    /** OSC 9 / OSC 777 notify: {@link #takeNotification}. */
    public static final int EVENT_NOTIFICATION = 1 << 3;
    public static final int EVENT_COLORS = 1 << 4;

    // Mode bits from modes().
    public static final int MODE_BRACKETED_PASTE = 1;
    public static final int MODE_APP_CURSOR_KEYS = 1 << 1;
    /** Any mouse tracking (1000/1002/1003): drags and wheel go to the program, not to scrollback. */
    public static final int MODE_MOUSE_TRACKING = 1 << 2;
    public static final int MODE_ALT_SCREEN = 1 << 3;
    public static final int MODE_FOCUS_EVENTS = 1 << 4;
    /** Synchronized output (2026) is open: hold the last frame until it closes. */
    public static final int MODE_SYNC_OUTPUT = 1 << 5;

    // encodeKey actions (Android's KeyEvent actions).
    public static final int KEY_DOWN = 0;
    public static final int KEY_UP = 1;

    // encodeMouse actions and buttons.
    public static final int MOUSE_PRESS = 0;
    public static final int MOUSE_RELEASE = 1;
    public static final int MOUSE_MOTION = 2;
    public static final int MOUSE_LEFT = 1;
    public static final int MOUSE_RIGHT = 2;
    public static final int MOUSE_MIDDLE = 3;
    public static final int MOUSE_WHEEL_UP = 4;
    public static final int MOUSE_WHEEL_DOWN = 5;

    private static final boolean AVAILABLE = load();

    private long mHandle;

    private static boolean load() {
        try {
            System.loadLibrary("workbenchghostty");
            return true;
        } catch (UnsatisfiedLinkError e) {
            return false;
        }
    }

    /** Whether the native library loaded on this device (an ABI without it, or a plain JVM, says false). */
    public static boolean available() {
        return AVAILABLE;
    }

    /**
     * A terminal of {@code cols x rows} cells with up to {@code scrollbackLines} of history,
     * answering as xterm-256color.
     */
    public GhosttyTerminal(int cols, int rows, int scrollbackLines) {
        if (!AVAILABLE) throw new IllegalStateException("libworkbenchghostty is not available");
        mHandle = nativeCreate(cols, rows, scrollbackLines);
        if (mHandle == 0) throw new IllegalStateException("ghostty_terminal_new failed");
    }

    /** Parses the host's output. */
    public void write(byte[] data, int offset, int length) {
        nativeWrite(handle(), data, offset, length);
    }

    /** What the terminal answers the host (device attributes, cursor reports, colour queries); empty when nothing. */
    public byte[] takeReplies() {
        byte[] r = nativeTakeReplies(handle());
        return r == null ? EMPTY : r;
    }

    public void resize(int cols, int rows, int cellWidthPx, int cellHeightPx) {
        nativeResize(handle(), cols, rows, cellWidthPx, cellHeightPx);
    }

    public int cols() { return nativeCols(handle()); }

    public int rows() { return nativeRows(handle()); }

    /** Fills {@code out} with the visible viewport (where the scrollback position puts it). */
    public void snapshot(Screen out) {
        nativeSnapshot(handle(), out);
    }

    /** Moves the viewport through history: negative is up (older), positive down. */
    public void scroll(int deltaRows) {
        nativeScroll(handle(), deltaRows);
    }

    public void scrollToBottom() {
        nativeScrollToBottom(handle());
    }

    /** The {@code EVENT_*} bits raised since the last call, which clears them. */
    public int takeEvents() {
        return nativeTakeEvents(handle());
    }
    public String title() {
        return nativeTitle(handle());
    }

    /** The newest OSC 52 clipboard write, cleared by this call. */
    public String takeClipboard() {
        return nativeTakeClipboard(handle());
    }

    /** The newest desktop notification as {@code {title, body}} (title may be empty), cleared by this call. */
    public String[] takeNotification() {
        return nativeTakeNotification(handle());
    }

    /** The {@code MODE_*} bits in force now. */
    public int modes() {
        return nativeModes(handle());
    }

    /**
     * The bytes for one key, honouring the program's modes (application cursor keys, kitty keyboard
     * protocol, modifyOtherKeys). {@code keyCode} and {@code metaState} are Android's; {@code text}
     * is what the key types, if anything. Null when the key sends nothing.
     */
    public byte[] encodeKey(int keyCode, int action, int metaState, int unshiftedCodepoint, String text) {
        return nativeEncodeKey(handle(), keyCode, action, metaState, unshiftedCodepoint, text);
    }

    /** The bytes for one mouse event at a cell, in the program's mouse format; null when it is not tracking the mouse. */
    public byte[] encodeMouse(int action, int button, int col, int row, int metaState) {
        return nativeEncodeMouse(handle(), action, button, col, row, metaState);
    }

    /** Pasted text as bytes: bracketed when the program asked for it, unsafe control characters removed. */
    public byte[] encodePaste(String text) {
        return nativeEncodePaste(handle(), text);
    }

    /** Focus in/out report; null unless the program enabled focus events. */
    public byte[] encodeFocus(boolean gained) {
        return nativeEncodeFocus(handle(), gained);
    }

    /** The OSC 8 link under a viewport cell, or null. */
    public String hyperlinkAt(int col, int row) {
        return nativeHyperlinkAt(handle(), col, row);
    }

    /** Selects from one viewport cell to another (inclusive, reading order); later snapshots mark it {@link Screen#SELECTED}. */
    public void select(int fromCol, int fromRow, int toCol, int toRow) {
        nativeSelect(handle(), fromCol, fromRow, toCol, toRow);
    }

    /** Selects the word under a viewport cell; false when there is none. */
    public boolean selectWord(int col, int row) {
        return nativeSelectWord(handle(), col, row);
    }

    public void clearSelection() {
        nativeClearSelection(handle());
    }

    /** The selected text with soft wraps joined, or null when nothing is selected. */
    public String selectionText() {
        return nativeSelectionText(handle());
    }

    /**
     * The colours programs see as the defaults: ARGB foreground, background and cursor, and the
     * 16 ANSI colours (the rest of the 256 follow xterm's cube and grey ramp).
     */
    public void setColors(int foreground, int background, int cursor, int[] ansi16) {
        nativeSetColors(handle(), foreground, background, cursor, ansi16);
    }

    @Override
    public void close() {
        if (mHandle == 0) return;
        nativeFree(mHandle);
        mHandle = 0;
    }

    private long handle() {
        if (mHandle == 0) throw new IllegalStateException("terminal closed");
        return mHandle;
    }

    private static final byte[] EMPTY = new byte[0];

    private static native long nativeCreate(int cols, int rows, int scrollbackLines);
    private static native void nativeFree(long handle);
    private static native void nativeWrite(long handle, byte[] data, int offset, int length);
    private static native byte[] nativeTakeReplies(long handle);
    private static native void nativeResize(long handle, int cols, int rows, int cellWidthPx, int cellHeightPx);
    private static native int nativeCols(long handle);
    private static native int nativeRows(long handle);
    private static native void nativeSnapshot(long handle, Screen out);
    private static native void nativeScroll(long handle, int deltaRows);
    private static native void nativeScrollToBottom(long handle);
    private static native int nativeTakeEvents(long handle);
    private static native String nativeTitle(long handle);
    private static native String nativeTakeClipboard(long handle);
    private static native String[] nativeTakeNotification(long handle);
    private static native int nativeModes(long handle);
    private static native byte[] nativeEncodeKey(long handle, int keyCode, int action, int metaState, int unshiftedCodepoint, String text);
    private static native byte[] nativeEncodeMouse(long handle, int action, int button, int col, int row, int metaState);
    private static native byte[] nativeEncodePaste(long handle, String text);
    private static native byte[] nativeEncodeFocus(long handle, boolean gained);
    private static native String nativeHyperlinkAt(long handle, int col, int row);
    private static native void nativeSelect(long handle, int fromCol, int fromRow, int toCol, int toRow);
    private static native boolean nativeSelectWord(long handle, int col, int row);
    private static native void nativeClearSelection(long handle);
    private static native String nativeSelectionText(long handle);
    private static native void nativeSetColors(long handle, int foreground, int background, int cursor, int[] ansi16);
}
