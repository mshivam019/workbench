package dev.pocket.workbench;

import android.content.Context;
import android.graphics.Typeface;
import androidx.annotation.NonNull;
import java.util.function.Consumer;
import org.commonmark.node.Image;
import io.noties.markwon.AbstractMarkwonPlugin;
import io.noties.markwon.Markwon;
import io.noties.markwon.MarkwonConfiguration;
import io.noties.markwon.MarkwonVisitor;
import io.noties.markwon.core.MarkwonTheme;
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin;
import io.noties.markwon.ext.tables.TablePlugin;
import io.noties.markwon.ext.tables.TableTheme;

/** The file preview and chat share the same inert-image and confirmed-link policy. */
final class NativeMarkdown {
    private NativeMarkdown() {}

    static Markwon create(Context context, int foreground, int accent, int codeBackground,
                          Typeface codeTypeface, Consumer<String> onLink) {
        return Markwon.builder(context)
                .usePlugin(TablePlugin.create(TableTheme.buildWithDefaults(context)
                        .tableBorderColor((foreground & 0x00ffffff) | 0x60000000)
                        .tableHeaderRowBackgroundColor(codeBackground)
                        .tableOddRowBackgroundColor(codeBackground)
                        .build()))
                .usePlugin(StrikethroughPlugin.create())
                .usePlugin(new AbstractMarkwonPlugin() {
                    @Override public void configureConfiguration(@NonNull MarkwonConfiguration.Builder builder) {
                        builder.linkResolver((view, target) -> onLink.accept(target));
                    }
                    @Override public void configureTheme(@NonNull MarkwonTheme.Builder builder) {
                        builder.linkColor(accent)
                                .codeTextColor(foreground)
                                .codeBlockTextColor(foreground)
                                .codeBackgroundColor(codeBackground)
                                .codeBlockBackgroundColor(codeBackground)
                                .codeTypeface(codeTypeface)
                                .codeBlockTypeface(codeTypeface);
                    }
                    @Override public void configureVisitor(@NonNull MarkwonVisitor.Builder builder) {
                        // Never install an image loader, including for local/data/content images.
                        builder.on(Image.class, (visitor, image) -> {
                            visitor.builder().append("[Image not loaded: ");
                            visitor.visitChildren(image);
                            visitor.builder().append(']');
                        });
                    }
                })
                .build();
    }
}
