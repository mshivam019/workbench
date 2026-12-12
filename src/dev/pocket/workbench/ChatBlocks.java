package dev.pocket.workbench;

import org.commonmark.ext.gfm.tables.TableBlock;
import org.commonmark.node.AbstractVisitor;
import org.commonmark.node.CustomBlock;
import org.commonmark.node.Document;
import org.commonmark.node.Node;
import org.commonmark.node.Paragraph;
import org.commonmark.node.Text;
import java.util.ArrayList;
import java.util.List;

/** Keep GFM parsing (including escapes, code fences and inline markup) in CommonMark. */
final class ChatBlocks {
    private ChatBlocks() {}

    static List<Node> split(Node document) {
        // A nested grid can't be lifted out of its quote/list. Keep those rows in their parent.
        // Also avoid constructing a view per cell for very large tables.
        document.accept(new AbstractVisitor() {
            @Override public void visit(CustomBlock block) {
                if (!(block instanceof TableBlock)) { visitChildren(block); return; }
                if (block.getParent() == document && fitsGrid(block)) return;
                for (Node section = block.getFirstChild(); section != null; section = section.getNext()) {
                    for (Node row = section.getFirstChild(); row != null; row = row.getNext()) {
                        Paragraph line = new Paragraph();
                        for (Node cell = row.getFirstChild(); cell != null; cell = cell.getNext()) {
                            if (cell != row.getFirstChild()) line.appendChild(new Text("  |  "));
                            moveContents(cell, line);
                        }
                        block.insertBefore(line);
                    }
                }
                block.unlink();
            }
        });
        List<Node> parts = new ArrayList<>();
        Document prose = null;
        while (document.getFirstChild() != null) {
            Node block = document.getFirstChild();
            if (block instanceof TableBlock) {
                block.unlink();
                parts.add(block);
                prose = null;
            } else {
                if (prose == null) { prose = new Document(); parts.add(prose); }
                prose.appendChild(block);
            }
        }
        return parts;
    }

    private static boolean fitsGrid(Node block) {
        int cells = 0;
        for (Node section = block.getFirstChild(); section != null; section = section.getNext()) {
            for (Node row = section.getFirstChild(); row != null; row = row.getNext()) {
                for (Node cell = row.getFirstChild(); cell != null; cell = cell.getNext()) {
                    if (++cells > 512) return false;
                }
            }
        }
        return true;
    }

    static void moveContents(Node source, Node destination) {
        while (source.getFirstChild() != null) destination.appendChild(source.getFirstChild());
    }
}
