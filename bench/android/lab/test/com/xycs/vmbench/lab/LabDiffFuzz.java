package com.xycs.vmbench.lab;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/**
 * Python <-> Java 差分模糊测试（Java 一侧；Python 一侧是 tools/lab_difffuzz.py，本类负责调用它）。
 *
 * 两个方向，每个种子各 N 份文本：
 *   1. Python 出题（gen）并写下自己的判决 → Java 逐条重判：接受/拒绝、规范化字节、验签结果必须一致；
 *   2. Java 出题并写下自己的判决 → 调 Python 的 check 重判。
 * 文本包含：合法对象（随机空白、乱序键、刁钻字符串/整数边界）、带缺陷的文本（float、null、\\u 转义、非 ASCII、重复键、
 * 过深、尾逗号、缺括号……）、字节级随机变异，以及有效 / 被篡改 / 错前缀 / 类型不对的签名。
 *
 * 参数（-D）：lab.tools（tools 目录）、lab.work（工作目录，默认临时目录）、lab.python（默认 python3）、
 *            lab.fuzz.seeds（默认 1,2,3,4,5）、lab.fuzz.n（每个方向每个种子的条数，默认 4000）。
 */
public final class LabDiffFuzz {
    static final int MAXB = Json.DEFAULT_MAX_BYTES;
    static int compared, mismatches, javaAcc, javaRej, javaVerify1, pyAcc, pyRej, pyVerify1;
    static int failures;

    static void check(String name, boolean ok) {
        if (!ok) {
            failures++;
            System.out.println("  失败: " + name);
        }
    }

    // ---------- 判决 ----------
    static String[] evaluate(byte[] text, String pfx, byte[] key) {
        try {
            Map<String, Object> o = Json.parseObject(text, MAXB);
            byte[] p = "c".equals(pfx) ? Hmac.CMD_PREFIX : Hmac.RES_PREFIX;
            return new String[] {"A", Hmac.hex(Canon.canonical(o)), Hmac.verify(key, p, o) ? "1" : "0"};
        } catch (Json.ParseError e) {
            return new String[] {"R", "-", "-"};
        }
    }

    static String line(byte[] text, String pfx, byte[] key) {
        String[] v = evaluate(text, pfx, key);
        return Hmac.hex(text) + "\t" + v[0] + "\t" + v[1] + "\t" + v[2] + "\t" + pfx;
    }

    // ---------- 随机对象 ----------
    static final String SPECIAL = "\"\\/ {}[]:,-.~!u0n1te";
    static final int[] INTS = {0, 1, -1, 7, 127, 128, 255, 256, 65535, 65536, Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE - 1, Integer.MIN_VALUE + 1, 1797304500};

    static String rstr(Random r, int maxLen) {
        int[] caps = {0, 1, 2, 4, 8, maxLen};
        int n = r.nextInt(caps[r.nextInt(caps.length)] + 1);
        StringBuilder sb = new StringBuilder();
        boolean special = r.nextBoolean();
        for (int i = 0; i < n; i++) sb.append(special ? SPECIAL.charAt(r.nextInt(SPECIAL.length())) : (char) (0x20 + r.nextInt(0x5f)));
        return sb.toString();
    }

    static int rint(Random r) {
        double k = r.nextDouble();
        if (k < 0.4) return INTS[r.nextInt(INTS.length)];
        if (k < 0.7) return r.nextInt(2001) - 1000;
        return r.nextInt();
    }

    /** d = 父容器深度；md = 允许的最大容器深度（常规 4，偶尔放到 6 专门造过深的对象）。 */
    static Object rval(Random r, int d, int md) {
        double k = r.nextDouble();
        if (k < 0.25) return Integer.valueOf(rint(r));
        if (k < 0.4) return Boolean.valueOf(r.nextBoolean());
        if (k < 0.7 || d >= md) return rstr(r, 24);
        return k < 0.85 ? robj(r, d + 1, md) : rlist(r, d + 1, md);
    }

    static Map<String, Object> robj(Random r, int depth, int md) {
        int[] cnt = {0, 1, 2, 3, 4, 6, 8};
        int n = cnt[r.nextInt(cnt.length)];
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        for (int i = 0; i < n; i++) m.put(rstr(r, 10), rval(r, depth, md));
        return m;
    }

    static List<Object> rlist(Random r, int depth, int md) {
        int[] cnt = {0, 1, 2, 3, 5};
        int n = cnt[r.nextInt(cnt.length)];
        List<Object> l = new ArrayList<Object>();
        for (int i = 0; i < n; i++) l.add(rval(r, depth, md));
        return l;
    }

    /** 恰好 want 层的嵌套链（顶层对象算第 1 层），每层随机用对象或数组，叶子是标量。 */
    static Object rchain(Random r, int want) {
        Object[] leaves = {Integer.valueOf(1), "x", Boolean.TRUE};
        Object o = leaves[r.nextInt(leaves.length)];
        for (int i = want; i >= 1; i--) {
            if (i == 1 || r.nextBoolean()) {
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put(rstr(r, 4), o);
                o = m;
            } else {
                List<Object> l = new ArrayList<Object>();
                l.add(o);
                o = l;
            }
        }
        return o;
    }

    // ---------- 文本发射 ----------
    static final String[] WS = {"", " ", "  ", "\t", "\n", "\r\n", " \n "};
    static final String[] BAD_WS = {"\u000c", "\u000b", "\u0000", "\u001c", "\u001d", "\u001e", "\u001f", "\u007f", "\u00a0", "\u0085", "\u00e2\u0080\u00a8", "\u00e3\u0080\u0080"};
    static final String[] BAD_NUM = {"1.5", "1e3", "-0", "01", "+1", "2147483648", "-2147483649", "NaN", "Infinity", "-Infinity", "null", "1.",
        "0x10", ".5", "1E400", "99999999999999999999", "-", "1e", "00", "-0.0", "1.0", "123456789012", "-00", "0e0"};
    static final String[] BAD_LIT = {"True", "tru", "nul", "truex", "fals", "false0", "nulll", "NULL", "undefined"};
    static final String[] BAD_STR = {"\\u0041", "\\n", "\\/", "\\x41", "\\t", "\\u00e9", "\\u0000", "\\ud800", "\\b", "\\f", "\\r", "\\1", "\\ ",
        "Ã©", "\u0001", "\u007f", "\u0080", "ÿ", "\t", "\n", "\r", "\u0000", "\u001f", "ï»¿", "\\"};

    static String esc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    static final class Emitter {
        final Random r;
        final boolean evil;
        final double p = 0.04;

        Emitter(Random r, boolean evil) {
            this.r = r;
            this.evil = evil;
        }

        String ws() {
            if (evil && r.nextDouble() < 0.01) return BAD_WS[r.nextInt(BAD_WS.length)];
            return r.nextDouble() < 0.3 ? WS[r.nextInt(WS.length)] : "";
        }

        boolean hit() {
            return evil && r.nextDouble() < p;
        }

        String str(String s) {
            String t = esc(s);
            if (hit()) {
                int i = r.nextInt(t.length() + 1);
                t = t.substring(0, i) + BAD_STR[r.nextInt(BAD_STR.length)] + t.substring(i);
            }
            return "\"" + t + "\"";
        }

        String val(Object v) {
            if (hit() && r.nextDouble() < 0.15) {
                int k = 1 + r.nextInt(3);
                StringBuilder a = new StringBuilder(), z = new StringBuilder();
                for (int i = 0; i < k; i++) {
                    a.append('[');
                    z.append(']');
                }
                return a + val0(v) + z;
            }
            return val0(v);
        }

        String val0(Object v) {
            if (v instanceof Boolean) return hit() ? BAD_LIT[r.nextInt(BAD_LIT.length)] : v.toString();
            if (v instanceof Integer) return hit() ? BAD_NUM[r.nextInt(BAD_NUM.length)] : v.toString();
            if (v instanceof String) return str((String) v);
            if (v instanceof Map) {
                List<Map.Entry<String, Object>> items = new ArrayList<Map.Entry<String, Object>>();
                for (Object e : ((Map<?, ?>) v).entrySet()) {
                    Map.Entry<?, ?> en = (Map.Entry<?, ?>) e;
                    items.add(new java.util.AbstractMap.SimpleEntry<String, Object>((String) en.getKey(), en.getValue()));
                }
                Collections.shuffle(items, r);
                if (hit() && !items.isEmpty()) items.add(items.get(r.nextInt(items.size())));
                List<String> parts = new ArrayList<String>();
                for (Map.Entry<String, Object> e : items) parts.add(str(e.getKey()) + ws() + ":" + ws() + val(e.getValue()));
                String sep = hit() ? new String[] {"", ",,", ";"}[r.nextInt(3)] : "," + ws();
                StringBuilder body = new StringBuilder(ws());
                for (int i = 0; i < parts.size(); i++) body.append(i > 0 ? sep : "").append(parts.get(i));
                if (hit()) body.append(',');
                String close = hit() ? new String[] {"", "]", "}}"}[r.nextInt(3)] : "}";
                return "{" + body + ws() + close;
            }
            List<?> l = (List<?>) v;
            StringBuilder body = new StringBuilder(ws());
            for (int i = 0; i < l.size(); i++) body.append(i > 0 ? "," + ws() : "").append(val(l.get(i)));
            if (hit()) body.append(',');
            String close = hit() ? new String[] {"", "}", "]]"}[r.nextInt(3)] : "]";
            return "[" + body + ws() + close;
        }

        String doc(Object o) {
            String t = ws() + val(o) + ws();
            if (hit()) t += new String[] {"x", "{}", ",", " 1", " ", "\u0000"}[r.nextInt(6)];
            if (hit()) t = new String[] {"ï»¿", "\u0000", "[", "1", "\"", "null"}[r.nextInt(6)] + t;
            return t;
        }
    }

    static byte[] mutate(Random r, byte[] in) {
        List<Byte> b = new ArrayList<Byte>();
        for (byte x : in) b.add(x);
        int ops = 1 + r.nextInt(3);
        String punct = "\"\\{}[],: 0-e.";
        for (int k = 0; k < ops; k++) {
            int op = r.nextInt(5);
            if (op == 0 && !b.isEmpty()) b.set(r.nextInt(b.size()), (byte) r.nextInt(256));
            else if (op == 1) b.add(r.nextInt(b.size() + 1), r.nextBoolean() ? (byte) r.nextInt(256) : (byte) punct.charAt(r.nextInt(punct.length())));
            else if (op == 2 && !b.isEmpty()) b.remove(r.nextInt(b.size()));
            else if (op == 3 && !b.isEmpty()) {
                int i = r.nextInt(b.size()), j = Math.min(b.size(), i + 1 + r.nextInt(6));
                b.addAll(i, new ArrayList<Byte>(b.subList(i, j)));
            } else if (op == 4 && !b.isEmpty()) {
                int i = r.nextInt(b.size());
                while (b.size() > i) b.remove(b.size() - 1);
            }
        }
        byte[] o = new byte[b.size()];
        for (int i = 0; i < o.length; i++) o[i] = b.get(i);
        return o;
    }

    /** 返回 {文本字节, 前缀字符串}。 */
    static Object[] makeCase(Random r, byte[] key) {
        String pfx = r.nextBoolean() ? "c" : "r";
        String other = "c".equals(pfx) ? "r" : "c";
        double kind = r.nextDouble();
        Object root;
        if (kind < 0.08) root = rchain(r, new int[] {3, 4, 4, 5, 5, 6}[r.nextInt(6)]);
        else if (kind < 0.16) root = robj(r, 1, 6);
        else root = robj(r, 1, 4);
        Map<String, Object> body;
        if (root instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> mm = (Map<String, Object>) root;
            body = mm;
        } else {
            body = new LinkedHashMap<String, Object>();
            body.put("k", root);
        }
        body.remove("sig");
        boolean signable = true;
        try {
            Canon.canonical(body); // 过深的对象签不了名，sig 放个占位
        } catch (IllegalArgumentException e) {
            signable = false;
        }
        double k = signable ? r.nextDouble() : 0.95;
        if (k < 0.6) body.put("sig", Hmac.sign(key, prefixOf(r.nextDouble() < 0.9 ? pfx : other), body));
        else if (k < 0.7) {
            String s = Hmac.sign(key, prefixOf(pfx), body);
            int i = 12 + r.nextInt(s.length() - 12);
            body.put("sig", s.substring(0, i) + (s.charAt(i) != '0' ? '0' : '1') + s.substring(i + 1));
        } else if (k < 0.8) {
            Map<String, Object> other2 = new LinkedHashMap<String, Object>(body);
            other2.put("extra", Integer.valueOf(r.nextInt(10)));
            body.put("sig", Hmac.sign(key, prefixOf(pfx), other2));
        } else if (k < 0.9) {
            Object[] bad = {Integer.valueOf(7), Boolean.TRUE, new ArrayList<Object>(Collections.singletonList("x")), new LinkedHashMap<String, Object>(), "",
                "hmac-sha256:" + "A".repeat(64), "hmac-sha256:" + "0".repeat(64)};
            body.put("sig", bad[r.nextInt(bad.length)]);
        }
        boolean evil = r.nextDouble() < 0.4;
        byte[] text = new Emitter(r, evil).doc(body).getBytes(StandardCharsets.ISO_8859_1);
        if (r.nextDouble() < 0.25) text = mutate(r, text);
        return new Object[] {text, pfx};
    }

    static byte[] prefixOf(String p) {
        return "c".equals(p) ? Hmac.CMD_PREFIX : Hmac.RES_PREFIX;
    }

    // ---------- 调 Python ----------
    static String py(String python, String script, String... args) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<String>();
        cmd.add(python);
        cmd.add("-I");
        cmd.add("-B"); // 不写 __pycache__
        cmd.add(script);
        for (String a : args) cmd.add(a);
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        StringBuilder out = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String ln;
            while ((ln = br.readLine()) != null) out.append(ln).append('\n');
        }
        if (!p.waitFor(600, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new IOException("python 超时");
        }
        if (p.exitValue() != 0) throw new IOException("python 退出码 " + p.exitValue() + ":\n" + out);
        return out.toString();
    }

    public static void main(String[] args) throws Exception {
        String tools = System.getProperty("lab.tools", "bench/android/lab/tools");
        String python = System.getProperty("lab.python", "python3");
        String script = new File(tools, "lab_difffuzz.py").getPath();
        Path work = System.getProperty("lab.work") != null ? Paths.get(System.getProperty("lab.work")) : Files.createTempDirectory("labfuzz");
        Files.createDirectories(work);
        int n = Integer.getInteger("lab.fuzz.n", 4000);
        String[] seeds = System.getProperty("lab.fuzz.seeds", "1,2,3,4,5").split(",");
        int total = 0;
        for (String sd : seeds) {
            long seed = Long.parseLong(sd.trim());
            // 方向 1：Python 出题，Java 判
            Path pf = work.resolve("py-" + seed + ".txt");
            try {
                py(python, script, "gen", "--seed", String.valueOf(seed), "--n", String.valueOf(n), "--out", pf.toString());
            } catch (IOException e) {
                System.out.println("LabDiffFuzz: 无法运行 python（" + python + "）: " + e.getMessage());
                System.exit(2);
            }
            List<String> lines = Files.readAllLines(pf, StandardCharsets.US_ASCII);
            byte[] key = Hmac.decodeKey(lines.get(0).substring(5));
            check("py 文件的 key 有效", key != null);
            int bad = 0, cnt = 0;
            for (int i = 1; i < lines.size(); i++) {
                String[] f = lines.get(i).split("\t", -1);
                byte[] text = f[0].isEmpty() ? new byte[0] : Hmac.unhex(f[0]);
                String[] mine = evaluate(text, f[4], key);
                cnt++;
                if ("A".equals(f[1])) {
                    pyAcc++;
                    if ("1".equals(f[3])) pyVerify1++;
                } else pyRej++;
                if (!mine[0].equals(f[1]) || !mine[1].equals(f[2]) || !mine[2].equals(f[3])) {
                    bad++;
                    if (bad <= 10)
                        System.out.println("不一致(py->java) 种子 " + seed + " 行 " + (i + 1) + ": python=" + f[1] + "/" + f[3] + " java=" + mine[0] + "/" + mine[2]
                                + " 文本=" + new String(text, StandardCharsets.ISO_8859_1).replaceAll("[^\\x20-\\x7e]", "?"));
                }
            }
            compared += cnt;
            mismatches += bad;
            // 方向 2：Java 出题，Python 判
            Random r = new Random(seed * 7919 + 17);
            byte[] key2 = new byte[32];
            r.nextBytes(key2);
            Path jf = work.resolve("java-" + seed + ".txt");
            StringBuilder sb = new StringBuilder("#key " + Hmac.encodeKey(key2) + "\n");
            for (int i = 0; i < n; i++) {
                Object[] c = makeCase(r, key2);
                String ln = line((byte[]) c[0], (String) c[1], key2);
                String[] f = ln.split("\t", -1);
                if ("A".equals(f[1])) {
                    javaAcc++;
                    if ("1".equals(f[3])) javaVerify1++;
                } else javaRej++;
                sb.append(ln).append('\n');
            }
            Files.write(jf, sb.toString().getBytes(StandardCharsets.US_ASCII));
            String out;
            try {
                out = py(python, script, "check", jf.toString());
            } catch (IOException e) {
                System.out.println(e.getMessage());
                out = null;
            }
            if (out == null) {
                mismatches++;
            } else {
                System.out.print("  种子 " + seed + " " + out);
                compared += n;
            }
            total += cnt + n;
        }
        int all = pyAcc + pyRej + javaAcc + javaRej;
        System.out.println("  Python 出题: 接受 " + pyAcc + " 拒绝 " + pyRej + " 验签通过 " + pyVerify1 + "；Java 出题: 接受 " + javaAcc + " 拒绝 " + javaRej + " 验签通过 " + javaVerify1);
        // 语料不能退化成「全接受」或「全拒绝」
        check("Python 语料接受占比 >= 25%", pyAcc * 4 >= (pyAcc + pyRej));
        check("Python 语料拒绝占比 >= 15%", pyRej * 100 >= 15 * (pyAcc + pyRej));
        check("Java 语料接受占比 >= 25%", javaAcc * 4 >= (javaAcc + javaRej));
        check("Java 语料拒绝占比 >= 15%", javaRej * 100 >= 15 * (javaAcc + javaRej));
        check("两边语料都有验签通过的", pyVerify1 > 0 && javaVerify1 > 0);
        check("无不一致", mismatches == 0);
        System.out.println("LabDiffFuzz: 比较 " + compared + " 条（" + seeds.length + " 个种子 x 2 个方向 x " + n + "），不一致 " + mismatches
                + (failures == 0 ? "" : "，另有 " + failures + " 项检查失败"));
        if (failures > 0 || mismatches > 0) System.exit(1);
    }
}
