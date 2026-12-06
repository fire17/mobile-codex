package dev.mobilecodex;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.junit.Test;

/** Markdown parser (pure Java): what the assistant bubble shows, without Android. */
public class MarkdownTest {

    private static Markdown.Rich one(String md) {
        List<Markdown.Seg> s = Markdown.parse(md);
        assertEquals(s.toString(), 1, s.size());
        assertEquals(Markdown.SegKind.TEXT, s.get(0).kind);
        return s.get(0).rich;
    }

    private static Markdown.Span only(Markdown.Rich r, Markdown.Kind k) {
        List<Markdown.Span> l = r.of(k);
        assertEquals(r.spans.toString(), 1, l.size());
        return l.get(0);
    }

    /** Tami's screenshot: two links on one line, the second a sandbox: link (not openable -> plain text). */
    @Test public void screenshotLinksLine() {
        Markdown.Rich r = one("[Play Snake](https://example.github.io/snake/) · [Download the standalone HTML](sandbox:/mnt/data/snake.html)");
        assertEquals("Play Snake · Download the standalone HTML", r.toString());
        Markdown.Span l = only(r, Markdown.Kind.LINK);
        assertEquals("Play Snake", r.sub(l));
        assertEquals("https://example.github.io/snake/", l.url);
    }

    /** Tami's Hebrew bubble showed "home/codex1/work//)[snake.html]": raw link syntax reordered by bidi. Parsed, no syntax is left. */
    @Test public void hebrewParagraphWithLocalLink() {
        Markdown.Rich r = one("הנה המשחק: [snake.html](/home/codex1/work/snake.html) תהנה!");
        assertEquals("הנה המשחק: snake.html תהנה!", r.toString());
        Markdown.Span l = only(r, Markdown.Kind.LINK);
        assertEquals("snake.html", r.sub(l));
        assertEquals("/home/codex1/work/snake.html", l.url);
        assertFalse(r.toString().contains("]("));
        assertFalse(r.toString().contains(")["));
    }

    @Test public void mixedRtlLtrParagraphsStaySeparate() {
        Markdown.Rich r = one("שלום **עולם**\n\nHello *world*");
        assertEquals("שלום עולם\n\nHello world", r.toString());
        assertEquals("עולם", r.sub(only(r, Markdown.Kind.BOLD)));
        assertEquals("world", r.sub(only(r, Markdown.Kind.ITALIC)));
    }

    @Test public void emphasisStrikeCode() {
        Markdown.Rich r = one("a **b** *c* _d_ ~~e~~ `f *g*` ***h***");
        assertEquals("a b c d e f *g* h", r.toString());
        assertEquals(2, r.of(Markdown.Kind.BOLD).size());
        assertEquals(3, r.of(Markdown.Kind.ITALIC).size());
        assertEquals("e", r.sub(only(r, Markdown.Kind.STRIKE)));
        assertEquals("f *g*", r.sub(only(r, Markdown.Kind.CODE)));
    }

    @Test public void snakeCaseAndLoneStarsStayLiteral() {
        Markdown.Rich r = one("use snake_case_name and 2 * 3 * 4, file_a.py");
        assertEquals("use snake_case_name and 2 * 3 * 4, file_a.py", r.toString());
        assertTrue(r.spans.toString(), r.spans.isEmpty());
    }

    @Test public void escapes() {
        assertEquals("*not italic* [x]", one("\\*not italic\\* \\[x\\]").toString());
    }

    @Test public void headings() {
        Markdown.Rich r = one("# Title\n## Sub ##\ntext");
        Markdown.Span h1 = r.of(Markdown.Kind.HEADING).get(0), h2 = r.of(Markdown.Kind.HEADING).get(1);
        assertEquals("Title", r.sub(h1));
        assertEquals(1, h1.level);
        assertEquals("Sub", r.sub(h2));
        assertEquals(2, h2.level);
        assertTrue(r.toString().endsWith("text"));
        assertFalse(r.toString().contains("#"));
    }

    @Test public void bareUrlsAndAutolinks() {
        Markdown.Rich r = one("See https://example.com/a_(b). Or <https://x.org/y>, done.");
        List<Markdown.Span> l = r.of(Markdown.Kind.LINK);
        assertEquals(2, l.size());
        assertEquals("https://example.com/a_(b)", l.get(0).url);
        assertEquals("https://x.org/y", l.get(1).url);
        assertEquals("See https://example.com/a_(b). Or https://x.org/y, done.", r.toString());
    }

    @Test public void urlInsideParensAndUnderscores() {
        Markdown.Rich r = one("(see https://example.com/x_y_z)");
        assertEquals("https://example.com/x_y_z", only(r, Markdown.Kind.LINK).url);
        assertEquals("(see https://example.com/x_y_z)", r.toString());
    }

    @Test public void unsafeSchemesArePlain() {
        assertNull(Markdown.linkTarget("sandbox:/mnt/data/a.html"));
        assertNull(Markdown.linkTarget("javascript:alert(1)"));
        assertNull(Markdown.linkTarget("data:text/html,x"));
        assertEquals("/home/codex1/work/a.html", Markdown.linkTarget("/home/codex1/work/a.html"));
        assertEquals("snake.html", Markdown.linkTarget("<snake.html>"));
    }

    @Test public void fencedCodeBlockIsItsOwnSegment() {
        List<Markdown.Seg> s = Markdown.parse("Run:\n\n```bash\nls -la\n  echo \"**hi**\"\n```\nDone.");
        assertEquals(3, s.size());
        assertEquals("Run:", s.get(0).rich.toString());
        assertEquals(Markdown.SegKind.CODE, s.get(1).kind);
        assertEquals("bash", s.get(1).lang);
        assertEquals("ls -la\n  echo \"**hi**\"", s.get(1).code);
        assertEquals("Done.", s.get(2).rich.toString());
    }

    /** Streaming: the closing fence hasn't arrived yet. */
    @Test public void unclosedFenceRunsToEnd() {
        List<Markdown.Seg> s = Markdown.parse("x\n```py\nprint(1)\nprint(2");
        assertEquals(2, s.size());
        assertEquals("print(1)\nprint(2", s.get(1).code);
    }

    @Test public void nestedLists() {
        Markdown.Rich r = one("Steps:\n1. one\n2. two\n   - a\n   - b\n     * deep\n3. three\n- [ ] todo\n- [x] done");
        String t = r.toString();
        assertTrue(t, t.contains("1. one\n2. two\n◦ a\n◦ b\n▪ deep\n3. three"));
        assertTrue(t, t.contains("☐ todo\n☑ done"));
        int maxDepth = 0;
        for (Markdown.Span sp : r.of(Markdown.Kind.INDENT)) maxDepth = Math.max(maxDepth, sp.level);
        assertEquals(3, maxDepth);
    }

    @Test public void bulletListWithInline() {
        Markdown.Rich r = one("- **bold** item\n- [link](https://a.b)\n+ plus");
        assertEquals("• bold item\n• link\n• plus", r.toString());
        assertEquals("https://a.b", only(r, Markdown.Kind.LINK).url);
    }

    @Test public void blockquote() {
        Markdown.Rich r = one("> quoted **text**\n> more\n\nafter");
        Markdown.Span q = only(r, Markdown.Kind.QUOTE);
        assertEquals("quoted text\nmore", r.sub(q));
        assertTrue(r.toString().endsWith("after"));
    }

    @Test public void nestedBlockquote() {
        Markdown.Rich r = one("> a\n> > b");
        assertEquals(2, r.of(Markdown.Kind.QUOTE).size());
    }

    @Test public void horizontalRule() {
        List<Markdown.Seg> s = Markdown.parse("above\n\n---\n\nbelow");
        assertEquals(3, s.size());
        assertEquals(Markdown.SegKind.RULE, s.get(1).kind);
    }

    @Test public void tableAsMonospaceGrid() {
        List<Markdown.Seg> s = Markdown.parse("| Name | Size |\n|:-----|-----:|\n| a.txt | 12 |\n| **big.bin** | 1024 |");
        assertEquals(1, s.size());
        assertEquals(Markdown.SegKind.TABLE, s.get(0).kind);
        String g = s.get(0).rich.toString();
        assertEquals("Name    │ Size\n────────┼─────\na.txt   │   12\nbig.bin │ 1024", g);
        assertEquals(2, s.get(0).rich.of(Markdown.Kind.BOLD).size());   // header row + **big.bin**
    }

    @Test public void hebrewTableWidths() {
        List<Markdown.Seg> s = Markdown.parse("| שם | גודל |\n|---|---|\n| קובץ | 5 |");
        String[] rows = s.get(0).rich.toString().split("\n");
        assertEquals(Markdown.width(rows[0].substring(0, rows[0].indexOf('│'))), Markdown.width(rows[2].substring(0, rows[2].indexOf('│'))));
    }

    @Test public void pipesWithoutDelimiterAreText() {
        assertEquals("a | b", one("a | b").toString());
    }

    @Test public void paragraphLineBreaksKept() {
        assertEquals("line one\nline two", one("line one\nline two").toString());
    }

    @Test public void emptyAndPlain() {
        assertTrue(Markdown.parse("").isEmpty());
        assertEquals("just text", one("just text").toString());
    }

    @Test public void plainForCopy() {
        assertEquals("Title\n\nhi\n\ncode", Markdown.plain("# Title\nhi\n```\ncode\n```"));
    }
}
