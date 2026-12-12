package dev.pocket.workbench;

import java.util.Locale;
import java.util.Set;

/** Normalize picker metadata once, before preview and submission use it. */
final class AttachmentPolicy {
    enum Action { SEND, PDF_TEXT, IMAGE_TEXT, UNSUPPORTED }
    private static final Set<String> IMAGES = Set.of("image/png", "image/jpeg", "image/gif", "image/webp");
    private static final Set<String> TEXT = Set.of("application/json", "application/xml", "application/javascript",
        "application/x-javascript", "application/x-sh", "application/sql", "application/yaml", "application/x-yaml",
        "application/toml", "application/x-python");
    private static final Set<String> CODE = Set.of("txt", "md", "py", "java", "kt", "kts", "js", "jsx", "ts", "tsx",
        "json", "yaml", "yml", "toml", "xml", "html", "css", "sh", "sql", "csv", "log", "c", "h", "cpp", "rs", "go", "rb", "svg");

    static String mime(String name, String reported) {
        String type = reported == null ? "" : reported.toLowerCase(Locale.ROOT);
        if (type.equals("text/plain")) return type;
        int dot = name.lastIndexOf('.');
        String suffix = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
        if (type.equals("application/pdf") || suffix.equals("pdf")) return "application/pdf";
        if (type.equals("image/jpg")) return "image/jpeg";
        if (IMAGES.contains(type)) return type;
        if (type.startsWith("text/") || TEXT.contains(type) || type.endsWith("+json") || type.endsWith("+xml")
                || CODE.contains(suffix)) return "text/plain";
        if (type.isEmpty() || type.equals("application/octet-stream") || type.equals("image/*")) {
            return switch (suffix) {
                case "jpg", "jpeg" -> "image/jpeg";
                case "png", "gif", "webp", "heic", "heif", "bmp" -> "image/" + suffix;
                default -> "application/octet-stream";
            };
        }
        return type.matches("[a-z0-9!#$&^_.+-]+/[a-z0-9!#$&^_.+-]+") ? type : "application/octet-stream";
    }

    static Action action(String mime, String engine) {
        if (mime.equals("text/plain") || (IMAGES.contains(mime) && !engine.equals("gemini"))) return Action.SEND;
        if (mime.equals("application/pdf")) return Action.PDF_TEXT;
        if (mime.startsWith("image/")) return Action.IMAGE_TEXT;
        return Action.UNSUPPORTED;
    }

    private AttachmentPolicy() {}
}
