package com.xycs.vmbench.lab;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 云端助手的模拟：用同一把 K 签命令，往假仓库的 cmd 分支「推」文件（直接写假服务的内存，等价于 git push），
 * 从 res 分支「拉」status / claims / results（等价于 git fetch + git show），并像 vmlab.py 一样核对：
 * 验签、回显 nonce 与发出的一致、digest 的 sha256 与 JSON 里的一致。核对不过抛 AssertionError。
 * 它不经 HTTP，所以假服务的请求日志里只有手机的流量。
 */
final class AssistantSim {
    /** 两个读数都 volatile 的时钟（执行器线程和测试线程同时读）。 */
    static final class SimClock implements LabClock {
        volatile long wall = 1800000000L;
        volatile long elapsed = 5000;

        @Override
        public long wallSec() {
            return wall;
        }

        @Override
        public long elapsedMs() {
            return elapsed;
        }

        void advanceSec(long s) {
            wall += s;
            elapsed += s * 1000;
        }

        /** 只动单调时钟（会话计时）不动墙钟，或反过来，用来测「改手机时间延不了会话」。 */
        void advanceElapsedMs(long ms) {
            elapsed += ms;
        }
    }

    final byte[] key;
    final SimClock clock;
    final FakeGithubServer srv;
    final String cmdBranch, resBranch;
    int ttl = 600;
    private int seq;
    private final Map<String, String> nonces = new HashMap<String, String>();
    private final Map<String, String> actions = new HashMap<String, String>();

    AssistantSim(byte[] key, SimClock clock, FakeGithubServer srv, String cmdBranch, String resBranch) {
        this.key = key.clone();
        this.clock = clock;
        this.srv = srv;
        this.cmdBranch = cmdBranch;
        this.resBranch = resBranch;
    }

    String newId() {
        java.util.Calendar c = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"));
        c.setTimeInMillis(clock.wallSec() * 1000L);
        return String.format("%04d%02d%02dT%02d%02d%02dZ-%06x", c.get(java.util.Calendar.YEAR), c.get(java.util.Calendar.MONTH) + 1,
                c.get(java.util.Calendar.DAY_OF_MONTH), c.get(java.util.Calendar.HOUR_OF_DAY), c.get(java.util.Calendar.MINUTE),
                c.get(java.util.Calendar.SECOND), ++seq);
    }

    CommandBuilder builder(String action, String session) {
        long now = clock.wallSec();
        String id = newId();
        String nonce = String.format("%016x%016x", now, (long) seq * 0x9e3779b97f4a7c15L);
        long exp = now + ttl;
        Map<String, Object> st = status();                 // 与 vmlab.py 一样：expires 不超过 status 里的会话到期时间
        if (st != null && "on".equals(st.get("lab")) && st.get("expires_at") instanceof Integer) {
            long end = ((Integer) st.get("expires_at")).longValue();
            if (end > now) exp = Math.min(exp, end);
        }
        return new CommandBuilder(key).id(id).action(action).session(session).nonce(nonce).times(now, exp);
    }

    /** 签名并推送；返回命令 id。 */
    String push(CommandBuilder b) {
        nonces.put(b.id, (String) b.nonce);
        actions.put(b.id, b.action);
        srv.putDirect(cmdBranch, "v1/queue/" + b.fileName(), b.bytes());
        return b.id;
    }

    String send(String action, String session, Object... kv) {
        CommandBuilder b = builder(action, session);
        for (int i = 0; i + 1 < kv.length; i += 2) b.param((String) kv[i], kv[i + 1]);
        return push(b);
    }

    /** 不签名 / 乱写的文件，原样推上去。 */
    void pushRaw(String name, byte[] data) {
        srv.putDirect(cmdBranch, "v1/queue/" + name, data);
    }

    Map<String, Object> status() {
        byte[] b = srv.file(resBranch, "v1/status.json");
        return b == null ? null : Json.parseObject(b, 65536);
    }

    String session() {
        Map<String, Object> st = status();
        return st == null ? null : (String) st.get("session");
    }

    boolean hasClaim(String id) {
        return srv.hasFile(resBranch, "v1/claims/" + id + ".json");
    }

    boolean hasResult(String id) {
        return srv.hasFile(resBranch, "v1/results/" + id + ".json");
    }

    byte[] digest(String id) {
        return srv.file(resBranch, "v1/results/" + id + ".digest.txt");
    }

    /** 取结果并核对；还没有返回 null；核对不过抛 AssertionError。 */
    Map<String, Object> result(String id) {
        byte[] j = srv.file(resBranch, "v1/results/" + id + ".json");
        if (j == null) return null;
        Map<String, Object> m = ResultEnvelope.parseAndVerify(key, j);
        if (m == null) throw new AssertionError("结果验签失败: " + id);
        String want = nonces.get(id);
        if (want != null && !want.equals(m.get("nonce"))) throw new AssertionError("结果 nonce 与命令不一致: " + id);
        if (!id.equals(m.get("id"))) throw new AssertionError("结果 id 不一致");
        Object dg = m.get("digest");
        if (dg instanceof Map) {
            byte[] d = digest(id);
            if (d == null) throw new AssertionError("有 digest 描述但没有旁文件（写入顺序错）: " + id);
            if (!ResultEnvelope.sha256Hex(d).equals(((Map<?, ?>) dg).get("sha256"))) throw new AssertionError("digest sha256 不一致: " + id);
        }
        return m;
    }

    /** 轮询到结果出现（每轮先执行 step，通常是 runner.tick()）；超时返回 null。 */
    Map<String, Object> await(String id, long timeoutMs, Runnable step) {
        long end = System.nanoTime() + timeoutMs * 1000000L;
        while (System.nanoTime() < end) {
            if (step != null) step.run();
            Map<String, Object> r = result(id);
            if (r != null) return r;
            try {
                Thread.sleep(3);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    static String str(Map<String, Object> m, String k) {
        Object o = m.get(k);
        return o instanceof String ? (String) o : null;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> map(Map<String, Object> m, String k) {
        Object o = m.get(k);
        return o instanceof Map ? (Map<String, Object>) o : new LinkedHashMap<String, Object>();
    }

    static String text(byte[] b) {
        return b == null ? null : new String(b, StandardCharsets.UTF_8);
    }
}
