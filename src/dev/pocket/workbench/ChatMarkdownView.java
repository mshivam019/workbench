package dev.pocket.workbench;

import android.content.Context;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.text.Spannable;
import android.text.method.BaseMovementMethod;
import android.text.style.ClickableSpan;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.TextView;
import java.util.function.Consumer;
import io.noties.markwon.Markwon;

/** Wrap-content text, never a nested vertical scroller. Live parsing is capped at 10 Hz. */
final class ChatMarkdownView extends TextView {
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
        if (hasSelection() || markwon == null || desired.equals(rendered)) return;
        // setText synchronously changes selection; publish this revision before its callbacks.
        rendered = desired;
        markwon.setMarkdown(this, rendered);
        setMovementMethod(messageMovement);
        lastRender = SystemClock.uptimeMillis();
    };

    ChatMarkdownView(Context context) {
        super(context);
        setSaveEnabled(false);
        setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setTextIsSelectable(true);
        setTextSize(16);
        setLineSpacing(4 * getResources().getDisplayMetrics().density, 1f);
        setPadding(0, 0, 0, 0);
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
            setTextColor(color);
            setLinkTextColor(linkColor);
        }
        desired = markdown;
        schedule();
    }

    private void schedule() {
        if (!scheduled && markwon != null && !desired.equals(rendered) && !hasSelection()) {
            if (rendered == null) { render.run(); return; }
            scheduled = true;
            postDelayed(render, Math.max(0, FRAME_MILLIS - (SystemClock.uptimeMillis() - lastRender)));
        }
    }

    @Override protected void onSelectionChanged(int start, int end) {
        super.onSelectionChanged(start, end);
        if (start == end) schedule();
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
