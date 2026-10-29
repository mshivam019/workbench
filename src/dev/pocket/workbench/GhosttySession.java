package dev.pocket.workbench;

// Adapted from code by Safzan Pirani; see NOTICE.

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Choreographer;



import dev.pocket.workbench.ghostty.GhosttyTerminal;
import dev.pocket.workbench.ghostty.Screen;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * A terminal drawn by libghostty. The host's output arrives from an {@link LocalPty} on its
 * reader thread and goes into a {@link GhosttyTerminal}; at most once per vsync the screen is
 * snapshotted on the UI thread, where {@link GhosttyTerminalView} draws it. Bytes for the host go
 * out on a writer thread, since the UI thread may not touch the socket. Like a Termux session, it
 * starts when the view first knows its size. Every call into the terminal holds {@link #mLock}.
 */
final class GhosttySession implements Terminal {

    /** What the session reports to Sessions, on the UI thread. */
    interface Events {
        /** A new frame is in {@link #screen}. */
        void onScreen();
        void onTitle();
        void onFinished();
        /** The program copied text (OSC 52). */
        void onClipboard(String text);
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private final LocalPty mShell;
    private final int mScrollback;
    private final Events mEvents;
    private final Object mLock = new Object();
    /** Null until the first size, and again once finished. */
    private GhosttyTerminal mTerminal;
    private boolean mStarted;
    /** The last frame; read and written on the UI thread only. */
    private final Screen mScreen = new Screen();
    private final FrameGate mGate = new FrameGate();
    private final ExecutorService mWriter = Executors.newSingleThreadExecutor(r -> new Thread(r, "workbench-ghostty-write"));
    /** Keys typed while connecting wait for the connection, as a Termux session queues them. */
    private final CountDownLatch mConnected = new CountDownLatch(1);
    private volatile boolean mRunning = true;
    private volatile boolean mFinishing;
    private String mTitle;

    private final Choreographer.FrameCallback mFrame = frameTime -> frame();
    private final Runnable mSchedule = () -> {
        Choreographer choreographer = Choreographer.getInstance();
        choreographer.removeFrameCallback(mFrame);
        choreographer.postFrameCallback(mFrame);
    };

    GhosttySession(LocalPty shell, int scrollback, Events events) {
        mShell = shell;
        mScrollback = scrollback;
        mEvents = events;
    }

    // ---- Terminal ----

    @Override
    public boolean isRunning() {
        return mRunning;
    }

    @Override
    public void write(String text) {
        input(text.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public void paste(String text) {
        byte[] bytes;
        synchronized (mLock) {
            if (mTerminal == null) return;
            bytes = mTerminal.encodePaste(text);
        }
        input(bytes);
    }
    @Override
    public String title() {
        return mTitle;
    }
    @Override
    public String rows(int from, int to) {
        return mScreen.cols == 0 ? "" : ScreenText.rows(mScreen, from, to);
    }

    @Override
    public int rowCount() {
        return mScreen.rows;
    }

    @Override
    public void finish() {
        boolean started;
        synchronized (mLock) {
            if (!mRunning) {
                if (mTerminal != null) mTerminal.close();
                mTerminal = null;
                return;
            }
            if (mFinishing) return;
            mFinishing = true;
            started = mStarted;
        }
        // isRunning stays true until the reader has drained output and reaped the child.
        mShell.close();
        mWriter.shutdownNow();
        mConnected.countDown();
        if (!started) closed(-1);
    }

    boolean isFinishing() {
        return mFinishing && mRunning;
    }

    // ---- the view's side, on the UI thread ----

    /** The last frame. Its arrays are reused, so read it on the UI thread only. */
    Screen screen() {
        return mScreen;
    }

    /** The view's grid changed. The first size starts the terminal and opens the connection. */
    void resize(int cols, int rows, int cellWidth, int cellHeight) {
        boolean first;
        synchronized (mLock) {
            if (!mRunning || mFinishing) return;
            first = !mStarted;
            mStarted = true;
            if (first) mTerminal = create(cols, rows);
            if (mTerminal == null) return;
            if (first) applyColors();
            // The first call also tells libghostty the cell size in pixels, which creation does not take.
            mTerminal.resize(cols, rows, cellWidth, cellHeight);
        }
        if (first) start(cols, rows);
        else mShell.resize(cols, rows);
        touched();
    }

    /** A new terminal; null (and the session ends) when libghostty cannot make one. */
    private GhosttyTerminal create(int cols, int rows) {
        try {
            return new GhosttyTerminal(cols, rows, mScrollback);
        } catch (IllegalStateException e) {
            android.util.Log.w("workbench-ghostty", "terminal not created: " + e.getMessage());
            closed(-1);
            return null;
        }
    }

    /** Applies the app theme's terminal colours, which may have changed since the session opened. */
    void refreshColors() {
        synchronized (mLock) {
            if (mTerminal != null) applyColors();
        }
        touched();
    }

    /** The {@code MODE_*} bits in force, 0 before the terminal starts. */
    int modes() {
        synchronized (mLock) {
            return mTerminal == null ? 0 : mTerminal.modes();
        }
    }

    /** One key, encoded for the program's keyboard modes; false when it sends nothing. */
    boolean key(int keyCode, int action, int metaState, int unshiftedCodePoint, String text) {
        byte[] bytes;
        synchronized (mLock) {
            if (mTerminal == null) return false;
            bytes = mTerminal.encodeKey(keyCode, action, metaState, unshiftedCodePoint, text);
        }
        if (bytes == null || bytes.length == 0) return false;
        if (action == GhosttyTerminal.KEY_DOWN) input(bytes);
        else send(bytes);
        return true;
    }

    /** One mouse event at a cell; false when the program is not tracking the mouse. */
    boolean mouse(int action, int button, int col, int row, int metaState) {
        byte[] bytes;
        synchronized (mLock) {
            if (mTerminal == null) return false;
            bytes = mTerminal.encodeMouse(action, button, col, row, metaState);
        }
        if (bytes == null || bytes.length == 0) return false;
        send(bytes);
        return true;
    }

    void focus(boolean gained) {
        byte[] bytes;
        synchronized (mLock) {
            if (mTerminal == null) return;
            bytes = mTerminal.encodeFocus(gained);
        }
        if (bytes != null && bytes.length > 0) send(bytes);
    }

    /** Moves the viewport through history: negative is up. */
    void scroll(int rows) {
        synchronized (mLock) {
            if (mTerminal == null) return;
            mTerminal.scroll(rows);
        }
        touched();
    }
    String hyperlinkAt(int col, int row) {
        synchronized (mLock) {
            return mTerminal == null ? null : mTerminal.hyperlinkAt(col, row);
        }
    }

    boolean selectWord(int col, int row) {
        boolean selected;
        synchronized (mLock) {
            selected = mTerminal != null && mTerminal.selectWord(col, row);
        }
        touched();
        return selected;
    }

    void clearSelection() {
        synchronized (mLock) {
            if (mTerminal != null) mTerminal.clearSelection();
        }
        touched();
    }
    String selectionText() {
        synchronized (mLock) {
            return mTerminal == null ? null : mTerminal.selectionText();
        }
    }

    // ---- internals ----

    private void applyColors() {
        mTerminal.setColors(TerminalPalette.FOREGROUND, TerminalPalette.BACKGROUND, TerminalPalette.CURSOR, TerminalPalette.ANSI);
    }

    private void start(int cols, int rows) {
        LocalPty.Sink sink = new LocalPty.Sink() {
            @Override public void onOutput(byte[] data, int offset, int count) { output(data, offset, count); }
            @Override public void onClosed(int exitStatus) { closed(exitStatus); }
        };
        // Everything written from now on waits for the connection.
        try {
            mWriter.execute(() -> {
                try { mConnected.await(); } catch (InterruptedException ignored) { }
            });
        } catch (RejectedExecutionException ignored) {
            closed(-1);
            return;
        }
        new Thread(() -> {
            try {
                mShell.start(cols, rows, sink);
            } catch (IOException e) {
                byte[] message = ("\r\n[Connection failed: " + e.getMessage() + "]\r\n").getBytes(StandardCharsets.UTF_8);
                sink.onOutput(message, 0, message.length);
                sink.onClosed(-1);
            } finally {
                mConnected.countDown();
            }
        }, "workbench-ghostty-connect").start();
    }

    /** The host's output, on the reader thread. */
    private void output(byte[] data, int offset, int count) {
        byte[] replies;
        int events;
        String title = null;
        String clipboard = null;
        synchronized (mLock) {
            if (mTerminal == null) return;
            mTerminal.write(data, offset, count);
            replies = mTerminal.takeReplies();
            events = mTerminal.takeEvents();
            if ((events & GhosttyTerminal.EVENT_TITLE) != 0) title = mTerminal.title();
            if ((events & GhosttyTerminal.EVENT_CLIPBOARD) != 0) clipboard = mTerminal.takeClipboard();
        }
        if (replies.length > 0) send(replies);
        // Agent results use the app chat surface; terminal title and clipboard events stay local.
        if ((events & GhosttyTerminal.EVENT_TITLE) != 0) {
            String t = title;
            MAIN.post(() -> {
                mTitle = t;
                mEvents.onTitle();
            });
        }
        if (clipboard != null) {
            String text = clipboard;
            MAIN.post(() -> mEvents.onClipboard(text));
        }
        if (mGate.dirty()) MAIN.post(mSchedule);
    }

    /** The connection ended, on the reader thread: say so on the screen, as a Termux session does. */
    private void closed(int exitStatus) {
        MAIN.post(() -> {
            if (!mRunning) return;
            mRunning = false;
            mConnected.countDown();
            mWriter.shutdownNow();
            MAIN.removeCallbacks(mSchedule);
            Choreographer.getInstance().removeFrameCallback(mFrame);
            String description = "\r\n[Process completed";
            if (exitStatus > 0) description += " (code " + exitStatus + ")";
            else if (exitStatus < 0) description += " (exit status unavailable)";
            byte[] bytes = (description + "]").getBytes(StandardCharsets.UTF_8);
            synchronized (mLock) {
                if (mTerminal != null) {
                    mTerminal.write(bytes, 0, bytes.length);
                    mTerminal.snapshot(mScreen);
                    mTerminal.close();
                    mTerminal = null;
                }
            }
            mEvents.onScreen();
            mEvents.onFinished();
        });
    }

    /** What the user typed or pasted: back to the live screen, then to the host. */
    private void input(byte[] bytes) {
        boolean moved;
        synchronized (mLock) {
            if (mTerminal == null) return;
            moved = mScreen.scrolledUp > 0;
            if (moved) mTerminal.scrollToBottom();
        }
        if (moved) touched();
        send(bytes);
    }

    private void send(byte[] bytes) {
        if (!mRunning || mFinishing) return;
        try {
            mWriter.execute(() -> mShell.write(bytes, 0, bytes.length));
        } catch (RejectedExecutionException ignored) {
            // Finished between the check and the write.
        }
    }

    /** A user change to draw now (any thread). */
    private void touched() {
        if (mGate.touched()) MAIN.post(mSchedule);
    }

    /** Snapshots the screen unless synchronized output holds it. */
    private void frame() {
        long wait;
        synchronized (mLock) {
            if (mTerminal == null) return;
            boolean sync = (mTerminal.modes() & GhosttyTerminal.MODE_SYNC_OUTPUT) != 0;
            wait = mGate.frame(sync, SystemClock.uptimeMillis());
            if (wait == FrameGate.DRAW) mTerminal.snapshot(mScreen);
        }
        if (wait == FrameGate.DRAW) mEvents.onScreen();
        else if (wait > 0) MAIN.postDelayed(mSchedule, wait);
    }
}
