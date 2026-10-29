package dev.pocket.workbench;

// Adapted from code by Safzan Pirani; see NOTICE.

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.text.Editable;
import android.text.InputType;
import android.view.ActionMode;
import android.view.GestureDetector;
import android.view.HapticFeedbackConstants;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.Scroller;



import dev.pocket.workbench.ghostty.GhosttyTerminal;
import dev.pocket.workbench.ghostty.Screen;

/**
 * Draws a {@link GhosttySession}'s screen and turns touches and keys into what the program
 * expects: the libghostty counterpart of Termux's TerminalView, with its gestures, its sticky
 * modifiers and its Line mode hooks. A frame allocates nothing: one set of Paints, one char
 * buffer, the reused {@link CellRuns} and the session's reused {@link Screen}.
 */
final class GhosttyTerminalView extends View implements TerminalSurface {

    /** The page's side of the view, as TerminalViewClient is for TerminalView. Reading a sticky modifier releases it unless locked. */
    interface Client extends TerminalInput.Modifiers {
        /** Pinch: the scale so far; returns the scale to continue from (1 once the text size changed). */
        float onScale(float scale);

        /** A tap that was not on a link. */
        void onSingleTapUp(MotionEvent e);
    }

    /** A tap on the text: the OSC 8 link under it or null, the logical line, and the tap's offset in it. True when handled. */
    interface TapHandler {
        boolean onTap(String hyperlink, String line, int offset);
    }

    private static final float ITALIC_SKEW = -0.25f;
    /** Fling speed to rows, as TerminalView scales it. */
    private static final float FLING_SCALE = 0.25f;

    private final Client mClient;
    private GhosttySession mSession;
    private TapHandler mTaps;
    private Runnable mLineReset;
    private Runnable mSessionChanged;
    private Runnable mKeyboardToggle;

    private final Paint mText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mFill = new Paint();
    private final Paint mLine = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint.FontMetrics mFont = new Paint.FontMetrics();
    private final Path mWave = new Path();
    private final CellRuns mRuns = new CellRuns();
    private char[] mChars = new char[64];
    private Typeface mTypeface = Typeface.MONOSPACE;
    private int mTextSize;
    private CellMetrics mCells;
    private float mStroke;
    private DashPathEffect mDotted;
    private DashPathEffect mDashed;
    /** The grid last given to the session; 0 forces the next layout to resize it. */
    private int mCols, mRows;

    private final StringBuilder mTyped = new StringBuilder();
    private final StringBuilder mLink = new StringBuilder();
    private int mCombiningAccent;

    private final GestureDetector mGestures;
    private final ScaleGestureDetector mScale;
    private final ThreeFingerTap mThreeFingers;
    private final Scroller mScroller;
    private float mScaleFactor = 1f;
    private float mScrollRemainder;
    private boolean mScrolled;
    private boolean mAfterLongPress;
    /** The finger-up of a mouse-tracking tap opened a link; the confirmed tap must not act again. */
    private boolean mLinkOnUp;
    /** Where a wheel scroll began: every wheel step of one drag goes to that cell. */
    private int mWheelCol, mWheelRow;
    private boolean mFlingTracking;
    private int mFlingLastY;
    private boolean mSelecting;
    private int mSelectCol, mSelectRow;
    private ActionMode mSelectionMode;

    GhosttyTerminalView(Context context, Client client) {
        super(context);
        mClient = client;
        mFill.setStyle(Paint.Style.FILL);
        mLine.setStyle(Paint.Style.STROKE);
        mGestures = new GestureDetector(context, mGestureListener);
        mScale = new ScaleGestureDetector(context, mScaleListener);
        mScale.setQuickScaleEnabled(false);
        mThreeFingers = new ThreeFingerTap(context, this::toggleSoftKeyboard);
        mScroller = new Scroller(context);
        mTextSize = Math.round(12 * context.getResources().getDisplayMetrics().density);
        measure();
    }

    void setTapHandler(TapHandler taps) {
        mTaps = taps;
    }

    // ---- TerminalSurface ----
    @Override
    public View view() {
        return this;
    }
    @Override
    public Terminal terminal() {
        return mSession;
    }

    @Override
    public void attach(Terminal terminal) {
        GhosttySession session = (GhosttySession) terminal;
        if (session == mSession) return;
        if (mLineReset != null) mLineReset.run();
        if (mSelecting) stopSelection();
        mScroller.forceFinished(true);
        mSession = session;
        mCols = 0;
        mRows = 0;
        mCombiningAccent = 0;
        session.refreshColors();
        if (mSessionChanged != null) mSessionChanged.run();
        updateSize(true);
        invalidate();
    }

    @Override
    public void setTextSize(int px) {
        mTextSize = px;
        measure();
    }

    @Override
    public void setTypeface(Typeface typeface) {
        mTypeface = typeface;
        measure();
    }

    @Override
    public void onScreenUpdated() {
        invalidate();
    }

    @Override
    public void inputCodePoint(int codePoint) {
        if (mSession == null) return;
        boolean ctrl = mClient.readControlKey();
        if (mLineReset != null && (ctrl || codePoint < 32)) mLineReset.run();
        boolean alt = mClient.readAltKey();
        mTyped.setLength(0);
        TerminalInput.codePoint(codePoint, ctrl, alt, mTyped);
        mSession.write(mTyped.toString());
    }

    @Override
    public void setLineResetHook(Runnable hook) {
        mLineReset = hook;
    }

    @Override
    public void setSessionChangedHook(Runnable hook) {
        mSessionChanged = hook;
    }

    @Override
    public void setKeyboardToggleOverride(Runnable toggle) {
        mKeyboardToggle = toggle;
    }

    // ---- size ----

    /** Cell size from the font: the advance of 'M' and the line spacing. */
    private void measure() {
        mText.setTypeface(mTypeface);
        mText.setTextSize(mTextSize);
        mText.getFontMetrics(mFont);
        mCells = new CellMetrics(mText.measureText("M"), mFont.ascent, mFont.descent, mText.getFontSpacing());
        mStroke = Math.max(1f, mTextSize / 14f);
        mLine.setStrokeWidth(mStroke);
        mDotted = new DashPathEffect(new float[]{mStroke, mStroke * 2}, 0);
        mDashed = new DashPathEffect(new float[]{mStroke * 4, mStroke * 3}, 0);
        updateSize(true);
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        updateSize(false);
    }

    /** Fits the grid to the view, resizing the terminal and the host's pseudo-terminal when it changed. */
    private void updateSize(boolean force) {
        GhosttySession session = mSession;
        if (session == null || getWidth() == 0 || getHeight() == 0) return;
        int cols = mCells.cols(getWidth());
        int rows = mCells.rows(getHeight());
        if (!force && cols == mCols && rows == mRows) return;
        mCols = cols;
        mRows = rows;
        session.resize(cols, rows, Math.round(mCells.width), mCells.height);
    }

    // ---- drawing ----

    @Override
    public boolean isOpaque() {
        return true;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        Screen s = mSession == null ? null : mSession.screen();
        if (s == null || s.cols == 0) {
            canvas.drawColor(TerminalPalette.BACKGROUND);
            return;
        }
        canvas.drawColor(s.defaultBg);
        float cellWidth = mCells.width;
        int cellHeight = mCells.height;
        for (int row = 0; row < s.rows; row++) {
            int base = row * s.cols;
            float top = row * cellHeight;
            mRuns.backgrounds(s, row);
            for (int r = 0; r < mRuns.count; r++) {
                int color = CellRuns.background(s, base + mRuns.start[r]);
                if (color == s.defaultBg) continue;
                mFill.setColor(color);
                canvas.drawRect(mRuns.start[r] * cellWidth, top, mRuns.end[r] * cellWidth, top + cellHeight, mFill);
            }
            mRuns.text(s, row);
            for (int r = 0; r < mRuns.count; r++) {
                int i = base + mRuns.start[r];
                drawText(canvas, s, i, mRuns.start[r], mRuns.end[r], mRuns.single[r], mRuns.blank[r], top, CellRuns.foreground(s, i));
            }
        }
        drawCursor(canvas, s);
    }

    /** One text run from cell {@code i}: its glyphs (unless blank), then its underline and strikethrough. */
    private void drawText(Canvas canvas, Screen s, int i, int start, int end, boolean single, boolean blank, float top, int color) {
        int flags = s.flags[i];
        if ((flags & Screen.INVISIBLE) != 0) return;
        float left = start * mCells.width;
        float width = (end - start) * mCells.width;
        float baseline = top + mCells.baseline;
        if (!blank) {
            mText.setColor(color);
            mText.setFakeBoldText((flags & Screen.BOLD) != 0);
            mText.setTextSkewX((flags & Screen.ITALIC) != 0 ? ITALIC_SKEW : 0f);
            if (single) {
                drawGlyph(canvas, s, i, left, width, baseline);
            } else {
                int n = end - start;
                if (mChars.length < n) mChars = new char[n];
                for (int k = 0; k < n; k++) {
                    int cp = s.codepoints[i + k];
                    mChars[k] = cp == 0 ? ' ' : (char) cp;
                }
                canvas.drawText(mChars, 0, n, left, baseline, mText);
            }
        }
        if ((flags & Screen.UNDERLINE) != 0) {
            mLine.setColor(s.underlineColor[i] != 0 ? s.underlineColor[i] : color);
            drawUnderline(canvas, (flags & Screen.UNDERLINE_STYLE_MASK) >> Screen.UNDERLINE_STYLE_SHIFT, left, left + width, baseline, top);
        }
        if ((flags & Screen.STRIKETHROUGH) != 0) {
            mLine.setColor(color);
            float y = baseline + mFont.ascent * 0.3f;
            canvas.drawLine(left, y, left + width, y, mLine);
        }
    }

    /** A glyph that is not plain ASCII, centred in its cells, or squeezed into them when the font draws it wider. */
    private void drawGlyph(Canvas canvas, Screen s, int i, float left, float width, float baseline) {
        String grapheme = s.graphemes[i];
        int n = 0;
        float measured;
        if (grapheme != null) {
            measured = mText.measureText(grapheme);
        } else {
            if (s.codepoints[i] == 0) return;
            n = Character.toChars(s.codepoints[i], mChars, 0);
            measured = mText.measureText(mChars, 0, n);
        }
        boolean squeeze = measured > width;
        if (squeeze) {
            canvas.save();
            canvas.scale(width / measured, 1f, left, baseline);
        }
        float x = squeeze ? left : left + (width - measured) / 2;
        if (grapheme != null) canvas.drawText(grapheme, x, baseline, mText);
        else canvas.drawText(mChars, 0, n, x, baseline, mText);
        if (squeeze) canvas.restore();
    }

    /** Styles 1 single, 2 double, 3 curly, 4 dotted, 5 dashed (0 is single too), kept inside the cell. */
    private void drawUnderline(Canvas canvas, int style, float left, float right, float baseline, float top) {
        float bottom = top + mCells.height - mStroke / 2;
        float y = Math.min(baseline + mStroke * 1.5f, bottom);
        switch (style) {
            case 2:
                y = Math.min(y, bottom - mStroke * 2);
                canvas.drawLine(left, y, right, y, mLine);
                canvas.drawLine(left, y + mStroke * 2, right, y + mStroke * 2, mLine);
                break;
            case 3: {
                float amplitude = mStroke;
                y = Math.min(y, bottom - amplitude);
                float half = mCells.width / 2;
                mWave.rewind();
                mWave.moveTo(left, y);
                boolean up = true;
                for (float x = left; x < right; x += half) {
                    mWave.quadTo(x + half / 2, up ? y - amplitude * 2 : y + amplitude * 2, x + half, y);
                    up = !up;
                }
                canvas.drawPath(mWave, mLine);
                break;
            }
            case 4:
            case 5:
                mLine.setPathEffect(style == 4 ? mDotted : mDashed);
                canvas.drawLine(left, y, right, y, mLine);
                mLine.setPathEffect(null);
                break;
            default:
                canvas.drawLine(left, y, right, y, mLine);
                break;
        }
    }

    private void drawCursor(Canvas canvas, Screen s) {
        if (!s.cursorVisible || s.cursorCol < 0 || s.cursorRow < 0 || s.cursorCol >= s.cols || s.cursorRow >= s.rows) return;
        int i = s.cursorRow * s.cols + s.cursorCol;
        int cells = (s.flags[i] & Screen.WIDE) != 0 && s.cursorCol + 1 < s.cols ? 2 : 1;
        float left = s.cursorCol * mCells.width;
        float right = left + cells * mCells.width;
        float top = s.cursorRow * mCells.height;
        float bottom = top + mCells.height;
        int color = TerminalPalette.CURSOR;
        mFill.setColor(color);
        switch (s.cursorStyle) {
            case Screen.CURSOR_BAR:
                canvas.drawRect(left, top, left + Math.max(mStroke * 1.5f, mCells.width / 8), bottom, mFill);
                break;
            case Screen.CURSOR_UNDERLINE:
                canvas.drawRect(left, bottom - Math.max(mStroke * 2, mCells.height / 10f), right, bottom, mFill);
                break;
            case Screen.CURSOR_BLOCK_HOLLOW:
                mLine.setColor(color);
                canvas.drawRect(left + mStroke / 2, top + mStroke / 2, right - mStroke / 2, bottom - mStroke / 2, mLine);
                break;
            default:
                canvas.drawRect(left, top, right, bottom, mFill);
                // The character under a block cursor shows in the cell's background colour.
                if ((s.flags[i] & Screen.SPACER) == 0 && !CellRuns.space(s, i)) {
                    drawText(canvas, s, i, s.cursorCol, s.cursorCol + cells, !CellRuns.plain(s, i), false, top, CellRuns.background(s, i));
                }
                break;
        }
    }

    // ---- touch ----

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (mSession == null) return true;
        boolean mouse = event.isFromSource(InputDevice.SOURCE_MOUSE);
        if (!mouse && mThreeFingers.onTouch(event)) return true;
        if (mouse) hardwareMouse(event);
        mGestures.onTouchEvent(event);
        mScale.onTouchEvent(event);
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mAfterLongPress = false;
                mScrolled = false;
                mLinkOnUp = false;
                mScrollRemainder = 0;
                mScroller.forceFinished(true);
                mWheelCol = col(event.getX());
                mWheelRow = row(event.getY());
                break;
            case MotionEvent.ACTION_UP:
                // Not after a long press: in vim with the mouse on, lifting the finger must not move the cursor.
                if (!mAfterLongPress && !mouse) onUp(event);
                break;
            default:
                break;
        }
        return true;
    }

    /**
     * With mouse tracking on, a tap clicks the cell at once rather than after the double-tap wait
     * (herdr focuses panes this way), unless it is on a link.
     */
    private void onUp(MotionEvent event) {
        if (mSelecting || mScrolled || (mSession.modes() & GhosttyTerminal.MODE_MOUSE_TRACKING) == 0) return;
        if (tapLink(event)) {
            mLinkOnUp = true;
            return;
        }
        if (mLineReset != null) mLineReset.run();
        int col = col(event.getX());
        int row = row(event.getY());
        mSession.mouse(GhosttyTerminal.MOUSE_PRESS, GhosttyTerminal.MOUSE_LEFT, col, row, 0);
        mSession.mouse(GhosttyTerminal.MOUSE_RELEASE, GhosttyTerminal.MOUSE_LEFT, col, row, 0);
    }

    /** A real mouse: the middle button pastes; with mouse tracking on, the left button clicks and drags. */
    private void hardwareMouse(MotionEvent event) {
        if (event.isButtonPressed(MotionEvent.BUTTON_TERTIARY)) {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) pasteClipboard();
            return;
        }
        if ((mSession.modes() & GhosttyTerminal.MODE_MOUSE_TRACKING) == 0) return;
        int col = col(event.getX());
        int row = row(event.getY());
        int meta = event.getMetaState();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (mLineReset != null) mLineReset.run();
                mSession.mouse(GhosttyTerminal.MOUSE_PRESS, GhosttyTerminal.MOUSE_LEFT, col, row, meta);
                break;
            case MotionEvent.ACTION_UP:
                mSession.mouse(GhosttyTerminal.MOUSE_RELEASE, GhosttyTerminal.MOUSE_LEFT, col, row, meta);
                break;
            case MotionEvent.ACTION_MOVE:
                mSession.mouse(GhosttyTerminal.MOUSE_MOTION, GhosttyTerminal.MOUSE_LEFT, col, row, meta);
                break;
            default:
                break;
        }
    }

    private void pasteClipboard() {
        ClipboardManager cm = getContext().getSystemService(ClipboardManager.class);
        ClipData clip = cm == null ? null : cm.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) return;
        CharSequence text = clip.getItemAt(0).coerceToText(getContext());
        if (text == null || text.length() == 0) return;
        if (mLineReset != null) mLineReset.run();
        mSession.paste(text.toString());
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        if (mSession != null && event.isFromSource(InputDevice.SOURCE_MOUSE) && event.getAction() == MotionEvent.ACTION_SCROLL) {
            mWheelCol = col(event.getX());
            mWheelRow = row(event.getY());
            doScroll(event.getAxisValue(MotionEvent.AXIS_VSCROLL) > 0 ? -3 : 3);
            return true;
        }
        return false;
    }

    /** The link under a tap: OSC 8 first, then a URL in the text of the tapped line. */
    private boolean tapLink(MotionEvent event) {
        Screen s = mSession.screen();
        if (mTaps == null || s.cols == 0) return false;
        int col = col(event.getX());
        int row = row(event.getY());
        String hyperlink = mSession.hyperlinkAt(col, row);
        mLink.setLength(0);
        int offset = ScreenText.line(s, col, row, mLink);
        return mTaps.onTap(hyperlink, mLink.toString(), offset);
    }

    /**
     * A drag of {@code rowsDown} rows: wheel steps to a program tracking the mouse, arrow keys on
     * the alternate screen (less, man), otherwise the scrollback.
     */
    private void doScroll(int rowsDown) {
        if (rowsDown == 0 || mSession == null) return;
        int modes = mSession.modes();
        boolean up = rowsDown < 0;
        int steps = Math.abs(rowsDown);
        if ((modes & GhosttyTerminal.MODE_MOUSE_TRACKING) != 0) {
            if (mLineReset != null) mLineReset.run();
            int button = up ? GhosttyTerminal.MOUSE_WHEEL_UP : GhosttyTerminal.MOUSE_WHEEL_DOWN;
            for (int i = 0; i < steps; i++) mSession.mouse(GhosttyTerminal.MOUSE_PRESS, button, mWheelCol, mWheelRow, 0);
        } else if ((modes & GhosttyTerminal.MODE_ALT_SCREEN) != 0) {
            if (mLineReset != null) mLineReset.run();
            int key = up ? KeyEvent.KEYCODE_DPAD_UP : KeyEvent.KEYCODE_DPAD_DOWN;
            for (int i = 0; i < steps; i++) mSession.key(key, GhosttyTerminal.KEY_DOWN, 0, 0, null);
        } else {
            mSession.scroll(rowsDown);
        }
    }

    private int col(float x) {
        Screen s = mSession.screen();
        return mCells.col(x, Math.max(1, s.cols));
    }

    private int row(float y) {
        Screen s = mSession.screen();
        return mCells.row(y, Math.max(1, s.rows));
    }

    private final GestureDetector.SimpleOnGestureListener mGestureListener = new GestureDetector.SimpleOnGestureListener() {
        @Override
        public boolean onSingleTapConfirmed(MotionEvent e) {
            if (mSession == null) return true;
            if (mSelecting) {
                stopSelection();
                return true;
            }
            if (mLinkOnUp) {
                mLinkOnUp = false;
                return true;
            }
            if (tapLink(e)) return true;
            requestFocus();
            mClient.onSingleTapUp(e);
            return true;
        }

        @Override
        public boolean onDoubleTap(MotionEvent e) {
            // Not a confirmed tap: the page counts double and triple taps itself (SwipeFrame).
            return false;
        }

        @Override
        public boolean onDoubleTapEvent(MotionEvent e) {
            return true;
        }

        @Override
        public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
            if (mSession == null || mScale.isInProgress() || e2.isFromSource(InputDevice.SOURCE_MOUSE)) return true;
            mScrolled = true;
            dy += mScrollRemainder;
            int rows = (int) (dy / mCells.height);
            mScrollRemainder = dy - rows * mCells.height;
            doScroll(rows);
            return true;
        }

        @Override
        public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
            if (mSession == null || !mScroller.isFinished()) return true;
            Screen s = mSession.screen();
            mFlingTracking = (mSession.modes() & GhosttyTerminal.MODE_MOUSE_TRACKING) != 0;
            if (mFlingTracking) {
                mFlingLastY = 0;
                mScroller.fling(0, 0, 0, -(int) (vy * FLING_SCALE), 0, 0, -s.rows / 2, s.rows / 2);
            } else {
                mFlingLastY = -s.scrolledUp;
                mScroller.fling(0, mFlingLastY, 0, -(int) (vy * FLING_SCALE), 0, 0, -s.scrollbackRows, 0);
            }
            postOnAnimation(mFling);
            return true;
        }

        @Override
        public void onLongPress(MotionEvent e) {
            if (mSession == null || mScale.isInProgress()) return;
            mAfterLongPress = true;
            int col = col(e.getX());
            int row = row(e.getY());
            if (!mSession.selectWord(col, row)) return;
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            mSelecting = true;
            mSelectCol = col;
            mSelectRow = row;
            if (mSelectionMode == null) mSelectionMode = startActionMode(mSelectionActions, ActionMode.TYPE_FLOATING);
            else mSelectionMode.invalidateContentRect();
        }
    };

    private final Runnable mFling = new Runnable() {
        @Override
        public void run() {
            if (mSession == null || mScroller.isFinished()) return;
            boolean tracking = (mSession.modes() & GhosttyTerminal.MODE_MOUSE_TRACKING) != 0;
            if (tracking != mFlingTracking) {
                mScroller.abortAnimation();
                return;
            }
            boolean more = mScroller.computeScrollOffset();
            int y = mScroller.getCurrY();
            doScroll(y - mFlingLastY);
            mFlingLastY = y;
            if (more) postOnAnimation(this);
        }
    };

    private final ScaleGestureDetector.SimpleOnScaleGestureListener mScaleListener = new ScaleGestureDetector.SimpleOnScaleGestureListener() {
        @Override
        public boolean onScale(ScaleGestureDetector detector) {
            if (mSession == null || mSelecting) return true;
            mScaleFactor *= detector.getScaleFactor();
            mScaleFactor = mClient.onScale(mScaleFactor);
            return true;
        }
    };

    // ---- selection ----

    private void stopSelection() {
        mSelecting = false;
        if (mSession != null) mSession.clearSelection();
        endSelectionMode();
    }

    private void endSelectionMode() {
        mSelecting = false;
        ActionMode mode = mSelectionMode;
        mSelectionMode = null;
        if (mode != null) mode.finish();
    }

    private final ActionMode.Callback2 mSelectionActions = new ActionMode.Callback2() {
        @Override
        public boolean onCreateActionMode(ActionMode mode, Menu menu) {
            menu.add(Menu.NONE, android.R.id.copy, 0, android.R.string.copy);
            return true;
        }

        @Override
        public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
            return false;
        }

        @Override
        public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
            if (item.getItemId() != android.R.id.copy || mSession == null) return false;
            String text = mSession.selectionText();
            ClipboardManager cm = getContext().getSystemService(ClipboardManager.class);
            if (text != null && cm != null) cm.setPrimaryClip(ClipData.newPlainText("terminal", text));
            stopSelection();
            return true;
        }

        @Override
        public void onDestroyActionMode(ActionMode mode) {
            // Dismissed by the system (back, a tap elsewhere): the selection goes with it.
            if (mSelectionMode != mode) return;
            mSelectionMode = null;
            stopSelection();
        }

        @Override
        public void onGetContentRect(ActionMode mode, View view, Rect outRect) {
            int left = (int) (mSelectCol * mCells.width);
            int top = mSelectRow * mCells.height;
            outRect.set(left, top, (int) (left + mCells.width), top + mCells.height);
        }
    };

    // ---- keyboard ----

    @Override
    public boolean onCheckIsTextEditor() {
        return true;
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        outAttrs.inputType = InputType.TYPE_NULL;
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN | EditorInfo.IME_ACTION_NONE;
        return new BaseInputConnection(this, true) {
            @Override
            public boolean finishComposingText() {
                super.finishComposingText();
                commit(getEditable());
                getEditable().clear();
                return true;
            }

            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                super.commitText(text, newCursorPosition);
                Editable content = getEditable();
                commit(content);
                content.clear();
                return true;
            }

            @Override
            public boolean deleteSurroundingText(int leftLength, int rightLength) {
                // The stock Samsung keyboard with auto check spelling sends leftLength > 1.
                KeyEvent delete = new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL);
                for (int i = 0; i < leftLength; i++) sendKeyEvent(delete);
                return super.deleteSurroundingText(leftLength, rightLength);
            }
        };
    }

    /** Text the IME committed, typed as TerminalView types it (sticky modifiers included). */
    private void commit(CharSequence text) {
        if (mSession == null || text.length() == 0) return;
        if (mSelecting) stopSelection();
        mTyped.setLength(0);
        if (TerminalInput.commit(text, mClient, mTyped) && mLineReset != null) mLineReset.run();
        mSession.write(mTyped.toString());
    }

    /**
     * A key from a keyboard, the IME's key events or the toolbar, encoded by libghostty for the
     * program's keyboard modes. The toolbar's sticky Ctrl and Alt add to the key's own modifiers.
     */
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (mSession == null) return true;
        if (mSelecting) stopSelection();
        if (event.isSystem() || keyCode == KeyEvent.KEYCODE_LANGUAGE_SWITCH) return super.onKeyDown(keyCode, event);
        int meta = event.getMetaState();
        boolean ctrl = event.isCtrlPressed() || mClient.readControlKey();
        boolean leftAlt = (meta & KeyEvent.META_ALT_LEFT_ON) != 0 || mClient.readAltKey();
        if (event.isShiftPressed() && (keyCode == KeyEvent.KEYCODE_PAGE_UP || keyCode == KeyEvent.KEYCODE_PAGE_DOWN)) {
            // Shift+Page Up/Down scrolls the scrollback, as in TerminalView.
            int rows = mSession.screen().rows;
            mSession.scroll(keyCode == KeyEvent.KEYCODE_PAGE_UP ? -rows : rows);
            return true;
        }
        // The character the key types: Ctrl and left Alt leave it alone; right Alt (AltGr) composes.
        int clear = KeyEvent.META_CTRL_MASK;
        boolean rightAlt = (meta & KeyEvent.META_ALT_RIGHT_ON) != 0;
        if (!rightAlt) clear |= KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON;
        int codePoint = event.getUnicodeChar(meta & ~clear);
        if ((codePoint & KeyCharacterMap.COMBINING_ACCENT) != 0) {
            // A dead key: an earlier one that went unused types itself first.
            if (mCombiningAccent != 0) inputCodePoint(mCombiningAccent);
            mCombiningAccent = codePoint & KeyCharacterMap.COMBINING_ACCENT_MASK;
            return true;
        }
        if (codePoint != 0 && mCombiningAccent != 0) {
            int combined = KeyCharacterMap.getDeadChar(mCombiningAccent, codePoint);
            if (combined > 0) codePoint = combined;
            mCombiningAccent = 0;
        }
        int keyMeta = meta;
        if (ctrl) keyMeta |= KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON;
        if (leftAlt) keyMeta |= KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON;
        else if (rightAlt && codePoint != 0) keyMeta &= ~(KeyEvent.META_ALT_ON | KeyEvent.META_ALT_RIGHT_ON);
        // Enter, Tab, Esc and Backspace type control characters; libghostty encodes those from the key itself.
        String text = codePoint > 0 && !Character.isISOControl(codePoint) ? new String(Character.toChars(codePoint)) : null;
        if (!mSession.key(keyCode, GhosttyTerminal.KEY_DOWN, keyMeta, unshifted(event, keyCode), text)) return codePoint != 0;
        // Control keys and chords change the shell's line behind Line mode.
        if (mLineReset != null && (ctrl || (meta & KeyEvent.META_ALT_LEFT_ON) != 0 || codePoint < 32)) mLineReset.run();
        return true;
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (event.isSystem()) return super.onKeyUp(keyCode, event);
        // Sends something only when the program asked for key releases (kitty keyboard protocol).
        if (mSession != null) mSession.key(keyCode, GhosttyTerminal.KEY_UP, event.getMetaState(), unshifted(event, keyCode), null);
        return true;
    }

    private static int unshifted(KeyEvent event, int keyCode) {
        int codePoint = event.getKeyCharacterMap().get(keyCode, 0);
        return (codePoint & KeyCharacterMap.COMBINING_ACCENT) != 0 ? 0 : codePoint;
    }

    /** Three fingers: Line mode's keyboard toggle, else the view's own. */
    private void toggleSoftKeyboard() {
        if (mKeyboardToggle != null) {
            mKeyboardToggle.run();
            return;
        }
        InputMethodManager imm = getContext().getSystemService(InputMethodManager.class);
        if (imm == null) return;
        android.view.WindowInsets insets = getRootWindowInsets();
        if (insets != null && insets.isVisible(android.view.WindowInsets.Type.ime())) {
            imm.hideSoftInputFromWindow(getWindowToken(), 0);
        } else {
            requestFocus();
            imm.showSoftInput(this, 0);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        // Focus reports (mode 1004) for the session on screen; a hidden view's old session hears nothing.
        if (mSession != null && getVisibility() == VISIBLE) mSession.focus(hasWindowFocus);
    }
}
