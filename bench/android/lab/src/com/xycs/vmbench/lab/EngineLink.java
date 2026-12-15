package com.xycs.vmbench.lab;

import java.util.Collections;
import java.util.Map;

/**
 * 实验室通道与引擎之间唯一的接口（纯 Java）。真机上由 Messenger 实现（:lab 进程 -> 主进程的引擎服务），
 * 测试里是 FakeEngineLink。实现不许把命令里的任何字符串拼进 shell 或路径：动作名与类型化参数是唯一入口。
 */
public interface EngineLink {
    /** 取消标志：Executor 在超时 / 用户取消 / 会话结束时置位；engine 动作应协作式地尽快返回。 */
    final class Cancel {
        private volatile String reason;

        public void request(String why) {
            if (reason == null) reason = why;
        }

        public boolean isCancelled() {
            return reason != null;
        }

        /** 第一个取消原因：timeout / user / session_end；没取消为 null。 */
        public String reason() {
            return reason;
        }
    }

    /** 要执行的一条动作。 */
    final class Request {
        public final String id, action;
        public final ActionSpec spec;
        public final Params params;

        public Request(String id, ActionSpec spec, Params params) {
            this.id = id;
            this.action = spec.name;
            this.spec = spec;
            this.params = params;
        }
    }

    /**
     * 引擎返回的结果。state 只能是 done / failed / cancelled；metrics 只放 Integer / Boolean / 短 ASCII 串；
     * digestText 是给旁文件的文本（可含中文），会经 Redactor。
     */
    final class Result {
        public final String state, code, detail;
        public final Map<String, Object> metrics;
        public final String digestText;

        public Result(String state, String code, String detail, Map<String, Object> metrics, String digestText) {
            this.state = state;
            this.code = code;
            this.detail = detail == null ? "" : detail;
            this.metrics = metrics == null ? Collections.<String, Object>emptyMap() : metrics;
            this.digestText = digestText;
        }

        public static Result done(Map<String, Object> metrics, String digestText) {
            return new Result("done", "ok", "", metrics, digestText);
        }

        public static Result failed(String code, String detail) {
            return new Result("failed", code, detail, null, null);
        }
    }

    /** 设备摘要（进结果的 device 字段）。 */
    final class Device {
        public final int batteryPct, tempC10, thermal;
        public final String screen;

        public Device(int batteryPct, int tempC10, int thermal, String screen) {
            this.batteryPct = batteryPct;
            this.tempC10 = tempC10;
            this.thermal = thermal;
            this.screen = screen;
        }
    }

    /** 阻塞执行。引擎死了抛 EngineDiedException；被 Executor 中断抛 InterruptedException。 */
    Result run(Request req, Cancel cancel) throws EngineDiedException, InterruptedException;

    /**
     * 尽力取消正在执行的动作（可能无效：gpu.* 只能等跑完）。不阻塞、不抛异常。
     * 注意：cancel(id) 可能比 run 先到（取消发生在 run 真正开始之前，这次调用就丢了）。
     * 所以 run 的实现必须在开头、以及每个长耗时步骤之间检查 cancel.isCancelled()，不能只靠 cancel(id)。
     */
    void cancel(String id);

    /** App 是否在前台（亮屏、停在实验室页）：fg 类动作的前提。 */
    boolean foreground();

    /** 引擎侧（比如用户在界面上手点的）占着这个互斥组就返回非 null 的说明（如 "vm_ui"），空闲返回 null。 */
    String mutexBusy(String group);

    /** 当前设备摘要；没有就返回 null。 */
    Device device();
}
