package dev.mobilecodex;

import org.json.JSONObject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Typed allowlist of scalar core settings (pinned core 4b6f627: config_v8.go 77-121 v8 paths, config.go types).
 * Only listed paths are read or written; nothing else of the secret-bearing config is retained.
 * See notes/ecpa/settings-slice-design.md.
 */
final class CpaSettings {
    enum Kind { BOOLEAN, INTEGER, PROXY_URL }
    enum Setting {
        REQUEST_RETRY("Request retries", "routing/retry/request-retry", Kind.INTEGER),
        MAX_RETRY_CREDENTIALS("Max credentials per retry", "routing/retry/max-retry-credentials", Kind.INTEGER),
        MAX_RETRY_INTERVAL("Max retry interval (seconds)", "routing/retry/max-retry-interval", Kind.INTEGER),
        DISABLE_COOLING("Disable cooldown", "routing/cooldown/disable-cooling", Kind.BOOLEAN),
        SAVE_COOLDOWN_STATUS("Save cooldown status", "routing/cooldown/save-cooldown-status", Kind.BOOLEAN),
        TRANSIENT_ERROR_COOLDOWN("Transient error cooldown (seconds)", "routing/cooldown/transient-error-cooldown-seconds", Kind.INTEGER),
        DEBUG("Debug logging", "observability/logs/debug", Kind.BOOLEAN),
        LOGGING_TO_FILE("Log to file", "observability/logs/logging-to-file", Kind.BOOLEAN),
        LOGS_MAX_TOTAL_SIZE_MB("Max total log size (MB)", "observability/logs/logs-max-total-size-mb", Kind.INTEGER),
        ERROR_LOGS_MAX_FILES("Max error log files", "observability/logs/error-logs-max-files", Kind.INTEGER),
        USAGE_STATISTICS("Usage statistics", "observability/usage/usage-statistics-enabled", Kind.BOOLEAN),
        PROXY_URL("Outbound proxy URL", "requests/proxy-url", Kind.PROXY_URL);
        final String label, path;
        final Kind kind;
        Setting(String label, String path, Kind kind) { this.label = label; this.path = path; this.kind = kind; }
    }
    static final long MAX_INTEGER = 1_000_000L;
    static final int MAX_URL = 2048;
    enum Code { INVALID_INTEGER, NEGATIVE_INTEGER, TOO_LARGE, INVALID_URL, WRONG_KIND }
    static final class Failure extends IllegalArgumentException {
        final Code code;
        Failure(Code code) { super("CPA_SETTING_" + code.name()); this.code = code; }
        @Override public String toString() { return getMessage(); }
    }

    /** null value = absent in the config (core default applies). Values are Boolean, Long or String only. */
    private final Map<Setting, Object> values;
    private CpaSettings(Map<Setting, Object> values) { this.values = Collections.unmodifiableMap(values); }
    boolean present(Setting setting) { return values.get(setting) != null; }
    Object value(Setting setting) { return values.get(setting); }
    /** Display text. The proxy URL may embed credentials, so its userinfo is masked. */
    String display(Setting setting) {
        Object value = values.get(setting);
        if (value == null) return "Core default";
        if (value instanceof Boolean) return ((Boolean) value) ? "On" : "Off";
        if (setting.kind == Kind.PROXY_URL) return ((String) value).isEmpty() ? "None" : maskUserInfo((String) value);
        return String.valueOf(value);
    }
    @Override public String toString() { return "CpaSettings[" + values.size() + " allowlisted]"; }

    /** Extract allowlisted scalars from an identity-checked full config. A wrong type is MALFORMED, never coerced. */
    static CpaSettings fromConfig(JSONObject root) {
        if (root == null) throw new CpaProviderOverview.Failure(CpaProviderOverview.Reason.MALFORMED);
        EnumMap<Setting, Object> out = new EnumMap<>(Setting.class);
        for (Setting setting : Setting.values()) {
            Object node = root;
            for (String part : setting.path.split("/")) {
                if (!(node instanceof JSONObject)) { node = null; break; }
                JSONObject object = (JSONObject) node;
                node = object.has(part) ? object.opt(part) : null;
            }
            if (node == null || node == JSONObject.NULL) { out.put(setting, null); continue; }
            switch (setting.kind) {
                case BOOLEAN:
                    if (!(node instanceof Boolean)) throw new CpaProviderOverview.Failure(CpaProviderOverview.Reason.MALFORMED);
                    out.put(setting, node); break;
                case INTEGER:
                    if (!(node instanceof Integer || node instanceof Long)) throw new CpaProviderOverview.Failure(CpaProviderOverview.Reason.MALFORMED);
                    out.put(setting, ((Number) node).longValue()); break;
                default:
                    if (!(node instanceof String) || ((String) node).length() > MAX_URL) throw new CpaProviderOverview.Failure(CpaProviderOverview.Reason.MALFORMED);
                    out.put(setting, node);
            }
        }
        return new CpaSettings(out);
    }

    /** One validated scalar write: exact path + JSON body. */
    static final class Change {
        final Setting setting;
        private final String json;
        private Change(Setting setting, String json) { this.setting = setting; this.json = json; }
        byte[] body() { return json.getBytes(java.nio.charset.StandardCharsets.UTF_8); }
        @Override public String toString() { return "CpaSettingChange[" + setting.name() + "]"; }
    }
    static Change bool(Setting setting, boolean value) {
        if (setting == null || setting.kind != Kind.BOOLEAN) throw new Failure(Code.WRONG_KIND);
        return new Change(setting, value ? "true" : "false");
    }
    static Change integer(Setting setting, String raw) {
        if (setting == null || setting.kind != Kind.INTEGER) throw new Failure(Code.WRONG_KIND);
        String text = raw == null ? "" : raw.trim();
        if (text.startsWith("-")) throw new Failure(Code.NEGATIVE_INTEGER);
        if (text.isEmpty() || !text.matches("[0-9]+")) throw new Failure(Code.INVALID_INTEGER); // non-digits first, whatever the length
        if (text.length() > 7) throw new Failure(Code.TOO_LARGE);
        long value = Long.parseLong(text);
        if (value > MAX_INTEGER) throw new Failure(Code.TOO_LARGE);
        return new Change(setting, Long.toString(value));
    }
    /** Blank = no proxy (empty string, the core's default). Allowed schemes: http, https, socks5, socks5h. */
    static Change proxy(Setting setting, String raw) {
        if (setting == null || setting.kind != Kind.PROXY_URL) throw new Failure(Code.WRONG_KIND);
        String text = raw == null ? "" : raw.trim();
        if (!text.isEmpty()) {
            if (text.length() > MAX_URL || text.indexOf(' ') >= 0) throw new Failure(Code.INVALID_URL);
            for (int i = 0; i < text.length(); i++) if (Character.isISOControl(text.charAt(i))) throw new Failure(Code.INVALID_URL);
            String lower = text.toLowerCase(Locale.ROOT);
            int scheme = lower.indexOf("://");
            String name = scheme < 0 ? "" : lower.substring(0, scheme);
            if (!(name.equals("http") || name.equals("https") || name.equals("socks5") || name.equals("socks5h"))
                    || text.length() <= scheme + 3) throw new Failure(Code.INVALID_URL);
        }
        return new Change(setting, JSONObject.quote(text));
    }
    static String maskUserInfo(String url) {
        int scheme = url.indexOf("://");
        if (scheme < 0) return url;
        int at = url.indexOf('@', scheme + 3);
        int slash = url.indexOf('/', scheme + 3);
        if (at < 0 || (slash >= 0 && at > slash)) return url;
        return url.substring(0, scheme + 3) + "••••@" + url.substring(at + 1);
    }
    static List<Setting> all() {
        List<Setting> list = new ArrayList<>();
        Collections.addAll(list, Setting.values());
        return Collections.unmodifiableList(list);
    }
}
