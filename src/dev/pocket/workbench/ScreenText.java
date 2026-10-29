package dev.pocket.workbench;

// Adapted from code by Safzan Pirani; see NOTICE.


import dev.pocket.workbench.ghostty.Screen;

/**
 * Text read off a libghostty {@link Screen}: rows for session previews and herdr's status line,
 * read the way Termux's getSelectedText gives them, and the line under a tap for links.
 */
final class ScreenText {

    private ScreenText() {}

    /** Rows {@code from} to {@code to} (inclusive, kept on screen), one line each, trailing blanks dropped. */
    static String rows(Screen s, int from, int to) {
        StringBuilder out = new StringBuilder();
        int first = Math.max(0, from);
        int last = Math.min(s.rows - 1, to);
        for (int row = first; row <= last; row++) {
            row(s, row, -1, out);
            if (row < last) out.append('\n');
        }
        return out.toString();
    }

    /**
     * The logical line under a cell: its row joined with the rows around it that run to the right
     * edge (a wrapped line, or a TUI breaking a long URL), as TerminalView joins them for links.
     * Appends the line to {@code out} and returns the cell's offset in it.
     */
    static int line(Screen s, int col, int row, StringBuilder out) {
        int top = row;
        int bottom = row;
        while (top > 0 && fillsRow(s, top - 1)) top--;
        while (bottom < s.rows - 1 && fillsRow(s, bottom)) bottom++;
        int offset = 0;
        for (int y = top; y <= bottom; y++) {
            int at = row(s, y, y == row ? col : -1, out);
            if (y == row) offset = at;
        }
        return offset;
    }

    /**
     * Appends one row with its trailing blanks dropped, a wide character once and a grapheme whole.
     * Returns where column {@code col} starts in {@code out}, or the row's end when the column is past
     * the text (-1 asks for nothing).
     */
    private static int row(Screen s, int row, int col, StringBuilder out) {
        int base = row * s.cols;
        int start = out.length();
        int at = -1;
        for (int c = 0; c < s.cols; c++) {
            int i = base + c;
            if (c == col) at = out.length();
            if ((s.flags[i] & Screen.SPACER) != 0) continue;
            String grapheme = s.graphemes[i];
            if (grapheme != null) out.append(grapheme);
            else out.appendCodePoint(s.codepoints[i] == 0 ? ' ' : s.codepoints[i]);
        }
        int end = out.length();
        while (end > start && out.charAt(end - 1) == ' ') end--;
        out.setLength(end);
        return Math.min(at < 0 ? end : at, end);
    }

    /** Whether a row's last cell holds text, so its line may continue on the next row. */
    private static boolean fillsRow(Screen s, int row) {
        int i = row * s.cols + s.cols - 1;
        if ((s.flags[i] & Screen.SPACER) != 0) return true;
        int cp = s.codepoints[i];
        return s.graphemes[i] != null || (cp != 0 && cp != ' ');
    }
}
