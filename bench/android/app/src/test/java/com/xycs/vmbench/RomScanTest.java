package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.net.Uri;
import android.os.CancellationSignal;
import android.os.Looper;
import android.os.OperationCanceledException;
import com.xycs.vmbench.rom.RomReport;
import com.xycs.vmbench.rom.RomSamples;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.function.BooleanSupplier;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

/** ROM 检查在 App 里的这一半：打开文件、不能随机读时先复制、取消、虚拟机开着时、和测速错开 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class RomScanTest {
  @Rule public TemporaryFolder dir = new TemporaryFolder();
  private VmEngine e;
  private RomScan s;
  private File ota;
  private final Uri uri = Uri.parse("content://cloud/1");

  /** 假的文件提供方 */
  private class Fake implements RomScan.Files {
    volatile long avail = 8000, size = -1;
    FileInputStream in;

    @Override
    public FileInputStream seek(Uri u, CancellationSignal c) throws IOException {
      return in;
    }

    @Override
    public InputStream stream(Uri u, CancellationSignal c) throws IOException {
      return new FileInputStream(ota);
    }

    @Override
    public String name(Uri u, CancellationSignal c) {
      return "张三的包.zip";
    }

    @Override
    public long size(Uri u, CancellationSignal c) {
      return size;
    }

    @Override
    public long avail() {
      return avail;
    }
  }

  @Before
  public void setUp() throws Exception {
    StoreFixture.fresh();
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    s = e.rom;
    ota = new File(dir.getRoot(), "zhangsan-phone.zip");
    Files.write(ota.toPath(), RomSamples.ota());
  }

  @After
  public void tearDown() throws Exception {
    s.cancel();
    until(() -> !s.busy());
    vm(null);
    VmStore.disk = new VmStore.Disk();
  }

  private void vm(Process p) throws Exception {
    Field f = VmEngine.class.getDeclaredField("vm");
    f.setAccessible(true);
    f.set(e, p);
  }

  private static final Process ON = new Process() {
    @Override public OutputStream getOutputStream() { return null; }
    @Override public InputStream getInputStream() { return null; }
    @Override public InputStream getErrorStream() { return null; }
    @Override public int waitFor() { return 0; }
    @Override public int exitValue() { return 0; }
    @Override public void destroy() {}
  };

  private static void until(BooleanSupplier ok) throws Exception {
    long end = System.nanoTime() + 60_000_000_000L;
    while (!ok.getAsBoolean()) {
      assertTrue("等太久", System.nanoTime() < end);
      Thread.sleep(5);
      Shadows.shadowOf(Looper.getMainLooper()).idle();
    }
  }

  private void finish() throws Exception {
    until(() -> !s.busy());
  }

  private int temps() {
    File[] f = RuntimeEnvironment.getApplication().getCacheDir().listFiles((d, n) -> n.startsWith("romcheck"));
    return f == null ? 0 : f.length;
  }

  @Test
  public void readsTheFileTheUserPicked() throws Exception {
    long at = ota.lastModified(), len = ota.length();
    assertFalse(e.working());
    assertNull(s.start(Uri.fromFile(ota)));
    assertTrue(e.working());  // 前台服务、唤醒锁跟着它
    assertTrue(VmService.running(RuntimeEnvironment.getApplication()).extras.getString("android.title").startsWith("正在检查兼容性"));
    assertEquals("正在查，等它做完", s.start(uri));
    finish();
    assertNull(s.error, s.error);
    assertEquals("PKX110", s.report.model);
    assertEquals("zhangsan-phone.zip", s.name);
    assertFalse(e.working());
    assertEquals(at, ota.lastModified());
    assertEquals(len, ota.length());
    // 文件名不进复制的文字、存下来的结果和日志
    String t = s.copyText(s.report);
    assertTrue(t, t.startsWith("==ROM 检查==") && t.contains("App 版本"));
    assertEquals(t, s.last());
    for (String l : e.lines()) assertFalse(l, l.contains("zhangsan"));
    assertFalse(t.contains("zhangsan"));
    assertTrue(e.lines().toString(), e.lines().stream().anyMatch(l -> l.startsWith("ROM 检查：没有结论")));
  }

  /** 真的管道：说清楚，同意了才复制；复制的那份不留下 */
  @Test
  public void pipeIsOfferedACopy() throws Exception {
    File fifo = new File(dir.getRoot(), "pipe");
    assertEquals(0, new ProcessBuilder("mkfifo", fifo.getPath()).start().waitFor());
    Fake f = new Fake() {
      @Override
      public FileInputStream seek(Uri u, CancellationSignal c) throws IOException {
        Thread w = new Thread(() -> {
          try (FileOutputStream o = new FileOutputStream(fifo)) {
            o.write(new byte[100]);
            Thread.sleep(300);
          } catch (Exception ignored) {
          }
        });
        w.setDaemon(true);
        w.start();
        return new FileInputStream(fifo);
      }
    };
    s.files = f;
    assertNull(s.start(uri));
    finish();
    assertNull(s.report);
    assertTrue(s.error, s.error.contains("存到手机里"));
    assertTrue(s.canCopy);
    assertEquals(0, temps());

    assertNull(s.copyFirst());
    finish();
    assertNull(s.error, s.error);
    assertEquals("PKX110", s.report.model);
    assertEquals(ota.length(), s.done);
    assertEquals(0, temps());
    assertFalse(s.canCopy);
  }

  @Test
  public void noDescriptorAtAll() throws Exception {
    Fake f = new Fake();
    s.files = f;
    s.start(uri);
    finish();
    assertTrue(s.canCopy);
    assertNotNull(s.error);
    s.files = new Fake() {
      @Override
      public FileInputStream seek(Uri u, CancellationSignal c) throws IOException {
        throw new FileNotFoundException("Not a whole file");
      }
    };
    s.start(uri);
    finish();
    assertTrue(s.canCopy);
    s.files = new Fake() {
      @Override
      public FileInputStream seek(Uri u, CancellationSignal c) {
        throw new SecurityException("no");
      }
    };
    s.start(uri);
    finish();
    assertFalse(s.canCopy);
    assertTrue(s.error, s.error.contains("重新选"));
    assertNotNull(s.copyFirst());
  }

  @Test
  public void badFilesSayWhy() throws Exception {
    Files.write(ota.toPath(), new byte[5000]);
    s.start(Uri.fromFile(ota));
    finish();
    assertTrue(s.error, s.error.contains("没有找到手机系统"));
    assertTrue(s.errorText, s.errorText.contains("没查成：" + s.error) && s.errorText.contains("开头 ") && s.errorText.contains("App 版本"));
    assertFalse(s.canCopy);
    assertNull(s.last());
  }

  @Test
  public void copyNeedsSpaceAndTheWholeFile() throws Exception {
    Fake f = new Fake();
    s.files = f;
    s.start(uri);
    finish();
    f.size = 5L << 30;
    StoreFixture.space(5L << 30);  // 还要给别的留 1 GB
    s.copyFirst();
    finish();
    assertTrue(s.error, s.error.contains("空间不够"));
    assertEquals(0, temps());
    StoreFixture.space(100L << 30);
    s.start(uri);
    finish();
    s.copyFirst();  // 说有 5 GB，只给了一点
    finish();
    assertTrue(s.error, s.error.contains("没有读全"));
    assertNull(s.report);
    assertEquals(0, temps());
    ota = new File(dir.getRoot(), "empty");
    assertTrue(ota.createNewFile());
    s.start(uri);
    finish();
    s.copyFirst();
    finish();
    assertTrue(s.error, s.error.contains("空的"));
  }

  /** 解到一半的、解好没要的，有没有留下 */
  private long staged() {
    long n = 0;
    java.util.ArrayDeque<File> q = new java.util.ArrayDeque<>();
    q.add(StoreFixture.files());
    while (!q.isEmpty()) {
      File[] l = q.remove().listFiles();
      if (l != null) for (File f : l) {
        if (f.isDirectory()) q.add(f);
        else if (f.getName().matches("(system|product|vendor|system_ext)\\.img|.*\\.pack|tmp.*")) n += f.length();
      }
    }
    return n;
  }

  private void imported() throws Exception {
    assertNull(e.romImport.start(s.report));
    until(() -> !e.romImport.active);
    assertNull(e.romImport.error, e.romImport.error);
    SystemImport g = e.store.gsis().get(0);
    assertEquals(e.romImport.doneId, g.id());
    String[] names = g.dir.list((d, n) -> !n.equals(com.xycs.vmbench.rom.HapFiles.FILE));
    java.util.Arrays.sort(names);
    assertEquals("[INFO, ROM, more, product.img, system.img, system_ext.img]", java.util.Arrays.toString(names));
    assertTrue("开机不用的放在一边", new File(g.dir, "more/vendor.img").isFile() && g.rom().keeps().equals("all"));
    for (String n : new String[] {"product", "system", "system_ext"})
      org.junit.Assert.assertArrayEquals(n, RomSamples.part(n), Files.readAllBytes(new File(g.dir, n + ".img").toPath()));
    assertFalse(g.info(), g.info().contains("zhangsan"));
  }

  /** 压缩着的线刷包：自己解开、查完、导入，不留多余的 */
  @Test
  public void compressedPackagesAreUnpackedFirst() throws Exception {
    Files.write(ota.toPath(), RomSamples.flashTgz());
    java.util.Set<RomScan.Phase> saw = new java.util.HashSet<>();
    assertNull(s.start(Uri.fromFile(ota)));
    until(() -> {
      saw.add(s.phase);
      return !s.busy();
    });
    assertNull(s.error, s.error);
    assertTrue(s.report.toText(), s.report.canImport());
    assertEquals("刷机包（super.img）", s.report.format);
    assertTrue(s.kept());
    assertEquals("解好的不用再占地方", 0, s.room(s.report.slot(), false));
    assertEquals("没导入以前看不到", 0, e.store.gsis().size());
    assertTrue(ota.delete());  // 原来的文件用不着了
    imported();
    assertFalse(s.kept());
    // 没有导入、选了别的：删掉
    Files.write(ota.toPath(), RomSamples.flashTgz());
    long before = staged();
    s.start(Uri.fromFile(ota));
    finish();
    assertTrue(staged() > before);
    s.drop();
    until(() -> staged() == before);
    // 能直接查的照旧不解
    Files.write(ota.toPath(), RomSamples.flashZip());
    s.start(Uri.fromFile(ota));
    finish();
    assertNull(s.error, s.error);
    assertFalse(s.kept());
    assertEquals(before, staged());
  }

  /** 解出来的那份名字认不出、后来才知道是 system：导入还要再写一份，空间要算上 */
  @Test
  public void aRenamedSystemNeedsRoomAgain() throws Exception {
    Files.write(ota.toPath(), RomSamples.gzSystem());
    assertNull(s.start(Uri.fromFile(ota)));
    finish();
    assertNull(s.error, s.error);
    assertTrue(s.kept());
    assertEquals("[system]", s.report.slot().names().toString());
    assertEquals(s.report.slot().bytes(), s.room(s.report.slot(), false));
  }

  /** 解压过的文件夹、一起选的几个文件 */
  @Test
  public void aFolderOfFiles() throws Exception {
    java.util.List<Uri> l = new java.util.ArrayList<>();
    for (java.util.Map.Entry<String, byte[]> x : RomSamples.flashFolder().entrySet()) {
      File f = new File(dir.getRoot(), x.getKey());
      Files.write(f.toPath(), x.getValue());
      l.add(Uri.fromFile(f));
    }
    assertNull(s.start(l, null));
    finish();
    assertNull(s.error, s.error);
    assertTrue(s.report.toText(), s.report.canImport());
    assertFalse("直接就能查，不用解", s.kept());
    imported();
    assertTrue(l.remove(Uri.fromFile(new File(dir.getRoot(), "super.img_sparsechunk.1"))));
    s.start(l, null);
    finish();
    assertTrue(s.error, s.error.contains("缺第 1 份"));
  }

  /** 选的是文件夹：往下找两层，空的、文件太多的说清楚 */
  @Test
  public void listsAFolder() throws Exception {
    org.robolectric.Robolectric.buildContentProvider(Tree.class).create("docs.x").get();
    CancellationSignal c = new CancellationSignal();
    java.util.List<String> got = new java.util.ArrayList<>();
    for (Uri u : s.files.list(android.provider.DocumentsContract.buildTreeDocumentUri("docs.x", "top"), c)) got.add(android.provider.DocumentsContract.getDocumentId(u));
    assertEquals("[top/a, top/d/a, top/d/d/a]", got.toString());
    for (String[] x : new String[][] {{"empty", "没有找到手机系统"}, {"many", "太多"}}) try {
      s.files.list(android.provider.DocumentsContract.buildTreeDocumentUri("docs.x", x[0]), c);
      throw new AssertionError(x[0]);
    } catch (IOException e) {
      assertTrue(e.getMessage(), e.getMessage().contains(x[1]));
    }
  }

  /** 每个文件夹里一个文件、一个文件夹，没有底 */
  public static class Tree extends android.content.ContentProvider {
    @Override
    public android.database.Cursor query(Uri u, String[] p, String s, String[] a, String o) {
      String id = android.provider.DocumentsContract.getDocumentId(u), dir = android.provider.DocumentsContract.Document.MIME_TYPE_DIR;
      android.database.MatrixCursor m = new android.database.MatrixCursor(p);
      if (id.startsWith("top")) {
        m.addRow(new Object[] {id + "/d", dir});
        m.addRow(new Object[] {id + "/a", "application/zip"});
      }
      if (id.equals("many")) for (int i = 0; i < 20000; i++) m.addRow(new Object[] {"m" + i, "image/png"});
      return m;
    }

    @Override public boolean onCreate() { return true; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, android.content.ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] a) { return 0; }
    @Override public int update(Uri u, android.content.ContentValues v, String s, String[] a) { return 0; }
  }

  /** 虚拟机开着：不解，说清楚；取消、坏的、空间不够：什么都不留 */
  @Test
  public void unpackingThatCannotGoOn() throws Exception {
    byte[] b = RomSamples.flashTgz();
    Files.write(ota.toPath(), b);
    vm(ON);
    s.start(Uri.fromFile(ota));
    finish();
    assertTrue(s.error, s.error.contains("先把虚拟机关掉"));
    vm(null);
    assertEquals(0, staged());
    StoreFixture.space(1L << 20);
    s.start(Uri.fromFile(ota));
    finish();
    assertTrue(s.error, s.error.contains("空间不够"));
    until(() -> staged() == 0);
    StoreFixture.space(100L << 30);
    Files.write(ota.toPath(), java.util.Arrays.copyOf(b, b.length / 2));
    s.start(Uri.fromFile(ota));
    finish();
    assertTrue(s.error, s.error.contains("没下完整"));
    until(() -> staged() == 0);
    Files.write(ota.toPath(), b);
    s.start(Uri.fromFile(ota));
    until(() -> s.phase == RomScan.Phase.UNPACK || !s.busy());
    s.cancel();
    finish();
    if (s.report == null) assertEquals("已取消", s.error);
    else s.drop();
    until(() -> staged() == 0);
    assertFalse(e.working());
    // 都停了以后还能再来
    s.start(Uri.fromFile(ota));
    finish();
    assertNull(s.error, s.error);
  }

  /** 网盘里的：复制进来、解开、导入 */
  @Test
  public void aCopiedOneCanBeImported() throws Exception {
    for (byte[] b : new byte[][] {RomSamples.flashTgz(), RomSamples.flashZip()}) {
      Files.write(ota.toPath(), b);
      s.files = new Fake();
      s.start(uri);
      finish();
      assertTrue(s.canCopy);
      assertNull(s.copyFirst());
      finish();
      assertNull(s.error, s.error);
      assertTrue(s.report.canImport());
      assertTrue(s.kept());
      imported();
      assertFalse(s.kept());
      assertEquals(0, temps());
      e.store.gsis().get(0).delete();
    }
  }

  /** 系统报的错里有路径和文件名：只在屏幕上看得到，「复制」的文字里没有 */
  @Test
  public void theCopiedReasonHasNoPath() throws Exception {
    s.files = new Fake() {
      @Override
      public InputStream stream(Uri u, CancellationSignal c) throws java.io.IOException {
        throw new java.io.FileNotFoundException("/storage/emulated/0/Download/zhangsan.zip: open failed: ENOENT");
      }
    };
    s.start(uri);
    finish();
    s.copyFirst();
    finish();
    assertTrue(s.errorText, s.errorText.contains("FileNotFoundException") && !s.errorText.contains("zhangsan") && !s.errorText.contains("storage"));
  }

  /** 打开、复制、检查，三步里都能取消，取消以后还能再查 */
  @Test
  public void cancelAtEveryStep() throws Exception {
    s.files = new Fake() {
      @Override
      public FileInputStream seek(Uri u, CancellationSignal c) {
        while (!c.isCanceled()) android.os.SystemClock.sleep(1);
        throw new OperationCanceledException();
      }
    };
    s.start(uri);
    assertEquals(RomScan.Phase.OPEN, s.phase);
    s.cancel();
    assertTrue(s.stopping);
    finish();
    assertEquals("已取消", s.error);
    assertFalse(s.canCopy);
    assertFalse(s.stopping);

    s.files = new Fake() {
      @Override
      public InputStream stream(Uri u, CancellationSignal c) {
        return new InputStream() {
          @Override public int read() { return 0; }
          @Override public int read(byte[] b, int o, int n) { return 1; }  // 永远读不完
        };
      }
    };
    s.start(uri);
    finish();
    s.copyFirst();
    until(() -> s.phase == RomScan.Phase.COPY && temps() == 0);
    s.cancel();
    finish();
    assertEquals("已取消", s.error);
    assertEquals(0, temps());

    s.files = new Fake() {
      @Override
      public String name(Uri u, CancellationSignal c) {
        s.cancel();  // 在开始查之前那一刻点的
        return "x";
      }

      @Override
      public FileInputStream seek(Uri u, CancellationSignal c) throws IOException {
        return new FileInputStream(ota);
      }
    };
    s.start(uri);
    finish();
    assertEquals("已取消", s.error);
    assertNull(s.report);

    s.start(Uri.fromFile(ota));
    s.files = new Fake();
    finish();
  }

  /** 读到一半网络不动了：取消要马上停，流只关一次 */
  @Test
  public void cancelWhileTheNetworkIsStuck() throws Exception {
    java.util.concurrent.CountDownLatch closed = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.atomic.AtomicInteger closes = new java.util.concurrent.atomic.AtomicInteger(), reads = new java.util.concurrent.atomic.AtomicInteger();
    s.files = new Fake() {
      @Override
      public InputStream stream(Uri u, CancellationSignal c) {
        return new InputStream() {
          @Override public int read() { return 0; }
          @Override public int read(byte[] b, int o, int n) throws IOException {
            if (reads.getAndIncrement() == 0) return 500;
            try {
              closed.await();
            } catch (InterruptedException ignored) {
            }
            throw new IOException("closed");
          }
          @Override public void close() {
            closes.incrementAndGet();
            closed.countDown();
          }
        };
      }
    };
    s.start(uri);
    finish();
    s.copyFirst();
    until(() -> reads.get() == 2);
    long t = System.nanoTime();
    s.cancel();
    finish();
    assertTrue(System.nanoTime() - t < 5_000_000_000L);
    assertEquals("已取消", s.error);
    assertEquals(1, closes.get());
    assertEquals(0, temps());
  }

  /** 取消、关流时那个 App 抛异常：没人接的话我们会闪退，开着的虚拟机也没了 */
  @Test
  public void providerErrorsOnCancelDoNotCrashUs() throws Exception {
    java.util.List<Throwable> died = new java.util.concurrent.CopyOnWriteArrayList<>();
    Thread.UncaughtExceptionHandler was = Thread.getDefaultUncaughtExceptionHandler();
    Thread.setDefaultUncaughtExceptionHandler((t, x) -> died.add(x));
    try {
      java.util.concurrent.CountDownLatch closed = new java.util.concurrent.CountDownLatch(1), cancelled = new java.util.concurrent.CountDownLatch(1);
      java.util.concurrent.atomic.AtomicBoolean reading = new java.util.concurrent.atomic.AtomicBoolean();
      s.files = new Fake() {
        @Override
        public InputStream stream(Uri u, CancellationSignal c) {
          c.setOnCancelListener(() -> {
            cancelled.countDown();
            throw new IllegalStateException("cancel");
          });
          return new InputStream() {
            @Override public int read() throws IOException {
              reading.set(true);
              try {
                closed.await();
              } catch (InterruptedException ignored) {
              }
              throw new IOException("closed");
            }
            @Override public int read(byte[] b, int o, int n) throws IOException { return read(); }
            @Override public void close() {
              closed.countDown();
              throw new IllegalStateException("close");
            }
          };
        }
      };
      s.start(uri);
      finish();
      s.copyFirst();
      until(reading::get);
      s.cancel();
      finish();
      assertEquals("已取消", s.error);
      assertTrue("关流出错也要告诉那个 App", cancelled.await(10, java.util.concurrent.TimeUnit.SECONDS));
      Thread.sleep(200);
      assertTrue(died.toString(), died.isEmpty());
    } finally {
      Thread.setDefaultUncaughtExceptionHandler(was);
    }
  }

  /** 提供文件的 App 在下载，也不理会取消：不等它了，晚打开的流要关掉 */
  @Test
  public void cancelDoesNotWaitForTheProvider() throws Exception {
    java.util.concurrent.atomic.AtomicInteger closes = new java.util.concurrent.atomic.AtomicInteger();
    for (String step : new String[] {"name", "seek", "size", "stream"}) {
      java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
      java.util.concurrent.atomic.AtomicReference<String> at = new java.util.concurrent.atomic.AtomicReference<>("");
      closes.set(0);
      s.files = new Fake() {
        private void stuck(String now) {
          at.set(now);
          if (!now.equals(step)) return;
          try {
            go.await();
          } catch (InterruptedException ignored) {
          }
        }

        @Override
        public String name(Uri u, CancellationSignal c) {
          stuck("name");
          return "x";
        }

        @Override
        public FileInputStream seek(Uri u, CancellationSignal c) throws IOException {
          stuck("seek");
          return !step.equals("seek") ? null : new FileInputStream(ota) {
            @Override public void close() throws IOException {
              closes.incrementAndGet();
              super.close();
            }
          };
        }

        @Override
        public long size(Uri u, CancellationSignal c) {
          stuck("size");
          return -1;
        }

        @Override
        public InputStream stream(Uri u, CancellationSignal c) throws IOException {
          stuck("stream");
          return new FileInputStream(ota) {
            @Override public void close() throws IOException {
              closes.incrementAndGet();
              super.close();
            }
          };
        }
      };
      s.start(uri);
      if (step.equals("size") || step.equals("stream")) {
        finish();
        assertNull(s.copyFirst());
      }
      until(() -> at.get().equals(step));
      s.cancel();
      finish();
      assertEquals(step, "已取消", s.error);
      assertEquals(0, closes.get());
      go.countDown();
      if (step.equals("seek") || step.equals("stream")) until(() -> closes.get() > 0);
      assertEquals(0, temps());
    }
  }

  /** 真的走系统那一套：取消传得到提供文件的 App 那里 */
  @Test
  public void cancelWhileTheProviderIsDownloading() throws Exception {
    SlowProvider p = org.robolectric.Robolectric.buildContentProvider(SlowProvider.class).create("slow.cloud").get();
    RomScan.Files real = s.files;
    s.files = new Fake() {
      @Override
      public InputStream stream(Uri u, CancellationSignal c) throws IOException {
        return real.stream(Uri.parse("content://slow.cloud/1"), c);
      }
    };
    s.start(uri);
    finish();
    s.copyFirst();
    until(() -> p.opening || !s.busy());
    assertTrue(s.error, p.opening);
    s.cancel();
    finish();
    assertEquals("已取消", s.error);
    until(() -> p.told || p.gaveUp);
    assertTrue(p.told);
  }

  public static class SlowProvider extends android.content.ContentProvider {
    volatile boolean opening, told, gaveUp;

    // 选文件时用的 DocumentsProvider 也是接这一个
    @Override
    public android.content.res.AssetFileDescriptor openTypedAssetFile(Uri u, String mime, android.os.Bundle o, CancellationSignal c) throws FileNotFoundException {
      opening = true;
      for (int i = 0; i < 5000; i++) {
        told = c != null && c.isCanceled();
        if (told) throw new OperationCanceledException();
        try {
          Thread.sleep(2);
        } catch (InterruptedException ignored) {
        }
      }
      gaveUp = true;
      throw new FileNotFoundException("没人取消");
    }

    @Override public boolean onCreate() { return true; }
    @Override public android.database.Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, android.content.ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] a) { return 0; }
    @Override public int update(Uri u, android.content.ContentValues v, String s, String[] a) { return 0; }
  }

  /** 从网盘复制要很久：唤醒锁 60 分钟就放掉的话，熄屏以后就停在半路 */
  @Test
  public void wakeLockLastsForALongCopy() throws Exception {
    s.files = new Fake() {
      @Override
      public FileInputStream seek(Uri u, CancellationSignal c) {
        while (!c.isCanceled()) android.os.SystemClock.sleep(1);
        throw new OperationCanceledException();
      }
    };
    org.robolectric.shadows.ShadowPowerManager.clearWakeLocks();
    long now = android.os.SystemClock.elapsedRealtime();
    s.start(uri);
    until(() -> org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock() != null);
    android.os.PowerManager.WakeLock w = org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock();
    // 这里的钟是假的，查的线程一睡就往前跳，不能靠拨钟来看；直接看它拿到什么时候
    Field f = org.robolectric.shadows.ShadowPowerManager.ShadowWakeLock.class.getDeclaredField("timeoutTimestampList");
    f.setAccessible(true);
    java.util.List<?> until = (java.util.List<?>) f.get(Shadows.shadowOf(w));
    until(() -> !until.isEmpty());
    long end = (Long) ((java.util.Optional<?>) until.get(0)).get();
    assertTrue("" + (end - now), end - now >= 4 * 3600_000L);
    s.cancel();
    finish();
    assertFalse(w.isHeld());
  }

  /** 没开虚拟机不管内存；开着时不够就不开始，查到一半不够了就停 */
  @Test
  public void vmComesFirstWhenMemoryIsShort() throws Exception {
    Fake f = new Fake() {
      @Override
      public FileInputStream seek(Uri u, CancellationSignal c) {
        while (!c.isCanceled()) android.os.SystemClock.sleep(1);
        throw new OperationCanceledException();
      }
    };
    s.files = f;
    f.avail = 100;
    assertNull(s.cannotStart());
    vm(ON);
    assertTrue(s.cannotStart(), s.cannotStart().contains("只剩 100 MB"));
    assertNotNull(s.start(uri));
    assertFalse(s.busy());
    f.avail = -1;  // 读不到就不拦
    assertNull(s.cannotStart());
    f.avail = RomScan.START_MB;
    assertNull(s.start(uri));
    Thread.sleep(50);
    assertTrue(s.busy());
    f.avail = RomScan.STOP_MB - 1;
    finish();
    assertTrue(s.error, s.error.contains("内存快不够"));
    assertSame(ON, field("vm"));
  }

  private Object field(String n) throws Exception {
    Field f = VmEngine.class.getDeclaredField(n);
    f.setAccessible(true);
    return f.get(e);
  }

  /** 只读一个文件：不占后台活的位子，不挡开机；只和测速互相让 */
  @Test
  public void onlyMeasuringIsKeptApart() throws Exception {
    VmConfig c = StoreFixture.vm(e.store, "主力机", 1);
    String start = e.cannotStart(c), delete = e.cannotDelete(c), mem = e.memBusy();
    s.files = new Fake() {
      @Override
      public FileInputStream seek(Uri u, CancellationSignal x) {
        while (!x.isCanceled()) android.os.SystemClock.sleep(1);
        throw new OperationCanceledException();
      }
    };
    assertNull(e.gpuBlocked());
    s.start(uri);
    assertEquals(start, e.cannotStart(c));
    assertEquals(delete, e.cannotDelete(c));
    assertEquals(mem, e.memBusy());
    assertNull(e.job);
    assertTrue(e.gpuBlocked(), e.gpuBlocked().contains("ROM 检查"));
    assertFalse(e.perfHostRun());
    s.cancel();
    finish();
    assertNull(e.gpuBlocked());
    e.perfBusy = true;
    assertNotNull(s.start(uri));
    assertFalse(s.busy());
    e.perfBusy = false;
    assertNull(s.cannotStart());
  }

  /** 查到一半 App 没了：下次打开说得出来；查完的结果也还在；删除全部数据时一起删 */
  @Test
  public void survivesTheAppBeingKilled() throws Exception {
    s.files = new Fake() {
      @Override
      public FileInputStream seek(Uri u, CancellationSignal x) {
        while (!x.isCanceled()) android.os.SystemClock.sleep(1);
        throw new OperationCanceledException();
      }
    };
    s.start(uri);
    File f = new File(StoreFixture.files(), RomScan.FILE);
    until(f::isFile);
    until(() -> f.length() > 0);
    assertNull(s.last());  // 还在查
    RomScan again = new RomScan(e);  // 相当于 App 重开
    assertEquals(RomScan.HALF, again.last());
    s.cancel();
    finish();
    assertNull(new RomScan(e).last());
    s.files = again.files;
    s.start(Uri.fromFile(ota));
    finish();
    assertTrue(new RomScan(e).last().startsWith("==ROM 检查=="));
    e.store.deleteAll();
    assertNull(new RomScan(e).last());
  }

  @Test
  public void samplesHaveTheColoursTheyAreFor() throws Exception {
    for (RomReport.Result r : RomReport.Result.values()) assertEquals(r, RomSamples.report(r).result);
  }
}
