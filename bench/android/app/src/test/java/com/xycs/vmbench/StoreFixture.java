package com.xycs.vmbench;

import static org.junit.Assert.fail;

import android.content.Context;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.Arrays;
import org.robolectric.RuntimeEnvironment;

/** 快照、备份、复制的单测共用：干净的 VmStore、假的 ext4 镜像、假的磁盘空间 */
final class StoreFixture {
  static final int LEN = 8 << 20;

  private StoreFixture() {}

  static File files() {
    return RuntimeEnvironment.getApplication().getFilesDir();
  }

  /** 相当于 App 被杀后重新打开：文件和设置都在，单例没了 */
  static VmStore reopen() throws Exception {
    for (Class<?> k : new Class<?>[] {VmEngine.class, VmStore.class}) {
      Field f = k.getDeclaredField("inst");
      f.setAccessible(true);
      f.set(null, null);
    }
    return VmStore.get(RuntimeEnvironment.getApplication());
  }

  static VmStore fresh() throws Exception {
    File[] fs = files().listFiles();
    if (fs != null) for (File f : fs) VmStore.deleteTree(f);
    RuntimeEnvironment.getApplication().getSharedPreferences(VmStore.PREFS, Context.MODE_PRIVATE).edit().clear().commit();
    space(100L << 30);
    return reopen();
  }

  /** 手机还剩这么多；文件按长度算占用 */
  static void space(long free) {
    VmStore.disk = new VmStore.Disk() {
      @Override long used(File f) { return f.length(); }
      @Override long free(File d) { return d.exists() ? free : 0; }  // 和真的一样：还没建的目录问不出来
    };
  }

  /** 假的 ext4：超级块 + 几处标记，其余是洞 */
  static void img(File f, int mark, boolean dirty) throws IOException {
    try (RandomAccessFile r = new RandomAccessFile(f, "rw")) {
      r.setLength(0);
      r.setLength(LEN);
      byte[] sb = new byte[0x68];
      sb[0x38] = 0x53;
      sb[0x39] = (byte) 0xef;
      sb[0x3a] = 1;
      sb[0x60] = (byte) (dirty ? 0x46 : 0x42);
      r.seek(1024);
      r.write(sb);
      byte[] d = new byte[70000];
      Arrays.fill(d, (byte) mark);
      r.seek(3 << 20);
      r.write(d);
      r.seek(LEN - 4096);
      r.write(mark);
    }
  }

  static int mark(File f) throws IOException {
    try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
      r.seek(3 << 20);
      return r.read();
    }
  }

  static byte[] all(File f) throws IOException {
    return Files.readAllBytes(f.toPath());
  }

  static void put(File f, byte... b) throws IOException {
    f.getParentFile().mkdirs();
    Files.write(f.toPath(), b);
  }

  /** 开过机的一台：/data 和 init_boot 都是 mark */
  static VmConfig vm(VmStore st, String name, int mark) throws IOException {
    VmConfig c = st.create(name);
    img(c.userdata(), mark, false);
    put(BootLoader.initBoot(c.dir), (byte) mark, (byte) mark);
    return c;
  }

  static SystemImport gsi(VmStore st, String info) throws IOException {
    SystemImport g = st.newGsiSlot();
    put(g.system(), (byte) 1);
    put(new File(g.dir, "INFO"), info.getBytes("UTF-8"));
    return g;
  }

  /** 走到第 n 步（1 起）时抛 e，模拟取消、写满 */
  static SparseFiles.Progress failAt(int n, IOException e) {
    int[] k = {0};
    return (d, a) -> {
      if (++k[0] >= n) throw e;
    };
  }

  interface Act {
    void run() throws Exception;
  }

  /** 必须抛 IOException，返回它的话 */
  static String why(Act a) throws Exception {
    try {
      a.run();
    } catch (IOException e) {
      return String.valueOf(e.getMessage());
    }
    fail("应该失败");
    return "";
  }

  static String ls(File d) {
    String[] l = d.list();
    if (l == null) return "";
    Arrays.sort(l);
    return String.join(" ", l);
  }
}
