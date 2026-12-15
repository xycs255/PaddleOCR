package com.xycs.vmbench.lab;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 假 GitHub 的真 git 后端：一个裸仓库（测试在 mktemp 目录里 git init --bare 出来的），
 * 手机一侧的 Contents API 请求落成真实的 git 提交（PUT）和真实的 git 读取（GET）；
 * 云端助手一侧的 vmlab.py 用真 git push / fetch 同一个裸仓库。两边只通过这个仓库对话。
 *
 * 只用 git 底层命令（rev-parse / ls-tree / cat-file / hash-object / read-tree / update-index / write-tree /
 * commit-tree / update-ref），在裸仓库里用一个临时 index 文件造提交，不需要工作区。
 * update-ref 带旧值比较：和助手的 push 同时改同一分支时，输的一方拿到失败（对外表现为 409，和真 GitHub 一样让客户端重试）。
 * 提交作者固定为 {@link #AUTHOR}，测试靠它区分「手机写的」和「助手 push 的」。
 */
final class GitRepoStore {
    static final String AUTHOR = "fake-github";

    /** ls-tree 的一项。size 对目录是 -1。 */
    static final class Entry {
        final String type, sha, name;
        final long size;

        Entry(String type, String sha, long size, String name) {
            this.type = type;
            this.sha = sha;
            this.size = size;
            this.name = name;
        }
    }

    static final class Out {
        final int code;
        final byte[] out;
        final String err;

        Out(int code, byte[] out, String err) {
            this.code = code;
            this.out = out;
            this.err = err;
        }

        String text() {
            return new String(out, StandardCharsets.UTF_8).trim();
        }
    }

    final File gitDir, home;
    private int seq;

    GitRepoStore(File gitDir, File home) {
        this.gitDir = gitDir;
        this.home = home;
    }

    // ------------------------------------------------------------------ 进程

    Out run(byte[] stdin, Map<String, String> env, String... args) {
        List<String> cmd = new ArrayList<String>();
        cmd.add("git");
        cmd.add("--git-dir=" + gitDir.getPath());
        cmd.add("-c");
        cmd.add("core.hooksPath=/dev/null");
        cmd.add("-c");
        cmd.add("gc.auto=0");
        for (String a : args) cmd.add(a);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        Map<String, String> e = pb.environment();
        List<String> drop = new ArrayList<String>();
        for (String k : e.keySet()) if (k.startsWith("GIT_")) drop.add(k);
        for (String k : drop) e.remove(k);
        e.put("HOME", home.getPath());
        e.put("GIT_CONFIG_NOSYSTEM", "1");
        e.put("GIT_TERMINAL_PROMPT", "0");
        e.put("LC_ALL", "C");
        if (env != null) e.putAll(env);
        try {
            final Process p = pb.start();
            final ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
            Thread errT = pump(p.getErrorStream(), errBuf);
            if (stdin != null) {
                OutputStream o = p.getOutputStream();
                o.write(stdin);
                o.close();
            } else {
                p.getOutputStream().close();
            }
            ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            InputStream in = p.getInputStream();
            int n;
            while ((n = in.read(buf)) > 0) outBuf.write(buf, 0, n);
            int code = p.waitFor();
            errT.join(5000);
            return new Out(code, outBuf.toByteArray(), new String(errBuf.toByteArray(), StandardCharsets.UTF_8).trim());
        } catch (IOException ex) {
            throw new IllegalStateException("git 起不来: " + ex.getMessage());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("git 被中断");
        }
    }

    private static Thread pump(final InputStream in, final ByteArrayOutputStream to) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                byte[] b = new byte[4096];
                try {
                    int n;
                    while ((n = in.read(b)) > 0) to.write(b, 0, n);
                } catch (IOException ignore) {
                    // 进程没了
                }
            }
        }, "gitrepo-err");
        t.setDaemon(true);
        t.start();
        return t;
    }

    private Out ok(Out o, String what) {
        if (o.code != 0) throw new IllegalStateException("git " + what + " 失败: " + o.err);
        return o;
    }

    // ------------------------------------------------------------------ 读

    /** 分支头提交；分支不存在返回 null。 */
    String head(String branch) {
        Out o = run(null, null, "rev-parse", "--verify", "-q", "refs/heads/" + branch + "^{commit}");
        return o.code == 0 ? o.text() : null;
    }

    /** 某路径（精确，不含目录内容）的条目；不存在返回 null。 */
    Entry entry(String head, String path) {
        Out o = run(null, null, "ls-tree", "-l", head, "--", path);
        if (o.code != 0) return null;
        List<Entry> l = parse(o.text());
        return l.isEmpty() ? null : l.get(0);
    }

    /** 目录的直接子项（路径后面补斜杠让 ls-tree 列内容）；没有返回空表。 */
    List<Entry> children(String head, String dir) {
        String d = dir.endsWith("/") ? dir : dir + "/";
        Out o = run(null, null, "ls-tree", "-l", head, "--", d);
        return o.code == 0 ? parse(o.text()) : new ArrayList<Entry>();
    }

    private static List<Entry> parse(String text) {
        List<Entry> l = new ArrayList<Entry>();
        for (String line : text.split("\n")) {
            if (line.isEmpty()) continue;
            int tab = line.indexOf('\t');
            String[] f = line.substring(0, tab).trim().split("\\s+");
            String name = line.substring(tab + 1);
            long size = "-".equals(f[3]) ? -1 : Long.parseLong(f[3]);
            l.add(new Entry(f[1], f[2], size, name));
        }
        return l;
    }

    byte[] blob(String sha) {
        return ok(run(null, null, "cat-file", "blob", sha), "cat-file").out;
    }

    /** 分支上某文件的内容；不存在（或是目录）返回 null。 */
    byte[] file(String branch, String path) {
        String h = head(branch);
        if (h == null) return null;
        Entry e = entry(h, path);
        return e == null || !"blob".equals(e.type) ? null : blob(e.sha);
    }

    List<String> listFiles(String branch, String prefix) {
        List<String> l = new ArrayList<String>();
        String h = head(branch);
        if (h == null) return l;
        Out o = run(null, null, "ls-tree", "-r", "--name-only", h);
        if (o.code != 0) return l;
        for (String s : o.text().split("\n")) if (!s.isEmpty() && s.startsWith(prefix)) l.add(s);
        return l;
    }

    int commits(String branch) {
        Out o = run(null, null, "rev-list", "--count", "refs/heads/" + branch);
        return o.code == 0 ? Integer.parseInt(o.text()) : 0;
    }

    /** 分支上提交者名字等于（same=true）或不等于（same=false）name 的提交数。 */
    int commitsBy(String branch, String name, boolean same) {
        Out o = run(null, null, "log", "--format=%an", "refs/heads/" + branch);
        if (o.code != 0) return 0;
        int n = 0;
        for (String s : o.text().split("\n")) if (!s.isEmpty() && s.equals(name) == same) n++;
        return n;
    }

    // ------------------------------------------------------------------ 写

    /** 建一个只有空树的根提交的分支（已存在则什么都不做）。 */
    void createBranch(String name) {
        if (head(name) != null) return;
        String tree = ok(run(new byte[0], null, "mktree"), "mktree").text();
        String c = ok(run(null, authorEnv(), "commit-tree", tree, "-m", "init " + name), "commit-tree").text();
        ok(run(null, null, "update-ref", "refs/heads/" + name, c), "update-ref");
    }

    private static Map<String, String> authorEnv() {
        Map<String, String> m = new java.util.HashMap<String, String>();
        m.put("GIT_AUTHOR_NAME", AUTHOR);
        m.put("GIT_AUTHOR_EMAIL", "fake@localhost");
        m.put("GIT_COMMITTER_NAME", AUTHOR);
        m.put("GIT_COMMITTER_EMAIL", "fake@localhost");
        return m;
    }

    /**
     * 在 head 之上提交「path = data」，返回新提交；分支头在这期间被别人（助手 push）动过则返回 null（调用方回 409）。
     */
    String commit(String branch, String head, String path, byte[] data, String message) {
        File idx = new File(gitDir, "lab-index-" + System.nanoTime() + "-" + (++seq));
        Map<String, String> env = authorEnv();
        env.put("GIT_INDEX_FILE", idx.getPath());
        try {
            ok(run(null, env, "read-tree", head), "read-tree");
            String blob = ok(run(data, env, "hash-object", "-w", "--stdin"), "hash-object").text();
            ok(run(null, env, "update-index", "--add", "--cacheinfo", "100644," + blob + "," + path), "update-index");
            String tree = ok(run(null, env, "write-tree"), "write-tree").text();
            String c = ok(run(null, env, "commit-tree", tree, "-p", head, "-m", message), "commit-tree").text();
            Out u = run(null, null, "update-ref", "refs/heads/" + branch, c, head);
            return u.code == 0 ? c : null;
        } finally {
            if (idx.exists() && !idx.delete()) idx.deleteOnExit();
        }
    }
}
