package com.xycs.vmbench.lab;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Redactor 的单元测试和金丝雀属性测试。
 *  - 金丝雀：令牌、邮箱、IP、MAC、序列号、ANDROID_ID、IMEI、SSID、URL、路径、K 的子串，
 *    在任意位置、大小写变化、全角、URL 编码、折行拆开、夹隐形字符/ANSI 的各种组合下，脱敏后必须消失；
 *  - 保留项：诊断行（G0 PASS、stage、fp_hash、内核版本、虚拟机网段 10.0.2.x、虚拟机 MAC、中文）必须原样保留；
 *  - 不动点：redact 的输出再 redact 不变，scrub 对 redact 的输出没有命中。
 * 随机种子固定（可 -Dlab.redact.seed=… 换种子，-Dlab.redact.n=… 加大每类用例数）。
 */
public final class LabRedactorTest {
    static final LabTestKit t = new LabTestKit("LabRedactorTest");
    static final String ALNUM = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";

    static Random rnd;
    static byte[] key;
    static Redactor red;

    public static void main(String[] args) {
        long seed = Long.getLong("lab.redact.seed", 20261215L);
        int n = Integer.getInteger("lab.redact.n", 40);
        rnd = new Random(seed);
        key = new byte[32];
        rnd.nextBytes(key);
        red = new Redactor().addKey(key);
        cleanTests();
        unitTests();
        retentionTests();
        propertyTests(n);
        t.done();
    }

    // ------------------------------------------------------------------ 工具

    static String rs(int len, String alphabet) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < len; i++) sb.append(alphabet.charAt(rnd.nextInt(alphabet.length())));
        return sb.toString();
    }

    static String hex(int len) {
        return rs(len, "0123456789abcdef");
    }

    /** 与 Redactor 无关的规范化：解 %XX 两层、全角折半角、只留可打印非空白 ASCII、转小写。 */
    static String norm(String s) {
        for (int round = 0; round < 2; round++) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '%' && i + 2 < s.length() + 0 && Character.digit(s.charAt(i + 1), 16) >= 0 && Character.digit(s.charAt(i + 2), 16) >= 0) {
                    int v = Character.digit(s.charAt(i + 1), 16) * 16 + Character.digit(s.charAt(i + 2), 16);
                    if (v >= 0x20 && v <= 0x7e) {
                        sb.append((char) v);
                        i += 2;
                        continue;
                    }
                }
                sb.append(c);
            }
            s = sb.toString();
        }
        StringBuilder o = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0xFF01 && c <= 0xFF5E) c = (char) (c - 0xFEE0);
            if (c >= 0x21 && c <= 0x7e) o.append(Character.toLowerCase(c));
        }
        return o.toString();
    }

    static boolean has(String hay, String needle) {
        return hay.indexOf(needle) >= 0;
    }

    static String r(String s) {
        return red.redact(s).text;
    }

    // ------------------------------------------------------------------ 清洗

    static void cleanTests() {
        t.eq("中文原样", "虚拟机已启动，耗时 41 秒（正常）", Redactor.clean("虚拟机已启动，耗时 41 秒（正常）"));
        t.eq("表情符号原样", "ok 😀 done", Redactor.clean("ok 😀 done"));
        t.eq("换行和制表保留", "a\nb\tc", Redactor.clean("a\nb\tc"));
        t.eq("CRLF 变 LF", "a\nb", Redactor.clean("a\r\nb"));
        t.eq("单独的 CR 变 LF", "a\nb", Redactor.clean("a\rb"));
        t.eq("零宽字符", "abc", Redactor.clean("a​b‍c⁠﻿"));
        t.eq("双向控制字符", "abc", Redactor.clean("a‮b‪c⁦⁩‏"));
        t.eq("Tag 字符（增补平面）", "ab", Redactor.clean("a󠁁b󠁿"));
        t.eq("变体选择符", "ab", Redactor.clean("a️b󠄀"));
        t.eq("软连字符", "ab", Redactor.clean("a­b"));
        t.eq("控制字符", "ab", Redactor.clean("a\u0000b\u0007\u007F\u009F"));
        t.eq("NEL 变换行", "a\nb", Redactor.clean("a\u0085b"));
        t.eq("孤立代理项", "ab", Redactor.clean("a\uD800b\uDC00"));
        t.eq("ANSI 颜色", "red", Redactor.clean("\u001b[31mred\u001b[0m"));
        t.eq("ANSI 带参数", "x", Redactor.clean("\u001b[1;31;4mx\u001b[K"));
        t.eq("ANSI OSC（BEL 结尾）", "a b", Redactor.clean("a \u001b]0;title\u0007b"));
        t.eq("ANSI OSC（ST 结尾）", "ab", Redactor.clean("a\u001b]8;;http://x\u001b\\b"));
        t.eq("C1 CSI", "x", Redactor.clean("\u009b31mx"));
        t.eq("孤立 ESC", "ab", Redactor.clean("a\u001bb"));
        t.eq("不间断空格/全角空格变普通空格", "a b c", Redactor.clean("a b　c"));
        t.eq("行分隔符变换行", "a\nb\nc", Redactor.clean("a b c"));
        t.eq("空串", "", Redactor.clean(""));
        t.eq("redact 也做清洗", "ab", r("a​b"));
    }

    // ------------------------------------------------------------------ 单元用例

    static void gone(String name, String in, String... secrets) {
        Redactor.Out o = red.redact(in);
        for (String s : secrets) t.check(name + "：" + s + " 应当消失", !has(o.text, s));
        t.check(name + "：有命中", o.hits > 0);
        Redactor.Out again = red.scrub(o.text);
        t.eq(name + "：终检无命中", 0, again.hits);
        t.eq(name + "：redact 不动点", o.text, r(o.text));
    }

    static void unitTests() {
        gone("github_pat", "token=github_pat_11ABCDEFG0xyzXYZ1234567890_abcdefghijklmnopqrstuvwxyz0123456789 end", "github_pat_", "11ABCDEFG0xyz");
        gone("ghp", "push with ghp_abcdefghijklmnopqrstuvwxyz0123456789 ok", "ghp_abcdef");
        gone("gho/ghs", "gho_1234567890abcdefghij and ghs_1234567890abcdefghij", "gho_1234", "ghs_1234");
        gone("Bearer", "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig end", "eyJhbGci");
        gone("Bearer 单独", "got Bearer abcdefgh12345678 now", "abcdefgh12345678");
        gone("Authorization 头", "Authorization: Basic dXNlcjpwYXNzd29yZA==\nnext", "dXNlcjpwYXNz");
        gone("邮箱", "mail a.b+c@example.co.uk here", "a.b+c@example.co.uk");
        gone("IPv4", "peer 192.168.1.77:5555 and 203.0.113.9", "192.168.1.77", "203.0.113.9");
        gone("IPv4 环回", "127.0.0.1 bound", "127.0.0.1");
        gone("IPv6 完整", "addr 2001:0db8:85a3:0000:0000:8a2e:0370:7334 up", "2001:0db8:85a3");
        gone("IPv6 压缩", "addr fe80::1c2d:3e4f:5a6b:7c8d%wlan0 up", "fe80::1c2d");
        gone("IPv6 ::1", "bind ::1 port", "::1");
        gone("MAC 冒号", "wlan0 link/ether a4:5e:60:d1:22:9b brd", "a4:5e:60:d1:22:9b");
        gone("MAC 横线大写", "mac A4-5E-60-D1-22-9B x", "A4-5E-60-D1-22-9B");
        gone("serialno 内核参数", "androidboot.serialno=R5CT1234ABC console=ttyS0", "R5CT1234ABC");
        gone("getprop 格式", "[ro.serialno]: [R5CT1234ABC]\n[ro.build.id]: [UP1A]", "R5CT1234ABC");
        gone("ro.boot.serialno", "ro.boot.serialno=ZX81ABC123", "ZX81ABC123");
        gone("serial number", "Serial number: 0123456789ABCDEF", "0123456789ABCDEF");
        gone("android_id", "android_id=9774d56d682e549c ok", "9774d56d682e549c");
        gone("Android ID 带空格", "Android ID: 9774d56d682e549c", "9774d56d682e549c");
        gone("android-<hex> 设备名", "hostname android-9774d56d682e549c up", "9774d56d682e549c");
        gone("IMEI", "IMEI: 490154203237518", "490154203237518");
        gone("SSID 引号", "SSID: \"My Home WiFi\"", "My Home WiFi");
        gone("ssid= 无引号", "ssid=CoffeeShop_5G bssid=11:22:33:44:55:66", "CoffeeShop_5G", "11:22:33:44:55:66");
        gone("URL", "fetch https://evil.example.com/path/x?token=abc123 done", "evil.example.com", "abc123");
        gone("非 http 的 URL", "open ssh://root@10.9.8.7/data", "root@10.9.8.7");
        gone("/data/user 路径", "open /data/user/0/com.xycs.vmbench/files/secret.db failed", "com.xycs.vmbench/files");
        gone("/data/data 路径", "stat /data/data/com.foo.bar/shared_prefs/x.xml", "com.foo.bar");
        gone("/storage/emulated 路径", "read /storage/emulated/0/Download/passwords.txt", "passwords.txt");
        gone("外置存储卡路径", "read /storage/1A2B-3C4D/DCIM/passwords.txt", "passwords.txt");
        gone("外置存储卡的挂载路径", "read /mnt/media_rw/1A2B-3C4D/DCIM/passwords.txt", "passwords.txt");
        gone("/data_mirror 路径", "read /data_mirror/data_ce/null/0/com.a/passwords.txt", "passwords.txt");
        gone("password=", "login password=hunter2hunter2 ok", "hunter2hunter2");
        gone("api_key", "api_key: abcDEF123456xyz", "abcDEF123456xyz");

        // 安全审查实测的「漏网」样例（回归）：以下以前原样输出
        gone("SSID 无引号含空格", "SSID: My Home Wifi", "My", "Home", "Wifi");
        gone("SSID 无引号含空格后面还有字段", "ssid=Cafe Free Net bssid=11:22:33:44:55:66 freq=2412", "Cafe", "Free", "Net", "11:22:33:44:55:66");
        gone("wpa ssid 没有等号", "wpa ssid 'My Net' psk", "My Net");
        // 虚拟机里模拟的 Wi-Fi（v167）：内核参数里是十六进制，cmd wifi status 里没有 ssid 这个词
        gone("um_wifi 的内核参数", "vec0:transport=bess,wifi=1 um_wifi.ssid=486f6d652d33463741 um_wifi.bssid=ae:5b:27:01:9c:44 um_wifi.sec=1", "486f6d652d33463741", "ae:5b:27:01:9c:44");
        gone("cmd wifi status", "Wifi is connected to \"我的 家\"", "我的 家");
        gone("Serial 单独", "Serial: ABC12345 ok", "ABC12345");
        gone("hostname 无分隔符", "hostname Alices-iPhone", "Alices-iPhone");
        gone("hostname=", "dhcp hostname=Bobs-Pixel8", "Bobs-Pixel8");
        gone("account", "account: alice.zhang", "alice.zhang");
        gone("/data/app 随机路径", "load /data/app/~~x7Yz==/com.a-y7Q==/base.apk ok", "com.a-y7Q");
        gone("/data/local", "push /data/local/tmp/foo-secret.bin", "foo-secret");
        gone("/proc/<pid>", "read /proc/1234/cmdline", "cmdline");
        gone("通用 token=", "token=abcdefghijklmnop", "abcdefghijklmnop");
        gone("key: 长值", "key: AIzaSyD-abcdefghijklmnopqrstuvwxyz012", "AIzaSyD", "abcdefghijklmnop");
        gone("AIza 单独", "using AIzaSyD-abcdefghijklmnopqrstuvwxyz012 now", "AIzaSyD");
        t.eq("盲文空白被清掉", "ab", Redactor.clean("a\u2800b"));
        t.eq("乐谱格式控制符被清掉", "ab", Redactor.clean("a\uD834\uDD73b"));
        // 不能误伤：调试需要的行
        // （已知的过度脱敏：「hostname 某单词」里的单词也会被抹掉，宁可多抹）
        for (String keep : new String[] {"G0 PASS stage=3 cpu=8 freq=2000", "token_count=3 key_count=5 ssid_count=2", "key=short", "serial console ttyS0"}) {
            t.eq("保留：" + keep, keep, red.redact(keep).text);
        }

        // K 的任何 ≥12 字符子串（三种写法）
        String b64u = Base64.getUrlEncoder().withoutPadding().encodeToString(key);
        String b64s = Base64.getEncoder().withoutPadding().encodeToString(key);
        String hx = Hmac.hex(key);
        gone("K 全文 base64url", "key is " + b64u + " ok", b64u, b64u.substring(0, 20));
        gone("K 标准 base64", "key is " + b64s + " ok", b64s.substring(0, 20));
        gone("K 十六进制", "key is " + hx + " ok", hx.substring(0, 20));
        gone("K 的 12 字符子串", "frag " + b64u.substring(5, 17) + " frag", b64u.substring(5, 17));
        gone("K 的末尾 12 字符", "frag " + hx.substring(hx.length() - 12) + " frag", hx.substring(hx.length() - 12));
        gone("K 的子串（小写）", "frag " + b64u.substring(3, 30).toLowerCase(Locale.ROOT) + " frag", b64u.substring(3, 30).toLowerCase(Locale.ROOT));
        gone("K 的子串（大写）", "frag " + b64u.substring(3, 30).toUpperCase(Locale.ROOT) + " frag", b64u.substring(3, 30).toUpperCase(Locale.ROOT));
        t.check("K 的 11 字符不动（太短，误伤风险大）", has(r("x " + b64u.substring(5, 16) + " y"), b64u.substring(5, 16)));
        t.check("K 的两段 11 字符不相连不动", has(r(b64u.substring(0, 11) + " " + b64u.substring(11, 22)), b64u.substring(0, 11)));
        // 额外登记的密钥
        Redactor extra = new Redactor().addSecret("my-extra-secret-value-123").addSecret("short");
        t.check("addSecret 登记的串被抹掉", !has(extra.redact("x my-extra-secret-value-123 y").text, "extra-secret"));
        t.check("太短的密钥不登记（避免把常见词抹掉）", has(extra.redact("a short word").text, "short"));
        t.check("没登记密钥的 Redactor 不抹 K", has(new Redactor().redact("x " + b64u + " y").text, b64u));

        // 占位符形式
        t.eq("IPv4 占位符", "ip <IP> end", r("ip 203.0.113.9 end"));
        t.eq("邮箱占位符", "to <EMAIL>!", r("to a@b.cc!"));
        t.eq("序列号只换值", "androidboot.serialno=<SERIAL> console", r("androidboot.serialno=ABC123XYZ console"));
        t.eq("终检占位符", "ip [REDACTED:ip] end", red.scrub("ip 203.0.113.9 end").text);
        t.eq("终检占位符不再命中", 0, red.scrub("ip [REDACTED:ip] [REDACTED:serial] serialno=[REDACTED:serial] ssid=[REDACTED:ssid] android_id=[REDACTED:androidid]").hits);
        // 所有类型的混合文本：redact 之后 scrub 无命中，scrub 自己也是不动点
        String all = "a@b.cc 203.0.113.9 fe80::1c2d:3e4f 11:22:33:44:55:66 github_pat_AAAAAAAAAAAA ghp_BBBBBBBBBBBBBBB Bearer CCCCCCCCCCCC "
                + "https://x.example.org/p serialno=QQ11 android_id=0123456789abcdef IMEI: 490154203237518 ssid=Foo /data/user/0/a/b password=zzzzzz";
        Redactor.Out o = red.redact(all);
        t.check("混合文本命中很多", o.hits >= 10);
        t.eq("混合文本终检无命中", 0, red.scrub(o.text).hits);
        Redactor.Out s1 = red.scrub(all);
        t.eq("scrub 输出是不动点", s1.text, red.scrub(s1.text).text);
        t.eq("scrub 输出再 scrub 无命中", 0, red.scrub(s1.text).hits);
        t.check("命中类型被记录", o.kinds.containsAll(Arrays.asList("email", "ip", "ip6", "mac", "token", "url", "serial", "androidid", "imei", "ssid", "path", "secret")));
        t.eq("双重 URL 编码的 IP", "x <IP> y", r("x 203%252E0%252E113%252E9 y"));
        t.eq("单层 URL 编码的 IP", "x <IP> y", r("x 203%2E0%2E113%2E9 y"));
        t.eq("URL 编码的邮箱", "x <EMAIL> y", r("x a%40b.cc y"));
        t.eq("全角的 IP", "x <IP> y", r("x \uFF12\uFF10\uFF13\uFF0E\uFF10\uFF0E\uFF11\uFF11\uFF13\uFF0E\uFF19 y"));
        t.eq("全角的邮箱", "x <EMAIL> y", r("x \uFF41\uFF20\uFF42\uFF0E\uFF43\uFF43 y"));
        // 行尾的邮箱/IP 不会吃掉下一行的开头（折行识别只在原文没有完整匹配时才向下一行延伸）
        t.eq("行尾邮箱后紧跟 G0 PASS 行", "mail <EMAIL>\nG0 PASS gate=ok", r("mail a@b.cc\nG0 PASS gate=ok"));
        t.eq("行尾 IP 后紧跟数字开头的行", "peer <IP>\n12 more lines", r("peer 203.0.113.9\n12 more lines"));
        t.eq("行尾 MAC 后紧跟十六进制开头的行", "mac <MAC>\nabc ok", r("mac a4:5e:60:d1:22:9b\nabc ok"));
        t.eq("折行拆开的 MAC 仍被抓到", "mac <MAC> ok", r("mac a4:5e:60:d1:2\n2:9b ok"));
        t.eq("折行拆开的邮箱仍被抓到", "mail <EMAIL> ok", r("mail user@exam\nple.com ok"));
        // 重叠合并
        t.eq("URL 里的邮箱/IP 一起被一个占位符吃掉", "see <URL> ok", r("see https://u:p@192.168.0.1:8080/a@b.cc ok"));
        // 空串、纯中文
        t.eq("空串", "", r(""));
        t.eq("0 命中", 0, red.redact("纯中文，没有敏感信息").hits);
        // 超长文本不爆（32 KB 的日志，开头结尾各放一个金丝雀）
        StringBuilder big = new StringBuilder("203.0.113.9 start\n");
        for (int i = 0; i < 1500; i++) big.append("line ").append(i).append(" G0 PASS gate=ok stage=9 虚拟机\n");
        big.append("end a@b.cc");
        long t0 = System.nanoTime();
        String bo = r(big.toString());
        long ms = (System.nanoTime() - t0) / 1000000;
        t.check("32 KB 日志脱敏 < 3 秒（实际 " + ms + " ms）", ms < 3000);
        t.check("大文本里两个金丝雀都没了", !has(bo, "203.0.113.9") && !has(bo, "a@b.cc") && has(bo, "line 1499 G0 PASS gate=ok stage=9 虚拟机"));
    }

    // ------------------------------------------------------------------ 保留项

    static final String[] BENIGN = {
        "G0 PASS gate=ok kgsl=1 fp_hash=3f2a9c7e1b4d8a60",
        "G0 FAIL reason=timeout stage=4",
        "stage=9 booted=1 cpu_pct=62 rss_mb=1843",
        "stage 3: mounting rootfs",
        "kernel 6.1.75-android14-11-g3f2a9c7e1b4d uml",
        "Linux version 6.12.0-rc3 (builder@host) #1 SMP",
        "guest ip 10.0.2.15 gw 10.0.2.2 dns 10.0.2.3",
        "guest mac 5a:94:ef:e4:0c:ee up",
        "time 12:34:56 date 2026-12-15 03:15:00",
        "版本 1.2.3 耗时 41.5 秒，帧率 59.8",
        "虚拟机已启动（vm1），共享目录 /sdcard 不读取",
        "boot_ms=41200 thermal=0 battery_pct=81 temp_c10=372",
        "addr 0xffff8000087f1234 len 4096 sha 0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
        "uuid 123e4567-e89b-12d3-a456-426614174000",
        "SM8550 Snapdragon 8 Gen 2 Adreno 740 GLES 3.2",
        "ratio 3.14 pi x=1.5e3 a::b std::string Foo::bar",
        "mem 12:34 stage:3 ok:true",
        "== 网络诊断 == ping 10.0.2.2 ok 3ms ==网络诊断结束==",
    };

    static void retentionTests() {
        for (String s : BENIGN) t.eq("保留: " + s, s, r(s));
        StringBuilder sb = new StringBuilder();
        for (String s : BENIGN) sb.append(s).append('\n');
        t.eq("保留: 全部拼在一起", sb.toString(), r(sb.toString()));
        t.eq("保留: 虚拟机 MAC 大写写法", "guest mac 5A:94:EF:E4:0C:EE up", r("guest mac 5A:94:EF:E4:0C:EE up"));
        t.eq("保留: 10.0.2.x 全网段", "10.0.2.1 10.0.2.255", r("10.0.2.1 10.0.2.255"));
        t.eq("10.0.3.x 不在虚拟机网段", "<IP>", r("10.0.3.1"));
        t.eq("10.0.2 只有三段不算 IP，保留", "10.0.2", r("10.0.2"));
        // 随机拼接的良性文本：恒等
        for (int i = 0; i < 300; i++) {
            StringBuilder b = new StringBuilder();
            int k = 1 + rnd.nextInt(5);
            for (int j = 0; j < k; j++) b.append(BENIGN[rnd.nextInt(BENIGN.length)]).append(rnd.nextBoolean() ? "\n" : " | ");
            String in = b.toString();
            if (!in.equals(r(in))) {
                t.check("随机良性拼接应当原样保留: " + in, false);
                break;
            }
            t.pass++;
        }
    }

    // ------------------------------------------------------------------ 金丝雀属性测试

    /** 返回 {金丝雀原文, 需要在输出里消失的小写针}。针只含可打印非空白 ASCII。 */
    static String[] canary(int kind) {
        switch (kind) {
            case 0: {
                String[] pre = {"203.0.113.", "198.51.100.", "192.0.2.", "192.168.", "172.16.", "100.64.", "10.1."};
                String p = pre[rnd.nextInt(pre.length)];
                String ip = p.endsWith("168.") || p.endsWith("16.") || p.endsWith("64.") || p.endsWith("1.") ? p + (1 + rnd.nextInt(250)) + "." + (1 + rnd.nextInt(250)) : p + (1 + rnd.nextInt(250));
                return new String[] {ip, ip};
            }
            case 1: {
                String ip6;
                if (rnd.nextBoolean()) {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < 8; i++) sb.append(i > 0 ? ":" : "").append(hex(1 + rnd.nextInt(4)));
                    ip6 = sb.toString();
                    if (!ip6.matches(".*[0-9].*")) ip6 = "1" + ip6.substring(1);
                } else {
                    ip6 = "fe80::" + hex(4) + ":" + hex(4) + ":" + rs(1, "0123456789") + hex(3);
                }
                return new String[] {ip6, ip6};
            }
            case 2: {
                String sep = rnd.nextBoolean() ? ":" : "-";
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < 6; i++) sb.append(i > 0 ? sep : "").append(hex(2));
                String mac = sb.toString();
                if (mac.toLowerCase(Locale.ROOT).replace('-', ':').equals(Redactor.GUEST_MAC)) mac = "02" + mac.substring(2);
                return new String[] {mac, mac};
            }
            case 3: {
                String e = rs(3 + rnd.nextInt(6), "abcdefghijklmnopqrstuvwxyz0123456789") + (rnd.nextBoolean() ? "." + rs(4, "abcdefghijklmnopqrstuvwxyz") : "") + "@" + rs(3 + rnd.nextInt(5), "abcdefghijklmnopqrstuvwxyz") + ".com";
                return new String[] {e, e};
            }
            case 4: {
                String tk = "github_pat_" + rs(22, ALNUM) + "_" + rs(40, ALNUM + "_");
                return new String[] {tk, tk};
            }
            case 5: {
                String tk = "ghp_" + rs(36, ALNUM);
                return new String[] {tk, tk};
            }
            case 6: {
                String body = rs(30, ALNUM + "._~+/=-");
                return new String[] {"Bearer " + body, body};
            }
            case 7: {
                String body = rs(24, ALNUM);
                return new String[] {"Authorization: Basic " + body, body};
            }
            case 8: {
                String val = rs(10 + rnd.nextInt(6), "ABCDEFGHJKLMNPQRSTUVWXYZ0123456789");
                String[] forms = {"androidboot.serialno=" + val, "[ro.serialno]: [" + val + "]", "ro.boot.serialno: " + val, "Serial number = " + val};
                // 最后一种带空格的写法没有 "serial number" 这样的关键字，换成 serialno
                String c = forms[rnd.nextInt(3)];
                return new String[] {c, val};
            }
            case 9: {
                String h = hex(16);
                return rnd.nextBoolean() ? new String[] {"android_id=" + h, h} : new String[] {"android-" + h, h};
            }
            case 10: {
                String d = rs(15, "0123456789");
                return new String[] {"IMEI: " + d, d};
            }
            case 11: {
                String v = "Net_" + rs(8, ALNUM);
                return new String[] {"ssid=\"" + v + "\"", v};
            }
            case 12: {
                String host = rs(8, "abcdefghijklmnopqrstuvwxyz0123456789") + ".example.net";
                String path = rs(6, "abcdefghijklmnopqrstuvwxyz");
                String u = (rnd.nextBoolean() ? "https://" : "http://") + host + "/" + path + "?k=" + rs(8, ALNUM);
                return new String[] {u, host};
            }
            case 13: {
                String tail = rs(10, "abcdefghijklmnopqrstuvwxyz0123456789");
                return new String[] {"/data/user/0/com.example.app/files/" + tail, tail};
            }
            case 14: {
                String v = rs(10, ALNUM);
                return new String[] {"password=" + v, v};
            }
            default: {
                // K 的子串（三种写法，长度 12..全长）
                String[] forms = {Base64.getUrlEncoder().withoutPadding().encodeToString(key), Base64.getEncoder().withoutPadding().encodeToString(key), Hmac.hex(key)};
                String f = forms[rnd.nextInt(3)];
                int len = 12 + rnd.nextInt(f.length() - 11);
                int at = rnd.nextInt(f.length() - len + 1);
                String sub = f.substring(at, at + len);
                return new String[] {sub, sub.toLowerCase(Locale.ROOT)};
            }
        }
    }

    static final String[] KIND_NAMES = {"IPv4", "IPv6", "MAC", "邮箱", "github_pat", "ghp", "Bearer", "Authorization", "序列号", "android_id", "IMEI", "SSID", "URL", "路径", "password", "K 子串"};

    static final String[] INVIS = {"​", "‍", "⁠", "﻿", "‮", "­", "󠁁", "\u001b[0m", "\u001b[1;31m", "‏", "️"};

    /** 把金丝雀按字符切成「标记」：普通字符、%XX 转义、全角字符各算一个标记，插入只发生在标记之间。 */
    static List<String> tokens(String c, boolean fullwidth, boolean percent, boolean dbl) {
        List<String> out = new ArrayList<String>();
        for (int i = 0; i < c.length(); i++) {
            char ch = c.charAt(i);
            String tk = String.valueOf(ch);
            if (fullwidth && ch >= 0x21 && ch <= 0x7e && rnd.nextInt(3) != 0) tk = String.valueOf((char) (ch + 0xFEE0));
            else if (fullwidth && ch == ' ') tk = "　";
            else if (percent && ch >= 0x20 && ch <= 0x7e && rnd.nextBoolean()) {
                String h = String.format("%02x", (int) ch);
                tk = "%" + (dbl ? "25" : "") + (rnd.nextBoolean() ? h : h.toUpperCase(Locale.ROOT));      // dbl：双重编码，% 自己再编成 %25
            }
            out.add(tk);
        }
        return out;
    }

    static boolean spaceTok(String tk) {
        return tk.equals(" ") || tk.equalsIgnoreCase("%20") || tk.equalsIgnoreCase("%2520") || tk.equals("　");
    }

    /** mode 位：1 大写 2 小写 4 全角 8 百分号 16 折行 32 隐形字符 64 双重百分号（与 8 同用）。 */
    static String variant(String canary, int mode) {
        String c = canary;
        if ((mode & 1) != 0) c = c.toUpperCase(Locale.ROOT);
        else if ((mode & 2) != 0) c = c.toLowerCase(Locale.ROOT);
        List<String> tk = tokens(c, (mode & 4) != 0, (mode & 8) != 0, (mode & 64) != 0);
        if ((mode & 16) != 0 && tk.size() > 4) {
            int cuts = 1 + rnd.nextInt(2);
            for (int i = 0; i < cuts; i++) {
                int p = 2 + rnd.nextInt(tk.size() - 3);
                if (p > 0 && p < tk.size() && !spaceTok(tk.get(p - 1)) && !spaceTok(tk.get(p))
                        && !tk.get(p - 1).startsWith("\n") && !tk.get(p).startsWith("\n")) {      // 真实折行是单个换行，不会连着两个
                    String ind = rs(rnd.nextInt(5), " \t");
                    tk.add(p, "\n" + ind);
                }
            }
        }
        if ((mode & 32) != 0) {
            int n = 1 + rnd.nextInt(3);
            for (int i = 0; i < n; i++) tk.add(rnd.nextInt(tk.size() + 1), INVIS[rnd.nextInt(INVIS.length)]);
        }
        StringBuilder sb = new StringBuilder();
        for (String s : tk) sb.append(s);
        return sb.toString();
    }

    static final String CTX = "abcdefghijklmnopqrstuvwxyz0123456789 .:/_-=,\n  虚拟机启动完成ABC";

    static void propertyTests(int n) {
        int skipped = 0, total = 0;
        int[] modes = {0, 1, 2, 4, 8, 16, 32, 4 | 8, 16 | 32, 1 | 8 | 16, 2 | 4 | 32, 8 | 16 | 32, 4 | 16, 1 | 4 | 8 | 16 | 32, 8 | 64, 1 | 8 | 64, 8 | 16 | 32 | 64};
        for (int kind = 0; kind < KIND_NAMES.length; kind++) {
            int failedHere = 0;
            for (int i = 0; i < n * modes.length / 4 + 1; i++) {
                String[] cn = canary(kind);
                int mode = modes[rnd.nextInt(modes.length)];
                String v = variant(cn[0], mode);
                String pre = rs(rnd.nextInt(24), CTX), suf = rs(rnd.nextInt(24), CTX);
                String in = pre + v + suf;
                String needle = norm(cn[1]);
                total++;
                if (!has(norm(Redactor.clean(in)), needle)) {      // 前后缀凑出了 %xx 之类，针本身没进输入：不算
                    skipped++;
                    continue;
                }
                Redactor.Out o = red.redact(in);
                String ns = norm(o.text);
                boolean ok = !has(ns, needle);
                if (kind == 15) {                                  // K：任何 12 字符窗口都不许留下
                    String lowSub = norm(cn[0]);
                    for (int a = 0; ok && a + 12 <= lowSub.length(); a++) if (has(ns, lowSub.substring(a, a + 12))) ok = false;
                }
                boolean fixed = o.text.equals(r(o.text)) && red.scrub(o.text).hits == 0;
                boolean clean = o.text.equals(Redactor.clean(o.text));
                if (!ok || !fixed || !clean) {
                    failedHere++;
                    if (failedHere <= 3) {
                        t.check(KIND_NAMES[kind] + " 模式 " + mode + (ok ? "" : " 金丝雀没消失") + (fixed ? "" : " 非不动点/终检有命中") + (clean ? "" : " 输出里还有隐形字符")
                                + "\n    输入: " + show(in) + "\n    输出: " + show(o.text) + "\n    针: " + needle, false);
                    }
                } else {
                    t.pass++;
                }
            }
        }
        t.check("属性测试被跳过的用例不到 5%（" + skipped + "/" + total + "）", skipped * 20 < total);
        System.out.println("  属性测试 " + total + " 例，跳过 " + skipped + " 例");

        // 带金丝雀的多行日志：金丝雀单独占一行或一段，旁边的诊断行原样保留
        for (int i = 0; i < n * 5; i++) {
            int kind = rnd.nextInt(KIND_NAMES.length);
            String[] cn = canary(kind);
            String v = variant(cn[0], rnd.nextBoolean() ? 0 : 1 | 4 | 32);
            StringBuilder b = new StringBuilder();
            List<String> keep = new ArrayList<String>();
            int at = rnd.nextInt(4);
            for (int j = 0; j < 4; j++) {
                String line = BENIGN[rnd.nextInt(BENIGN.length)];
                keep.add(line);
                b.append(line).append("\n\n");
                if (j == at) b.append("note: ").append(v).append("\n\n");
            }
            String o = r(b.toString());
            boolean ok = !has(norm(o), norm(cn[1]));
            for (String k : keep) ok &= has(o, k);
            if (!ok) {
                t.check(KIND_NAMES[kind] + " 夹在诊断行之间：金丝雀应消失、诊断行应保留\n    输入: " + show(b.toString()) + "\n    输出: " + show(o), false);
                break;
            }
            t.pass++;
        }
    }

    static String show(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\n') sb.append("\\n");
            else if (c == '\t') sb.append("\\t");
            else if (c < 0x20 || c > 0x7e) sb.append(String.format("\\u%04x", (int) c));
            else sb.append(c);
        }
        return sb.length() > 600 ? sb.substring(0, 600) + "…" : sb.toString();
    }
}
