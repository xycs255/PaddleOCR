package com.xycs.vmbench;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * 一台虚拟手机的快照：vms/vmN/snaps/&lt;编号&gt;/{userdata.img, init_boot.img, parts.img, keys.bin, meta.json}。只在关机时能拍、能恢复。
 *
 * <p>拍：先写进 snaps/.tmp-编号/，都落盘了再改名。被杀了只留下 .tmp-，下次打开 App 清掉。
 *
 * <p>恢复：先把快照拷成 vmN/restore.tmp/ 并核对校验值，再写 restore.json（这一刻起算数），然后把两个镜像改名换上去、
 * 改 config.json、删 restore.json。写 restore.json 之前被杀 = 什么都没变；之后被杀 = 下次打开 App 接着换完，每一步重做都没关系。
 * 现在的 /data 要么改名成一个新快照，要么（用户选了丢掉）在新的已经完整落盘之后才被换掉。
 *
 * <p>只能在主进程里用：{@link #recover} 会清掉别的进程正在写的 .tmp-。
 */
final class SnapshotStore {
  private static final String DATA = "userdata.img", BOOT = "init_boot.img", META = "meta.json", TMP = "restore.tmp";
  /** 一起拍、一起换的。没有 keys.bin（{@link TeeKeys}）、parts.img（{@link Parts}）的快照恢复以后，这台也就没有它 */
  private static final String[] FILES = {DATA, BOOT, TeeKeys.FILE, TeeKeys.RESCUE, Parts.FILE};

  static final class Snap {
    File dir;
    /** system = stock 或 gsi:gN；info = 导入那个系统时记下的说明（系统删了重新导入以后靠它认） */
    String id, name, system, systemTitle, info, root;
    long created, len;
    /** 内容校验值，-1 = 没算过（恢复前保留下来的那种：只改名，没读过一遍） */
    long crcData = -1, crcBoot = -1, crcParts = -1;
    /** 是哪一把根密钥（{@link TeeKeys#id}）；没有是空的 */
    String keys = "";
    /** SparseFiles.ext4State */
    int fs;
    /** 用不了的原因；null = 看着没问题 */
    String broken;

    JSONObject json() throws IOException {
      try {
        return new JSONObject().put("v", 1).put("name", name).put("created", created).put("system", system)
            .put("systemTitle", systemTitle).put("info", info).put("root", root).put("len", len)
            .put("crcData", crcData).put("crcBoot", crcBoot).put("crcParts", crcParts).put("fs", fs).put("keys", keys.isEmpty() ? null : keys);
      } catch (JSONException e) {
        throw new IOException(e);
      }
    }

    static Snap of(File dir, JSONObject o) {
      Snap s = new Snap();
      s.dir = dir;
      s.id = dir.getName();
      s.name = o.optString("name", "快照");
      s.created = o.optLong("created");
      s.system = o.optString("system", VmConfig.STOCK);
      s.systemTitle = o.optString("systemTitle", "");
      s.info = o.optString("info", "");
      s.root = o.optString("root", VmConfig.ROOT_NONE);
      s.len = o.optLong("len", -1);
      s.crcData = o.optLong("crcData", -1);
      s.crcBoot = o.optLong("crcBoot", -1);
      s.crcParts = o.optLong("crcParts", -1);
      s.fs = o.optInt("fs", -1);
      s.keys = o.optString("keys");
      return s;
    }

    File data() {
      return new File(dir, DATA);
    }

    /** 实际占多大 */
    long used() {
      return VmStore.usedBytes(dir);
    }
  }

  private SnapshotStore() {}

  static File dir(VmConfig c) {
    return new File(c.dir, "snaps");
  }

  /** 新的在前。说明文件读不出来的也列出来（占着空间，要让人能删） */
  static List<Snap> list(VmConfig c) {
    List<Snap> l = new ArrayList<>();
    File[] ds = dir(c).listFiles();
    if (ds != null)
      for (File d : ds) {
        if (d.getName().startsWith(".") || !d.isDirectory()) continue;
        Snap s;
        try {
          s = Snap.of(d, read(new File(d, META)));
          if (!s.data().exists() || (s.len >= 0 && s.data().length() != s.len) || !s.keys.equals(TeeKeys.id(d))) s.broken = "文件不完整";
        } catch (IOException e) {
          s = Snap.of(d, new JSONObject());
          s.created = d.lastModified();
          s.broken = "说明文件坏了";
        }
        l.add(s);
      }
    Collections.sort(l, (a, b) -> Long.compare(b.created, a.created));
    return l;
  }

  /** 把 dir 里的镜像都拷一份要多少空间 */
  static long need(File dir) {
    long n = 0;
    for (String f : FILES) n += VmStore.usedBytes(new File(dir, f));
    return n;
  }

  /** 现在不能动这台磁盘的原因（查文件，不看引擎）：上次恢复没做完、虚拟机进程其实还在。null = 可以 */
  static String blocked(VmConfig c) {
    if (pending(c)) return "上次恢复快照没做完，先到「快照」页接着做完";
    if (SparseFiles.locked(c.userdata()) || SparseFiles.locked(BootLoader.initBoot(c.dir)) || SparseFiles.locked(Parts.file(c)))
      return "这台的磁盘还被虚拟机占着，等它停干净再试；一直这样就在手机设置里强行停止「灵卓」再打开";
    return null;
  }

  private static void check(VmConfig c) throws IOException {
    String why = blocked(c);
    if (why != null) throw new IOException(why);
  }

  static Snap take(VmStore st, VmConfig c, String name, SparseFiles.Progress pr) throws IOException {
    check(c);
    int fs = SparseFiles.ext4State(c.userdata());
    if (fs < 0) throw new IOException("这台还没开过机，没有东西可以存");
    VmStore.requireSpace(c.dir, need(c.dir));
    String id = newId(c);
    File tmp = new File(dir(c), ".tmp-" + id);
    if (!tmp.mkdirs()) throw new IOException("建不了目录 " + tmp.getName());
    try {
      Snap s = meta(st, c, name, fs);
      File ib = BootLoader.initBoot(c.dir);
      if (ib.exists()) s.crcBoot = SparseFiles.copy(ib, new File(tmp, BOOT), null);
      File ps = Parts.file(c);
      if (ps.exists()) s.crcParts = SparseFiles.copy(ps, new File(tmp, Parts.FILE), null);
      s.crcData = SparseFiles.copy(c.userdata(), new File(tmp, DATA), pr);
      TeeKeys.copy(c.dir, tmp);
      SparseFiles.writeAtomic(new File(tmp, META), bytes(s.json()));
      File d = new File(dir(c), id);
      SparseFiles.move(tmp, d);
      SparseFiles.syncDir(dir(c));
      return Snap.of(d, s.json());
    } catch (IOException | RuntimeException | Error e) {
      VmStore.deleteTree(tmp);
      throw e;
    }
  }

  private static Snap meta(VmStore st, VmConfig c, String name, int fs) {
    Snap s = new Snap();
    s.name = name;
    s.created = System.currentTimeMillis();
    s.system = c.system;
    s.info = st.infoOf(c);
    // 系统删掉以后也写得出原来的名字：恢复时要告诉用户重新导入哪一个
    s.systemTitle = c.isGsi() && !s.info.isEmpty() ? SystemImport.titleOf(s.info) : st.systemName(c);
    s.root = c.root;
    s.len = c.userdata().length();
    s.fs = fs;
    s.keys = TeeKeys.id(c.dir);
    return s;
  }

  private static synchronized String newId(VmConfig c) {
    long t = System.currentTimeMillis();
    while (new File(dir(c), "s" + t).exists() || new File(dir(c), ".tmp-s" + t).exists()) t++;
    return "s" + t;
  }

  /**
   * 恢复。keepName 不为空：现在的状态改名存成一个新快照（不用再拷一遍）。
   * consume = true：不拷，直接把这份快照换上去（空间不够时用），恢复完这份快照就没有了。
   */
  static void restore(VmStore st, VmConfig c, Snap s, String keepName, boolean consume, SparseFiles.Progress pr) throws IOException {
    check(c);
    if (s.broken != null) throw new IOException("这份快照用不了：" + s.broken);
    String system = st.findSystem(s.system, s.info);
    if (system == null) throw new IOException("这份快照用的系统已经删了，重新导入同一个系统才能恢复");
    if (!consume) VmStore.requireSpace(c.dir, need(s.dir));
    File tmp = new File(c.dir, TMP);
    VmStore.deleteTree(tmp);
    if (!tmp.mkdirs()) throw new IOException("建不了目录 " + tmp.getName());
    File src = consume ? s.dir : tmp;
    try {
      File boot = new File(s.dir, BOOT);
      long cb = !boot.exists() ? s.crcBoot : consume ? SparseFiles.crc(boot, null) : SparseFiles.copy(boot, new File(tmp, BOOT), null);
      if (!consume) TeeKeys.copy(s.dir, tmp);
      long cd = consume ? SparseFiles.crc(s.data(), pr) : SparseFiles.copy(s.data(), new File(tmp, DATA), pr);
      if ((s.crcData != -1 && cd != s.crcData) || (s.crcBoot != -1 && cb != s.crcBoot) || (s.crcBoot != -1 && !boot.exists())
          || SparseFiles.ext4State(new File(src, DATA)) < 0 || !s.keys.equals(TeeKeys.id(src)))
        throw new IOException("这份快照的文件坏了（校验不对），没有恢复；现在的数据没动");
      // 这几个小分区空着也能开机：坏了就不换上去，下次开机重建，不为它拦着恢复。旧快照里没有，也是这样
      File ps = new File(s.dir, Parts.FILE);
      if (ps.exists()) {
        long cp = consume ? SparseFiles.crc(ps, null) : SparseFiles.copy(ps, new File(tmp, Parts.FILE), null);
        if (s.crcParts != -1 && cp != s.crcParts) new File(src, Parts.FILE).delete();
      }
      JSONArray files = new JSONArray();
      for (String f : FILES) if (new File(src, f).exists()) files.put(f);
      JSONObject j = new JSONObject().put("v", 1).put("system", system).put("root", s.root).put("files", files)
          .put("src", consume ? s.id : "");
      if (st.isMaker(system) && !st.isMaker(c)) j.put("net", false);  // 和换系统时一样：厂商的系统默认不上网
      if (keepName != null && c.userdata().exists())
        j.put("keepId", newId(c)).put("keep", meta(st, c, keepName, SparseFiles.ext4State(c.userdata())).json());
      SparseFiles.writeAtomic(new File(tmp, "restore.json"), bytes(j));  // 备用的一份：万一下面那份坏了
      SparseFiles.syncDir(tmp);
      SparseFiles.writeAtomic(journal(c), bytes(j));
    } catch (JSONException e) {
      VmStore.deleteTree(tmp);
      throw new IOException(e);
    } catch (IOException | RuntimeException | Error e) {
      if (!pending(c)) VmStore.deleteTree(tmp);
      throw e;
    }
    finish(c);
  }

  private static File journal(VmConfig c) {
    return new File(c.dir, "restore.json");
  }

  /** 恢复做到一半（已经算数、还没换完）。这时不能开机，也不能动磁盘 */
  static boolean pending(VmConfig c) {
    return journal(c).exists();
  }

  /** restore.json 已经写好以后的活：每一步做过了就跳过，所以中途断了重做一遍就行 */
  static synchronized void finish(VmConfig c) throws IOException {
    File jf = journal(c), tmp = new File(c.dir, TMP);
    JSONObject j;
    try {
      j = read(jf);
    } catch (IOException e) {
      File bak = new File(tmp, "restore.json");
      if (!bak.exists()) throw e;
      j = read(bak);
    }
    String from = j.optString("src", ""), keepId = j.optString("keepId", ""), has = String.valueOf(j.optJSONArray("files"));
    File src = from.isEmpty() ? tmp : new File(dir(c), new File(from).getName());
    File keepTmp = new File(dir(c), ".keep-" + keepId), keep = new File(dir(c), keepId);
    boolean doKeep = !keepId.isEmpty() && !keep.exists();
    if (doKeep && !keepTmp.isDirectory() && !keepTmp.mkdirs()) throw new IOException("建不了目录 " + keepTmp.getName());
    for (String f : FILES) {
      File neu = new File(src, f), live = new File(c.dir, f), kept = new File(keepTmp, f);
      boolean in = has.contains("\"" + f + "\"");
      if (in && !neu.exists()) {  // 上一次已经换上去了
        if (!live.exists()) throw new IOException("恢复用的 " + f + " 不见了");
        continue;
      }
      if (live.exists() && doKeep && !kept.exists()) SparseFiles.move(live, kept);
      if (in) SparseFiles.move(neu, live);
      else if (live.exists() && !live.delete()) throw new IOException("删不掉 " + f);  // 快照里没有的：init_boot 开机时按 Root 重新准备，parts.img 开机时建空的
    }
    SparseFiles.syncDir(c.dir);
    if (doKeep) {
      SparseFiles.writeAtomic(new File(keepTmp, META), bytes(j.optJSONObject("keep")));
      SparseFiles.move(keepTmp, keep);
      SparseFiles.syncDir(dir(c));
    }
    c.applyNext();  // 要在前面：上网跟着快照走，不能再被以前改的盖掉
    String was = String.valueOf(c.system);
    c.system = j.optString("system", c.system);
    c.root = j.optString("root", c.root);
    c.net = j.optBoolean("net", c.net);
    if (c.ident != null) c.ident.olderData();  // 编号不跟着快照走，和真手机一样
    if (c.wifi != null) {
      WifiSet w = c.wifi.copy();
      w.olderData();
      if (!was.equals(String.valueOf(c.system))) w.again();  // 以前没连上的是另一个系统
      c.wifi = w;
    }
    c.saveOrThrow();
    SparseFiles.syncDir(c.dir);
    if (!from.isEmpty()) VmStore.deleteTree(src);  // 只剩 meta.json 了
    BootDoctor.Memory.forget(c.dir);
    new File(c.dir, GpuGuard.REACHED).delete();
    TeeKeys.dataChanged(c.dir);
    VmStore.adaptData(c.dir, c.dir);
    if (!jf.delete()) throw new IOException("删不掉 restore.json");
    SparseFiles.syncDir(c.dir);
    VmStore.deleteTree(tmp);
  }

  /** 打开 App 时（主进程、还没有任何后台活）对每台调一次：接着换完，清掉半成品 */
  static void recover(VmConfig c) {
    if (pending(c)) {
      try {
        finish(c);
      } catch (IOException e) {
        return;  // 什么都不清；cannotStart() 用 pending() 拦住开机，「快照」页能接着做
      }
    }
    VmStore.deleteTree(new File(c.dir, TMP));
    File[] ds = dir(c).listFiles((d, n) -> n.startsWith("."));
    if (ds != null) for (File d : ds) if (!salvage(d)) VmStore.deleteTree(d);
  }

  /** .keep- 里是用户原来的 /data。正常不会在没有 restore.json 时剩下它；真剩下了也宁可多留一份快照，不删 */
  private static boolean salvage(File d) {
    if (!d.getName().startsWith(".keep-") || !new File(d, DATA).exists()) return false;
    return d.renameTo(new File(d.getParentFile(), d.getName().substring(6)));
  }

  static void rename(Snap s, String name) throws IOException {
    String old = s.name;
    s.name = name;
    try {
      SparseFiles.writeAtomic(new File(s.dir, META), bytes(s.json()));
    } catch (IOException e) {
      s.name = old;
      throw e;
    }
  }

  /** 先改成 .del- 再删：删一半被杀不会留下缺文件的快照 */
  static void delete(Snap s) throws IOException {
    File d = new File(s.dir.getParentFile(), ".del-" + s.id);
    SparseFiles.move(s.dir, d);
    VmStore.deleteTree(d);
  }

  static byte[] bytes(JSONObject o) {
    return o.toString().getBytes(StandardCharsets.UTF_8);
  }

  static JSONObject read(File f) throws IOException {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    try (FileInputStream in = new FileInputStream(f)) {
      byte[] b = new byte[8192];
      int n;
      while ((n = in.read(b)) > 0 && o.size() < (1 << 20)) o.write(b, 0, n);
    }
    try {
      return new JSONObject(new String(o.toByteArray(), StandardCharsets.UTF_8));
    } catch (JSONException e) {
      throw new IOException(f.getName() + " 坏了");
    }
  }
}
