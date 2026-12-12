package dev.pocket.workbench;

import java.util.List;
import org.commonmark.ext.gfm.tables.TableBlock;
import org.commonmark.ext.gfm.tables.TableCell;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.node.Document;
import org.commonmark.node.FencedCodeBlock;
import org.commonmark.node.Heading;
import org.commonmark.node.Node;
import org.commonmark.node.StrongEmphasis;
import org.commonmark.parser.Parser;
import org.commonmark.renderer.text.TextContentRenderer;
import static dev.pocket.workbench.AttachmentPolicy.Action.*;

/** JVM smoke check using the same CommonMark extension as native chat. */
public final class ChatContentSmoke {
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void attachment(String name, String reported, String engine, AttachmentPolicy.Action expected) {
        String normalized = AttachmentPolicy.mime(name, reported);
        require(AttachmentPolicy.action(normalized, engine) == expected, name + " with " + engine);
        require(AttachmentPolicy.mime(name, normalized).equals(normalized), "Draft changed after reopening " + name);
    }

    public static void main(String[] args) {
        attachment("Resume.PDF", "application/octet-stream", "gemini", PDF_TEXT);
        attachment("resume", "application/pdf", "codex", PDF_TEXT);
        attachment("resume.pdf.txt", "text/plain", "gemini", SEND);
        attachment("Screenshot.JPG", null, "gemini", IMAGE_TEXT);
        attachment("Screenshot.JPG", null, "claude", SEND);
        attachment("photo", "IMAGE/JPEG", "gemini", IMAGE_TEXT);
        attachment("photo.heic", "image/heic", "codex", IMAGE_TEXT);
        attachment("graph.svg", "image/svg+xml", "gemini", SEND);
        attachment("snippet.kt", "application/octet-stream", "omp", SEND);
        attachment("archive.zip", "application/zip", "gemini", UNSUPPORTED);
        for (String type : List.of("png", "jpeg", "gif", "webp")) {
            attachment("photo", "image/" + type, "gemini", IMAGE_TEXT);
            attachment("photo", "image/" + type, "opencode", SEND);
        }
        System.out.println("PASS: PDF, extracted text, screenshot, native image, code and unsupported file routing");

        Parser parser = Parser.builder().extensions(List.of(TablesExtension.create())).build();
        TextContentRenderer text = TextContentRenderer.builder().build();
        String grid = "Company | Why | Level\n---|---|---:\nEma AI | **AI** \\| product | Engineer\nHasura | TypeScript-heavy database layer | Software Engineer";
        String reply = "Options:\n\n" + grid + "\n\n## For the AI path\n\nNext steps";
        for (int end = 1; end <= reply.length(); end++) {
            List<Node> partial = ChatBlocks.split(parser.parse(reply.substring(0, end)));
            if (end >= reply.indexOf("Hasura")) require(partial.get(1) instanceof TableBlock, "Lost streaming grid at " + end);
            if (end >= reply.indexOf("For the AI path") + 1)
                require(partial.size() == 3 && partial.get(2).getFirstChild() instanceof Heading, "Heading leaked into a table");
        }
        List<Node> parts = ChatBlocks.split(parser.parse(reply));
        Node body = parts.get(1).getLastChild();
        require(body.getFirstChild() != body.getLastChild(), "Rows merged");
        Node middle = body.getFirstChild().getFirstChild().getNext();
        Document cell = new Document();
        ChatBlocks.moveContents(middle, cell);
        require(cell.getFirstChild() instanceof StrongEmphasis && text.render(cell).contains("AI | product"), "Lost markup or split escaped pipe");
        require(((TableCell) body.getLastChild().getLastChild()).getAlignment() == TableCell.Alignment.RIGHT, "Lost alignment");
        require(text.render(parts.get(2)).contains("Next steps"), "Lost prose after table");
        require(ChatBlocks.split(parser.parse("```\n" + grid + "\n```" )).get(0).getFirstChild() instanceof FencedCodeBlock, "Parsed a code example as a table");
        require(ChatBlocks.split(parser.parse(grid + "\n\n" + grid)).size() == 2, "Merged adjacent tables");
        Node nested = ChatBlocks.split(parser.parse("> " + grid.replace("\n", "\n> "))).get(0);
        require(nested.getFirstChild().getFirstChild() instanceof org.commonmark.node.Paragraph && text.render(nested).contains("Hasura"), "Lost nested table");
        Node large = ChatBlocks.split(parser.parse("A|B\n---|---\n" + "item|value\n".repeat(260) + "last|record")).get(0);
        require(large instanceof Document && text.render(large).contains("record"), "Large table truncated");
        System.out.println("PASS: " + reply.length() + " stream prefixes, wrapped rows, heading boundary, inline styling, escaped pipes, fences, adjacent, nested and large tables");
    }
}
