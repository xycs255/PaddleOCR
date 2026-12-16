package com.xycs.vmbench.lab;

import java.io.IOException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * 命令校验器（纯 Java）。校验顺序固定，任何一步失败都不执行，也不会碰引擎：
 *
 *  1 大小 ≤ 4096 字节          2 严格解析（重复键/float/null/非 ASCII/过深…）   3 v==1、id 格式、id==文件名
 *  4 kid                       5 HMAC（常量时间）——先验签，之后才解释任何字段
 *  6 字段集合与类型（10 个字段一个不多一个不少）
 *  7 时间窗（ttl 30..900、created ≤ now+300、未过期、expires ≤ 会话到期）
 *  8 会话（开着、id 一致；"*" 只给 lab.ping / device.facts）
 *  9 账本（id、nonce 各只能出现一次；写失败 = 拒绝执行）   → 单次会话命令数上限
 * 10 白名单 + 档位（T2/TR 的额外预算）   11 参数逐项   12 队列（≤8）/前台/互斥
 *
 * 另外：验签通过后先窥探账本里是否已有这个 id（已有 = 这条命令早被终结过，静默跳过，记为第 9 步的 replay_id），
 * 这样第 6–8 步里「写过拒绝结果」的文件、已经执行完又过期的文件，下一个轮询周期不会被再回复一遍。
 *
 * 结果分两类：
 *  - 静默（reject.write=false）：第 1–5 步失败、重复 id、命令数超限。只计数，不往仓库写任何东西
 *    （不然任何有仓库写权限的人投一堆垃圾就能让手机一直写 res）；
 *  - 签名结果（write=true）：第 6 步起的失败，写一份签名的 rejected/expired/blocked 结果。
 *    凡是要写结果的命令，id 都会先登记进账本（尽力而为），所以同一个文件下次轮询只会被静默跳过，不会反复回复。
 */
public final class CommandVerifier {
    public static final int MAX_BYTES = 4096;
    public static final int MIN_TTL_S = 30;
    public static final int MAX_TTL_S = 900;
    public static final int FUTURE_SKEW_S = 300;
    public static final int MAX_QUEUE = 8;

    static final Pattern NONCE_RE = Pattern.compile("[0-9a-f]{32}");
    static final Pattern SESSION_RE = Pattern.compile("s-[0-9a-f]{6}");
    static final Pattern KID_RE = Pattern.compile("k[0-9]{1,2}");
    static final Set<String> FIELDS = new HashSet<String>(Arrays.asList(
            "v", "id", "action", "params", "created", "expires", "nonce", "session", "kid", "sig"));

    /** 运行时的闸门：队列长度、前台状态、互斥组是否被占用。校验器只读，不执行任何东西。 */
    public interface Gate {
        int queued();

        boolean foreground();

        /** 互斥组被占用时返回非 null（例如 "gpu_busy"），空闲返回 null。组名来自动作表，不会是 "none"。 */
        String mutexBusy(String group);
    }

    public static final Gate OPEN_GATE = new Gate() {
        @Override
        public int queued() {
            return 0;
        }

        @Override
        public boolean foreground() {
            return true;
        }

        @Override
        public String mutexBusy(String group) {
            return null;
        }
    };

    /** 通过校验的命令（参数已类型化）。 */
    public static final class Command {
        public final String id, nonce, session, kid;
        public final ActionSpec spec;
        public final Params params;
        public final long created, expires;

        Command(String id, String nonce, String session, String kid, ActionSpec spec, Params params, long created, long expires) {
            this.id = id;
            this.nonce = nonce;
            this.session = session;
            this.kid = kid;
            this.spec = spec;
            this.params = params;
            this.created = created;
            this.expires = expires;
        }

        /**
         * 本机试跑专用：绕过验签 / 会话 / 账本（只能由本机界面触发，攻击面脚本把调用点限制在 LocalRun.java）。
         * 字段用固定占位：nonce 32 个 '0'、session s-000000、kid k0、created 0、expires 取很大但加减不溢出的值。
         * 这样造出来的命令不会被 verify 接受（verify 只认带签名的文件）。
         */
        public static Command local(String id, ActionSpec spec, Params params) {
            if (id == null || !ActionRegistry.ID_RE.matcher(id).matches()) throw new IllegalArgumentException("id 格式不对");
            if (spec == null || params == null) throw new IllegalArgumentException("spec/params 不能为空");
            return new Command(id, "00000000000000000000000000000000", "s-000000", "k0", spec, params, 0L, Long.MAX_VALUE / 4);
        }
    }

    /** 拒绝。stage 是失败的步骤号（1..12），state 是结果里的 state（rejected/expired/blocked）。 */
    public static final class Reject {
        public final int stage;
        public final String state, code, detail;
        public final boolean write;
        /** 下面四个是回写结果用的回显，只有通过格式检查的才有值，否则是空串。 */
        public final String id, action, nonce, session;

        Reject(int stage, String state, String code, String detail, boolean write, String id, String action, String nonce, String session) {
            this.stage = stage;
            this.state = state;
            this.code = code;
            this.detail = detail;
            this.write = write;
            this.id = id;
            this.action = action;
            this.nonce = nonce;
            this.session = session;
        }

        @Override
        public String toString() {
            return "Reject{stage=" + stage + ",state=" + state + ",code=" + code + ",detail=" + detail + ",write=" + write + "}";
        }
    }

    public static final class Verdict {
        public final Command command;
        public final Reject reject;

        Verdict(Command c, Reject r) {
            this.command = c;
            this.reject = r;
        }

        public boolean ok() {
            return command != null;
        }
    }

    private final String kid;
    private final byte[] key;
    private final LabClock clock;
    private final LabSession session;
    private final ReplayLedger ledger;
    private final Gate gate;
    private final Map<String, Integer> counts = new TreeMap<String, Integer>();
    private int badCmds;
    private String lastError = "";

    public CommandVerifier(String kid, byte[] key, LabClock clock, LabSession session, ReplayLedger ledger, Gate gate) {
        if (!KID_RE.matcher(kid).matches()) throw new IllegalArgumentException("kid 格式不对");
        if (key == null || key.length != Hmac.KEY_BYTES) throw new IllegalArgumentException("密钥必须是 32 字节");
        this.kid = kid;
        this.key = key.clone();
        this.clock = clock;
        this.session = session;
        this.ledger = ledger;
        this.gate = gate;
    }

    /** 第 1–5 步失败的累计（status.json 的 bad_cmds）。 */
    public synchronized int badCmds() {
        return badCmds;
    }

    public synchronized String lastError() {
        return lastError;
    }

    /** 各拒绝码的累计次数（含静默的），按码排序。 */
    public synchronized Map<String, Integer> counts() {
        return new TreeMap<String, Integer>(counts);
    }

    private Verdict no(int stage, String state, String code, String detail, boolean write, String id, String action, String nonce, String sess) {
        Integer n = counts.get(code);
        counts.put(code, n == null ? 1 : n + 1);
        if (stage <= 5) badCmds++;
        lastError = code;
        return new Verdict(null, new Reject(stage, state, code, detail, write, id, action, nonce, sess));
    }

    private Verdict silent(int stage, String code, String detail) {
        return no(stage, "rejected", code, detail, false, "", "", "", "");
    }

    public synchronized Verdict verify(String fileName, byte[] data) {
        // 1 大小（先看字节数再解析）
        if (data == null || data.length > MAX_BYTES) return silent(1, "too_large", "");
        // 2 严格解析
        Map<String, Object> m;
        try {
            m = Json.parseObject(data, MAX_BYTES);
        } catch (Json.ParseError e) {
            return silent(2, "parse", e.code);
        }
        // 3 v / id / 文件名
        Object ov = m.get("v");
        if (!(ov instanceof Integer) || ((Integer) ov).intValue() != 1) return silent(3, "bad_version", "");
        Object oid = m.get("id");
        if (!(oid instanceof String) || !ActionRegistry.ID_RE.matcher((String) oid).matches()
                || fileName == null || !fileName.equals(oid + ".json")) {
            return silent(3, "bad_id", "");
        }
        String id = (String) oid;
        // 4 kid
        Object ok = m.get("kid");
        if (!(ok instanceof String) || !KID_RE.matcher((String) ok).matches() || !kid.equals(ok)) return silent(4, "bad_kid", "");
        // 5 HMAC：不管后面字段是什么，先验签
        if (!(m.get("sig") instanceof String) || !Hmac.verify(key, Hmac.CMD_PREFIX, m)) return silent(5, "bad_sig", "");

        if (ledger.knowsId(id)) return no(9, "rejected", "replay_id", "", false, "", "", "", "");

        // 6 字段集合与类型（签名已通过，之后的拒绝都写签名结果）
        String nonce = "", sess = "", action = "";
        {
            Object o;
            if ((o = m.get("nonce")) instanceof String && NONCE_RE.matcher((String) o).matches()) nonce = (String) o;
            if ((o = m.get("session")) instanceof String && (SESSION_RE.matcher((String) o).matches() || "*".equals(o))) sess = (String) o;
            if ((o = m.get("action")) instanceof String && ActionRegistry.NAME_RE.matcher((String) o).matches()) action = (String) o;
        }
        boolean shapeOk = m.keySet().equals(FIELDS) && !nonce.isEmpty() && !sess.isEmpty() && !action.isEmpty()
                && m.get("params") instanceof Map && m.get("created") instanceof Integer && m.get("expires") instanceof Integer;
        if (!shapeOk) {
            terminal(id, "-", 0);
            return no(6, "rejected", "bad_field", "", true, id, action, nonce, sess);
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> rawParams = (Map<String, Object>) m.get("params");
        long created = ((Integer) m.get("created")).longValue();
        long expires = ((Integer) m.get("expires")).longValue();
        long now = clock.wallSec();

        // 7 时间窗
        long ttl = expires - created;
        if (ttl < MIN_TTL_S || ttl > MAX_TTL_S) return finish(no(7, "rejected", "ttl_range", "", true, id, action, nonce, sess), id, nonce, expires);
        if (created > now + FUTURE_SKEW_S) return finish(no(7, "rejected", "created_future", "", true, id, action, nonce, sess), id, nonce, expires);
        if (now > expires) return finish(no(7, "expired", "expired", "", true, id, action, nonce, sess), id, nonce, expires);
        if (session.isActive() && expires > session.expiresAtWallSec()) {
            return finish(no(7, "rejected", "expires_after_session", "", true, id, action, nonce, sess), id, nonce, expires);
        }

        // 8 会话
        ActionSpec spec = ActionRegistry.get(action);
        if (!session.isActive()) {
            boolean expired = session.endReason() == LabSession.EndReason.EXPIRED;
            return finish(no(8, expired ? "expired" : "rejected", expired ? "lab_expired" : "lab_off", "", true, id, action, nonce, sess), id, nonce, expires);
        }
        if ("*".equals(sess)) {
            if (spec == null || !spec.anySession) return finish(no(8, "rejected", "session_wildcard", "", true, id, action, nonce, sess), id, nonce, expires);
        } else if (!sess.equals(session.id())) {
            return finish(no(8, "rejected", "session_mismatch", "", true, id, action, nonce, sess), id, nonce, expires);
        }

        // 9 账本：写失败 = 拒绝执行
        ReplayLedger.Admit a;
        try {
            a = ledger.admit(id, nonce, expires, now);
        } catch (IOException | RuntimeException e) {
            return no(9, "rejected", "ledger_error", "", true, id, action, nonce, sess);
        }
        // 纵深防御：上面 knowsId 已经拦住了重复 id，这个分支正常走不到；账本实现出问题时才会触发（verify 是 synchronized，不会竞争）
        if (a == ReplayLedger.Admit.DUP_ID) return no(9, "rejected", "replay_id", "", false, id, action, nonce, sess);   // 这个 id 的结果早已写过
        if (a == ReplayLedger.Admit.DUP_NONCE) return no(9, "rejected", "replay_nonce", "", true, id, action, nonce, sess);
        // 远程关闭和取消不占 100 条预算（预算用光时用户必须还能远程关掉）；用光之后其余命令回一个签名的 budget_exhausted，助手不用干等
        boolean prio = spec != null && ActionRegistry.isPriority(spec.name);
        if (!prio && !session.countCommand()) return no(9, "rejected", "budget_exhausted", "", true, id, action, nonce, sess);

        // 10 白名单与档位
        if (spec == null) return no(10, "rejected", "unknown_action", "", true, id, action, nonce, sess);
        if (!session.tierEnabled(spec.tier)) return no(10, "rejected", "tier_off", spec.tier, true, id, action, nonce, sess);
        if (ActionRegistry.T2.equals(spec.tier) && session.heavyExhausted()) return no(10, "rejected", "heavy_budget", "", true, id, action, nonce, sess);

        // 11 参数
        Params p;
        try {
            p = Params.validate(spec, rawParams);
        } catch (Params.Bad e) {
            return no(11, "rejected", "bad_param", e.detail, true, id, action, nonce, sess);
        }

        // 12 队列 / 前台 / 互斥
        if (!ActionRegistry.isPriority(spec.name) && gate.queued() >= MAX_QUEUE) return no(12, "rejected", "queue_full", "", true, id, action, nonce, sess);
        if (spec.fg && !gate.foreground()) return no(12, "blocked", "needs_foreground", "", true, id, action, nonce, sess);
        if (!"none".equals(spec.mutex)) {
            String busy = gate.mutexBusy(spec.mutex);
            if (busy != null) return no(12, "rejected", "busy", busy, true, id, action, nonce, sess);
        }
        return new Verdict(new Command(id, nonce, sess, kid, spec, p, created, expires), null);
    }

    /** 第 6–8 步要写结果的拒绝：把 id 登记成「已终结」（尽力而为），之后同一个文件只会被静默跳过。 */
    private Verdict finish(Verdict v, String id, String nonce, long expires) {
        terminal(id, nonce, expires);
        return v;
    }

    private void terminal(String id, String nonce, long expires) {
        try {
            ledger.admit(id, nonce, expires, clock.wallSec());
        } catch (IOException | RuntimeException e) {
            // 登记不上也照样拒绝；最坏是下个轮询周期重复回复一次
        }
    }
}
