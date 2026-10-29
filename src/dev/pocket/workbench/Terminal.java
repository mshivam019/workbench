package dev.pocket.workbench;

// Adapted from code by Safzan Pirani; see NOTICE.


/**
 * One open terminal, whichever engine runs it: Termux's emulator ({@link TermuxTerminal}) or
 * libghostty ({@link GhosttySession}). Sessions, Line mode and the terminal page talk to this, so
 * neither engine is special-cased. Called on the UI thread.
 */
public interface Terminal {

    /** True until the host side ends, including before the connection is up. */
    boolean isRunning();

    /** Text or escape sequences for the host, as UTF-8. Dropped once the terminal has ended. */
    void write(String text);

    /** Pasted text: bracketed when the program asked for it, unsafe control characters removed. Nothing before the terminal starts. */
    void paste(String text);

    /** The window title the program set, or null. */
    String title();

    /**
     * The screen rows {@code from} to {@code to} (inclusive) as text, one line per row with its
     * trailing blanks dropped; empty before the terminal starts.
     */
    String rows(int from, int to);

    /** Rows on the screen; 0 before the terminal starts. */
    int rowCount();

    /** Closes the connection and frees what the engine holds. */
    void finish();
}
