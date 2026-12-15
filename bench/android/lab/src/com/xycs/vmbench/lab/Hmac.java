package com.xycs.vmbench.lab;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 签名：sig = "hmac-sha256:" + hex(HMAC_SHA256(K, 域前缀 + canonical(去掉 sig 的对象)))。
 * 命令用 CMD_PREFIX，结果用 RES_PREFIX，防止拿命令的签名冒充结果。比较用常量时间。
 * 这里只依赖 javax.crypto；真机上 K 在 Keystore 里时由别的类实现同一约定，本类供测试和 :lab 之外的纯 Java 使用。
 */
public final class Hmac {
    public static final byte[] CMD_PREFIX = "vmlab-cmd-v1\n".getBytes(StandardCharsets.US_ASCII);
    public static final byte[] RES_PREFIX = "vmlab-res-v1\n".getBytes(StandardCharsets.US_ASCII);
    public static final String SIG_TAG = "hmac-sha256:";
    public static final int KEY_BYTES = 32;

    private Hmac() {}

    public static byte[] hmacSha256(byte[] key, byte[] msg) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(msg);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 不可用", e);
        }
    }

    /** base64url（无填充，43 字符）解出 32 字节密钥；非规范编码（带填充、末位多余比特非零、含空白）一律拒绝，返回 null 不抛异常。 */
    public static byte[] decodeKey(String b64u) {
        if (b64u == null || b64u.length() != 43) return null;
        byte[] k;
        try {
            k = Base64.getUrlDecoder().decode(b64u);
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (k.length != KEY_BYTES) return null;
        String back = Base64.getUrlEncoder().withoutPadding().encodeToString(k);
        return back.equals(b64u) ? k : null;
    }

    public static String encodeKey(byte[] key) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(key);
    }

    public static String hex(byte[] b) {
        char[] d = "0123456789abcdef".toCharArray();
        char[] o = new char[b.length * 2];
        for (int i = 0; i < b.length; i++) {
            o[2 * i] = d[(b[i] >> 4) & 15];
            o[2 * i + 1] = d[b[i] & 15];
        }
        return new String(o);
    }

    public static byte[] unhex(String s) {
        if (s.length() % 2 != 0) throw new IllegalArgumentException("奇数长度的十六进制");
        byte[] o = new byte[s.length() / 2];
        for (int i = 0; i < o.length; i++) {
            int hi = Character.digit(s.charAt(2 * i), 16), lo = Character.digit(s.charAt(2 * i + 1), 16);
            if (hi < 0 || lo < 0) throw new IllegalArgumentException("非十六进制字符");
            o[i] = (byte) (hi * 16 + lo);
        }
        return o;
    }

    /** 对「去掉 sig 之后的对象」签名，返回完整的 sig 串。 */
    public static String sign(byte[] key, byte[] prefix, Map<String, Object> obj) {
        Map<String, Object> body = new LinkedHashMap<String, Object>(obj);
        body.remove("sig");
        byte[] c = Canon.canonical(body);
        byte[] msg = new byte[prefix.length + c.length];
        System.arraycopy(prefix, 0, msg, 0, prefix.length);
        System.arraycopy(c, 0, msg, prefix.length, c.length);
        return SIG_TAG + hex(hmacSha256(key, msg));
    }

    /** 验签。sig 缺失 / 不是字符串 / 格式不对（含大写十六进制）/ 对象无法规范化 → false，永不抛异常。 */
    public static boolean verify(byte[] key, byte[] prefix, Map<String, Object> obj) {
        try {
            Object s = obj.get("sig");
            if (!(s instanceof String)) return false;
            String got = (String) s;
            if (got.length() != SIG_TAG.length() + 64 || !got.startsWith(SIG_TAG)) return false;
            for (int i = SIG_TAG.length(); i < got.length(); i++) {
                char c = got.charAt(i);
                if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
            }
            String want = sign(key, prefix, obj);
            return MessageDigest.isEqual(got.getBytes(StandardCharsets.US_ASCII), want.getBytes(StandardCharsets.US_ASCII));
        } catch (RuntimeException e) {
            return false;
        }
    }
}
