package dev.pocket.workbench;

// Adapted from code by Safzan Pirani; see NOTICE.

/**
 * When a libghostty session draws. However fast the host writes, at most one frame waits at a
 * time. While the program holds synchronized output (mode 2026) the last frame stays up until the
 * update closes, or for at most {@link #SYNC_HOLD_MS} as in Ghostty, so a program that dies
 * mid-update cannot freeze the screen. The user's own scrolling and selecting draw at once.
 */
final class FrameGate {

    static final long SYNC_HOLD_MS = 1000;
    /** {@link #frame}: snapshot and draw now. */
    static final long DRAW = 0;
    /** {@link #frame}: nothing changed since the last frame. */
    static final long SKIP = -1;

    private boolean mDirty;
    private boolean mPosted;
    private boolean mForce;
    private long mSyncSince = -1;

    /** Output changed the screen (any thread). True when the caller must schedule a frame. */
    synchronized boolean dirty() {
        mDirty = true;
        if (mPosted) return false;
        mPosted = true;
        return true;
    }

    /** The user scrolled, selected or resized: like {@link #dirty}, and the next frame ignores a held update. */
    synchronized boolean touched() {
        mForce = true;
        return dirty();
    }

    /**
     * At frame time: {@link #DRAW}, {@link #SKIP}, or the milliseconds to wait before asking again
     * while synchronized output is open. Output that arrives meanwhile schedules its own frame.
     */
    synchronized long frame(boolean syncOpen, long now) {
        mPosted = false;
        if (!mDirty) return SKIP;
        if (!syncOpen) {
            mSyncSince = -1;
        } else if (!mForce) {
            if (mSyncSince < 0) mSyncSince = now;
            long left = mSyncSince + SYNC_HOLD_MS - now;
            if (left > 0) return left;
        }
        mDirty = false;
        mForce = false;
        return DRAW;
    }
}
