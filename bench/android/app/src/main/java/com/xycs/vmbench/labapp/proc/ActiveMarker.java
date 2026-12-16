package com.xycs.vmbench.labapp.proc;

import com.xycs.vmbench.lab.Canon;
import com.xycs.vmbench.lab.Json;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 「会话开着」的标记文件（noBackupFilesDir/lab/active.json）：会话开始写、收尾删。
 * 新进程起来时如果标记还在而且 pid 不是自己，说明上一个 :lab 进程是被杀掉的（process_died）。
 * 里面只有会话 id 前 4 位、墙钟秒和 pid，没有任何密钥。
 */
public final class ActiveMarker {
    public static final class Marker {
        public final String session4;
        public final long wallSec;
        public final int pid;

        Marker(String session4, long wallSec, int pid) {
            this.session4 = session4;
            this.wallSec = wallSec;
            this.pid = pid;
        }
    }

    private final File file;

    public ActiveMarker(File dir) {
        this.file = new File(dir, "active.json");
    }

    public synchronized void write(String sessionId, long wallSec, int pid) throws IOException {
        File dir = file.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) throw new IOException("mkdir");
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        String s4 = sessionId == null ? "" : sessionId.length() > 4 ? sessionId.substring(0, 4) : sessionId;
        m.put("s", s4);
        m.put("t", Integer.valueOf((int) Math.min(Integer.MAX_VALUE, wallSec)));
        m.put("p", Integer.valueOf(pid));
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
    }

    public synchronized void clear() {
        file.delete();
        new File(file.getPath() + ".tmp").delete();
    }

    /** 标记存在且能读懂就返回；坏文件当作没有（并删掉）。 */
    public synchronized Marker read() {
        if (!file.isFile()) return null;
        try {
            byte[] b = new byte[(int) Math.min(file.length(), 512)];
            FileInputStream in = new FileInputStream(file);
            try {
                int off = 0;
                while (off < b.length) {
                    int n = in.read(b, off, b.length - off);
                    if (n < 0) break;
                    off += n;
                }
                if (off != b.length) throw new IOException("short");
            } finally {
                in.close();
            }
            Map<String, Object> m = Json.parseObject(b, 512);
            Object s = m.get("s"), t = m.get("t"), p = m.get("p");
            if (!(s instanceof String) || !(t instanceof Integer) || !(p instanceof Integer)) throw new IOException("shape");
            return new Marker((String) s, ((Integer) t).longValue(), ((Integer) p).intValue());
        } catch (IOException | RuntimeException e) {
            file.delete();
            return null;
        }
    }
}
