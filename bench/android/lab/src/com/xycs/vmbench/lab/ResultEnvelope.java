package com.xycs.vmbench.lab;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * 结果文件的构造与签名（协议 §5.2）。
 *
 * 写入顺序：先 digest 旁文件（UTF-8 文本，≤32 KB，先写），后签名的 JSON（≤4 KB，后写）。云端只看 JSON 是否出现，
 * 所以看到结果时 digest 一定已就位；JSON 里带 digest 的 sha256 / 字符数 / 是否截断，防篡改。
 *
 * JSON 里只有 int / bool / 短 ASCII 字符串（规范化 JSON 禁非 ASCII，所以含中文的文本只能放旁文件）：
 *   v id action session nonce state code queued started finished device{battery_pct,temp_c10,thermal,screen}
 *   metrics{…} digest{sha256,chars,truncated,untrusted} detail scrubbed sig
 * 所有字符串先过 Redactor（清洗 + 脱敏），再过一遍终检 scrub；终检有命中就换成 [REDACTED:kind] 并置 scrubbed=true。
 * 签名 = HMAC(K, "vmlab-res-v1\n" + canonical(去掉 sig 的对象))，并回显命令的 nonce，把结果绑到那条命令上。
 * 输出文件用 Canon 的规范化字节写（紧凑、键排序），vmlab.py 的严格解析器能直接读。
 */
public final class ResultEnvelope {
    public static final int MAX_JSON_BYTES = 4096;
    public static final int MAX_DIGEST_BYTES = 32768;
    /** 进 Redactor 的最大字符数（最终输出才 32 KB；输入越大脱敏越慢，手机上最坏会按秒计，所以不留太宽）。 */
    public static final int MAX_DIGEST_INPUT_CHARS = 65536;
    public static final int MAX_DETAIL = 512;
    public static final int MAX_METRIC_STR = 64;
    public static final int MAX_METRICS = 24;
    public static final Set<String> STATES = Collections.unmodifiableSet(new HashSet<String>(Arrays.asList(
            "done", "failed", "timeout", "cancelled", "interrupted", "rejected", "expired", "blocked", "engine_died")));
    /** 结果 JSON 允许出现的顶层键（快照测试用）。 */
    public static final Set<String> TOP_KEYS = Collections.unmodifiableSet(new HashSet<String>(Arrays.asList(
            "v", "id", "action", "session", "nonce", "state", "code", "queued", "started", "finished", "device", "metrics",
            "digest", "detail", "scrubbed", "sig")));

    static final Pattern CODE_RE = Pattern.compile("[a-z0-9_.:-]{1,32}");
    /** 结果文件被抢先创建时依次尝试的后缀（原路径、.r1、.r2），最多 3 次。 */
    public static final String[] RESULT_SUFFIXES = {"", ".r1", ".r2"};
    private static final Pattern METRIC_KEY_RE = Pattern.compile("[a-z][a-z0-9_]{0,31}");
    public static final String RESULTS_DIR = "v1/results/";

    /** 构造好的结果：按 {@link #files()} 的顺序写（digest 在前，JSON 在后）。 */
    public static final class Built {
        public final String id;
        public final byte[] json;
        /** 没有 digest 时为 null。 */
        public final byte[] digest;
        public final String digestSha256;
        public final boolean scrubbed;
        public final boolean digestTruncated;

        Built(String id, byte[] json, byte[] digest, String digestSha256, boolean scrubbed, boolean digestTruncated) {
            this.id = id;
            this.json = json;
            this.digest = digest;
            this.digestSha256 = digestSha256;
            this.scrubbed = scrubbed;
            this.digestTruncated = digestTruncated;
        }

        public String jsonPath() {
            return jsonPath("");
        }

        public String digestPath() {
            return digestPath("");
        }

        /** suffix 是 "" 或 ".r1" / ".r2"：结果文件被别人抢先创建时的改写路径（digest 与 JSON 用同一个后缀）。 */
        public String jsonPath(String suffix) {
            return RESULTS_DIR + id + suffix + ".json";
        }

        public String digestPath(String suffix) {
            return RESULTS_DIR + id + suffix + ".digest.txt";
        }

        /** 写入顺序：{路径, 内容} 对，digest 在前。 */
        public List<Object[]> files() {
            return files("");
        }

        public List<Object[]> files(String suffix) {
            List<Object[]> l = new ArrayList<Object[]>();
            if (digest != null) l.add(new Object[] {digestPath(suffix), digest});
            l.add(new Object[] {jsonPath(suffix), json});
            return l;
        }
    }

    private ResultEnvelope() {}

    public static final class Builder {
        private final byte[] key;
        private final Redactor red;
        private String id = "", action = "", session = "", nonce = "", state = "failed", code = "error", detail = "";
        private long queued, started, finished;
        private boolean hasDevice;
        private int batt, tempC10, thermal;
        private String screen = "?";
        private final Map<String, Object> metrics = new TreeMap<String, Object>();
        private String digestText;

        /** 会把 K 登记进 redactor（K 的任何写法都不许出现在结果里）。 */
        public Builder(byte[] key, Redactor redactor) {
            if (key == null || key.length != Hmac.KEY_BYTES) throw new IllegalArgumentException("密钥必须是 32 字节");
            this.key = key.clone();
            this.red = redactor;
            redactor.addKey(key);
        }

        public Builder id(String s) { this.id = s; return this; }
        public Builder action(String s) { this.action = s; return this; }
        public Builder session(String s) { this.session = s; return this; }
        public Builder nonce(String s) { this.nonce = s; return this; }
        public Builder state(String s) { this.state = s; return this; }
        public Builder code(String s) { this.code = s; return this; }
        public Builder detail(String s) { this.detail = s == null ? "" : s; return this; }

        public Builder times(long queued, long started, long finished) {
            this.queued = queued;
            this.started = started;
            this.finished = finished;
            return this;
        }

        public Builder device(int batteryPct, int tempC10, int thermal, String screen) {
            this.hasDevice = true;
            this.batt = batteryPct;
            this.tempC10 = tempC10;
            this.thermal = thermal;
            this.screen = screen;
            return this;
        }

        public Builder metric(String k, int v) {
            putMetric(k, Integer.valueOf(v));
            return this;
        }

        public Builder metric(String k, boolean v) {
            putMetric(k, Boolean.valueOf(v));
            return this;
        }

        public Builder metric(String k, String v) {
            putMetric(k, v);
            return this;
        }

        private void putMetric(String k, Object v) {
            if (!METRIC_KEY_RE.matcher(k).matches() || "dropped".equals(k)) throw new IllegalArgumentException("metrics 键不合法: " + k);
            if (metrics.size() >= MAX_METRICS && !metrics.containsKey(k)) throw new IllegalArgumentException("metrics 超过 " + MAX_METRICS + " 项");
            metrics.put(k, v);
        }

        /** 回写被拒绝的命令：填 id/action/nonce/session/state/code/detail。 */
        public Builder forReject(CommandVerifier.Reject r) {
            return id(r.id).action(r.action).nonce(r.nonce).session(r.session).state(r.state).code(r.code).detail(r.detail);
        }

        /** 文本旁文件（LogDigest 等）。传 null 表示没有；传空串也会生成（sha256 是空串的）。 */
        public Builder digestText(String s) {
            this.digestText = s;
            return this;
        }

        public Built build() {
            if (!ActionRegistry.ID_RE.matcher(id).matches()) throw new IllegalArgumentException("id 格式不对");
            if (!STATES.contains(state)) throw new IllegalArgumentException("未知 state: " + state);
            if (!CODE_RE.matcher(code).matches()) throw new IllegalArgumentException("code 格式不对: " + code);
            boolean[] scrubbed = {false};
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("v", Integer.valueOf(1));
            m.put("id", id);
            m.put("action", ActionRegistry.NAME_RE.matcher(action).matches() ? action : "");
            m.put("session", CommandVerifier.SESSION_RE.matcher(session).matches() || "*".equals(session) ? session : "");
            m.put("nonce", CommandVerifier.NONCE_RE.matcher(nonce).matches() ? nonce : "");
            m.put("state", state);
            m.put("code", code);
            m.put("queued", Integer.valueOf(clampInt(queued)));
            m.put("started", Integer.valueOf(clampInt(started)));
            m.put("finished", Integer.valueOf(clampInt(finished)));
            if (hasDevice) {
                Map<String, Object> d = new LinkedHashMap<String, Object>();
                d.put("battery_pct", Integer.valueOf(Math.max(0, Math.min(100, batt))));
                d.put("temp_c10", Integer.valueOf(Math.max(-1000, Math.min(2000, tempC10))));
                d.put("thermal", Integer.valueOf(Math.max(0, Math.min(7, thermal))));
                d.put("screen", asciiField(screen, 8, scrubbed));
                m.put("device", d);
            }
            TreeMap<String, Object> met = new TreeMap<String, Object>();
            for (Map.Entry<String, Object> e : metrics.entrySet()) {
                Object v = e.getValue();
                met.put(e.getKey(), v instanceof String ? asciiField((String) v, MAX_METRIC_STR, scrubbed) : v);
            }
            String det = asciiField(detail, MAX_DETAIL, scrubbed);

            byte[] digestBytes = null;
            String sha = null;
            boolean truncated = false;
            if (digestText != null) {
                String t = digestText.length() > MAX_DIGEST_INPUT_CHARS ? digestText.substring(0, MAX_DIGEST_INPUT_CHARS) : digestText;
                truncated = t.length() < digestText.length();
                Redactor.Out r1 = red.redact(t);
                Redactor.Out r2 = red.scrub(r1.text);        // 终检
                if (r2.hits > 0) scrubbed[0] = true;
                String text = r2.text;
                byte[] b = text.getBytes(StandardCharsets.UTF_8);
                if (b.length > MAX_DIGEST_BYTES) {
                    truncated = true;
                    text = cutUtf8(text, MAX_DIGEST_BYTES);
                    b = text.getBytes(StandardCharsets.UTF_8);
                }
                digestBytes = b;
                sha = sha256Hex(b);
                Map<String, Object> dg = new LinkedHashMap<String, Object>();
                dg.put("sha256", sha);
                dg.put("chars", Integer.valueOf(text.codePointCount(0, text.length())));
                dg.put("truncated", Boolean.valueOf(truncated));
                dg.put("untrusted", Boolean.TRUE);
                m.put("digest", dg);
            }
            m.put("scrubbed", Boolean.valueOf(scrubbed[0]));

            // 大小上限：先丢 detail，再从后往前丢 metrics，丢了几项记在 metrics.dropped
            m.put("metrics", met);
            m.put("detail", det);
            byte[] json = sign(m);
            if (json.length > MAX_JSON_BYTES) {
                m.put("detail", "");
                json = sign(m);
            }
            int dropped = 0;
            while (json.length > MAX_JSON_BYTES && !(met.isEmpty() || (met.size() == 1 && met.containsKey("dropped")))) {
                met.remove("dropped");
                met.remove(met.lastKey());
                met.put("dropped", Integer.valueOf(++dropped));
                json = sign(m);
            }
            if (json.length > MAX_JSON_BYTES) throw new IllegalStateException("结果 JSON 超过 " + MAX_JSON_BYTES + " 字节");
            return new Built(id, json, digestBytes, sha, scrubbed[0], truncated);
        }

        private byte[] sign(Map<String, Object> m) {
            Map<String, Object> body = new LinkedHashMap<String, Object>(m);
            body.remove("sig");
            body.put("sig", Hmac.sign(key, Hmac.RES_PREFIX, body));
            return Canon.canonical(body);
        }

        /** 短字符串字段：清洗 + 脱敏 + 终检，再压成可打印 ASCII（非 ASCII 换成 ?）并截断。 */
        private String asciiField(String s, int max, boolean[] scrubbed) {
            Redactor.Out r1 = red.redact(s);
            Redactor.Out r2 = red.scrub(r1.text);
            if (r2.hits > 0) scrubbed[0] = true;
            StringBuilder sb = new StringBuilder();
            String t = r2.text;
            for (int i = 0; i < t.length() && sb.length() < max; i++) {
                char c = t.charAt(i);
                sb.append(c >= 0x20 && c <= 0x7e ? c : (c == '\n' || c == '\t' ? ' ' : '?'));
            }
            return sb.toString();
        }
    }

    private static int clampInt(long v) {
        return (int) Math.max(0, Math.min(Integer.MAX_VALUE, v));
    }

    /** 按 UTF-8 字节数截断，不切断一个码点。 */
    static String cutUtf8(String s, int maxBytes) {
        int bytes = 0, i = 0;
        while (i < s.length()) {
            int cp = s.codePointAt(i);
            int len = cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
            if (bytes + len > maxBytes) break;
            bytes += len;
            i += Character.charCount(cp);
        }
        return s.substring(0, i);
    }

    public static String sha256Hex(byte[] b) {
        try {
            return Hmac.hex(MessageDigest.getInstance("SHA-256").digest(b));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    /** 助手一侧的核对（Java 版，测试用）：解析、验签。失败返回 null。 */
    public static Map<String, Object> parseAndVerify(byte[] key, byte[] json) {
        try {
            Map<String, Object> m = Json.parseObject(json, MAX_JSON_BYTES);
            return Hmac.verify(key, Hmac.RES_PREFIX, m) ? m : null;
        } catch (RuntimeException e) {
            return null;
        }
    }
}
