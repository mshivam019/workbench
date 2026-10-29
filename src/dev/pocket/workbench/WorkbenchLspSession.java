package dev.pocket.workbench;

import android.os.Bundle;
import android.widget.Toast;
import io.github.rosemoe.sora.event.ContentChangeEvent;
import io.github.rosemoe.sora.event.SubscriptionReceipt;
import io.github.rosemoe.sora.lang.Language;
import io.github.rosemoe.sora.lang.QuickQuoteHandler;
import io.github.rosemoe.sora.lang.analysis.AnalyzeManager;
import io.github.rosemoe.sora.lang.completion.CompletionPublisher;
import io.github.rosemoe.sora.lang.diagnostic.DiagnosticDetail;
import io.github.rosemoe.sora.lang.diagnostic.DiagnosticRegion;
import io.github.rosemoe.sora.lang.diagnostic.DiagnosticsContainer;
import io.github.rosemoe.sora.lang.format.Formatter;
import io.github.rosemoe.sora.lang.smartEnter.NewlineHandler;
import io.github.rosemoe.sora.text.CharPosition;
import io.github.rosemoe.sora.text.Content;
import io.github.rosemoe.sora.text.ContentReference;
import io.github.rosemoe.sora.widget.CodeEditor;
import io.github.rosemoe.sora.widget.SymbolPairMatch;
import org.eclipse.lsp4j.*;
import org.eclipse.lsp4j.jsonrpc.Launcher;
import org.eclipse.lsp4j.launch.LSPLauncher;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.LanguageServer;
import java.net.URI;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

/** One document/server lifetime, with ordered UTF-16 incremental draft synchronization. */
final class WorkbenchLspSession implements AutoCloseable {
    interface Listener {
        void status(String value);
        void definition(String guestPath, int zeroBasedLine, int zeroBasedColumn);
    }

    private final CodeEditor editor;
    private final String root, path, uri, languageId;
    private final Supplier<Language> fallbackFactory;
    private final Listener listener;
    private final WorkbenchLspTransport transport;
    private final ExecutorService commands = Executors.newSingleThreadExecutor(r -> new Thread(r, "workbench-lsp-document"));
    private final ExecutorService protocol = Executors.newCachedThreadPool(r -> new Thread(r, "workbench-lsp-protocol"));
    private SubscriptionReceipt<ContentChangeEvent> subscription;
    private Language wrapper;
    private LanguageServer server;
    private Future<?> listening;
    private CompletableFuture<?> definitionRequest;
    private volatile boolean closed, ready;
    private volatile int version = 1;
    private boolean started, documentOpened;

    WorkbenchLspSession(CodeEditor editor, String guestRoot, String guestPath,
                        Supplier<Language> fallbackFactory, Listener listener) {
        this.editor = editor;
        root = guestRoot;
        path = guestPath;
        uri = fileUri(path);
        languageId = languageId(path);
        this.fallbackFactory = fallbackFactory;
        this.listener = listener;
        transport = new WorkbenchLspTransport(new AppRuntime(editor.getContext()), root);
    }

    static boolean supports(String path) { return !languageId(path).isEmpty(); }
    private static String languageId(String path) {
        String extension = path.substring(path.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        switch (extension) {
            case "ts": case "mts": case "cts": return "typescript";
            case "tsx": return "typescriptreact";
            case "js": case "mjs": case "cjs": return "javascript";
            case "jsx": return "javascriptreact";
            default: return "";
        }
    }
    private static String fileUri(String path) {
        try { return new URI("file", "", path, null).toASCIIString(); }
        catch (java.net.URISyntaxException error) { throw new IllegalArgumentException("Invalid guest path", error); }
    }
    boolean isReady() { return ready && !closed; }

    void start() {
        if (started || closed) return;
        started = true;
        if (languageId.isEmpty() || !root.startsWith("/") || !path.startsWith("/")) {
            status("TypeScript disabled: no local JS/TS project"); return;
        }
        // A fresh TextMate instance is owned by this wrapper; setEditorLanguage destroys
        // the previously installed language, so an existing instance cannot be reused.
        wrapper = new EditorLanguage(fallbackFactory.get());
        editor.setEditorLanguage(wrapper);
        String initialDraft = editor.getText().toString();
        subscription = editor.subscribeEvent(ContentChangeEvent.class, (event, unsubscribe) -> {
            if (closed) return;
            int nextVersion = ++version;
            TextDocumentContentChangeEvent change;
            if (event.getAction() == ContentChangeEvent.ACTION_SET_NEW_TEXT) {
                change = new TextDocumentContentChangeEvent(event.getChangedText().toString());
            } else {
                CharPosition start = event.getChangeStart(), end = event.getChangeEnd();
                Position from = new Position(start.line, start.column);
                Position to = event.getAction() == ContentChangeEvent.ACTION_INSERT
                    ? new Position(start.line, start.column) : new Position(end.line, end.column);
                change = new TextDocumentContentChangeEvent(new Range(from, to),
                    event.getAction() == ContentChangeEvent.ACTION_DELETE ? "" : event.getChangedText().toString());
            }
            editor.setDiagnostics(null);
            commands.execute(() -> {
                if (!ready || closed) return;
                server.getTextDocumentService().didChange(new DidChangeTextDocumentParams(
                    new VersionedTextDocumentIdentifier(uri, nextVersion), Collections.singletonList(change)));
            });
        });
        status("TypeScript connecting…");
        commands.execute(() -> initialize(initialDraft));
    }

    private void initialize(String draft) {
        try {
            if (closed) return;
            transport.start();
            if (closed) return;
            Launcher<LanguageServer> launcher = LSPLauncher.createClientLauncher(new Client(),
                transport.getInputStream(), transport.getOutputStream(), protocol, consumer -> consumer);
            server = launcher.getRemoteProxy();
            listening = launcher.startListening();
            InitializeParams params = new InitializeParams();
            params.setRootUri(fileUri(root));
            params.setWorkspaceFolders(Collections.singletonList(new WorkspaceFolder(fileUri(root), root.substring(root.lastIndexOf('/') + 1))));
            CompletionItemCapabilities items = new CompletionItemCapabilities();
            items.setSnippetSupport(false);
            CompletionCapabilities completion = new CompletionCapabilities();
            completion.setCompletionItem(items);
            TextDocumentClientCapabilities text = new TextDocumentClientCapabilities();
            text.setCompletion(completion);
            text.setDefinition(new DefinitionCapabilities());
            PublishDiagnosticsCapabilities diagnostics = new PublishDiagnosticsCapabilities();
            diagnostics.setVersionSupport(true);
            text.setPublishDiagnostics(diagnostics);
            ClientCapabilities capabilities = new ClientCapabilities();
            capabilities.setTextDocument(text);
            params.setCapabilities(capabilities);
            // Obtained verbatim from the shared toolchain's lsp-config, including its
            // pinned tsserver path and disabled automatic typing acquisition.
            params.setInitializationOptions(transport.initializationOptions());
            InitializeResult result = server.initialize(params).get(30, TimeUnit.SECONDS);
            if (closed) return;
            if (result.getCapabilities().getCompletionProvider() == null)
                throw new IllegalStateException("Local server did not advertise completion");
            server.initialized(new InitializedParams());
            server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(new TextDocumentItem(uri, languageId, 1, draft)));
            documentOpened = true;
            ready = true;
            status("TypeScript ready");
            protocol.execute(() -> {
                try { listening.get(); }
                catch (Exception ignored) { }
                if (!closed) {
                    ready = false;
                    status("TypeScript disabled: local server stopped" + transport.errorDetail());
                    transport.close();
                }
            });
        } catch (Exception error) {
            ready = false;
            status("TypeScript disabled: " + message(error) + transport.errorDetail());
            transport.close();
        } finally {
            if (closed) transport.close();
        }
    }

    private void status(String value) { editor.post(() -> { if (!closed) listener.status(value); }); }
    private static String message(Throwable error) {
        while (error.getCause() != null) error = error.getCause();
        return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }

    void goToDefinition() {
        if (!isReady()) return;
        int requestedVersion = version;
        CharPosition cursor = editor.getCursor().left();
        DefinitionParams params = new DefinitionParams(new TextDocumentIdentifier(uri), new Position(cursor.line, cursor.column));
        commands.execute(() -> {
            if (!isReady() || requestedVersion != version) return;
            if (definitionRequest != null) definitionRequest.cancel(true);
            var request = server.getTextDocumentService().definition(params);
            definitionRequest = request;
            request.whenComplete((result, error) -> {
                if (closed || requestedVersion != version) return;
                String target = null; Range range = null;
                if (error == null && result != null) {
                    if (result.isLeft() && !result.getLeft().isEmpty()) {
                        Location location = result.getLeft().get(0); target = location.getUri(); range = location.getRange();
                    } else if (result.isRight() && !result.getRight().isEmpty()) {
                        LocationLink location = result.getRight().get(0); target = location.getTargetUri(); range = location.getTargetSelectionRange();
                    }
                }
                final String targetUri = target; final Range selection = range;
                editor.post(() -> {
                    if (closed || requestedVersion != version) return;
                    if (targetUri == null || selection == null) {
                        Toast.makeText(editor.getContext(), error == null ? "No definition found" : "Definition unavailable: " + message(error), Toast.LENGTH_SHORT).show();
                        return;
                    }
                    try {
                        URI parsed = URI.create(targetUri);
                        if (!"file".equals(parsed.getScheme()) || (parsed.getAuthority() != null && !parsed.getAuthority().isEmpty()))
                            throw new IllegalArgumentException("Definition is not a local guest file");
                        listener.definition(parsed.getPath(), selection.getStart().getLine(), selection.getStart().getCharacter());
                    } catch (IllegalArgumentException invalid) {
                        Toast.makeText(editor.getContext(), invalid.getMessage(), Toast.LENGTH_SHORT).show();
                    }
                });
            });
        });
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        if (subscription != null) subscription.unsubscribe();
        if (editor.getEditorLanguage() == wrapper) editor.setEditorLanguage(fallbackFactory.get());
        editor.setDiagnostics(null);
        if (!ready) transport.requestStop();
        commands.execute(() -> {
            try {
                if (definitionRequest != null) definitionRequest.cancel(true);
                if (server != null && documentOpened) {
                    server.getTextDocumentService().didClose(new DidCloseTextDocumentParams(new TextDocumentIdentifier(uri)));
                    server.shutdown().get(2, TimeUnit.SECONDS);
                    server.exit();
                }
            } catch (Exception ignored) { }
            finally {
                ready = false;
                transport.close();
                if (listening != null) listening.cancel(true);
                protocol.shutdownNow();
            }
        });
        commands.shutdown();
    }

    private final class Client implements LanguageClient {
        @Override public void telemetryEvent(Object value) { }
        @Override public void showMessage(MessageParams value) {
            if (!ready) status("TypeScript: " + value.getMessage());
        }
        @Override public CompletableFuture<MessageActionItem> showMessageRequest(ShowMessageRequestParams value) {
            return CompletableFuture.completedFuture(null);
        }
        @Override public void logMessage(MessageParams value) { }
        @Override public void publishDiagnostics(PublishDiagnosticsParams params) {
            if (!uri.equals(params.getUri()) || closed) return;
            int receivedVersion = version;
            if (params.getVersion() != null && params.getVersion() != receivedVersion) return;
            editor.post(() -> {
                if (closed || version != receivedVersion) return;
                DiagnosticsContainer container = new DiagnosticsContainer();
                Content content = editor.getText(); long id = 0;
                for (Diagnostic diagnostic : params.getDiagnostics()) {
                    int start = index(content, diagnostic.getRange().getStart());
                    int end = index(content, diagnostic.getRange().getEnd());
                    short severity = diagnostic.getSeverity() == DiagnosticSeverity.Error ? DiagnosticRegion.SEVERITY_ERROR
                        : diagnostic.getSeverity() == DiagnosticSeverity.Warning ? DiagnosticRegion.SEVERITY_WARNING : DiagnosticRegion.SEVERITY_TYPO;
                    String code = diagnostic.getCode() == null ? "" : diagnostic.getCode().isLeft()
                        ? diagnostic.getCode().getLeft() : String.valueOf(diagnostic.getCode().getRight());
                    String title = (code.isEmpty() ? "TypeScript" : "TS" + code) + ": " + diagnostic.getMessage();
                    container.addDiagnostic(new DiagnosticRegion(start, Math.max(start, end), severity, id++,
                        new DiagnosticDetail(title, diagnostic.getMessage(), null, null)));
                }
                editor.setDiagnostics(container);
            });
        }
    }

    private static int index(Content content, Position position) {
        int line = Math.max(0, Math.min(content.getLineCount() - 1, position.getLine()));
        return content.getCharIndex(line, Math.max(0, Math.min(content.getColumnCount(line), position.getCharacter())));
    }

    private final class EditorLanguage implements Language {
        private final Language fallback;
        EditorLanguage(Language fallback) { this.fallback = fallback; }
        @Override public AnalyzeManager getAnalyzeManager() { return fallback.getAnalyzeManager(); }
        @Override public int getInterruptionLevel() { return INTERRUPTION_LEVEL_STRONG; }
        @Override public void requireAutoComplete(ContentReference content, CharPosition position, CompletionPublisher publisher, Bundle arguments) {
            if (!isReady()) return; // No fake keyword/word completion when the server is unavailable.
            int requestedVersion = version;
            int prefix = position.column;
            while (prefix > 0 && Character.isJavaIdentifierPart(content.charAt(position.line, prefix - 1))) prefix--;
            int prefixLength = position.column - prefix;
            CompletionParams params = new CompletionParams(new TextDocumentIdentifier(uri), new Position(position.line, position.column));
            params.setContext(new CompletionContext(CompletionTriggerKind.Invoked));
            CompletableFuture<List<org.eclipse.lsp4j.CompletionItem>> response = new CompletableFuture<>();
            try {
                commands.execute(() -> {
                    if (!isReady() || requestedVersion != version || response.isCancelled()) { response.complete(Collections.emptyList()); return; }
                    var request = server.getTextDocumentService().completion(params);
                    response.whenComplete((items, error) -> { if (response.isCancelled()) request.cancel(true); });
                    request.whenComplete((result, error) -> {
                        if (error != null) response.completeExceptionally(error);
                        else response.complete(result == null ? Collections.emptyList() : result.isLeft() ? result.getLeft() : result.getRight().getItems());
                    });
                });
            } catch (RejectedExecutionException closedSession) { return; }
            try {
                for (org.eclipse.lsp4j.CompletionItem item : response.get(5, TimeUnit.SECONDS)) {
                    publisher.checkCancelled();
                    if (requestedVersion != version || closed) return;
                    publisher.addItem(new NativeCompletion(item, prefixLength, requestedVersion));
                }
            } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); response.cancel(true); }
            catch (ExecutionException | TimeoutException ignored) { response.cancel(true); }
        }
        @Override public int getIndentAdvance(ContentReference content, int line, int column) { return fallback.getIndentAdvance(content, line, column); }
        @Override public int getIndentAdvance(ContentReference content, int line, int column, int spaces, int tabs) { return fallback.getIndentAdvance(content, line, column, spaces, tabs); }
        @Override public boolean useTab() { return fallback.useTab(); }
        @Override public Formatter getFormatter() { return fallback.getFormatter(); }
        @Override public SymbolPairMatch getSymbolPairs() { return fallback.getSymbolPairs(); }
        @Override public NewlineHandler[] getNewlineHandlers() { return fallback.getNewlineHandlers(); }
        @Override public QuickQuoteHandler getQuickQuoteHandler() { return fallback.getQuickQuoteHandler(); }
        @Override public void destroy() { fallback.destroy(); }
    }

    private final class NativeCompletion extends io.github.rosemoe.sora.lang.completion.CompletionItem {
        private final org.eclipse.lsp4j.CompletionItem item;
        private final int requestVersion;
        NativeCompletion(org.eclipse.lsp4j.CompletionItem item, int prefixLength, int requestVersion) {
            super(item.getLabel(), item.getDetail());
            this.item = item; this.prefixLength = prefixLength; this.requestVersion = requestVersion;
            sortText = item.getSortText();
        }
        @Override public void performCompletion(CodeEditor view, Content content, int line, int column) {
            if (closed || version != requestVersion) return;
            List<TextEdit> edits = new ArrayList<>();
            TextEdit primary;
            if (item.getTextEdit() != null) {
                primary = item.getTextEdit().isLeft() ? item.getTextEdit().getLeft()
                    : new TextEdit(item.getTextEdit().getRight().getReplace(), item.getTextEdit().getRight().getNewText());
            } else {
                primary = new TextEdit(new Range(new Position(line, column - prefixLength), new Position(line, column)),
                    item.getInsertText() == null ? item.getLabel() : item.getInsertText());
            }
            edits.add(primary);
            if (item.getAdditionalTextEdits() != null) edits.addAll(item.getAdditionalTextEdits());
            // All ranges refer to the same pre-completion draft; apply back-to-front.
            edits.sort((a, b) -> Integer.compare(index(content, b.getRange().getStart()), index(content, a.getRange().getStart())));
            int cursor = index(content, primary.getRange().getStart()) + primary.getNewText().length();
            int primaryStart = index(content, primary.getRange().getStart());
            for (TextEdit edit : edits) {
                int start = index(content, edit.getRange().getStart()), end = index(content, edit.getRange().getEnd());
                if (edit != primary && start <= primaryStart) cursor += edit.getNewText().length() - (end - start);
                content.replace(start, end, edit.getNewText());
            }
            CharPosition target = content.getIndexer().getCharPosition(Math.max(0, Math.min(content.length(), cursor)));
            view.setSelection(target.line, target.column);
        }
    }
}
