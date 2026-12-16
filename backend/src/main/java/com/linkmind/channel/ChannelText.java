package com.linkmind.channel;

import org.commonmark.ext.gfm.tables.TableBlock;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.node.*;
import org.commonmark.parser.Parser;

import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;

/** A transport capability. Render generated prose only, never a verbatim send or an input receipt. */
public enum ChannelText {
    MARKDOWN, PLAIN_TEXT, COMPACT_PLAIN_TEXT;

    private static final Parser PARSER = Parser.builder().extensions(List.of(TablesExtension.create())).build();

    public String instructions() {
        return this != MARKDOWN ? """
                This chat displays plain text on a phone. Use line breaks or numbering only when they help
                scanning. Avoid tables, Markdown styling, headings and code fences. Write URLs directly.
                Preserve literal material and exact sends.
                """ : "";
    }

    public String render(String text, int limit) {
        if (this == MARKDOWN || text == null || text.isBlank() || text.length() > limit) return text;
        String result;
        try {
            result = content(PARSER.parse(text), 0);
        } catch (IllegalArgumentException invalid) {
            return text;
        }
        // Never drop a reply or cut information to make a layout fit.
        return result.isBlank() || result.length() > limit ? text : result;
    }

    private String paragraphBreak() {
        return this == COMPACT_PLAIN_TEXT ? "\n" : "\n\n";
    }

    private String content(Node node, int depth) {
        if (depth > 64) throw new IllegalArgumentException("Excessive Markdown nesting");
        return switch (node) {
            case Text t -> t.getLiteral();
            case Code c -> c.getLiteral();
            case FencedCodeBlock c -> c.getLiteral().stripTrailing();
            case IndentedCodeBlock c -> c.getLiteral().stripTrailing();
            case HtmlInline h -> h.getLiteral();
            case HtmlBlock h -> h.getLiteral();
            case SoftLineBreak b -> "\n";
            case HardLineBreak b -> "\n";
            case ThematicBreak b -> "——";
            case Link l -> link(children(l,depth,""),l.getDestination());
            case Image i -> link(children(i,depth,""),i.getDestination());
            case ListBlock list -> items(list,depth);
            case TableBlock table -> rows(table,depth);
            case BlockQuote quote -> "│ " + children(quote,depth,paragraphBreak()).replace("\n","\n│ ");
            case Document d -> children(d,depth,paragraphBreak());
            default -> children(node,depth,"");
        };
    }

    private static String link(String label, String url) {
        if (label.isBlank() || label.equals(url)) return url;
        return url.isBlank() ? label : label + "\n" + url;
    }

    private String children(Node node, int depth, String separator) {
        var result = new StringJoiner(separator);
        for (var item=node.getFirstChild(); item!=null; item=item.getNext()) {
            result.add(content(item,depth+1));
        }
        return result.toString();
    }

    private String items(ListBlock list, int depth) {
        var result = new StringJoiner(list.isTight() ? "\n" : paragraphBreak());
        int number = list instanceof OrderedList ordered ? ordered.getMarkerStartNumber() : 0;
        for (var item=list.getFirstChild(); item!=null; item=item.getNext()) {
            String marker = list instanceof OrderedList ? (number++)+". " : "• ";
            result.add(marker + children(item,depth,"\n").replace("\n","\n"+" ".repeat(marker.length())));
        }
        return result.toString();
    }

    /** Stack a table by row so each value keeps its column label on a narrow screen. */
    private String rows(TableBlock table, int depth) {
        var headers = new ArrayList<String>();
        var rows = new StringJoiner(paragraphBreak());
        for (var part=table.getFirstChild(); part!=null; part=part.getNext()) {
            for (var row=part.getFirstChild(); row!=null; row=row.getNext()) {
                var cells = new ArrayList<String>();
                for (var cell=row.getFirstChild(); cell!=null; cell=cell.getNext()) {
                    cells.add(content(cell,depth+1));
                }
                if (part == table.getFirstChild()) headers.addAll(cells);
                else {
                    var lines = new StringJoiner("\n");
                    for (int i=0; i<cells.size(); i++) {
                        String label = i<headers.size() ? headers.get(i) : "";
                        lines.add(label.isBlank() ? cells.get(i) : label+"  "+cells.get(i));
                    }
                    rows.add(lines.toString());
                }
            }
        }
        return rows.length()==0 ? String.join("\n",headers) : rows.toString();
    }
}
