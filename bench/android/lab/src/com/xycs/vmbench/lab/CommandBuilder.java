package com.xycs.vmbench.lab;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 助手一侧的命令构造器（Java 版，只给测试和 lab.selftest 的内置夹具用；真正的助手用 tools/vmlab.py）。
 * 输出用 Canon 的规范化字节（紧凑、键排序），和 vmlab.py 写的缩进版在解析后等价。
 */
public final class CommandBuilder {
    private final byte[] key;
    public String kid = "k1";
    public String id = "20261215T031500Z-a3f9c1";
    public String action = "lab.ping";
    public Map<String, Object> params = new LinkedHashMap<String, Object>();
    public Object created = Integer.valueOf(1800000000);
    public Object expires = Integer.valueOf(1800000600);
    public Object nonce = "00112233445566778899aabbccddeeff";
    public Object session = "*";
    public Object v = Integer.valueOf(1);

    public CommandBuilder(byte[] key) {
        this.key = key.clone();
    }

    public CommandBuilder id(String s) { this.id = s; return this; }
    public CommandBuilder action(String s) { this.action = s; return this; }
    public CommandBuilder session(String s) { this.session = s; return this; }
    public CommandBuilder nonce(String s) { this.nonce = s; return this; }
    public CommandBuilder kid(String s) { this.kid = s; return this; }
    public CommandBuilder times(long c, long e) { this.created = Integer.valueOf((int) c); this.expires = Integer.valueOf((int) e); return this; }
    public CommandBuilder param(String k, Object val) { params.put(k, val); return this; }

    /** 未签名的对象。 */
    public Map<String, Object> body() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("v", v);
        m.put("id", id);
        m.put("action", action);
        m.put("params", new LinkedHashMap<String, Object>(params));
        m.put("created", created);
        m.put("expires", expires);
        m.put("nonce", nonce);
        m.put("session", session);
        m.put("kid", kid);
        return m;
    }

    public Map<String, Object> signed() {
        Map<String, Object> m = body();
        m.put("sig", Hmac.sign(key, Hmac.CMD_PREFIX, m));
        return m;
    }

    public byte[] bytes() {
        return Canon.canonical(signed());
    }

    public String fileName() {
        return id + ".json";
    }
}
