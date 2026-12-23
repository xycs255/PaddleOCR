package com.xycs.vmbench;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 假的客户机：控制台收到 GuestShell 那一行，就在本机 sh 里把 go.sh 真跑一遍；pm、am、getprop 是假的（记下参数，按需失败）。
 * 环境变量 VMBENCH_GUEST_TOOLS 可以指一个装着 mksh（叫 sh）和 toybox 链接的目录，让脚本跑在和 A14 一样的工具上。
 */
final class GuestKit {
  static final String TOOLS = System.getenv("VMBENCH_GUEST_TOOLS");

  final File base, share, sd, bin, calls;
  /** 敲进控制台的每一行 */
  final List<String> console = new ArrayList<>();
  /** true = 控制台没反应 */
  volatile boolean dead;
  volatile Process vm;

  GuestKit(File share) throws Exception {
    base = Files.createTempDirectory("guest").toFile();
    this.share = share != null ? share : new File(base, "share");
    this.share.mkdirs();
    sd = new File(base, "sd card");
    new File(sd, "Download").mkdirs();
    bin = new File(base, "bin");
    bin.mkdirs();
    calls = new File(base, "calls");
    GuestFiles.root = sd.getPath();
    fake("am", "echo \"am $*\" >>" + calls);
    fake("getprop", "case $1 in *sdk) echo 34;; *abilist) echo arm64-v8a;; esac");
    // commit 文件里放提交时要说的话（有它就失败）；写进来的每一份留着给测试比对
    fake("pm", "echo \"pm $*\" >>" + calls + "\ncase $1 in\n"
        + "install-create) [ -f " + base + "/nocreate ] && { cat " + base + "/nocreate; exit 1; }; echo 'Success: created install session [1234567890]';;\n"
        + "install-write) p='" + this.share + "'${6#/mnt/vmshare}; [ \"$4\" = 1234567890 ] && [ \"$(stat -c %s \"$p\")\" = \"$3\" ] || { echo \"Error: bad write $*\"; exit 1; }\n"
        + "  cat \"$p\" >" + base + "/got-$5; echo \"Success: streamed $3 bytes\"; [ -f " + base + "/slow ] && sleep 30; exit 0;;\n"
        + "install-commit) [ -f " + base + "/commit ] && { cat " + base + "/commit; exit 1; }; echo Success;;\n"
        + "install-abandon) echo Success;;\nesac");
  }

  void close() {
    GuestFiles.root = "/sdcard";
    VmStore.deleteTree(base);
  }

  void fake(String name, String body) throws IOException {
    File f = new File(bin, name);
    Files.write(f.toPath(), ("#!/bin/sh\n" + body + "\n").getBytes(StandardCharsets.UTF_8));
    f.setExecutable(true);
  }

  void put(String name, String text) throws IOException {
    Files.write(new File(base, name).toPath(), text.getBytes(StandardCharsets.UTF_8));
  }

  String calls() throws IOException {
    return calls.exists() ? new String(Files.readAllBytes(calls.toPath()), StandardCharsets.UTF_8) : "";
  }

  /** am 是放到后台跑的，等它记下来 */
  String waitCalls(String has) throws Exception {
    for (int i = 0; i < 300 && !calls().contains(has); i++) Thread.sleep(10);
    return calls();
  }

  private ProcessBuilder shell(String... cmd) {
    List<String> l = new ArrayList<>();
    l.add("/usr/bin/env");
    l.add("PATH=" + bin + ":" + (TOOLS != null ? TOOLS + ":" : "") + System.getenv("PATH"));
    for (String c : cmd) l.add(c);
    return new ProcessBuilder(l);
  }

  /** 在「虚拟机里」跑一句（建文件、看结果：测试 JVM 的文件名编码可能不认中文，所以不用 Java 做） */
  String guest(String script) throws Exception {
    File f = new File(base, "adhoc.sh");
    Files.write(f.toPath(), script.getBytes(StandardCharsets.UTF_8));
    Process p = shell("sh", f.getPath()).redirectErrorStream(true).start();
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    byte[] b = new byte[4096];
    for (int n; (n = p.getInputStream().read(b)) > 0; ) o.write(b, 0, n);
    p.waitFor();
    return new String(o.toByteArray(), StandardCharsets.UTF_8);
  }

  private static final Pattern RUN = Pattern.compile("/\\.run/([0-9a-f]{8})/go\\.sh");

  void line(String l) {
    synchronized (console) {
      console.add(l);
    }
    if (dead) return;
    Matcher m = RUN.matcher(l);
    try {
      if (m.find()) shell("setsid", "sh", share + "/.run/" + m.group(1) + "/go.sh").start();
      else if (l.contains("kill -9")) shell("sh", "-c", l.substring("su 0 sh -c '".length(), l.lastIndexOf('\''))).start().waitFor();
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  GuestShell sh() {
    GuestShell s = new GuestShell(share, new GuestShell.Io() {
      @Override public void send(String l) {
        line(l);
      }

      @Override public Object session() {
        return GuestKit.this;
      }
    });
    s.pollMs = 10;
    return s;
  }

  /** 引擎用的假虚拟机进程：往它的标准输入写一行 = 敲控制台 */
  Process process() {
    vm = new Process() {
      private final OutputStream in = new OutputStream() {
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream();

        @Override public synchronized void write(int c) {
          if (c != '\n') {
            buf.write(c);
            return;
          }
          String l = new String(buf.toByteArray(), StandardCharsets.UTF_8);
          buf.reset();
          line(l);
        }
      };

      @Override public OutputStream getOutputStream() { return in; }
      @Override public InputStream getInputStream() { return new ByteArrayInputStream(new byte[0]); }
      @Override public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }
      @Override public int waitFor() { return 0; }
      @Override public int exitValue() { return 0; }
      @Override public void destroy() {}
    };
    return vm;
  }

  // ---- 拼 APK ----

  /** zip：名字、内容、名字、内容…… */
  static byte[] zip(Object... nameAndBytes) throws IOException {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    try (ZipOutputStream z = new ZipOutputStream(o)) {
      for (int i = 0; i < nameAndBytes.length; i += 2) {
        z.putNextEntry(new ZipEntry((String) nameAndBytes[i]));
        z.write((byte[]) nameAndBytes[i + 1]);
        z.closeEntry();
      }
    }
    return o.toByteArray();
  }

  /** 一个只有清单（和 lib 目录）的 APK；split = null 是主 APK */
  static byte[] apk(String pkg, String split, int code, int minSdk, String... abis) throws IOException {
    List<Object> l = new ArrayList<>();
    l.add("AndroidManifest.xml");
    l.add(manifest(pkg, split, code, minSdk, split != null));
    for (String a : abis) {
      l.add("lib/" + a + "/libx.so");
      l.add(new byte[] {1, 2, 3});
    }
    return zip(l.toArray());
  }

  /** 二进制 AndroidManifest.xml，和 aapt2 出的结构一样：字符串池（UTF-8 或 UTF-16）、资源编号、元素 */
  static byte[] manifest(String pkg, String split, int code, int minSdk, boolean utf8) throws IOException {
    // 0、1 是带资源编号的属性名，排在最前面
    String[] s = {"versionCode", "minSdkVersion", "manifest", "package", "split", "uses-sdk", "application", pkg, split == null ? "" : split,
        "http://schemas.android.com/apk/res/android", "带中文的字符串"};
    ByteBuffer pool = le(1 << 14);
    pool.putShort((short) 1).putShort((short) 28).putInt(0).putInt(s.length).putInt(0).putInt(utf8 ? 0x100 : 0).putInt(28 + 4 * s.length).putInt(0);
    ByteBuffer data = le(1 << 13);
    for (String x : s) {
      pool.putInt(data.position());
      if (utf8) {
        byte[] b = x.getBytes(StandardCharsets.UTF_8);
        data.put((byte) x.length()).put((byte) b.length).put(b).put((byte) 0);
      } else {
        data.putShort((short) x.length()).put(x.getBytes(StandardCharsets.UTF_16LE)).putShort((short) 0);
      }
    }
    while (data.position() % 4 != 0) data.put((byte) 0);
    pool.put(data.array(), 0, data.position());
    pool.putInt(4, pool.position());

    ByteBuffer all = le(1 << 15);
    all.putShort((short) 3).putShort((short) 8).putInt(0);
    all.put(pool.array(), 0, pool.position());
    all.putShort((short) 0x180).putShort((short) 8).putInt(16).putInt(0x0101021b).putInt(0x0101020c);
    int[][] root = split == null ? new int[][] {{9, 0, -1, 0x10, code}, {-1, 3, 7, 3, 7}}
        : new int[][] {{9, 0, -1, 0x10, code}, {-1, 3, 7, 3, 7}, {-1, 4, 8, 3, 8}};
    element(all, 2, root);
    element(all, 5, new int[][] {{9, 1, -1, 0x10, minSdk}});
    element(all, 6, new int[0][]);
    all.putInt(4, all.position());
    byte[] b = new byte[all.position()];
    System.arraycopy(all.array(), 0, b, 0, b.length);
    return b;
  }

  private static void element(ByteBuffer o, int name, int[][] attrs) {
    o.putShort((short) 0x102).putShort((short) 16).putInt(36 + 20 * attrs.length).putInt(1).putInt(-1);
    o.putInt(-1).putInt(name).putShort((short) 20).putShort((short) 20).putShort((short) attrs.length).putShort((short) 0).putShort((short) 0).putShort((short) 0);
    for (int[] a : attrs) o.putInt(a[0]).putInt(a[1]).putInt(a[2]).putShort((short) 8).put((byte) 0).put((byte) a[3]).putInt(a[4]);
  }

  private static ByteBuffer le(int n) {
    return ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN);
  }
}
