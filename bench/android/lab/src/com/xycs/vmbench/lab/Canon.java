package com.xycs.vmbench.lab;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 规范化 JSON（签名体）。规则与 tools/vmlab.py 的 canon() 逐字节一致：
 * 对象键按字节序（全是可打印 ASCII，等于 String.compareTo）排序，分隔符 "," 和 ":"，无空白；
 * 字符串只转义 " 与 \；数字是十进制 int32；布尔 true/false；嵌套最多 4 层。
 * 不允许 null / float / 非可打印 ASCII / 超出 int32 的整数：遇到就抛 IllegalArgumentException。
 */
public final class Canon {
    private Canon() {}

    public static byte[] canonical(Object o) {
        StringBuilder sb = new StringBuilder(128);
        write(sb, o, 0);
        return sb.toString().getBytes(StandardCharsets.US_ASCII);
    }

    public static String canonicalString(Object o) {
        return new String(canonical(o), StandardCharsets.US_ASCII);
    }

    private static void write(StringBuilder sb, Object o, int depth) {
        if (o instanceof Boolean) {
            sb.append(((Boolean) o).booleanValue() ? "true" : "false");
        } else if (o instanceof Integer || o instanceof Long || o instanceof Short || o instanceof Byte) {
            long v = ((Number) o).longValue();
            if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) throw new IllegalArgumentException("整数超出 int32: " + v);
            sb.append(v);
        } else if (o instanceof String) {
            writeString(sb, (String) o);
        } else if (o instanceof Map) {
            if (depth + 1 > Json.MAX_DEPTH) throw new IllegalArgumentException("嵌套超过 " + Json.MAX_DEPTH + " 层");
            Map<?, ?> m = (Map<?, ?>) o;
            List<String> keys = new ArrayList<String>(m.size());
            for (Object k : m.keySet()) {
                if (!(k instanceof String)) throw new IllegalArgumentException("键必须是字符串");
                keys.add((String) k);
            }
            Collections.sort(keys);
            sb.append('{');
            boolean first = true;
            for (String k : keys) {
                if (!first) sb.append(',');
                first = false;
                writeString(sb, k);
                sb.append(':');
                write(sb, m.get(k), depth + 1);
            }
            sb.append('}');
        } else if (o instanceof List) {
            if (depth + 1 > Json.MAX_DEPTH) throw new IllegalArgumentException("嵌套超过 " + Json.MAX_DEPTH + " 层");
            sb.append('[');
            boolean first = true;
            for (Object x : (List<?>) o) {
                if (!first) sb.append(',');
                first = false;
                write(sb, x, depth + 1);
            }
            sb.append(']');
        } else {
            throw new IllegalArgumentException("不允许的类型: " + (o == null ? "null" : o.getClass().getName()));
        }
    }

    private static void writeString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c > 0x7e) throw new IllegalArgumentException("字符串只允许可打印 ASCII");
            if (c == '"' || c == '\\') sb.append('\\');
            sb.append(c);
        }
        sb.append('"');
    }
}
