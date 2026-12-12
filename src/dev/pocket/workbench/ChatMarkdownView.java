package dev.pocket.workbench;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.SystemClock;
import android.text.Spannable;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.method.BaseMovementMethod;
import android.text.style.ClickableSpan;
import android.view.Gravity;
import android.view.View;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TableLayout;
import android.widget.TableRow;
import android.widget.TextView;
import java.util.function.Consumer;
import io.noties.markwon.Markwon;
import org.commonmark.ext.gfm.tables.TableBlock;
import org.commonmark.ext.gfm.tables.TableCell;
import org.commonmark.node.Document;
import org.commonmark.node.Node;

/** Wrap-content text, never a nested vertical scroller. Live parsing is capped at 10 Hz. */
final class ChatMarkdownView extends LinearLayout {
    private MessageText selection;
    private static final long FRAME_MILLIS = 100;
    private Markwon markwon;
    private String desired = "", rendered;
    private Consumer<String> onLink;
    private int foreground, accent, codeBackground;
    private long lastRender;
    private boolean scheduled;
    private final BaseMovementMethod messageMovement = new BaseMovementMethod() {
        private float downX, downY;
        @Override public boolean canSelectArbitrarily() { return true; }
        @Override public boolean onGenericMotionEvent(TextView view, Spannable text, MotionEvent event) { return false; }
        @Override public boolean onTouchEvent(TextView view, Spannable text, MotionEvent event) {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                downX = event.getX(); downY = event.getY();
            } else if (event.getActionMasked() == MotionEvent.ACTION_UP && !view.hasSelection()) {
                int slop = ViewConfiguration.get(view.getContext()).getScaledTouchSlop();
                if (Math.abs(event.getX() - downX) > slop || Math.abs(event.getY() - downY) > slop) return false;
                android.text.Layout layout = view.getLayout();
                if (layout == null) return false;
                float x = event.getX() - view.getTotalPaddingLeft();
                int y = (int) event.getY() - view.getTotalPaddingTop();
                if (y < 0 || y >= layout.getHeight()) return false;
                int line = layout.getLineForVertical(y);
                if (x < layout.getLineLeft(line) || x > layout.getLineRight(line)) return false;
                int offset = layout.getOffsetForHorizontal(line, x);
                ClickableSpan[] links = text.getSpans(offset, offset, ClickableSpan.class);
                if (links.length > 0) { links[0].onClick(view); return true; }
            }
            // TextView's Editor retains long-press selection. Vertical drags belong to LazyColumn,
            // not ArrowKeyMovementMethod/LinkMovementMethod's nested Touch scroller.
            return false;
        }
    };
    private final Runnable render = () -> {
        scheduled = false;
        // Do not destroy an active selection as new tokens arrive.
        if (selection != null || markwon == null || desired.equals(rendered)) return;
        // setText synchronously changes selection; publish this revision before its callbacks.
        rendered = desired;
        if (rendered.indexOf('|') < 0) {
            prose(0, markwon.toMarkdown(rendered));
            trim(this, 1);
        } else {
            int index = 0;
            for (Node block : ChatBlocks.split(markwon.parse(rendered))) {
                if (block instanceof TableBlock) grid(index++, block);
                else prose(index++, markwon.render(block));
            }
            trim(this, index);
        }
        lastRender = SystemClock.uptimeMillis();
    };

    ChatMarkdownView(Context context) {
        super(context);
        setSaveEnabled(false);
        setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setOrientation(VERTICAL);
    }

    private int dp(int units) {
        return Math.round(units * getResources().getDisplayMetrics().density);
    }

    private final class MessageText extends TextView {
        MessageText(boolean cell) {
            super(ChatMarkdownView.this.getContext());
            setSaveEnabled(false);
            setTextIsSelectable(true);
            setMovementMethod(messageMovement);
            setTextSize(cell ? 13.5f : 15.5f);
            setLineSpacing(dp(cell ? 2 : 3), 1f);
            setIncludeFontPadding(false);
            if (cell) {
                setMinWidth(dp(80));
                setPadding(dp(10), dp(9), dp(10), dp(9));
            }
        }

        @Override protected void onSelectionChanged(int start, int end) {
            super.onSelectionChanged(start, end);
            if (start != end) selection = this;
            else if (selection == this) { selection = null; schedule(); }
        }

        void show(Spanned content) {
            if (getCurrentTextColor() != foreground) setTextColor(foreground);
            if (getLinkTextColors().getDefaultColor() != accent) setLinkTextColor(accent);
            // Most cells remain plain and unchanged as the answer grows below the table.
            boolean hasStyles = content.nextSpanTransition(-1, content.length(), Object.class) != content.length();
            if (!styled && !hasStyles && TextUtils.equals(content, getText())) return;
            styled = hasStyles;
            markwon.setParsedMarkdown(this, content);
            setMovementMethod(messageMovement);
        }
        private boolean styled;
    }

    private static void trim(ViewGroup parent, int size) {
        if (parent.getChildCount() > size) parent.removeViews(size, parent.getChildCount() - size);
    }

    private void put(int index, View view) {
        trim(this, index);
        LayoutParams params = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        if (index > 0) params.topMargin = dp(12);
        addView(view, params);
    }

    private void prose(int index, Spanned content) {
        MessageText text;
        if (getChildAt(index) instanceof MessageText existing) text = existing;
        else { text = new MessageText(false); put(index, text); }
        text.show(content);
    }

    // Markwon table spans learn their heights during draw, too late for streaming TextView layout.
    // TableRow measures every cell before positioning the next row. Keep the scroller across deltas.
    private void grid(int index, Node block) {
        TableLayout table;
        if (getChildAt(index) instanceof HorizontalScrollView scroll) {
            table = (TableLayout) scroll.getChildAt(0);
        } else {
            HorizontalScrollView scroll = new HorizontalScrollView(getContext());
            scroll.setFillViewport(true);
            scroll.setSaveEnabled(false);
            scroll.setHorizontalFadingEdgeEnabled(true);
            scroll.setFadingEdgeLength(dp(22));
            scroll.setScrollbarFadingEnabled(false);
            scroll.setScrollBarSize(dp(2));
            scroll.setClipToOutline(true);
            GradientDrawable panel = new GradientDrawable();
            panel.setCornerRadius(dp(11));
            panel.setColor((foreground & 0xffffff) | 0x08000000);
            scroll.setBackground(panel);
            table = new TableLayout(getContext());
            table.setStretchAllColumns(true);
            scroll.addView(table);
            put(index, scroll);
        }
        int columns = 0;
        for (Node cell = block.getFirstChild().getFirstChild().getFirstChild(); cell != null; cell = cell.getNext()) columns++;
        // Fit ordinary comparisons without a sideways gesture. Keep a readable lower bound
        // for large fonts and scroll wider grids rather than squeezing words into slivers.
        int viewport = getWidth() > 0 ? getWidth() : dp(getResources().getConfiguration().screenWidthDp - 32);
        int minimum = Math.round(dp(104) * getResources().getConfiguration().fontScale);
        int cellLimit = columns > 0 && columns <= 3 ? Math.max(minimum, viewport / columns) : dp(162);
        int rows = 0;
        for (Node section = block.getFirstChild(); section != null; section = section.getNext()) {
            for (Node line = section.getFirstChild(); line != null; line = line.getNext()) {
                TableRow row = (TableRow) table.getChildAt(rows);
                if (row == null) {
                    row = new TableRow(getContext());
                    row.setBaselineAligned(false);
                    table.addView(row);
                }
                row.setBackgroundColor(rows == 0 ? codeBackground : rows % 2 == 0 ? (foreground & 0xffffff) | 0x09000000 : 0);
                int column = 0;
                for (Node node = line.getFirstChild(); node != null; node = node.getNext()) {
                    TableCell cell = (TableCell) node;
                    MessageText text = (MessageText) row.getChildAt(column++);
                    if (text == null) {
                        text = new MessageText(true);
                        text.setTypeface(Typeface.DEFAULT, rows == 0 ? Typeface.BOLD : Typeface.NORMAL);
                        row.addView(text, new TableRow.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
                    }
                    if (text.getMaxWidth() != cellLimit) text.setMaxWidth(cellLimit);
                    text.setGravity(Gravity.TOP | (cell.getAlignment() == TableCell.Alignment.RIGHT ? Gravity.END :
                            cell.getAlignment() == TableCell.Alignment.CENTER ? Gravity.CENTER_HORIZONTAL : Gravity.START));
                    Document inlines = new Document();
                    ChatBlocks.moveContents(cell, inlines);
                    text.show(markwon.render(inlines));
                }
                trim(row, column);
                rows++;
            }
        }
        trim(table, rows);
    }

    void bind(String markdown, int color, int linkColor, int background, Consumer<String> link) {
        onLink = link;
        if (markwon == null || foreground != color || accent != linkColor || codeBackground != background) {
            foreground = color;
            accent = linkColor;
            codeBackground = background;
            markwon = NativeMarkdown.create(getContext(), color, linkColor, background,
                    Typeface.createFromAsset(getContext().getAssets(), "fonts/jetbrainsmono-regular.ttf"),
                    target -> { if (onLink != null) onLink.accept(target); });
            rendered = null;
        }
        desired = markdown;
        schedule();
    }

    private void schedule() {
        if (!scheduled && markwon != null && !desired.equals(rendered) && selection == null) {
            if (rendered == null) { render.run(); return; }
            scheduled = true;
            // Apply new rows before traversal so Compose measures them in the same frame.
            postOnAnimationDelayed(render, Math.max(0, FRAME_MILLIS - (SystemClock.uptimeMillis() - lastRender)));
        }
    }


    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        schedule();
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(render);
        scheduled = false;
        super.onDetachedFromWindow();
    }
}
