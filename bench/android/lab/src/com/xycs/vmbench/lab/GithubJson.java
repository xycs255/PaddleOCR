package com.xycs.vmbench.lab;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 给 GitHub 响应用的宽松 JSON 解析器（只在 GithubApi/GithubChannel 里用）。
 * 与 Json.java（命令用的严格解析器）刻意分开：GitHub 的响应里有 null、浮点数、非 ASCII，严格解析器会全拒；
 * 但这里读到的任何字段都不当指令用，只取 sha / 名字 / 类型 / base64 内容这几项固定字段，
 * 命令文件的真正内容解出来后仍然交给严格解析器和 HMAC 校验。
 * 数字一律解成 Long（有小数 / 指数的解成 Double）；嵌套最多 16 层；解析失败抛 IllegalArgumentException。
 */
final class GithubJson {
    private static final int MAX_DEPTH = 16;

    private final String s;
    private int p;

    private GithubJson(String s) {
        this.s = s;
    }

    /** 解析顶层对象或数组；其他（顶层标量、尾随垃圾）报错。 */
    static Object parse(byte[] data) {
        GithubJson j = new GithubJson(new String(data, StandardCharsets.UTF_8));
        j.ws();
        Object o = j.value(0);
        j.ws();
        if (j.p != j.s.length()) throw new IllegalArgumentException("尾随内容");
        if (!(o instanceof Map) && !(o instanceof List)) throw new IllegalArgumentException("顶层必须是对象或数组");
        return o;
    }

    private IllegalArgumentException err(String m) {
        return new IllegalArgumentException(m + "@" + p);
    }

    private void ws() {
        while (p < s.length()) {
            char c = s.charAt(p);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') p++;
            else break;
        }
    }

    private Object value(int depth) {
        if (depth > MAX_DEPTH) throw err("过深");
        if (p >= s.length()) throw err("意外结束");
        char c = s.charAt(p);
        if (c == '{') return object(depth);
        if (c == '[') return array(depth);
        if (c == '"') return string();
        if (s.startsWith("true", p)) { p += 4; return Boolean.TRUE; }
        if (s.startsWith("false", p)) { p += 5; return Boolean.FALSE; }
        if (s.startsWith("null", p)) { p += 4; return null; }
        return number();
    }

    private Map<String, Object> object(int depth) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        p++;
        ws();
        if (p < s.length() && s.charAt(p) == '}') { p++; return m; }
        while (true) {
            ws();
            if (p >= s.length() || s.charAt(p) != '"') throw err("需要键");
            String k = string();
            ws();
            if (p >= s.length() || s.charAt(p) != ':') throw err("需要冒号");
            p++;
            ws();
            m.put(k, value(depth + 1));
            ws();
            if (p >= s.length()) throw err("意外结束");
            char c = s.charAt(p++);
            if (c == '}') return m;
            if (c != ',') throw err("需要逗号");
        }
    }

    private List<Object> array(int depth) {
        List<Object> l = new ArrayList<Object>();
        p++;
        ws();
        if (p < s.length() && s.charAt(p) == ']') { p++; return l; }
        while (true) {
            ws();
            l.add(value(depth + 1));
            ws();
            if (p >= s.length()) throw err("意外结束");
            char c = s.charAt(p++);
            if (c == ']') return l;
            if (c != ',') throw err("需要逗号");
        }
    }

    private String string() {
        StringBuilder sb = new StringBuilder();
        p++;
        while (true) {
            if (p >= s.length()) throw err("字符串没结束");
            char c = s.charAt(p++);
            if (c == '"') return sb.toString();
            if (c < 0x20) throw err("字符串内的控制字符");
            if (c != '\\') { sb.append(c); continue; }
            if (p >= s.length()) throw err("转义没结束");
            char e = s.charAt(p++);
            switch (e) {
                case '"': sb.append('"'); break;
                case '\\': sb.append('\\'); break;
                case '/': sb.append('/'); break;
                case 'b': sb.append('\b'); break;
                case 'f': sb.append('\f'); break;
                case 'n': sb.append('\n'); break;
                case 'r': sb.append('\r'); break;
                case 't': sb.append('\t'); break;
                case 'u':
                    if (p + 4 > s.length()) throw err("\\u 不完整");
                    try {
                        sb.append((char) Integer.parseInt(s.substring(p, p + 4), 16));
                    } catch (NumberFormatException x) {
                        throw err("\\u 不是十六进制");
                    }
                    p += 4;
                    break;
                default: throw err("未知转义");
            }
        }
    }

    private Object number() {
        int st = p;
        while (p < s.length()) {
            char c = s.charAt(p);
            if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') p++;
            else break;
        }
        if (st == p) throw err("意外字符");
        String t = s.substring(st, p);
        try {
            if (t.indexOf('.') >= 0 || t.indexOf('e') >= 0 || t.indexOf('E') >= 0) return Double.valueOf(t);
            return Long.valueOf(t);
        } catch (NumberFormatException x) {
            throw err("数字不合法");
        }
    }

    // ---- 取字段的小工具：类型不对一律当缺失，不抛异常 ----

    @SuppressWarnings("unchecked")
    static Map<String, Object> map(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : null;
    }

    static String str(Object o, String key) {
        Map<String, Object> m = map(o);
        Object v = m == null ? null : m.get(key);
        return v instanceof String ? (String) v : null;
    }

    static long num(Object o, String key, long dflt) {
        Map<String, Object> m = map(o);
        Object v = m == null ? null : m.get(key);
        return v instanceof Long ? ((Long) v).longValue() : dflt;
    }

    static Boolean bool(Object o, String key) {
        Map<String, Object> m = map(o);
        Object v = m == null ? null : m.get(key);
        return v instanceof Boolean ? (Boolean) v : null;
    }
}
