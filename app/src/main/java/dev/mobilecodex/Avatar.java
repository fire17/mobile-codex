package dev.mobilecodex;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.Typeface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Account pictures. The picture comes from codex app-server's experimental `accountSession/list`
 * (refreshWorkspaceMetadata: true): the personal workspace's `imageUrl`, else the selected workspace's.
 * Always backed by an initials circle from `account/read`'s email, colored by userId.
 * Runs as the account's own Linux user. Never reads auth.json or any token; never logs the URL or email.
 */
final class Avatar {
    static final class Info {
        String email, userId, imageUrl;
        long fetchedAt;
    }

    private static final long TTL_MS = 6 * 60 * 60 * 1000L; // image URLs may be signed and expire
    private static final int MAX_BYTES = 2 << 20;
    private static final Map<Integer, Info> infos = new ConcurrentHashMap<>();
    private static final Map<Integer, Bitmap> photos = new ConcurrentHashMap<>();

    private Avatar() {}

    static Info cached(int n) { return infos.get(n); }

    static void forget(Context c, int n) {
        infos.remove(n);
        photos.remove(n);
        file(c, n).delete();
    }

    private static File file(Context c, int n) { return new File(c.getCacheDir(), "avatar-" + n + ".img"); }

    /** Blocking (up to ~40 s): identity + picture URL for this account. Call off the UI thread. */
    static Info fetchInfo(Context c, Profile profile) {
        Info old = infos.get(profile.n);
        if (old != null && System.currentTimeMillis() - old.fetchedAt < TTL_MS) return old;
        Info r = new Info();
        r.fetchedAt = System.currentTimeMillis();
        Process p = null;
        try {
            ProcessBuilder pb = Linux.codexProcess(c, profile, "app-server");
            pb.redirectErrorStream(false);
            p = pb.start();
            final InputStream stderr = p.getErrorStream();
            Thread drain = new Thread(() -> {
                byte[] b = new byte[4096];
                try { while (stderr.read(b) > 0) { /* discard */ } } catch (Exception ignored) {}
            });
            drain.setDaemon(true);
            drain.start();
            final Process proc = p;
            Thread killer = new Thread(() -> {
                try { Thread.sleep(40000); } catch (InterruptedException ignored) {}
                proc.destroy();
            });
            killer.setDaemon(true);
            killer.start();
            OutputStream out = p.getOutputStream();
            send(out, "{\"id\":1,\"method\":\"initialize\",\"params\":{\"clientInfo\":{\"name\":\"mobile_codex\",\"title\":\"Mobile Codex\",\"version\":\"1\"},\"capabilities\":{\"experimentalApi\":true}}}");
            BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
            boolean gotAccount = false, gotSessions = false;
            String line;
            while ((line = in.readLine()) != null) {
                line = line.trim();
                if (!line.startsWith("{")) continue;
                JSONObject msg;
                try { msg = new JSONObject(line); } catch (Exception e) { continue; }
                if (!msg.has("id") || msg.has("method")) continue;
                int id = msg.optInt("id", -1);
                JSONObject res = msg.optJSONObject("result");
                if (id == 1) {
                    if (msg.has("error")) break;
                    send(out, "{\"method\":\"initialized\"}");
                    send(out, "{\"id\":2,\"method\":\"account/read\",\"params\":{}}");
                    send(out, "{\"id\":3,\"method\":\"accountSession/list\",\"params\":{\"refreshWorkspaceMetadata\":true}}");
                } else if (id == 2) {
                    gotAccount = true;
                    if (res != null) {
                        if (!res.isNull("userId")) r.userId = res.optString("userId", null);
                        JSONObject acct = res.optJSONObject("account");
                        if (acct != null && !acct.isNull("email")) r.email = acct.optString("email", null);
                    }
                } else if (id == 3) {
                    gotSessions = true;
                    r.imageUrl = pickImage(res);
                }
                if (gotAccount && gotSessions) break;
            }
        } catch (Exception ignored) {
        } finally {
            if (p != null) p.destroy();
        }
        if (r.email == null && r.imageUrl == null && old != null) return old; // keep the last good one on a failed read
        infos.put(profile.n, r);
        return r;
    }

    /** sessions[0].workspaces[]: kind == "personal", else accountId == selectedWorkspaceAccountId. Session-level imageUrl is always null. */
    private static String pickImage(JSONObject res) {
        if (res == null) return null;
        JSONArray sessions = res.optJSONArray("sessions");
        JSONObject s = sessions == null ? null : sessions.optJSONObject(0);
        JSONArray ws = s == null ? null : s.optJSONArray("workspaces");
        if (ws == null) return null;
        String selected = s.isNull("selectedWorkspaceAccountId") ? null : s.optString("selectedWorkspaceAccountId", null);
        JSONObject pick = null;
        for (int i = 0; i < ws.length(); i++) {
            JSONObject w = ws.optJSONObject(i);
            if (w != null && "personal".equals(w.optString("kind"))) { pick = w; break; }
        }
        if (pick == null && selected != null) {
            for (int i = 0; i < ws.length(); i++) {
                JSONObject w = ws.optJSONObject(i);
                if (w != null && selected.equals(w.optString("accountId"))) { pick = w; break; }
            }
        }
        if (pick == null || pick.isNull("imageUrl")) return null;
        String u = pick.optString("imageUrl", null);
        return u != null && u.startsWith("https://") ? u : null;
    }

    /** Blocking: the picture as a bitmap (memory, then a short-lived file cache, then HTTPS without cookies or auth). */
    static Bitmap photo(Context c, int n, String url) {
        Bitmap b = photos.get(n);
        if (b != null) return b;
        File f = file(c, n);
        if (f.exists() && System.currentTimeMillis() - f.lastModified() < TTL_MS) {
            b = decode(readAll(f));
            if (b != null) { photos.put(n, b); return b; }
        }
        if (url == null) return null;
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setUseCaches(false);
            conn.setInstanceFollowRedirects(true);
            if (conn.getResponseCode() != 200) return null;
            byte[] data;
            try (InputStream in = conn.getInputStream()) { data = readCapped(in); }
            if (data == null) return null;
            b = decode(data);
            if (b == null) return null;
            try (OutputStream out = new FileOutputStream(f)) { out.write(data); } catch (Exception ignored) {}
            photos.put(n, b);
            return b;
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static byte[] readCapped(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) {
            bo.write(buf, 0, n);
            if (bo.size() > MAX_BYTES) return null;
        }
        return bo.toByteArray();
    }

    private static byte[] readAll(File f) {
        try (InputStream in = new FileInputStream(f)) { return readCapped(in); } catch (Exception e) { return null; }
    }

    private static Bitmap decode(byte[] data) {
        if (data == null || data.length == 0) return null;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, o);
        if (o.outWidth <= 0 || o.outHeight <= 0) return null;
        int sample = 1;
        while (Math.max(o.outWidth, o.outHeight) / (sample * 2) >= 192) sample *= 2;
        BitmapFactory.Options d = new BitmapFactory.Options();
        d.inSampleSize = sample;
        return BitmapFactory.decodeByteArray(data, 0, data.length, d);
    }

    // ------------------------------------------------------------ drawing

    /** The photo, center-cropped into a circle of sizePx. */
    static Bitmap circle(Bitmap src, int sizePx) {
        Bitmap out = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(out);
        BitmapShader sh = new BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        float scale = (float) sizePx / Math.min(src.getWidth(), src.getHeight());
        android.graphics.Matrix m = new android.graphics.Matrix();
        m.setScale(scale, scale);
        m.postTranslate((sizePx - src.getWidth() * scale) / 2f, (sizePx - src.getHeight() * scale) / 2f);
        sh.setLocalMatrix(m);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(sh);
        cv.drawCircle(sizePx / 2f, sizePx / 2f, sizePx / 2f, p);
        return out;
    }

    /** Initials circle: 1 letter, or 2 when the email's local part splits on . _ -; color from userId (else email). */
    static Bitmap initials(String email, String userId, String fallbackLabel, int sizePx) {
        String text = letters(email != null ? email : fallbackLabel);
        String key = userId != null ? userId : email != null ? email : fallbackLabel;
        int hue = Math.floorMod(key == null ? 0 : key.hashCode(), 360);
        int bg = Color.HSVToColor(new float[] {hue, 0.45f, 0.62f});
        Bitmap out = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(out);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(bg);
        cv.drawCircle(sizePx / 2f, sizePx / 2f, sizePx / 2f, p);
        p.setColor(Color.WHITE);
        p.setTypeface(Typeface.DEFAULT_BOLD);
        p.setTextSize(sizePx * (text.length() > 1 ? 0.38f : 0.46f));
        p.setTextAlign(Paint.Align.CENTER);
        Rect r = new Rect();
        p.getTextBounds(text, 0, text.length(), r);
        cv.drawText(text, sizePx / 2f, sizePx / 2f + r.height() / 2f, p);
        return out;
    }

    static String letters(String s) {
        if (s == null || s.trim().isEmpty()) return "?";
        String local = s.trim();
        int at = local.indexOf('@');
        if (at > 0) local = local.substring(0, at);
        int plus = local.indexOf('+');
        if (plus > 0) local = local.substring(0, plus);
        String[] parts = local.split("[._\\-\\s]+");
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty()) continue;
            sb.appendCodePoint(part.codePointAt(0));
            if (sb.length() >= 2) break;
        }
        if (sb.length() == 0) sb.appendCodePoint(local.codePointAt(0));
        return sb.toString().toUpperCase(Locale.ROOT);
    }

    private static void send(OutputStream out, String json) throws java.io.IOException {
        out.write((json + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}
