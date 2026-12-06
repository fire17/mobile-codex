package dev.mobilecodex;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

/**
 * ctx% = the LATEST turn's context use / the model's window, clamped to 0..100. The phone showed
 * "1,017,733 tokens · 214% ctx": the cumulative conversation total divided by the window.
 */
public class CtxPercentTest {
    private static final String TID = "01a24a37-da9f-7f53-a62b-0be878b57ef8";

    private static String usage(long total, long in, long out) {
        return "{\"totalTokens\":" + total + ",\"inputTokens\":" + in + ",\"cachedInputTokens\":0,\"outputTokens\":" + out + ",\"reasoningOutputTokens\":0}";
    }

    private static void turn(CodexService.Conv c, int n, long cumTotal, long lastIn, long lastOut) throws Exception {
        c.mapper.apply(c, "thread/tokenUsage/updated", new JSONObject("{\"threadId\":\"" + TID + "\",\"turnId\":\"turn" + n + "\",\"tokenUsage\":{"
                + "\"total\":" + usage(cumTotal, cumTotal - 1000L * n, 1000L * n) + ","
                + "\"last\":" + usage(lastIn + lastOut, lastIn, lastOut) + ",\"modelContextWindow\":475000}}"));
    }

    /** Five turns whose context grows 100k -> 200k while the cumulative total passes 1M: ctx% follows the last turn. */
    @Test public void multiTurnUsesLastTurnNotCumulative() throws Exception {
        CodexService.Conv c = new CodexService.Conv(TID);
        long[] ctxIn = {100_000, 140_000, 160_000, 180_000, 199_000};
        long cum = 0;
        for (int i = 0; i < ctxIn.length; i++) {
            cum += ctxIn[i] + 1000;
            turn(c, i + 1, cum, ctxIn[i], 1000);
        }
        assertEquals(784_000, c.tokensTotal);
        assertEquals(200_000, c.contextTokens);
        assertEquals(475_000, c.contextWindow);
        assertEquals(42, Cards.ctxPercent(c.contextTokens, c.contextWindow));
        // more turns: cumulative 1,017,733 (the phone's number) > 2x the window, ctx still the last turn's
        turn(c, 6, 1_017_733, 214_000, 733);
        assertEquals(1_017_733, c.tokensTotal);
        String s = Cards.statusTokens(c.tokensTotal, c.contextTokens, c.contextWindow);
        assertEquals("214,733 ctx · 45% · 1.0M total", s);
        assertTrue(Cards.of(c.byId.get("tok-turn6")).header(), Cards.of(c.byId.get("tok-turn6")).header().contains("· 45% ctx"));
    }

    @Test public void clampedTo0and100() {
        assertEquals(100, Cards.ctxPercent(1_017_733, 475_000));
        assertEquals(0, Cards.ctxPercent(0, 475_000));
        assertEquals(0, Cards.ctxPercent(-5, 475_000));
        assertEquals(0, Cards.ctxPercent(5000, 0));
        assertEquals(50, Cards.ctxPercent(500, 1000));
    }

    @Test public void noWindowShowsTotalOnly() {
        assertEquals("1,234 tokens", Cards.statusTokens(1234, 0, 0));
        assertEquals("", Cards.statusTokens(0, 0, 0));
        assertEquals("1.0M", Cards.shortCount(1_017_733));
        assertEquals("12.3K", Cards.shortCount(12_345));
    }
}
