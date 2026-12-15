package com.xycs.vmbench.lab;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 文件版登记库（追加写，每行 "id nonce expires added"，纯 ASCII）。
 * - 受理前先把行追加并 fsync，成功才算登记；任何 IO 错误向上抛，调用方据此拒绝执行；
 * - 启动时读回；坏行/半行（崩溃时写到一半）忽略，并立刻整理重写（临时文件 + 原子改名）；
 * - 保留最近 2000 条且不超过 7 天（按登记时间）；超过上限再整理一次，整理失败不影响已登记的内容。
 * 命令最长 15 分钟有效、会话最长 60 分钟，被挤出库的 id 早已过期，不会因此被重放。
 */
public final class FileReplayLedger implements ReplayLedger {
    public static final int MAX_ENTRIES = 2000;
    public static final long KEEP_SEC = 7L * 24 * 3600;
    private static final int COMPACT_SLACK = 200;

    private static final class Entry {
        final String nonce;
        final long expires, added;

        Entry(String nonce, long expires, long added) {
            this.nonce = nonce;
            this.expires = expires;
            this.added = added;
        }
    }

    private final File file;
    private final Map<String, Entry> byId = new LinkedHashMap<String, Entry>();
    private final Map<String, String> byNonce = new HashMap<String, String>();
    private int lines;
    /** 读账本时出了 IO 错误：内存里只有半份，既不能拿它整理覆盖原文件，也不能当完整账本用——之后的 admit 一律抛 IOException（调用方拒绝执行）。 */
    private boolean unreadable;
    /** 上一次追加可能只写了半行（没有换行）：下一次追加前先整理重写，免得新行粘在半行后面。 */
    private boolean tainted;

    /** nowSec 只用来在启动时丢掉超过 7 天的旧条目。 */
    public FileReplayLedger(File file, long nowSec) {
        this.file = file;
        load(nowSec);
    }

    private static boolean token(String s) {
        if (s.isEmpty() || s.length() > 64) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c >= 0x7f) return false;
        }
        return true;
    }

    private void load(long nowSec) {
        boolean dirty = false;
        if (file.isFile()) {
            try {
                BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.ISO_8859_1));
                try {
                    String ln;
                    while ((ln = r.readLine()) != null) {
                        lines++;
                        String[] t = ln.split(" ", -1);
                        long exp, added;
                        if (t.length != 4 || !token(t[0]) || !token(t[1])) { dirty = true; continue; }
                        try {
                            exp = Long.parseLong(t[2]);
                            added = Long.parseLong(t[3]);
                        } catch (NumberFormatException e) { dirty = true; continue; }
                        put(t[0], t[1], exp, added);
                    }
                } finally {
                    r.close();
                }
            } catch (IOException e) {
                unreadable = true;
            }
        }
        rebuildNonces();
        if (unreadable) return;
        if (prune(nowSec) || dirty) {
            try {
                compact();
            } catch (IOException e) {
                // 目录不可写：不影响读到的内容；之后 admit 的追加会失败并抛出，调用方会拒绝执行
            }
        }
    }

    private void put(String id, String nonce, long exp, long added) {
        byId.remove(id);
        byId.put(id, new Entry(nonce, exp, added));
        if (!"-".equals(nonce)) byNonce.put(nonce, id);
    }

    /** 丢掉超龄和超量的条目（迭代顺序 = 登记顺序，最旧在前），返回是否丢了东西。 */
    private boolean prune(long nowSec) {
        boolean cut = false;
        Iterator<Map.Entry<String, Entry>> it = byId.entrySet().iterator();
        while (it.hasNext()) {
            Entry e = it.next().getValue();
            if (byId.size() > MAX_ENTRIES || nowSec - e.added > KEEP_SEC) {
                it.remove();
                cut = true;
            } else {
                break;
            }
        }
        if (cut) rebuildNonces();
        return cut;
    }

    private void rebuildNonces() {
        byNonce.clear();
        for (Map.Entry<String, Entry> e : byId.entrySet()) {
            if (!"-".equals(e.getValue().nonce)) byNonce.put(e.getValue().nonce, e.getKey());
        }
    }

    private void compact() throws IOException {
        File tmp = new File(file.getPath() + ".tmp");
        FileOutputStream o = new FileOutputStream(tmp);
        try {
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, Entry> e : byId.entrySet()) sb.append(line(e.getKey(), e.getValue()));
            o.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
            o.getFD().sync();
        } finally {
            o.close();
        }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        lines = byId.size();
    }

    private static String line(String id, Entry e) {
        return id + " " + e.nonce + " " + e.expires + " " + e.added + "\n";
    }

    @Override
    public synchronized Admit admit(String id, String nonce, long expires, long nowSec) throws IOException {
        if (unreadable) throw new IOException("账本读取失败，不能登记");
        if (!token(id) || !token(nonce)) throw new IOException("id/nonce 格式不能登记");
        if (byId.containsKey(id)) return Admit.DUP_ID;
        boolean dupNonce = !"-".equals(nonce) && byNonce.containsKey(nonce);
        String storeNonce = dupNonce ? "-" : nonce;       // 重复的 nonce 不再登记，只把这个 id 标成已终结
        Entry e = new Entry(storeNonce, expires, nowSec);
        if (tainted) {
            compact();                    // 失败就抛：宁可拒绝执行，也不在半行后面追加
            tainted = false;
        }
        try {
            FileOutputStream o = new FileOutputStream(file, true);
            try {
                o.write(line(id, e).getBytes(StandardCharsets.US_ASCII));
                o.getFD().sync();
            } finally {
                o.close();
            }
        } catch (IOException ex) {
            tainted = true;
            throw ex;
        }
        lines++;
        put(id, storeNonce, expires, nowSec);
        if (lines > MAX_ENTRIES + COMPACT_SLACK) {
            prune(nowSec);
            try {
                compact();
            } catch (IOException ex) {
                // 整理失败：内容仍然完整，下次再试
            }
        }
        return dupNonce ? Admit.DUP_NONCE : Admit.NEW;
    }

    @Override
    public synchronized boolean knowsId(String id) {
        return byId.containsKey(id);
    }

    @Override
    public synchronized int size() {
        return byId.size();
    }
}
