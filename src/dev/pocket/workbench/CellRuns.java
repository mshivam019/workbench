package dev.pocket.workbench;

// Adapted from code by Safzan Pirani; see NOTICE.


import dev.pocket.workbench.ghostty.Screen;

/**
 * Splits one row of a libghostty {@link Screen} into draw runs, so the view makes one draw call
 * per run rather than per cell. Reused row after row: the arrays grow with the grid and are never
 * reallocated otherwise. A run covers columns {@code [start, end)}.
 */
final class CellRuns {

    /** Flags that change how text looks; a text run never spans a change in them. */
    static final int TEXT_STYLE = Screen.BOLD | Screen.ITALIC | Screen.FAINT | Screen.UNDERLINE | Screen.UNDERLINE_STYLE_MASK
        | Screen.STRIKETHROUGH | Screen.INVISIBLE | Screen.SELECTED;

    int count;
    int[] start = new int[0];
    int[] end = new int[0];
    /** A text run of one cell that is not plain ASCII: the view fits its glyph to the cell. */
    boolean[] single = new boolean[0];
    /** A text run of spaces only: nothing to draw unless it is underlined or struck through. */
    boolean[] blank = new boolean[0];

    /** A cell's background as drawn: a selected cell shows its foreground there. */
    static int background(Screen s, int i) {
        return (s.flags[i] & Screen.SELECTED) != 0 ? s.fg[i] : s.bg[i];
    }

    /** A cell's text colour as drawn: a selected cell shows its background there. */
    static int foreground(Screen s, int i) {
        return (s.flags[i] & Screen.SELECTED) != 0 ? s.bg[i] : s.fg[i];
    }

    /** Printable ASCII or empty: one glyph a monospace font draws exactly one cell wide. */
    static boolean plain(Screen s, int i) {
        int cp = s.codepoints[i];
        return s.graphemes[i] == null && (s.flags[i] & Screen.WIDE) == 0 && (cp == 0 || (cp >= 0x20 && cp < 0x7F));
    }

    static boolean space(Screen s, int i) {
        int cp = s.codepoints[i];
        return s.graphemes[i] == null && (cp == 0 || cp == ' ');
    }

    /** Neighbouring cells of one drawn background colour. */
    void backgrounds(Screen s, int row) {
        grow(s.cols);
        count = 0;
        int base = row * s.cols;
        int runStart = 0;
        int color = background(s, base);
        for (int col = 1; col <= s.cols; col++) {
            int next = col < s.cols ? background(s, base + col) : 0;
            if (col < s.cols && next == color) continue;
            add(runStart, col, false, false);
            runStart = col;
            color = next;
        }
    }

    /**
     * Cells of one text colour and style. A cell that is not {@link #plain} (wide, a grapheme,
     * any other code point) is a run of its own, two columns for a wide one; spacers are skipped.
     */
    void text(Screen s, int row) {
        grow(s.cols);
        count = 0;
        int base = row * s.cols;
        int col = 0;
        while (col < s.cols) {
            int i = base + col;
            if ((s.flags[i] & Screen.SPACER) != 0) {
                col++;
                continue;
            }
            if (!plain(s, i)) {
                int width = (s.flags[i] & Screen.WIDE) != 0 && col + 1 < s.cols ? 2 : 1;
                add(col, col + width, true, false);
                col += width;
                continue;
            }
            int fg = foreground(s, i);
            int style = s.flags[i] & TEXT_STYLE;
            int underline = s.underlineColor[i];
            boolean blank = space(s, i);
            int runEnd = col + 1;
            while (runEnd < s.cols) {
                int j = base + runEnd;
                if (!plain(s, j) || (s.flags[j] & Screen.SPACER) != 0 || foreground(s, j) != fg
                    || (s.flags[j] & TEXT_STYLE) != style || s.underlineColor[j] != underline) break;
                blank &= space(s, j);
                runEnd++;
            }
            add(col, runEnd, false, blank);
            col = runEnd;
        }
    }

    private void add(int runStart, int runEnd, boolean isSingle, boolean isBlank) {
        start[count] = runStart;
        end[count] = runEnd;
        single[count] = isSingle;
        blank[count] = isBlank;
        count++;
    }

    private void grow(int cols) {
        if (start.length >= cols) return;
        start = new int[cols];
        end = new int[cols];
        single = new boolean[cols];
        blank = new boolean[cols];
    }
}
