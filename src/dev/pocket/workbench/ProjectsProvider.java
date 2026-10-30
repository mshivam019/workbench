package dev.pocket.workbench;

import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.graphics.Point;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import android.webkit.MimeTypeMap;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Locale;
import java.util.Set;

/**
 * Exposes only Debian's /root/GitHub to the system file picker and Files app. Every document is
 * resolved through canonical paths, so symlinks can never reach other parts of the app sandbox.
 */
public final class ProjectsProvider extends DocumentsProvider {
    static final String AUTHORITY = "dev.pocket.workbench.documents";
    private static final String ROOT_ID = "projects";
    /** Document IDs are "projects" for /root/GitHub and "projects/<relative path>" below it. */
    private static final String ROOT_DOC = "projects";
    private static final String[] ROOT_COLUMNS = {Root.COLUMN_ROOT_ID, Root.COLUMN_FLAGS, Root.COLUMN_TITLE,
        Root.COLUMN_DOCUMENT_ID, Root.COLUMN_ICON, Root.COLUMN_AVAILABLE_BYTES, Root.COLUMN_MIME_TYPES};
    private static final String[] DOCUMENT_COLUMNS = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_MIME_TYPE,
        Document.COLUMN_DISPLAY_NAME, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS, Document.COLUMN_SIZE};
    /** Source files the platform MIME map does not know; shown as text so editors offer to open them. */
    private static final Set<String> TEXT_EXTENSIONS = Set.of("c", "cc", "cfg", "conf", "cpp", "cs", "css", "csv", "dart",
        "env", "gitignore", "go", "gradle", "h", "hpp", "ini", "java", "js", "json", "jsx", "kt", "kts", "lock", "lua", "md",
        "mjs", "cjs", "php", "properties", "py", "rb", "rs", "sh", "sql", "swift", "toml", "ts", "tsx", "txt", "vue", "xml",
        "yaml", "yml", "zig");

    @Override public boolean onCreate() { return true; }

    private File rootfs() throws IOException {
        return new AppRuntime(getContext()).rootfs.getCanonicalFile();
    }
    /** The canonical /root/GitHub folder, or null when the runtime has not created it. */
    private File base() throws IOException {
        File base = new File(rootfs(), "root/GitHub");
        if (!base.isDirectory()) return null;
        File canonical = base.getCanonicalFile();
        return canonical.equals(base.getAbsoluteFile()) ? canonical : null;
    }
    private File requireBase() throws FileNotFoundException {
        try {
            File base = base();
            if (base == null) throw new FileNotFoundException("Workbench projects are not available.");
            return base;
        } catch (IOException error) { throw new FileNotFoundException(error.getMessage()); }
    }

    /** Resolves a document ID to its logical path, rejecting anything that escapes /root/GitHub. */
    private File file(String documentId) throws FileNotFoundException {
        File base = requireBase();
        if (documentId.equals(ROOT_DOC)) return base;
        if (!documentId.startsWith(ROOT_DOC + "/")) throw new FileNotFoundException("Unknown document.");
        String relative = documentId.substring(ROOT_DOC.length() + 1);
        for (String part : relative.split("/", -1))
            if (part.isEmpty() || part.equals(".") || part.equals("..")) throw new FileNotFoundException("Invalid document.");
        File file = new File(base, relative);
        if (!contained(file)) throw new FileNotFoundException("Document is outside Workbench projects.");
        return file;
    }
    /**
     * True when the file and whatever its symlinks resolve to stay inside /root/GitHub. PRoot stores
     * hard links as symlinks into the rootfs's .l2s folder, which is also allowed.
     */
    private boolean contained(File file) {
        try {
            File base = base();
            if (base == null) return false;
            Path target = file.getCanonicalFile().toPath();
            return target.startsWith(base.toPath()) || target.startsWith(new File(rootfs(), ".l2s").toPath());
        } catch (IOException error) { return false; }
    }
    private String id(File file) throws FileNotFoundException {
        File base = requireBase();
        if (file.equals(base)) return ROOT_DOC;
        String path = file.getAbsolutePath(), prefix = base.getAbsolutePath() + "/";
        if (!path.startsWith(prefix)) throw new FileNotFoundException("Document is outside Workbench projects.");
        return ROOT_DOC + "/" + path.substring(prefix.length());
    }

    @Override public Cursor queryRoots(String[] projection) {
        MatrixCursor result = new MatrixCursor(projection != null ? projection : ROOT_COLUMNS);
        try {
            File base = base();
            if (base == null) return result;
            result.newRow().add(Root.COLUMN_ROOT_ID, ROOT_ID)
                .add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE | Root.FLAG_SUPPORTS_IS_CHILD | Root.FLAG_LOCAL_ONLY)
                .add(Root.COLUMN_TITLE, "Workbench projects")
                .add(Root.COLUMN_DOCUMENT_ID, ROOT_DOC)
                .add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
                .add(Root.COLUMN_AVAILABLE_BYTES, base.getUsableSpace())
                .add(Root.COLUMN_MIME_TYPES, "*/*");
        } catch (IOException ignored) { /* No root while the runtime is unavailable. */ }
        return result;
    }

    @Override public Cursor queryDocument(String documentId, String[] projection) throws FileNotFoundException {
        MatrixCursor result = new MatrixCursor(projection != null ? projection : DOCUMENT_COLUMNS);
        File file = file(documentId);
        if (!file.exists()) throw new FileNotFoundException("Document no longer exists.");
        row(result, documentId, file);
        return result;
    }

    @Override public Cursor queryChildDocuments(String parentDocumentId, String[] projection, String sortOrder) throws FileNotFoundException {
        MatrixCursor result = new MatrixCursor(projection != null ? projection : DOCUMENT_COLUMNS);
        File parent = file(parentDocumentId);
        File[] children = parent.listFiles();
        if (children != null) for (File child : children) {
            // Hide entries whose symlinks lead outside the projects folder instead of failing the listing.
            if (contained(child) && child.exists()) row(result, parentDocumentId + "/" + child.getName(), child);
        }
        result.setNotificationUri(getContext().getContentResolver(), DocumentsContract.buildChildDocumentsUri(AUTHORITY, parentDocumentId));
        return result;
    }

    private void row(MatrixCursor result, String documentId, File file) {
        boolean directory = file.isDirectory();
        int flags = 0;
        if (directory) flags |= Document.FLAG_DIR_SUPPORTS_CREATE;
        else {
            flags |= Document.FLAG_SUPPORTS_WRITE;
            if (mime(file.getName()).startsWith("image/")) flags |= Document.FLAG_SUPPORTS_THUMBNAIL;
        }
        if (!documentId.equals(ROOT_DOC)) flags |= Document.FLAG_SUPPORTS_DELETE | Document.FLAG_SUPPORTS_RENAME;
        result.newRow().add(Document.COLUMN_DOCUMENT_ID, documentId)
            .add(Document.COLUMN_MIME_TYPE, directory ? Document.MIME_TYPE_DIR : mime(file.getName()))
            .add(Document.COLUMN_DISPLAY_NAME, documentId.equals(ROOT_DOC) ? "GitHub" : file.getName())
            .add(Document.COLUMN_LAST_MODIFIED, file.lastModified())
            .add(Document.COLUMN_FLAGS, flags)
            .add(Document.COLUMN_SIZE, directory ? null : file.length());
    }

    static String mime(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return "application/octet-stream";
        String extension = name.substring(dot + 1).toLowerCase(Locale.ROOT);
        String known = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
        if (known != null) return known;
        return TEXT_EXTENSIONS.contains(extension) ? "text/plain" : "application/octet-stream";
    }

    @Override public String getDocumentType(String documentId) throws FileNotFoundException {
        File file = file(documentId);
        return file.isDirectory() ? Document.MIME_TYPE_DIR : mime(file.getName());
    }

    @Override public boolean isChildDocument(String parentDocumentId, String documentId) {
        return documentId.startsWith(parentDocumentId + "/");
    }

    @Override public ParcelFileDescriptor openDocument(String documentId, String mode, CancellationSignal signal) throws FileNotFoundException {
        File file = file(documentId);
        if (file.isDirectory()) throw new FileNotFoundException("Folders cannot be opened as files.");
        int flags = ParcelFileDescriptor.parseMode(mode);
        // Writing must not create a file through a symlink that was not checked.
        if (!file.exists()) throw new FileNotFoundException("Document no longer exists.");
        if ((flags & ParcelFileDescriptor.MODE_WRITE_ONLY) == 0) return ParcelFileDescriptor.open(file, flags);
        // Refresh the size and date shown in the Files app once the writer closes the file.
        try { return ParcelFileDescriptor.open(file, flags, new Handler(Looper.getMainLooper()), failure -> notifyParent(documentId)); }
        catch (IOException error) { throw new FileNotFoundException(error.getMessage()); }
    }

    @Override public AssetFileDescriptor openDocumentThumbnail(String documentId, Point sizeHint, CancellationSignal signal) throws FileNotFoundException {
        File file = file(documentId);
        if (!mime(file.getName()).startsWith("image/")) throw new FileNotFoundException("No thumbnail.");
        return new AssetFileDescriptor(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), 0, AssetFileDescriptor.UNKNOWN_LENGTH);
    }

    @Override public String createDocument(String parentDocumentId, String mimeType, String displayName) throws FileNotFoundException {
        File parent = file(parentDocumentId);
        if (!parent.isDirectory()) throw new FileNotFoundException("Not a folder.");
        String name = cleanName(displayName);
        boolean directory = Document.MIME_TYPE_DIR.equals(mimeType);
        if (!directory && name.indexOf('.') <= 0 && mimeType != null) {
            String extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType);
            if (extension != null) name = name + "." + extension;
        }
        int dot = directory ? -1 : name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name, extension = dot > 0 ? name.substring(dot) : "";
        try {
            for (int n = 0; n < 1000; n++) {
                File candidate = new File(parent, n == 0 ? name : stem + " (" + n + ")" + extension);
                boolean created = directory ? candidate.mkdir() : candidate.createNewFile();
                if (created) {
                    notifyParent(parentDocumentId + "/" + candidate.getName());
                    return parentDocumentId + "/" + candidate.getName();
                }
                if (!candidate.exists() && !Files.isSymbolicLink(candidate.toPath())) throw new IOException("Could not create " + name);
            }
            throw new IOException("Too many files named " + name);
        } catch (IOException error) { throw new FileNotFoundException(error.getMessage()); }
    }

    @Override public String renameDocument(String documentId, String displayName) throws FileNotFoundException {
        if (documentId.equals(ROOT_DOC)) throw new FileNotFoundException("The projects folder cannot be renamed.");
        File file = file(documentId);
        File target = new File(file.getParentFile(), cleanName(displayName));
        if (target.getName().equals(file.getName())) return null;
        // Never overwrite: Files.move without REPLACE_EXISTING fails when the target exists.
        try { Files.move(file.toPath(), target.toPath(), LinkOption.NOFOLLOW_LINKS); }
        catch (IOException error) { throw new FileNotFoundException(target.exists() ? target.getName() + " already exists." : error.getMessage()); }
        String renamed = id(target);
        notifyParent(documentId);
        return renamed;
    }

    @Override public void deleteDocument(String documentId) throws FileNotFoundException {
        if (documentId.equals(ROOT_DOC)) throw new FileNotFoundException("The projects folder cannot be deleted.");
        File file = file(documentId);
        try {
            // walkFileTree does not follow symlinks, so only links themselves are removed.
            Files.walkFileTree(file.toPath(), new SimpleFileVisitor<Path>() {
                @Override public FileVisitResult visitFile(Path path, BasicFileAttributes attributes) throws IOException {
                    Files.delete(path);
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult postVisitDirectory(Path path, IOException failure) throws IOException {
                    if (failure != null) throw failure;
                    Files.delete(path);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException error) { throw new FileNotFoundException("Could not delete: " + error.getMessage()); }
        notifyParent(documentId);
    }

    private static String cleanName(String value) throws FileNotFoundException {
        String name = (value == null ? "" : value).replaceAll("[\\p{Cntrl}/\\\\]", "_").trim();
        if (name.isEmpty() || name.equals(".") || name.equals("..")) throw new FileNotFoundException("Invalid name.");
        return name;
    }

    private void notifyParent(String documentId) {
        int slash = documentId.lastIndexOf('/');
        if (slash < 0) return;
        Uri uri = DocumentsContract.buildChildDocumentsUri(AUTHORITY, documentId.substring(0, slash));
        getContext().getContentResolver().notifyChange(uri, null);
    }
}
