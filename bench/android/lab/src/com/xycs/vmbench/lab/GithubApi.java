package com.xycs.vmbench.lab;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * 实验室通道的全部 HTTP 出口（整个 lab 里只有这个类碰 HttpURLConnection，check-lab-surface.sh 卡死）。
 *
 * 约束：
 * - 主机写死为 GitHub 官方 API 主机（{@link #PROD_BASE}），公开构造函数没有 URL 参数；
 *   基址只能通过「包内可见」的测试构造函数注入，而且只接受回环地址的明文 http（给 FakeGithubServer 用），
 *   指到任何别的主机直接抛异常；
 * - 只有 GET 和 PUT 两种方法（{@link Method} 里没有第三个枚举值），代码里没有删除接口的调用；
 * - 不跟随重定向：任何 3xx 都当错误，且绝不带着令牌再发一次；
 * - 路径白名单：只能是 /user/repos 或 /repos/{o}/{r}[/git/ref/heads/{b} | /contents/{path}]，不拼用户可控的任何东西进主机或查询串；
 * - 令牌只存在于私有字段和那一个请求头里；异常、toString、日志都不含令牌、响应正文，
 *   错误信息只有「种类 + 状态码」。
 * 响应正文最多 1 MB（超过当错误）；声明了 Content-Length 但实际读到的字节数不符（被截断）当网络错误。
 */
public final class GithubApi {
    public static final String PROD_BASE = "https://api.github.com";
    public static final int MAX_BODY = 1 << 20;
    public static final int DEFAULT_CONNECT_MS = 10000;
    public static final int DEFAULT_READ_MS = 20000;
    private static final int MAX_ERROR_BODY = 16384;

    /** 只有读和写；这里没有第三种方法。 */
    public enum Method { GET, PUT }

    public enum Kind {
        /** 401：令牌无效 / 被撤销 / 过期。会话应立即结束。 */
        UNAUTHORIZED,
        /** 403 且不是限额：权限不够。 */
        FORBIDDEN,
        /** 403/429 且是限额（retry-after / x-ratelimit-reset / 正文说 rate limit）。 */
        RATE_LIMITED,
        NOT_FOUND,
        /** 409：分支并发写 / sha 不匹配。 */
        CONFLICT,
        /** 422：校验失败（含「创建时文件已存在」，也可能是 409，两者都要处理）。 */
        UNPROCESSABLE,
        SERVER,
        /** 其他 4xx。 */
        CLIENT,
        /** 任何 3xx（不跟随）。 */
        REDIRECT,
        /** 连接 / 读取 / 超时 / 截断。 */
        NETWORK,
        /** 响应太大或格式不对。 */
        PROTOCOL
    }

    public static final class ApiException extends IOException {
        private static final long serialVersionUID = 1L;
        public final Kind kind;
        public final int status;
        /** 限额时建议等多久（秒）；其他情况 0。 */
        public final long retryAfterSec;

        ApiException(Kind kind, int status, long retryAfterSec, String extra) {
            super(kind + (status > 0 ? " " + status : "") + (extra == null || extra.isEmpty() ? "" : " " + extra));
            this.kind = kind;
            this.status = status;
            this.retryAfterSec = retryAfterSec;
        }
    }

    public static final class Resp {
        public final int status;
        public final byte[] body;
        public final String etag;

        Resp(int status, byte[] body, String etag) {
            this.status = status;
            this.body = body;
            this.etag = etag;
        }
    }

    /** 只收细粒度令牌（github_pat_ 前缀）：经典令牌（ghp_ 等）权限太宽，不让用。字母数字下划线以外的字符一律拒绝（防请求头注入）。 */
    private static final Pattern TOKEN_RE = Pattern.compile("github_pat_[A-Za-z0-9_]{9,240}");
    /** PUT 只许写这三类路径（结果 / 领取标记 / 状态），在 API 层再收一道，不依赖上层通道的检查。 */
    private static final Pattern PUT_PATH_RE = Pattern.compile("/repos/[A-Za-z0-9._-]{1,100}/[A-Za-z0-9._-]{1,100}/contents/v1/(results/[0-9]{8}T[0-9]{6}Z-[0-9a-f]{6}(\\.r[12])?\\.(json|digest\\.txt)|claims/[0-9]{8}T[0-9]{6}Z-[0-9a-f]{6}\\.json|status\\.json)");
    private static final Pattern PATH_RE = Pattern.compile("/(user/repos|repos/[A-Za-z0-9._-]{1,100}/[A-Za-z0-9._-]{1,100}(/git/ref/heads/[A-Za-z0-9._-]{1,100}|/contents/[A-Za-z0-9._/-]{1,300})?)");
    private static final Pattern REF_RE = Pattern.compile("[A-Za-z0-9._-]{1,100}");

    private final String base;
    private final String token;
    private final boolean loopbackTest;
    private final int connectMs, readMs;
    private final AtomicLong requests = new AtomicLong();

    /** 正式用法：主机固定。令牌必须是 github_pat_ 开头的细粒度令牌，且只含字母数字下划线（防请求头注入）。 */
    public GithubApi(String token) {
        this(PROD_BASE, token, DEFAULT_CONNECT_MS, DEFAULT_READ_MS, false);
    }

    /** 测试构造函数（包内可见）：基址必须是回环地址的 http。 */
    GithubApi(String baseUrl, String token, int connectMs, int readMs) {
        this(baseUrl, token, connectMs, readMs, true);
    }

    private GithubApi(String baseUrl, String token, int connectMs, int readMs, boolean test) {
        if (token == null || !TOKEN_RE.matcher(token).matches()) throw new IllegalArgumentException("令牌格式不对");
        if (test) {
            try {
                URL u = java.net.URI.create(baseUrl).toURL();
                String h = u.getHost();
                boolean lo = "127.0.0.1".equals(h) || "localhost".equals(h);
                if (!"http".equals(u.getProtocol()) || !lo || u.getUserInfo() != null || !(u.getPath().isEmpty())) {
                    throw new IllegalArgumentException("测试基址只能是回环地址");
                }
            } catch (java.io.IOException | IllegalArgumentException e) {
                throw new IllegalArgumentException("基址不合法");
            }
        }
        this.base = baseUrl;
        this.token = token;
        this.loopbackTest = test;
        this.connectMs = connectMs;
        this.readMs = readMs;
    }

    /** 到目前为止发出的请求数（预算统计用）。 */
    public long requestCount() {
        return requests.get();
    }

    @Override
    public String toString() {
        return "GithubApi";
    }

    public static boolean validRef(String s) {
        return s != null && REF_RE.matcher(s).matches() && !s.startsWith(".") && !s.contains("..");
    }

    /** 读。etag 非 null 时带 If-None-Match；304 返回 status=304 的 Resp（空正文）。 */
    public Resp get(String path, String ref, String etag) throws ApiException {
        return call(Method.GET, path, ref, null, etag);
    }

    /** 写（只有内容接口的 PUT）。body 是已经拼好的 JSON 字节。 */
    public Resp put(String path, byte[] body) throws ApiException {
        return call(Method.PUT, path, null, body, null);
    }

    private Resp call(Method method, String path, String ref, byte[] body, String etag) throws ApiException {
        if (path == null || !PATH_RE.matcher(path).matches() || path.contains("..") || path.contains("//")) {
            throw new IllegalArgumentException("路径不在白名单内");
        }
        if (method == Method.PUT && !PUT_PATH_RE.matcher(path).matches()) throw new IllegalArgumentException("写路径不在白名单内");
        if (ref != null && !validRef(ref)) throw new IllegalArgumentException("ref 不合法");
        if (etag != null && !etag.matches("[A-Za-z0-9\"/_.+=-]{1,128}")) etag = null;
        String url = base + path + (ref == null ? "" : "?ref=" + ref);
        requests.incrementAndGet();
        HttpURLConnection c = null;
        try {
            URL u = java.net.URI.create(url).toURL();
            c = (HttpURLConnection) (loopbackTest ? u.openConnection(Proxy.NO_PROXY) : u.openConnection());
            c.setInstanceFollowRedirects(false);
            c.setUseCaches(false);
            c.setConnectTimeout(connectMs);
            c.setReadTimeout(readMs);
            c.setRequestMethod(method.name());
            c.setRequestProperty("Authorization", "Bearer " + token);
            c.setRequestProperty("Accept", "application/vnd.github+json");
            c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
            c.setRequestProperty("User-Agent", "vmbench-lab");
            if (etag != null) c.setRequestProperty("If-None-Match", etag);
            if (body != null) {
                c.setDoOutput(true);
                c.setFixedLengthStreamingMode(body.length);
                c.setRequestProperty("Content-Type", "application/json");
                c.getOutputStream().write(body);
            }
            int code = c.getResponseCode();
            String retry = c.getHeaderField("Retry-After");
            String remaining = c.getHeaderField("X-RateLimit-Remaining");
            String reset = c.getHeaderField("X-RateLimit-Reset");
            String declared = c.getHeaderField("Content-Length");
            String newEtag = c.getHeaderField("ETag");
            if (code >= 300 && code < 400 && code != 304) throw new ApiException(Kind.REDIRECT, code, 0, null);
            if (code == 304) return new Resp(304, new byte[0], etag);
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            byte[] data = in == null ? new byte[0] : readBody(in, code >= 400 ? MAX_ERROR_BODY : MAX_BODY, declared, code >= 400);
            if (code >= 200 && code < 300) return new Resp(code, data, newEtag);
            throw classify(code, retry, remaining, reset, data);
        } catch (ApiException e) {
            throw e;
        } catch (IOException e) {
            // 只留异常类名，不留 getMessage()（里面可能带 URL 之类）
            throw new ApiException(Kind.NETWORK, 0, 0, e.getClass().getSimpleName());
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static byte[] readBody(InputStream in, int max, String declared, boolean lenient) throws IOException {
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                bo.write(buf, 0, n);
                if (bo.size() > max) {
                    if (lenient) break;
                    throw new ApiException(Kind.PROTOCOL, 0, 0, "too_large");
                }
            }
            byte[] out = bo.toByteArray();
            if (declared != null && !lenient) {
                long want;
                try {
                    want = Long.parseLong(declared.trim());
                } catch (NumberFormatException e) {
                    want = -1;
                }
                if (want >= 0 && want != out.length) throw new ApiException(Kind.NETWORK, 0, 0, "truncated");
            }
            return out;
        } finally {
            in.close();
        }
    }

    private static ApiException classify(int code, String retry, String remaining, String reset, byte[] errBody) {
        if (code == 401) return new ApiException(Kind.UNAUTHORIZED, code, 0, null);
        if (code == 403 || code == 429) {
            long wait = -1;
            if (retry != null) {
                try {
                    wait = Math.max(1, Long.parseLong(retry.trim()));
                } catch (NumberFormatException e) {
                    wait = 60;
                }
            } else if ("0".equals(remaining == null ? null : remaining.trim()) && reset != null) {
                try {
                    wait = Math.max(1, Long.parseLong(reset.trim()) - System.currentTimeMillis() / 1000L);
                } catch (NumberFormatException e) {
                    wait = 60;
                }
            }
            String low = new String(errBody, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
            if (wait < 0 && (code == 429 || low.contains("rate limit"))) wait = 60;          // 两个头都没有：至少等 1 分钟
            if (wait >= 0) return new ApiException(Kind.RATE_LIMITED, code, Math.min(wait, 3600L), null);
            return new ApiException(Kind.FORBIDDEN, code, 0, null);
        }
        if (code == 404) return new ApiException(Kind.NOT_FOUND, code, 0, null);
        if (code == 409) return new ApiException(Kind.CONFLICT, code, 0, null);
        if (code == 422) return new ApiException(Kind.UNPROCESSABLE, code, 0, null);
        if (code >= 500) return new ApiException(Kind.SERVER, code, 0, null);
        return new ApiException(Kind.CLIENT, code, 0, null);
    }
}
