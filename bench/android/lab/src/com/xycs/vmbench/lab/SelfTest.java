package com.xycs.vmbench.lab;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * lab.selftest 的内置夹具：手机本地对 13 种坏命令跑一遍校验器，只回报「13/13 被拒」。
 * 全部用一把临时随机密钥、内存账本、假时钟和一个临时会话，和真实的密钥、账本、会话互不相干；
 * 不碰引擎、不碰网络、不写文件。另外先放行一条好命令，防止「校验器什么都拒」也得到 13/13。
 */
public final class SelfTest {
    public static final int FIXTURES = 13;

    public static final class Report {
        public final boolean baselineAccepted;
        public final int rejectedAsExpected;
        public final List<String> failures;

        Report(boolean baselineAccepted, int rejectedAsExpected, List<String> failures) {
            this.baselineAccepted = baselineAccepted;
            this.rejectedAsExpected = rejectedAsExpected;
            this.failures = failures;
        }

        public boolean passed() {
            return baselineAccepted && rejectedAsExpected == FIXTURES && failures.isEmpty();
        }

        /** 例如 "13/13"。 */
        public String summary() {
            return rejectedAsExpected + "/" + FIXTURES;
        }
    }

    private static final class FakeClock implements LabClock {
        long wall = 1800000000L;
        long elapsed = 0;

        @Override
        public long wallSec() {
            return wall;
        }

        @Override
        public long elapsedMs() {
            return elapsed;
        }
    }

    private SelfTest() {}

    public static Report run() {
        byte[] key = new byte[Hmac.KEY_BYTES];
        new SecureRandom().nextBytes(key);
        FakeClock clock = new FakeClock();
        LabSession sess = new LabSession(clock, new LabSession.IdSource() {
            private int n;

            @Override
            public String next() {
                return String.format("s-%06x", 0xabc000 + (n++));
            }
        });
        final String sid = sess.start(15, new HashSet<String>(Arrays.asList(ActionRegistry.T1)));     // 没勾 T2/TR
        CommandVerifier ver = new CommandVerifier("k1", key, clock, sess, new MemReplayLedger(), CommandVerifier.OPEN_GATE);
        long now = clock.wall;
        List<String> failures = new ArrayList<String>();

        CommandBuilder good = base(key, 1, now).action("lab.ping").session("*");
        CommandVerifier.Verdict g = ver.verify(good.fileName(), good.bytes());
        boolean baseline = g.ok();
        if (!baseline) failures.add("好命令被拒: " + g.reject);

        int okCount = 0;
        // 1 超长
        byte[] big = new byte[CommandVerifier.MAX_BYTES + 1];
        Arrays.fill(big, (byte) ' ');
        okCount += expect(ver, failures, "too_large", "20261215T031501Z-000001.json", big, "too_large");
        // 2 重复键
        CommandBuilder c2 = base(key, 2, now).action("lab.ping").session("*");
        String dup = new String(c2.bytes(), StandardCharsets.US_ASCII);
        dup = "{\"v\":1," + dup.substring(1);
        okCount += expect(ver, failures, "dup_key", c2.fileName(), dup.getBytes(StandardCharsets.US_ASCII), "parse");
        // 3 篡改参数后的坏签名
        CommandBuilder c3 = base(key, 3, now).action("history.list").session(sid).param("n", Integer.valueOf(5));
        Map<String, Object> m3 = c3.signed();
        @SuppressWarnings("unchecked")
        Map<String, Object> p3 = (Map<String, Object>) m3.get("params");
        p3.put("n", Integer.valueOf(6));
        okCount += expect(ver, failures, "bad_sig", c3.fileName(), Canon.canonical(m3), "bad_sig");
        // 4 kid 不对
        CommandBuilder c4 = base(key, 4, now).action("lab.ping").session("*").kid("k2");
        okCount += expect(ver, failures, "bad_kid", c4.fileName(), c4.bytes(), "bad_kid");
        // 5 上一个会话的合法命令
        CommandBuilder c5 = base(key, 5, now).action("engine.status").session("s-000001");
        okCount += expect(ver, failures, "old_session", c5.fileName(), c5.bytes(), "session_mismatch");
        // 6 过期
        CommandBuilder c6 = base(key, 6, now).action("lab.ping").session("*").times(now - 700, now - 100);
        okCount += expect(ver, failures, "expired", c6.fileName(), c6.bytes(), "expired");
        // 7 created 在未来
        CommandBuilder c7 = base(key, 7, now).action("lab.ping").session("*").times(now + 400, now + 1000);
        okCount += expect(ver, failures, "created_future", c7.fileName(), c7.bytes(), "created_future");
        // 8 ttl 超限
        CommandBuilder c8 = base(key, 8, now).action("lab.ping").session("*").times(now, now + 901);
        okCount += expect(ver, failures, "ttl_range", c8.fileName(), c8.bytes(), "ttl_range");
        // 9 重放同一个 id（好命令再发一遍）
        okCount += expect(ver, failures, "replay_id", good.fileName(), good.bytes(), "replay_id");
        // 10 白名单外的动作（签名正确）
        CommandBuilder c10 = base(key, 10, now).action("shell.exec").session(sid).param("cmd", "id");
        okCount += expect(ver, failures, "unknown_action", c10.fileName(), c10.bytes(), "unknown_action");
        // 11 多余的参数键
        CommandBuilder c11 = base(key, 11, now).action("vm.stop").session(sid).param("how", "force").param("extra", Boolean.TRUE);
        okCount += expect(ver, failures, "unknown_param", c11.fileName(), c11.bytes(), "bad_param");
        // 12 参数越界
        CommandBuilder c12 = base(key, 12, now).action("vm.boot").session(sid).param("waitSec", Integer.valueOf(601));
        okCount += expect(ver, failures, "param_range", c12.fileName(), c12.bytes(), "bad_param");
        // 13 档位没勾（T2）
        CommandBuilder c13 = base(key, 13, now).action("gpu.g0c").session(sid);
        okCount += expect(ver, failures, "tier_off", c13.fileName(), c13.bytes(), "tier_off");
        return new Report(baseline, okCount, failures);
    }

    private static CommandBuilder base(byte[] key, int n, long now) {
        CommandBuilder b = new CommandBuilder(key);
        b.id = String.format("20261215T0315%02dZ-%06x", n, n);
        b.nonce = String.format("%032x", 0xf00dL + n);
        b.times(now, now + 600);
        return b;
    }

    private static int expect(CommandVerifier ver, List<String> failures, String name, String file, byte[] data, String code) {
        CommandVerifier.Verdict v = ver.verify(file, data);
        if (v.ok()) {
            failures.add(name + ": 竟然被接受");
            return 0;
        }
        if (!code.equals(v.reject.code)) {
            failures.add(name + ": 拒绝原因应为 " + code + "，实际 " + v.reject.code);
            return 0;
        }
        return 1;
    }
}
