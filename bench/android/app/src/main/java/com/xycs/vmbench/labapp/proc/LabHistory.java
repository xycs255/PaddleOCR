package com.xycs.vmbench.labapp.proc;

import com.xycs.vmbench.lab.Canon;
import com.xycs.vmbench.lab.Json;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 历史记录（noBackupFilesDir/lab/history.jsonl，每行一个 JSON）：只存动作名、状态、码、耗时和结果首行（≤120 字符、纯 ASCII），
 * 不存参数原文，也不存任何令牌 / K。超过 200 行或 2 MB 就丢最旧的。只有 :lab 进程写。
 */
public final class LabHistory {
    public static final int MAX_LINES = 200, FIRST_MAX = 120;
    public static final long MAX_BYTES = 2L * 1024 * 1024;
    private static final int MAX_LINE_BYTES = 600;

    public static final class Row {
        public final long wallSec;
        public final String session, action, state, code, first;
        public final int ms;

        public Row(long wallSec, String session, String action, String state, String code, int ms, String first) {
            this.wallSec = wallSec;
            this.session = ascii(session, 12);
            this.action = ascii(action, 32);
            this.state = ascii(state, 16);
            this.code = ascii(code, 32);
            this.ms = ms;
            this.first = ascii(first, FIRST_MAX);
        }
    }

    private final File file;
    private final long maxBytes;
    private final int maxLines;
    private int lines = -1;

    public LabHistory(File dir) {
        this(dir, MAX_LINES, MAX_BYTES);
    }

    LabHistory(File dir, int maxLines, long maxBytes) {
        this.file = new File(dir, "history.jsonl");
        this.maxLines = maxLines;
        this.maxBytes = maxBytes;
    }

    /** 只留可打印 ASCII，其余换成 ?；去掉两端空白；限长。 */
    static String ascii(String s, int max) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length() && b.length() < max; i++) {
            char c = s.charAt(i);
            b.append(c >= 0x20 && c <= 0x7e ? c : '?');
        }
        return b.toString().trim();
    }

    private static byte[] encode(Row r) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("t", Integer.valueOf((int) Math.min(Integer.MAX_VALUE, Math.max(0, r.wallSec))));
        m.put("s", r.session);
        m.put("a", r.action);
        m.put("st", r.state);
        m.put("c", r.code);
        m.put("ms", Integer.valueOf(r.ms));
        m.put("f", r.first);
        return Canon.canonical(m);
    }

    private static Row decode(byte[] line) {
        try {
            Map<String, Object> m = Json.parseObject(line, MAX_LINE_BYTES);
            Object t = m.get("t"), s = m.get("s"), a = m.get("a"), st = m.get("st"), c = m.get("c"), ms = m.get("ms"), f = m.get("f");
            if (!(t instanceof Integer) || !(s instanceof String) || !(a instanceof String) || !(st instanceof String)
                    || !(c instanceof String) || !(ms instanceof Integer) || !(f instanceof String)) return null;
            return new Row(((Integer) t).longValue(), (String) s, (String) a, (String) st, (String) c, ((Integer) ms).intValue(), (String) f);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private List<byte[]> readLines() throws IOException {
        List<byte[]> out = new ArrayList<byte[]>();
        if (!file.isFile()) return out;
        ByteArrayOutputStream cur = new ByteArrayOutputStream();
        FileInputStream in = new FileInputStream(file);
        try {
            byte[] buf = new byte[8192];
            int n;
            boolean over = false;
            while ((n = in.read(buf)) > 0) {
                for (int i = 0; i < n; i++) {
                    if (buf[i] == '\n') {
                        if (!over && cur.size() > 0) out.add(cur.toByteArray());
                        cur.reset();
                        over = false;
                    } else if (cur.size() >= MAX_LINE_BYTES) {
                        over = true;
                    } else {
                        cur.write(buf[i]);
                    }
                }
            }
        } finally {
            in.close();
        }
        return out;
    }

    /** 追加一行；超限就整理。写失败（磁盘满等）抛 IOException，调用方忽略即可。 */
    public synchronized void append(Row r) throws IOException {
        File dir = file.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) throw new IOException("mkdir");
        if (lines < 0) lines = validRows().size();
        FileOutputStream out = new FileOutputStream(file, true);
        try {
            byte[] b = encode(r);
            byte[] w = new byte[b.length + 1];
            System.arraycopy(b, 0, w, 0, b.length);
            w[b.length] = '\n';
            out.write(w);
            out.flush();
        } finally {
            out.close();
        }
        lines++;
        if (lines > maxLines || file.length() > maxBytes) trim();
    }

    private List<Row> validRows() {
        List<Row> rows = new ArrayList<Row>();
        try {
            for (byte[] l : readLines()) {
                Row r = decode(l);
                if (r != null) rows.add(r);
            }
        } catch (IOException e) {
            // 读不了就当空的
        }
        return rows;
    }

    private void trim() throws IOException {
        List<Row> rows = validRows();
        int keep = Math.min(maxLines, rows.size());
        List<Row> kept = new ArrayList<Row>(rows.subList(rows.size() - keep, rows.size()));
        while (!kept.isEmpty()) {
            long size = 0;
            for (Row r : kept) size += encode(r).length + 1;
            if (size <= maxBytes) break;
            kept.remove(0);
        }
        File tmp = new File(file.getPath() + ".tmp");
        FileOutputStream out = new FileOutputStream(tmp);
        try {
            for (Row r : kept) {
                out.write(encode(r));
                out.write('\n');
            }
            out.flush();
        } finally {
            out.close();
        }
        if (!tmp.renameTo(file)) {
            tmp.delete();
            throw new IOException("rename");
        }
        lines = kept.size();
    }

    /** 最近 n 行（旧到新）；坏行跳过。 */
    public synchronized List<Row> recent(int n) {
        List<Row> rows = validRows();
        int from = Math.max(0, rows.size() - Math.max(0, n));
        return new ArrayList<Row>(rows.subList(from, rows.size()));
    }

    public synchronized void clear() {
        file.delete();
        new File(file.getPath() + ".tmp").delete();
        lines = 0;
    }

    /** history.list 动作的输出：每行「时间|动作|状态|码|耗时」，纯 ASCII。 */
    public static String formatLines(List<Row> rows) {
        StringBuilder b = new StringBuilder();
        for (Row r : rows) {
            b.append(r.wallSec).append('|').append(r.action).append('|').append(r.state).append('|').append(r.code).append('|').append(r.ms).append("ms\n");
        }
        return b.toString();
    }
}
