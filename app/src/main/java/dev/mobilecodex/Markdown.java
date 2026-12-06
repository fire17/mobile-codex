package dev.mobilecodex;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Markdown -> a plain model (pure Java, no Android, JVM-tested): a list of segments, each either styled text
 * (text + span ranges), a fenced code block, a table (monospace grid) or a horizontal rule. MdView turns the model
 * into Android views/spans. Tolerates half-written input (streaming): an unclosed fence runs to the end.
 *
 * Covered: ATX headings, **bold** __bold__, *italic* _italic_, ~~strike~~, `code`, fenced code (``` and ~~~),
 * [text](url), ![alt](url), &lt;autolinks&gt;, bare http(s) URLs, ordered/unordered/nested/task lists, blockquotes
 * (nested), horizontal rules, pipe tables, backslash escapes. sandbox: / javascript: / data: links stay plain text.
 */
final class Markdown {
    private Markdown() {}

    enum Kind { BOLD, ITALIC, STRIKE, CODE, LINK, HEADING, QUOTE, INDENT, GAP, CODEBLOCK }

    static final class Span {
        final int start, end;
        final Kind kind;
        final String url;   // LINK
        final int level;    // HEADING 1..6, QUOTE depth, INDENT depth (list nesting, 1-based)

        Span(int start, int end, Kind kind, String url, int level) {
            this.start = start; this.end = end; this.kind = kind; this.url = url; this.level = level;
        }

        @Override public String toString() { return kind + (level > 0 ? "" + level : "") + "[" + start + "," + end + ")" + (url != null ? "->" + url : ""); }
    }

    /** Text with style ranges. */
    static final class Rich {
        final StringBuilder text = new StringBuilder();
        final List<Span> spans = new ArrayList<>();

        int length() { return text.length(); }

        void span(int start, int end, Kind k, String url, int level) {
            if (end > start) spans.add(new Span(start, end, k, url, level));
        }

        void append(Rich r) {
            int off = text.length();
            text.append(r.text);
            for (Span s : r.spans) spans.add(new Span(s.start + off, s.end + off, s.kind, s.url, s.level));
        }

        List<Span> of(Kind k) {
            List<Span> out = new ArrayList<>();
            for (Span s : spans) if (s.kind == k) out.add(s);
            return out;
        }

        String sub(Span s) { return text.substring(s.start, s.end); }

        @Override public String toString() { return text.toString(); }
    }

    enum SegKind { TEXT, CODE, TABLE, RULE }

    static final class Seg {
        final SegKind kind;
        final Rich rich;      // TEXT, TABLE (monospace grid)
        final String code;    // CODE
        final String lang;    // CODE (may be "")

        Seg(SegKind kind, Rich rich, String code, String lang) { this.kind = kind; this.rich = rich; this.code = code; this.lang = lang; }

        @Override public String toString() { return kind + ":" + (code != null ? code : rich != null ? rich.toString() : ""); }
    }

    // ------------------------------------------------------------ blocks

    private static final Pattern FENCE = Pattern.compile("^ {0,3}(`{3,}|~{3,})\\s*([^`]*)$");
    private static final Pattern HEADING = Pattern.compile("^ {0,3}(#{1,6})(?:[ \\t]+(.*?))?(?:[ \\t]+#+)?[ \\t]*$");
    private static final Pattern RULE = Pattern.compile("^ {0,3}(?:(?:-[ \\t]*){3,}|(?:\\*[ \\t]*){3,}|(?:_[ \\t]*){3,})$");
    private static final Pattern QUOTE = Pattern.compile("^ {0,3}> ?(.*)$");
    private static final Pattern ITEM = Pattern.compile("^([ \\t]*)([-*+]|\\d{1,9}[.)])(?:[ \\t]+(.*))?$");
    private static final Pattern TABLE_DELIM = Pattern.compile("^ {0,3}\\|?[ \\t]*:?-+:?[ \\t]*(\\|[ \\t]*:?-+:?[ \\t]*)*\\|?[ \\t]*$");

    /** The whole document as segments. Adjacent text blocks share one TEXT segment (one TextView). */
    static List<Seg> parse(String md) {
        List<Seg> out = new ArrayList<>();
        Rich cur = new Rich();
        String[] lines = (md == null ? "" : md.replace("\r\n", "\n").replace('\r', '\n')).split("\n", -1);
        cur = blocks(lines, 0, lines.length, out, cur, 0);
        if (cur.length() > 0) out.add(new Seg(SegKind.TEXT, cur, null, null));
        return out;
    }

    /** Separator before a new block inside a text run: a newline plus a half-height blank line. */
    private static void gap(Rich r) {
        if (r.length() == 0) return;
        r.text.append('\n');
        int s = r.length();
        r.text.append('\n');
        r.span(s, s + 1, Kind.GAP, null, 0);
    }

    private static Rich flush(List<Seg> out, Rich cur) {
        if (cur.length() > 0) { out.add(new Seg(SegKind.TEXT, cur, null, null)); return new Rich(); }
        return cur;
    }

    /**
     * Parse lines[from,to) into out/cur. inQuote > 0: code/tables/rules become text (no nested views inside a quote).
     * Returns the text run that is still open.
     */
    private static Rich blocks(String[] lines, int from, int to, List<Seg> out, Rich cur, int inQuote) {
        int i = from;
        while (i < to) {
            String line = lines[i];
            if (line.trim().isEmpty()) { i++; continue; }

            Matcher m = FENCE.matcher(line);
            if (m.matches()) {
                String fence = m.group(1);
                String lang = m.group(2).trim();
                int indent = line.indexOf(fence.charAt(0));
                StringBuilder code = new StringBuilder();
                int j = i + 1;
                for (; j < to; j++) {
                    String l = lines[j];
                    String t = l.trim();
                    if (t.length() >= fence.length() && t.chars().allMatch(ch -> ch == fence.charAt(0)) && l.indexOf(fence.charAt(0)) <= 3) break;
                    if (code.length() > 0 || j > i + 1) code.append('\n');
                    code.append(stripIndent(l, indent));
                }
                if (inQuote > 0) {
                    gap(cur);
                    int s = cur.length();
                    cur.text.append(code);
                    cur.span(s, cur.length(), Kind.CODEBLOCK, null, 0);
                } else {
                    cur = flush(out, cur);
                    out.add(new Seg(SegKind.CODE, null, code.toString(), lang));
                }
                i = Math.min(to, j + 1);
                continue;
            }

            m = HEADING.matcher(line);
            if (m.matches()) {
                gap(cur);
                int s = cur.length();
                inline(m.group(2) == null ? "" : m.group(2), cur);
                cur.span(s, cur.length(), Kind.HEADING, null, m.group(1).length());
                i++;
                continue;
            }

            if (RULE.matcher(line).matches()) {
                if (inQuote > 0) { gap(cur); cur.text.append("──────────"); }
                else { cur = flush(out, cur); out.add(new Seg(SegKind.RULE, null, null, null)); }
                i++;
                continue;
            }

            if (line.indexOf('|') >= 0 && i + 1 < to && TABLE_DELIM.matcher(lines[i + 1]).matches() && lines[i + 1].indexOf('-') >= 0) {
                List<String[]> rows = new ArrayList<>();
                rows.add(cells(line));
                int j = i + 2;
                while (j < to && !lines[j].trim().isEmpty() && lines[j].indexOf('|') >= 0) rows.add(cells(lines[j++]));
                Rich grid = table(rows, aligns(lines[i + 1]));
                if (inQuote > 0) {
                    gap(cur);
                    int s = cur.length();
                    cur.append(grid);
                    cur.span(s, cur.length(), Kind.CODEBLOCK, null, 0);
                } else {
                    cur = flush(out, cur);
                    out.add(new Seg(SegKind.TABLE, grid, null, null));
                }
                i = j;
                continue;
            }

            m = QUOTE.matcher(line);
            if (m.matches()) {
                List<String> inner = new ArrayList<>();
                int j = i;
                while (j < to) {
                    Matcher q = QUOTE.matcher(lines[j]);
                    if (q.matches()) inner.add(q.group(1));
                    else if (!lines[j].trim().isEmpty() && !inner.isEmpty() && !inner.get(inner.size() - 1).trim().isEmpty()
                            && !startsBlock(lines[j])) inner.add(lines[j]);   // lazy continuation
                    else break;
                    j++;
                }
                gap(cur);
                int s = cur.length();
                Rich q = new Rich();
                List<Seg> ignored = new ArrayList<>();
                String[] arr = inner.toArray(new String[0]);
                q = blocks(arr, 0, arr.length, ignored, q, inQuote + 1);
                cur.append(q);
                cur.span(s, cur.length(), Kind.QUOTE, null, inQuote + 1);
                i = j;
                continue;
            }

            m = ITEM.matcher(line);
            if (m.matches()) {
                i = list(lines, i, to, cur);
                continue;
            }

            // paragraph: until a blank line or the start of another block (line breaks kept: chat text relies on them)
            gap(cur);
            int j = i;
            StringBuilder para = new StringBuilder();
            while (j < to && !lines[j].trim().isEmpty() && (j == i || !startsBlock(lines[j]))) {
                if (j > i) para.append('\n');
                para.append(stripTrailingBreak(lines[j].trim()));
                j++;
            }
            inline(para.toString(), cur);
            i = j;
        }
        return cur;
    }

    private static boolean startsBlock(String line) {
        return FENCE.matcher(line).matches() || HEADING.matcher(line).matches() || RULE.matcher(line).matches()
                || QUOTE.matcher(line).matches() || ITEM.matcher(line).matches();
    }

    private static String stripTrailingBreak(String s) { return s.endsWith("\\") ? s.substring(0, s.length() - 1) : s; }

    private static String stripIndent(String l, int n) {
        int k = 0;
        while (k < n && k < l.length() && l.charAt(k) == ' ') k++;
        return l.substring(k);
    }

    private static int indentOf(String ws) {
        int n = 0;
        for (char ch : ws.toCharArray()) n += ch == '\t' ? 4 : 1;
        return n;
    }

    /** A run of list items (any nesting) starting at lines[i]; returns the first line after it. */
    private static int list(String[] lines, int i, int to, Rich cur) {
        List<Integer> stack = new ArrayList<>();   // indents of open nesting levels
        boolean first = true;
        while (i < to) {
            String line = lines[i];
            Matcher m = ITEM.matcher(line);
            if (!m.matches() || RULE.matcher(line).matches()) {
                if (line.trim().isEmpty()) {
                    // a blank line inside a list: continue only if the next non-blank line is an item or indented
                    int k = i + 1;
                    while (k < to && lines[k].trim().isEmpty()) k++;
                    if (k < to && (ITEM.matcher(lines[k]).matches() && !RULE.matcher(lines[k]).matches() || indentOf(lead(lines[k])) >= 2)) { i = k; continue; }
                    return k;
                }
                if (indentOf(lead(line)) >= 2 || !startsBlock(line) && !first) {
                    // continuation of the previous item
                    if (startsBlock(line.trim()) && !ITEM.matcher(line.trim()).matches()) return i;
                    cur.text.append('\n');
                    int s = cur.length();
                    inline(line.trim(), cur);
                    cur.span(s, cur.length(), Kind.INDENT, null, Math.max(1, stack.size()));
                    i++;
                    continue;
                }
                return i;
            }
            int ind = indentOf(m.group(1));
            while (!stack.isEmpty() && ind < stack.get(stack.size() - 1)) stack.remove(stack.size() - 1);
            if (stack.isEmpty() || ind > stack.get(stack.size() - 1)) stack.add(ind);
            else stack.set(stack.size() - 1, ind);
            int depth = stack.size();
            if (first) gap(cur); else cur.text.append('\n');
            first = false;
            int s = cur.length();
            String marker = m.group(2);
            String body = m.group(3) == null ? "" : m.group(3);
            String bullet;
            if (Character.isDigit(marker.charAt(0))) bullet = marker.substring(0, marker.length() - 1) + ". ";
            else bullet = depth == 1 ? "• " : depth == 2 ? "◦ " : "▪ ";
            if (body.startsWith("[ ] ")) { bullet = "☐ "; body = body.substring(4); }
            else if (body.startsWith("[x] ") || body.startsWith("[X] ")) { bullet = "☑ "; body = body.substring(4); }
            cur.text.append(bullet);
            inline(body, cur);
            cur.span(s, cur.length(), Kind.INDENT, null, depth);
            i++;
        }
        return i;
    }

    private static String lead(String l) {
        int k = 0;
        while (k < l.length() && (l.charAt(k) == ' ' || l.charAt(k) == '\t')) k++;
        return l.substring(0, k);
    }

    // ------------------------------------------------------------ tables

    static String[] cells(String line) {
        String t = line.trim();
        if (t.startsWith("|")) t = t.substring(1);
        if (t.endsWith("|") && !t.endsWith("\\|")) t = t.substring(0, t.length() - 1);
        List<String> out = new ArrayList<>();
        StringBuilder c = new StringBuilder();
        boolean code = false;
        for (int k = 0; k < t.length(); k++) {
            char ch = t.charAt(k);
            if (ch == '\\' && k + 1 < t.length() && t.charAt(k + 1) == '|') { c.append('|'); k++; continue; }
            if (ch == '`') code = !code;
            if (ch == '|' && !code) { out.add(c.toString().trim()); c.setLength(0); continue; }
            c.append(ch);
        }
        out.add(c.toString().trim());
        return out.toArray(new String[0]);
    }

    /** 'l' / 'c' / 'r' per column from the delimiter row. */
    private static char[] aligns(String delim) {
        String[] d = cells(delim);
        char[] a = new char[d.length];
        for (int k = 0; k < d.length; k++) {
            boolean l = d[k].startsWith(":"), r = d[k].endsWith(":");
            a[k] = l && r ? 'c' : r ? 'r' : 'l';
        }
        return a;
    }

    /** Monospace grid: "a   │ b\n────┼───\n..." with inline styles kept per cell; the header row is bold. */
    static Rich table(List<String[]> rows, char[] align) {
        int cols = 0;
        for (String[] r : rows) cols = Math.max(cols, r.length);
        Rich[][] cell = new Rich[rows.size()][cols];
        int[] w = new int[cols];
        for (int r = 0; r < rows.size(); r++)
            for (int k = 0; k < cols; k++) {
                Rich x = new Rich();
                if (k < rows.get(r).length) inline(rows.get(r)[k], x);
                cell[r][k] = x;
                w[k] = Math.max(w[k], width(x.text));
            }
        Rich g = new Rich();
        for (int r = 0; r < rows.size(); r++) {
            if (r > 0) g.text.append('\n');
            int rowStart = g.length();
            for (int k = 0; k < cols; k++) {
                if (k > 0) g.text.append(" │ ");
                Rich x = cell[r][k];
                int pad = w[k] - width(x.text);
                char a = k < align.length ? align[k] : 'l';
                int left = a == 'r' ? pad : a == 'c' ? pad / 2 : 0;
                repeat(g.text, ' ', left);
                g.append(x);
                if (k < cols - 1) repeat(g.text, ' ', pad - left);
            }
            if (r == 0) {
                g.span(rowStart, g.length(), Kind.BOLD, null, 0);
                g.text.append('\n');
                for (int k = 0; k < cols; k++) {
                    if (k > 0) g.text.append("─┼─");
                    repeat(g.text, '─', w[k]);
                }
            }
        }
        return g;
    }

    /** Display width in a monospace font: code points, wide (CJK/emoji) count 2, combining marks 0. */
    static int width(CharSequence s) {
        int n = 0;
        for (int k = 0; k < s.length(); ) {
            int cp = Character.codePointAt(s, k);
            k += Character.charCount(cp);
            int t = Character.getType(cp);
            if (t == Character.NON_SPACING_MARK || t == Character.ENCLOSING_MARK || t == Character.FORMAT) continue;
            n += (cp >= 0x1100 && (cp <= 0x115F || (cp >= 0x2E80 && cp <= 0xA4CF) || (cp >= 0xAC00 && cp <= 0xD7A3)
                    || (cp >= 0xF900 && cp <= 0xFAFF) || (cp >= 0xFF00 && cp <= 0xFF60) || (cp >= 0x1F300 && cp <= 0x1FAFF))) ? 2 : 1;
        }
        return n;
    }

    private static void repeat(StringBuilder sb, char c, int n) { for (int k = 0; k < n; k++) sb.append(c); }

    // ------------------------------------------------------------ inline

    private static final Pattern BARE_URL = Pattern.compile("https?://[^\\s<>\"`]+");

    /** Where a tapped link goes; null = not openable on the phone, render as plain text (sandbox:, javascript:, data:). */
    static String linkTarget(String url) {
        if (url == null) return null;
        String u = url.trim();
        if (u.startsWith("<") && u.endsWith(">")) u = u.substring(1, u.length() - 1).trim();
        if (u.isEmpty()) return null;
        String low = u.toLowerCase(java.util.Locale.US);
        if (low.startsWith("sandbox:") || low.startsWith("javascript:") || low.startsWith("data:") || low.startsWith("vbscript:")) return null;
        return u;
    }

    /** Inline markdown of s appended to out. */
    static void inline(String s, Rich out) {
        int i = 0, n = s.length();
        StringBuilder text = out.text;
        while (i < n) {
            char c = s.charAt(i);

            if (c == '\\' && i + 1 < n && isPunct(s.charAt(i + 1))) { text.append(s.charAt(i + 1)); i += 2; continue; }

            if (c == '`') {
                int run = runOf(s, i, '`');
                int close = findRun(s, i + run, '`', run);
                if (close >= 0) {
                    String code = s.substring(i + run, close);
                    if (code.length() >= 2 && code.startsWith(" ") && code.endsWith(" ") && !code.trim().isEmpty()) code = code.substring(1, code.length() - 1);
                    int st = text.length();
                    text.append(code);
                    out.span(st, text.length(), Kind.CODE, null, 0);
                    i = close + run;
                    continue;
                }
                for (int k = 0; k < run; k++) text.append('`');
                i += run;
                continue;
            }

            if (c == '!' && i + 1 < n && s.charAt(i + 1) == '[') {
                int[] l = link(s, i + 1);
                if (l != null) { emitLink(s, i + 1, l, out, true); i = l[3]; continue; }
            }
            if (c == '[') {
                int[] l = link(s, i);
                if (l != null) { emitLink(s, i, l, out, false); i = l[3]; continue; }
            }

            if (c == '<') {
                int gt = s.indexOf('>', i + 1);
                if (gt > 0) {
                    String in = s.substring(i + 1, gt);
                    if (in.matches("(?i)(https?|mailto|file):[^\\s<>]+")) {
                        int st = text.length();
                        text.append(in);
                        out.span(st, text.length(), Kind.LINK, in, 0);
                        i = gt + 1;
                        continue;
                    }
                }
            }

            if ((c == 'h' || c == 'H') && (i == 0 || !Character.isLetterOrDigit(s.charAt(i - 1)))) {
                Matcher m = BARE_URL.matcher(s);
                m.region(i, n);
                if (m.lookingAt()) {
                    String url = trimUrl(m.group());
                    int st = text.length();
                    text.append(url);
                    out.span(st, text.length(), Kind.LINK, url, 0);
                    i += url.length();
                    continue;
                }
            }

            if (c == '*' || c == '_' || c == '~') {
                int run = runOf(s, i, c);
                if (c == '~' && run < 2) { text.append(c); i++; continue; }
                boolean prevWord = i > 0 && Character.isLetterOrDigit(s.charAt(i - 1));
                boolean nextSpace = i + run >= n || Character.isWhitespace(s.charAt(i + run));
                if (!nextSpace && !(c == '_' && prevWord)) {
                    int want = c == '~' ? 2 : Math.min(run, 3);
                    if (want == 3) {
                        int close = closer(s, i + 3, c, 3);
                        if (close >= 0) {
                            int st = text.length();
                            inline(s.substring(i + 3, close), out);
                            out.span(st, text.length(), Kind.BOLD, null, 0);
                            out.span(st, text.length(), Kind.ITALIC, null, 0);
                            i = close + 3;
                            continue;
                        }
                        want = 2;
                    }
                    if (want == 2) {
                        int close = closer(s, i + 2, c, 2);
                        if (close >= 0) {
                            int st = text.length();
                            inline(s.substring(i + 2, close), out);
                            out.span(st, text.length(), c == '~' ? Kind.STRIKE : Kind.BOLD, null, 0);
                            i = close + 2;
                            continue;
                        }
                        if (c == '~') { text.append("~~"); i += 2; continue; }
                        want = 1;
                    }
                    if (want == 1) {
                        int close = closer(s, i + 1, c, 1);
                        if (close >= 0) {
                            int st = text.length();
                            inline(s.substring(i + 1, close), out);
                            out.span(st, text.length(), Kind.ITALIC, null, 0);
                            i = close + 1;
                            continue;
                        }
                    }
                }
                for (int k = 0; k < run; k++) text.append(c);
                i += run;
                continue;
            }

            text.append(c);
            i++;
        }
    }

    private static boolean isPunct(char c) { return "\\`*_{}[]()#+-.!|~<>\"'".indexOf(c) >= 0; }

    private static int runOf(String s, int i, char c) {
        int k = i;
        while (k < s.length() && s.charAt(k) == c) k++;
        return k - i;
    }

    /** Index of a run of exactly `len` c's at or after from (backtick code spans). */
    private static int findRun(String s, int from, char c, int len) {
        int k = from;
        while (k < s.length()) {
            if (s.charAt(k) == c) {
                int r = runOf(s, k, c);
                if (r == len) return k;
                k += r;
            } else k++;
        }
        return -1;
    }

    /**
     * Closing delimiter of `len` c's for an opener ending at from: not preceded by whitespace, not inside a code span;
     * '_' closers must not be followed by a letter/digit (snake_case stays literal). Prefers the end of a longer run
     * ("***x***" closes ** at the last two). -1 if none.
     */
    private static int closer(String s, int from, char c, int len) {
        int k = from, n = s.length();
        while (k < n) {
            char ch = s.charAt(k);
            if (ch == '\\') { k += 2; continue; }
            if (ch == '`') {
                int r = runOf(s, k, '`');
                int e = findRun(s, k + r, '`', r);
                k = e >= 0 ? e + r : k + r;
                continue;
            }
            if (ch == c) {
                int r = runOf(s, k, c);
                boolean prevOk = k > from && !Character.isWhitespace(s.charAt(k - 1));
                boolean nextOk = c != '_' || k + r >= n || !Character.isLetterOrDigit(s.charAt(k + r));
                if (prevOk && nextOk && r >= len && (len != 1 || r == 1 || r >= 3)) return k + r - len;
                k += r;
                continue;
            }
            k++;
        }
        return -1;
    }

    /** [text](url) at s[i]=='[': {textStart, textEnd, urlEnd(exclusive, the ')'), next index} or null. */
    private static int[] link(String s, int i) {
        int depth = 0, k = i, n = s.length();
        for (; k < n; k++) {
            char ch = s.charAt(k);
            if (ch == '\\') { k++; continue; }
            if (ch == '`') { int r = runOf(s, k, '`'); int e = findRun(s, k + r, '`', r); if (e >= 0) { k = e + r - 1; continue; } }
            if (ch == '[') depth++;
            else if (ch == ']' && --depth == 0) break;
        }
        if (k >= n || k + 1 >= n || s.charAt(k + 1) != '(') return null;
        int close = k + 2, par = 1;
        for (; close < n; close++) {
            char ch = s.charAt(close);
            if (ch == '\\') { close++; continue; }
            if (ch == '(') par++;
            else if (ch == ')' && --par == 0) break;
            else if (ch == '\n') return null;
        }
        if (close >= n) return null;
        return new int[]{i + 1, k, close, close + 1};
    }

    private static void emitLink(String s, int i, int[] l, Rich out, boolean image) {
        String label = s.substring(l[0], l[1]);
        String dest = s.substring(l[1] + 2, l[2]).trim();
        // drop an optional "title"
        Matcher t = Pattern.compile("^(\\S+)\\s+(\"[^\"]*\"|'[^']*'|\\([^)]*\\))$").matcher(dest);
        if (t.matches()) dest = t.group(1);
        String target = linkTarget(dest);
        int st = out.length();
        if (image) out.text.append("🖼 ");
        if (label.isEmpty()) out.text.append(target != null ? target : dest);
        else inline(label, out);
        if (target != null) out.span(st, out.length(), Kind.LINK, target, 0);
    }

    /** Trailing sentence punctuation is not part of a bare URL; a ')' only if the URL has no '('. */
    static String trimUrl(String u) {
        while (!u.isEmpty()) {
            char last = u.charAt(u.length() - 1);
            if (".,;:!?'\"*_~".indexOf(last) >= 0) { u = u.substring(0, u.length() - 1); continue; }
            if (last == ')' && count(u, '(') < count(u, ')')) { u = u.substring(0, u.length() - 1); continue; }
            if (last == ']' && count(u, '[') < count(u, ']')) { u = u.substring(0, u.length() - 1); continue; }
            break;
        }
        return u;
    }

    private static int count(String s, char c) {
        int n = 0;
        for (int k = 0; k < s.length(); k++) if (s.charAt(k) == c) n++;
        return n;
    }

    /** Plain text of a markdown string (no styles): what copy puts on the clipboard is still the raw markdown. */
    static String plain(String md) {
        StringBuilder sb = new StringBuilder();
        for (Seg g : parse(md)) {
            if (sb.length() > 0) sb.append("\n\n");
            sb.append(g.kind == SegKind.CODE ? g.code : g.kind == SegKind.RULE ? "───" : g.rich.text);
        }
        return sb.toString();
    }
}
