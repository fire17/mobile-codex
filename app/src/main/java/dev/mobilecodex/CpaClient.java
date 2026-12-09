package dev.mobilecodex;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.Proxy;
import java.util.concurrent.TimeUnit;
import okhttp3.Authenticator;
import okhttp3.Call;
import okhttp3.ConnectionPool;
import okhttp3.CookieJar;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Blocking typed loopback transport. Caller supplies a background executor, never the UI thread. */
final class CpaClient {
    interface Control {
        boolean current(); boolean rejected(); void reject();
        // Default is fail-closed: production MUST use CpaStore.control with the actual port.
        default boolean targetRejected(int port, String serverId) { return true; }
        default void beginTargetRequest(int port, String serverId) { throw new IllegalStateException("CPA_TARGET_UNWIRED"); }
        default void finishTargetRequest(int port, String serverId, boolean authRejected) { throw new IllegalStateException("CPA_TARGET_UNWIRED"); }
        default void clearTargetRejection(int port, String serverId) { throw new IllegalStateException("CPA_TARGET_UNWIRED"); }
    }
    enum Reason {
        OK, EMPTY_KEY, REJECTED, STALE, CANCELLED, QUEUE_FULL, QUEUE_TIMEOUT,
        BAD_INPUT, WRONG_IDENTITY, REDIRECT, MALFORMED, TOO_LARGE, TIMEOUT, IO,
        INVALID_JSON, NOT_FOUND, PRECONDITION_FAILED, INVALID_CONFIG, READ_FAILED,
        WRITE_FAILED, READ_ONLY_FIELD, INVALID_PATH, CONFIG_CHANGED, HTTP_ERROR,
        PERSISTED_RUNTIME_UNVERIFIED, AMBIGUOUS_WRITE
    }
    static final class Metadata {
        final String serverId, version;
        final boolean pluginSupported;
        Metadata(String id, String version, boolean plugin) { this.serverId = id; this.version = version; this.pluginSupported = plugin; }
        @Override public String toString() { return "CpaMetadata[redacted]"; }
    }
    static final class Reply {
        final int status;
        final Reason reason;
        final String etag;
        final Metadata metadata;
        final List<String> keys;
        final CpaProviderOverview providers;
        /** Secret-bearing provider family list (operation 4 only); counts-only toString. */
        final CpaProviderGroups groups;
        /** Allowlisted scalar settings (operation 6 only). */
        final CpaSettings settings;
        final boolean persisted, runtimeUnverified, ambiguous;
        Reply(int status, Reason reason, String etag, Metadata metadata, List<String> keys) {
            this(status, reason, etag, metadata, keys, null);
        }
        Reply(int status, Reason reason, String etag, Metadata metadata, List<String> keys, CpaProviderOverview providers) {
            this(status, reason, etag, metadata, keys, providers, null);
        }
        Reply(int status, Reason reason, String etag, Metadata metadata, List<String> keys, CpaProviderOverview providers, CpaProviderGroups groups) {
            this(status, reason, etag, metadata, keys, providers, groups, null);
        }
        Reply(int status, Reason reason, String etag, Metadata metadata, List<String> keys, CpaProviderOverview providers, CpaProviderGroups groups, CpaSettings settings) {
            this.status = status; this.reason = reason; this.etag = etag; this.metadata = metadata;
            this.keys = new SecretKeys(keys == null ? Collections.emptyList() : keys);
            this.providers = providers; this.groups = groups; this.settings = settings;
            persisted = reason == Reason.PERSISTED_RUNTIME_UNVERIFIED;
            runtimeUnverified = persisted || reason == Reason.AMBIGUOUS_WRITE;
            ambiguous = reason == Reason.AMBIGUOUS_WRITE;
        }
        boolean ok() { return reason == Reason.OK || persisted; }
        @Override public String toString() { return "CpaReply[status=" + status + ",reason=" + reason + "]"; }
    }
    private static final class SecretKeys extends java.util.AbstractList<String> implements java.util.RandomAccess {
        private final List<String> values;
        SecretKeys(List<String> values) { this.values = new ArrayList<>(values); }
        @Override public String get(int index) { return values.get(index); }
        @Override public int size() { return values.size(); }
        @Override public String toString() { return "CpaKeys[private]"; }
    }
    static final class Cancel {
        private volatile boolean cancelled;
        private Call connection;
        private Origin origin;
        void cancel() {
            Call c; Origin o;
            synchronized (this) { cancelled = true; c = connection; o = origin; }
            if (c != null) c.cancel();
            if (o != null) synchronized (o) { o.notifyAll(); }
        }
        boolean cancelled() { return cancelled; }
        synchronized boolean attach(Call c) {
            if (cancelled) { c.cancel(); return false; }
            connection = c; return true;
        }
        synchronized void detach(Call c) { if (connection == c) connection = null; }
        synchronized void waiting(Origin o) { origin = o; }
    }
    static final class Limits {
        final int connectMs, readMs, queueMs, responseBytes, callMs;
        Limits(int connectMs, int readMs, int queueMs, int responseBytes) {
            this(connectMs, readMs, queueMs, responseBytes, readMs);
        }
        Limits(int connectMs, int readMs, int queueMs, int responseBytes, int callMs) {
            if (connectMs < 1 || connectMs > 3000 || readMs < 1 || readMs > 8000
                    || queueMs < 1 || queueMs > 3000 || responseBytes < 1 || responseBytes > 1048576
                    || callMs < 1 || callMs > 8000)
                throw new IllegalArgumentException("CPA_BAD_LIMITS");
            this.connectMs = connectMs; this.readMs = readMs; this.queueMs = queueMs; this.responseBytes = responseBytes; this.callMs = callMs;
        }
    }
    private static final class Ticket {
        final Control control;
        final String serverId;
        final long epoch;
        Ticket(Control control, String serverId, long epoch) { this.control = control; this.serverId = serverId; this.epoch = epoch; }
    }
    private static final class Origin {
        final int port;
        Origin(int port) { this.port = port; }
        final ArrayDeque<Ticket> queue = new ArrayDeque<>();
        String verified;
        boolean blocked;
        long epoch;
        int users;
    }
    private static final class WireGuard { final java.util.concurrent.atomic.AtomicBoolean started = new java.util.concurrent.atomic.AtomicBoolean(); }
    // Synchronous calls only, <=32 active origins. Shared mature transport owns call cancellation.
    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE).cookieJar(CookieJar.NO_COOKIES).cache(null)
            .protocols(Collections.singletonList(Protocol.HTTP_1_1))
            .addNetworkInterceptor(chain -> {
                WireGuard guard = chain.request().tag(WireGuard.class);
                // Also forbid HTTP-status follow-ups (e.g. 503 Retry-After:0), not only IO retries.
                if (guard == null || !guard.started.compareAndSet(false, true)) throw new IOException("CPA_REPLAY_BLOCKED");
                return chain.proceed(chain.request());
            })
            .connectionPool(new ConnectionPool(0, 1, TimeUnit.SECONDS)).build();
    // Fixed bound, no ever-growing per-profile singleton maps.
    private static final Map<Integer, Origin> ORIGINS = new LinkedHashMap<Integer, Origin>(32, .75f, true);
    private static Origin acquire(int port) {
        synchronized (ORIGINS) {
            Origin o = ORIGINS.get(port);
            if (o == null) {
                if (ORIGINS.size() == 32) {
                    Iterator<Map.Entry<Integer, Origin>> it = ORIGINS.entrySet().iterator();
                    boolean removed = false;
                    while (it.hasNext()) { if (it.next().getValue().users == 0) { it.remove(); removed = true; break; } }
                    if (!removed) return null;
                }
                o = new Origin(port); ORIGINS.put(port, o);
            }
            o.users++; return o;
        }
    }
    private static void release(Origin o) { synchronized (ORIGINS) { o.users--; } }
    private final int port;
    private final String generation, serverId, key, fingerprint;
    private final Control control;
    private final Limits limits;
    private final OkHttpClient http;
    interface StatusObserver { void received(int status); }
    private final StatusObserver statusObserver;
    CpaClient(int port, String generation, String expectedServerId, String managementKey, Control control) {
        this(port, generation, expectedServerId, managementKey, control, new Limits(3000, 8000, 3000, 1048576));
    }
    CpaClient(int port, String generation, String expectedServerId, String managementKey, Control control, Limits limits) {
        this(port, generation, expectedServerId, managementKey, control, limits, status -> {});
    }
    CpaClient(int port, String generation, String expectedServerId, String managementKey, Control control, Limits limits, StatusObserver observer) {
        if (port < 1 || port > 65535 || !uuid(generation) || !uuid(expectedServerId) || control == null || limits == null)
            throw new IllegalArgumentException("CPA_BAD_TARGET");
        this.port = port; this.generation = generation; this.serverId = expectedServerId;
        this.key = managementKey == null ? "" : managementKey;
        if (key.length() > 4096 || !key.matches("[\\x21-\\x7e]*")) throw new IllegalArgumentException("CPA_BAD_KEY");
        this.control = control; this.limits = limits;
        this.http = HTTP.newBuilder().connectTimeout(limits.connectMs, TimeUnit.MILLISECONDS)
                .readTimeout(limits.readMs, TimeUnit.MILLISECONDS).writeTimeout(limits.readMs, TimeUnit.MILLISECONDS)
                .callTimeout(limits.callMs, TimeUnit.MILLISECONDS).build();
        this.statusObserver = observer == null ? status -> {} : observer;
        this.fingerprint = digest(generation + "\n" + serverId + "\n" + key);
    }
    private static boolean uuid(String s) {
        if (s == null) return false;
        try { return java.util.UUID.fromString(s).toString().equals(s); }
        catch (IllegalArgumentException e) { return false; }
    }
    private static String digest(String s) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder();
            for (byte b : hash) out.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
            return out.toString();
        } catch (Exception e) { throw new IllegalStateException("CPA_CRYPTO_UNAVAILABLE"); }
    }
    Reply verify(Cancel cancel) { return execute(0, null, null, null, null, cancel); }
    Reply readClientKeys(Cancel cancel) { return execute(1, null, null, null, null, cancel); }
    Reply readProviderOverview(Cancel cancel) { return execute(3, null, null, null, null, cancel); }
    /** One guarded config GET; returns ONE family's secret-bearing list plus the exact ETag to edit against. */
    Reply readProviderGroups(CpaProviderRules.Family family, Cancel cancel) {
        if (family == null) return failure(Reason.BAD_INPUT);
        return execute(4, null, null, family, null, cancel);
    }
    /**
     * Replace ONE family's whole list: PUT /v8/management/config/api-keys/&lt;section&gt; with the exact strong
     * ETag from the read it was edited from. Missing/blank/"*"/weak tags never dispatch. A concurrent change
     * yields 412 PRECONDITION_FAILED carrying the current ETag; callers must re-read, never blindly retry.
     */
    Reply replaceProviderGroups(CpaProviderGroups groups, String etag, Cancel cancel) {
        if (groups == null || !validEtag(etag)) return failure(Reason.BAD_INPUT);
        return execute(5, groups.body(), etag, groups.family, null, cancel);
    }
    /** One guarded config GET; returns only the allowlisted scalar settings plus the exact ETag. */
    Reply readSettings(Cancel cancel) { return execute(6, null, null, null, null, cancel); }
    /** Write ONE allowlisted setting: PUT /v8/management/config/&lt;path&gt; with the exact strong ETag. */
    Reply replaceSetting(CpaSettings.Change change, String etag, Cancel cancel) {
        if (change == null || !validEtag(etag)) return failure(Reason.BAD_INPUT);
        return execute(7, change.body(), etag, null, change.setting, cancel);
    }
    /** 2 = client access keys PUT, 5 = provider family PUT, 7 = setting PUT; all conditional mutations. */
    private static boolean write(int operation) { return operation == 2 || operation == 5 || operation == 7; }
    private static boolean configRead(int operation) { return operation == 0 || operation == 3 || operation == 4 || operation == 6; }
    Reply replaceClientKeys(List<String> keys, String etag, Cancel cancel) {
        if (!validEtag(etag) || keys == null || keys.size() > 256) return failure(Reason.BAD_INPUT);
        JSONArray array = new JSONArray();
        for (String value : keys) {
            if (value == null || value.isEmpty() || value.length() > 4096 || !value.matches("[\\x21-\\x7e]+"))
                return failure(Reason.BAD_INPUT);
            array.put(value);
        }
        return execute(2, array.toString().getBytes(StandardCharsets.UTF_8), etag, null, null, cancel);
    }
    /** Explicit repair ONLY, after caller has cleared its durable rejection with user consent. */
    boolean explicitRetry() {
        if (!current() || rejected()) return false;
        Origin o = acquire(port); if (o == null) return false;
        try {
            synchronized (o) {
                if (!o.queue.isEmpty()) return false;
                try { control.clearTargetRejection(port, serverId); }
                catch (RuntimeException e) { o.blocked = true; return false; }
                o.blocked = false; o.verified = null; o.epoch++; return true;
            }
        }
        finally { release(o); }
    }
    private boolean current() { try { return control.current(); } catch (RuntimeException e) { return false; } }
    private boolean rejected() { try { return control.rejected(); } catch (RuntimeException e) { return true; } }
    private Reason stopped(Cancel c) {
        if (c.cancelled() || Thread.currentThread().isInterrupted()) return Reason.CANCELLED;
        if (!current()) return Reason.STALE;
        if (rejected()) return Reason.REJECTED;
        return null;
    }
    private Reply execute(int operation, byte[] body, String etag, CpaProviderRules.Family family, CpaSettings.Setting setting, Cancel supplied) {
        Cancel cancel = supplied == null ? new Cancel() : supplied;
        if (key.isEmpty()) return failure(Reason.EMPTY_KEY);
        Reason stop = stopped(cancel); if (stop != null) return failure(stop);
        Origin o = acquire(port); if (o == null) return failure(Reason.QUEUE_FULL);
        Ticket ticket;
        synchronized (o) {
            if (o.blocked) { release(o); return failure(Reason.REJECTED); }
            if (o.queue.size() >= 16) { release(o); return failure(Reason.QUEUE_FULL); }
            ticket = new Ticket(control, serverId, o.epoch); o.queue.addLast(ticket); cancel.waiting(o);
        }
        long deadline = System.nanoTime() + limits.queueMs * 1000000L;
        try {
            synchronized (o) {
                while (o.queue.peekFirst() != ticket) {
                    stop = stopped(cancel);
                    if (stop != null) return failure(stop);
                    if (o.blocked || ticket.epoch != o.epoch) return failure(Reason.REJECTED);
                    long left = deadline - System.nanoTime();
                    if (left <= 0) return failure(Reason.QUEUE_TIMEOUT);
                    try { o.wait(Math.max(1, left / 1000000L)); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); return failure(Reason.CANCELLED); }
                }
                if (o.blocked || ticket.epoch != o.epoch) return failure(Reason.REJECTED);
                if (System.nanoTime() > deadline) return failure(Reason.QUEUE_TIMEOUT);
            }
            stop = stopped(cancel); if (stop != null) return failure(stop);
            Reply verified = null;
            if (!fingerprint.equals(o.verified) || configRead(operation)) {
                // Provider reads use this SAME identity-checked config response, not a second fetch.
                verified = request(configRead(operation) ? operation : 0, null, null, family, setting, cancel, o);
                if (!verified.ok()) {
                    o.verified = null;
                    if (verified.status == 401 || verified.status == 403) rejectOrigin(o);
                    return verified;
                }
                stop = stopped(cancel); if (stop != null) return failure(stop);
                o.verified = fingerprint;
            }
            if (configRead(operation)) return verified;
            stop = stopped(cancel); if (stop != null) return failure(stop);
            Reply reply = request(operation, body, etag, family, setting, cancel, o);
            if (reply.status == 401 || reply.status == 403) { rejectOrigin(o); return reply; }
            stop = stopped(cancel);
            if (stop != null) return failure(write(operation) && (reply.persisted || reply.ambiguous) ? Reason.AMBIGUOUS_WRITE : stop);
            if (!reply.ok()) o.verified = null;
            return reply;
        } finally {
            synchronized (o) { o.queue.remove(ticket); cancel.waiting(null); o.notifyAll(); }
            release(o);
        }
    }
    private static void rejectOrigin(Origin o) {
        synchronized (o) {
            o.blocked = true; o.verified = null; o.epoch++;
            for (Ticket t : o.queue) {
                // Target state is independent of whether this profile/generation still exists.
                try { t.control.finishTargetRequest(o.port, t.serverId, true); }
                catch (RuntimeException ignored) { /* write-ahead PENDING remains fail-closed */ }
                try { t.control.reject(); }
                catch (RuntimeException ignored) { /* target is still rejected */ }
            }
            o.notifyAll();
        }
    }
    private static final class ExchangeProof {
        final WireGuard wire = new WireGuard();
        boolean identityConfirmed;
    }
    private Reply request(int operation, byte[] body, String etag, CpaProviderRules.Family family, CpaSettings.Setting setting, Cancel cancel, Origin origin) {
        try {
            if (control.targetRejected(port, serverId)) { rejectOrigin(origin); return failure(Reason.REJECTED); }
            // Crash/persistence failure leaves a durable pending marker, never an implicit permit.
            control.beginTargetRequest(port, serverId);
        } catch (RuntimeException e) { rejectOrigin(origin); return failure(Reason.REJECTED); }
        ExchangeProof proof = new ExchangeProof();
        Reply reply = exchange(operation, body, etag, family, setting, cancel, origin, proof);
        boolean authRejected = reply.status == 401 || reply.status == 403;
        if (!authRejected && !proof.identityConfirmed && proof.wire.started.get()) {
            // Lost status/identity may conceal an auth failure: keep durable PENDING until explicit repair.
            synchronized (origin) {
                origin.blocked = true; origin.verified = null; origin.epoch++; origin.notifyAll();
            }
            return reply;
        }
        try { control.finishTargetRequest(port, serverId, authRejected); }
        catch (RuntimeException e) {
            rejectOrigin(origin);
            return failure(write(operation) && (reply.persisted || reply.ambiguous) ? Reason.AMBIGUOUS_WRITE : Reason.REJECTED);
        }
        return reply;
    }
    private Reply exchange(int operation, byte[] body, String etag, CpaProviderRules.Family family, CpaSettings.Setting setting, Cancel cancel, Origin origin, ExchangeProof proof) {
        Call call = null;
        Response response = null;
        boolean mutationStarted = false;
        try {
            Reason stop = stopped(cancel); if (stop != null) return failure(stop);
            String path;
            if (configRead(operation)) path = "/v8/management/config";
            else if (operation == 5) path = "/v8/management/config/api-keys/" + CpaProviderOverview.configSection(family);
            else if (operation == 7) path = "/v8/management/config/" + setting.path;
            else path = "/v8/management/config/access/api-keys";
            Request.Builder request = new Request.Builder().url("http://127.0.0.1:" + port + path)
                    .header("Authorization", "Bearer " + key).header("Accept", "application/json")
                    .header("Cache-Control", "no-store").header("Connection", "close")
                    .tag(WireGuard.class, proof.wire);
            if (write(operation)) request.header("If-Match", etag).put(RequestBody.create(body, MediaType.get("application/json")));
            else request.get();
            call = http.newCall(request.build());
            if (!cancel.attach(call)) return failure(Reason.CANCELLED);
            stop = stopped(cancel); if (stop != null) return failure(stop);
            mutationStarted = write(operation);
            // callTimeout actively cancels connect/header/body/write, not just idle reads.
            response = call.execute();
            int status = response.code();
            try { statusObserver.received(status); } catch (RuntimeException ignored) { /* accounting still runs */ }
            // Auth accounting is target state, even when this caller was cancelled/deleted.
            if (status == 401 || status == 403) {
                rejectOrigin(origin);
                return new Reply(status, Reason.REJECTED, null, null, null);
            }
            String identity = response.header("X-CPA-SERVER-ID");
            // Settle target auth on positive identity even if this caller is cancelled/stale afterwards.
            proof.identityConfirmed = serverId.equals(identity) && uuid(identity);
            stop = stopped(cancel);
            if (stop != null) return failure(write(operation) && mutationStarted ? Reason.AMBIGUOUS_WRITE : stop);
            if (status >= 300 && status < 400) return new Reply(status, write(operation) ? Reason.AMBIGUOUS_WRITE : Reason.REDIRECT, null, null, null);
            if (!proof.identityConfirmed) return new Reply(status, write(operation) ? Reason.AMBIGUOUS_WRITE : Reason.WRONG_IDENTITY, null, null, null);
            String actualEtag = response.header("ETag");
            if (!validEtag(actualEtag)) actualEtag = null;
            ResponseBody responseBody = response.body();
            byte[] bytes = responseBody == null ? new byte[0] : read(responseBody.byteStream(), responseBody.contentLength());
            stop = stopped(cancel);
            if (stop != null) return failure(write(operation) ? Reason.AMBIGUOUS_WRITE : stop);
            Object parsed;
            try {
                String json = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                        .decode(java.nio.ByteBuffer.wrap(bytes)).toString();
                new JsonCheck(json).check();
                JSONTokener tokener = new JSONTokener(json);
                parsed = tokener.nextValue();
                if (tokener.nextClean() != 0) return new Reply(status, write(operation) ? Reason.AMBIGUOUS_WRITE : Reason.MALFORMED, null, null, null);
            } catch (Exception e) { return new Reply(status, write(operation) && status == 200 ? Reason.AMBIGUOUS_WRITE : Reason.MALFORMED, null, null, null); }
            if (status != 200) {
                Reason reason = error(status, parsed);
                return new Reply(status, write(operation) && reason == Reason.HTTP_ERROR ? Reason.AMBIGUOUS_WRITE : reason, actualEtag, null, null);
            }
            if (actualEtag == null) return new Reply(status, write(operation) ? Reason.AMBIGUOUS_WRITE : Reason.MALFORMED, null, null, null);
            if (configRead(operation)) {
                if (!(parsed instanceof JSONObject)) return failure(Reason.MALFORMED);
                JSONObject root = (JSONObject) parsed;
                if (!supportedVersion(root.opt("config-version"))) return new Reply(status, Reason.MALFORMED, null, null, null);
                JSONObject server = root.optJSONObject("server");
                if (server == null || !serverId.equals(server.opt("server-id"))) return failure(Reason.WRONG_IDENTITY);
                // Only authenticated allowlisted metadata survives; config is never retained in Reply.
                String version = response.header("X-CPA-VERSION");
                if (version == null || !version.matches("[A-Za-z0-9.+_-]{1,64}")) version = "unknown";
                boolean plugin = "true".equalsIgnoreCase(response.header("X-CPA-SUPPORT-PLUGIN"));
                CpaProviderOverview providers = null;
                CpaProviderGroups groups = null;
                CpaSettings settings = null;
                if (operation == 3 || operation == 4 || operation == 6) {
                    try {
                        if (operation == 3) providers = CpaProviderOverview.fromConfig(root);
                        else if (operation == 4) groups = CpaProviderGroups.fromConfig(root, family);
                        else settings = CpaSettings.fromConfig(root);
                    } catch (CpaProviderOverview.Failure failure) {
                        return failure(failure.reason == CpaProviderOverview.Reason.TOO_LARGE ? Reason.TOO_LARGE : Reason.MALFORMED);
                    }
                }
                return new Reply(status, Reason.OK, actualEtag, new Metadata(serverId, version, plugin), null, providers, groups, settings);
            }
            if (operation == 1) {
                if (!(parsed instanceof JSONArray)) return failure(Reason.MALFORMED);
                JSONArray values = (JSONArray) parsed; if (values.length() > 256) return failure(Reason.TOO_LARGE);
                List<String> keys = new ArrayList<>();
                for (int i = 0; i < values.length(); i++) {
                    Object value = values.opt(i);
                    if (!(value instanceof String) || ((String) value).isEmpty() || ((String) value).length() > 4096)
                        return failure(Reason.MALFORMED);
                    keys.add((String) value);
                }
                return new Reply(status, Reason.OK, actualEtag, null, keys);
            }
            if (!(parsed instanceof JSONObject)) return new Reply(status, Reason.AMBIGUOUS_WRITE, actualEtag, null, null);
            JSONObject ack = (JSONObject) parsed;
            if (!"ok".equals(ack.opt("status")) || !supportedVersion(ack.opt("config-version"))
                    || !serverId.equals(ack.opt("server-id")))
                return new Reply(status, Reason.AMBIGUOUS_WRITE, actualEtag, null, null);
            return new Reply(status, Reason.PERSISTED_RUNTIME_UNVERIFIED, actualEtag, null, null);
        } catch (TooLarge e) { return failure(write(operation) && mutationStarted ? Reason.AMBIGUOUS_WRITE : Reason.TOO_LARGE); }
        catch (InterruptedIOException e) {
            Reason stop = stopped(cancel);
            return failure(write(operation) && mutationStarted ? Reason.AMBIGUOUS_WRITE : stop != null ? stop : Reason.TIMEOUT);
        }
        catch (Exception e) {
            Reason stop = stopped(cancel);
            return failure(write(operation) && mutationStarted ? Reason.AMBIGUOUS_WRITE : stop != null ? stop : Reason.IO);
        } finally {
            if (call != null) { cancel.detach(call); call.cancel(); }
            if (response != null) response.close();
        }
    }
    /** org.json is deliberately lenient; validate strict JSON/depth before its recursive parser. */
    private static final class JsonCheck {
        final String s; int at;
        JsonCheck(String s) { this.s = s; }
        void check() { value(0); space(); if (at != s.length()) bad(); }
        void space() { while (at < s.length() && " \t\r\n".indexOf(s.charAt(at)) >= 0) at++; }
        boolean take(char c) { space(); if (at < s.length() && s.charAt(at) == c) { at++; return true; } return false; }
        void need(char c) { if (!take(c)) bad(); }
        void value(int depth) {
            if (depth > 48) bad();
            space(); if (at == s.length()) bad();
            char c = s.charAt(at);
            if (c == '{') {
                at++; if (take('}')) return;
                do { space(); string(); need(':'); value(depth + 1); } while (take(','));
                need('}');
            } else if (c == '[') {
                at++; if (take(']')) return;
                do { value(depth + 1); } while (take(',')); need(']');
            } else if (c == '"') string();
            else if (c == 't') literal("true");
            else if (c == 'f') literal("false");
            else if (c == 'n') literal("null");
            else {
                if (c == '-') at++;
                if (at == s.length()) bad();
                if (s.charAt(at) == '0') at++; else digits();
                if (at < s.length() && s.charAt(at) == '.') { at++; digits(); }
                if (at < s.length() && (s.charAt(at) == 'e' || s.charAt(at) == 'E')) {
                    at++; if (at < s.length() && (s.charAt(at) == '+' || s.charAt(at) == '-')) at++; digits();
                }
            }
        }
        void digits() { int start = at; while (at < s.length() && s.charAt(at) >= '0' && s.charAt(at) <= '9') at++; if (at == start) bad(); }
        void literal(String value) { if (!s.startsWith(value, at)) bad(); at += value.length(); }
        void string() {
            if (at == s.length() || s.charAt(at++) != '"') bad();
            while (at < s.length()) {
                char c = s.charAt(at++); if (c == '"') return; if (c < 32) bad();
                if (c == '\\') {
                    if (at == s.length()) bad(); c = s.charAt(at++);
                    if (c == 'u') {
                        for (int i = 0; i < 4; i++) {
                            if (at == s.length() || Character.digit(s.charAt(at++), 16) < 0) bad();
                        }
                    } else if ("\"\\/bfnrt".indexOf(c) < 0) bad();
                }
            }
            bad();
        }
        void bad() { throw new IllegalArgumentException("CPA_MALFORMED"); }
    }
    private static final class TooLarge extends IOException { private static final long serialVersionUID = 1; }
    private byte[] read(InputStream stream, long length) throws IOException {
        if (length > limits.responseBytes) { if (stream != null) stream.close(); throw new TooLarge(); }
        if (stream == null) return new byte[0];
        try (InputStream in = stream; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192]; int n;
            while ((n = in.read(buf)) != -1) {
                if (out.size() + n > limits.responseBytes) throw new TooLarge();
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }
    private static Reason error(int status, Object body) {
        String code = body instanceof JSONObject ? ((JSONObject) body).optString("error", "") : "";
        switch (status) {
            case 404: return Reason.NOT_FOUND;
            case 412: return Reason.PRECONDITION_FAILED;
            case 422: return Reason.INVALID_CONFIG;
            case 409: return Reason.CONFIG_CHANGED;
            case 400:
                if ("invalid_json".equals(code)) return Reason.INVALID_JSON;
                if ("invalid_path".equals(code)) return Reason.INVALID_PATH;
                if ("read_only_field".equals(code)) return Reason.READ_ONLY_FIELD;
                if ("invalid_config".equals(code)) return Reason.INVALID_CONFIG;
                return Reason.BAD_INPUT;
            case 500:
                if ("read_failed".equals(code)) return Reason.READ_FAILED;
                if ("write_failed".equals(code)) return Reason.WRITE_FAILED;
                return Reason.HTTP_ERROR;
            default: return Reason.HTTP_ERROR;
        }
    }
    private static boolean supportedVersion(Object value) {
        // JSON integer only: no numeric string, floating-point truncation, boolean or null.
        return (value instanceof Integer || value instanceof Long) && ((Number) value).longValue() == 8L;
    }
    static boolean validEtag(String value) { return value != null && value.matches("\"[0-9a-fA-F]{64}\""); }
    private static Reply failure(Reason reason) { return new Reply(0, reason, null, null, null); }
    @Override public String toString() { return "CpaClient[loopback,private]"; }
}
