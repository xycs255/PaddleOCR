package com.xycs.vmbench.lab;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 出站文字脱敏（所有离开手机的文字必经）。分两步：
 *
 * 1) {@link #clean}：清掉对读者有害的不可见内容——ANSI 转义、控制字符、零宽/双向控制/Tag 字符/变体选择符、
 *    孤立代理项；各种空格统一成普通空格；CR 统一成 LF。中文等可见字符原样保留。
 * 2) 识别敏感串并替换成 &lt;KIND&gt;：令牌（github_pat_/ghp_…/Bearer/Authorization 头）、邮箱、MAC（保留虚拟机自己的）、
 *    IPv4/IPv6（保留 10.0.2.x 虚拟机网段）、URL、/data/user 等应用路径、序列号/ANDROID_ID/IMEI/SSID 字段值、
 *    password=/secret= 之类的值，以及「已登记密钥的任何 ≥12 字符子串」（K 的 base64url/base64/十六进制三种写法）。
 *
 * 识别在「影子文本」上做，影子与原文逐字符对应：全角 ASCII 折成半角、非 ASCII 数字折成 0-9、百分号编码解两层，
 * 另外再做一份「去掉换行及其后缩进」的影子，抓被日志折行拆开的串；匹配位置映射回原文再替换。
 * 所以大小写、全角、URL 编码、拆行、夹隐形字符的变体都能抓到。识别不用单词边界（金丝雀可以紧贴任何字符）。
 *
 * {@link #scrub} 是终检：同一套识别，占位符换成 [REDACTED:kind]；命中说明前面漏了，调用方据此置 scrubbed=true。
 * 两个方法都可重复调用：对自己的输出再跑一遍应当没有命中（占位符不会被再识别）。
 */
public class Redactor {
    /** 虚拟机自己的 MAC（见引擎里的 GUEST_MAC 常量），诊断需要，保留。 */
    public static final String GUEST_MAC = "5a:94:ef:e4:0c:ee";
    public static final int MIN_SECRET = 12;
    static final int MAX_ROUNDS = 4;

    public static final class Out {
        public final String text;
        public final int hits;
        public final Set<String> kinds;

        Out(String text, int hits, Set<String> kinds) {
            this.text = text;
            this.hits = hits;
            this.kinds = Collections.unmodifiableSet(kinds);
        }
    }

    // ---------------------------------------------------------------- 清洗

    private static boolean invisible(int cp) {
        return cp == 0x00AD || cp == 0x034F || cp == 0x061C || cp == 0x115F || cp == 0x1160 || cp == 0x17B4 || cp == 0x17B5
                || (cp >= 0x180B && cp <= 0x180E) || (cp >= 0x200B && cp <= 0x200F) || (cp >= 0x202A && cp <= 0x202E)
                || (cp >= 0x2060 && cp <= 0x206F) || cp == 0x3164 || (cp >= 0xFE00 && cp <= 0xFE0F) || cp == 0xFEFF
                || cp == 0xFFA0 || (cp >= 0xFFF9 && cp <= 0xFFFC) || cp == 0xFFFE || cp == 0xFFFF
                || (cp >= 0xE0000 && cp <= 0xE007F) || (cp >= 0xE0100 && cp <= 0xE01EF)
                || cp == 0x2800 || (cp >= 0x1D173 && cp <= 0x1D17A);          // 盲文空白（看起来是空的）、乐谱格式控制符
    }

    private static boolean fancySpace(int cp) {
        return cp == 0x00A0 || (cp >= 0x2000 && cp <= 0x200A) || cp == 0x202F || cp == 0x205F || cp == 0x3000 || cp == 0x1680;
    }

    public static String clean(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        int n = s.length();
        for (int i = 0; i < n; ) {
            int cp = s.codePointAt(i);
            int len = Character.charCount(cp);
            if (cp == 0x1B || cp == 0x9B) {                       // ANSI：ESC [ … 终止字节；ESC ] … BEL/ST；其余 ESC x
                int j = i + len;
                if (cp == 0x9B || (j < n && s.charAt(j) == '[')) {
                    if (cp == 0x1B) j++;
                    while (j < n && s.charAt(j) >= 0x20 && s.charAt(j) <= 0x3F) j++;
                    if (j < n && s.charAt(j) >= 0x40 && s.charAt(j) <= 0x7E) j++;
                } else if (j < n && s.charAt(j) == ']') {
                    j++;
                    while (j < n && s.charAt(j) != 0x07 && !(s.charAt(j) == 0x1B && j + 1 < n && s.charAt(j + 1) == '\\')) j++;
                    if (j < n) j += s.charAt(j) == 0x07 ? 1 : 2;
                } else if (j < n && s.charAt(j) >= 0x40 && s.charAt(j) <= 0x5F) {
                    j++;
                }
                i = j;
                continue;
            }
            i += len;
            if (cp == '\r') {
                if (i < n && s.charAt(i) == '\n') continue;           // CRLF → LF
                sb.append('\n');
            } else if (cp == '\n' || cp == '\t') {
                sb.append((char) cp);
            } else if (cp == 0x2028 || cp == 0x2029 || cp == 0x85) {
                sb.append('\n');
            } else if (cp < 0x20 || cp == 0x7F || (cp >= 0x80 && cp <= 0x9F)) {
                // 控制字符：丢
            } else if (fancySpace(cp)) {
                sb.append(' ');
            } else if (invisible(cp) || (cp >= 0xD800 && cp <= 0xDFFF)) {
                // 隐形字符、孤立代理项：丢
            } else {
                sb.appendCodePoint(cp);
            }
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- 影子文本

    /** 与原文有位置对应的文本：每个影子字符对应原文的 [start, end)。 */
    private static final class Shadow {
        final char[] c;
        final int[] start, end;

        Shadow(char[] c, int[] start, int[] end) {
            this.c = c;
            this.start = start;
            this.end = end;
        }

        int length() {
            return c.length;
        }
    }

    private static Shadow base(String s) {
        int n = s.length();
        char[] c = new char[n];
        int[] st = new int[n], en = new int[n];
        for (int i = 0; i < n; i++) {
            char x = s.charAt(i);
            if (x >= 0xFF01 && x <= 0xFF5E) x = (char) (x - 0xFEE0);          // 全角 ASCII
            else if (x == 0x3000) x = ' ';
            else if (x == 0x2024 || x == 0xFE52) x = '.';
            else if (x > 0x7F) {
                int d = Character.isDigit(x) ? Character.digit(x, 10) : -1;   // 阿拉伯-印度数字等
                if (d >= 0) x = (char) ('0' + d);
            }
            c[i] = x;
            st[i] = i;
            en[i] = i + 1;
        }
        return new Shadow(c, st, en);
    }

    private static int hexv(char x) {
        return Character.digit(x, 16);
    }

    /** %HH → 单个字符（只解码出可打印 ASCII 的）。 */
    private static Shadow percentDecode(Shadow in) {
        int n = in.length();
        char[] c = new char[n];
        int[] st = new int[n], en = new int[n];
        int k = 0;
        for (int i = 0; i < n; i++) {
            if (in.c[i] == '%' && i + 2 < n && hexv(in.c[i + 1]) >= 0 && hexv(in.c[i + 2]) >= 0) {
                int v = hexv(in.c[i + 1]) * 16 + hexv(in.c[i + 2]);
                if (v >= 0x20 && v <= 0x7E) {
                    c[k] = (char) v;
                    st[k] = in.start[i];
                    en[k] = in.end[i + 2];
                    k++;
                    i += 2;
                    continue;
                }
            }
            c[k] = in.c[i];
            st[k] = in.start[i];
            en[k] = in.end[i];
            k++;
        }
        return new Shadow(Arrays.copyOf(c, k), Arrays.copyOf(st, k), Arrays.copyOf(en, k));
    }

    /**
     * 去掉「折行」：换行及其后的缩进（日志折行会把一个串拆成两行）。
     * 只在换行前后都是非空白字符时才去掉；空行（段落）和行尾有空格的换行都保留，免得把下一行的开头吞进去。
     */
    private static Shadow glue(Shadow in) {
        int n = in.length();
        char[] c = new char[n];
        int[] st = new int[n], en = new int[n];
        int k = 0;
        for (int i = 0; i < n; i++) {
            if (in.c[i] == '\n') {
                int j = i + 1;
                while (j < n && (in.c[j] == ' ' || in.c[j] == '\t')) j++;
                boolean prevOk = k > 0 && c[k - 1] != ' ' && c[k - 1] != '\t' && c[k - 1] != '\n';
                boolean nextOk = j < n && in.c[j] != '\n';
                if (prevOk && nextOk) {
                    i = j - 1;
                    continue;
                }
            }
            c[k] = in.c[i];
            st[k] = in.start[i];
            en[k] = in.end[i];
            k++;
        }
        return new Shadow(Arrays.copyOf(c, k), Arrays.copyOf(st, k), Arrays.copyOf(en, k));
    }

    // ---------------------------------------------------------------- 识别器

    private static final class Det {
        final String kind;
        final Pattern p;
        final int group;

        Det(String kind, String re, int group) {
            this.kind = kind;
            this.p = Pattern.compile(re, Pattern.CASE_INSENSITIVE);
            this.group = group;
        }
    }

    private static final String OCT = "(?:25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9]?[0-9])";
    private static final String H4 = "[0-9a-f]{1,4}";
    private static final String VAL = "[^\\s\\[\\]<>,;\"'`]";   // 字段值：不含空白、括号、引号，也不含 < （占位符以 < 开头，不会被再次识别）

    /** 可选的左方括号（getprop 格式 [key]: [value]）；不吃 scrub 自己的 [REDACTED:…] 占位符，否则终检会反复命中自己。 */
    private static final String OPEN = "(?:\\[(?!REDACTED))?";

    private static final Det IPV4 = new Det("ip", "(?:" + OCT + "\\.){3}" + OCT, 0);
    private static final Det IPV6 = new Det("ip6",
            "(?:" + H4 + "(?::" + H4 + "){7}|(?:" + H4 + "(?::" + H4 + "){0,6})?::(?:" + H4 + "(?::" + H4 + "){0,6})?)", 0);
    private static final Det MAC = new Det("mac", "(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}", 0);
    private static final List<Det> DETS = Collections.unmodifiableList(Arrays.asList(
            new Det("token", "github_pat_[a-z0-9_]{6,}", 0),
            new Det("token", "gh[pousr]_[a-z0-9]{10,}", 0),
            new Det("token", "Bearer\\s{1,8}[a-z0-9._~+/=-]{8,}", 0),
            new Det("token", "Authorization\\s{0,8}[:=]\\s{0,8}+(?!<|\\[REDACTED)([^\\r\\n]{1,300})", 1),
            new Det("url", "[a-z][a-z0-9+.-]{1,15}://[^\\s<>\"'`]+", 0),
            new Det("email", "[a-z0-9._%+-]{1,64}@[a-z0-9.-]{1,255}\\.[a-z]{2,24}", 0),
            new Det("token", "AIza[0-9a-z_-]{20,}", 0),
            new Det("path", "/(?:data/(?:user(?:_de)?/[0-9]+|data|media/[0-9]+|app|local|misc|vendor|system)|storage/(?:emulated/[0-9]+|self/primary|[0-9a-f]{4}-[0-9a-f]{4})|sdcard|mnt/(?:[a-z_]+/)?(?:[0-9a-f]{4}-[0-9a-f]{4}|[0-9]+)|data_mirror/[a-z_]+/[^/\\s]+/[0-9]+|proc/[0-9]+)/[^\\s\"'<>`]+", 0),
            new Det("serial", "(?:androidboot\\.serialno|ro\\.boot\\.serialno|ro\\.serialno|serial(?:[_ ]?(?:no|number))?)\\]?\\s{0,8}[=:]\\s{0,8}" + OPEN + "(" + VAL + "{1,64})", 1),
            new Det("host", "(?:hostname|dhcp-?host(?:name)?|device[_ ]?name|account(?:[_ ]?name)?|user[_ ]?name)\\]?\\s{0,8}[=:]\\s{0,8}" + OPEN + "(" + VAL + "{1,64})", 1),
            new Det("host", "hostname\\s{1,8}(" + VAL + "{2,64})", 1),
            new Det("androidid", "android[_ ]?id\\s{0,8}[=:]\\s{0,8}" + OPEN + "([0-9a-f]{8,})", 1),
            new Det("androidid", "android-[0-9a-f]{16}", 0),
            new Det("imei", "imei(?:sv)?\\s{0,8}[=:]\\s{0,8}" + OPEN + "([0-9]{14,17})", 1),
            new Det("ssid", "ssid\\s{0,8}[=:]\\s{0,8}(\"[^\"\\r\\n]*\"|'[^'\\r\\n]*'|" + VAL + "{1,64}(?:[ \\t]+[^\\s\\[\\]<>,;\"'`=:/]{1,32}(?=[ \\t\\r\\n]|$)){0,4})", 1),       // 无引号的 SSID 可以含空格：再吃最多 4 个不带 = : / 的词
            new Det("ssid", "ssid\\s{1,8}(\"[^\"\\r\\n]*\"|'[^'\\r\\n]*')", 1),                                          // wpa ssid 'My Net'（没有 = 或 :）
            new Det("ssid", "connected\\s{1,8}to\\s{1,8}(\"[^\"\\r\\n]*\")", 1),                                                      // cmd wifi status：Wifi is connected to "My Net"
            new Det("secret", "(?:password|passwd|secret|api[_-]?key|access[_-]?token)\\s{0,8}[=:]\\s{0,8}(" + VAL + "{4,128})", 1),
            new Det("secret", "(?:[a-z_]{0,16}token|credential|auth)s?\\s{0,8}[=:]\\s{0,8}(" + VAL + "{8,128})", 1),
            new Det("secret", "key\\s{0,8}[=:]\\s{0,8}(" + VAL + "{16,128})", 1)));

    // ---------------------------------------------------------------- 已登记的密钥

    private final Set<String> secretsLower = new LinkedHashSet<String>();
    private final Set<String> grams = new HashSet<String>();

    /** 登记一个不能出现在任何出站文字里的串（≥12 字符才有意义）；它的任何 ≥12 字符子串都会被抹掉（大小写不敏感）。 */
    public synchronized Redactor addSecret(String s) {
        if (s == null || s.length() < MIN_SECRET) return this;
        String low = lower(s);
        if (!secretsLower.add(low)) return this;
        for (int i = 0; i + MIN_SECRET <= low.length(); i++) grams.add(low.substring(i, i + MIN_SECRET));
        return this;
    }

    /** 登记 HMAC 密钥 K 的三种常见写法：base64url、标准 base64、十六进制。 */
    public synchronized Redactor addKey(byte[] key) {
        addSecret(Base64.getUrlEncoder().withoutPadding().encodeToString(key));
        addSecret(Base64.getEncoder().withoutPadding().encodeToString(key));
        addSecret(Hmac.hex(key));
        return this;
    }

    private static String lower(String s) {
        char[] c = new char[s.length()];
        for (int i = 0; i < c.length; i++) c[i] = Character.toLowerCase(s.charAt(i));
        return new String(c);
    }

    // ---------------------------------------------------------------- 主流程

    public Out redact(String in) {
        return run(in, false);
    }

    /** 终检：同样的识别，占位符换成 [REDACTED:kind]。hits>0 说明前面的脱敏漏了。 */
    public Out scrub(String in) {
        return run(in, true);
    }

    private Out run(String in, boolean scrub) {
        String text = clean(in);
        int hits = 0;
        Set<String> kinds = new LinkedHashSet<String>();
        for (int round = 0; round < MAX_ROUNDS; round++) {
            List<Object[]> spans = new ArrayList<Object[]>();   // {Integer start, Integer end, String kind}
            Shadow s1 = percentDecode(percentDecode(base(text)));
            detect(s1, spans);
            List<Object[]> glued = new ArrayList<Object[]>();
            detect(glue(s1), glued);
            for (Object[] g : glued) {
                // 格式固定的串（邮箱/IP/MAC）：如果不折行时已经完整匹配，就不再向下一行延伸，免得吃掉下一行的开头
                if (FIXED.contains((String) g[2]) && overlapsSame(spans, g)) continue;
                spans.add(g);
            }
            if (spans.isEmpty()) break;
            Collections.sort(spans, new Comparator<Object[]>() {
                @Override
                public int compare(Object[] a, Object[] b) {
                    int c = ((Integer) a[0]).compareTo((Integer) b[0]);
                    return c != 0 ? c : ((Integer) b[1]).compareTo((Integer) a[1]);
                }
            });
            StringBuilder sb = new StringBuilder(text.length());
            int pos = 0, i = 0;
            while (i < spans.size()) {
                int st = (Integer) spans.get(i)[0], en = (Integer) spans.get(i)[1];
                String kind = (String) spans.get(i)[2];
                i++;
                while (i < spans.size() && (Integer) spans.get(i)[0] <= en) {      // 重叠或相邻的合并
                    en = Math.max(en, (Integer) spans.get(i)[1]);
                    i++;
                }
                if (st < pos) st = pos;
                sb.append(text, pos, st);
                sb.append(scrub ? "[REDACTED:" + kind + "]" : "<" + kind.toUpperCase(Locale.ROOT) + ">");
                pos = en;
                hits++;
                kinds.add(kind);
            }
            sb.append(text, pos, text.length());
            text = sb.toString();
        }
        return new Out(text, hits, kinds);
    }

    private static final Set<String> FIXED = new HashSet<String>(Arrays.asList("email", "ip", "ip6", "mac"));

    private static boolean overlapsSame(List<Object[]> spans, Object[] g) {
        for (Object[] x : spans) {
            if (x[2].equals(g[2]) && (Integer) x[0] < (Integer) g[1] && (Integer) g[0] < (Integer) x[1]) return true;
        }
        return false;
    }

    private static void add(List<Object[]> spans, Shadow sh, int s, int e, String kind) {
        spans.add(new Object[] {Integer.valueOf(sh.start[s]), Integer.valueOf(sh.end[e - 1]), kind});
    }

    private void detect(Shadow sh, List<Object[]> spans) {
        int n = sh.length();
        if (n == 0) return;
        String txt = new String(sh.c);
        for (Det d : DETS) {
            Matcher m = d.p.matcher(txt);
            while (m.find()) {
                if (m.end(d.group) > m.start(d.group)) add(spans, sh, m.start(d.group), m.end(d.group), d.kind);
            }
        }
        Matcher m = IPV4.p.matcher(txt);
        while (m.find()) {
            String g = m.group().toLowerCase(Locale.ROOT);
            if (g.startsWith("10.0.2.")) continue;                      // 虚拟机网段（用户网络）保留
            add(spans, sh, m.start(), m.end(), "ip");
        }
        m = IPV6.p.matcher(txt);
        while (m.find()) {
            String g = m.group();
            boolean digit = false;
            for (int i = 0; i < g.length(); i++) if (g.charAt(i) >= '0' && g.charAt(i) <= '9') digit = true;
            if (g.length() < 3 || !digit) continue;                      // 排除 "Foo::bar" 之类
            add(spans, sh, m.start(), m.end(), "ip6");
        }
        m = MAC.p.matcher(txt);
        while (m.find()) {
            if (m.group().toLowerCase(Locale.ROOT).replace('-', ':').equals(GUEST_MAC)) continue;
            add(spans, sh, m.start(), m.end(), "mac");
        }
        detectSecrets(sh, txt, spans);
    }

    private synchronized void detectSecrets(Shadow sh, String txt, List<Object[]> spans) {
        if (grams.isEmpty()) return;
        String low = lower(txt);
        int n = low.length();
        for (int i = 0; i + MIN_SECRET <= n; ) {
            if (!grams.contains(low.substring(i, i + MIN_SECRET))) {
                i++;
                continue;
            }
            int best = MIN_SECRET;
            for (String s : secretsLower) {
                int at = s.indexOf(low.substring(i, i + MIN_SECRET));
                while (at >= 0) {                                      // 向后尽量延长
                    int l = MIN_SECRET;
                    while (i + l < n && at + l < s.length() && low.charAt(i + l) == s.charAt(at + l)) l++;
                    if (l > best) best = l;
                    at = s.indexOf(low.substring(i, i + MIN_SECRET), at + 1);
                }
            }
            add(spans, sh, i, i + best, "key");
            i += best;
        }
    }
}
