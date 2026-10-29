package dev.pocket.workbench;

// Adapted from code by Safzan Pirani; see NOTICE.

import android.graphics.Typeface;
import android.view.KeyEvent;
import android.view.View;


/**
 * A view that shows one {@link Terminal}, as Line mode and the terminal page drive it: Termux's
 * TerminalView ({@link TermuxSurface}) or {@link GhosttyTerminalView}.
 */
interface TerminalSurface {
    View view();

    /** The terminal shown, or null before one is attached. */
    Terminal terminal();

    /**
     * Shows a terminal of this surface's engine. When it is a different one, the line reset hook
     * runs first and the session changed hook after.
     */
    void attach(Terminal terminal);

    void setTextSize(int px);

    void setTypeface(Typeface typeface);

    /** New output: redraw. */
    void onScreenUpdated();

    /** A key from the toolbar or Line mode, with the toolbar's sticky Ctrl and Alt applied. */
    boolean onKeyDown(int keyCode, KeyEvent event);

    /** Types one code point with the toolbar's sticky Ctrl and Alt applied. */
    void inputCodePoint(int codePoint);

    /** Runs whenever the shell's line may have changed behind Line mode (control keys, mouse, another session). */
    void setLineResetHook(Runnable hook);

    /** Runs after another terminal is attached. */
    void setSessionChangedHook(Runnable hook);

    /** Replaces the view's own keyboard toggle (three-finger tap). */
    void setKeyboardToggleOverride(Runnable toggle);
}
