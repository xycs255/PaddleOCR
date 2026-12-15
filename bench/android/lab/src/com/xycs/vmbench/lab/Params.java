package com.xycs.vmbench.lab;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 校验后的、类型化的动作参数。只能由 {@link #validate} 产生：
 * 键集合必须是动作规格的子集（未知键拒绝）；缺的键补默认值（optional 的不补，必填又没给 → 拒绝）；
 * 类型严格（int 不接受 bool 或字符串）、范围/枚举/正则逐项检查、字符串 ≤128 个字符。
 * 校验在验签之后才做（验签用规范化文本，不依赖这里的解释）。
 */
public final class Params {
    public static final int MAX_KEYS = 8;
    public static final int MAX_STRING = 128;

    /** 参数不合法。detail 形如 "waitSec:range"，原因只有 count/unknown/missing/type/range/enum/regex/len/id 几种。 */
    public static final class Bad extends Exception {
        private static final long serialVersionUID = 1L;
        public final String detail;

        Bad(String detail) {
            super(detail);
            this.detail = detail;
        }
    }

    private final Map<String, Object> v;

    private Params(Map<String, Object> v) {
        this.v = Collections.unmodifiableMap(v);
    }

    public static Params validate(ActionSpec spec, Map<String, Object> raw) throws Bad {
        if (raw.size() > MAX_KEYS) throw new Bad("params:count");
        for (String k : raw.keySet()) {
            if (!spec.params.containsKey(k)) throw new Bad(safeName(k) + ":unknown");
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        for (ParamSpec p : spec.params.values()) {
            if (!raw.containsKey(p.name)) {
                if (p.def != null) out.put(p.name, p.def);
                else if (!p.optional) throw new Bad(p.name + ":missing");
                continue;
            }
            out.put(p.name, check(p, raw.get(p.name)));
        }
        return new Params(out);
    }

    private static String safeName(String k) {
        // 未知键名来自（已验签的）命令，仍然只取前 24 个可打印字符放进 detail
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < k.length() && sb.length() < 24; i++) {
            char c = k.charAt(i);
            sb.append(c >= 0x21 && c <= 0x7e ? c : '?');
        }
        return sb.length() == 0 ? "?" : sb.toString();
    }

    private static Object check(ParamSpec p, Object x) throws Bad {
        switch (p.kind) {
            case INT:
                if (!(x instanceof Integer)) throw new Bad(p.name + ":type");
                int n = ((Integer) x).intValue();
                if (n < p.min || n > p.max) throw new Bad(p.name + ":range");
                return x;
            case BOOL:
                if (!(x instanceof Boolean)) throw new Bad(p.name + ":type");
                return x;
            case ENUM:
                if (!(x instanceof String)) throw new Bad(p.name + ":type");
                if (!p.values.contains(x)) throw new Bad(p.name + ":enum");
                return x;
            case STR: {
                if (!(x instanceof String)) throw new Bad(p.name + ":type");
                String s = (String) x;
                if (s.length() > MAX_STRING) throw new Bad(p.name + ":len");
                if (!p.pattern.matcher(s).matches()) throw new Bad(p.name + ":regex");
                return x;
            }
            case ID:
                if (!(x instanceof String)) throw new Bad(p.name + ":type");
                if (!ActionRegistry.ID_RE.matcher((String) x).matches()) throw new Bad(p.name + ":id");
                return x;
            default:
                throw new Bad(p.name + ":type");
        }
    }

    public boolean has(String k) {
        return v.containsKey(k);
    }

    public int getInt(String k) {
        return ((Integer) v.get(k)).intValue();
    }

    public boolean getBool(String k) {
        return ((Boolean) v.get(k)).booleanValue();
    }

    /** 字符串/枚举/id 参数；optional 且没给时返回 null。 */
    public String getStr(String k) {
        return (String) v.get(k);
    }

    public Map<String, Object> asMap() {
        return v;
    }

    @Override
    public String toString() {
        return v.toString();
    }
}
