package com.xycs.vmbench.lab;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 手机一侧的仓库通道（只读 cmd 分支、只写 res 分支）：
 *
 *   轮询：GET git/ref/heads/cmd（带 ETag，304 不用再看）→ 变了才 GET 目录 v1/queue → 逐个 GET 新文件；
 *   写入：PUT contents（res 分支）。结果先写 digest 旁文件、后写签名 JSON；status.json 覆盖写；
 *         写之间至少隔 1 秒、串行；409 抖动重试 ≤5 次；创建时已存在（422 或 409，文档没写清是哪个）→
 *         GET 比对内容，一样视为成功，不一样：覆盖型文件带 sha 重写，创建型文件报冲突，不覆盖别人的结果。
 *
 * 通道只负责搬字节：不解释命令（验签、校验是 CommandVerifier 的事），也不跟 HTTP 细节打交道（GithubApi 的事）。
 * 已交付过的文件名会记住，下一轮不再交付；进程重启后会重新交付，由持久化的账本挡住重复执行。
 * 方法都 synchronized：结果可能由工作线程写、轮询在另一条线程，同一时刻只有一个请求在飞。
 */
public final class GithubChannel {
    public static final String QUEUE_DIR = "v1/queue";
    public static final String CLAIMS_DIR = "v1/claims/";
    public static final String STATUS_PATH = "v1/status.json";
    public static final int MAX_FILES_PER_POLL = 20;
    public static final int MAX_REQUESTS_PER_HOUR = 600;
    public static final long MIN_WRITE_GAP_MS = 1000;
    /** 一轮轮询（列目录 + 取文件）的总时限：到点就不再取剩下的文件，下一轮继续（慢网络下别把整个周期占满）。 */
    public static final long POLL_DEADLINE_MS = 25000;
    private static final Pattern SHA_RE = Pattern.compile("[0-9a-f]{40,64}");
    public static final int MAX_WRITE_RETRIES = 5;

    private static final Pattern QUEUE_NAME_RE = Pattern.compile("[0-9]{8}T[0-9]{6}Z-[0-9a-f]{6}\\.json");
    private static final Pattern SEG_RE = Pattern.compile("[A-Za-z0-9._-]{1,100}");
    private static final Pattern WRITE_PATH_RE = Pattern.compile("v1/(results/[0-9]{8}T[0-9]{6}Z-[0-9a-f]{6}(\\.r[12])?\\.(json|digest\\.txt)|claims/[0-9]{8}T[0-9]{6}Z-[0-9a-f]{6}\\.json|status\\.json)");

    /** 开启前的仓库检查。ok=false 时 code 是原因：not_private / name_mismatch / not_found / unauthorized / rate_limited / error。 */
    public static final class RepoCheck {
        public final boolean ok;
        public final String code;

        RepoCheck(boolean ok, String code) {
            this.ok = ok;
            this.code = code;
        }
    }

    public static final class Inbound {
        public final String name;
        public final byte[] data;

        Inbound(String name, byte[] data) {
            this.name = name;
            this.data = data;
        }
    }

    public static final class Poll {
        /** 引用没变（304 或 sha 没变），什么也没取。 */
        public final boolean unchanged;
        public final List<Inbound> files;
        /** 目录里文件名不合格式、被忽略的个数。 */
        public final int ignored;
        /** 还有新文件没取完（超过单轮上限），下一轮直接继续。 */
        public final boolean backlog;

        Poll(boolean unchanged, List<Inbound> files, int ignored, boolean backlog) {
            this.unchanged = unchanged;
            this.files = files;
            this.ignored = ignored;
            this.backlog = backlog;
        }
    }

    /** 取文件之前按名字筛一遍：返回 false 的名字不去 GET（算作忽略，记为已交付，下一轮不再看）。用来挡队列洪泛。 */
    public interface NameFilter {
        boolean accept(String name);
    }

    private static final class Existing {
        final String sha;
        final byte[] bytes;

        Existing(String sha, byte[] bytes) {
            this.sha = sha;
            this.bytes = bytes;
        }
    }

    private final GithubApi api;
    private final String owner, repo, cmdBranch, resBranch;
    private final LabSleeper sleeper;
    private final LabLog log;
    private final Random rnd = new Random();

    private String refEtag, lastRefSha;
    private boolean backlog;
    /** 积压（一轮没取完）期间沿用的引用信息：目录与文件都按同一个提交 sha 读，列表才与引用一致。 */
    private String pendingEtag, pendingSha, pendingRef;
    private NameFilter nameFilter;
    private final Set<String> delivered = new HashSet<String>();
    private final Map<String, String> shaCache = new HashMap<String, String>();
    private final ArrayDeque<Long> reqTimes = new ArrayDeque<Long>();
    private long lastPutMs = Long.MIN_VALUE / 2;
    private int polls, notModified;

    public GithubChannel(GithubApi api, String owner, String repo, String cmdBranch, String resBranch, LabSleeper sleeper, LabLog log) {
        for (String s : new String[] {owner, repo, cmdBranch, resBranch}) {
            if (s == null || !SEG_RE.matcher(s).matches()) throw new IllegalArgumentException("仓库 / 分支名格式不对");
        }
        if (!GithubApi.validRef(cmdBranch) || !GithubApi.validRef(resBranch) || cmdBranch.equals(resBranch)) {
            throw new IllegalArgumentException("分支名不合法或两条分支相同");
        }
        this.api = api;
        this.owner = owner;
        this.repo = repo;
        this.cmdBranch = cmdBranch;
        this.resBranch = resBranch;
        this.sleeper = sleeper;
        this.log = log == null ? LabLog.NONE : log;
    }

    private String repoPath() {
        return "/repos/" + owner + "/" + repo;
    }

    // ------------------------------------------------------------------ 请求预算

    private void note() {
        long now = sleeper.nowMs();
        reqTimes.addLast(Long.valueOf(now));
        prune(now);
    }

    private void prune(long now) {
        while (!reqTimes.isEmpty() && now - reqTimes.peekFirst().longValue() > 3600000L) reqTimes.removeFirst();
    }

    /** 最近一小时已发的请求数（读写合计）。 */
    public synchronized int requestsLastHour() {
        prune(sleeper.nowMs());
        return reqTimes.size();
    }

    public synchronized int pollCount() {
        return polls;
    }

    public synchronized int notModifiedCount() {
        return notModified;
    }

    private GithubApi.Resp get(String path, String ref, String etag) throws GithubApi.ApiException {
        note();
        return api.get(path, ref, etag);
    }

    private GithubApi.Resp put(String path, byte[] body) throws GithubApi.ApiException {
        note();
        return api.put(path, body);
    }

    private static Object parse(byte[] b) throws GithubApi.ApiException {
        try {
            return GithubJson.parse(b);
        } catch (IllegalArgumentException e) {
            throw new GithubApi.ApiException(GithubApi.Kind.PROTOCOL, 0, 0, "bad_json");
        }
    }

    // ------------------------------------------------------------------ 开启前检查

    /** 仓库必须是私有的，且 full_name 与配置一致。每小时应复查一次，变公开立即关会话。 */
    public synchronized RepoCheck checkRepo() {
        try {
            GithubApi.Resp r = get(repoPath(), null, null);
            Object j = parse(r.body);
            Boolean priv = GithubJson.bool(j, "private");
            String full = GithubJson.str(j, "full_name");
            if (full == null || !full.equalsIgnoreCase(owner + "/" + repo)) return new RepoCheck(false, "name_mismatch");
            if (priv == null || !priv.booleanValue()) return new RepoCheck(false, "not_private");
            return new RepoCheck(true, "ok");
        } catch (GithubApi.ApiException e) {
            return new RepoCheck(false, codeOf(e));
        }
    }

    static String codeOf(GithubApi.ApiException e) {
        switch (e.kind) {
            case UNAUTHORIZED: return "unauthorized";
            case NOT_FOUND: return "not_found";
            case RATE_LIMITED: return "rate_limited";
            default: return "error";
        }
    }

    /**
     * 尽力而为的「令牌是否过宽」检测：GET /user/repos 能看到几个仓库。返回仓库数，失败返回 -1。
     * 细粒度令牌是否只列出被授权的仓库文档没写，所以只当提示。
     */
    public synchronized int visibleRepoCount() {
        try {
            GithubApi.Resp r = get("/user/repos", null, null);
            Object j = parse(r.body);
            return j instanceof List ? ((List<?>) j).size() : -1;
        } catch (GithubApi.ApiException e) {
            return -1;
        }
    }

    // ------------------------------------------------------------------ 轮询

    public synchronized void setNameFilter(NameFilter f) {
        this.nameFilter = f;
    }

    public synchronized Poll poll() throws GithubApi.ApiException {
        prune(sleeper.nowMs());
        if (reqTimes.size() >= MAX_REQUESTS_PER_HOUR) {
            long wait = Math.max(1, (3600000L - (sleeper.nowMs() - reqTimes.peekFirst().longValue())) / 1000L);
            throw new GithubApi.ApiException(GithubApi.Kind.RATE_LIMITED, 0, wait, "self_budget");
        }
        polls++;
        long t0 = sleeper.nowMs();
        String newEtag = pendingEtag != null ? pendingEtag : refEtag, newSha = pendingSha != null ? pendingSha : lastRefSha;
        String listRef = pendingRef != null ? pendingRef : cmdBranch;
        if (!backlog) {
            GithubApi.Resp r = get(repoPath() + "/git/ref/heads/" + cmdBranch, null, refEtag);
            if (r.status == 304) {
                notModified++;
                return new Poll(true, Collections.<Inbound>emptyList(), 0, false);
            }
            Object j = parse(r.body);
            String sha = GithubJson.str(GithubJson.map(j) == null ? null : GithubJson.map(j).get("object"), "sha");
            if (sha != null && sha.equals(lastRefSha)) {
                refEtag = r.etag != null ? r.etag : refEtag;
                return new Poll(true, Collections.<Inbound>emptyList(), 0, false);
            }
            newEtag = r.etag;
            newSha = sha;
            // 目录和文件都按这个提交 sha 读：内容接口按分支名读可能比 git/ref 旧（复制延迟），按 sha 读才与刚看到的引用一致
            listRef = sha != null && SHA_RE.matcher(sha).matches() ? sha : cmdBranch;
        }
        // 列目录
        List<String> names = new ArrayList<String>();
        Map<String, Long> sizes = new HashMap<String, Long>();
        int ignored = 0;
        boolean incomplete = false;            // 文件读不到：不要把这个引用记成「已看过」，下一轮重来
        try {
            GithubApi.Resp d;
            try {
                d = get(repoPath() + "/contents/" + QUEUE_DIR, listRef, null);
            } catch (GithubApi.ApiException e) {
                // 按提交 sha 读不到：可能是刚提交还没复制到，也可能目录真的不存在；换分支名再读一次，仍是 404 才算空
                if (e.kind != GithubApi.Kind.NOT_FOUND || listRef.equals(cmdBranch)) throw e;
                d = get(repoPath() + "/contents/" + QUEUE_DIR, cmdBranch, null);
            }
            Object dj = parse(d.body);
            if (!(dj instanceof List)) throw new GithubApi.ApiException(GithubApi.Kind.PROTOCOL, 0, 0, "dir_not_array");
            for (Object o : (List<?>) dj) {
                String name = GithubJson.str(o, "name");
                String type = GithubJson.str(o, "type");
                if (name == null || !"file".equals(type) || !QUEUE_NAME_RE.matcher(name).matches()) {
                    if (name == null || !".gitkeep".equals(name)) ignored++;
                    continue;
                }
                names.add(name);
                sizes.put(name, Long.valueOf(GithubJson.num(o, "size", -1)));
            }
        } catch (GithubApi.ApiException e) {
            if (e.kind != GithubApi.Kind.NOT_FOUND) throw e;       // 队列目录还不存在 = 空
        }
        Collections.sort(names);
        delivered.retainAll(new HashSet<String>(names));
        List<String> fresh = new ArrayList<String>();
        for (String n : names) {
            if (delivered.contains(n)) continue;
            if (nameFilter != null && !nameFilter.accept(n)) {      // 时间戳不在窗口里的文件名：不取、不再看
                delivered.add(n);
                ignored++;
                continue;
            }
            fresh.add(n);
        }
        boolean more = fresh.size() > MAX_FILES_PER_POLL;
        if (more) fresh = fresh.subList(0, MAX_FILES_PER_POLL);
        List<Inbound> out = new ArrayList<Inbound>();
        for (String n : fresh) {
            if (sleeper.nowMs() - t0 > POLL_DEADLINE_MS) {          // 整轮超时：剩下的留给下一轮
                more = true;
                break;
            }
            long size = sizes.get(n).longValue();
            if (size > CommandVerifier.MAX_BYTES) {
                byte[] big = new byte[CommandVerifier.MAX_BYTES + 1];     // 不去取，交给校验器按「超长」静默拒绝
                out.add(new Inbound(n, big));
                continue;
            }
            try {
                GithubApi.Resp f = get(repoPath() + "/contents/" + QUEUE_DIR + "/" + n, listRef, null);
                out.add(new Inbound(n, decodeFile(parse(f.body))));
            } catch (GithubApi.ApiException e) {
                if (e.kind != GithubApi.Kind.NOT_FOUND) throw e;    // 刚被清理的文件：只跳过它，别让整轮失败
                incomplete = true;
            }
        }
        for (Inbound i : out) delivered.add(i.name);
        backlog = more;
        if (more) {
            pendingEtag = newEtag;
            pendingSha = newSha;
            pendingRef = listRef;
        } else {
            pendingEtag = null;
            pendingSha = null;
            pendingRef = null;
            if (!incomplete) {
                refEtag = newEtag;
                lastRefSha = newSha;
            }
        }
        return new Poll(false, out, ignored, more);
    }

    /** 取出 base64 内容；不是文件 / 编码不对时返回一个不可能是合法命令的单字节。 */
    private static byte[] decodeFile(Object j) {
        String type = GithubJson.str(j, "type"), enc = GithubJson.str(j, "encoding"), content = GithubJson.str(j, "content");
        if (!"file".equals(type) || !"base64".equals(enc) || content == null) return new byte[] {'?'};
        try {
            return Base64.getDecoder().decode(content.replace("\n", "").replace("\r", ""));
        } catch (IllegalArgumentException e) {
            return new byte[] {'?'};
        }
    }

    // ------------------------------------------------------------------ 写

    /** 先 digest 旁文件，后签名 JSON；任何一个失败就抛，整个结果下次重来（已写成功的部分重写会被「内容相同」吸收）。 */
    public synchronized String putResult(ResultEnvelope.Built b) throws GithubApi.ApiException {
        for (String suf : ResultEnvelope.RESULT_SUFFIXES) {
            try {
                for (Object[] f : b.files(suf)) putFile((String) f[0], (byte[]) f[1], false);
                return suf;
            } catch (GithubApi.ApiException e) {
                // 结果文件被别人抢先创建（内容不同）：改写到 .r1 / .r2（助手的 vmlab.py 按后缀找），三个都被占了才放弃
                if (e.kind != GithubApi.Kind.CONFLICT || e.getMessage() == null || !e.getMessage().contains("exists_different")) throw e;
                log.log("result path taken suffix=" + suf);
            }
        }
        throw new GithubApi.ApiException(GithubApi.Kind.CONFLICT, 409, 0, "exists_different_all");
    }

    public synchronized void putClaim(String id, byte[] json) throws GithubApi.ApiException {
        if (!ActionRegistry.ID_RE.matcher(id).matches()) throw new IllegalArgumentException("id 格式不对");
        putFile(CLAIMS_DIR + id + ".json", json, false);
    }

    public synchronized void putStatus(byte[] json) throws GithubApi.ApiException {
        putFile(STATUS_PATH, json, true);
    }

    private void pace() throws GithubApi.ApiException {
        try {
            long wait = lastPutMs + MIN_WRITE_GAP_MS - sleeper.nowMs();
            if (wait > 0) sleeper.sleep(wait);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GithubApi.ApiException(GithubApi.Kind.NETWORK, 0, 0, "interrupted");
        }
    }

    private void backoff(int attempt) throws GithubApi.ApiException {
        try {
            sleeper.sleep(300L * attempt + rnd.nextInt(250));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GithubApi.ApiException(GithubApi.Kind.NETWORK, 0, 0, "interrupted");
        }
    }

    private void putFile(String path, byte[] bytes, boolean overwrite) throws GithubApi.ApiException {
        if (!WRITE_PATH_RE.matcher(path).matches()) throw new IllegalArgumentException("写路径不在白名单内");
        String b64 = Base64.getEncoder().encodeToString(bytes);
        String sha = overwrite ? shaCache.get(path) : null;
        GithubApi.ApiException last = null;
        for (int attempt = 1; attempt <= MAX_WRITE_RETRIES; attempt++) {
            pace();
            String body = "{\"message\":\"vmlab\",\"content\":\"" + b64 + "\",\"branch\":\"" + resBranch + "\""
                    + (sha == null ? "" : ",\"sha\":\"" + sha + "\"") + "}";
            try {
                GithubApi.Resp r = put(repoPath() + "/contents/" + path, body.getBytes(StandardCharsets.US_ASCII));
                lastPutMs = sleeper.nowMs();
                remember(path, r);
                return;
            } catch (GithubApi.ApiException e) {
                lastPutMs = sleeper.nowMs();
                if (e.kind != GithubApi.Kind.CONFLICT && e.kind != GithubApi.Kind.UNPROCESSABLE) throw e;
                last = e;
                Existing ex = fetchExisting(path);
                if (ex == null) {
                    if (e.kind == GithubApi.Kind.UNPROCESSABLE) throw e;      // 文件不存在还 422：是请求本身有问题
                    log.log("write conflict path=" + path + " attempt=" + attempt);
                    sha = null;
                    backoff(attempt);                                        // 分支被并发推进：抖动后重试
                    continue;
                }
                if (ResultEnvelope.sha256Hex(ex.bytes).equals(ResultEnvelope.sha256Hex(bytes))) {
                    shaCache.put(path, ex.sha);                              // 已经是这份内容（上次写成功但没收到响应）
                    return;
                }
                if (!overwrite) throw new GithubApi.ApiException(GithubApi.Kind.CONFLICT, e.status, 0, "exists_different");
                sha = ex.sha;
                backoff(attempt);
            }
        }
        throw last != null ? last : new GithubApi.ApiException(GithubApi.Kind.CONFLICT, 409, 0, "retries");
    }

    private void remember(String path, GithubApi.Resp r) {
        try {
            Object j = GithubJson.parse(r.body);
            Map<String, Object> m = GithubJson.map(j);
            String s = GithubJson.str(m == null ? null : m.get("content"), "sha");
            if (s != null && s.matches("[0-9a-f]{40,64}")) shaCache.put(path, s);
        } catch (IllegalArgumentException e) {
            shaCache.remove(path);
        }
    }

    private Existing fetchExisting(String path) throws GithubApi.ApiException {
        try {
            GithubApi.Resp r = get(repoPath() + "/contents/" + path, resBranch, null);
            Object j = parse(r.body);
            String sha = GithubJson.str(j, "sha");
            byte[] data = decodeFile(j);
            if (sha == null || !sha.matches("[0-9a-f]{40,64}")) return null;
            return new Existing(sha, data);
        } catch (GithubApi.ApiException e) {
            if (e.kind == GithubApi.Kind.NOT_FOUND) return null;
            throw e;
        }
    }
}
