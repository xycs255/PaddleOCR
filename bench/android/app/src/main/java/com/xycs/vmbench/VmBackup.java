package com.xycs.vmbench;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * 备份文件（.vmbak.zip）：普通 zip，顺着写、顺着读（系统文件选择器给的流不能回头）。依次是 vmbackup.json、init_boot.img、
 * userdata.simg（安卓稀疏镜像，电脑上 simg2img 能解）、end。每一项 zip 自带 CRC32；没有 end = 文件不完整。
 * /data 没有加密；有自己密钥的那台（{@link TeeKeys}）把密钥用密码包着写在头里，这种是第 2 版，别的还是第 1 版，旧的 App 也能读。
 * 底层分区（{@link Parts}）不带：里面没有用户的东西，导入以后第一次开机建空的就行；带了的话旧版 App 就打不开这份备份了。
 */
final class VmBackup {
  static final String MAGIC = "vmbench-backup", SUFFIX = ".vmbak.zip";
  private static final String HEAD = "vmbackup.json", BOOT = "init_boot.img", DATA = "userdata.simg", END = "end";
  private static final long MAX_DATA = 64L << 30;

  private VmBackup() {}

  /** 备份用的 GSI 这台手机上没有。message 里不带名字（会进日志），名字单独给界面用 */
  static final class NeedSystem extends IOException {
    final String title;

    NeedSystem(String title) {
      super("这个备份用的系统还没导入");
      this.title = title;
    }
  }

  /** 备份里的密钥要密码才打得开。在写 /data 之前抛，问到了再从头读一遍 */
  static final class NeedPass extends IOException {
    /** 给过一个，不对 */
    final boolean wrong;

    NeedPass(boolean wrong) {
      super(wrong ? "备份的密码不对" : "这个备份要密码");
      this.wrong = wrong;
    }
  }

  /** 忘了密码：应用、照片照样导入，锁屏密码和存着的密钥开机时清掉。用户不可能输入它（有换行） */
  static final String FORGOT = "\n";

  /** 备份里的头：这台叫什么、用什么系统、硬件设置 */
  static final class Head {
    private JSONObject o;
    boolean gsi;
    String name, systemInfo;
    /** used = 解出来大约写多少；dataLen = /data 镜像的长度 */
    long used, dataLen;

    String systemTitle() {
      String t = SystemImport.titleOf(systemInfo);
      return t.isEmpty() ? "导入的系统" : t.length() > 60 ? t.substring(0, 60) + "…" : t;
    }

    /** 把设置填进新的一台：换了手机，核数、内存夹到这台手机的范围里；不认识的值用默认的 */
    void fill(VmConfig c, int maxCpus, long totalRamMb) {
      c.cpus = Math.max(1, Math.min(o.optInt("cpus", 4), maxCpus));
      int m = o.optInt("memMb", 0);
      c.memMb = m >= 1024 && m <= totalRamMb - 2048 ? m : 0;  // 放不下就用「自动」
      int r = o.optInt("res", VmStore.RES_FOLLOW);
      c.res = r >= 0 && r < VmStore.RES_COUNT ? r : VmStore.RES_FOLLOW;
      int d = o.optInt("dpi", 0);
      c.dpi = d >= 120 && d <= 640 ? d : 0;
      String k = o.optString("root", VmConfig.ROOT_NONE);
      c.root = Arrays.asList(VmConfig.ROOT_OFFICIAL, VmConfig.ROOT_NOVA).contains(k) ? k : VmConfig.ROOT_NONE;
      c.net = o.optBoolean("net", true);
      c.autoEnter = o.optBoolean("autoEnter", true);
    }

    /** 厂商系统自己试学到的改动，原文；没有是 null。谁都能改，用之前要经 {@link com.xycs.vmbench.rom.RomAdapt#of} */
    String adapt() {
      JSONObject a = o.optJSONObject("adapt");
      return a == null ? null : a.toString();
    }

    /** 把密钥放进 dst：手机的 Keystore 重新包一份。备份里没有密钥就什么都不做 */
    void keys(File dst, String pass) throws IOException {
      JSONObject t = o.optJSONObject("tee");
      if (t == null) return;
      if (pass == null) throw new NeedPass(false);
      if (pass.equals(FORGOT)) {
        TeeKeys.startOver(dst);
        return;
      }
      TeeKeys.Keys k = TeeKeys.unpack(t, pass);
      if (k == null) throw new NeedPass(true);
      if (t.optBoolean("rescue")) SparseFiles.writeAtomic(new File(dst, TeeKeys.RESCUE), k.id().getBytes(StandardCharsets.US_ASCII));
      TeeKeys.save(dst, k);
    }

    /** Wi-Fi 的名字这些；旧备份里没有，返回 null。读的时候每一项都重新查过 */
    WifiSet wifi() {
      JSONObject w = o.optJSONObject("wifi");
      return w == null ? null : WifiSet.load(w);
    }

    /** 手机信息；旧备份里没有，返回 null。备份谁都能改，读的时候每一项都重新查过 */
    Identity ident() {
      JSONObject i = o.optJSONObject("ident");
      if (i == null) return null;
      Identity x = Identity.load(i, "");
      return x.get(Identity.Field.SERIAL).equals(Identity.oldSerial("")) ? null : x;  // 序列号没有或者坏了：整套换新的
    }
  }

  interface Accept {
    /** 读到头了，还没写 /data：不想要就抛异常（空间不够、对应的 GSI 没导入） */
    void check(Head h) throws IOException;
  }

  /** 现在的状态：live 是虚拟机目录；或者某个快照（snap 不为空），那就用快照自己的系统和 Root */
  static void write(VmStore st, VmConfig c, SnapshotStore.Snap snap, OutputStream raw, SparseFiles.Progress pr) throws IOException {
    write(st, c, snap, null, raw, pr);
  }

  /** 导出这台（或者这份快照）要不要先设密码 */
  static boolean wantsPass(VmConfig c, SnapshotStore.Snap snap) {
    return TeeKeys.has(snap == null ? c.dir : snap.dir);
  }

  /** pass：有自己密钥的一定要给 */
  static void write(VmStore st, VmConfig c, SnapshotStore.Snap snap, String pass, OutputStream raw, SparseFiles.Progress pr) throws IOException {
    c = c.after();  // 开着时也能导出快照：硬件写用户看到的那些
    File src = c.dir;
    String system = c.system, info, root = c.root;
    boolean net = c.net;
    if (snap != null) {
      if (snap.broken != null) throw new IOException("这份快照用不了：" + snap.broken);
      src = snap.dir;
      system = snap.system;
      info = snap.info;
      root = snap.root;
      String now = st.findSystem(system, info);
      if (now != null && st.isMaker(now) && !st.isMaker(c)) net = false;  // 上网是给现在这个系统开的，不是给快照里的厂商系统
    } else {
      String why = SnapshotStore.blocked(c);
      if (why != null) throw new IOException(why);
      info = st.infoOf(c);
    }
    boolean gsi = system.startsWith("gsi");
    if (gsi && info.isEmpty()) throw new IOException("它用的导入系统已经删了，导出来也没法恢复；先重新导入那个系统");
    File ud = new File(src, "userdata.img"), ib = new File(src, BOOT);
    if (SparseFiles.ext4State(ud) < 0) throw new IOException("还没开过机，没有东西可以导出");
    if (ib.length() > BootLoader.INIT_BOOT_BYTES)
      throw new IOException(snap != null ? "这份快照的 init_boot 太大，备份装不下；先恢复这份快照，到 Root 页修补一次，再导出这台"
          : "这台的 init_boot 太大，备份装不下；先到 Root 页修补一次或还原原版，再导出");
    JSONObject tee = null;
    if (TeeKeys.has(src)) {
      if (pass == null || pass.length() < TeeKeys.PASS_MIN) throw new IOException("密码至少 " + TeeKeys.PASS_MIN + " 位");
      tee = TeeKeys.pack(TeeKeys.load(src), pass);
    }
    ZipOutputStream z = new ZipOutputStream(new BufferedOutputStream(raw, 1 << 18));
    z.setLevel(Deflater.BEST_SPEED);
    try {
      JSONObject o = new JSONObject();
      o.put("type", MAGIC).put("v", tee == null ? 1 : 2).put("name", c.name).put("system", gsi ? "gsi" : VmConfig.STOCK).put("systemInfo", info)
          .put("root", root).put("cpus", c.cpus).put("memMb", c.memMb).put("res", c.res).put("dpi", c.dpi).put("net", net)
          .put("autoEnter", c.autoEnter).put("created", System.currentTimeMillis())
          .put("dataLen", ud.length()).put("used", SparseFiles.dataBytes(ud));
      // 改动不在 /data 里，不带的话新的一台可能开不到桌面。快照的系统不是现在这个时，读回来对不上指纹，不会用
      File af = new File(c.dir, com.xycs.vmbench.rom.RomAdapt.FILE);
      if (tee != null) o.put("tee", TeeKeys.rescuing(src) ? tee.put("rescue", true) : tee);
      String ad = !gsi || !af.exists() || af.length() > 1 << 20 ? null : com.xycs.vmbench.rom.RomAdapt.backup(new String(java.nio.file.Files.readAllBytes(af.toPath()), StandardCharsets.UTF_8));
      if (ad != null) o.put("adapt", new JSONObject(ad));
      if (c.ident != null) {
        Identity id = c.ident.forCopy();
        if (snap != null) id.olderData();
        o.put("ident", id.json());
      }
      if (c.wifi != null) {
        WifiSet w = c.wifi.copy();
        if (snap != null) w.olderData();
        o.put("wifi", w.json());
      }
      z.putNextEntry(new ZipEntry(HEAD));
      z.write(SnapshotStore.bytes(o));
    } catch (JSONException e) {
      throw new IOException(e);
    }
    z.closeEntry();
    if (ib.exists()) {
      z.putNextEntry(new ZipEntry(BOOT));
      byte[] b = new byte[1 << 16];
      try (InputStream in = new FileInputStream(ib)) {
        int n;
        while ((n = in.read(b)) > 0) z.write(b, 0, n);
      }
      z.closeEntry();
    }
    z.putNextEntry(new ZipEntry(DATA));
    SparseFiles.writeSimg(ud, z, pr);
    z.closeEntry();
    z.putNextEntry(new ZipEntry(END));
    z.write('1');
    z.closeEntry();
    z.finish();
    z.flush();
  }

  /**
   * 读进 dst（一个空目录，写成 userdata.img 和 init_boot.img）。任何一步不对都抛异常，由调用方删掉 dst。
   * dst = null：只从头读到尾核对一遍（导出完检查用），什么都不写。
   */
  static Head read(InputStream raw, File dst, Accept ok, SparseFiles.Progress pr) throws IOException {
    ZipInputStream z = new ZipInputStream(new BufferedInputStream(raw, 1 << 18));
    Head h = null;
    boolean boot = false, data = false;
    try {
      ZipEntry e;
      while ((e = z.getNextEntry()) != null) {
        String n = e.getName();
        if (h == null) {
          if (!n.equals(HEAD)) break;
          h = head(z);
          if (ok != null) ok.check(h);
        } else if (n.equals(BOOT) && !boot && !data) {
          boot = true;
          readBoot(z, dst);
        } else if (n.equals(DATA) && !data) {
          data = true;
          readData(z, dst, h, pr);
        } else if (n.equals(END) && data) {
          z.closeEntry();
          return h;
        } else {
          break;
        }
        z.closeEntry();  // 读完剩下的并校验 CRC
      }
    } catch (java.util.zip.ZipException | java.io.EOFException | IllegalArgumentException e) {  // 条目名是乱码时抛 IllegalArgumentException
      throw new IOException(h == null ? "不是灵卓的备份文件" : "备份文件坏了或者不完整");
    }
    throw new IOException(h == null ? "不是灵卓的备份文件" : "备份文件不完整");
  }

  private static void readBoot(InputStream z, File dst) throws IOException {
    byte[] b = new byte[1 << 16];
    long sum = 0;
    int r;
    try (FileOutputStream o = dst == null ? null : new FileOutputStream(new File(dst, BOOT))) {
      while ((r = z.read(b)) > 0) {
        if ((sum += r) > BootLoader.INIT_BOOT_BYTES) throw new IOException("备份里的 init_boot 太大");
        if (o != null) o.write(b, 0, r);
      }
      if (o != null) o.getFD().sync();
    }
  }

  private static void readData(InputStream z, File dst, Head h, SparseFiles.Progress pr) throws IOException {
    InputStream in = new Counting(z, h.used, pr);
    if (dst == null) {
      byte[] b = new byte[1 << 16];
      while (in.read(b) > 0) { }
      return;
    }
    File f = new File(dst, "userdata.img");
    SystemImport.writeSparse(in, f, h.dataLen);
    if (f.length() != h.dataLen) throw new IOException("备份里 /data 的大小对不上");
    if (SparseFiles.ext4State(f) < 0) throw new IOException("备份里的 /data 不是 ext4");
    SparseFiles.syncFile(f);
  }

  private static Head head(InputStream in) throws IOException {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    byte[] b = new byte[4096];
    int n;
    while ((n = in.read(b)) > 0) {
      o.write(b, 0, n);
      if (o.size() > (1 << 16)) throw new IOException("不是灵卓的备份文件");
    }
    Head h = new Head();
    try {
      h.o = new JSONObject(new String(o.toByteArray(), StandardCharsets.UTF_8));
    } catch (JSONException ex) {
      throw new IOException("不是灵卓的备份文件");
    }
    if (!MAGIC.equals(h.o.optString("type"))) throw new IOException("不是灵卓的备份文件");
    if (h.o.optInt("v") > 2) throw new IOException("这个备份是更新的 App 导出的，先升级 App");
    h.gsi = !VmConfig.STOCK.equals(h.o.optString("system", VmConfig.STOCK));
    String name = h.o.optString("name", "").replaceAll("\\p{Cntrl}", "").trim();
    h.name = name.isEmpty() ? "虚拟手机" : name.length() > 24 ? name.substring(0, 24) : name;
    h.systemInfo = h.o.optString("systemInfo", "");
    h.dataLen = h.o.optLong("dataLen");
    if (h.dataLen <= 0 || h.dataLen > MAX_DATA) throw new IOException("备份里 /data 的大小不对");
    h.used = Math.max(0, Math.min(h.o.optLong("used"), h.dataLen));
    return h;
  }

  /** 导出的文件名：「灵卓-名字-20261223-1405.vmbak.zip」；名字里不能进文件名的字符换掉 */
  static String fileName(String vm) {
    String n = vm.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
    return "灵卓-" + (n.isEmpty() ? "虚拟手机" : n) + "-"
        + new java.text.SimpleDateFormat("yyyyMMdd-HHmm", Locale.ROOT).format(new java.util.Date()) + SUFFIX;
  }

  /** 按解出来的字节报进度（每 1 MB 一次），取消也在这里生效 */
  private static final class Counting extends FilterInputStream {
    private final long all;
    private final SparseFiles.Progress pr;
    private long done, last;

    Counting(InputStream in, long all, SparseFiles.Progress pr) {
      super(in);
      this.all = all;
      this.pr = pr;
    }

    @Override
    public int read() throws IOException {
      int r = super.read();
      if (r >= 0) count(1);
      return r;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      int r = super.read(b, off, len);
      if (r > 0) count(r);
      return r;
    }

    private void count(int n) throws IOException {
      done += n;
      if (pr != null && (done - last >= 1 << 20 || last == 0)) {
        last = done;
        pr.step(Math.min(done, all), all);
      }
    }
  }
}
