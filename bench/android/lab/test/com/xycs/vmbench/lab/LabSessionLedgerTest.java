package com.xycs.vmbench.lab;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/** LabSession（时钟注入、60 分钟上限、不可续期、档位不可升）与 ReplayLedger（内存/文件、持久化、容量、并发）。 */
public final class LabSessionLedgerTest {
    static final LabTestKit t = new LabTestKit("LabSessionLedgerTest");

    static LabSession.IdSource seq(final String... ids) {
        final List<String> l = new ArrayList<String>(Arrays.asList(ids));
        return new LabSession.IdSource() {
            @Override
            public String next() {
                return l.remove(0);
            }
        };
    }

    static Set<String> tiers(String... s) {
        return new HashSet<String>(Arrays.asList(s));
    }

    public static void main(String[] args) throws Exception {
        sessionTests();
        ledgerTests();
        t.done();
    }

    // ------------------------------------------------------------------ 会话
    static void sessionTests() {
        LabTestKit.FakeClock c = new LabTestKit.FakeClock();
        LabSession s = new LabSession(c, seq("s-000001", "s-000002", "s-000003", "s-000003", "s-000004"));
        t.eq("初始状态", LabSession.State.OFF, s.state());
        t.check("初始不活动", !s.isActive() && s.id() == null && s.remainingMs() == 0 && s.endReason() == null);
        t.check("没开会话时没有任何档位", !s.tierEnabled("T0") && !s.tierEnabled("T1"));
        // 时长只能 15/30/60
        for (int bad : new int[] {0, 1, 14, 16, 45, 59, 61, 90, 120, -15, 3600}) {
            t.check("时长 " + bad + " 被拒", throwsIAE(s, bad));
        }
        t.check("未知档位被拒", throwsIAE(s, 15, "T9"));
        t.check("档位名大小写敏感", throwsIAE(s, 15, "t1"));
        t.eq("失败的 start 不改变状态", LabSession.State.OFF, s.state());
        // 开启
        String id1 = s.start(15, tiers("T1"));
        t.eq("会话 id", "s-000001", id1);
        t.eq("状态 ON", LabSession.State.ON, s.state());
        t.eq("剩余 15 分钟", 15 * 60 * 1000L, s.remainingMs());
        t.check("T0 自动包含", s.tierEnabled("T0") && s.tierEnabled("T1"));
        t.check("没勾的档位不可用", !s.tierEnabled("T2") && !s.tierEnabled("TR"));
        t.eq("tiers() 内容", new HashSet<String>(Arrays.asList("T0", "T1")), new HashSet<String>(s.tiers()));
        t.check("tiers() 不可改", !canModify(s.tiers()));
        // 不可续期、档位不可升
        t.check("运行中再 start 报错（不能续期）", throwsISE(s));
        t.check("续期失败后档位没变", !s.tierEnabled("T2") && s.id().equals(id1));
        // 时间推进
        c.advanceSec(14 * 60 + 59);
        t.check("14:59 仍活动", s.isActive());
        t.eq("剩余 1 秒", 1000L, s.remainingMs());
        t.eq("expiresAtWallSec 向上取整", c.wall + 1, s.expiresAtWallSec());
        c.elapsed += 999;
        t.eq("剩余 1 毫秒", 1L, s.remainingMs());
        t.eq("剩 1 毫秒时 expiresAt 取整到 +1", c.wall + 1, s.expiresAtWallSec());
        c.elapsed += 1;
        t.check("恰好 15:00 即结束", !s.isActive());
        t.eq("结束原因 expired", LabSession.EndReason.EXPIRED, s.endReason());
        t.eq("结束后状态", LabSession.State.ENDED, s.state());
        t.check("结束后档位全不可用", !s.tierEnabled("T0") && !s.tierEnabled("T1"));
        t.check("结束后 end() 返回 false 且原因不变", !s.end(LabSession.EndReason.USER_OFF) && s.endReason() == LabSession.EndReason.EXPIRED);
        // 重开换新 id；id 重复时重抽
        String id2 = s.start(30, tiers("T1", "T2"));
        t.eq("重开新 id", "s-000002", id2);
        t.check("重开后 T2 可用", s.tierEnabled("T2"));
        t.eq("重开后剩 30 分钟", 30 * 60 * 1000L, s.remainingMs());
        t.check("用户关闭返回 true", s.end(LabSession.EndReason.USER_OFF));
        t.check("再关一次返回 false", !s.end(LabSession.EndReason.REMOTE));
        t.eq("第一个原因算数", LabSession.EndReason.USER_OFF, s.endReason());
        String id3 = s.start(15, tiers());
        t.eq("id 序列里和上一个重复的会被跳过", "s-000003", id3);
        s.end(LabSession.EndReason.USER_OFF);
        String id4 = s.start(15, tiers());   // 序列里下一个是重复的 s-000003 → 重抽到 s-000004
        t.eq("重复 id 重抽", "s-000004", id4);

        // 墙钟乱动不影响会话
        LabTestKit.FakeClock w = new LabTestKit.FakeClock();
        LabSession ws = new LabSession(w, LabSession.randomIds());
        ws.start(15, tiers());
        w.wall += 100000;
        t.check("墙钟往后拨不会让会话提前结束", ws.isActive() && ws.remainingMs() == 15 * 60 * 1000L);
        w.wall -= 500000;
        w.elapsed += 14 * 60 * 1000;
        t.check("墙钟往回拨不会让会话延长", ws.isActive() && ws.remainingMs() == 60 * 1000L);
        w.elapsed += 60 * 1000;
        t.check("单调时钟到点必结束", !ws.isActive());

        // 60 分钟上限写死；注入的上限只能更短
        LabTestKit.FakeClock k = new LabTestKit.FakeClock();
        LabSession big = new LabSession(k, LabSession.randomIds());
        big.start(60, tiers());
        t.eq("60 分钟", 60 * 60 * 1000L, big.remainingMs());
        t.eq("MAX_SESSION_MS 是 60 分钟", 3600000L, LabSession.MAX_SESSION_MS);
        t.check("注入的上限超过 60 分钟被拒", ctorIAE(k, 3600001L, 1000L));
        t.check("root 上限超过 15 分钟被拒", ctorIAE(k, 1000L, 900001L));
        t.check("上限为 0 被拒", ctorIAE(k, 0L, 1000L));
        LabSession tiny = new LabSession(k, seq("s-aaaaaa", "s-bbbbbb"), 2000L, 1000L);
        tiny.start(60, tiers("T1", "TR"));
        t.eq("注入 2 秒上限时选 60 分钟也只有 2 秒", 2000L, tiny.remainingMs());
        t.check("TR 在注入的 1 秒内可用", tiny.tierEnabled("TR"));
        k.elapsed += 1000;
        t.check("TR 到点失效而会话继续", !tiny.tierEnabled("TR") && tiny.tierEnabled("T1") && tiny.isActive());
        k.elapsed += 1000;
        t.check("2 秒到点会话结束", !tiny.isActive());

        // TR 15 分钟
        LabTestKit.FakeClock r = new LabTestKit.FakeClock();
        LabSession rs = new LabSession(r, LabSession.randomIds());
        rs.start(60, tiers("T1", "TR"));
        r.advanceSec(15 * 60 - 1);
        t.check("TR 14:59 可用", rs.tierEnabled("TR"));
        r.advanceSec(1);
        t.check("TR 15:00 失效", !rs.tierEnabled("TR"));
        t.check("TR 失效后会话和 T1 仍在", rs.isActive() && rs.tierEnabled("T1"));
        // 15 分钟的会话里 TR 也不会比会话长
        LabSession rs2 = new LabSession(r, LabSession.randomIds());
        rs2.start(15, tiers("TR"));
        r.advanceSec(15 * 60);
        t.check("会话到期 TR 一并失效", !rs2.tierEnabled("TR"));

        // 命令额度与重型预算
        LabSession b = new LabSession(new LabTestKit.FakeClock(), LabSession.randomIds());
        b.start(15, tiers());
        boolean all = true;
        for (int i = 0; i < 100; i++) all &= b.countCommand();
        t.check("前 100 条通过", all && b.commandsCounted() == 100);
        t.check("第 101 条被拒", !b.countCommand() && b.commandsCounted() == 100);
        b.end(LabSession.EndReason.USER_OFF);
        b.start(15, tiers());
        t.check("新会话额度归零", b.commandsCounted() == 0 && b.countCommand());
        t.check("重型预算初始未用尽", !b.heavyExhausted());
        b.addHeavyMs(-5);
        b.addHeavyMs(LabSession.MAX_HEAVY_MS - 1);
        t.check("差 1 毫秒", !b.heavyExhausted());
        b.addHeavyMs(1);
        t.check("用尽", b.heavyExhausted());
        b.end(LabSession.EndReason.USER_OFF);
        b.start(15, tiers());
        t.check("新会话重型预算归零", !b.heavyExhausted());
        // 结束原因的编码
        Set<String> codes = new HashSet<String>();
        for (LabSession.EndReason e : LabSession.EndReason.values()) codes.add(e.code);
        t.eq("结束原因编码", new HashSet<String>(Arrays.asList("user_off", "expired", "remote", "token_invalid", "rate_limited", "repo_gone",
                "low_battery", "thermal", "engine_stuck", "process_died", "write_blocked", "error")), codes);
        // 多线程下 end() 只有一个线程成功
        final LabSession mt = new LabSession(new LabTestKit.FakeClock(), LabSession.randomIds());
        mt.start(15, tiers());
        final AtomicInteger winners = new AtomicInteger();
        final CountDownLatch go = new CountDownLatch(1);
        List<Thread> ts = new ArrayList<Thread>();
        for (int i = 0; i < 8; i++) {
            Thread th = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        go.await();
                    } catch (InterruptedException e) {
                        return;
                    }
                    if (mt.end(LabSession.EndReason.REMOTE)) winners.incrementAndGet();
                }
            });
            ts.add(th);
            th.start();
        }
        go.countDown();
        for (Thread th : ts) {
            try {
                th.join();
            } catch (InterruptedException e) {
                // ignore
            }
        }
        t.eq("并发 end 只有一个成功", 1, winners.get());
    }

    static boolean throwsIAE(LabSession s, int minutes, String... tr) {
        try {
            s.start(minutes, tiers(tr));
            return false;
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    static boolean throwsISE(LabSession s) {
        try {
            s.start(15, tiers("T2", "TR"));
            return false;
        } catch (IllegalStateException e) {
            return true;
        }
    }

    static boolean ctorIAE(LabClock c, long max, long root) {
        try {
            new LabSession(c, LabSession.randomIds(), max, root);
            return false;
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    static boolean canModify(Set<String> s) {
        try {
            s.add("T2");
            return true;
        } catch (UnsupportedOperationException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ 账本
    static void ledgerTests() throws Exception {
        ReplayLedger[] kinds = new ReplayLedger[] {new MemReplayLedger(), new FileReplayLedger(new File(LabTestKit.tmpDir("ledger-a"), "ledger"), 1800000000L)};
        for (int k = 0; k < kinds.length; k++) {
            ReplayLedger l = kinds[k];
            String nm = k == 0 ? "内存账本 " : "文件账本 ";
            long now = 1800000000L;
            t.eq(nm + "首次", ReplayLedger.Admit.NEW, l.admit("id-1", "nonce-1", now + 60, now));
            t.eq(nm + "重复 id", ReplayLedger.Admit.DUP_ID, l.admit("id-1", "nonce-2", now + 60, now));
            t.check(nm + "重复 id 时 nonce-2 没有被登记", l.admit("id-3", "nonce-2", now + 60, now) == ReplayLedger.Admit.NEW);
            t.eq(nm + "重复 nonce", ReplayLedger.Admit.DUP_NONCE, l.admit("id-2", "nonce-1", now + 60, now));
            t.check(nm + "重复 nonce 的 id 也被登记了", l.knowsId("id-2"));
            t.eq(nm + "它的重放是 DUP_ID", ReplayLedger.Admit.DUP_ID, l.admit("id-2", "nonce-9", now + 60, now));
            t.eq(nm + "nonce 为 - 不登记 nonce", ReplayLedger.Admit.NEW, l.admit("id-4", "-", now, now));
            t.eq(nm + "nonce 为 - 可重复", ReplayLedger.Admit.NEW, l.admit("id-5", "-", now, now));
            t.check(nm + "knowsId", l.knowsId("id-4") && !l.knowsId("id-99"));
            t.eq(nm + "size", 5, l.size());
        }
        // 文件账本：持久化
        File dir = LabTestKit.tmpDir("ledger-b");
        File f = new File(dir, "ledger");
        long now = 1800000000L;
        FileReplayLedger a = new FileReplayLedger(f, now);
        a.admit("20261215T000001Z-000001", "00000000000000000000000000000001", now + 600, now);
        a.admit("20261215T000002Z-000002", "00000000000000000000000000000002", now + 600, now);
        FileReplayLedger b = new FileReplayLedger(f, now + 10);
        t.check("重启后记得 id", b.knowsId("20261215T000001Z-000001") && b.knowsId("20261215T000002Z-000002"));
        t.eq("重启后重放 id", ReplayLedger.Admit.DUP_ID, b.admit("20261215T000001Z-000001", "ffffffffffffffffffffffffffffffff", now + 600, now));
        t.eq("重启后重用 nonce", ReplayLedger.Admit.DUP_NONCE, b.admit("20261215T000009Z-000009", "00000000000000000000000000000002", now + 600, now));
        FileReplayLedger c = new FileReplayLedger(f, now + 20);
        t.check("DUP_NONCE 的 id 也落盘了", c.knowsId("20261215T000009Z-000009"));
        t.eq("DUP_NONCE 之后再用同一 nonce 还是 DUP_NONCE", ReplayLedger.Admit.DUP_NONCE, c.admit("20261215T000008Z-000008", "00000000000000000000000000000001", now + 600, now));
        t.eq("账本文件纯 ASCII 每行 4 段", true, fileLooksRight(f));

        // 崩溃留下的半行、坏行
        File g = new File(dir, "ledger2");
        FileOutputStream o = new FileOutputStream(g);
        o.write("good-1 n-1 1800000600 1800000000\nbad line\n\néé n 1 1\ngood-2 n-2 xx 1800000000\ngood-3 n-3 1800000600 1800000000\nhalf-4 n-4 18000".getBytes(StandardCharsets.ISO_8859_1));
        o.close();
        FileReplayLedger d = new FileReplayLedger(g, now);
        t.check("好行被读到", d.knowsId("good-1") && d.knowsId("good-3"));
        t.check("坏行/半行被忽略", !d.knowsId("bad") && !d.knowsId("half-4") && !d.knowsId("good-2"));
        t.eq("只剩 2 条", 2, d.size());
        t.eq("整理后的文件每行都合法", true, fileLooksRight(g));
        t.check("整理后没有留下 .tmp", !new File(g.getPath() + ".tmp").exists());
        // 半行修复后继续追加不会和半行粘在一起
        d.admit("new-1", "n-new", now + 600, now);
        FileReplayLedger d2 = new FileReplayLedger(g, now);
        t.check("追加后重读", d2.knowsId("new-1") && d2.knowsId("good-1") && d2.size() == 3);

        // 超过 7 天的丢掉
        File h = new File(dir, "ledger3");
        FileReplayLedger e = new FileReplayLedger(h, now);
        e.admit("old-1", "n-old", now, now - FileReplayLedger.KEEP_SEC - 10);   // 登记时间在 7 天前
        e.admit("new-1", "n-new", now, now);
        FileReplayLedger e2 = new FileReplayLedger(h, now);
        t.check("7 天前的被丢掉", !e2.knowsId("old-1") && e2.knowsId("new-1"));
        t.eq("被丢掉的 nonce 可以重新使用", ReplayLedger.Admit.NEW, e2.admit("old-2", "n-old", now, now));

        // 运行中追加失败（只写了半行 / 根本写不进去）之后恢复：新行不能粘在半行后面，否则重启后这条登记丢失
        File tf = new File(dir, "ledger5");
        FileReplayLedger tk = new FileReplayLedger(tf, now);
        tk.admit("t-1", "n-t1", now + 600, now);
        t.check("把账本文件换成目录，模拟追加失败", tf.delete() && tf.mkdir());
        try {
            tk.admit("t-2", "n-t2", now + 600, now);
            t.check("追加失败应当抛 IOException", false);
        } catch (java.io.IOException ex) {
            t.check("追加失败抛 IOException（调用方据此拒绝执行）", true);
        }
        t.check("失败的 id 没有登记", !tk.knowsId("t-2"));
        t.check("恢复（目录删掉）", tf.delete());
        Files.write(tf.toPath(), "t-x n-tx 18000".getBytes(StandardCharsets.US_ASCII));      // 崩溃遗留的半行（没有换行）
        t.eq("恢复后登记成功", ReplayLedger.Admit.NEW, tk.admit("t-3", "n-t3", now + 600, now));
        FileReplayLedger tk2 = new FileReplayLedger(tf, now);
        t.check("重启后 t-1、t-3 都在（新行没有粘在半行后面）", tk2.knowsId("t-1") && tk2.knowsId("t-3"));
        t.check("失败的 t-2 和半行 t-x 不在", !tk2.knowsId("t-2") && !tk2.knowsId("t-x"));
        t.eq("文件每行都合法", true, fileLooksRight(tf));

        // 容量：2000 条，追加超过上限后整理
        File j = new File(dir, "ledger4");
        FileReplayLedger big = new FileReplayLedger(j, now);
        int n = FileReplayLedger.MAX_ENTRIES + 450;
        for (int i = 0; i < n; i++) big.admit(String.format("id-%06d", i), String.format("nonce-%06d", i), now + 600, now);
        t.check("内存里不超过上限 + 余量", big.size() <= FileReplayLedger.MAX_ENTRIES + 300);
        FileReplayLedger big2 = new FileReplayLedger(j, now);
        t.eq("重读后正好 2000 条", FileReplayLedger.MAX_ENTRIES, big2.size());
        t.check("最旧的被挤掉，最新的都在", !big2.knowsId("id-000000") && big2.knowsId(String.format("id-%06d", n - 1)) && big2.knowsId(String.format("id-%06d", n - FileReplayLedger.MAX_ENTRIES)));
        t.check("文件行数有上限", Files.readAllLines(j.toPath(), StandardCharsets.US_ASCII).size() <= FileReplayLedger.MAX_ENTRIES + 300);
        t.eq("被挤掉的 nonce 又能用了", ReplayLedger.Admit.NEW, big2.admit("fresh-1", "nonce-000000", now + 600, now));

        // 写失败：账本文件被换成目录
        File k = new File(dir, "ledger5");
        FileReplayLedger fl = new FileReplayLedger(k, now);
        fl.admit("x-1", "n-1", now, now);
        t.check("换成目录", k.delete() && k.mkdir());
        boolean threw = false;
        try {
            fl.admit("x-2", "n-2", now, now);
        } catch (IOException ex) {
            threw = true;
        }
        t.check("追加失败抛 IOException", threw);
        t.check("写失败的 id 没有进内存（不算登记）", !fl.knowsId("x-2"));
        // 不能登记的格式
        boolean bad = false;
        try {
            fl.admit("has space", "n", now, now);
        } catch (IOException ex) {
            bad = true;
        }
        t.check("id 含空格不能登记（会破坏行格式）", bad);
        bad = false;
        try {
            new FileReplayLedger(new File(dir, "ledger6"), now).admit("id", "bad\nnonce", now, now);
        } catch (IOException ex) {
            bad = true;
        }
        t.check("nonce 含换行不能登记", bad);

        // 目录不可写（文件所在目录不存在）：构造不炸，admit 抛
        FileReplayLedger nowhere = new FileReplayLedger(new File(dir, "no/such/dir/ledger"), now);
        boolean threw2 = false;
        try {
            nowhere.admit("a", "b", now, now);
        } catch (IOException ex) {
            threw2 = true;
        }
        t.check("目录不存在时 admit 抛 IOException（调用方据此拒绝执行）", threw2);

        // 并发：同一个 id 只有一个线程拿到 NEW
        File m = new File(dir, "ledger7");
        final FileReplayLedger cl = new FileReplayLedger(m, now);
        final AtomicInteger news = new AtomicInteger(), dups = new AtomicInteger();
        final CountDownLatch go = new CountDownLatch(1);
        List<Thread> ts = new ArrayList<Thread>();
        for (int i = 0; i < 8; i++) {
            Thread th = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        go.await();
                        ReplayLedger.Admit a2 = cl.admit("same-id", "same-nonce", 1, 1800000000L);
                        if (a2 == ReplayLedger.Admit.NEW) news.incrementAndGet();
                        else dups.incrementAndGet();
                    } catch (Exception ex) {
                        dups.addAndGet(100);
                    }
                }
            });
            ts.add(th);
            th.start();
        }
        go.countDown();
        for (Thread th : ts) th.join();
        t.eq("并发登记同一个 id：只有 1 个 NEW", 1, news.get());
        t.eq("其余 7 个都是重复", 7, dups.get());
    }

    static boolean fileLooksRight(File f) throws IOException {
        byte[] b = Files.readAllBytes(f.toPath());
        for (byte x : b) if (x < 0x0a || x > 0x7e) return false;
        for (String ln : new String(b, StandardCharsets.US_ASCII).split("\n")) {
            if (ln.isEmpty()) continue;
            if (ln.split(" ", -1).length != 4) return false;
        }
        return b.length == 0 || b[b.length - 1] == '\n';
    }
}
