package com.xycs.vmbench.lab;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 动作白名单（手机端权威）。常量写在代码里，不在运行时读 JSON；
 * LabRegistryTest 把这里的每一项与 tools/lab-actions.json 逐字段比对，两边不一致测试就失败，
 * 所以增删动作要同时改表、本文件和测试里的快照。
 * 永不进白名单：任意 shell、send/sendCommand、importApk、install、ksu*、cloneVm、factoryReset、extraArgs、shareDir 写、
 * setGfxMode、任何改系统状态的 root 命令、任何路径/URL/脚本类参数。
 */
public final class ActionRegistry {
    public static final String T0 = "T0", T1 = "T1", T2 = "T2", TR = "TR";
    public static final List<String> TIERS = Collections.unmodifiableList(Arrays.asList(T0, T1, T2, TR));
    public static final List<String> MUTEX_GROUPS = Collections.unmodifiableList(Arrays.asList("none", "vm", "gpu", "root"));
    /** 动作名格式，与 lab-actions.json 的 name_re 一致。 */
    public static final Pattern NAME_RE = Pattern.compile("[a-z0-9_.]{1,32}");
    /** 命令 id 的格式（cancel 的 target 参数也用它）。 */
    public static final Pattern ID_RE = Pattern.compile("[0-9]{8}T[0-9]{6}Z-[0-9a-f]{6}");

    private static final Map<String, ActionSpec> BY_NAME;
    private static final List<ActionSpec> ALL;

    private static final Map<String, ActionSpec> TMP = new LinkedHashMap<String, ActionSpec>();

    private ActionRegistry() {}

    static {
        // ---- T0 ----
        add("lab.ping", "T0", true, false, "none", 10);
        add("lab.selftest", "T0", false, false, "none", 30);
        add("lab.off", "T0", false, false, "none", 10);
        add("device.facts", "T0", true, false, "none", 20);
        add("engine.status", "T0", false, false, "none", 15);
        add("digest.collect", "T0", false, false, "none", 30, e("scope", "current", "current", "vm", "none"), so("vm", "^(first|[a-z0-9]{4,32})$"), i("maxChars", 2000, 24000, 24000));
        add("log.tail", "T0", false, false, "none", 30, e("source", "console", "console", "errors", "boot_digest", "last_fail", "crash"), i("lines", 1, 400, 100));
        add("frame.stats", "T0", false, false, "none", 60, i("windowSec", 1, 30, 5));
        add("history.list", "T0", false, false, "none", 10, i("n", 1, 50, 10));
        add("cancel", "T0", false, false, "none", 10, id("target"));
        // ---- T1 ----
        add("vm.boot", "T1", false, false, "vm", 660, s("vm", "^(first|[a-z0-9]{4,32})$", "first"), e("mode", "safe", "safe", "fast"), b("cohostTest", false), i("waitSec", 30, 600, 300), b("digest", false));
        add("vm.stop", "T1", false, false, "vm", 90, e("how", "shutdown", "shutdown", "force"));
        add("vm.restart", "T1", false, false, "vm", 330);
        add("bench.m0", "T1", false, false, "vm", 370, i("settleMaxSec", 0, 120, 60));
        add("bench.m0.both", "T1", false, false, "vm", 630);
        add("bench.mech", "T1", false, false, "vm", 300, e("target", "host", "host", "uml"));
        add("cohost.m1", "T1", false, false, "vm", 90);
        add("cohost.c0", "T1", false, false, "vm", 90);
        add("gpu.g0a", "T1", false, false, "gpu", 120);
        add("gpu.g2", "T1", false, false, "gpu", 330, i("waitSec", 30, 300, 120));
        add("vm.netdiag", "T1", false, false, "vm", 60);
        add("vm.scene", "T1", false, false, "vm", 360);
        add("vm.check", "T1", false, false, "vm", 420);
        add("vm.smooth", "T1", false, true, "vm", 360, b("autoSwipe", false));
        // ---- T2 ----
        add("gpu.g0b", "T2", false, true, "gpu", 150, b("ramp", false));
        add("gpu.g0c", "T2", false, false, "gpu", 240);
        add("gpu.qti", "T2", false, false, "gpu", 240);
        // ---- TR ----
        add("root.virt", "TR", false, false, "root", 30);
        add("root.cpufreq", "TR", false, false, "root", 30);
        add("root.thermal", "TR", false, false, "root", 30);
        add("root.selinux", "TR", false, false, "root", 30);
        add("root.sample", "TR", false, false, "root", 150, e("what", "thermal", "thermal", "cpufreq"), i("seconds", 5, 120, 30), i("stepSec", 1, 10, 2));
        BY_NAME = Collections.unmodifiableMap(new LinkedHashMap<String, ActionSpec>(TMP));
        ALL = Collections.unmodifiableList(new ArrayList<ActionSpec>(TMP.values()));
        TMP.clear();
    }

    private static void add(String name, String tier, boolean anySession, boolean fg, String mutex, int timeoutS, ParamSpec... ps) {
        if (!NAME_RE.matcher(name).matches()) throw new IllegalStateException("动作名不合法: " + name);
        if (TMP.put(name, new ActionSpec(name, tier, anySession, fg, mutex, timeoutS, ps)) != null) {
            throw new IllegalStateException("动作名重复: " + name);
        }
    }

    private static ParamSpec i(String n, int min, int max, int def) {
        return ParamSpec.intP(n, min, max, def);
    }

    private static ParamSpec e(String n, String def, String... values) {
        return ParamSpec.enumP(n, def, values);
    }

    private static ParamSpec b(String n, boolean def) {
        return ParamSpec.boolP(n, def);
    }

    private static ParamSpec s(String n, String re, String def) {
        return ParamSpec.strP(n, re, def, false);
    }

    private static ParamSpec so(String n, String re) {
        return ParamSpec.strP(n, re, null, true);
    }

    private static ParamSpec id(String n) {
        return ParamSpec.idP(n);
    }

    /** 不在表里返回 null。 */
    public static ActionSpec get(String name) {
        return BY_NAME.get(name);
    }

    /** 按数据表顺序（T0、T1、T2、TR）。 */
    public static List<ActionSpec> all() {
        return ALL;
    }

    /** 优先动作：队列满时仍然接收（取消和远程关闭不能被排队挡住）。 */
    public static boolean isPriority(String name) {
        return "cancel".equals(name) || "lab.off".equals(name);
    }
}
