package dev.pocket.workbench;

// Adapted from code by Safzan Pirani; see NOTICE.

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Unified diff rows and per-file sections. */
public final class DiffLines {

    private static final Pattern HUNK = Pattern.compile("^@@ -(\\d+)(?:,\\d+)? \\+(\\d+)(?:,\\d+)? @@");
    private static final Pattern GIT_HEADER = Pattern.compile("^diff --git a/(.*) b/(.*)$");

    public enum Kind { HUNK, ADD, REMOVE, CONTEXT }

    public static final class Row {
        public final Kind kind;
        /** Line number in the old file (removals, context), 0 when none. */
        public final int oldNo;
        /** Line number in the new file (additions, context), 0 when none. */
        public final int newNo;
        /** The line without its diff marker; the hunk header for a hunk row. */
        public final String text;

        Row(Kind kind, int oldNo, int newNo, String text) {
            this.kind = kind;
            this.oldNo = oldNo;
            this.newNo = newNo;
            this.text = text;
        }

        /** The number the gutter shows: the new file's, or the old one's for a removal. */
        public int gutter() { return kind == Kind.REMOVE ? oldNo : newNo; }
    }

    /** One file's part of a multi-file diff. */
    public static final class FileDiff {
        public final String path;
        public final String diff;
        FileDiff(String path, String diff) {
            this.path = path;
            this.diff = diff;
        }
    }

    private DiffLines() { }

    /** The rows of one file's diff; git's header lines are left out. */
    public static List<Row> parse(String diff) {
        List<Row> rows = new ArrayList<>();
        int oldNo = 0, newNo = 0;
        boolean inHunk = false;
        String[] all = diff.split("\n", -1);
        for (int n = 0; n < all.length; n++) {
            String line = all[n];
            Matcher h = HUNK.matcher(line);
            if (h.find()) {
                oldNo = Integer.parseInt(h.group(1));
                newNo = Integer.parseInt(h.group(2));
                inHunk = true;
                rows.add(new Row(Kind.HUNK, 0, 0, line));
                continue;
            }
            if (!inHunk) continue;
            if (line.startsWith("\\")) continue; // "\ No newline at end of file"
            if (line.startsWith("diff --git")) { inHunk = false; continue; }
            if (line.startsWith("+")) rows.add(new Row(Kind.ADD, 0, newNo++, line.substring(1)));
            else if (line.startsWith("-")) rows.add(new Row(Kind.REMOVE, oldNo++, 0, line.substring(1)));
            else if (line.startsWith(" ")) rows.add(new Row(Kind.CONTEXT, oldNo++, newNo++, line.substring(1)));
            else if (line.isEmpty() && n < all.length - 1) {
                // A blank context line some tools strip to nothing; the diff's own trailing newline is not one.
                rows.add(new Row(Kind.CONTEXT, oldNo++, newNo++, ""));
            }
        }
        return rows;
    }

    /** Splits `git show`'s diff into one part per file, keeping each file's header. */
    public static List<FileDiff> split(String diff) {
        List<FileDiff> out = new ArrayList<>();
        String path = null;
        StringBuilder cur = null;
        boolean header = false;
        String[] lines = diff.split("\n", -1);
        // The text's own trailing newline leaves an empty last element; it is not a line.
        int count = lines.length > 0 && lines[lines.length - 1].isEmpty() ? lines.length - 1 : lines.length;
        for (int i = 0; i < count; i++) {
            String line = lines[i];
            Matcher m = GIT_HEADER.matcher(line);
            if (m.find()) {
                if (path != null) out.add(new FileDiff(path, cur.toString()));
                path = m.group(2);
                cur = new StringBuilder();
                header = true;
            } else if (header && line.startsWith("+++ b/")) {
                path = line.substring(6);
            } else if (line.startsWith("@@")) {
                header = false;
            }
            if (cur != null) cur.append(line).append('\n');
        }
        if (path != null) out.add(new FileDiff(path, cur.toString()));
        return out;
    }

}
