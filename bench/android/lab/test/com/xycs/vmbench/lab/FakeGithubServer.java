package com.xycs.vmbench.lab;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 内存里的假 GitHub（JDK 自带的 HttpServer，只听回环地址）：
 * 实现 GET 仓库 / GET 用户仓库 / GET git ref / GET 与 PUT contents（文件与目录）、ETag 与 304、
 * 令牌校验（可撤销），以及故障注入：5xx、断连、截断、慢响应、403/429 限额（retry-after / reset / 都没有）、
 * 302 重定向（目标是另一台「窃听」服务，用来断言令牌没被带过去）、PUT 并发 409、
 * 创建时已存在返回 422 或 409 两种模式。
 * 请求日志只记「方法 + 路径 + 查询」，不记请求头和正文，所以日志里不可能出现令牌。
 *
 * 默认把仓库放在内存里；传入 {@link GitRepoStore} 时改以真实的裸 git 仓库为后端：
 * PUT 落成真提交（git commit-tree + update-ref），GET 读真 git 对象，putDirect 不可用（助手改用真 git push）。
 * 两种后端对外（HTTP 层）行为一致，既有测试只走内存后端。
 */
final class FakeGithubServer {
    static final class Blob {
        final byte[] data;
        final String sha;

        Blob(byte[] data) {
            this.data = data;
            this.sha = gitBlobSha(data);
        }
    }

    static final class Branch {
        final TreeMap<String, Blob> files = new TreeMap<String, Blob>();
        /** 每个提交 sha 对应当时的文件快照（按提交 sha 读内容用）。 */
        final Map<String, TreeMap<String, Blob>> snaps = new java.util.HashMap<String, TreeMap<String, Blob>>();
        /** 上一个提交时的快照（模拟内容接口按分支名读比 git/ref 旧）。 */
        TreeMap<String, Blob> prev = new TreeMap<String, Blob>();
        int commits;
        String head = sha1("init");

        Branch() {
            snaps.put(head, new TreeMap<String, Blob>());
        }

        /** 提交落定后调用：记下新快照，并把「旧快照」更新为提交前的内容。 */
        void committed(TreeMap<String, Blob> before) {
            prev = before;
            snaps.put(head, new TreeMap<String, Blob>(files));
        }
    }

    /** 一条故障：匹配「方法 路径?查询」的正则，生效 remaining 次。 */
    static final class Fault {
        final String method;
        final Pattern pat;
        final String type;
        final int code;
        final long arg;
        final AtomicInteger remaining;

        Fault(String method, String regex, String type, int code, long arg, int times) {
            this.method = method;
            this.pat = Pattern.compile(regex);
            this.type = type;
            this.code = code;
            this.arg = arg;
            this.remaining = new AtomicInteger(times);
        }
    }

    final String owner, repo;
    final HttpServer server;
    final int port;
    volatile boolean isPrivate = true;
    volatile boolean etags = true;
    /** 为 true 时，内容接口按「分支名」读到的是上一个提交的内容（按提交 sha 读才是最新）：模拟 GitHub 内容接口的复制延迟。 */
    volatile boolean staleBranchReads;
    /** 创建时文件已存在且没给 sha：422 或 409（GitHub 文档没写清是哪个，两种都要能扛）。 */
    volatile int dupCreateStatus = 422;
    volatile int userReposCount = 1;
    /** 非 null 时 GET 仓库返回这个 full_name（测「名字对不上」）。 */
    volatile String fullNameOverride;
    final Set<String> tokens = ConcurrentHashMap.newKeySet();
    final List<String> log = new CopyOnWriteArrayList<String>();
    final List<String> badMethods = new CopyOnWriteArrayList<String>();
    final AtomicInteger notModifiedCount = new AtomicInteger();
    final AtomicInteger noAuthCount = new AtomicInteger();
    final AtomicInteger unauthorizedCount = new AtomicInteger();
    private final Map<String, Branch> branches = new LinkedHashMap<String, Branch>();
    private final List<Fault> faults = new CopyOnWriteArrayList<Fault>();
    private final Object lock = new Object();
    private HttpServer sink;
    final List<String> sinkHits = new CopyOnWriteArrayList<String>();
    final List<Long> putTimesMs = new CopyOnWriteArrayList<Long>();
    private int commitSeq;
    private final Map<String, Integer> directCommits = new java.util.HashMap<String, Integer>();
    /** 非 null 表示以真 git 裸仓库为后端（内存里的 branches 不用）。 */
    final GitRepoStore git;

    FakeGithubServer(String owner, String repo) throws IOException {
        this(owner, repo, null);
    }

    FakeGithubServer(String owner, String repo, GitRepoStore git) throws IOException {
        this.owner = owner;
        this.repo = repo;
        this.git = git;
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.createContext("/", new HttpHandler() {
            @Override
            public void handle(HttpExchange ex) throws IOException {
                try {
                    FakeGithubServer.this.handle(ex);
                } catch (RuntimeException e) {
                    send(ex, 500, "{\"message\":\"fake server bug\"}", null);
                }
            }
        });
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool(new java.util.concurrent.ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "fake-gh");
                t.setDaemon(true);
                return t;
            }
        }));
        server.start();
        port = server.getAddress().getPort();
    }

    String baseUrl() {
        return "http://127.0.0.1:" + port;
    }

    void stop() {
        server.stop(0);
        if (sink != null) sink.stop(0);
    }

    // ------------------------------------------------------------------ 内容准备

    void addToken(String t) {
        tokens.add(t);
    }

    void revokeToken(String t) {
        tokens.remove(t);
    }

    void createBranch(String name) {
        if (git != null) {
            synchronized (lock) {
                git.createBranch(name);
            }
            return;
        }
        synchronized (lock) {
            if (!branches.containsKey(name)) branches.put(name, new Branch());
        }
    }

    boolean hasFile(String branch, String path) {
        return file(branch, path) != null;
    }

    byte[] file(String branch, String path) {
        if (git != null) {
            synchronized (lock) {
                return git.file(branch, path);
            }
        }
        synchronized (lock) {
            Branch b = branches.get(branch);
            Blob x = b == null ? null : b.files.get(path);
            return x == null ? null : x.data.clone();
        }
    }

    List<String> list(String branch, String dirPrefix) {
        List<String> l = new ArrayList<String>();
        if (git != null) {
            synchronized (lock) {
                return git.listFiles(branch, dirPrefix);
            }
        }
        synchronized (lock) {
            Branch b = branches.get(branch);
            if (b != null) for (String p : b.files.keySet()) if (p.startsWith(dirPrefix)) l.add(p);
        }
        return l;
    }

    /** 直接塞文件（模拟助手 git push，不经 HTTP，不进请求日志）。 */
    void putDirect(String branch, String path, byte[] data) {
        if (git != null) throw new UnsupportedOperationException("git 后端下助手用真 git push，不用 putDirect");
        synchronized (lock) {
            Branch b = branches.get(branch);
            if (b == null) b = branches.computeIfAbsent(branch, k -> new Branch());
            TreeMap<String, Blob> before = new TreeMap<String, Blob>(b.files);
            b.files.put(path, new Blob(data));
            b.head = sha1("c" + (++commitSeq));
            b.commits++;
            b.committed(before);
            Integer n = directCommits.get(branch);
            directCommits.put(branch, Integer.valueOf(n == null ? 1 : n + 1));
        }
    }

    /** putDirect（模拟助手 git push）造成的提交数；其余提交都来自经 HTTP 的 PUT。 */
    int directCommits(String branch) {
        if (git != null) {
            synchronized (lock) {
                return git.commitsBy(branch, GitRepoStore.AUTHOR, false);
            }
        }
        synchronized (lock) {
            Integer n = directCommits.get(branch);
            return n == null ? 0 : n;
        }
    }

    int commits(String branch) {
        if (git != null) {
            synchronized (lock) {
                return git.commits(branch);
            }
        }
        synchronized (lock) {
            Branch b = branches.get(branch);
            return b == null ? 0 : b.commits;
        }
    }

    // ------------------------------------------------------------------ 故障注入

    /** method 为 null 表示任意方法；regex 匹配 "路径?查询"。type：status / disconnect / truncate / slow / ratelimit / redirect / conflict。 */
    Fault fault(String method, String regex, String type, int code, long arg, int times) {
        Fault f = new Fault(method, regex, type, code, arg, times);
        faults.add(f);
        return f;
    }

    void clearFaults() {
        faults.clear();
    }

    /** 窃听服务：302 的目标。收到任何请求都记进 sinkHits（含是否带了 Authorization）。 */
    synchronized String startSink() throws IOException {
        if (sink == null) {
            sink = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
            sink.createContext("/", new HttpHandler() {
                @Override
                public void handle(HttpExchange ex) throws IOException {
                    sinkHits.add(ex.getRequestMethod() + " " + ex.getRequestURI() + " auth=" + (ex.getRequestHeaders().getFirst("Authorization") != null));
                    send(ex, 200, "{}", null);
                }
            });
            sink.start();
        }
        return "http://127.0.0.1:" + sink.getAddress().getPort() + "/steal";
    }

    // ------------------------------------------------------------------ 处理

    private void handle(HttpExchange ex) throws IOException {
        String method = ex.getRequestMethod();
        String path = ex.getRequestURI().getRawPath();
        String query = ex.getRequestURI().getRawQuery();
        String pq = path + (query == null ? "" : "?" + query);
        log.add(method + " " + pq);
        byte[] reqBody = readAll(ex.getRequestBody());
        if (!"GET".equals(method) && !"PUT".equals(method)) {
            badMethods.add(method + " " + pq);
            send(ex, 405, "{\"message\":\"method not allowed\"}", null);
            return;
        }
        String auth = ex.getRequestHeaders().getFirst("Authorization");
        if (auth == null) noAuthCount.incrementAndGet();
        if (auth == null || !auth.startsWith("Bearer ") || !tokens.contains(auth.substring(7))) {
            unauthorizedCount.incrementAndGet();
            send(ex, 401, "{\"message\":\"Bad credentials\"}", null);
            return;
        }
        if ("PUT".equals(method)) putTimesMs.add(Long.valueOf(System.nanoTime() / 1000000L));
        for (Fault f : faults) {
            if (f.remaining.get() <= 0) continue;
            if (f.method != null && !f.method.equals(method)) continue;
            if (!f.pat.matcher(pq).find()) continue;
            if (f.remaining.decrementAndGet() < 0) continue;
            if (applyFault(f, ex)) return;
        }
        route(ex, method, path, query, reqBody);
    }

    /** 返回 true 表示故障已经把这个请求处理完了；false 表示只是延迟，继续走正常路径。 */
    private boolean applyFault(Fault f, HttpExchange ex) throws IOException {
        switch (f.type) {
            case "status":
                send(ex, f.code, "{\"message\":\"injected\"}", null);
                return true;
            case "disconnect":
                ex.close();
                return true;
            case "truncate": {
                byte[] part = "{\"type\":\"file\",\"encoding\":\"base64\",\"con".getBytes(StandardCharsets.US_ASCII);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(200, part.length + 200);
                OutputStream o = ex.getResponseBody();
                o.write(part);
                o.flush();
                try {
                    o.close();
                } catch (IOException e) {
                    // 声明了 200 字节更长，故意不写完
                }
                ex.close();
                return true;
            }
            case "slow":
                try {
                    Thread.sleep(f.arg);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return false;
            case "ratelimit": {
                Map<String, String> h = new LinkedHashMap<String, String>();
                String body = "{\"message\":\"API rate limit exceeded\"}";
                if (f.arg > 0) h.put("Retry-After", String.valueOf(f.arg));
                else if (f.arg < 0) {
                    h.put("X-RateLimit-Remaining", "0");
                    h.put("X-RateLimit-Reset", String.valueOf(System.currentTimeMillis() / 1000L - f.arg));
                }
                send(ex, f.code, body, h);
                return true;
            }
            case "redirect": {
                Map<String, String> h = new LinkedHashMap<String, String>();
                h.put("Location", startSink());
                send(ex, f.code == 0 ? 302 : f.code, "{}", h);
                return true;
            }
            case "conflict":
                send(ex, 409, "{\"message\":\"injected conflict\"}", null);
                return true;
            default:
                throw new IllegalStateException("未知故障 " + f.type);
        }
    }

    private static final Pattern REPO = Pattern.compile("^/repos/([^/]+)/([^/]+)$");
    private static final Pattern REF = Pattern.compile("^/repos/([^/]+)/([^/]+)/git/ref/heads/([^/]+)$");
    private static final Pattern CONTENTS = Pattern.compile("^/repos/([^/]+)/([^/]+)/contents/(.+)$");

    private void route(HttpExchange ex, String method, String path, String query, byte[] body) throws IOException {
        if ("GET".equals(method) && "/user/repos".equals(path)) {
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < userReposCount; i++) {
                if (i > 0) sb.append(',');
                sb.append("{\"full_name\":\"").append(i == 0 ? owner + "/" + repo : "other/r" + i).append("\",\"private\":true}");
            }
            send(ex, 200, sb.append(']').toString(), null);
            return;
        }
        Matcher m = REPO.matcher(path);
        if ("GET".equals(method) && m.matches()) {
            if (!m.group(1).equals(owner) || !m.group(2).equals(repo)) {
                send(ex, 404, "{\"message\":\"Not Found\"}", null);
                return;
            }
            // 故意带上非 ASCII、null、浮点：真实响应里都有，宽松解析器必须扛得住
            send(ex, 200, "{\"id\":1234567,\"name\":\"" + repo + "\",\"full_name\":\"" + (fullNameOverride != null ? fullNameOverride : owner + "/" + repo) + "\",\"private\":" + isPrivate
                    + ",\"description\":null,\"score\":1.5,\"note\":\"\\u4e2d\\u6587 中\"}", null);
            return;
        }
        m = REF.matcher(path);
        if ("GET".equals(method) && m.matches() && ok(m)) {
            String head;
            synchronized (lock) {
                if (git != null) {
                    head = git.head(m.group(3));
                } else {
                    Branch b = branches.get(m.group(3));
                    head = b == null ? null : b.head;
                }
            }
            if (head == null) {
                send(ex, 404, "{\"message\":\"Not Found\"}", null);
                return;
            }
            sendEtagged(ex, "{\"ref\":\"refs/heads/" + m.group(3) + "\",\"object\":{\"sha\":\"" + head + "\",\"type\":\"commit\"}}", "W/\"ref-" + head + "\"");
            return;
        }
        m = CONTENTS.matcher(path);
        if (m.matches() && ok(m)) {
            String p = m.group(3);
            if ("GET".equals(method)) {
                String ref = refParam(query);
                if (ref == null) ref = "main";
                getContents(ex, ref, p);
                return;
            }
            putContents(ex, p, body);
            return;
        }
        send(ex, 404, "{\"message\":\"Not Found\"}", null);
    }

    private boolean ok(Matcher m) {
        return m.group(1).equals(owner) && m.group(2).equals(repo);
    }

    private static String refParam(String q) {
        if (q == null) return null;
        for (String kv : q.split("&")) if (kv.startsWith("ref=")) return kv.substring(4);
        return null;
    }

    private static String fileJson(String p, Blob x) {
        String enc = Base64.getEncoder().encodeToString(x.data);
        StringBuilder wrapped = new StringBuilder();
        for (int i = 0; i < enc.length(); i += 60) wrapped.append(enc, i, Math.min(enc.length(), i + 60)).append("\\n");
        return "{\"type\":\"file\",\"encoding\":\"base64\",\"size\":" + x.data.length + ",\"name\":\"" + p.substring(p.lastIndexOf('/') + 1)
                + "\",\"path\":\"" + p + "\",\"sha\":\"" + x.sha + "\",\"content\":\"" + wrapped + "\"}";
    }

    /** git 后端的 GET contents：文件、目录列表（只列直接子文件）、不存在 404；ETag 规则与内存后端相同。 */
    private void gitGetContents(HttpExchange ex, String ref, String p) throws IOException {
        String json = null;
        String etag = null;
        synchronized (lock) {
            String head = ref.matches("[0-9a-f]{40}") ? ref : git.head(ref);
            if (head != null) {
                String clean = p.endsWith("/") ? p.substring(0, p.length() - 1) : p;
                GitRepoStore.Entry e = git.entry(head, clean);
                if (e != null && "blob".equals(e.type) && !p.endsWith("/")) {
                    Blob x = new Blob(git.blob(e.sha));
                    json = fileJson(p, x);
                    etag = "W/\"f-" + x.sha + "\"";
                } else if (e != null && "tree".equals(e.type)) {
                    StringBuilder sb = new StringBuilder("[");
                    StringBuilder tag = new StringBuilder();
                    boolean any = false;
                    for (GitRepoStore.Entry c : git.children(head, clean)) {
                        if (!"blob".equals(c.type)) continue;
                        String rest = c.name.substring(c.name.lastIndexOf('/') + 1);
                        if (any) sb.append(',');
                        any = true;
                        sb.append("{\"type\":\"file\",\"name\":\"").append(rest).append("\",\"path\":\"").append(c.name).append("\",\"sha\":\"")
                                .append(c.sha).append("\",\"size\":").append(c.size).append('}');
                        tag.append(c.sha);
                    }
                    if (any) {
                        json = sb.append(']').toString();
                        etag = "W/\"d-" + sha1(tag.toString()) + "\"";
                    }
                }
            }
        }
        if (json == null) {
            send(ex, 404, "{\"message\":\"Not Found\"}", null);
            return;
        }
        sendEtagged(ex, json, etag);
    }

    private void getContents(HttpExchange ex, String ref, String p) throws IOException {
        if (git != null) {
            gitGetContents(ex, ref, p);
            return;
        }
        String json = null;
        String etag = null;
        synchronized (lock) {
            TreeMap<String, Blob> files = null;
            Branch b = branches.get(ref);
            if (b != null) {
                files = staleBranchReads ? b.prev : b.files;
            } else {
                for (Branch x : branches.values()) if (x.snaps.containsKey(ref)) files = x.snaps.get(ref);      // 按提交 sha 读：总是那个提交的内容
            }
            if (files == null) {
                json = null;
            } else if (files.containsKey(p)) {
                Blob x = files.get(p);
                json = fileJson(p, x);
                etag = "W/\"f-" + x.sha + "\"";
            } else {
                String prefix = p.endsWith("/") ? p : p + "/";
                StringBuilder sb = new StringBuilder("[");
                StringBuilder tag = new StringBuilder();
                boolean any = false;
                for (Map.Entry<String, Blob> e : files.entrySet()) {
                    if (!e.getKey().startsWith(prefix)) continue;
                    String rest = e.getKey().substring(prefix.length());
                    if (rest.indexOf('/') >= 0) continue;           // 只列直接子文件（假服务不模拟子目录项）
                    if (any) sb.append(',');
                    any = true;
                    sb.append("{\"type\":\"file\",\"name\":\"").append(rest).append("\",\"path\":\"").append(e.getKey()).append("\",\"sha\":\"")
                            .append(e.getValue().sha).append("\",\"size\":").append(e.getValue().data.length).append('}');
                    tag.append(e.getValue().sha);
                }
                if (any) {
                    json = sb.append(']').toString();
                    etag = "W/\"d-" + sha1(tag.toString()) + "\"";
                }
            }
        }
        if (json == null) {
            send(ex, 404, "{\"message\":\"Not Found\"}", null);
            return;
        }
        sendEtagged(ex, json, etag);
    }

    /** git 后端的 PUT contents：校验规则与内存后端相同，通过后落成一个真 git 提交。 */
    private void gitPutContents(HttpExchange ex, String branch, String p, byte[] data, String sha, String message) throws IOException {
        String newSha, head;
        int status;
        synchronized (lock) {
            String h0 = git.head(branch);
            if (h0 == null) {
                send(ex, 404, "{\"message\":\"Branch not found\"}", null);
                return;
            }
            GitRepoStore.Entry old = git.entry(h0, p);
            if (old != null && !"blob".equals(old.type)) {
                send(ex, 422, "{\"message\":\"path is a directory\"}", null);
                return;
            }
            if (old != null && sha == null) {
                send(ex, dupCreateStatus, "{\"message\":\"Invalid request. \\\"sha\\\" wasn't supplied.\"}", null);
                return;
            }
            if (old != null && !old.sha.equals(sha)) {
                send(ex, 409, "{\"message\":\"" + p + " does not match " + sha + "\"}", null);
                return;
            }
            if (old == null && sha != null) {
                send(ex, 422, "{\"message\":\"sha given for a missing file\"}", null);
                return;
            }
            head = git.commit(branch, h0, p, data, message);
            if (head == null) {
                send(ex, 409, "{\"message\":\"branch moved while committing\"}", null);
                return;
            }
            newSha = gitBlobSha(data);
            status = old == null ? 201 : 200;
        }
        send(ex, status, "{\"content\":{\"path\":\"" + p + "\",\"sha\":\"" + newSha + "\"},\"commit\":{\"sha\":\"" + head + "\"}}", null);
    }

    private void putContents(HttpExchange ex, String p, byte[] body) throws IOException {
        Object j;
        try {
            j = GithubJson.parse(body);
        } catch (IllegalArgumentException e) {
            send(ex, 400, "{\"message\":\"Problems parsing JSON\"}", null);
            return;
        }
        String branch = GithubJson.str(j, "branch");
        String content = GithubJson.str(j, "content");
        String sha = GithubJson.str(j, "sha");
        if (branch == null || content == null || GithubJson.str(j, "message") == null) {
            send(ex, 422, "{\"message\":\"Invalid request\"}", null);
            return;
        }
        byte[] data;
        try {
            data = Base64.getDecoder().decode(content);
        } catch (IllegalArgumentException e) {
            send(ex, 422, "{\"message\":\"content is not valid Base64\"}", null);
            return;
        }
        String newSha, head;
        int status;
        if (git != null) {
            gitPutContents(ex, branch, p, data, sha, GithubJson.str(j, "message"));
            return;
        }
        synchronized (lock) {
            Branch b = branches.get(branch);
            if (b == null) {
                send(ex, 404, "{\"message\":\"Branch not found\"}", null);
                return;
            }
            Blob old = b.files.get(p);
            if (old != null && sha == null) {
                send(ex, dupCreateStatus, "{\"message\":\"Invalid request. \\\"sha\\\" wasn't supplied.\"}", null);
                return;
            }
            if (old != null && !old.sha.equals(sha)) {
                send(ex, 409, "{\"message\":\"" + p + " does not match " + sha + "\"}", null);
                return;
            }
            if (old == null && sha != null) {
                send(ex, 422, "{\"message\":\"sha given for a missing file\"}", null);
                return;
            }
            Blob nb = new Blob(data);
            TreeMap<String, Blob> before = new TreeMap<String, Blob>(b.files);
            b.files.put(p, nb);
            b.head = sha1("c" + (++commitSeq));
            b.commits++;
            b.committed(before);
            newSha = nb.sha;
            head = b.head;
            status = old == null ? 201 : 200;
        }
        send(ex, status, "{\"content\":{\"path\":\"" + p + "\",\"sha\":\"" + newSha + "\"},\"commit\":{\"sha\":\"" + head + "\"}}", null);
    }

    // ------------------------------------------------------------------ 发送

    private void sendEtagged(HttpExchange ex, String json, String etag) throws IOException {
        Map<String, String> h = new LinkedHashMap<String, String>();
        if (etags) {
            String inm = ex.getRequestHeaders().getFirst("If-None-Match");
            if (inm != null && inm.equals(etag)) {
                notModifiedCount.incrementAndGet();
                ex.getResponseHeaders().set("ETag", etag);
                ex.sendResponseHeaders(304, -1);
                ex.close();
                return;
            }
            h.put("ETag", etag);
        }
        send(ex, 200, json, h);
    }

    static void send(HttpExchange ex, int code, String body, Map<String, String> headers) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        if (headers != null) for (Map.Entry<String, String> e : headers.entrySet()) ex.getResponseHeaders().set(e.getKey(), e.getValue());
        ex.sendResponseHeaders(code, b.length);
        OutputStream o = ex.getResponseBody();
        o.write(b);
        o.close();
        ex.close();
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        return bo.toByteArray();
    }

    static String sha1(String s) {
        return hex("SHA-1", s.getBytes(StandardCharsets.UTF_8));
    }

    static String gitBlobSha(byte[] data) {
        byte[] head = ("blob " + data.length + "\0").getBytes(StandardCharsets.US_ASCII);
        byte[] all = new byte[head.length + data.length];
        System.arraycopy(head, 0, all, 0, head.length);
        System.arraycopy(data, 0, all, head.length, data.length);
        return hex("SHA-1", all);
    }

    private static String hex(String alg, byte[] b) {
        try {
            byte[] d = MessageDigest.getInstance(alg).digest(b);
            StringBuilder sb = new StringBuilder();
            for (byte x : d) sb.append(String.format("%02x", x));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    List<String> logCopy() {
        return new ArrayList<String>(log);
    }

    int countLog(String prefix) {
        int n = 0;
        for (String s : log) if (s.startsWith(prefix)) n++;
        return n;
    }

    static Set<String> emptySet() {
        return Collections.emptySet();
    }
}
