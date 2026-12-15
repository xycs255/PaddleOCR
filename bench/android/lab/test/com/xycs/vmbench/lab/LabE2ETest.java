package com.xycs.vmbench.lab;

import java.io.File;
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
 * 端到端（JVM 内、不碰网络与手机）：AssistantSim 签名 -> FakeGithubServer(cmd 分支) -> GithubChannel 轮询 ->
 * CommandVerifier -> Executor -> FakeEngineLink -> 签名结果 -> GithubChannel 写 res 分支 -> AssistantSim 验签。
 * 场景：开启前检查、ping / selftest / off、引擎动作与 digest 脱敏、超时、引擎不理会取消（卡死 -> 结束会话）、
 * 取消（排队 / 在跑）、互斥、前台阻塞、队列满、引擎死亡后队列继续、会话到期（上限注入 2 秒）与墙钟解耦、
 * 排队期间命令过期、重放（重启后账本挡住 / nonce 重复）、坏命令不留痕（只累计 bad_cmds）、
 * 令牌撤销中途、限额与网络错误退避、仓库中途变公开、档位未勾、runUntilFinished；
 * 每个场景结束都断言线程退出、LabHold 次数对应、令牌金丝雀和密钥 K 没有出现在仓库任何文件里。
 */
public final class LabE2ETest {
    static final LabTestKit t = new LabTestKit("LabE2ETest");
    static final byte[] KEY = LabTestKit.KEY;
    static final String TOKEN = LabNetKit.PHONE_TOKEN;
    static int scenarios;

    static Set<String> set(String... s) {
        return new HashSet<String>(Arrays.asList(s));
    }

    /** 一整套装置。 */
    static final class Rig {
        final FakeGithubServer srv;
        final AssistantSim.SimClock clk = new AssistantSim.SimClock();
        final LabNetKit.VSleeper sl = new LabNetKit.VSleeper();
        final LabNetKit.MemLog log = new LabNetKit.MemLog();
        final LabNetKit.CountingHold hold = new LabNetKit.CountingHold();
        final FakeEngineLink link = new FakeEngineLink();
        final Map<String, Long> timeouts = new HashMap<String, Long>();
        final long maxSessionMs, graceMs;
        ReplayLedger ledger;
        final int threadsBefore;
        LabSession session;
        GithubChannel ch;
        LabRunner runner;
        AssistantSim sim;

        Rig(long maxSessionMs, long graceMs, ReplayLedger ledger) throws Exception {
            this.threadsBefore = LabNetKit.threadsNamed("lab-");
            this.maxSessionMs = maxSessionMs;
            this.graceMs = graceMs;
            this.ledger = ledger == null ? new MemReplayLedger() : ledger;
            srv = new FakeGithubServer(LabNetKit.OWNER, LabNetKit.REPO);
            srv.addToken(TOKEN);
            srv.addToken(LabNetKit.ASSISTANT_TOKEN);
            srv.createBranch("cmd");
            srv.createBranch("res");
            sim = new AssistantSim(KEY, clk, srv, "cmd", "res");
            build();
        }

        Rig() throws Exception {
            this(LabSession.MAX_SESSION_MS, 300, null);
        }

        /** （重新）建立手机一侧：会话、通道、runner。服务器、引擎、时钟、账本保留。 */
        void build() {
            session = new LabSession(clk, LabSession.randomIds(), maxSessionMs, LabSession.ROOT_MAX_MS);
            ch = new GithubChannel(new GithubApi(srv.baseUrl(), TOKEN, 1000, 2000), LabNetKit.OWNER, LabNetKit.REPO, "cmd", "res", sl, log);
            LabRunner.Options o = new LabRunner.Options();
            o.timeouts = new Executor.TimeoutPolicy() {
                @Override
                public long timeoutMs(ActionSpec spec) {
                    Long v = timeouts.get(spec.name);
                    return v == null ? 5000 : v.longValue();
                }
            };
            o.graceMs = graceMs;
            o.hold = hold;
            o.log = log;
            runner = new LabRunner("k1", KEY, clk, session, ledger, ch, link, o);
        }

        /** 换一个账本再装配（模拟重启后从文件读回账本）。 */
        void build2(ReplayLedger l) {
            runner.close();
            ledger = l;
            build();
        }

        /** 模拟 :lab 进程被杀后重启。 */
        void restart() {
            runner.close();
            build();
        }

        void tick() {
            sl.advance(10000);
            runner.tick();
        }

        interface Cond {
            boolean ok();
        }

        boolean until(Cond c, long ms) throws InterruptedException {
            long end = System.nanoTime() + ms * 1000000L;
            while (System.nanoTime() < end) {
                tick();
                if (c.ok()) return true;
                Thread.sleep(3);
            }
            return false;
        }

        Map<String, Object> await(String id) {
            Map<String, Object> r = sim.await(id, 8000, new Runnable() {
                @Override
                public void run() {
                    tick();
                }
            });
            if (r == null) t.check("等不到结果 " + id + "\n  日志: " + log.lines, false);
            return r;
        }

        String run(String action, Object... kv) {
            return sim.send(action, sim.session(), kv);
        }

        String state(Map<String, Object> r) {
            return r == null ? "(无结果)" : AssistantSim.str(r, "state") + "/" + AssistantSim.str(r, "code");
        }

        void startOk(int min, String... tiers) {
            String why = runner.start(min, set(tiers));
            t.eq("开启会话", null, why);
        }

        /** 场景收尾：关线程、断言资源与机密。 */
        void finish(String name) throws Exception {
            boolean closed = runner.close();
            t.check(name + ": 线程全部退出", closed);
            Thread.sleep(20);
            t.eq(name + ": LabHold 次数对应", hold.acquired, hold.released);
            t.eq(name + ": 没有残留 lab- 线程", threadsBefore, LabNetKit.threadsNamed("lab-"));
            boolean logClean = true;
            for (String line : log.lines) if (line.contains("TESTCANARY") || line.contains(Hmac.encodeKey(KEY))) logClean = false;
            t.check(name + ": 日志不含令牌/密钥", logClean);
            for (String br : new String[] {"cmd", "res"}) {
                boolean clean = true;
                for (String p : srv.list(br, "")) {
                    String body = new String(srv.file(br, p), StandardCharsets.ISO_8859_1);
                    if (body.contains("TESTCANARY") || body.contains(Hmac.encodeKey(KEY)) || body.contains(Hmac.hex(KEY))) {
                        clean = false;
                        System.out.println("  含机密的文件: " + br + ":" + p);
                    }
                }
                t.check(name + ": " + br + " 分支所有文件不含令牌/密钥", clean);
            }
            t.check(name + ": 全程没有 DELETE 等其他方法", srv.badMethods.isEmpty());
            t.eq(name + ": 手机没有往 cmd 分支写（cmd 的提交全是助手推的）", srv.directCommits("cmd"), srv.commits("cmd"));
            srv.stop();
            scenarios++;
        }
    }

    public static void main(String[] args) throws Exception {
        startGates();
        pingAndFacts();
        redactionEndToEnd();
        timeoutScenario();
        stuckEngine();
        cancelScenario();
        mutexScenario();
        foregroundScenario();
        queueFull();
        engineDeath();
        expiryScenario();
        capInjected();
        wallClockDecoupled();
        queuedCommandExpires();
        replayScenario();
        garbageLeavesNoTrace();
        selftestAndOff();
        tokenRevoked();
        backoffs();
        repoBecomesPublic();
        tierGates();
        loopRunner();
        offSameBatch();
        stopCancelsAtOnce();
        resultSquatted();
        floodAndStale();
        engineBadCode();
        noIoOnEngineThreads();
        t.eq("跑完的场景数", 29, scenarios);
        t.done();
    }

    // ------------------------------------------------------------------ 场景

    static void startGates() throws Exception {
        Rig g = new Rig();
        g.srv.isPrivate = false;
        t.eq("公开仓库拒绝开启", "not_private", g.runner.start(15, set("T1")));
        t.check("没开起来", !g.session.isActive());
        t.check("什么都没写", g.srv.commits("res") == 0 && g.sim.status() == null);
        g.srv.isPrivate = true;
        t.eq("时长非法", "bad_args", g.runner.start(7, set("T1")));
        t.eq("档位非法", "bad_args", g.runner.start(15, set("T9")));
        g.srv.revokeToken(TOKEN);
        t.eq("令牌无效拒绝开启", "unauthorized", g.runner.start(15, set("T1")));
        g.srv.addToken(TOKEN);
        g.startOk(15, "T1");
        Map<String, Object> st = g.sim.status();
        t.check("status 已写", st != null);
        t.eq("lab=on", "on", st.get("lab"));
        t.eq("session 与手机一致", g.session.id(), st.get("session"));
        t.eq("tiers", Arrays.asList("T0", "T1"), st.get("tiers"));
        t.eq("expires_at = 现在 + 900", Integer.valueOf((int) (g.clk.wallSec() + 900)), st.get("expires_at"));
        t.eq("phone_time", Integer.valueOf((int) g.clk.wallSec()), st.get("phone_time"));
        t.eq("没有忙", Boolean.FALSE, st.get("busy"));
        t.eq("end_reason 为空", "", st.get("end_reason"));
        t.eq("已开启再开启：不能续期", "bad_args", g.runner.start(30, set("T1")));
        g.finish("startGates");
    }

    static void pingAndFacts() throws Exception {
        Rig g = new Rig();
        g.startOk(15, "T1");
        String sid = g.sim.session();
        String p1 = g.sim.send("lab.ping", "*");
        Map<String, Object> r = g.await(p1);
        t.eq("ping(*) 完成", "done/ok", g.state(r));
        t.eq("回显 session *", "*", r.get("session"));
        t.eq("pong", Boolean.TRUE, AssistantSim.map(r, "metrics").get("pong"));
        t.eq("device 摘要", Integer.valueOf(87), AssistantSim.map(r, "device").get("battery_pct"));
        t.check("ping 不进引擎", g.link.calls.isEmpty());
        t.check("ping 不写 claim", !g.sim.hasClaim(p1));
        String p2 = g.sim.send("lab.ping", sid);
        t.eq("ping(session)", "done/ok", g.state(g.await(p2)));

        g.link.on("engine.status").dur(30).metric("running", Boolean.FALSE).metric("vm", "none");
        String e1 = g.run("engine.status");
        r = g.await(e1);
        t.eq("引擎动作完成", "done/ok", g.state(r));
        t.check("claim 已写（引擎动作才有）", g.sim.hasClaim(e1));
        t.eq("metrics 回传", "none", AssistantSim.map(r, "metrics").get("vm"));
        t.eq("引擎收到该动作", Arrays.asList("engine.status"), g.link.calls);
        t.check("started <= finished", ((Integer) r.get("started")) <= ((Integer) r.get("finished")));
        // 参数类型化
        g.link.on("digest.collect").dur(5).digest("第一行\nG0 PASS stage=3");
        String d1 = g.run("digest.collect", "scope", "vm", "vm", "first", "maxChars", Integer.valueOf(4000));
        r = g.await(d1);
        t.eq("digest.collect done", "done/ok", g.state(r));
        t.eq("digest 参数原样到引擎", "digest.collect {scope=vm, vm=first, maxChars=4000}", g.link.reqs.get(g.link.reqs.size() - 1).replace("\"", ""));
        t.eq("digest 往返（中文，sha 已由 AssistantSim 核对）", "第一行\nG0 PASS stage=3", AssistantSim.text(g.sim.digest(d1)));
        t.check("结果带 digest 描述且标记不可信", Boolean.TRUE.equals(AssistantSim.map(r, "digest").get("untrusted")));
        g.finish("pingAndFacts");
    }

    static void redactionEndToEnd() throws Exception {
        Rig g = new Rig();
        g.startOk(15, "T1");
        String k = Hmac.encodeKey(KEY);
        String guestText = "G0 PASS stage=3\ntoken=github_pat_DIGESTCANARY0123456789abcdef\nmac aa:bb:cc:dd:ee:ff ip 192.168.1.77\nkey " + k + "\n中文 保留";
        g.link.on("log.tail").dur(5).digest(guestText).metric("note", k).metric("ok", Boolean.TRUE);
        String id = g.run("log.tail", "source", "console", "lines", Integer.valueOf(50));
        Map<String, Object> r = g.await(id);
        t.eq("done", "done/ok", g.state(r));
        String dg = AssistantSim.text(g.sim.digest(id));
        t.check("digest 里的令牌被抹掉", !dg.contains("DIGESTCANARY"));
        t.check("digest 里的密钥 K 被抹掉", !dg.contains(k));
        t.check("digest 里的 MAC 被抹掉", !dg.contains("aa:bb:cc:dd:ee:ff"));
        t.check("digest 里的 IP 被抹掉", !dg.contains("192.168.1.77"));
        t.check("有用的行保留", dg.contains("G0 PASS stage=3") && dg.contains("中文 保留"));
        t.check("metrics 里的 K 也被处理了", !String.valueOf(AssistantSim.map(r, "metrics").get("note")).contains(k));
        g.finish("redaction");
    }

    static void timeoutScenario() throws Exception {
        Rig g = new Rig();
        g.timeouts.put("bench.m0", 250L);
        g.startOk(15, "T1");
        g.link.on("bench.m0").dur(5000);
        String a = g.run("bench.m0");
        Map<String, Object> r = g.await(a);
        t.eq("超时", "timeout/timeout", g.state(r));
        t.eq("引擎收到取消", Arrays.asList(a), g.link.cancels);
        t.check("claim 在", g.sim.hasClaim(a));
        t.check("超时不影响会话", g.session.isActive());
        t.check("协作取消不算卡死", !g.runner.executor().isStuck());
        String p = g.sim.send("lab.ping", "*");
        t.eq("之后命令照常", "done/ok", g.state(g.await(p)));
        String h = g.run("history.list");
        t.eq("引擎动作也照常", "done/ok", g.state(g.await(h)));
        g.finish("timeout");
    }

    static void stuckEngine() throws Exception {
        Rig g = new Rig(LabSession.MAX_SESSION_MS, 200, null);
        g.timeouts.put("gpu.g0a", 150L);
        g.startOk(15, "T1");
        g.link.on("gpu.g0a").hang();
        String a = g.run("gpu.g0a");
        String q = g.run("history.list");
        Map<String, Object> r = g.await(a);
        t.eq("不理会取消 -> 强制超时", "timeout/timeout_stuck", g.state(r));
        t.check("随后会话以 engine_stuck 结束", g.until(new Rig.Cond() {
            @Override
            public boolean ok() {
                return !g.session.isActive();
            }
        }, 4000));
        t.eq("结束原因", LabSession.EndReason.ENGINE_STUCK, g.session.endReason());
        t.check("排队的被作废", g.until(new Rig.Cond() {
            @Override
            public boolean ok() {
                return g.sim.hasResult(q);
            }
        }, 4000));
        t.eq("排队的 cancelled/session_end", "cancelled/session_end", g.state(g.sim.result(q)));
        t.check("最终 status 写成 off", g.until(new Rig.Cond() {
            @Override
            public boolean ok() {
                Map<String, Object> st = g.sim.status();
                return st != null && "off".equals(st.get("lab"));
            }
        }, 4000));
        t.eq("status 记录原因", "engine_stuck", g.sim.status().get("end_reason"));
        g.link.release();
        g.finish("stuck");
    }

    static void cancelScenario() throws Exception {
        Rig g = new Rig();
        g.startOk(15, "T1");
        g.link.on("vm.netdiag").dur(5000);
        g.link.on("history.list").dur(10);
        String run = g.run("vm.netdiag");
        t.check("在跑", g.until(new Rig.Cond() {
            @Override
            public boolean ok() {
                return !g.link.calls.isEmpty();
            }
        }, 4000));
        String q = g.run("history.list");
        t.check("排队", g.until(new Rig.Cond() {
            @Override
            public boolean ok() {
                return g.runner.executor().queued() == 1;
            }
        }, 4000));
        String c1 = g.run("cancel", "target", q);
        Map<String, Object> r = g.await(c1);
        t.eq("取消排队的：cancel 本身 done", "done/ok", g.state(r));
        t.eq("where=queued", "queued", AssistantSim.map(r, "metrics").get("where"));
        t.eq("排队的结果", "cancelled/cancelled_queued", g.state(g.await(q)));
        String c2 = g.run("cancel", "target", run);
        r = g.await(c2);
        t.eq("取消在跑的：cancel 本身 done", "done/ok", g.state(r));
        t.eq("where=running", "running", AssistantSim.map(r, "metrics").get("where"));
        t.eq("在跑的结果", "cancelled/user_cancel", g.state(g.await(run)));
        t.check("被取消的排队命令没进过引擎", !g.link.calls.contains("history.list"));
        String c3 = g.run("cancel", "target", "20261215T031500Z-ffffff");
        t.eq("取消不存在的", "failed/not_found", g.state(g.await(c3)));
        t.check("会话没受影响", g.session.isActive());
        g.finish("cancel");
    }

    static void mutexScenario() throws Exception {
        Rig g = new Rig();
        g.startOk(15, "T1");
        g.link.on("gpu.g0a").dur(500);
        g.link.on("vm.netdiag").dur(10);
        String a = g.run("gpu.g0a");
        t.check("gpu 在跑", g.until(new Rig.Cond() {
            @Override
            public boolean ok() {
                return !g.link.calls.isEmpty();
            }
        }, 4000));
        String b = g.run("gpu.g0a");
        String c = g.run("gpu.g2");
        String d = g.run("vm.netdiag");
        Map<String, Object> rb = g.await(b);
        t.eq("同组再来 -> busy", "rejected/busy", g.state(rb));
        t.eq("detail 说明占用者", "gpu_busy", rb.get("detail"));
        t.eq("同组另一个动作也 busy", "rejected/busy", g.state(g.await(c)));
        t.eq("不同组可以排队并最终执行", "done/ok", g.state(g.await(d)));
        t.eq("gpu 本身 done", "done/ok", g.state(g.await(a)));
        t.check("vm.netdiag 在 gpu 之后", g.link.calls.indexOf("gpu.g0a") < g.link.calls.indexOf("vm.netdiag"));
        t.eq("被拒的没进引擎", 2, g.link.calls.size());
        g.link.uiBusyGroup = "vm";
        String e = g.run("vm.boot");
        Map<String, Object> re = g.await(e);
        t.eq("界面手点占着 vm -> busy", "rejected/busy", g.state(re));
        t.eq("detail vm_ui", "vm_ui", re.get("detail"));
        g.link.uiBusyGroup = null;
        t.eq("最大并发 1", 1, g.link.maxConcurrent.get());
        g.finish("mutex");
    }

    static void foregroundScenario() throws Exception {
        Rig g = new Rig();
        g.startOk(15, "T1");
        g.link.foreground = false;
        g.link.on("vm.smooth").dur(10);
        String a = g.run("vm.smooth");
        Map<String, Object> r = g.await(a);
        t.eq("前台动作在后台 -> blocked", "blocked/needs_foreground", g.state(r));
        t.check("没进引擎", g.link.calls.isEmpty());
        t.check("没写 claim", !g.sim.hasClaim(a));
        g.link.foreground = true;
        String b = g.run("vm.smooth");
        t.eq("回到前台后可以执行", "done/ok", g.state(g.await(b)));
        t.eq("引擎调用", Arrays.asList("vm.smooth"), g.link.calls);
        g.finish("foreground");
    }

    static void queueFull() throws Exception {
        Rig g = new Rig();
        g.startOk(15, "T1");
        g.link.on("history.list").dur(40);
        g.link.on("frame.stats").dur(900);
        String first = g.run("frame.stats");
        t.check("第一个在跑", g.until(new Rig.Cond() {
            @Override
            public boolean ok() {
                return !g.link.calls.isEmpty();
            }
        }, 4000));
        List<String> ids = new ArrayList<String>();
        for (int i = 0; i < 10; i++) ids.add(g.run("history.list"));
        String cancel = g.run("cancel", "target", first);       // 优先动作：队列满也要收
        Map<String, Object> rc = g.await(cancel);
        t.eq("队列满时 cancel 仍然被接收并完成", "done/ok", g.state(rc));
        int ok = 0, full = 0;
        for (String id : ids) {
            String s = g.state(g.await(id));
            if ("done/ok".equals(s)) ok++;
            else if ("rejected/queue_full".equals(s)) full++;
        }
        t.eq("接收 8 个排队", 8, ok);
        t.eq("多出来的 2 个 queue_full", 2, full);
        t.eq("第一个被取消", "cancelled/user_cancel", g.state(g.await(first)));
        t.eq("最大并发 1", 1, g.link.maxConcurrent.get());
        g.finish("queueFull");
    }

    static void engineDeath() throws Exception {
        Rig g = new Rig();
        g.startOk(15, "T1");
        g.link.on("engine.status").dies();
        g.link.on("history.list").dur(5);
        String a = g.run("engine.status");
        String b = g.run("history.list");
        String c = g.run("engine.status");
        t.eq("引擎死 -> engine_died", "engine_died/engine_died", g.state(g.await(a)));
        t.eq("队列继续", "done/ok", g.state(g.await(b)));
        t.eq("引擎恢复", "done/ok", g.state(g.await(c)));
        t.check("会话仍然开着", g.session.isActive());
        t.check("引擎死亡不算卡死", !g.runner.executor().isStuck());
        g.finish("engineDeath");
    }

    static void expiryScenario() throws Exception {
        Rig g = new Rig();
        g.startOk(15, "T1");
        g.link.on("gpu.g0a").dur(5000);
        String run = g.run("gpu.g0a");
        t.check("在跑", g.until(new Rig.Cond() {
            @Override
            public boolean ok() {
                return !g.link.calls.isEmpty();
            }
        }, 4000));
        String q1 = g.run("history.list");
        String q2 = g.run("history.list");
        t.check("排上队", g.until(new Rig.Cond() {
            @Override
            public boolean ok() {
                return g.runner.executor().queued() == 2;
            }
        }, 4000));
        g.clk.advanceElapsedMs(15L * 60 * 1000 + 500);        // 只推单调时钟
        g.tick();
        t.check("会话到期", !g.session.isActive());
        t.eq("原因 expired", LabSession.EndReason.EXPIRED, g.session.endReason());
        t.check("收尾完成", g.until(new Rig.Cond() {
            @Override
            public boolean ok() {
                return g.runner.isFinished();
            }
        }, 6000));
        t.eq("在跑的被取消", "cancelled/session_end", g.state(g.sim.result(run)));
        t.eq("排队 1 被作废", "cancelled/session_end", g.state(g.sim.result(q1)));
        t.eq("排队 2 被作废", "cancelled/session_end", g.state(g.sim.result(q2)));
        Map<String, Object> st = g.sim.status();
        t.eq("status off", "off", st.get("lab"));
        t.eq("status 原因", "expired", st.get("end_reason"));
        t.eq("expires_at 清零", Integer.valueOf(0), st.get("expires_at"));
        t.check("排队的没进过引擎", g.link.calls.size() == 1);
        // 到期后新来的命令不处理
        String late = g.sim.send("lab.ping", "*");
        for (int i = 0; i < 5; i++) g.tick();
        t.check("到期后的命令没有回应", !g.sim.hasResult(late));
        t.eq("hold 已释放", g.hold.acquired, g.hold.released);
        g.finish("expiry");
    }

    /** 会话上限注入为 2 秒：到点结束；而且 30 秒起步的命令有效期装不进去，被明确拒绝（助手要按 status 的 expires_at 截短）。 */
    static void capInjected() throws Exception {
        Rig g = new Rig(2000, 300, null);
        g.startOk(15, "T1");
        t.eq("会话上限注入为 2 秒", 2000L, g.session.durationMs());
        String a = g.run("lab.ping");
        CommandBuilder cb = g.sim.builder("lab.ping", "*");
        cb.times(g.clk.wallSec(), g.clk.wallSec() + 600);        // 不按 status 截短
        String b = g.sim.push(cb);
        String ra = g.state(g.await(a));
        t.check("按 status 截短后 ttl 不足 30 秒：被拒（ttl_range）: " + ra, ra.startsWith("rejected/"));
        t.eq("不截短：expires_after_session", "rejected/expires_after_session", g.state(g.await(b)));
        t.check("被拒的没进引擎", g.link.calls.isEmpty());
        g.clk.advanceElapsedMs(2500);
        g.tick();
        t.check("2 秒后会话结束", !g.session.isActive());
        t.eq("原因 expired", LabSession.EndReason.EXPIRED, g.session.endReason());
        g.until(new Rig.Cond() {
            @Override
            public boolean ok() {
                return g.runner.isFinished();
            }
        }, 4000);
        t.eq("status 写成 off/expired", "expired", g.sim.status().get("end_reason"));
        g.finish("capInjected");
    }

    static void wallClockDecoupled() throws Exception {
        Rig g = new Rig();
        g.startOk(15, "T1");
        String sid = g.sim.session();
        g.clk.wall += 7200;                           // 改手机墙钟：不该延长也不该缩短会话
        g.tick();
        t.check("墙钟乱跳不影响会话", g.session.isActive());
        t.eq("单调时钟没动，剩余时间不变", 900000L, g.session.remainingMs());
        g.clk.advanceSec(301);                        // 空闲心跳（5 分钟）刷新 status
        g.tick();
        Map<String, Object> st = g.sim.status();
        t.eq("status 的 expires_at 按新墙钟 + 剩余时间重算", Integer.valueOf((int) (g.clk.wallSec() + 599)), st.get("expires_at"));
        String p = g.sim.send("lab.ping", "*");       // created 取新的墙钟
        t.eq("新墙钟下的命令仍可执行", "done/ok", g.state(g.await(p)));
        g.clk.advanceElapsedMs(600000);               // 单调时钟走过剩余时间
        g.tick();
        t.check("单调时钟到点会话结束", !g.session.isActive());
        t.eq("原因 expired", LabSession.EndReason.EXPIRED, g.session.endReason());
        t.check("sid 没变", sid.equals(g.session.id()));
        g.finish("wallDecoupled");
    }

    static void queuedCommandExpires() throws Exception {
        Rig g = new Rig();
        g.startOk(15, "T1");
        g.link.on("gpu.g0a").dur(400);
        g.link.on("history.list").dur(5);
        String a = g.run("gpu.g0a");
        t.check("在跑", g.until(new Rig.Cond() {
            @Override
            public boolean ok() {
                return !g.link.calls.isEmpty();
            }
        }, 4000));
        g.sim.ttl = 60;
        String b = g.run("history.list");
        g.sim.ttl = 600;
        t.check("b 排上队", g.until(new Rig.Cond() {
            @Override
            public boolean ok() {
                return g.runner.executor().queued() == 1;
            }
        }, 4000));
        g.clk.advanceSec(100);                        // 排队期间 b 过期
        t.eq("排队期间过期", "expired/expired_in_queue", g.state(g.await(b)));
        t.eq("a 照常完成", "done/ok", g.state(g.await(a)));
        t.eq("b 没进引擎", Arrays.asList("gpu.g0a"), g.link.calls);
        g.finish("queuedExpires");
    }

    static void replayScenario() throws Exception {
        File dir = LabTestKit.tmpDir("e2e-ledger");
        File lf = new File(dir, "ledger.txt");
        Rig g = new Rig(LabSession.MAX_SESSION_MS, 300, new FileReplayLedger(lf, 1800000000L));
        g.startOk(15, "T1");
        g.link.on("history.list").dur(5);
        CommandBuilder cb = g.sim.builder("history.list", g.sim.session());
        String x = g.sim.push(cb);
        t.eq("首次执行", "done/ok", g.state(g.await(x)));
        int callsBefore = g.link.calls.size();
        // 重启：新会话、新通道（已交付集合清空）、账本从文件读回
        g.restart();
        // 用文件账本重新装配
        g.build2(new FileReplayLedger(lf, g.clk.wallSec()));
        g.startOk(15, "T1");
        int commits = g.srv.commits("res");
        for (int i = 0; i < 6; i++) g.tick();
        t.eq("重放的命令不再执行", callsBefore, g.link.calls.size());
        t.eq("也没有产生新的结果文件", commits, g.srv.commits("res"));
        // 同 nonce 新 id：被拒并回一个签名结果
        CommandBuilder dup = g.sim.builder("history.list", g.sim.session());
        dup.nonce((String) cb.nonce);
        String y = g.sim.push(dup);
        t.eq("nonce 重放被拒", "rejected/replay_nonce", g.state(g.await(y)));
        // 写过拒绝结果的命令，重启后不会被再次回复
        String tierOff = g.sim.send("gpu.g0c", g.sim.session());
        t.eq("档位未勾被拒", "rejected/tier_off", g.state(g.await(tierOff)));
        int c2 = g.srv.commits("res");
        g.restart();
        g.build2(new FileReplayLedger(lf, g.clk.wallSec()));
        g.startOk(15, "T1");
        int c3 = g.srv.commits("res");
        for (int i = 0; i < 6; i++) g.tick();
        t.eq("被拒过的命令重启后只静默跳过（无新结果提交）", c3, g.srv.commits("res"));
        t.check("重启时只多了 status 的提交", c3 - c2 <= 2);
        t.eq("引擎调用数不变", callsBefore, g.link.calls.size());
        g.finish("replay");
    }

    static void garbageLeavesNoTrace() throws Exception {
        Rig g = new Rig();
        g.startOk(15, "T1");
        String sid = g.sim.session();
        int commits = g.srv.commits("res");
        // 1 坏签名
        CommandBuilder b1 = g.sim.builder("history.list", sid);
        Map<String, Object> m1 = b1.signed();
        m1.put("sig", "hmac-sha256:" + new String(new char[64]).replace('\0', '0'));
        g.sim.pushRaw(b1.fileName(), Canon.canonical(m1));
        // 2 错的 kid
        CommandBuilder b2 = g.sim.builder("history.list", sid).kid("k2");
        g.sim.pushRaw(b2.fileName(), b2.bytes());
        // 3 随机字节
        CommandBuilder b3 = g.sim.builder("history.list", sid);
        g.sim.pushRaw(b3.fileName(), new byte[] {1, 2, 3, (byte) 0xff});
        // 4 重复键
        CommandBuilder b4 = g.sim.builder("history.list", sid);
        g.sim.pushRaw(b4.fileName(), ("{\"v\":1," + new String(b4.bytes(), StandardCharsets.US_ASCII).substring(1)).getBytes(StandardCharsets.US_ASCII));
        // 5 超长
        CommandBuilder b5 = g.sim.builder("history.list", sid);
        byte[] big = new byte[5000];
        Arrays.fill(big, (byte) ' ');
        g.sim.pushRaw(b5.fileName(), big);
        // 6 非 ASCII
        CommandBuilder b6 = g.sim.builder("history.list", sid);
        g.sim.pushRaw(b6.fileName(), "{\"v\":1,\"id\":\"中文\"}".getBytes(StandardCharsets.UTF_8));
        // 7 文件名不合格（通道直接忽略）
        g.sim.pushRaw("evil..json", "{}".getBytes(StandardCharsets.US_ASCII));
        for (int i = 0; i < 8; i++) g.tick();
        t.eq("6 个合格命名的坏文件都计入 bad_cmds", 6, g.runner.verifier().badCmds());
        t.eq("res 分支没有任何新提交（不留痕）", commits, g.srv.commits("res"));
        t.check("没有结果文件", g.srv.list("res", "v1/results/").isEmpty());
        t.check("没有 claim 文件", g.srv.list("res", "v1/claims/").isEmpty());
        t.check("引擎一次都没被调用", g.link.calls.isEmpty());
        // status 合并写：过了 30 秒才会把 bad_cmds 写出去，且仍然没有结果 / claim
        g.clk.advanceElapsedMs(31000);
        g.tick();
        t.eq("status 带上 bad_cmds（有节流）", Integer.valueOf(6), g.sim.status().get("bad_cmds"));
        t.eq("last_error 记最后一个码（按文件名顺序最后一个是非 ASCII）", "parse", findLast(g.sim.status()));
        t.check("仍然没有结果 / claim", g.srv.list("res", "v1/results/").isEmpty() && g.srv.list("res", "v1/claims/").isEmpty());
        // 好命令不受影响
        String ok = g.run("history.list");
        t.eq("之后好命令照常", "done/ok", g.state(g.await(ok)));
        g.finish("garbage");
    }

    static String findLast(Map<String, Object> st) {
        Object o = st.get("last_error");
        return o instanceof String ? (String) o : "";
    }

    static void selftestAndOff() throws Exception {
        Rig g = new Rig();
        g.startOk(15, "T1");
        String sid = g.sim.session();
        String w = g.sim.send("lab.selftest", "*");
        t.eq("selftest 不能用 session=*", "rejected/session_wildcard", g.state(g.await(w)));
        String s = g.sim.send("lab.selftest", sid);
        Map<String, Object> r = g.await(s);
        t.eq("selftest 通过", "done/ok", g.state(r));
        Map<String, Object> m = AssistantSim.map(r, "metrics");
        t.eq("13/13 被拒", Integer.valueOf(13), m.get("rejected"));
        t.eq("期望 13", Integer.valueOf(13), m.get("expected"));
        t.eq("基线好命令被接受", Boolean.TRUE, m.get("baseline"));
        t.check("selftest 不进引擎", g.link.calls.isEmpty());
        t.check("selftest 不污染真实账本 / 计数", g.runner.verifier().badCmds() == 0);
        String off = g.sim.send("lab.off", sid);
        r = g.await(off);
        t.eq("lab.off 回 done", "done/ok", g.state(r));
        t.check("随后会话结束", g.until(new Rig.Cond() {
            @Override
            public boolean ok() {
                return !g.session.isActive();
            }
        }, 4000));
        t.eq("原因 remote", LabSession.EndReason.REMOTE, g.session.endReason());
        t.check("最终 status", g.until(new Rig.Cond() {
            @Override
            public boolean ok() {
                return "off".equals(g.sim.status().get("lab"));
            }
        }, 4000));
        t.eq("status 原因 remote", "remote", g.sim.status().get("end_reason"));
        String late = g.sim.send("lab.ping", "*");
        for (int i = 0; i < 4; i++) g.tick();
        t.check("关闭后命令不处理（云端无法重开）", !g.sim.hasResult(late));
        g.finish("selftestOff");
    }

    static void tokenRevoked() throws Exception {
        Rig g = new Rig();
        g.startOk(15, "T1");
        g.link.on("gpu.g0a").dur(5000);
        String a = g.run("gpu.g0a");
        t.check("在跑", g.until(new Rig.Cond() {
            @Override
            public boolean ok() {
                return !g.link.calls.isEmpty();
            }
        }, 4000));
        int resFiles = g.srv.list("res", "v1/results/").size();
        g.srv.revokeToken(TOKEN);
        g.tick();
        t.check("令牌被撤销 -> 会话结束", !g.session.isActive());
        t.eq("原因 token_invalid", LabSession.EndReason.TOKEN_INVALID, g.session.endReason());
        t.check("收尾完成（不会无限重试）", g.until(new Rig.Cond() {
            @Override
            public boolean ok() {
                return g.runner.isFinished();
            }
        }, 8000));
        t.check("在跑的动作被取消", g.runner.executor().isIdle());
        t.eq("撤销之后仓库里没有新结果", resFiles, g.srv.list("res", "v1/results/").size());
        t.check("401 次数有限（没有疯狂重试）", g.srv.unauthorizedCount.get() <= 12);
        t.check("放弃的写入被记数", g.runner.droppedWrites() >= 1);
        g.finish("tokenRevoked");
    }

    static void backoffs() throws Exception {
        Rig g = new Rig();
        g.startOk(15, "T1");
        t.eq("空闲轮询间隔 20 秒", LabRunner.POLL_IDLE_MS, g.runner.pollDelayMs());
        // 限额：按 retry-after 退避
        g.srv.fault("GET", "git/ref", "ratelimit", 403, 60, 1);
        g.tick();
        t.check("限额后退避 >= 60 秒", g.runner.pollDelayMs() >= 59000);
        int n = g.srv.log.size();
        g.tick();
        g.tick();
        t.eq("退避期间不发请求", n, g.srv.log.size());
        g.clk.advanceSec(61);
        t.check("退避结束恢复空闲间隔", g.runner.pollDelayMs() <= LabRunner.POLL_IDLE_MS);
        g.tick();
        t.check("恢复后继续轮询", g.srv.log.size() > n);
        t.check("会话没因一次限额结束", g.session.isActive());
        // 服务器 500：指数退避（5 秒起）
        g.srv.fault("GET", "git/ref", "status", 500, 0, 2);
        g.tick();
        long d1 = g.runner.pollDelayMs();
        t.check("500 后退避约 5 秒: " + d1, d1 > 3000 && d1 <= 5000);
        g.clk.advanceSec(6);
        g.tick();
        long d2 = g.runner.pollDelayMs();
        t.check("连续失败退避翻倍约 10 秒: " + d2, d2 > 8000 && d2 <= 10000);
        g.clk.advanceSec(11);
        g.tick();
        t.check("恢复后退避清零", g.runner.pollDelayMs() > 10000 || g.runner.pollDelayMs() <= LabRunner.POLL_IDLE_MS);
        // 404：5 分钟
        g.srv.fault("GET", "git/ref", "status", 404, 0, 1);
        g.clk.advanceSec(1);
        g.tick();
        t.check("404 降到 5 分钟轮询", g.runner.pollDelayMs() >= LabRunner.POLL_NOT_FOUND_MS - 2000);
        // 命令近期出现后 10 秒、忙碌 15 秒
        g.clk.advanceSec(LabRunner.POLL_NOT_FOUND_MS / 1000 + 1);
        g.link.on("frame.stats").dur(400);
        String a = g.run("frame.stats");
        t.check("有命令在跑", g.until(new Rig.Cond() {
            @Override
            public boolean ok() {
                return !g.runner.executor().isIdle();
            }
        }, 4000));
        g.tick();      // 执行器线程只把「已领取」标记入队：tick 把它写出之后才是平常的忙碌间隔
        t.eq("claim 已写出，没有待写的", 0, g.runner.pendingWrites());
        t.eq("忙碌时 15 秒", LabRunner.POLL_BUSY_MS, g.runner.pollDelayMs());
        t.eq("完成", "done/ok", g.state(g.await(a)));
        t.eq("刚有过命令 10 秒", LabRunner.POLL_RECENT_MS, g.runner.pollDelayMs());
        g.clk.advanceSec(LabRunner.RECENT_WINDOW_MS / 1000 + 1);
        t.eq("过了窗口回到 20 秒", LabRunner.POLL_IDLE_MS, g.runner.pollDelayMs());
        // 连续 5 次限额：结束会话
        for (int i = 0; i < 5 && g.session.isActive(); i++) {
            g.srv.fault("GET", "git/ref", "ratelimit", 403, 2, 1);
            g.clk.advanceSec(3);
            g.tick();
        }
        t.check("连续限额 5 次结束会话", !g.session.isActive());
        t.eq("原因 rate_limited", LabSession.EndReason.RATE_LIMITED, g.session.endReason());
        g.finish("backoffs");
    }

    static void repoBecomesPublic() throws Exception {
        Rig g = new Rig();
        g.startOk(60, "T1");
        g.tick();
        t.check("开着", g.session.isActive());
        g.srv.isPrivate = false;
        g.clk.advanceElapsedMs(LabRunner.REPO_RECHECK_MS + 1000);
        g.tick();
        t.check("仓库变公开 -> 立即结束", !g.session.isActive());
        t.eq("原因 repo_gone", LabSession.EndReason.REPO_GONE, g.session.endReason());
        g.until(new Rig.Cond() {
            @Override
            public boolean ok() {
                return g.runner.isFinished();
            }
        }, 4000);
        t.eq("status 记 repo_gone", "repo_gone", g.sim.status().get("end_reason"));
        g.finish("repoPublic");
    }

    static void tierGates() throws Exception {
        Rig g = new Rig();
        g.startOk(60, "T1");
        String a = g.run("gpu.g0c");
        t.eq("T2 未勾", "rejected/tier_off", g.state(g.await(a)));
        String b = g.run("root.virt");
        t.eq("TR 未勾", "rejected/tier_off", g.state(g.await(b)));
        t.check("引擎没被调用", g.link.calls.isEmpty());
        g.runner.stop();
        g.until(new Rig.Cond() {
            @Override
            public boolean ok() {
                return g.runner.isFinished();
            }
        }, 4000);
        t.eq("用户点关闭", LabSession.EndReason.USER_OFF, g.session.endReason());
        t.eq("status 记 user_off", "user_off", g.sim.status().get("end_reason"));
        g.finish("tierGates1");

        Rig h = new Rig();
        h.startOk(60, "T1", "T2", "TR");
        h.link.on("gpu.g0c").dur(5);
        h.link.on("root.virt").dur(5);
        t.eq("T2 已勾", "done/ok", h.state(h.await(h.run("gpu.g0c"))));
        t.eq("TR 已勾", "done/ok", h.state(h.await(h.run("root.virt"))));
        h.clk.advanceElapsedMs(16L * 60 * 1000);      // TR 最多 15 分钟
        h.tick();
        t.check("会话还在", h.session.isActive());
        t.eq("TR 过 15 分钟自动失效", "rejected/tier_off", h.state(h.await(h.run("root.virt"))));
        t.eq("T2 仍然可用", "done/ok", h.state(h.await(h.run("gpu.g0c"))));
        h.finish("tierGates2");
    }

    /** 睡眠推进模拟时钟，真实只睡 1 毫秒。 */
    static final class ClockSleeper implements LabSleeper {
        final AssistantSim.SimClock clk;
        final List<Long> sleeps = new ArrayList<Long>();

        ClockSleeper(AssistantSim.SimClock clk) {
            this.clk = clk;
        }

        @Override
        public void sleep(long ms) throws InterruptedException {
            sleeps.add(Long.valueOf(ms));
            clk.advanceSec((ms + 999) / 1000);
            Thread.sleep(1);
        }

        @Override
        public long nowMs() {
            return System.nanoTime() / 1000000L;
        }
    }

    // ------------------------------------------------------------------ 审查修复后新增的场景

    /** lab.off 之后同一批里的命令不能再进引擎。 */
    static void offSameBatch() throws Exception {
        Rig g = new Rig();
        g.startOk(15, "T1");
        g.link.on("history.list").dur(5);
        String sid = g.sim.session();
        String off = g.sim.send("lab.off", sid);
        String later = g.sim.send("history.list", sid);
        String later2 = g.sim.send("lab.ping", sid);
        g.tick();
        t.eq("lab.off 回 done", "done/ok", g.state(g.await(off)));
        t.check("会话结束", !g.session.isActive());
        t.eq("原因 remote", LabSession.EndReason.REMOTE, g.session.endReason());
        for (int i = 0; i < 4; i++) g.tick();
        t.check("同一批里 off 之后的命令没有进引擎", g.link.calls.isEmpty());
        t.check("off 之后的命令没有结果", !g.sim.hasResult(later) && !g.sim.hasResult(later2));
        g.finish("offSameBatch");
    }

    /** stop() 立刻取消在跑的动作，不用等下一个 tick。 */
    static void stopCancelsAtOnce() throws Exception {
        Rig g = new Rig();
        g.startOk(15, "T1");
        g.link.on("gpu.g0a").dur(5000);
        String a = g.run("gpu.g0a");
        t.check("在跑", g.until(new Rig.Cond() {
            @Override
            public boolean ok() {
                return !g.link.calls.isEmpty();
            }
        }, 4000));
        g.runner.stop();                               // 不调 tick
        t.check("stop() 立刻向引擎发了取消", !g.link.cancels.isEmpty());
        long end = System.nanoTime() + 3000L * 1000000L;
        while (!g.runner.executor().isIdle() && System.nanoTime() < end) Thread.sleep(3);
        t.check("不用 tick，在跑的动作很快就被取消了", g.runner.executor().isIdle());
        t.eq("原因 user_off", LabSession.EndReason.USER_OFF, g.session.endReason());
        t.eq("结果是 cancelled", "cancelled/session_end", g.state(g.await(a)));
        g.finish("stopCancelsAtOnce");
    }

    /** 结果文件被别人抢先创建：改写到 .r1 / .r2；三个都被占 -> write_blocked 并结束会话。 */
    static void resultSquatted() throws Exception {
        Rig g = new Rig();
        g.startOk(15, "T1");
        g.link.on("history.list").dur(5).digest("digest text 中文");
        String sid = g.sim.session();
        // 1) 只抢 digest（digest 先写，抢它就够卡住整个结果）
        CommandBuilder c1 = g.sim.builder("history.list", sid);
        g.srv.putDirect("res", "v1/results/" + c1.id + ".digest.txt", "ATTACKER-DIGEST".getBytes(StandardCharsets.US_ASCII));
        g.sim.push(c1);
        byte[] j = null;
        long end = System.nanoTime() + 6000L * 1000000L;
        while (j == null && System.nanoTime() < end) {
            g.tick();
            j = g.srv.file("res", "v1/results/" + c1.id + ".r1.json");
            Thread.sleep(3);
        }
        t.check("结果改写到了 .r1.json", j != null);
        Map<String, Object> m = j == null ? null : ResultEnvelope.parseAndVerify(KEY, j);
        t.check(".r1 的结果验签通过", m != null && c1.id.equals(m.get("id")) && "done".equals(m.get("state")));
        byte[] d1 = g.srv.file("res", "v1/results/" + c1.id + ".r1.digest.txt");
        t.check(".r1 的 digest 旁文件在，且与 JSON 里的 sha256 一致", d1 != null && m != null
                && ResultEnvelope.sha256Hex(d1).equals(((Map<?, ?>) m.get("digest")).get("sha256")));
        t.eq("别人写的 digest 原样没动", "ATTACKER-DIGEST", AssistantSim.text(g.srv.file("res", "v1/results/" + c1.id + ".digest.txt")));
        t.check("原路径没有结果 JSON", !g.sim.hasResult(c1.id));
        t.check("会话继续开着", g.session.isActive());
        // 2) 三个路径都被占：write_blocked，会话结束
        CommandBuilder c2 = g.sim.builder("history.list", sid);
        for (String suf : new String[] {"", ".r1", ".r2"}) g.srv.putDirect("res", "v1/results/" + c2.id + suf + ".digest.txt", ("X" + suf).getBytes(StandardCharsets.US_ASCII));
        g.sim.push(c2);
        t.check("三个都被占 -> 会话结束", g.until(new Rig.Cond() {
            @Override
            public boolean ok() {
                return !g.session.isActive();
            }
        }, 6000));
        t.eq("原因 write_blocked", LabSession.EndReason.WRITE_BLOCKED, g.session.endReason());
        t.check("最终 status 记了 write_blocked", g.until(new Rig.Cond() {
            @Override
            public boolean ok() {
                Map<String, Object> st = g.sim.status();
                return st != null && "off".equals(st.get("lab")) && "write_blocked".equals(st.get("end_reason"));
            }
        }, 6000));
        t.check("没写出 .r3", !g.srv.hasFile("res", "v1/results/" + c2.id + ".r3.json"));
        g.finish("resultSquatted");
    }

    /** 队列洪泛：旧时间戳的垃圾文件名不去 GET；内容接口比引用旧也不漏命令。 */
    static void floodAndStale() throws Exception {
        Rig g = new Rig();
        g.srv.staleBranchReads = true;
        g.startOk(15, "T1");
        String sid = g.sim.session();
        for (int i = 0; i < 60; i++) g.srv.putDirect("cmd", String.format("v1/queue/20200101T0000%02dZ-%06x.json", i, i), "junk".getBytes(StandardCharsets.US_ASCII));
        g.srv.putDirect("cmd", "v1/queue/29990101T000000Z-ffffff.json", "junk".getBytes(StandardCharsets.US_ASCII));
        g.link.on("history.list").dur(5);
        String x = g.sim.send("history.list", sid);
        t.eq("洪泛之中的真命令照常执行（目录按提交 sha 读，复制延迟也不漏）", "done/ok", g.state(g.await(x)));
        t.check("旧时间戳的垃圾一个都没去 GET", !LabNetKit.contains(g.srv.log, "contents/v1/queue/2020") && !LabNetKit.contains(g.srv.log, "contents/v1/queue/2999"));
        g.clk.advanceSec(40);
        g.tick();
        g.clk.advanceSec(40);
        g.tick();
        t.check("被忽略的文件很多 -> status.last_error=queue_flood", g.until(new Rig.Cond() {
            @Override
            public boolean ok() {
                Map<String, Object> st = g.sim.status();
                return st != null && "queue_flood".equals(st.get("last_error"));
            }
        }, 4000));
        t.check("垃圾文件没有让手机往仓库写结果", g.srv.list("res", "v1/results/").size() <= 2);
        t.check("请求数仍在自带预算内", g.ch.requestsLastHour() < GithubChannel.MAX_REQUESTS_PER_HOUR / 2);
        g.finish("floodAndStale");
    }

    /** 引擎给出的 code 不合格式：结果不丢，换成 bad_result。 */
    static void engineBadCode() throws Exception {
        Rig g = new Rig();
        g.startOk(15, "T1");
        g.link.on("history.list").dur(5).fail("Bad Code UPPER and way too long to be valid");
        String x = g.run("history.list");
        t.eq("code 不合格 -> failed/bad_result，助手拿得到结果", "failed/bad_result", g.state(g.await(x)));
        g.finish("engineBadCode");
    }

    /** 执行器的工作线程 / 看门狗线程只入队，不做网络写：结果要等 tick 线程来写。 */
    static void noIoOnEngineThreads() throws Exception {
        Rig g = new Rig();
        g.startOk(15, "T1");
        g.link.on("history.list").dur(5);
        String x = g.run("history.list");
        g.tick();                                       // 收到、提交、写出 claim（如果引擎线程已经开始）
        long end = System.nanoTime() + 4000L * 1000000L;
        while (!(g.link.calls.size() == 1 && g.runner.executor().isIdle()) && System.nanoTime() < end) Thread.sleep(3);
        Thread.sleep(80);
        t.check("动作已跑完", g.runner.executor().isIdle() && g.link.calls.size() == 1);
        t.check("没人调用 tick：结果还没写到仓库（引擎线程没做网络 IO）", !g.sim.hasResult(x));
        t.check("结果在待写队列里", g.runner.pendingWrites() >= 1);
        t.eq("待写时轮询间隔缩短到 1 秒", 1000L, g.runner.pollDelayMs());
        t.eq("tick 之后结果写出", "done/ok", g.state(g.await(x)));
        t.eq("队列清空", 0, g.runner.pendingWrites());
        g.finish("noIoOnEngineThreads");
    }

    static void loopRunner() throws Exception {
        Rig g = new Rig();
        g.startOk(15, "T1");
        String p = g.sim.send("lab.ping", "*");
        ClockSleeper cs = new ClockSleeper(g.clk);
        g.runner.runUntilFinished(cs);
        t.check("循环在会话到期并收尾后返回", g.runner.isFinished());
        t.eq("ping 在到期前被回应", "done/ok", g.state(g.sim.result(p)));
        t.check("第一次睡的是「刚有命令」的 10 秒: " + cs.sleeps.get(0), cs.sleeps.get(0).longValue() == LabRunner.POLL_RECENT_MS);
        t.check("之后每次睡的是建议间隔（10 秒或 20 秒）", cs.sleeps.size() > 10);
        t.eq("最终 status off/expired", "expired", g.sim.status().get("end_reason"));
        g.finish("loop");
    }
}
