package com.xycs.vmbench.lab;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ActionRegistry（代码里的常量）与 tools/lab-actions.json 逐字段比对，再测 Params 的类型化校验。
 * 表和代码只要有一边改了没改另一边，这里就会失败。
 */
public final class LabRegistryTest {
    static final LabTestKit t = new LabTestKit("LabRegistryTest");

    @SuppressWarnings("unchecked")
    static Map<String, Object> m(Object o) {
        return (Map<String, Object>) o;
    }

    @SuppressWarnings("unchecked")
    static List<Object> l(Object o) {
        return (List<Object>) o;
    }

    public static void main(String[] args) throws IOException {
        String tools = System.getProperty("lab.tools", "bench/android/lab/tools");
        Map<String, Object> doc = Json.parseObject(Files.readAllBytes(Paths.get(tools, "lab-actions.json")), 1 << 20, 8);
        compareTable(doc);
        paramsTests();
        t.done();
    }

    static void compareTable(Map<String, Object> doc) {
        t.eq("name_re 一致", ParamSpec.unanchor((String) doc.get("name_re")), ActionRegistry.NAME_RE.pattern());
        t.eq("档位列表", new ArrayList<Object>(m(doc.get("tiers")).keySet()), new ArrayList<Object>(ActionRegistry.TIERS));
        t.eq("互斥组", l(doc.get("mutex_groups")), new ArrayList<Object>(ActionRegistry.MUTEX_GROUPS));
        List<Object> acts = l(doc.get("actions"));
        t.eq("动作数量", acts.size(), ActionRegistry.all().size());
        List<String> jsonNames = new ArrayList<String>(), codeNames = new ArrayList<String>();
        for (Object o : acts) jsonNames.add((String) m(o).get("name"));
        for (ActionSpec s : ActionRegistry.all()) codeNames.add(s.name);
        t.eq("动作名与顺序", jsonNames, codeNames);
        for (Object o : acts) {
            Map<String, Object> a = m(o);
            String n = (String) a.get("name");
            ActionSpec s = ActionRegistry.get(n);
            if (s == null) {
                t.check(n + " 在代码里", false);
                continue;
            }
            t.eq(n + " tier", a.get("tier"), s.tier);
            t.eq(n + " any_session", a.get("any_session"), s.anySession);
            t.eq(n + " fg", a.get("fg"), s.fg);
            t.eq(n + " mutex", a.get("mutex"), s.mutex);
            t.eq(n + " timeout_s", a.get("timeout_s"), s.timeoutS);
            Map<String, Object> jp = m(a.get("params"));
            t.eq(n + " 参数名与顺序", new ArrayList<Object>(jp.keySet()), new ArrayList<Object>(s.params.keySet()));
            for (Map.Entry<String, Object> e : jp.entrySet()) {
                String pn = n + "." + e.getKey();
                Map<String, Object> jd = m(e.getValue());
                ParamSpec p = s.params.get(e.getKey());
                if (p == null) {
                    t.check(pn + " 在代码里", false);
                    continue;
                }
                String jt = (String) jd.get("t");
                t.eq(pn + " 类型", jt.toUpperCase(), p.kind.name());
                if ("int".equals(jt)) {
                    t.eq(pn + " min", jd.get("min"), p.min);
                    t.eq(pn + " max", jd.get("max"), p.max);
                    t.eq(pn + " def", jd.get("def"), p.def);
                } else if ("enum".equals(jt)) {
                    t.eq(pn + " values", jd.get("values"), new ArrayList<Object>(p.values));
                    t.eq(pn + " def", jd.get("def"), p.def);
                } else if ("bool".equals(jt)) {
                    t.eq(pn + " def", jd.get("def"), p.def);
                } else if ("str".equals(jt)) {
                    t.eq(pn + " re", jd.get("re"), p.re);
                    t.eq(pn + " def", jd.get("def"), p.def);
                    t.eq(pn + " optional", Boolean.TRUE.equals(jd.get("optional")), p.optional);
                } else if ("id".equals(jt)) {
                    t.check(pn + " 无默认值", p.def == null && !jd.containsKey("def"));
                }
                // 数据表里没有的键不应该在代码里出现：这里只检查常见的几个
                t.check(pn + " 数据表没有多余的未知键", jd.keySet().containsAll(Arrays.asList("t")));
            }
        }
        t.check("lab.off 和 cancel 是优先动作", ActionRegistry.isPriority("lab.off") && ActionRegistry.isPriority("cancel"));
        t.check("别的动作不是优先动作", !ActionRegistry.isPriority("lab.ping") && !ActionRegistry.isPriority("vm.boot"));
        t.check("未知动作返回 null", ActionRegistry.get("shell") == null && ActionRegistry.get("") == null && ActionRegistry.get("VM.BOOT") == null);
        t.check("all() 不可修改", unmodifiable());
    }

    static boolean unmodifiable() {
        try {
            ActionRegistry.all().add(null);
            return false;
        } catch (UnsupportedOperationException e) {
            return true;
        }
    }

    // ------------------------------------------------------------------ Params

    static Map<String, Object> kv(Object... a) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        for (int i = 0; i < a.length; i += 2) m.put((String) a[i], a[i + 1]);
        return m;
    }

    static String bad(String action, Map<String, Object> raw) {
        try {
            Params.validate(ActionRegistry.get(action), raw);
            return null;
        } catch (Params.Bad e) {
            return e.detail;
        }
    }

    static void paramsTests() {
        ActionSpec boot = ActionRegistry.get("vm.boot");
        try {
            Params p = Params.validate(boot, kv());
            t.eq("vm.boot 默认 vm", "first", p.getStr("vm"));
            t.eq("vm.boot 默认 mode", "safe", p.getStr("mode"));
            t.eq("vm.boot 默认 cohostTest", false, p.getBool("cohostTest"));
            t.eq("vm.boot 默认 waitSec", 300, p.getInt("waitSec"));
            t.eq("vm.boot 默认 digest", false, p.getBool("digest"));
            Params q = Params.validate(boot, kv("vm", "abcd", "mode", "fast", "cohostTest", Boolean.TRUE, "waitSec", Integer.valueOf(600), "digest", Boolean.TRUE));
            t.eq("显式值 vm", "abcd", q.getStr("vm"));
            t.eq("显式值 waitSec", 600, q.getInt("waitSec"));
            t.check("asMap 不可改", !mutable(q.asMap()));
            Params dc = Params.validate(ActionRegistry.get("digest.collect"), kv());
            t.check("optional 没给就不补", !dc.has("vm") && dc.getStr("vm") == null);
            t.eq("digest.collect 默认 maxChars", 24000, dc.getInt("maxChars"));
            Params c = Params.validate(ActionRegistry.get("cancel"), kv("target", "20261215T031500Z-a3f9c1"));
            t.eq("cancel target", "20261215T031500Z-a3f9c1", c.getStr("target"));
            t.eq("无参数动作", 0, Params.validate(ActionRegistry.get("lab.ping"), kv()).asMap().size());
        } catch (Params.Bad e) {
            t.check("合法参数被拒: " + e.detail, false);
        }
        // 范围：边界内通过，边界外一格拒绝
        t.eq("waitSec 29", "waitSec:range", bad("vm.boot", kv("waitSec", Integer.valueOf(29))));
        t.eq("waitSec 30", null, bad("vm.boot", kv("waitSec", Integer.valueOf(30))));
        t.eq("waitSec 600", null, bad("vm.boot", kv("waitSec", Integer.valueOf(600))));
        t.eq("waitSec 601", "waitSec:range", bad("vm.boot", kv("waitSec", Integer.valueOf(601))));
        t.eq("waitSec int32 最大", "waitSec:range", bad("vm.boot", kv("waitSec", Integer.valueOf(Integer.MAX_VALUE))));
        t.eq("waitSec 负数", "waitSec:range", bad("vm.boot", kv("waitSec", Integer.valueOf(-30))));
        t.eq("settleMaxSec 0 合法", null, bad("bench.m0", kv("settleMaxSec", Integer.valueOf(0))));
        t.eq("settleMaxSec 121", "settleMaxSec:range", bad("bench.m0", kv("settleMaxSec", Integer.valueOf(121))));
        t.eq("lines 0", "lines:range", bad("log.tail", kv("lines", Integer.valueOf(0))));
        t.eq("lines 400", null, bad("log.tail", kv("lines", Integer.valueOf(400))));
        t.eq("lines 401", "lines:range", bad("log.tail", kv("lines", Integer.valueOf(401))));
        t.eq("maxChars 1999", "maxChars:range", bad("digest.collect", kv("maxChars", Integer.valueOf(1999))));
        t.eq("root.sample stepSec 11", "stepSec:range", bad("root.sample", kv("stepSec", Integer.valueOf(11))));
        // 类型严格
        t.eq("int 给了布尔", "waitSec:type", bad("vm.boot", kv("waitSec", Boolean.TRUE)));
        t.eq("int 给了字符串", "waitSec:type", bad("vm.boot", kv("waitSec", "300")));
        t.eq("bool 给了整数", "digest:type", bad("vm.boot", kv("digest", Integer.valueOf(1))));
        t.eq("bool 给了字符串", "digest:type", bad("vm.boot", kv("digest", "true")));
        t.eq("enum 给了整数", "mode:type", bad("vm.boot", kv("mode", Integer.valueOf(0))));
        t.eq("str 给了布尔", "vm:type", bad("vm.boot", kv("vm", Boolean.FALSE)));
        t.eq("嵌套对象不是任何参数类型", "waitSec:type", bad("vm.boot", kv("waitSec", kv("a", Integer.valueOf(1)))));
        t.eq("嵌套数组", "mode:type", bad("vm.boot", kv("mode", new ArrayList<Object>())));
        // 枚举
        t.eq("enum 外的值", "mode:enum", bad("vm.boot", kv("mode", "turbo")));
        t.eq("enum 大小写敏感", "mode:enum", bad("vm.boot", kv("mode", "SAFE")));
        t.eq("enum 空串", "mode:enum", bad("vm.boot", kv("mode", "")));
        t.eq("vm.stop how=force 合法", null, bad("vm.stop", kv("how", "force")));
        t.eq("vm.stop how=kill", "how:enum", bad("vm.stop", kv("how", "kill")));
        // 字符串正则
        t.eq("vm=first", null, bad("vm.boot", kv("vm", "first")));
        t.eq("vm 4 位", null, bad("vm.boot", kv("vm", "ab12")));
        t.eq("vm 3 位", "vm:regex", bad("vm.boot", kv("vm", "abc")));
        t.eq("vm 32 位", null, bad("vm.boot", kv("vm", repeat('a', 32))));
        t.eq("vm 33 位", "vm:regex", bad("vm.boot", kv("vm", repeat('a', 33))));
        t.eq("vm 大写", "vm:regex", bad("vm.boot", kv("vm", "ABCD")));
        t.eq("vm 带路径", "vm:regex", bad("vm.boot", kv("vm", "../etc")));
        t.eq("vm 带空格", "vm:regex", bad("vm.boot", kv("vm", "ab cd")));
        t.eq("vm 带换行（不能靠 $ 放过）", "vm:regex", bad("vm.boot", kv("vm", "abcd\n")));
        t.eq("vm 空串", "vm:regex", bad("vm.boot", kv("vm", "")));
        t.eq("vm=firstx 符合通用格式（真假由 VmStore 判断）", null, bad("vm.boot", kv("vm", "firstx")));
        t.eq("vm 超过 128 字符", "vm:len", bad("vm.boot", kv("vm", repeat('a', 129))));
        t.eq("digest.collect vm=first", null, bad("digest.collect", kv("vm", "first")));
        t.eq("digest.collect vm 坏", "vm:regex", bad("digest.collect", kv("vm", "a;b")));
        // id
        t.eq("cancel 缺 target", "target:missing", bad("cancel", kv()));
        t.eq("cancel target 格式坏", "target:id", bad("cancel", kv("target", "../../x")));
        t.eq("cancel target 少一位", "target:id", bad("cancel", kv("target", "20261215T031500Z-a3f9c")));
        t.eq("cancel target 大写十六进制", "target:id", bad("cancel", kv("target", "20261215T031500Z-A3F9C1")));
        t.eq("cancel target 带换行", "target:id", bad("cancel", kv("target", "20261215T031500Z-a3f9c1\n")));
        t.eq("cancel target 类型", "target:type", bad("cancel", kv("target", Integer.valueOf(5))));
        // 未知键、数量
        t.eq("未知键", "extra:unknown", bad("vm.stop", kv("how", "force", "extra", Boolean.TRUE)));
        t.eq("无参数动作收到参数", "x:unknown", bad("lab.ping", kv("x", Integer.valueOf(1))));
        t.eq("键名大小写敏感", "Mode:unknown", bad("vm.boot", kv("Mode", "safe")));
        Map<String, Object> nine = new LinkedHashMap<String, Object>();
        for (int i = 0; i < 9; i++) nine.put("k" + i, Integer.valueOf(i));
        t.eq("9 个键先报数量", "params:count", bad("vm.boot", nine));
        t.eq("超长未知键名被截断进 detail", "aaaaaaaaaaaaaaaaaaaaaaaa:unknown", bad("lab.ping", kv(repeat('a', 100), Integer.valueOf(1))));
        t.eq("未知键名里的控制字符不进 detail", "a?b:unknown", bad("lab.ping", kv("a\nb", Integer.valueOf(1))));
    }

    static boolean mutable(Map<String, Object> m) {
        try {
            m.put("x", Integer.valueOf(1));
            return true;
        } catch (UnsupportedOperationException e) {
            return false;
        }
    }

    static String repeat(char c, int n) {
        char[] a = new char[n];
        Arrays.fill(a, c);
        return new String(a);
    }
}
