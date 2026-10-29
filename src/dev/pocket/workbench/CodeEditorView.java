package dev.pocket.workbench;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.InputType;
import java.io.InputStream;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Consumer;
import io.github.rosemoe.sora.event.ContentChangeEvent;
import io.github.rosemoe.sora.lang.EmptyLanguage;
import io.github.rosemoe.sora.lang.Language;
import io.github.rosemoe.sora.langs.textmate.TextMateColorScheme;
import io.github.rosemoe.sora.langs.textmate.TextMateLanguage;
import io.github.rosemoe.sora.langs.textmate.registry.GrammarRegistry;
import io.github.rosemoe.sora.langs.textmate.registry.ThemeRegistry;
import io.github.rosemoe.sora.langs.textmate.registry.model.ThemeModel;
import io.github.rosemoe.sora.langs.textmate.registry.provider.AssetsFileResolver;
import io.github.rosemoe.sora.langs.textmate.registry.FileProviderRegistry;
import io.github.rosemoe.sora.widget.CodeEditor;
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme;
import org.eclipse.tm4e.core.registry.IThemeSource;

/** Native editor state survives Compose draft updates and Markdown preview toggles. */
final class CodeEditorView extends CodeEditor {
    private static boolean textMateLoaded;
    private boolean binding, editing, disposed;
    private String value = "", scope, theme;
    private int textSize = -1;
    private Consumer<String> onEdit;
    private String lspRoot, lspPath;
    private WorkbenchLspSession lsp;
    private WorkbenchLspSession.Listener lspListener;
    private String lspStatus = "";

    CodeEditorView(Context context) {
        super(context);
        // Draft persistence belongs to FileDocument, not Android's Binder-sized saved state.
        setSaveEnabled(false);
        setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        getProps().allowFullscreen = false;
        setTypefaceText(Typeface.createFromAsset(context.getAssets(), "fonts/jetbrainsmono-regular.ttf"));
        setTypefaceLineNumber(getTypefaceText());
        setLineNumberEnabled(true);
        setPinLineNumber(true);
        setFirstLineNumberAlwaysVisible(true);
        setLineNumberAlign(Paint.Align.RIGHT);
        setLineNumberMarginLeft(8 * getDpUnit());
        setDividerMargin(8 * getDpUnit(), 12 * getDpUnit());
        setDividerWidth(getDpUnit());
        setScrollBarEnabled(true);
        setTabWidth(4);
        setUndoEnabled(true);
        setEditable(false);
        setSoftKeyboardEnabled(false);
        setFocusable(true);
        setFocusableInTouchMode(true);
        setBackgroundColor(Color.TRANSPARENT);
        loadTextMate(context.getApplicationContext());
        selectTheme(true);
        subscribeEvent(ContentChangeEvent.class, (event, unsubscribe) -> {
            if (binding || disposed) return;
            value = getText().toString();
            if (onEdit != null) onEdit.accept(value);
        });
    }

    private static synchronized void loadTextMate(Context context) {
        if (textMateLoaded) return;
        FileProviderRegistry.getInstance().addFileProvider(new AssetsFileResolver(context.getAssets()));
        try {
            for (String name : new String[]{"workbench-dark", "workbench-light"}) {
                String path = "textmate/" + name + ".json";
                try (InputStream stream = context.getAssets().open(path)) {
                    ThemeModel model = new ThemeModel(IThemeSource.fromInputStream(stream, path, null), name);
                    model.setDark(name.endsWith("dark"));
                    ThemeRegistry.getInstance().loadTheme(model);
                }
            }
            ThemeRegistry.getInstance().setTheme("workbench-dark");
            GrammarRegistry.getInstance().loadGrammars("textmate/languages.json");
            textMateLoaded = true;
        } catch (Exception error) {
            throw new IllegalStateException("Cannot load bundled editor grammars", error);
        }
    }

    private void selectTheme(boolean dark) {
        String next = dark ? "workbench-dark" : "workbench-light";
        if (next.equals(theme)) return;
        try {
            ThemeRegistry.getInstance().setTheme(next);
            if (!(getColorScheme() instanceof TextMateColorScheme)) {
                setColorScheme(TextMateColorScheme.create(ThemeRegistry.getInstance()));
            }
            theme = next;
        } catch (Exception error) {
            throw new IllegalStateException("Cannot load bundled editor theme", error);
        }
    }

    void language(String path) {
        String name = path.substring(path.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        String extension = name.substring(name.lastIndexOf('.') + 1);
        String next = switch (extension) {
            case "js", "mjs", "cjs" -> "source.js";
            case "jsx" -> "source.js.jsx";
            case "ts", "mts", "cts" -> "source.ts";
            case "tsx" -> "source.tsx";
            case "py", "pyw", "pyi" -> "source.python";
            case "json" -> "source.json";
            case "jsonc" -> "source.json.comments";
            case "sh", "bash", "zsh" -> "source.shell";
            case "md", "markdown", "mdown", "mkd" -> "text.html.markdown";
            default -> name.equals(".bashrc") || name.equals(".profile") || name.equals(".zshrc")
                    ? "source.shell" : null;
        };
        if (Objects.equals(scope, next)) return;
        disconnectLsp();
        scope = next;
        setEditorLanguage(newFallbackLanguage());
    }

    private Language newFallbackLanguage() {
        return scope == null ? new EmptyLanguage() : TextMateLanguage.create(scope, true);
    }

    void bind(String content, boolean edit, int size, boolean wrap, int foreground, int gutter,
              Consumer<String> changed) {
        if (disposed) return;
        onEdit = changed;
        // A keystroke already updated this same Content. Never reset selection, IME or undo here.
        if (!value.equals(content)) {
            binding = true;
            try {
                setText(content);
                value = content;
            } finally {
                binding = false;
            }
        }
        selectTheme(Color.red(foreground) + Color.green(foreground) + Color.blue(foreground) > 384);
        EditorColorScheme colors = getColorScheme();
        colors.setColor(EditorColorScheme.TEXT_NORMAL, foreground);
        colors.setColor(EditorColorScheme.LINE_NUMBER, gutter);
        colors.setColor(EditorColorScheme.LINE_NUMBER_CURRENT, foreground);
        colors.setColor(EditorColorScheme.WHOLE_BACKGROUND, Color.TRANSPARENT);
        colors.setColor(EditorColorScheme.LINE_NUMBER_BACKGROUND, Color.TRANSPARENT);
        if (textSize != size) {
            textSize = size;
            setTextSize(size);
        }
        setWordwrap(wrap);
        if (editing != edit) {
            editing = edit;
            setEditable(edit);
            setSoftKeyboardEnabled(edit);
        }
    }

    void insert(String text) {
        if (!editing || !isEditable() || disposed) return;
        insertText(text, text.length());
        requestFocus();
    }

    @Override public void undo() {
        if (editing && isEditable() && canUndo()) super.undo();
    }

    @Override public void redo() {
        if (editing && isEditable() && canRedo()) super.redo();
    }

    void jumpTo(int line, int column) {
        if (disposed) return;
        int targetLine = Math.max(0, Math.min(line, getText().getLineCount() - 1));
        int targetColumn = Math.max(0, Math.min(column, getText().getColumnCount(targetLine)));
        setSelection(targetLine, targetColumn);
    }

    void connectLsp(String root, String path, WorkbenchLspSession.Listener listener) {
        if (disposed) return;
        boolean same = Objects.equals(root, lspRoot) && Objects.equals(path, lspPath);
        lspListener = listener;
        if (same) {
            if (listener != null && !lspStatus.isEmpty()) listener.status(lspStatus);
            ensureLsp();
            return;
        }
        closeLsp();
        lspRoot = root;
        lspPath = path;
        lspStatus = "";
        ensureLsp();
    }

    private void ensureLsp() {
        if (disposed || lsp != null || lspRoot == null || lspPath == null || !isAttachedToWindow()) return;
        lsp = new WorkbenchLspSession(this, lspRoot, lspPath, this::newFallbackLanguage,
                new WorkbenchLspSession.Listener() {
                    @Override public void status(String status) {
                        lspStatus = status;
                        if (lspListener != null) lspListener.status(status);
                    }
                    @Override public void definition(String path, int line, int column) {
                        if (lspListener != null) lspListener.definition(path, line, column);
                    }
                });
        lsp.start();
    }

    boolean isLspReady() { return lsp != null && lsp.isReady(); }

    void goToDefinition() {
        if (lsp != null) lsp.goToDefinition();
    }

    private void closeLsp() {
        WorkbenchLspSession previous = lsp;
        lsp = null;
        if (previous != null) previous.close();
    }

    void disconnectLsp() {
        closeLsp();
        lspRoot = lspPath = null;
        lspListener = null;
        lspStatus = "";
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        ensureLsp();
    }

    @Override protected void onDetachedFromWindow() {
        closeLsp();
        super.onDetachedFromWindow();
    }

    void dispose() {
        if (disposed) return;
        disposed = true;
        onEdit = null;
        disconnectLsp();
        release();
    }
}
