package com.xycs.vmbench.lab;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 一个动作参数的类型化规格（与 tools/lab-actions.json 的 params 项一一对应）。
 * 只有五种类型：INT（int32 范围）、ENUM、BOOL、STR（可打印 ASCII，匹配固定正则，≤128 字符）、ID（命令 id 格式，用于 cancel）。
 * 不存在自由文本参数，也不存在路径/URL/脚本类参数。
 */
public final class ParamSpec {
    public enum Kind { INT, ENUM, BOOL, STR, ID }

    public final String name;
    public final Kind kind;
    public final int min, max;
    public final List<String> values;
    /** 数据表里写的原样正则（带 ^ $），仅用于和 JSON 比对；匹配用 {@link #pattern}。 */
    public final String re;
    public final Pattern pattern;
    /** 默认值：Integer / Boolean / String；没有默认值时为 null。 */
    public final Object def;
    public final boolean optional;

    private ParamSpec(String name, Kind kind, int min, int max, List<String> values, String re, Object def, boolean optional) {
        this.name = name;
        this.kind = kind;
        this.min = min;
        this.max = max;
        this.values = values == null ? null : Collections.unmodifiableList(new ArrayList<String>(values));
        this.re = re;
        this.pattern = re == null ? null : Pattern.compile(unanchor(re));
        this.def = def;
        this.optional = optional;
    }

    /** 数据表里的正则带 ^...$ 方便阅读；Java 端用 matcher.matches()（整串匹配），所以各去掉一个锚点。 */
    static String unanchor(String re) {
        String s = re;
        if (s.startsWith("^")) s = s.substring(1);
        if (s.endsWith("$")) s = s.substring(0, s.length() - 1);
        return s;
    }

    public static ParamSpec intP(String name, int min, int max, int def) {
        return new ParamSpec(name, Kind.INT, min, max, null, null, Integer.valueOf(def), false);
    }

    public static ParamSpec enumP(String name, String def, String... values) {
        return new ParamSpec(name, Kind.ENUM, 0, 0, Arrays.asList(values), null, def, false);
    }

    public static ParamSpec boolP(String name, boolean def) {
        return new ParamSpec(name, Kind.BOOL, 0, 0, null, null, Boolean.valueOf(def), false);
    }

    /** def 为 null 且 optional=false 表示必填；optional=true 表示可以不给。 */
    public static ParamSpec strP(String name, String re, String def, boolean optional) {
        return new ParamSpec(name, Kind.STR, 0, 0, null, re, def, optional);
    }

    public static ParamSpec idP(String name) {
        return new ParamSpec(name, Kind.ID, 0, 0, null, null, null, false);
    }

    /** 没有默认值且不是 optional → 必填。 */
    public boolean required() {
        return def == null && !optional;
    }
}
