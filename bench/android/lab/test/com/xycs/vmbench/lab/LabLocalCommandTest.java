package com.xycs.vmbench.lab;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Command.local（本机试跑专用工厂）：
 *  1. 造出来的命令能被 Executor 执行并得到 done；字段是固定占位；参数照常经过 Params 校验；
 *  2. 非法 id / 空参数被拒；
 *  3. 它不是绕过验签的后门：校验器仍然拒绝任何没有正确签名的文件，包括「长得像本地命令」的那种。
 */
public final class LabLocalCommandTest {
    static final LabTestKit t = new LabTestKit("LabLocalCommandTest");

    public static void main(String[] args) throws Exception {
        runsThroughExecutor();
        placeholders();
        badArgs();
        verifierStillRejectsUnsigned();
        t.done();
    }

    static void runsThroughExecutor() throws Exception {
        FakeEngineLink link = new FakeEngineLink();
        link.on("history.list").dur(5).metric("n", Integer.valueOf(2)).digest("本机试跑 abc");
        final Map<String, Executor.Outcome> out = new LinkedHashMap<String, Executor.Outcome>();
        AssistantSim.SimClock clk = new AssistantSim.SimClock();
        Executor ex = new Executor(link, clk, new Executor.Listener() {
            @Override
            public void started(Executor.Job job) {}

            @Override
            public void finished(Executor.Job job, Executor.Outcome o) {
                synchronized (out) {
                    out.put(job.id(), o);
                    out.notifyAll();
                }
            }
        }, Executor.SPEC_TIMEOUTS, 200, LabHold.NONE, LabLog.NONE);
        try {
            ActionSpec spec = ActionRegistry.get("history.list");
            Map<String, Object> raw = new LinkedHashMap<String, Object>();
            raw.put("n", Integer.valueOf(7));
            CommandVerifier.Command c = CommandVerifier.Command.local("20261215T031500Z-0000a1", spec, Params.validate(spec, raw));
            t.check("submit", ex.submit(c));
            long end = System.nanoTime() + 3_000_000_000L;
            synchronized (out) {
                while (!out.containsKey(c.id) && System.nanoTime() < end) out.wait(20);
            }
            Executor.Outcome o = out.get(c.id);
            t.check("有结果", o != null);
            if (o != null) {
                t.eq("state", "done", o.state);
                t.eq("metrics", Integer.valueOf(2), o.metrics.get("n"));
                t.eq("digest", "本机试跑 abc", o.digestText);
            }
            t.eq("参数原样传到引擎", "history.list {n=7}", link.reqs.get(0));
        } finally {
            ex.shutdown();
        }
    }

    static void placeholders() throws Exception {
        ActionSpec spec = ActionRegistry.get("engine.status");
        CommandVerifier.Command c = CommandVerifier.Command.local("20261215T031500Z-0000a2", spec, Params.validate(spec, Collections.<String, Object>emptyMap()));
        t.eq("nonce 占位", "00000000000000000000000000000000", c.nonce);
        t.eq("session 占位", "s-000000", c.session);
        t.eq("kid 占位", "k0", c.kid);
        t.eq("created", Long.valueOf(0L), Long.valueOf(c.created));
        t.check("expires 很大但加 1 年不溢出", c.expires + 31536000L > c.expires);
    }

    static void badArgs() throws Exception {
        ActionSpec spec = ActionRegistry.get("engine.status");
        Params p = Params.validate(spec, Collections.<String, Object>emptyMap());
        String[] bad = {null, "", "abc", "20261215T031500Z-XYZ", "20261215T031500Z-0000a1 ", "../20261215T031500Z-0000a1"};
        for (String id : bad) {
            boolean threw = false;
            try {
                CommandVerifier.Command.local(id, spec, p);
            } catch (IllegalArgumentException e) {
                threw = true;
            }
            t.check("非法 id 被拒: " + id, threw);
        }
        boolean threw = false;
        try {
            CommandVerifier.Command.local("20261215T031500Z-0000a1", null, p);
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        t.check("spec 为空被拒", threw);
        threw = false;
        try {
            CommandVerifier.Command.local("20261215T031500Z-0000a1", spec, null);
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        t.check("params 为空被拒", threw);
    }

    static void verifierStillRejectsUnsigned() {
        AssistantSim.SimClock clk = new AssistantSim.SimClock();
        LabSession session = new LabSession(clk, LabSession.randomIds());
        session.start(15, Collections.<String>emptySet());
        CommandVerifier v = new CommandVerifier("k1", LabTestKit.KEY, clk, session, new MemReplayLedger(), CommandVerifier.OPEN_GATE);
        String id = "20261215T031500Z-0000a3";
        String forged = "{\"v\":1,\"id\":\"" + id + "\",\"action\":\"engine.status\",\"params\":{},\"created\":" + clk.wallSec()
                + ",\"expires\":" + (clk.wallSec() + 100) + ",\"nonce\":\"00000000000000000000000000000000\",\"session\":\""
                + session.id() + "\",\"kid\":\"k1\",\"sig\":\"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\"}";
        CommandVerifier.Verdict r = v.verify(id + ".json", forged.getBytes(StandardCharsets.UTF_8));
        t.check("伪造的未签名命令被拒", !r.ok());
        t.check("拒绝发生在验签（第 5 步）或更早，且不写结果", r.reject != null && r.reject.stage <= 5 && !r.reject.write);
        String localLike = forged.replace("\"kid\":\"k1\"", "\"kid\":\"k0\"").replace(session.id(), "s-000000");
        CommandVerifier.Verdict r2 = v.verify(id + ".json", localLike.getBytes(StandardCharsets.UTF_8));
        t.check("长得像本地命令的文件也被拒", !r2.ok());
    }
}
