package com.xycs.vmbench.lab;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * CommandVerifier 的每一条拒绝路径各一例，外加接受路径、边界值和 lab.selftest 的 13 条内置夹具。
 * 每个拒绝用例都断言：
 *  - 步骤号 / state / code / detail / 是否写结果（静默 or 签名结果）都对；
 *  - 引擎没有被调用（Rig.send 只在校验通过时才「调用引擎」）；
 *  - 副作用符合步骤：第 1–5 步不碰账本也不碰闸门；第 6–8 步只登记 id，不碰闸门；9–11 步不碰闸门。
 */
public final class LabVerifierTest {
    static final LabTestKit t = new LabTestKit("LabVerifierTest");
    static final byte[] KEY = LabTestKit.KEY;

    // ------------------------------------------------------------------ 测试装置

    static final class CountingLedger implements ReplayLedger {
        final ReplayLedger inner;
        int admitCalls;
        boolean failOnAdmit;

        CountingLedger(ReplayLedger inner) {
            this.inner = inner;
        }

        @Override
        public Admit admit(String id, String nonce, long expires, long nowSec) throws IOException {
            admitCalls++;
            if (failOnAdmit) throw new IOException("模拟账本写失败");
            return inner.admit(id, nonce, expires, nowSec);
        }

        @Override
        public boolean knowsId(String id) {
            return inner.knowsId(id);
        }

        @Override
        public int size() {
            return inner.size();
        }
    }

    static final class SpyGate implements CommandVerifier.Gate {
        int calls, queued;
        boolean fg = true;
        final Map<String, String> busy = new HashMap<String, String>();
        final List<String> asked = new ArrayList<String>();

        @Override
        public int queued() {
            calls++;
            return queued;
        }

        @Override
        public boolean foreground() {
            calls++;
            return fg;
        }

        @Override
        public String mutexBusy(String group) {
            calls++;
            asked.add(group);
            return busy.get(group);
        }
    }

    static final class Rig {
        final LabTestKit.FakeClock clock = new LabTestKit.FakeClock();
        final LabSession session;
        final CountingLedger ledger;
        final SpyGate gate = new SpyGate();
        final CommandVerifier ver;
        final List<String> sids = new ArrayList<String>(Arrays.asList("s-aaaaaa", "s-bbbbbb", "s-cccccc"));
        String sid;
        int engineCalls, callsBefore, seq;
        int ledgerBefore, gateBefore, countedBefore;

        Rig(int minutes, String... tiers) {
            this(new MemReplayLedger(), minutes, tiers);
        }

        Rig(ReplayLedger inner, int minutes, String... tiers) {
            session = new LabSession(clock, new LabSession.IdSource() {
                @Override
                public String next() {
                    return sids.remove(0);
                }
            });
            ledger = new CountingLedger(inner);
            sid = session.start(minutes, new HashSet<String>(Arrays.asList(tiers)));
            ver = new CommandVerifier("k1", KEY, clock, session, ledger, gate);
        }

        /** 一条合法的命令（新 id、新 nonce、绑定当前会话、有效期 600 秒）。 */
        CommandBuilder cb(String action) {
            seq++;
            CommandBuilder b = new CommandBuilder(KEY);
            b.id = "20261215T" + String.format("%06d", seq) + "Z-" + String.format("%06x", seq);
            b.nonce = String.format("%032x", 0xabc000L + seq);
            b.action = action;
            b.session = sid;
            b.times(clock.wall, clock.wall + 600);
            return b;
        }

        CommandVerifier.Verdict send(CommandBuilder b) {
            return send(b.fileName(), b.bytes());
        }

        CommandVerifier.Verdict send(Map<String, Object> m) {
            return send(m.get("id") + ".json", Canon.canonical(m));
        }

        CommandVerifier.Verdict send(String file, byte[] data) {
            callsBefore = engineCalls;
            ledgerBefore = ledger.admitCalls;
            gateBefore = gate.calls;
            countedBefore = session.commandsCounted();
            CommandVerifier.Verdict v = ver.verify(file, data);
            if (v.ok()) engineCalls++;          // 唯一会「调用引擎」的地方：只有校验通过才走到
            return v;
        }
    }

    static Map<String, Object> resign(Map<String, Object> m) {
        m.remove("sig");
        m.put("sig", Hmac.sign(KEY, Hmac.CMD_PREFIX, m));
        return m;
    }

    static String ascii(byte[] b) {
        return new String(b, StandardCharsets.US_ASCII);
    }

    static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    /** 拒绝断言。stage 决定副作用检查；detail 为 null 表示不检查。 */
    static void rej(String name, Rig r, CommandVerifier.Verdict v, int stage, String state, String code, String detail, boolean write) {
        if (v.ok()) {
            t.check(name + "：应当被拒绝，实际被接受", false);
            return;
        }
        CommandVerifier.Reject x = v.reject;
        t.eq(name + " 步骤", stage, x.stage);
        t.eq(name + " state", state, x.state);
        t.eq(name + " code", code, x.code);
        if (detail != null) t.eq(name + " detail", detail, x.detail);
        t.eq(name + " 是否写结果", write, x.write);
        t.eq(name + " 引擎未调用", r.callsBefore, r.engineCalls);
        if (stage <= 5) {
            t.eq(name + " 没碰账本", r.ledgerBefore, r.ledger.admitCalls);
            t.eq(name + " 没碰闸门", r.gateBefore, r.gate.calls);
            t.eq(name + " 没消耗命令额度", r.countedBefore, r.session.commandsCounted());
            t.check(name + " 没有回显字段", x.id.isEmpty() && x.nonce.isEmpty() && x.action.isEmpty());
            t.check(name + " 静默", !write);
        }
        if (stage >= 6 && stage <= 8) {
            t.eq(name + " 只登记了 id（一次账本写）", r.ledgerBefore + 1, r.ledger.admitCalls);
            if (!r.ledger.failOnAdmit) t.check(name + " id 已登记为终结", r.ledger.knowsId(x.id));
            t.eq(name + " 没碰闸门", r.gateBefore, r.gate.calls);
            t.check(name + " 写签名结果", write);
        }
        if (stage >= 9 && stage <= 11) t.eq(name + " 没碰闸门", r.gateBefore, r.gate.calls);
    }

    static void acc(String name, Rig r, CommandVerifier.Verdict v) {
        if (!v.ok()) {
            t.check(name + "：应当被接受，实际 " + v.reject, false);
            return;
        }
        t.eq(name + " 引擎被调用一次", r.callsBefore + 1, r.engineCalls);
    }

    static byte[] padTo(byte[] b, int size) {
        byte[] o = new byte[size];
        o[0] = b[0];
        Arrays.fill(o, 1, 1 + size - b.length, (byte) ' ');
        System.arraycopy(b, 1, o, 1 + size - b.length, b.length - 1);
        return o;
    }

    // ------------------------------------------------------------------ 主程序

    public static void main(String[] args) throws Exception {
        accepted();
        stage1to2();
        stage3to5();
        stage6();
        stage7();
        stage8();
        stage9();
        stage10();
        stage11();
        stage12();
        counters();
        selfTest();
        t.done();
    }

    // ---- 接受路径 ----
    static void accepted() {
        Rig r = new Rig(15, "T1");
        CommandVerifier.Verdict v = r.send(r.cb("lab.ping").session("*"));
        acc("lab.ping session=*", r, v);
        t.eq("命令里的 action 规格", "lab.ping", v.command.spec.name);
        t.eq("回显 session", "*", v.command.session);
        acc("device.facts session=*", r, r.send(r.cb("device.facts").session("*")));
        v = r.send(r.cb("vm.boot"));
        acc("vm.boot 全默认", r, v);
        t.eq("vm.boot 默认补全 waitSec", 300, v.command.params.getInt("waitSec"));
        t.eq("命令保留 nonce", String.format("%032x", 0xabc000L + r.seq), v.command.nonce);
        acc("vm.boot 带参数", r, r.send(r.cb("vm.boot").param("mode", "fast").param("waitSec", Integer.valueOf(45))));
        acc("engine.status 绑定会话", r, r.send(r.cb("engine.status")));
        acc("cancel 带 id", r, r.send(r.cb("cancel").param("target", "20261215T031500Z-a3f9c1")));
        acc("bench.m0", r, r.send(r.cb("bench.m0").param("settleMaxSec", Integer.valueOf(0))));
        // 恰好 4096 字节
        CommandBuilder b = r.cb("lab.ping");
        byte[] raw = b.bytes();
        acc("恰好 4096 字节", r, r.send(b.fileName(), padTo(raw, CommandVerifier.MAX_BYTES)));
        // 空白变体：缩进、CRLF、键序打乱都应等价（解析后再规范化）
        b = r.cb("lab.ping");
        Map<String, Object> m = b.signed();
        List<String> keys = new ArrayList<String>(m.keySet());
        java.util.Collections.reverse(keys);
        StringBuilder sb = new StringBuilder("{\r\n");
        for (int i = 0; i < keys.size(); i++) {
            sb.append("  ").append(ascii(Canon.canonical(keys.get(i)))).append(" : ").append(ascii(Canon.canonical(m.get(keys.get(i)))));
            sb.append(i + 1 < keys.size() ? ",\r\n" : "\r\n");
        }
        sb.append("}\r\n");
        acc("缩进/CRLF/键序颠倒", r, r.send(b.fileName(), bytes(sb.toString())));
        // 时间窗边界（会话 15 分钟，开着）
        Rig q = new Rig(15, "T1");
        acc("ttl=30", q, q.send(q.cb("lab.ping").times(q.clock.wall, q.clock.wall + 30)));
        acc("ttl=900 且恰好到会话到期", q, q.send(q.cb("lab.ping").times(q.clock.wall, q.clock.wall + 900)));
        acc("created=now+300", q, q.send(q.cb("lab.ping").times(q.clock.wall + 300, q.clock.wall + 900)));
        acc("expires=now（最后一秒）", q, q.send(q.cb("lab.ping").times(q.clock.wall - 600, q.clock.wall)));
        // TR 档
        Rig tr = new Rig(60, "T1", "TR");
        acc("root.virt（TR 勾选）", tr, tr.send(tr.cb("root.virt")));
        tr.clock.advanceSec(15 * 60 - 1);
        acc("root.thermal 在 14:59", tr, tr.send(tr.cb("root.thermal")));
        // T2
        Rig t2 = new Rig(15, "T1", "T2");
        acc("gpu.g0c（T2 勾选）", t2, t2.send(t2.cb("gpu.g0c")));
        // 优先动作不受队列满限制
        Rig g = new Rig(15);
        g.gate.queued = 8;
        acc("队列满时 cancel 照收", g, g.send(g.cb("cancel").param("target", "20261215T031500Z-a3f9c1")));
        acc("队列满时 lab.off 照收", g, g.send(g.cb("lab.off")));
        g.gate.queued = 7;
        acc("队列 7 条还收", g, g.send(g.cb("lab.ping").session("*")));
    }

    // ---- 第 1-2 步：大小与严格解析 ----
    static void stage1to2() {
        Rig r = new Rig(15, "T1");
        CommandBuilder b = r.cb("lab.ping");
        byte[] raw = b.bytes();
        rej("4097 字节", r, r.send(b.fileName(), padTo(raw, CommandVerifier.MAX_BYTES + 1)), 1, "rejected", "too_large", "", false);
        rej("一大堆字节", r, r.send(b.fileName(), new byte[100000]), 1, "rejected", "too_large", "", false);
        rej("null 数据", r, r.send(b.fileName(), null), 1, "rejected", "too_large", "", false);
        String ok = ascii(raw);
        rej("空文件", r, r.send(b.fileName(), new byte[0]), 2, "rejected", "parse", "empty", false);
        rej("不是对象", r, r.send(b.fileName(), bytes("[1,2]")), 2, "rejected", "parse", "not_object", false);
        rej("尾随垃圾", r, r.send(b.fileName(), bytes(ok + "x")), 2, "rejected", "parse", "syntax", false);
        rej("重复键", r, r.send(b.fileName(), bytes("{\"v\":1," + ok.substring(1))), 2, "rejected", "parse", "dup_key", false);
        rej("created 是 float", r, r.send(b.fileName(), bytes(ok.replace("\"created\":1800000000", "\"created\":1800000000.0"))), 2, "rejected", "parse", "float", false);
        rej("created 是指数写法", r, r.send(b.fileName(), bytes(ok.replace("\"created\":1800000000", "\"created\":18e8"))), 2, "rejected", "parse", "float", false);
        rej("params 是 null", r, r.send(b.fileName(), bytes(ok.replace("\"params\":{}", "\"params\":null"))), 2, "rejected", "parse", "null", false);
        rej("created 超 int32", r, r.send(b.fileName(), bytes(ok.replace("\"created\":1800000000", "\"created\":2147483648"))), 2, "rejected", "parse", "int_range", false);
        rej("created 前导零", r, r.send(b.fileName(), bytes(ok.replace("\"created\":1800000000", "\"created\":01800000000"))), 2, "rejected", "parse", "syntax", false);
        rej("字符串里的 \\u0041 转义", r, r.send(b.fileName(), bytes(ok.replace("\"lab.ping\"", "\"lab.\\u0070ing\""))), 2, "rejected", "parse", "bad_escape", false);
        rej("字符串里的 \\/ 转义", r, r.send(b.fileName(), bytes(ok.replace("\"lab.ping\"", "\"lab\\/ping\""))), 2, "rejected", "parse", "bad_escape", false);
        rej("非 ASCII 字节", r, r.send(b.fileName(), ok.replace("\"lab.ping\"", "\"lab.p\u00e9ing\"").getBytes(StandardCharsets.ISO_8859_1)), 2, "rejected", "parse", "non_ascii", false);
        rej("params 嵌套过深", r, r.send(b.fileName(), bytes(ok.replace("\"params\":{}", "\"params\":{\"a\":{\"b\":{\"c\":{\"d\":1}}}}"))), 2, "rejected", "parse", "depth", false);
        rej("尾逗号", r, r.send(b.fileName(), bytes(ok.replace("\"params\":{}", "\"params\":{},"))), 2, "rejected", "parse", "syntax", false);
        rej("单引号", r, r.send(b.fileName(), bytes(ok.replace("\"kid\"", "'kid'"))), 2, "rejected", "parse", "syntax", false);
        rej("字符串里的控制字符", r, r.send(b.fileName(), bytes(ok.replace("\"lab.ping\"", "\"lab.\tping\""))), 2, "rejected", "parse", "control_char", false);
        // 深度 4 的合法嵌套能过解析，但在参数阶段被拒（见 stage11）
    }

    // ---- 第 3-5 步：版本 / id / kid / 签名 ----
    static void stage3to5() {
        Rig r = new Rig(15, "T1");
        CommandBuilder b = r.cb("lab.ping");
        b.v = Integer.valueOf(2);
        rej("v=2", r, r.send(b), 3, "rejected", "bad_version", "", false);
        b = r.cb("lab.ping");
        b.v = "1";
        rej("v 是字符串", r, r.send(b), 3, "rejected", "bad_version", "", false);
        b = r.cb("lab.ping");
        Map<String, Object> m = b.signed();
        m.remove("v");
        rej("缺 v", r, r.send(resign(m)), 3, "rejected", "bad_version", "", false);
        b = r.cb("lab.ping");
        b.id = "../../etc/passwd";
        rej("id 含 ../", r, r.send("../../etc/passwd.json", b.bytes()), 3, "rejected", "bad_id", "", false);
        b = r.cb("lab.ping");
        b.id = "20261215T031500Z-A3F9C1";
        rej("id 大写十六进制", r, r.send(b), 3, "rejected", "bad_id", "", false);
        b = r.cb("lab.ping");
        rej("id 结尾换行（字符串里的控制字符，解析阶段就拒）", r, r.send(b.fileName(), bytes(ascii(b.bytes()).replace(b.id + "\"", b.id + "\n\""))), 2, "rejected", "parse", "control_char", false);
        b = r.cb("lab.ping");
        rej("文件名与 id 不符", r, r.send("20261215T999999Z-ffffff.json", b.bytes()), 3, "rejected", "bad_id", "", false);
        b = r.cb("lab.ping");
        rej("文件名带目录", r, r.send("sub/" + b.fileName(), b.bytes()), 3, "rejected", "bad_id", "", false);
        rej("文件名为 null", r, r.send(null, b.bytes()), 3, "rejected", "bad_id", "", false);
        b = r.cb("lab.ping");
        m = b.signed();
        m.put("id", Integer.valueOf(7));
        rej("id 不是字符串", r, r.send("7.json", Canon.canonical(m)), 3, "rejected", "bad_id", "", false);

        b = r.cb("lab.ping").kid("k2");
        rej("kid 不认识", r, r.send(b), 4, "rejected", "bad_kid", "", false);
        b = r.cb("lab.ping").kid("K1");
        rej("kid 大写", r, r.send(b), 4, "rejected", "bad_kid", "", false);
        b = r.cb("lab.ping");
        m = b.signed();
        m.put("kid", Integer.valueOf(1));
        rej("kid 不是字符串", r, r.send(resign(m)), 4, "rejected", "bad_kid", "", false);

        // 签名
        b = r.cb("history.list").param("n", Integer.valueOf(5));
        m = b.signed();
        @SuppressWarnings("unchecked")
        Map<String, Object> pm = (Map<String, Object>) m.get("params");
        pm.put("n", Integer.valueOf(6));
        rej("签名后改参数", r, r.send(m), 5, "rejected", "bad_sig", "", false);
        b = r.cb("lab.ping");
        m = b.signed();
        m.put("action", "lab.selftest");
        rej("签名后改动作", r, r.send(m), 5, "rejected", "bad_sig", "", false);
        b = r.cb("lab.ping");
        m = b.signed();
        m.put("expires", Integer.valueOf(((Integer) m.get("expires")).intValue() + 100));
        rej("签名后延长有效期", r, r.send(m), 5, "rejected", "bad_sig", "", false);
        b = r.cb("lab.ping");
        m = b.signed();
        m.put("session", "s-bbbbbb");
        rej("签名后改会话", r, r.send(m), 5, "rejected", "bad_sig", "", false);
        b = r.cb("lab.ping");
        m = b.signed();
        m.remove("sig");
        rej("缺 sig", r, r.send(m), 5, "rejected", "bad_sig", "", false);
        b = r.cb("lab.ping");
        m = b.signed();
        m.put("sig", Integer.valueOf(5));
        rej("sig 不是字符串", r, r.send(m), 5, "rejected", "bad_sig", "", false);
        b = r.cb("lab.ping");
        m = b.signed();
        m.put("sig", ((String) m.get("sig")).toUpperCase().replace("HMAC-SHA256:", "hmac-sha256:"));
        rej("sig 十六进制大写", r, r.send(m), 5, "rejected", "bad_sig", "", false);
        b = r.cb("lab.ping");
        m = b.signed();
        m.put("sig", ((String) m.get("sig")).substring(0, 40));
        rej("sig 截断", r, r.send(m), 5, "rejected", "bad_sig", "", false);
        b = r.cb("lab.ping");
        m = b.signed();
        m.put("sig", ((String) m.get("sig")).replace("hmac-sha256:", "hmac-sha1:  "));
        rej("sig 前缀不对", r, r.send(m), 5, "rejected", "bad_sig", "", false);
        byte[] other = KEY.clone();
        other[0] ^= 1;
        b = r.cb("lab.ping");
        CommandBuilder wrong = new CommandBuilder(other);
        wrong.id = b.id;
        wrong.nonce = (String) b.nonce;
        wrong.session = (String) b.session;
        wrong.times(r.clock.wall, r.clock.wall + 600);
        rej("别的密钥签的", r, r.send(wrong), 5, "rejected", "bad_sig", "", false);
        b = r.cb("lab.ping");
        m = b.body();
        m.put("sig", Hmac.sign(KEY, Hmac.RES_PREFIX, m));
        rej("用结果前缀签的（拿结果签名冒充命令）", r, r.send(m), 5, "rejected", "bad_sig", "", false);
        CommandBuilder b1 = r.cb("lab.ping"), b2 = r.cb("lab.ping");
        m = b2.signed();
        m.put("sig", b1.signed().get("sig"));
        rej("借用另一条命令的签名", r, r.send(m), 5, "rejected", "bad_sig", "", false);
        t.eq("静默拒绝累计 bad_cmds", r.ver.badCmds(), countSilent(r));
    }

    static int countSilent(Rig r) {
        int n = 0;
        for (Map.Entry<String, Integer> e : r.ver.counts().entrySet()) {
            String c = e.getKey();
            if (c.equals("too_large") || c.equals("parse") || c.equals("bad_version") || c.equals("bad_id") || c.equals("bad_kid") || c.equals("bad_sig")) n += e.getValue();
        }
        return n;
    }

    // ---- 第 6 步：签名通过但字段不对（写签名结果） ----
    static void stage6() {
        Rig r = new Rig(15, "T1");
        Map<String, Object> m = r.cb("lab.ping").signed();
        m.put("extra", Integer.valueOf(1));
        CommandVerifier.Verdict v = r.send(resign(m));
        rej("多一个字段", r, v, 6, "rejected", "bad_field", "", true);
        t.eq("多字段仍能回显 id", m.get("id"), v.reject == null ? null : v.reject.id);
        m = r.cb("lab.ping").signed();
        m.remove("params");
        rej("缺 params", r, r.send(resign(m)), 6, "rejected", "bad_field", "", true);
        m = r.cb("lab.ping").signed();
        m.put("params", "x");
        rej("params 不是对象", r, r.send(resign(m)), 6, "rejected", "bad_field", "", true);
        m = r.cb("lab.ping").signed();
        m.put("params", new ArrayList<Object>());
        rej("params 是数组", r, r.send(resign(m)), 6, "rejected", "bad_field", "", true);
        m = r.cb("lab.ping").signed();
        m.put("created", "1800000000");
        rej("created 是字符串", r, r.send(resign(m)), 6, "rejected", "bad_field", "", true);
        m = r.cb("lab.ping").signed();
        m.put("expires", Boolean.TRUE);
        rej("expires 是布尔", r, r.send(resign(m)), 6, "rejected", "bad_field", "", true);
        m = r.cb("lab.ping").signed();
        m.put("nonce", "ABCDEF");
        v = r.send(resign(m));
        rej("nonce 格式不对", r, v, 6, "rejected", "bad_field", "", true);
        t.eq("坏 nonce 不回显", "", v.reject.nonce);
        m = r.cb("lab.ping").signed();
        m.put("nonce", ((String) m.get("nonce")).toUpperCase());
        rej("nonce 大写", r, r.send(resign(m)), 6, "rejected", "bad_field", "", true);
        m = r.cb("lab.ping").signed();
        m.put("session", "s-XYZ123");
        rej("session 格式不对", r, r.send(resign(m)), 6, "rejected", "bad_field", "", true);
        m = r.cb("lab.ping").signed();
        m.put("session", "**");
        rej("session=**", r, r.send(resign(m)), 6, "rejected", "bad_field", "", true);
        m = r.cb("lab.ping").signed();
        m.put("action", "Vm.Boot");
        rej("action 大写", r, r.send(resign(m)), 6, "rejected", "bad_field", "", true);
        m = r.cb("lab.ping").signed();
        m.put("action", "");
        rej("action 空串", r, r.send(resign(m)), 6, "rejected", "bad_field", "", true);
        m = r.cb("lab.ping").signed();
        m.put("action", "a.b.c.d.e.f.g.h.i.j.k.l.m.n.o.p.q");
        rej("action 超过 32 字符", r, r.send(resign(m)), 6, "rejected", "bad_field", "", true);
        // 再发一次同一个文件：已登记，静默跳过
        CommandBuilder b = r.cb("lab.ping");
        Map<String, Object> bad = b.signed();
        bad.put("extra", Integer.valueOf(1));
        resign(bad);
        r.send(bad);
        v = r.send(bad);
        rej("重发已回复过的坏字段命令", r, v, 9, "rejected", "replay_id", "", false);
    }

    // ---- 第 7 步：时间窗 ----
    static void stage7() {
        Rig r = new Rig(15, "T1");
        long now = r.clock.wall;
        rej("ttl=29", r, r.send(r.cb("lab.ping").times(now, now + 29)), 7, "rejected", "ttl_range", "", true);
        rej("ttl=0", r, r.send(r.cb("lab.ping").times(now, now)), 7, "rejected", "ttl_range", "", true);
        rej("expires 早于 created", r, r.send(r.cb("lab.ping").times(now, now - 100)), 7, "rejected", "ttl_range", "", true);
        rej("ttl=901", r, r.send(r.cb("lab.ping").times(now, now + 901)), 7, "rejected", "ttl_range", "", true);
        rej("ttl 3600（旧协议允许的上限）", r, r.send(r.cb("lab.ping").times(now, now + 3600)), 7, "rejected", "ttl_range", "", true);
        rej("ttl 溢出 int32 差", r, r.send(r.cb("lab.ping").times(Integer.MIN_VALUE, Integer.MAX_VALUE)), 7, "rejected", "ttl_range", "", true);
        rej("created=now+301", r, r.send(r.cb("lab.ping").times(now + 301, now + 901)), 7, "rejected", "created_future", "", true);
        rej("created 很远的未来", r, r.send(r.cb("lab.ping").times(Integer.MAX_VALUE - 600, Integer.MAX_VALUE)), 7, "rejected", "created_future", "", true);
        rej("expires=now-1", r, r.send(r.cb("lab.ping").times(now - 600, now - 1)), 7, "expired", "expired", "", true);
        rej("很久以前的合法命令（重放旧文件）", r, r.send(r.cb("lab.ping").times(now - 100000, now - 99500)), 7, "expired", "expired", "", true);
        // 会话到期上限
        r.clock.advanceSec(100);                    // 会话剩 800 秒
        now = r.clock.wall;
        rej("expires 超出会话到期 1 秒", r, r.send(r.cb("lab.ping").times(now, now + 801)), 7, "rejected", "expires_after_session", "", true);
        acc("expires 恰好等于会话到期", r, r.send(r.cb("lab.ping").times(now, now + 800)));
        // 失败后重发同一个文件 → 静默
        CommandBuilder b = r.cb("lab.ping").times(now - 600, now - 1);
        r.send(b);
        rej("重发已回复过的过期命令", r, r.send(b), 9, "rejected", "replay_id", "", false);
        // 改墙钟延不了会话：墙钟往回拨 5 小时，会话到期的墙钟时刻跟着变，expires 仍然不能超过
        Rig w = new Rig(15, "T1");
        w.clock.wall -= 5 * 3600;
        long wn = w.clock.wall;
        rej("墙钟被拨回后 expires 仍受会话限制", w, w.send(w.cb("lab.ping").times(wn, wn + 900 + 5)), 7, "rejected", "ttl_range", "", true);
        w.clock.elapsed += 14 * 60 * 1000;          // 单调时钟走了 14 分钟，会话还剩 1 分钟
        wn = w.clock.wall;
        rej("单调时钟走了 14 分钟后 expires 不能超过 1 分钟", w, w.send(w.cb("lab.ping").times(wn, wn + 120)), 7, "rejected", "expires_after_session", "", true);
        acc("剩 60 秒内的命令仍可以", w, w.send(w.cb("lab.ping").times(wn, wn + 60)));
    }

    // ---- 第 8 步：会话 ----
    static void stage8() {
        Rig r = new Rig(15, "T1");
        rej("会话 id 不符", r, r.send(r.cb("engine.status").session("s-123456")), 8, "rejected", "session_mismatch", "", true);
        rej("vm.stop 用 *", r, r.send(r.cb("vm.stop").session("*")), 8, "rejected", "session_wildcard", "", true);
        rej("engine.status 用 *", r, r.send(r.cb("engine.status").session("*")), 8, "rejected", "session_wildcard", "", true);
        rej("lab.off 用 *", r, r.send(r.cb("lab.off").session("*")), 8, "rejected", "session_wildcard", "", true);
        rej("未知动作用 *", r, r.send(r.cb("nope.nope").session("*")), 8, "rejected", "session_wildcard", "", true);
        // 上一个会话的合法命令
        CommandBuilder old = r.cb("engine.status");
        String oldSid = r.sid;
        t.check("先结束旧会话", r.session.end(LabSession.EndReason.USER_OFF));
        rej("会话已结束（旧会话的命令）", r, r.send(old), 8, "rejected", "lab_off", "", true);
        r.sid = r.session.start(15, new HashSet<String>(Arrays.asList("T1")));
        t.check("新会话 id 不同", !r.sid.equals(oldSid));
        CommandBuilder old2 = r.cb("engine.status").session(oldSid);
        rej("新会话里重放旧会话命令", r, r.send(old2), 8, "rejected", "session_mismatch", "", true);
        acc("新会话的命令", r, r.send(r.cb("engine.status")));
        // 到期
        Rig e = new Rig(15, "T1");
        e.clock.elapsed += 15 * 60 * 1000;
        long n = e.clock.wall;
        CommandVerifier.Verdict v = e.send(e.cb("lab.ping").session("*").times(n, n + 60));
        rej("会话到期", e, v, 8, "expired", "lab_expired", "", true);
        // 到期后墙钟被拨回也不能复活
        Rig w = new Rig(15, "T1");
        w.clock.elapsed += 15 * 60 * 1000 + 1;
        w.clock.wall -= 3600;
        n = w.clock.wall;
        rej("墙钟拨回不能让会话复活", w, w.send(w.cb("lab.ping").session("*").times(n, n + 60)), 8, "expired", "lab_expired", "", true);
        // 从没开过会话
        LabTestKit.FakeClock c = new LabTestKit.FakeClock();
        LabSession never = new LabSession(c, LabSession.randomIds());
        CountingLedger led = new CountingLedger(new MemReplayLedger());
        CommandVerifier ver = new CommandVerifier("k1", KEY, c, never, led, new SpyGate());
        CommandBuilder b = new CommandBuilder(KEY);
        b.times(c.wall, c.wall + 60);
        CommandVerifier.Verdict nv = ver.verify(b.fileName(), b.bytes());
        t.check("没开过会话 → lab_off", !nv.ok() && "lab_off".equals(nv.reject.code) && nv.reject.stage == 8);
    }

    // ---- 第 9 步：账本 / 预算 ----
    static void stage9() throws Exception {
        Rig r = new Rig(15, "T1");
        CommandBuilder b = r.cb("lab.ping");
        acc("首次", r, r.send(b));
        rej("原样重放同一个文件", r, r.send(b), 9, "rejected", "replay_id", "", false);
        rej("再重放一次", r, r.send(b), 9, "rejected", "replay_id", "", false);
        // 换 id 重用 nonce：重新签名，签名是对的
        CommandBuilder c = r.cb("lab.ping");
        c.nonce = b.nonce;
        CommandVerifier.Verdict v = r.send(c);
        rej("换 id 重用 nonce", r, v, 9, "rejected", "replay_nonce", "", true);
        t.eq("replay_nonce 回显 id", c.id, v.reject.id);
        rej("同一个 replay_nonce 文件再来 → 已终结", r, r.send(c), 9, "rejected", "replay_id", "", false);
        // 被拒绝（第 10 步）的命令也算用掉了 id 和 nonce
        CommandBuilder d = r.cb("shell.exec").param("cmd", "id");
        rej("先发一条白名单外的命令", r, r.send(d), 10, "rejected", "unknown_action", "", true);
        rej("它的重放", r, r.send(d), 9, "rejected", "replay_id", "", false);
        CommandBuilder d2 = r.cb("lab.ping");
        d2.nonce = d.nonce;
        rej("用已被拒绝命令的 nonce 发新命令", r, r.send(d2), 9, "rejected", "replay_nonce", "", true);

        // 账本写失败 = 拒绝执行
        Rig f = new Rig(15, "T1");
        f.ledger.failOnAdmit = true;
        rej("账本写失败（好命令）", f, f.send(f.cb("lab.ping")), 9, "rejected", "ledger_error", "", true);
        rej("账本写失败（高危动作）", f, f.send(f.cb("vm.boot")), 9, "rejected", "ledger_error", "", true);
        long n = f.clock.wall;
        rej("账本坏了时第 7 步的拒绝照旧", f, f.send(f.cb("lab.ping").times(n - 600, n - 1)), 7, "expired", "expired", "", true);
        f.ledger.failOnAdmit = false;
        acc("账本恢复后正常", f, f.send(f.cb("lab.ping")));

        // 真实文件账本：把账本文件换成目录 → 写失败
        java.io.File dir = LabTestKit.tmpDir("verifier-ledger");
        java.io.File lf = new java.io.File(dir, "ledger");
        FileReplayLedger fl = new FileReplayLedger(lf, 1800000000L);
        Rig fr = new Rig(fl, 15, "T1");
        acc("文件账本：首次", fr, fr.send(fr.cb("lab.ping")));
        t.check("账本文件已写出", lf.isFile() && lf.length() > 0);
        t.check("删除账本文件并换成目录", lf.delete() && lf.mkdir());
        rej("文件账本写失败 → 拒绝执行", fr, fr.send(fr.cb("vm.boot")), 9, "rejected", "ledger_error", "", true);

        // 单次会话命令数上限 100
        Rig bud = new Rig(60, "T1");
        for (int i = 0; i < 100; i++) {
            CommandVerifier.Verdict x = bud.send(bud.cb("lab.ping"));
            if (!x.ok()) {
                t.check("第 " + (i + 1) + " 条应当通过: " + x.reject, false);
                break;
            }
        }
        t.eq("100 条都执行了", 100, bud.engineCalls);
        rej("第 101 条：写一个签名的 budget_exhausted 结果", bud, bud.send(bud.cb("lab.ping")), 9, "rejected", "budget_exhausted", "", true);
        acc("101 条之后 cancel 仍然通过（不占预算）", bud, bud.send(bud.cb("cancel").param("target", "20261215T031500Z-a3f9c1")));
        acc("101 条之后远程 lab.off 仍然通过（预算用光时用户必须还能远程关）", bud, bud.send(bud.cb("lab.off")));
        t.eq("cancel / lab.off 不占预算", 100, bud.session.commandsCounted());
        // 新会话额度归零
        bud.session.end(LabSession.EndReason.USER_OFF);
        bud.sid = bud.session.start(15, new HashSet<String>(Arrays.asList("T1")));
        acc("新会话额度重置", bud, bud.send(bud.cb("lab.ping")));
    }

    // ---- 第 10 步：白名单 + 档位 ----
    static void stage10() {
        Rig r = new Rig(15);            // 只有 T0
        rej("没勾 T1：vm.boot", r, r.send(r.cb("vm.boot")), 10, "rejected", "tier_off", "T1", true);
        rej("没勾 T1：bench.m0", r, r.send(r.cb("bench.m0")), 10, "rejected", "tier_off", "T1", true);
        rej("没勾 T2：gpu.g0c", r, r.send(r.cb("gpu.g0c")), 10, "rejected", "tier_off", "T2", true);
        rej("没勾 TR：root.virt", r, r.send(r.cb("root.virt")), 10, "rejected", "tier_off", "TR", true);
        acc("T0 永远可用", r, r.send(r.cb("lab.selftest")));
        Rig s = new Rig(15, "T1");
        rej("T1 不含 T2：gpu.g0b", s, s.send(s.cb("gpu.g0b")), 10, "rejected", "tier_off", "T2", true);
        rej("T1 不含 TR：root.sample", s, s.send(s.cb("root.sample")), 10, "rejected", "tier_off", "TR", true);
        rej("白名单外：shell.exec", s, s.send(s.cb("shell.exec").param("cmd", "id")), 10, "rejected", "unknown_action", "", true);
        rej("白名单外：vm.send", s, s.send(s.cb("vm.send").param("line", "reboot")), 10, "rejected", "unknown_action", "", true);
        rej("白名单外：app.install", s, s.send(s.cb("app.install")), 10, "rejected", "unknown_action", "", true);
        rej("白名单外：动作名大小写", s, s.send(s.cb("Lab.Ping")), 6, "rejected", "bad_field", "", true);
        rej("白名单外：lab.on（云端不能开）", s, s.send(s.cb("lab.on")), 10, "rejected", "unknown_action", "", true);
        rej("白名单外：lab.extend（云端不能延长）", s, s.send(s.cb("lab.extend").param("minutes", Integer.valueOf(60))), 10, "rejected", "unknown_action", "", true);
        // TR 超过 15 分钟失效，会话继续
        Rig tr = new Rig(60, "T1", "TR");
        tr.clock.advanceSec(15 * 60);
        rej("TR 满 15 分钟后失效", tr, tr.send(tr.cb("root.virt")), 10, "rejected", "tier_off", "TR", true);
        acc("TR 失效后 T1 仍可用", tr, tr.send(tr.cb("vm.stop")));
        // 重型预算
        Rig h = new Rig(60, "T1", "T2");
        h.session.addHeavyMs(LabSession.MAX_HEAVY_MS - 1);
        acc("重型预算只差 1 毫秒", h, h.send(h.cb("gpu.g0c")));
        h.session.addHeavyMs(1);
        rej("重型预算用尽", h, h.send(h.cb("gpu.qti")), 10, "rejected", "heavy_budget", "", true);
        acc("预算用尽不影响 T1", h, h.send(h.cb("gpu.g0a")));
    }

    // ---- 第 11 步：参数 ----
    static void stage11() {
        Rig r = new Rig(15, "T1", "T2");
        rej("未知参数键", r, r.send(r.cb("vm.stop").param("extra", Boolean.TRUE)), 11, "rejected", "bad_param", "extra:unknown", true);
        rej("参数越界（上）", r, r.send(r.cb("vm.boot").param("waitSec", Integer.valueOf(601))), 11, "rejected", "bad_param", "waitSec:range", true);
        rej("参数越界（下）", r, r.send(r.cb("vm.boot").param("waitSec", Integer.valueOf(29))), 11, "rejected", "bad_param", "waitSec:range", true);
        rej("参数越界（int32 最大）", r, r.send(r.cb("vm.boot").param("waitSec", Integer.valueOf(Integer.MAX_VALUE))), 11, "rejected", "bad_param", "waitSec:range", true);
        rej("参数类型：整数给了字符串", r, r.send(r.cb("vm.boot").param("waitSec", "60")), 11, "rejected", "bad_param", "waitSec:type", true);
        rej("参数类型：布尔给了整数", r, r.send(r.cb("vm.boot").param("digest", Integer.valueOf(1))), 11, "rejected", "bad_param", "digest:type", true);
        rej("枚举外的值", r, r.send(r.cb("vm.boot").param("mode", "turbo")), 11, "rejected", "bad_param", "mode:enum", true);
        rej("vm 名带路径", r, r.send(r.cb("vm.boot").param("vm", "../../system")), 11, "rejected", "bad_param", "vm:regex", true);
        rej("vm 名超长", r, r.send(r.cb("vm.boot").param("vm", LabRegistryTest.repeat('a', 129))), 11, "rejected", "bad_param", "vm:len", true);
        rej("cancel 缺 target", r, r.send(r.cb("cancel")), 11, "rejected", "bad_param", "target:missing", true);
        rej("cancel target 不是 id", r, r.send(r.cb("cancel").param("target", "../x")), 11, "rejected", "bad_param", "target:id", true);
        rej("无参数动作带了参数", r, r.send(r.cb("lab.ping").session("*").param("x", Integer.valueOf(1))), 11, "rejected", "bad_param", "x:unknown", true);
        rej("嵌套对象当参数值", r, r.send(r.cb("vm.boot").param("waitSec", LabRegistryTest.kv("a", Integer.valueOf(1)))), 11, "rejected", "bad_param", "waitSec:type", true);
        rej("参数值是数组", r, r.send(r.cb("vm.boot").param("mode", new ArrayList<Object>())), 11, "rejected", "bad_param", "mode:type", true);
        // 9 个键
        CommandBuilder nine = r.cb("vm.boot");
        for (int i = 0; i < 9; i++) nine.param("k" + i, Integer.valueOf(i));
        rej("9 个参数键", r, r.send(nine), 11, "rejected", "bad_param", "params:count", true);
        // 嵌套深度 4（对象 > params > a > b）在解析阶段能过，参数阶段当类型错误拒绝
        CommandBuilder deep = r.cb("vm.boot");
        deep.param("waitSec", LabRegistryTest.kv("a", LabRegistryTest.kv("b", Integer.valueOf(1))));
        rej("深度 4 的嵌套", r, r.send(deep), 11, "rejected", "bad_param", "waitSec:type", true);
        // 参数阶段失败不影响 T2 档动作的同类校验
        rej("gpu.g0b ramp 类型", r, r.send(r.cb("gpu.g0b").param("ramp", "yes")), 11, "rejected", "bad_param", "ramp:type", true);
        rej("root.sample 要 TR 先于参数", new Rig(15, "T1"), new Rig(15, "T1").send(new Rig(15, "T1").cb("root.sample")), 10, "rejected", "tier_off", "TR", true);
    }

    // ---- 第 12 步：队列 / 前台 / 互斥 ----
    static void stage12() {
        Rig r = new Rig(15, "T1", "T2");
        r.gate.queued = 8;
        rej("队列已满", r, r.send(r.cb("lab.ping").session("*")), 12, "rejected", "queue_full", "", true);
        rej("队列已满（重型）", r, r.send(r.cb("vm.boot")), 12, "rejected", "queue_full", "", true);
        t.check("队列满的拒绝没有去问互斥组", r.gate.asked.isEmpty());
        r.gate.queued = 0;
        r.gate.fg = false;
        rej("vm.smooth 需要前台", r, r.send(r.cb("vm.smooth")), 12, "blocked", "needs_foreground", "", true);
        rej("gpu.g0b 需要前台", r, r.send(r.cb("gpu.g0b")), 12, "blocked", "needs_foreground", "", true);
        acc("vm.boot 不需要前台", r, r.send(r.cb("vm.boot")));
        acc("gpu.g0c 不需要前台", r, r.send(r.cb("gpu.g0c")));
        r.gate.fg = true;
        acc("前台时 vm.smooth", r, r.send(r.cb("vm.smooth")));
        r.gate.busy.put("vm", "vm_busy");
        rej("vm 组被占用", r, r.send(r.cb("vm.boot")), 12, "rejected", "busy", "vm_busy", true);
        rej("vm 组被占用（bench.m0）", r, r.send(r.cb("bench.m0")), 12, "rejected", "busy", "vm_busy", true);
        acc("vm 组占用不影响 gpu 组", r, r.send(r.cb("gpu.g0a")));
        r.gate.asked.clear();
        acc("互斥组 none 不会去问闸门", r, r.send(r.cb("lab.ping").session("*")));
        t.check("none 组没有被询问", r.gate.asked.isEmpty());
        r.gate.busy.put("gpu", "gpu_busy");
        rej("gpu 组被占用", r, r.send(r.cb("gpu.g2")), 12, "rejected", "busy", "gpu_busy", true);
        // 前台优先于互斥：既要前台又被占用，先报前台
        r.gate.fg = false;
        r.gate.busy.put("vm", "vm_busy");
        rej("前台和互斥同时不满足先报前台", r, r.send(r.cb("vm.smooth")), 12, "blocked", "needs_foreground", "", true);
    }

    // ---- 计数 ----
    static void counters() {
        Rig r = new Rig(15, "T1");
        r.send(r.cb("lab.ping").kid("k2"));
        r.send(r.cb("lab.ping").kid("k3"));
        r.send("x.json", new byte[0]);
        r.send(r.cb("shell"));
        t.eq("bad_cmds 只算第 1-5 步", 3, r.ver.badCmds());
        t.eq("counts bad_kid", Integer.valueOf(2), r.ver.counts().get("bad_kid"));
        t.eq("counts unknown_action", Integer.valueOf(1), r.ver.counts().get("unknown_action"));
        t.eq("lastError", "unknown_action", r.ver.lastError());
        t.eq("构造函数拒绝坏 kid", true, ctorFails("K1", KEY));
        t.eq("构造函数拒绝短密钥", true, ctorFails("k1", new byte[16]));
    }

    static boolean ctorFails(String kid, byte[] key) {
        try {
            new CommandVerifier(kid, key, LabClock.SYSTEM, new LabSession(LabClock.SYSTEM, LabSession.randomIds()), new MemReplayLedger(), CommandVerifier.OPEN_GATE);
            return false;
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    // ---- lab.selftest 的 13 条夹具 ----
    static void selfTest() {
        SelfTest.Report rep = SelfTest.run();
        t.check("selftest 好命令被接受", rep.baselineAccepted);
        t.eq("selftest 夹具数", 13, SelfTest.FIXTURES);
        t.eq("selftest 被拒数", 13, rep.rejectedAsExpected);
        t.eq("selftest 失败明细", new ArrayList<String>(), rep.failures);
        t.eq("selftest 摘要", "13/13", rep.summary());
        t.check("selftest passed()", rep.passed());
        SelfTest.Report rep2 = SelfTest.run();
        t.check("selftest 可重复运行（每次独立的临时密钥/账本）", rep2.passed());
        Set<String> s = new HashSet<String>();
        s.add(rep.summary());
        t.eq("两次摘要一致", 1, s.size());
    }
}
