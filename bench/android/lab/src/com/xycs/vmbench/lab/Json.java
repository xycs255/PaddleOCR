package com.xycs.vmbench.lab;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 实验室通道专用的严格 JSON 解析器（纯 JDK）。
 *
 * 签名体系是「解析后再规范化」，所以解析器的任何宽松都会变成 Java/Python 两端的分歧。
 * 这里只接受命令/结果真正需要的最小子集，其余一律拒绝：
 *   - 顶层必须是对象；输入按字节处理，任何 >= 0x80 的字节都拒绝（不做 UTF-8 解码）；
 *   - 字符串内只允许可打印 ASCII（0x20..0x7e），转义只认 \" 和 \\，其余（\n \u0041 \/ ...）一律 bad_escape；
 *   - 数字只允许 int32 的十进制整数：不要小数点/指数（float）、不要前导零、不要 +、不要 -0；
 *   - 不允许 null、NaN、Infinity、注释、尾逗号、单引号、重复键；
 *   - 空白只认 空格 / \t / \n / \r；
 *   - 嵌套（对象 + 数组）最多 4 层，顶层对象算第 1 层；
 *   - 总长度默认 <= 65536 字节（验证器会再按 4096 卡命令文件）。
 * 返回值：Map（保持输入顺序）、List、String、Integer、Boolean。
 *
 * 错误码（ParseError.code）：empty / too_large / not_object / non_ascii / control_char / bad_escape /
 * dup_key / float / null / int_range / depth / syntax。同一输入有多处问题时，报「从左到右先遇到」的那一个，
 * 不同实现之间只保证「拒绝与否」一致，错误码只对单一缺陷的输入有保证。
 */
public final class Json {
    public static final int MAX_DEPTH = 4;
    public static final int DEFAULT_MAX_BYTES = 65536;

    /** 拒绝原因。code 是上面列出的短码，pos 是字节偏移（仅供调试）。 */
    public static final class ParseError extends RuntimeException {
        private static final long serialVersionUID = 1L;
        public final String code;
        public final int pos;

        ParseError(String code, int pos) {
            super(code + "@" + pos);
            this.code = code;
            this.pos = pos;
        }
    }

    private final byte[] b;
    private final int maxDepth;
    private int p;
    private int depth;

    private Json(byte[] b, int maxDepth) {
        this.b = b;
        this.maxDepth = maxDepth;
    }

    public static Map<String, Object> parseObject(byte[] data) {
        return parseObject(data, DEFAULT_MAX_BYTES);
    }

    public static Map<String, Object> parseObject(byte[] data, int maxBytes) {
        return parseObject(data, maxBytes, MAX_DEPTH);
    }

    /** maxDepth 只给自带的数据表（lab-actions.json 嵌套比命令深）用；命令和结果一律用默认的 4。 */
    public static Map<String, Object> parseObject(byte[] data, int maxBytes, int maxDepth) {
        if (data == null) throw new ParseError("empty", 0);
        if (data.length > maxBytes) throw new ParseError("too_large", 0);
        Json j = new Json(data, maxDepth);
        j.ws();
        if (j.p >= data.length) throw new ParseError("empty", 0);
        int c = data[j.p] & 0xff;
        if (c >= 0x80) throw new ParseError("non_ascii", j.p);
        if (c != '{') throw new ParseError("not_object", j.p);
        Map<String, Object> m = j.object();
        j.ws();
        if (j.p < data.length) {
            c = data[j.p] & 0xff;
            throw new ParseError(c >= 0x80 ? "non_ascii" : "syntax", j.p);
        }
        return m;
    }

    private void ws() {
        while (p < b.length) {
            byte c = b[p];
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') p++;
            else break;
        }
    }

    /** 当前位置应该是某个具体字节但不是：高位字节报 non_ascii，其余报 syntax。 */
    private ParseError unexpected() {
        if (p < b.length && (b[p] & 0xff) >= 0x80) return new ParseError("non_ascii", p);
        return new ParseError("syntax", p);
    }

    private Object value() {
        if (p >= b.length) throw new ParseError("syntax", p);
        int c = b[p] & 0xff;
        switch (c) {
            case '{': return object();
            case '[': return array();
            case '"': return string();
            case 't': literal("true"); return Boolean.TRUE;
            case 'f': literal("false"); return Boolean.FALSE;
            case 'n':
                literal("null");
                throw new ParseError("null", p);
            default:
                if (c == '-' || (c >= '0' && c <= '9')) return number();
                throw unexpected();
        }
    }

    private void literal(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (p + i >= b.length || b[p + i] != s.charAt(i)) {
                p += i;
                throw unexpected();
            }
        }
        p += s.length();
    }

    private Map<String, Object> object() {
        if (++depth > maxDepth) throw new ParseError("depth", p);
        p++; // {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        ws();
        if (p < b.length && b[p] == '}') {
            p++;
            depth--;
            return m;
        }
        while (true) {
            ws();
            if (p >= b.length || b[p] != '"') throw unexpected();
            int keyPos = p;
            String k = string();
            ws();
            if (p >= b.length || b[p] != ':') throw unexpected();
            p++;
            ws();
            Object v = value();
            if (m.containsKey(k)) throw new ParseError("dup_key", keyPos);
            m.put(k, v);
            ws();
            if (p >= b.length) throw new ParseError("syntax", p);
            if (b[p] == ',') {
                p++;
                continue;
            }
            if (b[p] == '}') {
                p++;
                depth--;
                return m;
            }
            throw unexpected();
        }
    }

    private List<Object> array() {
        if (++depth > maxDepth) throw new ParseError("depth", p);
        p++; // [
        List<Object> l = new ArrayList<Object>();
        ws();
        if (p < b.length && b[p] == ']') {
            p++;
            depth--;
            return l;
        }
        while (true) {
            ws();
            l.add(value());
            ws();
            if (p >= b.length) throw new ParseError("syntax", p);
            if (b[p] == ',') {
                p++;
                continue;
            }
            if (b[p] == ']') {
                p++;
                depth--;
                return l;
            }
            throw unexpected();
        }
    }

    private String string() {
        p++; // 开头的引号
        StringBuilder sb = new StringBuilder();
        while (true) {
            if (p >= b.length) throw new ParseError("syntax", p); // 没有结束引号
            int c = b[p] & 0xff;
            if (c >= 0x80) throw new ParseError("non_ascii", p);
            if (c == '"') {
                p++;
                return sb.toString();
            }
            if (c == '\\') {
                if (p + 1 >= b.length) throw new ParseError("syntax", p);
                int d = b[p + 1] & 0xff;
                if (d >= 0x80) throw new ParseError("non_ascii", p + 1);
                if (d != '"' && d != '\\') throw new ParseError("bad_escape", p);
                sb.append((char) d);
                p += 2;
                continue;
            }
            if (c < 0x20 || c == 0x7f) throw new ParseError("control_char", p);
            sb.append((char) c);
            p++;
        }
    }

    private Integer number() {
        int start = p;
        boolean neg = false;
        if (b[p] == '-') {
            neg = true;
            p++;
        }
        if (p >= b.length) throw new ParseError("syntax", p);
        int c = b[p] & 0xff;
        if (c < '0' || c > '9') throw unexpected();
        int ds = p;
        if (c == '0') {
            p++;
        } else {
            while (p < b.length && b[p] >= '0' && b[p] <= '9') p++;
        }
        int digits = p - ds;
        // 小数点或指数：float，一律拒绝（先于范围判断，和 Python 端的 parse_float 钩子一致）
        if (p < b.length && (b[p] == '.' || b[p] == 'e' || b[p] == 'E')) throw new ParseError("float", p);
        // 前导零（01、-01）
        if (c == '0' && p < b.length && b[p] >= '0' && b[p] <= '9') throw new ParseError("syntax", p);
        if (neg && c == '0') throw new ParseError("syntax", start); // -0
        if (digits > 11) throw new ParseError("int_range", start);
        long v = 0;
        for (int i = ds; i < p; i++) v = v * 10 + (b[i] - '0');
        if (neg) v = -v;
        if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) throw new ParseError("int_range", start);
        return Integer.valueOf((int) v);
    }
}
