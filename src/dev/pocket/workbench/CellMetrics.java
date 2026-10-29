package dev.pocket.workbench;

// Adapted from code by Safzan Pirani; see NOTICE.

/**
 * The libghostty view's cell grid for one font and size: a cell is as wide as the font's 'M' and
 * as tall as its line spacing, with the glyph box centred in it. Says how many cells fit a view
 * and which cell a touch is in.
 */
final class CellMetrics {

    /** The fewest columns or rows a terminal gets, as TerminalView does, so a squeezed view cannot make a 0x0 grid. */
    static final int MIN_CELLS = 4;

    final float width;
    final int height;
    /** The text baseline's distance below a cell's top. */
    final int baseline;

    /**
     * @param advance the advance of 'M'
     * @param ascent  the font's ascent (negative, as Paint reports it)
     * @param descent the font's descent
     * @param spacing the font's recommended line spacing
     */
    CellMetrics(float advance, float ascent, float descent, float spacing) {
        width = Math.max(1f, advance);
        height = Math.max(1, (int) Math.ceil(spacing));
        baseline = Math.round((height - (descent - ascent)) / 2f - ascent);
    }

    int cols(int viewWidth) {
        return Math.max(MIN_CELLS, (int) (viewWidth / width));
    }

    int rows(int viewHeight) {
        return Math.max(MIN_CELLS, viewHeight / height);
    }

    /** The column under x, kept inside a grid {@code cols} wide. */
    int col(float x, int cols) {
        return clamp((int) Math.floor(x / width), cols);
    }

    int row(float y, int rows) {
        return clamp((int) Math.floor(y / height), rows);
    }

    private static int clamp(int cell, int count) {
        return Math.max(0, Math.min(count - 1, cell));
    }
}
