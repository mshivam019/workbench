package dev.pocket.workbench;

import android.content.Context;
import android.graphics.Typeface;
import android.view.ViewGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.function.Consumer;
import io.noties.markwon.Markwon;

/** Native, draft-only Markdown rendering. No HTML, image, file or network loaders. */
final class MarkdownPreviewView extends ScrollView {
    private final TextView text;
    private final Typeface codeTypeface;
    private Markwon markwon;
    private String rendered;
    private int textSize = -1;
    private int foreground, accent, codeBackground;
    private Consumer<String> onLink;

    MarkdownPreviewView(Context context) {
        super(context);
        setSaveEnabled(false);
        setFillViewport(true);
        text = new TextView(context);
        text.setSaveEnabled(false);
        text.setTextIsSelectable(true);
        text.setLineSpacing(dp(4), 1f);
        text.setPadding(dp(16), dp(16), dp(16), dp(32));
        addView(text, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        codeTypeface = Typeface.createFromAsset(context.getAssets(), "fonts/jetbrainsmono-regular.ttf");
    }

    void bind(String draft, int size, int color, int linkColor, int background, Consumer<String> link) {
        onLink = link;
        boolean changed = markwon == null || foreground != color || accent != linkColor || codeBackground != background;
        if (changed) {
            foreground = color;
            accent = linkColor;
            codeBackground = background;
            markwon = NativeMarkdown.create(getContext(), foreground, accent, codeBackground,
                    codeTypeface, target -> { if (onLink != null) onLink.accept(target); });
        }
        boolean sizeChanged = textSize != size;
        text.setTextColor(color);
        text.setLinkTextColor(linkColor);
        if (sizeChanged) {
            text.setTextSize(size);
            textSize = size;
        }
        if (changed || !draft.equals(rendered)) {
            int scroll = getScrollY();
            markwon.setMarkdown(text, draft);
            rendered = draft;
            post(() -> scrollTo(0, scroll));
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
