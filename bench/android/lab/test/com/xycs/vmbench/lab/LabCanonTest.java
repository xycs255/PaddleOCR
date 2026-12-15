package com.xycs.vmbench.lab;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Json / Canon / Hmac 的测试：读 tools/lab-vectors.json（与 vmlab.py --selftest 同一份），再加一批代码里造的边界用例。
 * 运行：java -Dlab.tools=bench/android/lab/tools -cp <classes> com.xycs.vmbench.lab.LabCanonTest
 */
public final class LabCanonTest {
    static int pass, fail;

    static void check(String name, boolean ok) {
        if (ok) pass++;
        else {
            fail++;
            System.out.println("  失败: " + name);
        }
    }

    static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    static byte[] vecBytes(Map<String, Object> v) {
        if (v.containsKey("text")) return ascii((String) v.get("text"));
        return Hmac.unhex((String) v.get("hex"));
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> list(Map<String, Object> m, String k) {
        return (List<Map<String, Object>>) (List<?>) m.get(k);
    }

    /** 解析失败返回错误码，成功返回 null。 */
    static String rejectCode(byte[] b) {
        try {
            Json.parseObject(b);
            return null;
        } catch (Json.ParseError e) {
            return e.code;
        }
    }

    static boolean canonThrows(Object o) {
        try {
            Canon.canonical(o);
            return false;
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    static String rep(String s, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(s);
        return sb.toString();
    }

    public static void main(String[] args) throws IOException {
        String tools = System.getProperty("lab.tools", "bench/android/lab/tools");
        Map<String, Object> vec = Json.parseObject(Files.readAllBytes(Paths.get(tools, "lab-vectors.json")), 1 << 20);
        byte[] key = Hmac.decodeKey((String) vec.get("key_b64u"));
        check("向量 key 能解码成 32 字节", key != null && key.length == 32 && key[0] == 0 && key[31] == 31);
        @SuppressWarnings("unchecked")
        Map<String, Object> pre = (Map<String, Object>) vec.get("prefix_hex");
        Map<String, byte[]> prefix = new LinkedHashMap<String, byte[]>();
        for (Map.Entry<String, Object> e : pre.entrySet()) prefix.put(e.getKey(), Hmac.unhex((String) e.getValue()));
        check("前缀 cmd", java.util.Arrays.equals(prefix.get("cmd"), Hmac.CMD_PREFIX));
        check("前缀 res", java.util.Arrays.equals(prefix.get("res"), Hmac.RES_PREFIX));

        // ---------- 向量：accept ----------
        for (Map<String, Object> v : list(vec, "accept")) {
            String n = "accept/" + v.get("name");
            try {
                Map<String, Object> o = Json.parseObject(vecBytes(v));
                check(n, Canon.canonicalString(o).equals(v.get("canonical")));
            } catch (RuntimeException e) {
                check(n + " 不该拒绝: " + e, false);
            }
        }
        // ---------- 向量：sign ----------
        for (Map<String, Object> v : list(vec, "sign")) {
            String n = "sign/" + v.get("name");
            byte[] k = v.containsKey("key_b64u") ? Hmac.decodeKey((String) v.get("key_b64u")) : key;
            byte[] p = prefix.get((String) v.get("prefix"));
            try {
                Map<String, Object> o = Json.parseObject(vecBytes(v));
                Map<String, Object> body = new LinkedHashMap<String, Object>(o);
                body.remove("sig");
                check(n + " canonical", Canon.canonicalString(body).equals(v.get("canonical")));
                check(n + " sig 重算", Hmac.sign(k, p, o).equals(v.get("sig")) && v.get("sig").equals(o.get("sig")));
                check(n + " verify", Hmac.verify(k, p, o));
            } catch (RuntimeException e) {
                check(n + " 不该抛: " + e, false);
            }
        }
        // ---------- 向量：verify_bad ----------
        for (Map<String, Object> v : list(vec, "verify_bad")) {
            String n = "verify_bad/" + v.get("name");
            byte[] k = v.containsKey("key_b64u") ? Hmac.decodeKey((String) v.get("key_b64u")) : key;
            try {
                Map<String, Object> o = Json.parseObject(vecBytes(v));
                check(n, !Hmac.verify(k, prefix.get((String) v.get("prefix")), o));
            } catch (RuntimeException e) {
                check(n + " 应能解析: " + e, false);
            }
        }
        // ---------- 向量：reject ----------
        for (Map<String, Object> v : list(vec, "reject")) {
            String got = rejectCode(vecBytes(v));
            check("reject/" + v.get("name") + " 期望 " + v.get("code") + " 得到 " + got, v.get("code").equals(got));
        }

        // ---------- RFC 4231 的 HMAC-SHA256 向量（被测的是 JDK 的 Mac，这里确认接口用对了） ----------
        byte[] k1 = new byte[20];
        java.util.Arrays.fill(k1, (byte) 0x0b);
        check("RFC4231 case1", Hmac.hex(Hmac.hmacSha256(k1, ascii("Hi There")))
                .equals("b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7"));
        check("RFC4231 case2", Hmac.hex(Hmac.hmacSha256(ascii("Jefe"), ascii("what do ya want for nothing?")))
                .equals("5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843"));

        // ---------- Json：类型与边界 ----------
        Map<String, Object> o = Json.parseObject(ascii("{\"i\":-5,\"b\":false,\"s\":\"x\",\"l\":[1,true],\"o\":{}}"));
        check("类型 Integer", o.get("i") instanceof Integer && ((Integer) o.get("i")) == -5);
        check("类型 Boolean", Boolean.FALSE.equals(o.get("b")));
        check("类型 String", "x".equals(o.get("s")));
        check("类型 List", o.get("l") instanceof List && ((List<?>) o.get("l")).size() == 2);
        check("类型 Map", o.get("o") instanceof Map && ((Map<?, ?>) o.get("o")).isEmpty());
        check("保持输入顺序", new ArrayList<String>(o.keySet()).toString().equals("[i, b, s, l, o]"));
        check("int32 上界", Json.parseObject(ascii("{\"a\":2147483647}")).get("a").equals(Integer.MAX_VALUE));
        check("int32 下界", Json.parseObject(ascii("{\"a\":-2147483648}")).get("a").equals(Integer.MIN_VALUE));
        check("上界+1", "int_range".equals(rejectCode(ascii("{\"a\":2147483648}"))));
        check("下界-1", "int_range".equals(rejectCode(ascii("{\"a\":-2147483649}"))));
        check("深度 4 通过", rejectCode(ascii("{\"a\":{\"a\":{\"a\":{\"a\":1}}}}")) == null);
        check("深度 5 拒绝", "depth".equals(rejectCode(ascii("{\"a\":{\"a\":{\"a\":{\"a\":{}}}}}"))));
        check("深度 5（数组）拒绝", "depth".equals(rejectCode(ascii("{\"a\":[[[[]]]]}"))));
        check("深度 4（数组）通过", rejectCode(ascii("{\"a\":[[[]]]}")) == null);
        check("极深不爆栈", "depth".equals(rejectCode(ascii("{\"a\":" + rep("[", 50000) + "}"))));
        check("兄弟容器不累计深度", rejectCode(ascii("{\"a\":[{}],\"b\":[{}],\"c\":{\"d\":{\"e\":[]}}}")) == null);
        // 大小
        byte[] big = ascii("{\"a\":\"" + rep("x", 4090) + "\"}");
        check("大小上限默认放行", big.length > 4096 && Json.parseObject(big) != null);
        boolean tooLarge = false;
        try {
            Json.parseObject(big, 4096);
        } catch (Json.ParseError e) {
            tooLarge = "too_large".equals(e.code);
        }
        check("大小上限 4096 拒绝", tooLarge);
        check("恰好等于上限放行", Json.parseObject(ascii("{}"), 2) != null);
        check("null 输入", "empty".equals(rejectCode(null)));
        // 数据表用的放宽深度
        check("maxDepth=6 通过 5 层", Json.parseObject(ascii("{\"a\":{\"a\":{\"a\":{\"a\":{}}}}}"), 1000, 6) != null);
        // 逐个高位字节都被拒
        boolean allHigh = true;
        for (int c = 0x80; c < 0x100; c++) {
            byte[] b = ascii("{\"a\":\"x\"}");
            b[6] = (byte) c;
            if (!"non_ascii".equals(rejectCode(b))) allHigh = false;
        }
        check("0x80..0xff 在字符串里全部 non_ascii", allHigh);
        boolean allCtl = true;
        for (int c = 0; c < 0x20; c++) {
            byte[] b = ascii("{\"a\":\"x\"}");
            b[6] = (byte) c;
            if (!"control_char".equals(rejectCode(b))) allCtl = false;
        }
        check("0x00..0x1f 在字符串里全部 control_char", allCtl);
        boolean allPrintable = true;
        for (int c = 0x20; c < 0x7f; c++) {
            if (c == '"' || c == '\\') continue;
            byte[] b = ascii("{\"a\":\"x\"}");
            b[6] = (byte) c;
            Map<String, Object> m = null;
            try {
                m = Json.parseObject(b);
            } catch (RuntimeException e) {
                allPrintable = false;
            }
            if (m == null || !m.get("a").equals(String.valueOf((char) c))) allPrintable = false;
        }
        check("0x20..0x7e（除引号反斜杠）在字符串里原样通过", allPrintable);
        boolean allEsc = true;
        for (int c = 0; c < 0x80; c++) {
            if (c == '"' || c == '\\') continue;
            byte[] b = ascii("{\"a\":\"x\"}");
            byte[] e = new byte[b.length + 2];
            System.arraycopy(b, 0, e, 0, 6);
            e[6] = '\\';
            e[7] = (byte) c;
            System.arraycopy(b, 6, e, 8, b.length - 6);
            if (!"bad_escape".equals(rejectCode(e))) allEsc = false;
        }
        check("反斜杠后跟任何非 \" \\ 的字符都 bad_escape", allEsc);

        // ---------- Canon ----------
        check("canon 键排序+无空白", Canon.canonicalString(map("b", 1, "a", map("z", true, "y", new ArrayList<Object>()))).equals("{\"a\":{\"y\":[],\"z\":true},\"b\":1}"));
        check("canon 转义只有引号和反斜杠", Canon.canonicalString(map("k", "a\"b\\c/d")).equals("{\"k\":\"a\\\"b\\\\c/d\"}"));
        check("canon Long 在范围内", Canon.canonicalString(map("n", Long.valueOf(7))).equals("{\"n\":7}"));
        check("canon 拒绝 float", canonThrows(map("a", Double.valueOf(1.5))));
        check("canon 拒绝 Float", canonThrows(map("a", Float.valueOf(1f))));
        check("canon 拒绝 null 值", canonThrows(map("a", null)));
        check("canon 拒绝 null 根", canonThrows(null));
        check("canon 拒绝 非 ASCII", canonThrows(map("a", "é")));
        check("canon 拒绝 非 ASCII 键", canonThrows(map("é", 1)));
        check("canon 拒绝 控制字符", canonThrows(map("a", "x\ny")));
        check("canon 拒绝 DEL", canonThrows(map("a", "\u007f")));
        check("canon 拒绝 int32 上溢（Long）", canonThrows(map("a", Long.valueOf(2147483648L))));
        check("canon 拒绝 int32 下溢（Long）", canonThrows(map("a", Long.valueOf(-2147483649L))));
        check("canon 拒绝 BigInteger", canonThrows(map("a", java.math.BigInteger.ONE)));
        check("canon 拒绝 非字符串键", canonThrows(new java.util.HashMap<Object, Object>(java.util.Collections.singletonMap((Object) 1, (Object) 2))));
        check("canon 拒绝 深度 5", canonThrows(map("a", map("a", map("a", map("a", map()))))));
        check("canon 接受 深度 4", !canonThrows(map("a", map("a", map("a", 1)))));
        check("canon 数组也算层数", canonThrows(map("a", java.util.Arrays.asList((Object) java.util.Arrays.asList((Object) java.util.Arrays.asList((Object) java.util.Arrays.asList((Object) 1)))))));
        check("canon 字符 Character 拒绝", canonThrows(map("a", Character.valueOf('x'))));

        // ---------- Hmac ----------
        Map<String, Object> msg = map("v", 1, "a", "x");
        String sig = Hmac.sign(key, Hmac.CMD_PREFIX, msg);
        check("sig 形状", sig.startsWith("hmac-sha256:") && sig.length() == 12 + 64);
        Map<String, Object> withSig = new LinkedHashMap<String, Object>(msg);
        withSig.put("sig", sig);
        check("verify 通过", Hmac.verify(key, Hmac.CMD_PREFIX, withSig));
        check("sign 忽略已有的 sig 字段", Hmac.sign(key, Hmac.CMD_PREFIX, withSig).equals(sig));
        check("verify 换前缀失败", !Hmac.verify(key, Hmac.RES_PREFIX, withSig));
        byte[] k2 = key.clone();
        k2[0] ^= 1;
        check("verify 换密钥失败", !Hmac.verify(k2, Hmac.CMD_PREFIX, withSig));
        Map<String, Object> t = new LinkedHashMap<String, Object>(withSig);
        t.put("a", "y");
        check("verify 篡改失败", !Hmac.verify(key, Hmac.CMD_PREFIX, t));
        t = new LinkedHashMap<String, Object>(withSig);
        t.put("sig", null);
        check("verify sig=null 不抛异常", !Hmac.verify(key, Hmac.CMD_PREFIX, t));
        t = new LinkedHashMap<String, Object>(withSig);
        t.put("f", Double.valueOf(1.0));
        check("verify 不能规范化的对象 → false 不抛", !Hmac.verify(key, Hmac.CMD_PREFIX, t));
        check("verify 空对象", !Hmac.verify(key, Hmac.CMD_PREFIX, new LinkedHashMap<String, Object>()));
        // decodeKey
        String kb = (String) vec.get("key_b64u");
        check("decodeKey 正常", Hmac.decodeKey(kb) != null);
        check("decodeKey 带填充拒绝", Hmac.decodeKey(kb + "=") == null);
        check("decodeKey 太短拒绝", Hmac.decodeKey("AAAA") == null);
        check("decodeKey 末位比特非零拒绝", Hmac.decodeKey(kb.substring(0, 42) + "B") == null);
        check("decodeKey 标准 base64 字符拒绝", Hmac.decodeKey(rep("+", 43)) == null);
        check("decodeKey 含空白拒绝", Hmac.decodeKey(kb.substring(0, 42) + " ") == null);
        check("decodeKey null", Hmac.decodeKey(null) == null);
        check("encodeKey 往返", Hmac.encodeKey(key).equals(kb));
        check("hex/unhex 往返", Hmac.hex(Hmac.unhex("00ff10ab")).equals("00ff10ab"));

        System.out.println("LabCanonTest: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }
}
