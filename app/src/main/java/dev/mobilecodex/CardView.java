package dev.mobilecodex;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

/**
 * One tap-to-expand activity card: colored state rail, spinner while running, icon + one-line summary, a
 * duration/exit chip and a chevron; tapping animates the monospace body open (output, diff, args/result).
 * Long-press copies the full body. Content comes from {@link Cards#of}.
 */
final class CardView extends LinearLayout {
    static final int BG = Color.rgb(22, 22, 24);
    static final int BG_ERR = Color.rgb(36, 20, 22);
    static final int BLUE = Color.rgb(100, 160, 255);
    static final int BODY = Color.rgb(205, 205, 212);
    static final int DIFF_ADD = Color.rgb(120, 200, 130), DIFF_DEL = Color.rgb(240, 110, 110), DIFF_HUNK = Color.rgb(110, 180, 220);

    private final View rail;
    private final ProgressBar spin;
    private final TextView icon, head, chip, chevron, body;
    private final LinearLayout bodyBox;
    private CodexService.Item item;
    private String fullBody = "";
    private String sig = "";
    private boolean animating;

    private int dp(float v) { return Ui.dp(getContext(), v); }

    CardView(Context c) {
        super(c);
        setOrientation(HORIZONTAL);
        GradientDrawable bg = Ui.round(BG, dp(10));
        setBackground(bg);
        setClipToOutline(true);

        rail = new View(c);
        addView(rail, new LayoutParams(dp(3), ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout col = new LinearLayout(c);
        col.setOrientation(VERTICAL);
        col.setPadding(dp(10), dp(7), dp(10), dp(7));
        addView(col, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout row = new LinearLayout(c);
        row.setGravity(Gravity.CENTER_VERTICAL);
        col.addView(row);

        spin = new ProgressBar(c, null, android.R.attr.progressBarStyleSmall);
        spin.setIndeterminate(true);
        spin.setIndeterminateTintList(ColorStateList.valueOf(BLUE));
        LayoutParams slp = new LayoutParams(dp(14), dp(14));
        slp.rightMargin = dp(7);
        row.addView(spin, slp);

        icon = Ui.text(c, "", 13, Ui.DIM);
        icon.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        icon.setPadding(0, 0, dp(7), 0);
        row.addView(icon);

        head = Ui.text(c, "", 12, Ui.FG);
        head.setTypeface(Typeface.MONOSPACE);
        head.setSingleLine(true);
        head.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(head, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        chip = Ui.text(c, "", 10, Ui.DIM);
        chip.setTypeface(Typeface.MONOSPACE);
        chip.setPadding(dp(6), dp(1), dp(6), dp(1));
        LayoutParams clp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.leftMargin = dp(6);
        row.addView(chip, clp);

        chevron = Ui.text(c, "›", 16, Ui.DIM);
        chevron.setPadding(dp(8), 0, dp(2), 0);
        row.addView(chevron);

        bodyBox = new LinearLayout(c);
        bodyBox.setOrientation(VERTICAL);
        bodyBox.setVisibility(GONE);
        LayoutParams blp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(6);
        col.addView(bodyBox, blp);

        View sep = new View(c);
        sep.setBackgroundColor(Color.rgb(40, 40, 44));
        bodyBox.addView(sep, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));

        body = Ui.text(c, "", 11, BODY);
        body.setTypeface(Typeface.MONOSPACE);
        body.setTextIsSelectable(true);
        body.setPadding(0, dp(6), 0, dp(2));
        body.setLineSpacing(0, 1.08f);
        bodyBox.addView(body, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setOnClickListener(v -> toggle());
        body.setOnClickListener(v -> toggle());
        OnLongClickListener copy = v -> {
            ClipboardManager cm = (ClipboardManager) getContext().getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("codex", head.getText() + "\n\n" + fullBody));
            Ui.toast(getContext(), "Copied");
            return true;
        };
        setOnLongClickListener(copy);
        body.setOnLongClickListener(null); // selection inside the body stays available
    }

    /** Updates the card from its item; cheap when nothing changed. */
    void bind(CodexService.Item it) {
        item = it;
        Cards.Card k = Cards.of(it);
        long now = System.currentTimeMillis();
        String dur = Cards.duration(it, k.state, now);
        String s = k.header() + "|" + k.state + "|" + k.body.length() + "|" + dur + "|" + it.open;
        if (s.equals(sig)) return;
        sig = s;

        int accent = k.state == Cards.ERROR ? Ui.RED : k.state == Cards.RUNNING ? BLUE : stateColor(it);
        rail.setBackgroundColor(accent);
        ((GradientDrawable) getBackground()).setColor(k.state == Cards.ERROR ? BG_ERR : BG);
        spin.setVisibility(k.state == Cards.RUNNING ? VISIBLE : GONE);
        icon.setVisibility(k.state == Cards.RUNNING ? GONE : VISIBLE);
        icon.setText(k.icon);
        icon.setTextColor(accent);
        head.setText(k.head);
        head.setTextColor(k.state == Cards.ERROR ? Color.rgb(255, 170, 170) : Ui.FG);
        String chipText = dur;
        if ("commandExecution".equals(it.type) && it.exitCode != null) chipText = (dur.isEmpty() ? "" : dur + " · ") + (it.exitCode == 0 ? "✓" : "✗ " + it.exitCode);
        chip.setText(chipText);
        chip.setVisibility(chipText.isEmpty() ? GONE : VISIBLE);
        chip.setTextColor(k.state == Cards.ERROR ? Ui.RED : k.state == Cards.RUNNING ? BLUE : Ui.DIM);
        chip.setBackground(Ui.round(Color.rgb(34, 34, 38), dp(8)));
        boolean has = !k.body.trim().isEmpty();
        chevron.setVisibility(has ? VISIBLE : INVISIBLE);
        setClickable(has);

        fullBody = k.body;
        if (it.open && has) {
            body.setText(styled(it.type, shown(k.body, k.state)));
            if (bodyBox.getVisibility() != VISIBLE && !animating) { bodyBox.setVisibility(VISIBLE); chevron.setRotation(90); }
        } else if (!it.open && bodyBox.getVisibility() == VISIBLE && !animating) {
            bodyBox.setVisibility(GONE);
            chevron.setRotation(0);
        }
    }

    private int stateColor(CodexService.Item it) {
        switch (it.type) {
            case "reasoning": return Color.rgb(170, 140, 230);
            case "fileChange": return Color.rgb(230, 190, 90);
            case "commandExecution": return Ui.GREEN;
            case "mcpToolCall": case "dynamicToolCall": return Color.rgb(90, 200, 200);
            case "webSearch": return Color.rgb(120, 170, 255);
            case "plan": return Color.rgb(200, 200, 120);
            case "interrupt": return Ui.AMBER;
            default: return Color.rgb(90, 90, 100);
        }
    }

    /** Large bodies: the tail while running (live output), the head when done (diffs, results). */
    private static String shown(String b, int state) {
        int max = 12000;
        if (b.length() <= max) return b;
        return state == Cards.RUNNING ? "…\n" + b.substring(b.length() - max) : b.substring(0, max) + "\n… (" + (b.length() - max) + " more chars, long-press to copy all)";
    }

    /** Diff / patch coloring (+ green, - red, @@ blue); exec output stays plain. */
    static CharSequence styled(String type, String s) {
        boolean diff = "fileChange".equals(type) || s.startsWith("*** Begin Patch") || s.startsWith("diff --git");
        if (!diff) return s;
        SpannableStringBuilder sb = new SpannableStringBuilder(s);
        int pos = 0;
        for (String line : s.split("\n", -1)) {
            int end = pos + line.length();
            int color = 0;
            if (line.startsWith("+") && !line.startsWith("+++")) color = DIFF_ADD;
            else if (line.startsWith("-") && !line.startsWith("---")) color = DIFF_DEL;
            else if (line.startsWith("@@") || line.startsWith("── ") || line.startsWith("***")) color = DIFF_HUNK;
            if (color != 0 && end > pos) {
                sb.setSpan(new ForegroundColorSpan(color), pos, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                if (color != DIFF_HUNK) sb.setSpan(new BackgroundColorSpan(Color.argb(28, Color.red(color), Color.green(color), Color.blue(color))), pos, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            pos = end + 1;
        }
        return sb;
    }

    // ------------------------------------------------------------ expand / collapse

    void toggle() {
        if (item == null || fullBody.trim().isEmpty() || animating) return;
        item.open = !item.open;
        sig = "";
        if (item.open) {
            bind(item);
            bodyBox.setVisibility(GONE);
            animateOpen();
        } else {
            animateClose();
        }
    }

    private void animateOpen() {
        int w = bodyBox.getWidth() > 0 ? bodyBox.getWidth() : ((View) bodyBox.getParent()).getWidth();
        bodyBox.measure(MeasureSpec.makeMeasureSpec(Math.max(1, w), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        int target = Math.max(1, bodyBox.getMeasuredHeight());
        ViewGroup.LayoutParams lp = bodyBox.getLayoutParams();
        lp.height = 1;
        bodyBox.setAlpha(0f);
        bodyBox.setVisibility(VISIBLE);
        run(1, target, lp, true);
        chevron.animate().rotation(90).setDuration(180).start();
    }

    private void animateClose() {
        ViewGroup.LayoutParams lp = bodyBox.getLayoutParams();
        run(bodyBox.getHeight(), 0, lp, false);
        chevron.animate().rotation(0).setDuration(180).start();
    }

    private void run(int from, int to, ViewGroup.LayoutParams lp, boolean opening) {
        animating = true;
        ValueAnimator a = ValueAnimator.ofInt(from, to);
        a.setDuration(Math.min(320, 140 + Math.abs(to - from) / 6));
        a.setInterpolator(new DecelerateInterpolator(1.6f));
        a.addUpdateListener(an -> {
            lp.height = (int) an.getAnimatedValue();
            float f = to == from ? 1f : (float) (lp.height - from) / (to - from);
            bodyBox.setAlpha(opening ? f : 1f - f);
            bodyBox.requestLayout();
        });
        a.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator an) {
                animating = false;
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                bodyBox.setAlpha(1f);
                if (!opening) bodyBox.setVisibility(GONE);
                bodyBox.requestLayout();
                sig = "";
                if (item != null) bind(item);
            }
        });
        a.start();
    }
}
