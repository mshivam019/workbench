package dev.pocket.workbench.ghostty;

// Copyright Safzan Pirani. Licensed under Apache-2.0; see LICENSE and NOTICE.

/**
 * The visible viewport of a {@link GhosttyTerminal}, as {@link GhosttyTerminal#snapshot} fills it.
 * One instance is reused frame after frame; its arrays grow when the grid does and are never
 * shrunk. Cell (col, row) is at index {@code row * cols + col}.
 */
public final class Screen {

    /** Bold (or bright) text. */
    public static final int BOLD = 1;
    public static final int ITALIC = 1 << 1;
    public static final int FAINT = 1 << 2;
    /** Any underline; {@link #UNDERLINE_STYLE_MASK} says which. */
    public static final int UNDERLINE = 1 << 3;
    public static final int STRIKETHROUGH = 1 << 4;
    /** Text drawn in the background colour (SGR 8). Colours below are already swapped for inverse. */
    public static final int INVISIBLE = 1 << 5;
    public static final int BLINK = 1 << 6;
    /** The left half of a two-column character; the next cell is its {@link #SPACER}. */
    public static final int WIDE = 1 << 7;
    /** The right half of a wide character; draw nothing here. */
    public static final int SPACER = 1 << 8;
    /** The cell carries an OSC 8 hyperlink ({@link GhosttyTerminal#hyperlinkAt}). */
    public static final int HYPERLINK = 1 << 9;
    /** Inside the current selection. */
    public static final int SELECTED = 1 << 10;
    /** Bits 12-14: 1 single, 2 double, 3 curly, 4 dotted, 5 dashed. */
    public static final int UNDERLINE_STYLE_SHIFT = 12;
    public static final int UNDERLINE_STYLE_MASK = 0x7 << UNDERLINE_STYLE_SHIFT;

    public static final int CURSOR_BLOCK = 0;
    public static final int CURSOR_BAR = 1;
    public static final int CURSOR_UNDERLINE = 2;
    public static final int CURSOR_BLOCK_HOLLOW = 3;

    public int cols;
    public int rows;
    /** The cell's first code point; 0 for an empty cell. */
    public int[] codepoints = new int[0];
    /** The whole grapheme where a cell holds more than one code point (emoji with modifiers, combining marks); null elsewhere. */
    public String[] graphemes = new String[0];
    /** Final ARGB colours: palette, defaults, bold-as-bright and inverse already applied. */
    public int[] fg = new int[0];
    public int[] bg = new int[0];
    /** Underline colour (ARGB), or 0 to use {@link #fg}. */
    public int[] underlineColor = new int[0];
    /** The flags above, OR-ed. */
    public int[] flags = new int[0];

    public int cursorCol;
    public int cursorRow;
    /** False while the program hides it (DECTCEM) or the viewport is scrolled away from it. */
    public boolean cursorVisible;
    public int cursorStyle;
    /** The terminal's default colours (OSC 10/11 may change them), for the margins around the grid. */
    public int defaultFg;
    public int defaultBg;

    /** Rows of history above the viewport, and how far up the viewport is (0 = at the bottom). */
    public int scrollbackRows;
    public int scrolledUp;

    /** Grows the arrays for a {@code cols x rows} grid. Called by the binding before it fills them. */
    public void ensure(int cols, int rows) {
        this.cols = cols;
        this.rows = rows;
        int n = cols * rows;
        if (codepoints.length >= n) return;
        codepoints = new int[n];
        graphemes = new String[n];
        fg = new int[n];
        bg = new int[n];
        underlineColor = new int[n];
        flags = new int[n];
    }
}
