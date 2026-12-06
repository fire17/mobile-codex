package dev.mobilecodex;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.style.BackgroundColorSpan;
import android.text.style.ClickableSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.LeadingMarginSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StrikethroughSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;

/**
 * An assistant bubble rendered from markdown (Markdown.parse -> views): text runs as styled TextViews, fenced code
 * and tables as monospace blocks that scroll sideways, rules as a thin line. Views are reused across streaming
 * updates. Nothing here is focusable (the input keeps focus): links are ClickableSpans fired by LinkText's own touch
 * handling, not LinkMovementMethod (setMovementMethod makes a TextView focusable). Each paragraph picks its own
 * direction (first strong char, else LTR), so Hebrew and English paragraphs both read right; code stays LTR.
 */
final class MdView extends LinearLayout {
    interface Links { void open(String url); }

    static final int LINK = Color.rgb(110, 170, 255);
    static final int CODE_BG = Color.rgb(14, 14, 16);
    static final int CODE_FG = Color.rgb(222, 222, 228);
    static final int INLINE_BG = Color.rgb(52, 52, 58);
    static final int INLINE_FG = Color.rgb(240, 196, 150);
    static final int QUOTE_FG = Color.rgb(190, 190, 202);

    Links links;
    private OnLongClickListener copy;
    private String shown;

    MdView(Context c) {
        super(c);
        setOrientation(VERTICAL);
        setFocusable(false);
    }

    private int dp(float v) { return Ui.dp(getContext(), v); }

    /** Long-press anywhere on the text (not a code block: that copies just the code) runs l. */
    @Override public void setOnLongClickListener(OnLongClickListener l) {
        super.setOnLongClickListener(l);
        copy = l;
        for (int k = 0; k < getChildCount(); k++) {
            View v = getChildAt(k);
            if (v instanceof LinkText) v.setOnLongClickListener(l);
            else if ("TABLE".equals(v.getTag())) ((ViewGroup) v).getChildAt(0).setOnLongClickListener(l);
        }
    }

    /** Render md; streaming adds the growing-text cursor at the end. Same input -> no work. */
    void setMarkdown(String md, boolean streaming) {
        String key = (streaming ? "1" : "0") + md;
        if (key.equals(shown)) return;
        shown = key;
        List<Markdown.Seg> segs = Markdown.parse(md);
        if (streaming) cursor(segs);
        if (segs.isEmpty()) {
            Markdown.Rich r = new Markdown.Rich();
            r.text.append(md);
            segs.add(new Markdown.Seg(Markdown.SegKind.TEXT, r, null, null));
        }
        for (int k = 0; k < segs.size(); k++) {
            Markdown.Seg g = segs.get(k);
            View v = k < getChildCount() ? getChildAt(k) : null;
            if (v == null || !g.kind.name().equals(v.getTag())) {
                while (getChildCount() > k) removeViewAt(k);
                v = create(g.kind);
                v.setTag(g.kind.name());
                LayoutParams lp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, g.kind == Markdown.SegKind.RULE ? Math.max(1, dp(1)) : ViewGroup.LayoutParams.WRAP_CONTENT);
                if (k > 0) lp.topMargin = dp(g.kind == Markdown.SegKind.RULE ? 10 : 6);
                if (g.kind == Markdown.SegKind.RULE) lp.bottomMargin = dp(4);
                addView(v, lp);
            }
            fill(v, g);
        }
        while (getChildCount() > segs.size()) removeViewAt(getChildCount() - 1);
    }

    private static void cursor(List<Markdown.Seg> segs) {
        Markdown.Seg last = segs.isEmpty() ? null : segs.get(segs.size() - 1);
        if (last != null && last.kind == Markdown.SegKind.TEXT) { last.rich.text.append(" ▍"); return; }
        if (last != null && last.kind == Markdown.SegKind.CODE) { segs.set(segs.size() - 1, new Markdown.Seg(Markdown.SegKind.CODE, null, last.code + " ▍", last.lang)); return; }
        Markdown.Rich r = new Markdown.Rich();
        r.text.append("▍");
        segs.add(new Markdown.Seg(Markdown.SegKind.TEXT, r, null, null));
    }

    private View create(Markdown.SegKind kind) {
        Context c = getContext();
        switch (kind) {
            case RULE: {
                View v = new View(c);
                v.setBackgroundColor(Color.rgb(70, 70, 78));
                v.setFocusable(false);
                return v;
            }
            case CODE:
            case TABLE: {
                HorizontalScrollView h = new HorizontalScrollView(c);
                h.setFocusable(false);                  // HorizontalScrollView makes itself focusable by default
                h.setFocusableInTouchMode(false);
                h.setDescendantFocusability(FOCUS_BLOCK_DESCENDANTS);
                h.setFillViewport(true);
                h.setBackground(Ui.round(kind == Markdown.SegKind.CODE ? CODE_BG : Color.rgb(22, 22, 25), dp(8)));
                LinkText t = new LinkText(c);
                t.setTypeface(Typeface.MONOSPACE);
                t.setTextSize(13);
                t.setTextColor(CODE_FG);
                t.setTextDirection(View.TEXT_DIRECTION_LTR);  // code and the table grid read left to right
                t.setPadding(dp(10), dp(8), dp(10), dp(8));
                if (kind == Markdown.SegKind.CODE) t.setOnLongClickListener(v -> {   // copy just this block
                    String code = t.getText().toString();
                    if (code.endsWith(" ▍")) code = code.substring(0, code.length() - 2);
                    ClipboardManager cm = (ClipboardManager) c.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("code", code));
                    android.widget.Toast.makeText(c, "Copied code", android.widget.Toast.LENGTH_SHORT).show();
                    return true;
                });
                else if (copy != null) t.setOnLongClickListener(copy);
                h.addView(t, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                return h;
            }
            default: {
                LinkText t = new LinkText(c);
                t.setTextColor(Ui.FG);
                t.setTextSize(15);
                t.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG_LTR);   // per paragraph: Hebrew right, English left
                t.setTextAlignment(View.TEXT_ALIGNMENT_GRAVITY);
                if (copy != null) t.setOnLongClickListener(copy);
                return t;
            }
        }
    }

    private void fill(View v, Markdown.Seg g) {
        switch (g.kind) {
            case CODE: ((TextView) ((ViewGroup) v).getChildAt(0)).setText(g.code); break;
            case TABLE: ((TextView) ((ViewGroup) v).getChildAt(0)).setText(spanned(g.rich)); break;
            case TEXT: ((TextView) v).setText(spanned(g.rich)); break;
            default: break;
        }
    }

    private CharSequence spanned(Markdown.Rich r) {
        SpannableStringBuilder b = new SpannableStringBuilder(r.text);
        int n = b.length();
        for (Markdown.Span s : r.spans) {
            int st = Math.max(0, Math.min(n, s.start)), en = Math.max(st, Math.min(n, s.end));
            if (en <= st) continue;
            switch (s.kind) {
                case BOLD: set(b, new StyleSpan(Typeface.BOLD), st, en); break;
                case ITALIC: set(b, new StyleSpan(Typeface.ITALIC), st, en); break;
                case STRIKE: set(b, new StrikethroughSpan(), st, en); break;
                case CODE:
                    set(b, new TypefaceSpan("monospace"), st, en);
                    set(b, new BackgroundColorSpan(INLINE_BG), st, en);
                    set(b, new ForegroundColorSpan(INLINE_FG), st, en);
                    break;
                case CODEBLOCK: set(b, new TypefaceSpan("monospace"), st, en); break;
                case LINK: set(b, new Link(s.url, links), st, en); break;
                case HEADING:
                    set(b, new StyleSpan(Typeface.BOLD), st, en);
                    float size = s.level == 1 ? 1.35f : s.level == 2 ? 1.22f : s.level == 3 ? 1.1f : 1.0f;
                    if (size != 1.0f) set(b, new RelativeSizeSpan(size), st, en);
                    break;
                case QUOTE:
                    set(b, new Bar(Color.rgb(96, 96, 110), dp(3), dp(10)), st, en);
                    set(b, new ForegroundColorSpan(QUOTE_FG), st, en);
                    break;
                case INDENT: {
                    int first = dp(4) + (s.level - 1) * dp(18);
                    set(b, new LeadingMarginSpan.Standard(first, first + dp(16)), st, en);
                    break;
                }
                case GAP: set(b, new RelativeSizeSpan(0.5f), st, en); break;
            }
        }
        return b;
    }

    private static void set(SpannableStringBuilder b, Object span, int st, int en) { b.setSpan(span, st, en, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE); }

    /** A tappable link: opens through the bubble's Links (Opener); colored + underlined. */
    static final class Link extends ClickableSpan {
        final String url;
        final Links links;

        Link(String url, Links links) { this.url = url; this.links = links; }

        @Override public void onClick(View w) { if (links != null) links.open(url); }

        @Override public void updateDrawState(TextPaint p) {
            p.setColor(LINK);
            p.setUnderlineText(true);
        }
    }

    /** Blockquote stripe on the paragraph's leading side (right for Hebrew), any thickness (QuoteSpan's is 2px before API 28). */
    static final class Bar implements LeadingMarginSpan {
        final int color, width, gap;

        Bar(int color, int width, int gap) { this.color = color; this.width = width; this.gap = gap; }

        @Override public int getLeadingMargin(boolean first) { return width + gap; }

        @Override public void drawLeadingMargin(Canvas c, Paint p, int x, int dir, int top, int baseline, int bottom,
                                                CharSequence text, int start, int end, boolean first, Layout layout) {
            Paint.Style style = p.getStyle();
            int col = p.getColor();
            p.setStyle(Paint.Style.FILL);
            p.setColor(color);
            int x2 = x + dir * width;
            c.drawRect(Math.min(x, x2), top, Math.max(x, x2), bottom, p);
            p.setStyle(style);
            p.setColor(col);
        }
    }

    /**
     * A TextView whose ClickableSpans fire on tap without a MovementMethod: never focusable, a drag (the list
     * scrolling) cancels, and a long-press (copy) never also opens the link.
     */
    static final class LinkText extends TextView {
        private boolean longPressed;
        private ClickableSpan down;

        LinkText(Context c) {
            super(c);
            setFocusable(false);
            setFocusableInTouchMode(false);
            setClickable(true);
        }

        @Override public boolean performLongClick() {
            longPressed = true;
            return super.performLongClick();
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) { longPressed = false; down = linkAt(e); }
            boolean r = super.onTouchEvent(e);
            if (a == MotionEvent.ACTION_UP) {
                ClickableSpan l = linkAt(e);
                if (l != null && l == down && !longPressed) l.onClick(this);
                down = null;
            } else if (a == MotionEvent.ACTION_CANCEL) down = null;
            return r;
        }

        private ClickableSpan linkAt(MotionEvent e) {
            CharSequence t = getText();
            Layout layout = getLayout();
            if (!(t instanceof Spanned) || layout == null) return null;
            int x = (int) e.getX() - getTotalPaddingLeft() + getScrollX();
            int y = (int) e.getY() - getTotalPaddingTop() + getScrollY();
            if (y < 0 || y > layout.getHeight()) return null;
            int line = layout.getLineForVertical(y);
            if (x < layout.getLineLeft(line) || x > layout.getLineRight(line)) return null;
            int off = layout.getOffsetForHorizontal(line, x);
            ClickableSpan[] s = ((Spanned) t).getSpans(off, off, ClickableSpan.class);
            return s.length == 0 ? null : s[0];
        }
    }
}
