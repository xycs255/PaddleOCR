package com.xycs.vmbench.lab;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * tools/lab-actions.json（动作白名单，Java/Python 同源）的结构检查：名字、档位、互斥组、参数范围、默认值，
 * 以及 SPEC 里「哪些动作可以用 session=*」「哪些必须前台」「T2/TR 里是哪些」的快照。
 * 增删动作要同时改表和这里的快照。
 */
public final class LabActionsTableTest {
    static int pass, fail;

    static void check(String name, boolean ok) {
        if (ok) pass++;
        else {
            fail++;
            System.out.println("  失败: " + name);
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> m(Object o) {
        return (Map<String, Object>) o;
    }

    @SuppressWarnings("unchecked")
    static List<Object> l(Object o) {
        return (List<Object>) o;
    }

    static String names(Map<String, Object> doc, String tier) {
        StringBuilder sb = new StringBuilder();
        for (Object a : l(doc.get("actions"))) {
            Map<String, Object> x = m(a);
            if (tier == null || tier.equals(x.get("tier"))) sb.append(sb.length() > 0 ? "," : "").append(x.get("name"));
        }
        return sb.toString();
    }

    public static void main(String[] args) throws IOException {
        String tools = System.getProperty("lab.tools", "bench/android/lab/tools");
        // 数据表比命令嵌套深（对象 > actions > 动作 > params > 参数），用放宽的深度解析
        Map<String, Object> doc = Json.parseObject(Files.readAllBytes(Paths.get(tools, "lab-actions.json")), 1 << 20, 8);
        Pattern nameRe = Pattern.compile((String) doc.get("name_re"));
        Set<String> tiers = m(doc.get("tiers")).keySet();
        Set<String> groups = new HashSet<String>();
        for (Object g : l(doc.get("mutex_groups"))) groups.add((String) g);
        check("档位集合", tiers.toString().equals("[T0, T1, T2, TR]"));
        check("T0/T1 默认勾，T2/TR 默认不勾",
                Boolean.TRUE.equals(m(m(doc.get("tiers")).get("T0")).get("default_on"))
                        && Boolean.TRUE.equals(m(m(doc.get("tiers")).get("T1")).get("default_on"))
                        && Boolean.FALSE.equals(m(m(doc.get("tiers")).get("T2")).get("default_on"))
                        && Boolean.FALSE.equals(m(m(doc.get("tiers")).get("TR")).get("default_on")));
        Set<String> seen = new HashSet<String>();
        for (Object o : l(doc.get("actions"))) {
            Map<String, Object> a = m(o);
            String n = (String) a.get("name");
            check(n + " 名字合法", nameRe.matcher(n).matches());
            check(n + " 名字唯一", seen.add(n));
            check(n + " 档位", tiers.contains(a.get("tier")));
            check(n + " 互斥组", groups.contains(a.get("mutex")));
            check(n + " 字段类型", a.get("any_session") instanceof Boolean && a.get("fg") instanceof Boolean && a.get("timeout_s") instanceof Integer);
            int to = (Integer) a.get("timeout_s");
            check(n + " 超时范围", to >= 1 && to <= 900);
            Map<String, Object> ps = m(a.get("params"));
            check(n + " 参数 <= 8 个", ps.size() <= 8);
            for (Map.Entry<String, Object> e : ps.entrySet()) {
                String pn = n + "." + e.getKey();
                Map<String, Object> p = m(e.getValue());
                String t = (String) p.get("t");
                check(pn + " 参数名只含字母数字", Pattern.matches("[A-Za-z][A-Za-z0-9]{0,23}", e.getKey()));
                if ("int".equals(t)) {
                    int lo = (Integer) p.get("min"), hi = (Integer) p.get("max"), d = (Integer) p.get("def");
                    check(pn + " int 范围", lo <= d && d <= hi);
                } else if ("enum".equals(t)) {
                    check(pn + " enum 默认值在列表里", l(p.get("values")).contains(p.get("def")) && !l(p.get("values")).isEmpty());
                } else if ("bool".equals(t)) {
                    check(pn + " bool 默认值", p.get("def") instanceof Boolean);
                } else if ("str".equals(t)) {
                    check(pn + " str 有正则", p.get("re") instanceof String && Pattern.compile((String) p.get("re")) != null);
                    check(pn + " str 默认值符合正则或 optional",
                            Boolean.TRUE.equals(p.get("optional")) || Pattern.matches((String) p.get("re"), (String) p.get("def")));
                } else if ("id".equals(t)) {
                    check(pn + " id 无默认值", !p.containsKey("def"));
                } else {
                    check(pn + " 未知类型 " + t, false);
                }
            }
        }
        // 快照
        check("T0 动作", names(doc, "T0").equals("lab.ping,lab.selftest,lab.off,device.facts,engine.status,digest.collect,log.tail,frame.stats,history.list,cancel"));
        check("T1 动作", names(doc, "T1").equals("vm.boot,vm.stop,vm.restart,bench.m0,bench.m0.both,bench.mech,cohost.m1,cohost.c0,gpu.g0a,gpu.g2,vm.netdiag,vm.scene,vm.check,vm.smooth"));
        check("T2 动作", names(doc, "T2").equals("gpu.g0b,gpu.g0c,gpu.qti"));
        check("TR 动作", names(doc, "TR").equals("root.virt,root.cpufreq,root.thermal,root.selinux,root.sample"));
        StringBuilder any = new StringBuilder(), fg = new StringBuilder();
        for (Object o : l(doc.get("actions"))) {
            Map<String, Object> a = m(o);
            if (Boolean.TRUE.equals(a.get("any_session"))) any.append(a.get("name")).append(' ');
            if (Boolean.TRUE.equals(a.get("fg"))) fg.append(a.get("name")).append(' ');
        }
        check("只有 lab.ping / device.facts 可用 session=*", any.toString().equals("lab.ping device.facts "));
        check("前台动作", fg.toString().equals("vm.smooth gpu.g0b "));
        check("动作总数 32", seen.size() == 32);
        // 永不进白名单的名字
        String[] never = {"shell", "exec", "send", "sendCommand", "importApk", "install", "cloneVm", "factoryReset", "setGfxMode", "extraArgs", "shareDir"};
        boolean clean = true;
        for (String s : seen) for (String x : never) if (s.toLowerCase().contains(x.toLowerCase())) clean = false;
        check("白名单里没有明令禁止的名字", clean);
        System.out.println("LabActionsTableTest: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }
}
