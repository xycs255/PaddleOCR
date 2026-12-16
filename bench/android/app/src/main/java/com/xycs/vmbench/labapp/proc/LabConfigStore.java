package com.xycs.vmbench.labapp.proc;

import com.xycs.vmbench.lab.Canon;
import com.xycs.vmbench.lab.Json;
import com.xycs.vmbench.labapp.LabSettings;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 持久配置（noBackupFilesDir/lab/config.json）。不用 SharedPreferences（跨进程读写不可靠），UI 进程和 :lab 都经 :lab 的 Messenger 访问，
 * 所以只有 :lab 进程读写这个文件。损坏的文件、字段类型不对一律回到默认值。令牌和 K 不在这里。
 */
public final class LabConfigStore {
    public static final int MAX_KID = 99;

    private final File file;

    public LabConfigStore(File dir) {
        this.file = new File(dir, "config.json");
    }

    public synchronized LabSettings load() {
        LabSettings d = LabSettings.defaults();
        if (!file.isFile()) return d;
        try {
            long len = file.length();
            if (len <= 0 || len > 2048) return d;
            byte[] b = new byte[(int) len];
            FileInputStream in = new FileInputStream(file);
            try {
                int off = 0;
                while (off < b.length) {
                    int n = in.read(b, off, b.length - off);
                    if (n < 0) return d;
                    off += n;
                }
            } finally {
                in.close();
            }
            Map<String, Object> m = Json.parseObject(b, 2048);
            return new LabSettings(str(m, "o"), str(m, "r"), str(m, "c"), str(m, "s"), str(m, "k"),
                    bool(m, "h"), bool(m, "t"), bool(m, "p"), bool(m, "g"));
        } catch (IOException | RuntimeException e) {
            return d;
        }
    }

    private static String str(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (!(v instanceof String)) throw new IllegalArgumentException("shape");
        return (String) v;
    }

    private static boolean bool(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (!(v instanceof Boolean)) throw new IllegalArgumentException("shape");
        return ((Boolean) v).booleanValue();
    }

    /**
     * 保存。owner 与 repo 都还是空的（还没配置）允许存，其余按 {@link LabSettings#validate()} 校验；
     * 返回 null=已保存，否则 ASCII 错误码（没有写文件）。
     */
    public synchronized String save(LabSettings s) throws IOException {
        if (!(s.owner.isEmpty() && s.repo.isEmpty())) {
            String bad = s.validate();
            if (bad != null) return bad;
        } else {
            // 还没配置仓库：其余字段（分支、密钥编号、文字回传）照样要合格，免得存进脏数据
            String bad = s.withRepo("x", "x").validate();
            if (bad != null) return bad;
        }
        File dir = file.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) throw new IOException("mkdir");
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("o", s.owner);
        m.put("r", s.repo);
        m.put("c", s.cmdBranch);
        m.put("s", s.resBranch);
        m.put("k", s.kid);
        m.put("h", Boolean.valueOf(s.headlessBoot));
        m.put("t", Boolean.valueOf(s.textReturn));
        m.put("p", Boolean.valueOf(s.textPreviewed));
        m.put("g", Boolean.valueOf(s.allowGuestNet));
        File tmp = new File(file.getPath() + ".tmp");
        FileOutputStream out = new FileOutputStream(tmp);
        try {
            out.write(Canon.canonical(m));
            out.flush();
        } finally {
            out.close();
        }
        if (!tmp.renameTo(file)) {
            tmp.delete();
            throw new IOException("rename");
        }
        return null;
    }

    /** 下一个 kid（k1..k99）；已经是 k99 返回 null（要先清除全部密钥材料才能重新开始）。 */
    public static String nextKid(String kid) {
        if (kid == null || !kid.matches("k[0-9]{1,2}")) return null;
        int n = Integer.parseInt(kid.substring(1));
        return n >= MAX_KID ? null : "k" + (n + 1);
    }

    public synchronized void clear() {
        file.delete();
        new File(file.getPath() + ".tmp").delete();
    }
}
