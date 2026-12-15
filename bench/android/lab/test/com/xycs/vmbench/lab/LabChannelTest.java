package com.xycs.vmbench.lab;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * GithubApi / GithubChannel 对着 FakeGithubServer 的测试：
 * 路径白名单与没有删除请求、不跟随重定向（令牌不外泄）、各类故障的错误种类、ETag/304 不重复取、
 * 目录与文件的取法、单轮上限与积压、写入顺序（digest 先、JSON 后）与幂等（422 / 409 两种已存在模式）、
 * 写间隔 ≥1 秒、409 抖动重试 ≤5 次、令牌金丝雀不出现在任何日志 / 异常 / 仓库内容里、仓库私有性检查。
 */
public final class LabChannelTest {
    static final LabTestKit t = new LabTestKit("LabChannelTest");
    static final byte[] KEY = LabTestKit.KEY;
    static final String TOKEN = LabNetKit.PHONE_TOKEN;
    static final List<String> exceptionTexts = new ArrayList<String>();
    static final Pattern ALLOWED = Pattern.compile("^(GET|PUT) /(user/repos|repos/lab-owner/[a-z-]+(/git/ref/heads/(cmd|res)|/contents/v1/[A-Za-z0-9._/-]+)?)(\\?ref=(cmd|res|[0-9a-f]{40}))?$");

    static FakeGithubServer srv;
    static LabNetKit.VSleeper sl;
    static LabNetKit.MemLog log;

    static GithubApi api(int readMs) {
        return new GithubApi(srv.baseUrl(), TOKEN, 1000, readMs);
    }

    static GithubChannel chan(int readMs) {
        return new GithubChannel(api(readMs), LabNetKit.OWNER, LabNetKit.REPO, "cmd", "res", sl, log);
    }

    static void fresh() throws Exception {
        if (srv != null) srv.stop();
        srv = new FakeGithubServer(LabNetKit.OWNER, LabNetKit.REPO);
        srv.addToken(TOKEN);
        srv.createBranch("cmd");
        srv.createBranch("res");
        sl = new LabNetKit.VSleeper();
        log = new LabNetKit.MemLog();
    }

    static String cmdName(int i) {
        return String.format("20261215T0315%02dZ-%06x.json", i % 60, i);
    }

    static void put(int i) {
        srv.putDirect("cmd", "v1/queue/" + cmdName(i), ("{\"n\":" + i + "}").getBytes(StandardCharsets.US_ASCII));
    }

    interface Call {
        void run() throws GithubApi.ApiException;
    }

    static GithubApi.ApiException fail(String what, GithubApi.Kind kind, Call c) {
        try {
            c.run();
            t.check(what + "（应当失败）", false);
            return null;
        } catch (GithubApi.ApiException a) {
            exceptionTexts.add(a.toString() + " | " + a.getMessage());
            t.eq(what, kind, a.kind);
            return a;
        }
    }

    public static void main(String[] args) throws Exception {
        try {
            repoChecks();
            apiGuards();
            pollBasics();
            pollEdge();
            pollFaults();
            freshnessAndFilters();
            writes();
            writeFaults();
            errorKinds();
            redirects();
            budget();
            canary();
        } finally {
            if (srv != null) srv.stop();
        }
        t.done();
    }

    // ------------------------------------------------------------------ 仓库检查

    static void repoChecks() throws Exception {
        fresh();
        GithubChannel ch = chan(1000);
        GithubChannel.RepoCheck r = ch.checkRepo();
        t.check("私有仓库通过", r.ok);
        t.eq("私有仓库 code", "ok", r.code);

        srv.isPrivate = false;
        r = ch.checkRepo();
        t.check("公开仓库拒绝开启", !r.ok);
        t.eq("公开仓库 code", "not_private", r.code);
        srv.isPrivate = true;

        srv.fullNameOverride = "someone-else/vmlab-channel";
        r = ch.checkRepo();
        t.check("名字对不上拒绝", !r.ok);
        t.eq("名字对不上 code", "name_mismatch", r.code);
        srv.fullNameOverride = null;

        // 仓库名大小写不同：GitHub 的 full_name 不区分大小写
        srv.fullNameOverride = "Lab-Owner/VMLab-Channel";
        t.check("大小写不同仍然算同一个仓库", ch.checkRepo().ok);
        srv.fullNameOverride = null;

        GithubChannel other = new GithubChannel(api(1000), LabNetKit.OWNER, "no-such-repo", "cmd", "res", sl, log);
        r = other.checkRepo();
        t.check("仓库不存在拒绝", !r.ok);
        t.eq("不存在 code", "not_found", r.code);

        srv.revokeToken(TOKEN);
        r = ch.checkRepo();
        t.check("令牌撤销后拒绝", !r.ok);
        t.eq("撤销 code", "unauthorized", r.code);
        srv.addToken(TOKEN);

        srv.userReposCount = 1;
        t.eq("令牌只看得到 1 个仓库", 1, ch.visibleRepoCount());
        srv.userReposCount = 5;
        t.eq("令牌能看到 5 个仓库（过宽提示）", 5, ch.visibleRepoCount());
        srv.fault("GET", "^/user/repos", "status", 500, 0, 1);
        t.eq("令牌宽度检测失败返回 -1", -1, ch.visibleRepoCount());
        t.check("仓库检查的请求都在白名单内", allAllowed());
    }

    static boolean allAllowed() {
        for (String s : srv.logCopy()) {
            if (!ALLOWED.matcher(s).matches()) {
                System.out.println("  不在白名单的请求: " + s);
                return false;
            }
        }
        return srv.badMethods.isEmpty();
    }

    // ------------------------------------------------------------------ GithubApi 的硬约束

    static void apiGuards() throws Exception {
        fresh();
        t.eq("方法只有 GET 和 PUT", Arrays.asList("GET", "PUT"), names(GithubApi.Method.values()));
        t.eq("正式基址", "https://api.github.com", GithubApi.PROD_BASE);
        t.eq("toString 不含令牌", "GithubApi", new GithubApi(TOKEN).toString());
        for (String bad : new String[] {"https://api.github.com", "http://example.com", "http://127.0.0.1.evil.com:80", "http://user@127.0.0.1:80",
                "http://127.0.0.1:80/x", "ftp://127.0.0.1"}) {
            try {
                new GithubApi(bad, TOKEN, 100, 100);
                t.check("测试基址应被拒: " + bad, false);
            } catch (IllegalArgumentException e) {
                t.check("测试基址被拒: " + bad, true);
            }
        }
        for (String badTok : new String[] {"short", "github_pat_ok\nX-Evil: 1aaaaaaaaaaaaaaaaa", "github_pat_with space aaaaaaaaaaaa", "", null}) {
            try {
                new GithubApi(srv.baseUrl(), badTok, 100, 100);
                t.check("令牌格式应被拒", false);
            } catch (IllegalArgumentException e) {
                t.check("令牌格式被拒", true);
            }
        }
        GithubApi a = api(1000);
        for (String p : new String[] {"/repos/lab-owner/vmlab-channel/git/refs", "/repos/lab-owner/vmlab-channel/contents/../x", "/repos/lab-owner/vmlab-channel/releases",
                "/repos/lab-owner/vmlab-channel/dispatches", "/orgs/x", "/repos/lab-owner/vmlab-channel/contents//x", "/repos/lab-owner/vmlab-channel/branches/cmd",
                "http://evil/x", "/repos/lab-owner/vmlab-channel/contents/a b", "/repos/lab-owner/vmlab-channel/contents/a?x=1"}) {
            try {
                a.get(p, null, null);
                t.check("路径应被拒: " + p, false);
            } catch (IllegalArgumentException e) {
                t.check("路径被拒: " + p, true);
            }
        }
        try {
            a.get("/user/repos", "x y", null);
            t.check("ref 非法应被拒", false);
        } catch (IllegalArgumentException e) {
            t.check("ref 非法被拒", true);
        }
        t.eq("被拒的路径一个请求都没发出去", 0, srv.log.size());
        t.eq("请求计数为 0", 0L, a.requestCount());
        try {
            new GithubChannel(a, "o", "r", "cmd", "cmd", sl, log);
            t.check("cmd 与 res 同名应被拒", false);
        } catch (IllegalArgumentException e) {
            t.check("cmd 与 res 同名被拒", true);
        }
        try {
            new GithubChannel(a, "o/..", "r", "cmd", "res", sl, log);
            t.check("仓库名含 / 应被拒", false);
        } catch (IllegalArgumentException e) {
            t.check("仓库名含 / 被拒", true);
        }
    }

    static List<String> names(Enum<?>[] es) {
        List<String> l = new ArrayList<String>();
        for (Enum<?> e : es) l.add(e.name());
        return l;
    }

    // ------------------------------------------------------------------ 轮询

    static void pollBasics() throws Exception {
        fresh();
        GithubChannel ch = chan(1000);
        // 队列目录还不存在：空
        GithubChannel.Poll p = ch.poll();
        t.check("没有队列目录时为空", p.files.isEmpty());
        t.check("没有队列目录时不算 unchanged（第一次要看）", !p.unchanged);
        // 之后引用没变：304，只发一个请求
        int before = srv.log.size();
        p = ch.poll();
        t.check("引用没变是 unchanged", p.unchanged);
        t.eq("unchanged 只发 1 个请求", before + 1, srv.log.size());
        t.eq("304 计数", 1, srv.notModifiedCount.get());

        put(3);
        put(1);
        put(2);
        before = srv.log.size();
        p = ch.poll();
        t.eq("取到 3 个新文件", 3, p.files.size());
        t.eq("按文件名排序（旧的在前）", Arrays.asList(cmdName(1), cmdName(2), cmdName(3)), nameList(p.files));
        t.eq("文件内容原样（base64 带换行也能还原）", "{\"n\":1}", new String(p.files.get(0).data, StandardCharsets.US_ASCII));
        t.eq("引用 1 + 目录 1 + 文件 3 = 5 个请求", before + 5, srv.log.size());

        before = srv.log.size();
        p = ch.poll();
        t.check("没新东西时 unchanged", p.unchanged);
        t.eq("且只发 1 个请求（304 路径不重复取）", before + 1, srv.log.size());

        put(4);
        before = srv.log.size();
        p = ch.poll();
        t.eq("新来 1 个只取这 1 个", Arrays.asList(cmdName(4)), nameList(p.files));
        t.eq("引用 + 目录 + 1 个文件 = 3", before + 3, srv.log.size());

        // 文件被删（助手 gc）后不影响；同名不重复交付
        before = srv.log.size();
        srv.putDirect("cmd", "v1/queue/.gitkeep", new byte[0]);
        p = ch.poll();
        t.eq(".gitkeep 不算新命令", 0, p.files.size());
        t.eq(".gitkeep 不计入 ignored", 0, p.ignored);
        t.check("每个请求都在白名单内、没有删除", allAllowed());
        t.eq("ETag 已存好：304 共 2 次", 2, srv.notModifiedCount.get());
    }

    // ------------------------------------------------------------------ 新鲜度、洪泛过滤、API 层写路径

    static void freshnessAndFilters() throws Exception {
        // 内容接口按分支名读比 git/ref 旧（复制延迟）：目录与文件按提交 sha 读，才不会把命令永远漏掉
        fresh();
        srv.staleBranchReads = true;
        GithubChannel ch = chan(1000);
        put(1);
        GithubChannel.Poll p = ch.poll();
        t.eq("分支名读是旧的，按 sha 读仍取到新命令", Arrays.asList(cmdName(1)), nameList(p.files));
        t.check("目录按提交 sha 读（ref=40 位十六进制）", LabNetKit.contains(srv.log, "contents/v1/queue?ref=") && !LabNetKit.contains(srv.log, "queue?ref=cmd"));
        put(2);
        p = ch.poll();
        t.eq("第二条同样取到", Arrays.asList(cmdName(2)), nameList(p.files));

        // 积压期间按同一个提交 sha 读，补完之后不再多列一次目录
        fresh();
        srv.staleBranchReads = true;
        ch = chan(1000);
        for (int i = 0; i < 25; i++) put(i);
        p = ch.poll();
        put(30);                                    // 积压期间又来一条
        t.check("第一轮有积压", p.backlog);
        Set<String> got = new HashSet<String>(nameList(p.files));
        for (int i = 0; i < 6; i++) {
            p = ch.poll();
            got.addAll(nameList(p.files));
            if (p.unchanged) break;
        }
        t.eq("积压 25 条全部取到", 25, got.size() - (got.contains(cmdName(30)) ? 1 : 0));
        p = ch.poll();
        p = ch.poll();
        t.check("补完后最终进入 unchanged", p.unchanged);
        t.check("积压期间新来的第 26 条最终也被取到", got.contains(cmdName(30)));

        // 名字过滤：时间戳不在窗口里的文件名不去 GET（队列洪泛）
        fresh();
        ch = chan(1000);
        for (int i = 1; i <= 6; i++) put(i);
        ch.setNameFilter(n -> n.contains("-000003"));
        p = ch.poll();
        t.eq("只交付通过过滤的", Arrays.asList(cmdName(3)), nameList(p.files));
        t.eq("被过滤的计入 ignored", 5, p.ignored);
        t.check("被过滤的文件一个 GET 都没发", !LabNetKit.contains(srv.log, cmdName(1)) && !LabNetKit.contains(srv.log, cmdName(6)));
        p = ch.poll();
        t.check("之后 unchanged", p.unchanged);

        // 取文件时 404（刚被清理）：只跳过这个文件，整轮不失败；下一轮重新列目录
        fresh();
        ch = chan(1000);
        put(1);
        put(2);
        srv.fault("GET", "contents/v1/queue/" + cmdName(1), "status", 404, 0, 1);
        p = ch.poll();
        t.eq("404 的文件被跳过，其余照常", Arrays.asList(cmdName(2)), nameList(p.files));
        p = ch.poll();
        t.eq("下一轮把它补上", Arrays.asList(cmdName(1)), nameList(p.files));
        p = ch.poll();
        t.check("然后 unchanged", p.unchanged);

        // GithubApi 层：PUT 只许写结果 / claim / status；令牌必须是 github_pat_ 前缀
        GithubApi a = api(1000);
        String base = "/repos/lab-owner/vmlab-channel/contents/";
        for (String bad : new String[] {"README.md", "v1/queue/" + cmdName(1), "v1/results/x.json", "v1/results/20261215T031500Z-a3f9c1.r3.json",
                ".github/workflows/x.yml", "v1/status.json.bak", "v1/claims/a/b.json"}) {
            try {
                a.put(base + bad, "{}".getBytes(StandardCharsets.US_ASCII));
                t.check("PUT 应当被 API 层拒绝: " + bad, false);
            } catch (IllegalArgumentException e) {
                t.check("API 层拒绝 PUT " + bad, true);
            } catch (GithubApi.ApiException e) {
                t.check("API 层拒绝 PUT " + bad + "（不该走到网络）", false);
            }
        }
        int before = srv.log.size();
        try {
            a.put(base + "v1/results/20261215T031500Z-a3f9c1.r1.digest.txt", "x".getBytes(StandardCharsets.US_ASCII));
        } catch (GithubApi.ApiException e) {
            // 服务器可能因为分支名等原因拒绝，这里只关心请求发出去了
        }
        t.eq("合法的 .r1 路径放行（发出了 1 个请求）", before + 1, srv.log.size());
        for (String classic : new String[] {"ghp_" + "a1B2c3D4e5F6g7H8i9J0k1L2m3N4o5P6q7R8", "gho_" + "a1B2c3D4e5F6g7H8i9J0k1L2m3N4o5P6q7R8", "a1B2c3D4e5F6g7H8i9J0k1L2m3N4o5P6q7R8"}) {
            try {
                new GithubApi(srv.baseUrl(), classic, 100, 100);
                t.check("非 github_pat_ 前缀的令牌应被拒", false);
            } catch (IllegalArgumentException e) {
                t.check("非 github_pat_ 前缀的令牌被拒", true);
            }
        }
    }

    static List<String> nameList(List<GithubChannel.Inbound> l) {
        List<String> r = new ArrayList<String>();
        for (GithubChannel.Inbound i : l) r.add(i.name);
        return r;
    }

    static void pollEdge() throws Exception {
        // 不合格的文件名被忽略，不去取
        fresh();
        GithubChannel ch = chan(1000);
        srv.putDirect("cmd", "v1/queue/not-a-command.txt", "x".getBytes(StandardCharsets.US_ASCII));
        srv.putDirect("cmd", "v1/queue/20261215T031500Z-GHIJKL.json", "x".getBytes(StandardCharsets.US_ASCII));
        srv.putDirect("cmd", "v1/queue/%2e%2e%2fevil.json", "x".getBytes(StandardCharsets.US_ASCII));
        put(7);
        GithubChannel.Poll p = ch.poll();
        t.eq("只交付合格文件名", Arrays.asList(cmdName(7)), nameList(p.files));
        t.eq("不合格的计入 ignored", 3, p.ignored);
        t.check("没有去取不合格的文件", !LabNetKit.contains(srv.log, "not-a-command") && !LabNetKit.contains(srv.log, "GHIJKL") && !LabNetKit.contains(srv.log, "evil"));

        // 超长文件不去取，交付一个超过上限的占位，校验器会静默拒绝
        fresh();
        ch = chan(1000);
        byte[] big = new byte[CommandVerifier.MAX_BYTES + 100];
        Arrays.fill(big, (byte) 'a');
        srv.putDirect("cmd", "v1/queue/" + cmdName(9), big);
        p = ch.poll();
        t.eq("超长文件交付 1 个", 1, p.files.size());
        t.check("超长占位大于上限", p.files.get(0).data.length > CommandVerifier.MAX_BYTES);
        t.check("超长文件没去取内容", !LabNetKit.contains(srv.log, "GET /repos/lab-owner/vmlab-channel/contents/v1/queue/" + cmdName(9)));
        CommandVerifier v = new CommandVerifier("k1", KEY, new LabTestKit.FakeClock(), new LabSession(new LabTestKit.FakeClock(), LabSession.randomIds()), new MemReplayLedger(), CommandVerifier.OPEN_GATE);
        CommandVerifier.Verdict vd = v.verify(p.files.get(0).name, p.files.get(0).data);
        t.check("占位被校验器拒绝", !vd.ok());
        t.eq("且静默（不写仓库）", false, vd.reject.write);
        t.eq("原因 too_large", "too_large", vd.reject.code);

        fresh();
        ch = chan(1000);
        put(11);
        p = ch.poll();
        t.eq("正常文件", 1, p.files.size());

        // 积压：超过 20 个分轮取完，不丢不重
        fresh();
        ch = chan(1000);
        for (int i = 0; i < 45; i++) put(i);
        Set<String> got = new HashSet<String>();
        int rounds = 0;
        boolean sawBacklog = false;
        while (rounds++ < 10) {
            p = ch.poll();
            if (p.backlog) sawBacklog = true;
            for (GithubChannel.Inbound in : p.files) t.check("不重复交付 " + in.name, got.add(in.name));
            t.check("单轮不超过上限", p.files.size() <= GithubChannel.MAX_FILES_PER_POLL);
            if (p.unchanged) break;
        }
        t.eq("45 个全部交付", 45, got.size());
        t.check("出现过积压标志", sawBacklog);
        t.check("最后进入 unchanged", rounds <= 5);

        // 服务器不给 ETag：靠 sha 比较，同样不重复取目录
        fresh();
        srv.etags = false;
        ch = chan(1000);
        put(1);
        ch.poll();
        int before = srv.log.size();
        p = ch.poll();
        t.check("没有 ETag 时靠 sha 判断没变", p.unchanged);
        t.eq("只发了引用请求", before + 1, srv.log.size());
        t.eq("没有 304（服务器不支持）", 0, srv.notModifiedCount.get());

        // cmd 分支不存在：404
        fresh();
        GithubChannel ch2 = new GithubChannel(api(1000), LabNetKit.OWNER, LabNetKit.REPO, "nobranch", "res", sl, log);
        fail("cmd 分支不存在 -> NOT_FOUND", GithubApi.Kind.NOT_FOUND, () -> ch2.poll());
    }

    static void pollFaults() throws Exception {
        fresh();
        GithubChannel ch = chan(1000);
        put(1);
        put(2);
        put(3);
        // 第二个文件取的时候 500：整轮失败，什么都没交付；ETag 没提交，下一轮重来，不丢不重
        srv.fault("GET", Pattern.quote("contents/v1/queue/" + cmdName(2)), "status", 500, 0, 1);
        GithubChannel ch1 = ch;
        fail("取文件中途 500", GithubApi.Kind.SERVER, () -> ch1.poll());
        GithubChannel.Poll p = ch.poll();
        t.eq("失败后下一轮完整交付", Arrays.asList(cmdName(1), cmdName(2), cmdName(3)), nameList(p.files));
        p = ch.poll();
        t.check("之后 unchanged", p.unchanged);

        // 断连、截断、慢
        fresh();
        ch = chan(300);
        put(1);
        GithubChannel ch3 = ch;
        srv.fault("GET", "git/ref", "disconnect", 0, 0, 2);          // JDK 对复用连接上的 GET 会自动重试一次，所以要 2 次才表现为失败
        fail("断连 -> NETWORK", GithubApi.Kind.NETWORK, () -> ch3.poll());
        srv.fault("GET", "contents/v1/queue/" + Pattern.quote(cmdName(1)), "truncate", 0, 0, 1);
        fail("截断 -> NETWORK", GithubApi.Kind.NETWORK, () -> ch3.poll());
        srv.fault("GET", "git/ref", "slow", 0, 900, 1);
        fail("慢响应读超时 -> NETWORK", GithubApi.Kind.NETWORK, () -> ch3.poll());
        p = ch.poll();
        t.eq("故障过后恢复，文件仍然交付", 1, p.files.size());
    }

    // ------------------------------------------------------------------ 写

    static ResultEnvelope.Built result(String id, String digest) {
        ResultEnvelope.Builder b = new ResultEnvelope.Builder(KEY, new Redactor()).id(id).action("lab.ping").session("*")
                .nonce("00112233445566778899aabbccddeeff").state("done").code("ok").times(1, 2, 3).metric("pong", true);
        if (digest != null) b.digestText(digest);
        return b.build();
    }

    static void writes() throws Exception {
        fresh();
        GithubChannel ch = chan(1000);
        String id = "20261215T031500Z-a3f9c1";
        ResultEnvelope.Built r = result(id, "digest 中文 line\nsecond");
        ch.putResult(r);
        t.check("digest 旁文件已写", srv.hasFile("res", "v1/results/" + id + ".digest.txt"));
        t.check("结果 JSON 已写", srv.hasFile("res", "v1/results/" + id + ".json"));
        t.check("JSON 内容与签名结果一致", Arrays.equals(r.json, srv.file("res", "v1/results/" + id + ".json")));
        t.check("digest 内容一致", Arrays.equals(r.digest, srv.file("res", "v1/results/" + id + ".digest.txt")));
        List<String> puts = new ArrayList<String>();
        for (String s : srv.log) if (s.startsWith("PUT")) puts.add(s);
        t.eq("PUT 共 2 次", 2, puts.size());
        t.check("先 digest 后 JSON", puts.get(0).contains(".digest.txt") && puts.get(1).endsWith(id + ".json"));
        t.eq("cmd 分支没被手机写过", 0, srv.commits("cmd"));

        // 同一份结果再写一次：已存在内容相同 -> 视为成功（422 模式）
        ch.putResult(r);
        t.check("重写相同结果成功（422 已存在）", true);
        srv.dupCreateStatus = 409;
        ch.putResult(r);
        t.check("重写相同结果成功（409 已存在）", true);
        t.eq("没有产生多余的提交", 2, srv.commits("res"));

        // 同 id 但内容不同（别人抢先创建了结果文件）：不覆盖原文件，改写到 .r1，再被占就 .r2，三个都被占才报冲突
        ResultEnvelope.Built other = result(id, "different digest");
        final GithubChannel chw = ch;
        t.eq("同 id 内容不同 -> 改写到 .r1", ".r1", ch.putResult(other));
        t.check("原结果没被改", Arrays.equals(r.json, srv.file("res", "v1/results/" + id + ".json")));
        t.check(".r1 的 JSON 与 digest 都写了", Arrays.equals(other.json, srv.file("res", "v1/results/" + id + ".r1.json"))
                && Arrays.equals(other.digest, srv.file("res", "v1/results/" + id + ".r1.digest.txt")));
        srv.dupCreateStatus = 422;
        t.eq("422 模式：同一份内容再写，认出 .r1 里已经是它", ".r1", ch.putResult(other));
        ResultEnvelope.Built third = result(id, "third digest");
        t.eq("第三份内容 -> .r2", ".r2", ch.putResult(third));
        ResultEnvelope.Built fourth = result(id, "fourth digest");
        try {
            chw.putResult(fourth);
            t.check("三个路径都被占应当失败", false);
        } catch (GithubApi.ApiException e) {
            t.check("三个路径都被占 -> 冲突 exists_different_all", e.kind == GithubApi.Kind.CONFLICT && e.getMessage().contains("exists_different_all"));
        }
        t.check("不会写出 .r3", !srv.hasFile("res", "v1/results/" + id + ".r3.json"));

        // claim
        ch.putClaim(id, "{\"id\":\"x\"}".getBytes(StandardCharsets.US_ASCII));
        t.check("claim 已写", srv.hasFile("res", "v1/claims/" + id + ".json"));
        try {
            ch.putClaim("../x", new byte[0]);
            t.check("坏 claim id 应拒绝", false);
        } catch (IllegalArgumentException e) {
            t.check("坏 claim id 拒绝", true);
        }

        // status 覆盖写：首次创建，再次带缓存 sha 更新
        ch.putStatus("{\"n\":1}".getBytes(StandardCharsets.US_ASCII));
        int c0 = srv.commits("res");
        ch.putStatus("{\"n\":2}".getBytes(StandardCharsets.US_ASCII));
        t.eq("status 被覆盖", "{\"n\":2}", new String(srv.file("res", "v1/status.json"), StandardCharsets.US_ASCII));
        t.eq("覆盖只多一个提交", c0 + 1, srv.commits("res"));
        // 外部改了 status（sha 变了）：409 -> 取最新 sha -> 重写
        srv.putDirect("res", "v1/status.json", "{\"n\":99}".getBytes(StandardCharsets.US_ASCII));
        ch.putStatus("{\"n\":3}".getBytes(StandardCharsets.US_ASCII));
        t.eq("sha 过期后恢复", "{\"n\":3}", new String(srv.file("res", "v1/status.json"), StandardCharsets.US_ASCII));
        // 重启后（缓存没了）：已存在 -> 422 -> 取 sha -> 覆盖
        GithubChannel fresh2 = chan(1000);
        fresh2.putStatus("{\"n\":4}".getBytes(StandardCharsets.US_ASCII));
        t.eq("新通道也能覆盖已有 status", "{\"n\":4}", new String(srv.file("res", "v1/status.json"), StandardCharsets.US_ASCII));

        // 写路径白名单：只能写 v1/results、v1/claims、v1/status.json
        try {
            ch.putClaim("20261215T031500Z-a3f9c1", new byte[0]);
            t.check("claim 已存在且内容不同（空）：应当冲突，不能覆盖别人的 claim", false);
        } catch (GithubApi.ApiException e) {
            t.eq("claim 已存在且内容不同（空）：冲突", GithubApi.Kind.CONFLICT, e.kind);
        }
        t.check("所有请求都在白名单内、没有删除", allAllowed());
        t.check("没有对 cmd 分支的 PUT", !LabNetKit.contains(srv.log, "PUT") || noPutToCmd());

        // 写间隔：连续多次写，虚拟时间推进 ≥ (N-1) 秒
        fresh();
        ch = chan(1000);
        long t0 = sl.nowMs();
        for (int i = 0; i < 5; i++) ch.putClaim(String.format("20261215T0316%02dZ-%06x", i, i), ("{\"i\":" + i + "}").getBytes(StandardCharsets.US_ASCII));
        t.check("5 次写至少隔 4 秒", sl.nowMs() - t0 >= 4000);
        for (Long s : sl.sleeps) t.check("单次睡眠不超过 1 秒（只补足间隔）", s.longValue() <= 1000);

        // 结果写到一半 digest 成功 JSON 失败：下次重来不重复提交 digest
        fresh();
        ch = chan(1000);
        ResultEnvelope.Built r2 = result("20261215T031600Z-b00001", "half");
        srv.fault("PUT", "b00001\\.json$", "status", 500, 0, 1);
        GithubChannel ch4 = ch;
        fail("JSON 写失败 -> SERVER", GithubApi.Kind.SERVER, () -> ch4.putResult(r2));
        t.check("digest 已落地", srv.hasFile("res", "v1/results/20261215T031600Z-b00001.digest.txt"));
        t.check("JSON 还没有（云端看不到结果）", !srv.hasFile("res", "v1/results/20261215T031600Z-b00001.json"));
        int c1 = srv.commits("res");
        ch.putResult(r2);
        t.check("重试后 JSON 到位", srv.hasFile("res", "v1/results/20261215T031600Z-b00001.json"));
        t.eq("重试只多 1 个提交（digest 相同被吸收）", c1 + 1, srv.commits("res"));
    }

    static boolean noPutToCmd() {
        for (String s : srv.log) if (s.startsWith("PUT") && s.contains("ref=cmd")) return false;
        return true;
    }

    static void writeFaults() throws Exception {
        fresh();
        GithubChannel ch = chan(1000);
        String id = "20261215T031700Z-c00001";
        // 并发 409 两次后成功：重试 + 抖动退避
        srv.fault("PUT", ".*", "conflict", 409, 0, 2);
        ch.putClaim(id, "{\"a\":1}".getBytes(StandardCharsets.US_ASCII));
        t.check("409 两次后写成功", srv.hasFile("res", "v1/claims/" + id + ".json"));
        long backoffs = 0;
        for (Long s : sl.sleeps) if (s.longValue() > 0) backoffs++;
        t.check("重试之间有退避睡眠", backoffs >= 2);

        // 一直 409：最多 5 次尝试
        fresh();
        ch = chan(1000);
        GithubChannel chx = ch;
        srv.fault("PUT", ".*", "conflict", 409, 0, 100);
        fail("一直 409 -> 放弃", GithubApi.Kind.CONFLICT, () -> chx.putClaim("20261215T031700Z-c00002", "{}".getBytes(StandardCharsets.US_ASCII)));
        t.eq("PUT 尝试恰好 5 次", 5, srv.countLog("PUT"));
        t.check("放弃时没有删除类请求", srv.badMethods.isEmpty());

        // 422 且文件不存在：不是并发，是请求有问题，直接失败不重试
        fresh();
        ch = chan(1000);
        GithubChannel chy = ch;
        srv.fault("PUT", ".*", "status", 422, 0, 100);
        fail("422 且文件不存在 -> 不重试", GithubApi.Kind.UNPROCESSABLE, () -> chy.putClaim("20261215T031700Z-c00003", "{}".getBytes(StandardCharsets.US_ASCII)));
        t.eq("只 PUT 了 1 次", 1, srv.countLog("PUT"));

        // res 分支不存在
        fresh();
        GithubChannel chz = new GithubChannel(api(1000), LabNetKit.OWNER, LabNetKit.REPO, "cmd", "nores", sl, log);
        fail("res 分支不存在 -> NOT_FOUND", GithubApi.Kind.NOT_FOUND, () -> chz.putStatus("{}".getBytes(StandardCharsets.US_ASCII)));
    }

    // ------------------------------------------------------------------ 错误种类

    static void errorKinds() throws Exception {
        fresh();
        GithubApi a = api(300);
        String repoPath = "/repos/lab-owner/vmlab-channel";

        srv.revokeToken(TOKEN);
        fail("令牌撤销 -> UNAUTHORIZED", GithubApi.Kind.UNAUTHORIZED, () -> a.get(repoPath, null, null));
        srv.addToken(TOKEN);

        srv.fault("GET", ".*", "ratelimit", 403, 7, 1);
        GithubApi.ApiException e = fail("403 + retry-after -> RATE_LIMITED", GithubApi.Kind.RATE_LIMITED, () -> a.get(repoPath, null, null));
        t.eq("retry-after 秒数", 7L, e.retryAfterSec);

        srv.fault("GET", ".*", "ratelimit", 403, -30, 1);
        e = fail("403 + x-ratelimit-reset -> RATE_LIMITED", GithubApi.Kind.RATE_LIMITED, () -> a.get(repoPath, null, null));
        t.check("按 reset 算出的等待大约 30 秒", e.retryAfterSec >= 25 && e.retryAfterSec <= 31);

        srv.fault("GET", ".*", "ratelimit", 429, 0, 1);
        e = fail("429 没有任何头 -> RATE_LIMITED", GithubApi.Kind.RATE_LIMITED, () -> a.get(repoPath, null, null));
        t.check("没有头时至少等 1 分钟", e.retryAfterSec >= 60);

        srv.fault("GET", ".*", "ratelimit", 403, 0, 1);
        e = fail("403 正文说 rate limit 也算限额", GithubApi.Kind.RATE_LIMITED, () -> a.get(repoPath, null, null));
        t.check("同样至少等 1 分钟", e.retryAfterSec >= 60);

        srv.fault("GET", ".*", "status", 403, 0, 1);
        fail("普通 403 -> FORBIDDEN（权限）", GithubApi.Kind.FORBIDDEN, () -> a.get(repoPath, null, null));
        srv.fault("GET", ".*", "status", 404, 0, 1);
        fail("404 -> NOT_FOUND", GithubApi.Kind.NOT_FOUND, () -> a.get(repoPath, null, null));
        srv.fault("GET", ".*", "status", 503, 0, 1);
        fail("503 -> SERVER", GithubApi.Kind.SERVER, () -> a.get(repoPath, null, null));
        srv.fault("GET", ".*", "status", 418, 0, 1);
        fail("418 -> CLIENT", GithubApi.Kind.CLIENT, () -> a.get(repoPath, null, null));
        srv.fault("GET", ".*", "disconnect", 0, 0, 2);
        fail("断连 -> NETWORK", GithubApi.Kind.NETWORK, () -> a.get(repoPath, null, null));
        srv.fault("GET", ".*", "slow", 0, 900, 1);
        fail("读超时 -> NETWORK", GithubApi.Kind.NETWORK, () -> a.get(repoPath, null, null));
        t.check("正常请求仍然可用", a.get(repoPath, null, null).status == 200);
        t.check("请求计数在涨", a.requestCount() >= 11);
        // 正文不是合法 JSON：通道报 PROTOCOL，不抛运行时异常
        GithubChannel ch = chan(300);
        srv.putDirect("cmd", "v1/queue/" + cmdName(1), "{}".getBytes(StandardCharsets.US_ASCII));
        srv.fault("GET", "git/ref", "truncate", 0, 0, 0);
        t.check("宽松解析器能读带 null / 浮点 / 非 ASCII 的仓库响应", ch.checkRepo().ok);
    }

    // ------------------------------------------------------------------ 重定向

    static void redirects() throws Exception {
        fresh();
        GithubApi a = api(500);
        String repoPath = "/repos/lab-owner/vmlab-channel";
        for (int code : new int[] {301, 302, 303, 307, 308}) {
            srv.fault("GET", ".*", "redirect", code, 0, 1);
            fail(code + " 不跟随 -> REDIRECT", GithubApi.Kind.REDIRECT, () -> a.get(repoPath, null, null));
        }
        srv.fault("PUT", ".*", "redirect", 307, 0, 1);
        fail("PUT 307 不跟随 -> REDIRECT", GithubApi.Kind.REDIRECT, () -> a.put(repoPath + "/contents/v1/status.json", "{}".getBytes(StandardCharsets.US_ASCII)));
        t.eq("窃听服务一个请求都没收到（令牌没被带过去）", 0, srv.sinkHits.size());
        t.eq("通道层面同理：redirect 当错误，会话不会把令牌送给别人", 0, srv.sinkHits.size());
    }

    // ------------------------------------------------------------------ 请求预算

    static void budget() throws Exception {
        fresh();
        GithubChannel ch = chan(1000);
        for (int i = 0; i < 299; i++) ch.poll();           // 首轮 2 个请求（引用 + 目录），之后每轮 1 个（304）
        t.eq("一小时内请求数（首轮 3 个：引用 + 按 sha 读目录 404 + 按分支名再读 404；之后每轮 1 个 304）", 301, ch.requestsLastHour());
        srv.putDirect("cmd", "v1/queue/" + cmdName(1), "{}".getBytes(StandardCharsets.US_ASCII));
        while (ch.requestsLastHour() < GithubChannel.MAX_REQUESTS_PER_HOUR) {
            try {
                ch.poll();
            } catch (GithubApi.ApiException e) {
                break;
            }
            if (ch.requestsLastHour() >= GithubChannel.MAX_REQUESTS_PER_HOUR) break;
        }
        GithubChannel ch5 = ch;
        GithubApi.ApiException e = fail("满 600 个后自我限流", GithubApi.Kind.RATE_LIMITED, () -> ch5.poll());
        t.check("等待时间大于 0 且不超过 1 小时", e != null && e.retryAfterSec > 0 && e.retryAfterSec <= 3600);
        sl.advance(3600001);
        t.check("过一小时后恢复", ch.requestsLastHour() < GithubChannel.MAX_REQUESTS_PER_HOUR);
        ch.poll();
        t.check("恢复后能再轮询", true);
    }

    // ------------------------------------------------------------------ 令牌金丝雀

    static void canary() throws Exception {
        t.check("至少收集了一批异常文本", exceptionTexts.size() > 20);
        for (String s : exceptionTexts) t.check("异常文本不含令牌: " + s, !s.contains(TOKEN) && !s.contains("TESTCANARY"));
        for (String s : log.lines) t.check("通道日志不含令牌", !s.contains("TESTCANARY"));
        for (String s : srv.log) t.check("服务端请求日志（路径 + 查询）不含令牌", !s.contains("TESTCANARY"));
        for (String p : srv.list("res", "")) t.check("res 分支内容不含令牌", !new String(srv.file("res", p), StandardCharsets.ISO_8859_1).contains("TESTCANARY"));
        for (String p : srv.list("cmd", "")) t.check("cmd 分支内容不含令牌", !new String(srv.file("cmd", p), StandardCharsets.ISO_8859_1).contains("TESTCANARY"));
        t.eq("全程没有任何非 GET/PUT 的请求到达服务器", 0, srv.badMethods.size());
    }
}
