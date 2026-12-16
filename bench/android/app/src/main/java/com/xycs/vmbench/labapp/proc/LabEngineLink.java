package com.xycs.vmbench.labapp.proc;

import com.xycs.vmbench.lab.ActionRegistry;
import com.xycs.vmbench.lab.ActionSpec;
import com.xycs.vmbench.lab.EngineDiedException;
import com.xycs.vmbench.lab.EngineLink;
import com.xycs.vmbench.lab.LabClock;
import com.xycs.vmbench.lab.Params;
import com.xycs.vmbench.lab.Redactor;
import com.xycs.vmbench.labapp.LabProtocol;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 包在 {@link EngineConn}（到主进程的 Messenger）外面的装饰器，核心 Executor 看到的就是它：
 * 1. 路由：root.* 在 :lab 里就地做（{@link RootRunner}），history.list 读本地历史，其余发给主进程；
 * 2. 守卫：热状态 >= MODERATE 时重型（T2）动作不跑，电量 < 20% 且没充电时不跑（blocked:thermal / blocked:low_battery）；
 * 3. 文字门：「文字回传」没开时，受门限制的动作的结果文字一律丢掉（主进程那边还有一道，这里是纵深防御）；
 * 4. 历史：run 前后各记一次，只存动作名 / 状态 / 码 / 耗时 / 结果首行（经 Redactor、纯 ASCII、<=120 字符），不存参数原文。
 * 它不引用任何引擎类。
 */
public final class LabEngineLink implements EngineLink {
    public static final String B_LOW_BATTERY = "blocked:low_battery";

    /** root.* 动作的执行者（真实现是 RootProbe；这里留接缝好测）。 */
    public interface RootRunner {
        Result run(ActionSpec spec, Params p, Cancel cancel) throws InterruptedException;
    }

    private final EngineLink down;
    private final RootRunner root;
    private final LabHistory history;
    private final Redactor red;
    private final SafetyMonitor.Source dev;
    private final DeviceReader deviceReader;
    private final LabClock clock;
    private final boolean textReturn;
    private volatile String session = "";
    private volatile String current = "";

    /** 设备摘要的来源（真机是 DeviceProbe；测试里是假的）。 */
    public interface DeviceReader {
        Device read();
    }

    public LabEngineLink(EngineLink down, RootRunner root, LabHistory history, Redactor red, SafetyMonitor.Source dev,
            DeviceReader deviceReader, LabClock clock, boolean textReturn) {
        this.down = down;
        this.root = root;
        this.history = history;
        this.red = red;
        this.dev = dev;
        this.deviceReader = deviceReader;
        this.clock = clock;
        this.textReturn = textReturn;
    }

    public void setSession(String id) {
        this.session = id == null ? "" : id;
    }

    /** 正在跑的动作名；空闲是 ""。 */
    public String currentAction() {
        return current;
    }

    @Override
    public Result run(Request req, Cancel cancel) throws EngineDiedException, InterruptedException {
        long t0 = clock.elapsedMs();
        current = req.action;
        Result r = null;
        String died = null;
        try {
            r = route(req, cancel);
            r = textGate(req, r);
            return r;
        } catch (EngineDiedException e) {
            died = "engine_died";
            throw e;
        } finally {
            current = "";
            record(req, r, died, t0);
        }
    }

    private Result route(Request req, Cancel cancel) throws EngineDiedException, InterruptedException {
        ActionSpec spec = req.spec;
        boolean local = "history.list".equals(spec.name);
        if (!local) {
            if (ActionRegistry.T2.equals(spec.tier) && SafetyMonitor.blocksHeavy(dev.thermalStatus())) {
                return Result.failed(LabProtocol.B_THERMAL, "thermal");
            }
            if (SafetyMonitor.lowBattery(dev.batteryPct(), dev.charging())) return Result.failed(B_LOW_BATTERY, "battery");
        }
        if (spec.name.startsWith("root.")) {
            if (root == null) return Result.failed(LabProtocol.B_ROOT, "none");
            return root.run(spec, req.params, cancel);
        }
        if (local) return historyList(req.params);
        return down.run(req, cancel);
    }

    private Result historyList(Params p) {
        int n = p.has("n") ? p.getInt("n") : 10;
        List<LabHistory.Row> rows = history.recent(n);
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("rows", Integer.valueOf(rows.size()));
        return Result.done(m, LabHistory.formatLines(rows));
    }

    private Result textGate(Request req, Result r) {
        if (textReturn || r == null || r.digestText == null) return r;
        boolean digest = req.params.has("digest") && Boolean.TRUE.equals(req.params.asMap().get("digest"));
        if (!LabProtocol.isTextGated(req.action, digest)) return r;
        Map<String, Object> m = new LinkedHashMap<String, Object>(r.metrics);
        if (m.size() < LabProtocol.MAX_METRICS) m.put("text_off", Integer.valueOf(1));
        return new Result(r.state, r.code, r.detail, m, null);
    }

    private void record(Request req, Result r, String died, long t0) {
        try {
            long ms = Math.max(0, Math.min(Integer.MAX_VALUE, clock.elapsedMs() - t0));
            String state = died != null ? died : r == null ? "error" : r.state;
            String code = died != null ? died : r == null ? "error" : r.code;
            String first = "";
            if (r != null) first = firstLine(r.digestText != null && !r.digestText.isEmpty() ? r.digestText : r.detail);
            history.append(new LabHistory.Row(clock.wallSec(), session, req.action, state, code, (int) ms, first));
        } catch (IOException | RuntimeException e) {
            // 历史写不进去（磁盘满等）不影响执行
        }
    }

    private String firstLine(String text) {
        if (text == null) return "";
        String line = "";
        int from = 0;
        while (from < text.length()) {
            int nl = text.indexOf('\n', from);
            String l = (nl < 0 ? text.substring(from) : text.substring(from, nl)).trim();
            if (!l.isEmpty()) {
                line = l;
                break;
            }
            if (nl < 0) break;
            from = nl + 1;
        }
        if (line.length() > 400) line = line.substring(0, 400);
        return LabHistory.ascii(red.redact(line).text, LabHistory.FIRST_MAX);
    }

    @Override
    public void cancel(String id) {
        down.cancel(id);
    }

    @Override
    public boolean foreground() {
        return down.foreground();
    }

    @Override
    public String mutexBusy(String group) {
        return down.mutexBusy(group);
    }

    @Override
    public Device device() {
        return deviceReader == null ? down.device() : deviceReader.read();
    }
}
