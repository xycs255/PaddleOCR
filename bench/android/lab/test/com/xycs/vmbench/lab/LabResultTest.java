package com.xycs.vmbench.lab;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ResultEnvelope：签名、字段白名单快照、大小上限（JSON 4 KB / digest 32 KB）、digest 旁文件的写入顺序与 sha256（含中文往返）、
 * 回显 nonce、脱敏与 scrubbed 标记、非法输入。另外把 Java 产出的结果/命令写到 -Dlab.work/xlang/，
 * 由 check-lab.sh 再交给 tools/lab_check_xlang.py 用 Python 一侧验签、验 digest（跨语言核对）。
 */
public final class LabResultTest {
    static final LabTestKit t = new LabTestKit("LabResultTest");
    static final byte[] KEY = LabTestKit.KEY;
    static final String ID = "20261215T031500Z-a3f9c1";
    static final String NONCE = "00112233445566778899aabbccddeeff";

    static ResultEnvelope.Builder base(Redactor red) {
        return new ResultEnvelope.Builder(KEY, red).id(ID).action("vm.boot").session("s-7f3a9c").nonce(NONCE).state("done").code("ok")
                .times(1797304505L, 1797304512L, 1797304655L);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> m(Object o) {
        return (Map<String, Object>) o;
    }

    static String sha(byte[] b) throws Exception {
        return Hmac.hex(MessageDigest.getInstance("SHA-256").digest(b));
    }

    static String str(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }

    public static void main(String[] args) throws Exception {
        Redactor red = new Redactor();
        basic(red);
        digestTests(red);
        sizeTests(red);
        redactionTests();
        scrubbedFlag();
        invalidInputs(red);
        rejectResult(red);
        writeCross(red);
        t.done();
    }

    static void basic(Redactor red) throws Exception {
        ResultEnvelope.Built b = base(red).device(81, 372, 0, "on").metric("boot_ms", 41200).metric("stage", 9).metric("ok", true).metric("note", "fast")
                .detail("all good").digestText("G0 PASS gate=ok\n虚拟机已启动，耗时 41 秒\n").build();
        Map<String, Object> m = ResultEnvelope.parseAndVerify(KEY, b.json);
        t.check("签名通过且能被严格解析", m != null);
        if (m == null) return;
        t.eq("v", 1, m.get("v"));
        t.eq("id", ID, m.get("id"));
        t.eq("action", "vm.boot", m.get("action"));
        t.eq("session", "s-7f3a9c", m.get("session"));
        t.eq("nonce 回显", NONCE, m.get("nonce"));
        t.eq("state", "done", m.get("state"));
        t.eq("code", "ok", m.get("code"));
        t.eq("queued", 1797304505, m.get("queued"));
        t.eq("started", 1797304512, m.get("started"));
        t.eq("finished", 1797304655, m.get("finished"));
        t.eq("device.battery_pct", 81, m(m.get("device")).get("battery_pct"));
        t.eq("device.temp_c10", 372, m(m.get("device")).get("temp_c10"));
        t.eq("device.screen", "on", m(m.get("device")).get("screen"));
        t.eq("metrics.boot_ms", 41200, m(m.get("metrics")).get("boot_ms"));
        t.eq("metrics.ok", Boolean.TRUE, m(m.get("metrics")).get("ok"));
        t.eq("metrics.note", "fast", m(m.get("metrics")).get("note"));
        t.eq("detail", "all good", m.get("detail"));
        t.eq("scrubbed", Boolean.FALSE, m.get("scrubbed"));
        // 顶层字段快照
        t.eq("顶层字段快照", new HashSet<String>(Arrays.asList("v", "id", "action", "session", "nonce", "state", "code", "queued", "started", "finished",
                "device", "metrics", "digest", "detail", "scrubbed", "sig")), m.keySet());
        t.check("顶层字段都在白名单里", ResultEnvelope.TOP_KEYS.containsAll(m.keySet()));
        t.eq("digest 字段快照", new HashSet<String>(Arrays.asList("sha256", "chars", "truncated", "untrusted")), m(m.get("digest")).keySet());
        t.eq("device 字段快照", new HashSet<String>(Arrays.asList("battery_pct", "temp_c10", "thermal", "screen")), m(m.get("device")).keySet());
        // JSON 里没有 float/null/非 ASCII：严格解析通过就是证据；再核对规范化往返
        t.eq("JSON 就是规范化字节", new String(Canon.canonical(m), StandardCharsets.US_ASCII), new String(b.json, StandardCharsets.US_ASCII));
        t.check("JSON ≤ 4096 字节", b.json.length <= 4096);
        // digest 旁文件
        t.check("有 digest", b.digest != null);
        t.eq("digest.sha256 与旁文件字节一致", sha(b.digest), m(m.get("digest")).get("sha256"));
        t.eq("digestSha256 getter", sha(b.digest), b.digestSha256);
        String text = str(b.digest);
        t.check("digest 里的中文原样（UTF-8）", text.contains("虚拟机已启动，耗时 41 秒"));
        t.eq("chars 是码点数", text.codePointCount(0, text.length()), m(m.get("digest")).get("chars"));
        t.eq("truncated=false", Boolean.FALSE, m(m.get("digest")).get("truncated"));
        t.eq("untrusted=true", Boolean.TRUE, m(m.get("digest")).get("untrusted"));
        // 写入顺序和路径
        List<Object[]> files = b.files();
        t.eq("文件数", 2, files.size());
        t.eq("先写 digest", "v1/results/" + ID + ".digest.txt", files.get(0)[0]);
        t.eq("后写 JSON", "v1/results/" + ID + ".json", files.get(1)[0]);
        t.check("路径方法", b.jsonPath().equals(files.get(1)[0]) && b.digestPath().equals(files.get(0)[0]));
        // 签名绑定每一个字段
        t.check("用命令前缀验不过（不能拿结果冒充命令）", !Hmac.verify(KEY, Hmac.CMD_PREFIX, Json.parseObject(b.json)));
        byte[] other = KEY.clone();
        other[5] ^= 1;
        t.check("别的密钥验不过", ResultEnvelope.parseAndVerify(other, b.json) == null);
        String js = new String(b.json, StandardCharsets.US_ASCII);
        String[] mutations = {js.replace("\"state\":\"done\"", "\"state\":\"failed\""), js.replace(NONCE, "ffffffffffffffffffffffffffffffff"),
                js.replace("\"boot_ms\":41200", "\"boot_ms\":41201"), js.replace(ID, "20261215T031500Z-a3f9c2"), js.replace("\"scrubbed\":false", "\"scrubbed\":true"),
                js.replace("\"untrusted\":true", "\"untrusted\":false"), js.replace("\"chars\":" + m(m.get("digest")).get("chars"), "\"chars\":1")};
        for (int i = 0; i < mutations.length; i++) {
            t.check("改动第 " + i + " 处后验签失败", !mutations[i].equals(js) && ResultEnvelope.parseAndVerify(KEY, mutations[i].getBytes(StandardCharsets.US_ASCII)) == null);
        }
        // 没有 digest、没有 device
        ResultEnvelope.Built nb = base(red).build();
        Map<String, Object> nm = ResultEnvelope.parseAndVerify(KEY, nb.json);
        t.check("无 digest 时没有 digest 键和旁文件", nm != null && !nm.containsKey("digest") && nb.digest == null && nb.files().size() == 1);
        t.check("无 device 时没有 device 键", nm != null && !nm.containsKey("device"));
        t.eq("无 metrics 时是空对象", 0, nm == null ? -1 : m(nm.get("metrics")).size());
        // 全部状态
        for (String s : ResultEnvelope.STATES) {
            ResultEnvelope.Built x = base(red).state(s).code("c_" + s.substring(0, 3)).build();
            t.check("state=" + s + " 可构造且验签通过", ResultEnvelope.parseAndVerify(KEY, x.json) != null);
        }
        t.eq("state 集合", new HashSet<String>(Arrays.asList("done", "failed", "timeout", "cancelled", "interrupted", "rejected", "expired", "blocked", "engine_died")), ResultEnvelope.STATES);
        // 数值夹取
        ResultEnvelope.Built c = base(red).times(-5, Long.MAX_VALUE, 3).device(250, 99999, 99, "on").build();
        Map<String, Object> cm = ResultEnvelope.parseAndVerify(KEY, c.json);
        t.check("时间戳夹进 int32 非负区间", cm != null && (Integer) cm.get("queued") == 0 && (Integer) cm.get("started") == Integer.MAX_VALUE);
        t.check("设备数值夹取", cm != null && (Integer) m(cm.get("device")).get("battery_pct") == 100 && (Integer) m(cm.get("device")).get("temp_c10") == 2000
                && (Integer) m(cm.get("device")).get("thermal") == 7);
    }

    static void digestTests(Redactor red) throws Exception {
        // 空 digest：有旁文件，sha256 是空串的
        ResultEnvelope.Built e = base(red).digestText("").build();
        Map<String, Object> em = ResultEnvelope.parseAndVerify(KEY, e.json);
        t.eq("空 digest 的 sha256", "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", em == null ? null : m(em.get("digest")).get("sha256"));
        t.eq("空 digest chars", 0, em == null ? -1 : m(em.get("digest")).get("chars"));
        t.check("空 digest 也有旁文件（0 字节）", e.digest != null && e.digest.length == 0);
        // 刚好 32768 字节 ASCII：不截断
        String exact = repeat("a", ResultEnvelope.MAX_DIGEST_BYTES);
        ResultEnvelope.Built x = base(red).digestText(exact).build();
        t.check("32768 字节不截断", x.digest.length == 32768 && !x.digestTruncated);
        // 超出：截断
        ResultEnvelope.Built y = base(red).digestText(exact + "b").build();
        Map<String, Object> ym = ResultEnvelope.parseAndVerify(KEY, y.json);
        t.check("32769 字节截断到 32768", y.digest.length == 32768 && y.digestTruncated && ym != null && Boolean.TRUE.equals(m(ym.get("digest")).get("truncated")));
        t.eq("截断后 sha256 对着截断后的字节", sha(y.digest), ym == null ? null : m(ym.get("digest")).get("sha256"));
        // 中文：按字节截，不切断字符
        StringBuilder zh = new StringBuilder();
        for (int i = 0; i < 20000; i++) zh.append("汉");
        ResultEnvelope.Built z = base(red).digestText(zh.toString()).build();
        t.check("中文 20000 字（60000 字节）被截断", z.digestTruncated && z.digest.length <= 32768 && z.digest.length > 32768 - 3);
        t.check("中文截断后仍是合法 UTF-8", strictUtf8(z.digest));
        t.eq("中文截断后码点数 = 字节数 / 3", z.digest.length / 3, str(z.digest).codePointCount(0, str(z.digest).length()));
        Map<String, Object> zm = ResultEnvelope.parseAndVerify(KEY, z.json);
        t.eq("中文 chars", z.digest.length / 3, zm == null ? -1 : m(zm.get("digest")).get("chars"));
        t.eq("中文 sha256 往返", sha(z.digest), zm == null ? null : m(zm.get("digest")).get("sha256"));
        // 增补平面字符（4 字节）也不被切断
        StringBuilder em4 = new StringBuilder();
        for (int i = 0; i < 9000; i++) em4.append("😀");
        ResultEnvelope.Built em4b = base(red).digestText(em4.toString()).build();
        t.check("4 字节字符截断后合法 UTF-8 且 ≤ 32768", strictUtf8(em4b.digest) && em4b.digest.length <= 32768 && em4b.digest.length % 4 == 0);
        // 输入超长（>256K 字符）：先截输入，标记 truncated
        ResultEnvelope.Built big = base(red).digestText(repeat("x", ResultEnvelope.MAX_DIGEST_INPUT_CHARS + 10)).build();
        t.check("超长输入也能处理", big.digestTruncated && big.digest.length == 32768);
        // 清洗：隐形字符、ANSI 不进旁文件
        ResultEnvelope.Built v = base(red).digestText("a​b‮c \u001b[31mred\u001b[0m 󠁁x").build();
        t.eq("digest 内容被清洗", "abc red x", str(v.digest));
        // 多行文本里的敏感串
        ResultEnvelope.Built s = base(red).digestText("peer 203.0.113.9\nmail a@b.cc\nG0 PASS gate=ok\nfp_hash=3f2a9c7e1b4d8a60\n").build();
        t.eq("digest 脱敏且保留诊断行", "peer <IP>\nmail <EMAIL>\nG0 PASS gate=ok\nfp_hash=3f2a9c7e1b4d8a60\n", str(s.digest));
        // 同一份输入同样的 sha256（确定性）
        t.eq("确定性", base(red).digestText("同样的文本").build().digestSha256, base(red).digestText("同样的文本").build().digestSha256);
    }

    static boolean strictUtf8(byte[] b) {
        try {
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(b));
            return true;
        } catch (CharacterCodingException e) {
            return false;
        }
    }

    static String repeat(String s, int n) {
        StringBuilder sb = new StringBuilder(s.length() * n);
        for (int i = 0; i < n; i++) sb.append(s);
        return sb.toString();
    }

    static void sizeTests(Redactor red) throws Exception {
        // 全是需要转义的字符：规范化后体积翻倍，会超 4096，要靠丢 detail / metrics 压回去
        String quotes = repeat("\"", 600), slashes = repeat("\\", 64);
        ResultEnvelope.Builder b = base(red).device(50, 300, 0, "on").detail(quotes);
        for (int i = 0; i < ResultEnvelope.MAX_METRICS; i++) b.metric(String.format("m%02d_%s", i, repeat("k", 20)), slashes);
        ResultEnvelope.Built r = b.build();
        t.check("超大内容也压进 4096 字节", r.json.length <= ResultEnvelope.MAX_JSON_BYTES);
        Map<String, Object> m = ResultEnvelope.parseAndVerify(KEY, r.json);
        t.check("压缩后仍然验签通过", m != null);
        if (m != null) {
            t.eq("先丢了 detail", "", m.get("detail"));
            Map<String, Object> met = m(m.get("metrics"));
            t.check("丢了的 metrics 数记在 dropped 里", met.get("dropped") instanceof Integer && (Integer) met.get("dropped") > 0);
            int kept = met.size() - 1;
            t.eq("保留 + 丢弃 = 24", ResultEnvelope.MAX_METRICS, kept + (Integer) met.get("dropped"));
            t.check("保留下来的是字典序靠前的", met.containsKey("m00_" + repeat("k", 20)));
        }
        // 内容不大就不丢
        ResultEnvelope.Built small = base(red).detail("x").metric("a", 1).build();
        Map<String, Object> sm = ResultEnvelope.parseAndVerify(KEY, small.json);
        t.check("不超就不丢", sm != null && "x".equals(sm.get("detail")) && !m(sm.get("metrics")).containsKey("dropped"));
        // detail 512 上限、metric 字符串 64 上限
        ResultEnvelope.Built l = base(red).detail(repeat("d", 2000)).metric("s", repeat("e", 500)).build();
        Map<String, Object> lm = ResultEnvelope.parseAndVerify(KEY, l.json);
        t.check("detail 截到 512", lm != null && ((String) lm.get("detail")).length() == 512);
        t.check("metric 字符串截到 64", lm != null && ((String) m(lm.get("metrics")).get("s")).length() == 64);
        // metrics 项数上限
        ResultEnvelope.Builder many = base(red);
        for (int i = 0; i < ResultEnvelope.MAX_METRICS; i++) many.metric("k" + i, i);
        boolean threw = false;
        try {
            many.metric("overflow", 1);
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        t.check("第 25 个 metric 被拒", threw);
        many.metric("k0", 99);       // 覆盖已有的不算新增
        t.check("覆盖已有 metric 不受项数限制", many.build().json.length > 0);
    }

    static void redactionTests() throws Exception {
        byte[] key = new byte[32];
        new java.util.Random(7).nextBytes(key);
        Redactor red = new Redactor();
        String kb = Base64.getUrlEncoder().withoutPadding().encodeToString(key);
        ResultEnvelope.Builder b = new ResultEnvelope.Builder(key, red).id(ID).action("log.tail").session("s-7f3a9c").nonce(NONCE).state("done").code("ok")
                .detail("peer 203.0.113.9 key " + kb + " mail a@b.cc 虚拟机")
                .metric("who", "root@10.1.2.3 github_pat_AAAAAAAAAAAAAAAA").metric("fine", "G0 PASS")
                .digestText("token ghp_abcdefghijklmnopqrstuvwxyz0123456789\nkey " + kb.substring(3, 30) + "\nhttps://evil.example.com/x\n");
        ResultEnvelope.Built r = b.build();
        String all = new String(r.json, StandardCharsets.US_ASCII) + "\n" + str(r.digest);
        for (String s : new String[] {"203.0.113.9", kb, kb.substring(3, 30), "a@b.cc", "github_pat_", "ghp_abcdef", "evil.example.com", "10.1.2.3"}) {
            t.check("结果里没有 " + s, !all.contains(s));
        }
        t.check("非 ASCII 不进 JSON（detail 里的中文变 ?）", all.contains("?"));
        t.check("保留诊断串", all.contains("G0 PASS"));
        Map<String, Object> m = ResultEnvelope.parseAndVerify(key, r.json);
        t.check("脱敏后验签通过", m != null);
        t.eq("正常脱敏不触发 scrubbed", Boolean.FALSE, m == null ? null : m.get("scrubbed"));
        // 密钥登记是构造时自动做的：换一个全新的 Redactor 实例，K 也会被抹掉
        Redactor fresh = new Redactor();
        new ResultEnvelope.Builder(key, fresh);
        t.check("Builder 构造时登记 K", !fresh.redact("x " + kb + " y").text.contains(kb));
        // 换行变空格，控制字符变 ?
        ResultEnvelope.Built nl = new ResultEnvelope.Builder(key, red).id(ID).state("done").code("ok").detail("a\nb\tc\u0001d").build();
        Map<String, Object> nm = ResultEnvelope.parseAndVerify(key, nl.json);
        t.eq("detail 里的换行/制表符变空格，控制字符被清掉", "a b cd", nm == null ? null : nm.get("detail"));
        t.check("action/session/nonce 格式不对时置空而不是抛异常", new ResultEnvelope.Builder(key, red).id(ID).state("done").code("ok").action("BAD ACTION").session("zzz").nonce("short").build().json.length > 0);
        Map<String, Object> bm = ResultEnvelope.parseAndVerify(key, new ResultEnvelope.Builder(key, red).id(ID).state("done").code("ok").action("BAD").session("zzz").nonce("short").build().json);
        t.check("置空", bm != null && "".equals(bm.get("action")) && "".equals(bm.get("session")) && "".equals(bm.get("nonce")));
    }

    /** 模拟「检测器漏了」：redact 什么也不做，终检 scrub 必须兜住并置 scrubbed=true。 */
    static final class LeakyRedactor extends Redactor {
        @Override
        public Out redact(String in) {
            return super.scrub("").hits == 0 ? new Out(Redactor.clean(in), 0, new HashSet<String>()) : null;
        }
    }

    static void scrubbedFlag() throws Exception {
        Redactor leaky = new LeakyRedactor();
        ResultEnvelope.Built r = new ResultEnvelope.Builder(KEY, leaky).id(ID).action("log.tail").session("s-7f3a9c").nonce(NONCE).state("done").code("ok")
                .detail("peer 203.0.113.9").metric("m", "mail a@b.cc").digestText("tok ghp_abcdefghijklmnopqrstuvwxyz0123456789 ok\n").build();
        Map<String, Object> m = ResultEnvelope.parseAndVerify(KEY, r.json);
        t.check("终检兜住后验签通过", m != null);
        t.eq("scrubbed=true", Boolean.TRUE, m == null ? null : m.get("scrubbed"));
        t.check("builder.scrubbed", r.scrubbed);
        t.eq("detail 被终检替换", "peer [REDACTED:ip]", m == null ? null : m.get("detail"));
        t.eq("metric 被终检替换", "mail [REDACTED:email]", m == null ? null : m(m.get("metrics")).get("m"));
        t.eq("digest 被终检替换", "tok [REDACTED:token] ok\n", str(r.digest));
        t.eq("sha256 对着终检后的字节", sha(r.digest), m == null ? null : m(m.get("digest")).get("sha256"));
    }

    static void invalidInputs(Redactor red) {
        t.check("id 不合法", throwsIAE(base(red).id("../../x")));
        t.check("id 为空", throwsIAE(base(red).id("")));
        t.check("state 不合法", throwsIAE(base(red).state("ok")));
        t.check("state 大小写敏感", throwsIAE(base(red).state("Done")));
        t.check("code 不合法（空格）", throwsIAE(base(red).code("not ok")));
        t.check("code 太长", throwsIAE(base(red).code(repeat("a", 33))));
        t.check("code 空", throwsIAE(base(red).code("")));
        t.check("metric 键不合法（大写）", metricThrows(red, "Boot"));
        t.check("metric 键不合法（数字开头）", metricThrows(red, "1a"));
        t.check("metric 键 dropped 保留", metricThrows(red, "dropped"));
        t.check("metric 键太长", metricThrows(red, repeat("a", 33)));
        boolean ctor = false;
        try {
            new ResultEnvelope.Builder(new byte[16], red);
        } catch (IllegalArgumentException e) {
            ctor = true;
        }
        t.check("密钥必须 32 字节", ctor);
        t.eq("常见 code 合法", 1, base(red).code("needs_foreground").build().json.length > 0 ? 1 : 0);
        t.eq("code 带冒号合法", 1, base(red).code("bad_param:count").build().json.length > 0 ? 1 : 0);
    }

    static boolean throwsIAE(ResultEnvelope.Builder b) {
        try {
            b.build();
            return false;
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    static boolean metricThrows(Redactor red, String k) {
        try {
            base(red).metric(k, 1);
            return false;
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    static void rejectResult(Redactor red) throws Exception {
        // 校验器的拒绝 → 结果：回显 id/nonce/action/session，状态来自 Reject
        LabTestKit.FakeClock clock = new LabTestKit.FakeClock();
        LabSession s = new LabSession(clock, LabSession.randomIds());
        String sid = s.start(15, new HashSet<String>());
        CommandVerifier ver = new CommandVerifier("k1", KEY, clock, s, new MemReplayLedger(), CommandVerifier.OPEN_GATE);
        CommandBuilder cb = new CommandBuilder(KEY).id(ID).action("vm.boot").session(sid).nonce(NONCE).times(clock.wall, clock.wall + 600);
        CommandVerifier.Verdict v = ver.verify(cb.fileName(), cb.bytes());
        t.check("T1 没勾被拒", !v.ok() && "tier_off".equals(v.reject.code));
        ResultEnvelope.Built r = new ResultEnvelope.Builder(KEY, red).forReject(v.reject).times(clock.wall, clock.wall, clock.wall).build();
        Map<String, Object> m = ResultEnvelope.parseAndVerify(KEY, r.json);
        t.check("拒绝结果验签通过", m != null);
        if (m != null) {
            t.eq("回显 id", ID, m.get("id"));
            t.eq("回显 nonce", NONCE, m.get("nonce"));
            t.eq("回显 action", "vm.boot", m.get("action"));
            t.eq("回显 session", sid, m.get("session"));
            t.eq("state", "rejected", m.get("state"));
            t.eq("code", "tier_off", m.get("code"));
            t.eq("detail", "T1", m.get("detail"));
        }
        // 前台受阻
        CommandVerifier.Reject fg = new CommandVerifier.Reject(12, "blocked", "needs_foreground", "", true, ID, "vm.smooth", NONCE, sid);
        Map<String, Object> fm = ResultEnvelope.parseAndVerify(KEY, new ResultEnvelope.Builder(KEY, red).forReject(fg).build().json);
        t.check("blocked 结果", fm != null && "blocked".equals(fm.get("state")) && "needs_foreground".equals(fm.get("code")));
    }

    static void writeCross(Redactor red) throws Exception {
        String w = System.getProperty("lab.work");
        if (w == null) return;
        File dir = new File(w, "xlang");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("建不了 " + dir);
        Files.write(new File(dir, "key.b64u").toPath(), (Hmac.encodeKey(KEY) + "\n").getBytes(StandardCharsets.US_ASCII));
        List<ResultEnvelope.Built> rs = new ArrayList<ResultEnvelope.Built>();
        rs.add(base(red).device(81, 372, 0, "on").metric("boot_ms", 41200).metric("ok", true).metric("note", "fast").detail("fine")
                .digestText("G0 PASS gate=ok\n虚拟机已启动，耗时 41 秒（正常）\r\nline with \"quotes\" and \\ backslash\n").build());
        rs.add(base(red).state("failed").code("engine_error").detail("with \"quote\" and \\ slash").build());
        StringBuilder zh = new StringBuilder();
        for (int i = 0; i < 20000; i++) zh.append("汉");
        rs.add(base(red).digestText(zh.toString()).build());
        rs.add(base(red).digestText("").build());
        for (int i = 0; i < rs.size(); i++) {
            ResultEnvelope.Built b = rs.get(i);
            Files.write(new File(dir, "result-" + i + ".json").toPath(), b.json);
            if (b.digest != null) Files.write(new File(dir, "result-" + i + ".digest.txt").toPath(), b.digest);
        }
        // Java 签名的命令（含各种类型的参数、转义字符），交给 Python 验
        CommandBuilder c = new CommandBuilder(KEY).id(ID).action("vm.boot").session("s-7f3a9c").nonce(NONCE).times(1797304500L, 1797305100L)
                .param("vm", "abcd").param("mode", "fast").param("cohostTest", Boolean.TRUE).param("waitSec", Integer.valueOf(45));
        Files.write(new File(dir, "cmd-0.json").toPath(), c.bytes());
        CommandBuilder c2 = new CommandBuilder(KEY).id("20261215T031501Z-a3f9c2").action("x.y").session("*").nonce(NONCE).times(1, 31)
                .param("note", "a\"b\\c ~").param("n", Integer.valueOf(-2147483648));
        Files.write(new File(dir, "cmd-1.json").toPath(), c2.bytes());
    }
}
