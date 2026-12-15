package com.xycs.vmbench.lab;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 白名单里的一个动作：档位、是否允许 session=*、是否要前台、互斥组、超时、类型化参数。 */
public final class ActionSpec {
    public final String name;
    public final String tier;
    public final boolean anySession;
    public final boolean fg;
    public final String mutex;
    public final int timeoutS;
    public final Map<String, ParamSpec> params;

    ActionSpec(String name, String tier, boolean anySession, boolean fg, String mutex, int timeoutS, ParamSpec[] ps) {
        this.name = name;
        this.tier = tier;
        this.anySession = anySession;
        this.fg = fg;
        this.mutex = mutex;
        this.timeoutS = timeoutS;
        Map<String, ParamSpec> m = new LinkedHashMap<String, ParamSpec>();
        for (ParamSpec p : ps) {
            if (m.put(p.name, p) != null) throw new IllegalArgumentException("参数重复: " + name + "." + p.name);
        }
        this.params = Collections.unmodifiableMap(m);
    }
}
