package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.junit.Test;

/**
 * 摘要里的「关机」：/data 卸掉没有、谁占着。卸掉了的那次照真实日志（安卓 17）；没卸掉的那次手上没有日志，
 * 行的写法照 AOSP 14 的 init/reboot.cpp、toybox 的 lsof 和 apexd 里的字符串
 */
public class ShutdownDigestTest {
  private static final String DATA = "/dev/block/by-name/userdata:/data opts rw,seclabel,nosuid,nodev,noatime,errors=panic";
  private static final String BUSY = "init: Cannot umount " + DATA + ": Device or resource busy";
  private final List<String> log = new ArrayList<>();

  private void at(double t, String s) {
    log.add(String.format(Locale.ROOT, "[%6.1f] %s", t, s));
  }

  /**
   * init 写进日志的那部分（liblogwrap 的 abbreviated）：整行放得下的头 4 KB；剩下的只留末 4 KB，按字节截，
   * 所以头一行可能缺了前面；末段满了，两段中间写一行「...」
   */
  private static List<String> logwrap(List<String> rows) {
    List<String> out = new ArrayList<>();
    StringBuilder end = new StringBuilder();
    int used = 0;
    for (String r : rows) {
      if (end.length() == 0 && used + r.length() + 1 <= 4096) {
        used += r.length() + 1;
        out.add(r);
      } else {
        end.append(r).append('\n');
      }
    }
    if (end.length() >= 4096) {
      out.add("...");
      end.delete(0, end.length() - 4096);
    }
    if (end.length() > 0) out.addAll(Arrays.asList(end.toString().split("\n")));
    return out;
  }

  /** toybox lsof 里一个进程的行：一个就有三十行以上，都和 /data 无关 */
  private static List<String> process(String name, int pid, int n) {
    List<String> l = new ArrayList<>();
    for (int i = 0; i < n; i++) l.add(String.format(Locale.ROOT, "%-9s %5d       root  mem       REG              254,0    %6d       %4d /system/lib64/lib%d.so", name, pid, 9000 + i, i, i));
    return l;
  }

  /** 真实的样子：头尾是 1 号进程和 lsof 自己，中间是别的进程 */
  private static String[] full(String... middle) {
    List<String> l = process("init", 1, 60);
    l.addAll(Arrays.asList(middle));
    l.addAll(process("lsof", 990, 60));
    return l.toArray(new String[0]);
  }

  private void dump(double t, String... rows) {
    at(t, "init: Run lsof");
    List<String> out = new ArrayList<>();
    out.add("COMMAND     PID       USER   FD      TYPE             DEVICE  SIZE/OFF       NODE NAME");
    out.addAll(Arrays.asList(rows));
    for (String r : logwrap(out)) at(t, "lsof: " + r);
    at(t, "init: mount entry /dev/root:/ opts ro type ext4");
    at(t, "init: mount entry " + DATA + " type ext4");
  }

  private String section() {
    String d = LogDigest.digest(log, "dev", VmEngine.ERR_LINE);
    int a = d.indexOf("==关机==");
    return a < 0 ? "" : d.substring(a, d.indexOf("\n==", a) + 1);
  }

  private void dumped() {
    int cut = 0;
    for (String s : log) if (s.endsWith("] lsof: ...")) cut++;
    assertTrue("这份日志里的 lsof 是截过的", cut > 0);
  }

  /** 主力机那一次：两秒里 19 次不行，杀掉全部进程还是不行 */
  private void busy(String[] before, String[] after) {
    at(21.0, "init: Reboot start, reason: shutdown,, reboot_target: ");
    for (int i = 0; i < 55; i++) at(24.5, "init: Still running: " + (800 + i) + " (no-such-pid)");
    for (int i = 0; i < 19; i++) at(25 + i * 0.1, BUSY);
    at(26.9, "init: umount timeout, last resort, kill all and try");
    dump(26.9, before);
    at(27.0, BUSY);
    dump(27.1, after);
    at(27.2, "init: sync() after umount took0ms");
    at(27.3, "init: powerctl_shutdown_time_ms:6431:2");
    at(27.3, "reboot: Power down");
  }

  @Test public void namesTheProcessThatHoldsData() {
    busy(new String[] {
        "sh          901       root  cwd       DIR              98,80      4096        131 /data/local/tmp",
        "app_process 902       root  mem       REG              98,80     10240        200 /data/local/tmp/vmclip.jar",
        "ueventd     160       root    3       CHR                1,3       0t0          4 /dev/null"}, new String[] {});
    at(27.1, "init: mount entry /dev/block/loop40:/data/adb/modules opts rw type ext4");
    String s = section();
    assertTrue(s, s.contains("/data 没有卸掉：25.0–27.0 秒试了 20 次不行（Device or resource busy），其中 1 次是杀掉全部进程以后。卸载前后各 sync 过一次"));
    assertTrue(s, s.contains("杀掉全部进程以前，开着 /data 里文件的进程有 2 个："));
    assertTrue(s, s.contains("sh 901：cwd /data/local/tmp") && s.contains("app_process 902：mem /data/local/tmp/vmclip.jar"));
    assertFalse(s, s.contains("ueventd"));
    assertTrue(s, s.contains("杀掉全部进程以后：没看到有进程开着 /data 里的文件"));
    assertTrue(s, s.contains("可能连着 /data 的挂载还有 1 个：/data/adb/modules（/dev/block/loop40）"));
    assertTrue(s, s.contains("6431:2"));
  }

  /** init 发完 SIGKILL 不等进程退完就试最后一次：第二遍 lsof 没有进程，不说明是内核占着 */
  @Test public void goneAfterKillIsNotProofOfTheKernel() {
    busy(new String[] {"sh          901       root  cwd       DIR              98,80      4096        131 /data/local/tmp"}, new String[] {});
    String s = section();
    assertTrue(s, s.contains("杀掉全部进程以后：没看到有进程开着 /data 里的文件"));
    assertTrue(s, s.contains("那时进程可能还没退完，不能说明是内核占着；先看上面杀掉以前的"));
    assertFalse(s, s.contains("有可能是内核"));
  }

  /** 占着 /data 的进程在丢掉的那一段里：不能说「没看到进程」，更不能说是内核 */
  @Test public void theHolderIsInThePartInitDrops() {
    busy(full("app_process 902       root  cwd       DIR              98,80      4096        131 /data/local/tmp"), full());
    dumped();
    assertFalse("这一行没进日志", String.join("\n", log).contains("app_process"));
    String s = section(), part = "：记下来的行里没有进程开着 /data 里的文件，但这不说明没有（init 只记 lsof 输出的头尾各 4 KB，中间的没进日志）";
    assertTrue(s, s.contains("杀掉全部进程以前" + part) && s.contains("杀掉全部进程以后" + part));
    assertFalse(s, s.contains("没看到有进程") || s.contains("有可能是内核"));
  }

  /** 只要有一遍截过，就不猜内核 */
  @Test public void oneCutDumpIsEnoughToNotBlameTheKernel() {
    busy(full(), new String[] {});
    dumped();
    assertFalse(section(), section().contains("有可能是内核"));
    log.clear();
    busy(new String[] {}, full());
    dumped();
    assertFalse(section(), section().contains("有可能是内核"));
  }

  /** 末 4 KB 的第一行按字节截：进程名、进程号可能缺了前面，不拿来认进程 */
  @Test public void theTornRowIsNotAProcess() {
    for (int shift = 0; shift < 100; shift++) {
      log.clear();
      List<String> l = process("init", 1, 60);
      for (int i = 0; i < 60; i++) l.add("app_process 902       root  mem       REG              98,80     10240        200 /data/app/base.apk");
      l.add("lsof        990       root  cwd       DIR              254,0      4096          2 /" + "x".repeat(shift));
      busy(l.toArray(new String[0]), new String[] {});
      dumped();
      String s = section();
      assertTrue(s, s.contains("杀掉全部进程以前，开着 /data 里文件的进程至少有 1 个（init 只记 lsof 输出的头尾各 4 KB，中间的没进日志）：\n    app_process 902：mem"));
    }
  }

  /** 正式版（安卓 16、17 的 GSI）的 init 不跑 lsof 也不列挂载：说清楚为什么不知道是谁 */
  @Test public void aUserBuildListsNothing() {
    at(21.0, "init: Reboot start, reason: shutdown,, reboot_target: ");
    for (int i = 0; i < 19; i++) at(25 + i * 0.1, BUSY);
    String unknown = "不知道是谁占着：";
    assertTrue(section(), section().contains(unknown + "日志里没看到 init 走到列出来的那一步\n"));
    at(26.9, "init: umount timeout, last resort, kill all and try");
    at(27.0, BUSY);
    at(27.3, "init: powerctl_shutdown_time_ms:6431:2");
    String s = section();
    assertTrue(s, s.contains("试了 20 次不行") && s.contains(unknown + "这个系统的 init 不列（调试版安卓才有这一步，正式版没有）\n"));
    assertFalse(s, s.contains("有可能是内核"));
  }

  /** 调试版、SELinux 强制模式：只列挂载，不跑 lsof */
  @Test public void anEnforcingDebugBuildListsOnlyMounts() {
    at(21.0, "init: Reboot start, reason: shutdown,, reboot_target: ");
    at(25.0, BUSY);
    at(26.9, "init: umount timeout, last resort, kill all and try");
    at(26.9, "init: mount entry " + DATA + " type ext4");
    at(26.9, "init: mount entry /dev/block/loop40:/data/adb/modules opts rw type ext4");
    at(27.0, BUSY);
    at(27.1, "init: mount entry " + DATA + " type ext4");
    String s = section(), no = "：init 只列了挂载，没跑 lsof（SELinux 是强制模式时不跑），不知道是哪个进程\n";
    assertTrue(s, s.contains("杀掉全部进程以前" + no + "    可能连着 /data 的挂载还有 1 个：/data/adb/modules（/dev/block/loop40）\n杀掉全部进程以后" + no));
    assertFalse(s, s.contains("正式版") || s.contains("有可能是内核"));
  }

  /** 两遍都完整、都什么也没有才提内核，而且只说是猜测 */
  @Test public void nothingInEitherDump() {
    busy(new String[] {}, new String[] {});
    String s = section();
    assertTrue(s, s.contains("两次都没看到进程，也没看到别的挂载：有可能是内核里拿着（模块、循环设备），只是猜测"));
  }

  /** 安卓 14：有进程用着 /data/apex 里那个 APEX 的库，apexd 卸不掉，循环设备一直开着 /data 里的文件 */
  @Test public void anApexFromDataHoldsData() {
    at(2.3, "apexd: Successfully mounted package /data/apex/decompressed/com.android.art@342090000.decompressed.apex on /apex/com.android.art@342090000 duration=107");
    at(2.3, "apexd: Successfully mounted package /system/apex/com.android.i18n.apex on /apex/com.android.i18n@1 duration=9");
    at(3.0, "apexd: Failed to unmount bind-mount /apex/com.android.early: Device or resource busy");
    at(21.0, "init: Reboot start, reason: shutdown,, reboot_target: ");
    at(24.8, "apexd-unmount-all: Failed to unmount bind-mount /apex/com.android.art: Device or resource busy");
    for (int i = 0; i < 19; i++) at(25 + i * 0.1, BUSY);
    at(26.9, "init: umount timeout, last resort, kill all and try");
    dump(26.9,
        "app_process 902       root  mem       REG             254,9     10240        200 /apex/com.android.art/lib64/libart.so",
        "app_process 902       root  mem       REG              7,40     10240        201 /apex/com.android.i18n/lib64/libicuuc.so",
        "app_process 902       root  mem       REG              7,15     10240        202 /apex/com.android.runtime/lib64/bionic/libc.so");
    at(26.9, "init: mount entry /dev/block/dm-9:/apex/com.android.art opts ro,seclabel,nodev,noatime type ext4");
    at(26.9, "init: mount entry /dev/block/loop40:/apex/com.android.i18n@1 opts ro,seclabel,nodev,noatime type ext4");
    at(26.9, "init: mount entry /dev/block/loop41:/apex/com.vendor.x@1 opts ro,seclabel,nodev,noatime type ext4");
    at(27.0, BUSY);
    dump(27.1);
    String s = section();
    assertTrue(s, s.contains("还用着 APEX 里文件的进程有 1 个"));
    assertTrue(s, s.contains("app_process 902：mem /apex/com.android.art/lib64/libart.so\n"));
    assertTrue(s, s.contains("还挂着的 APEX 有 1 个，文件在 /data/apex 里，会占住 /data：com.android.art\n"));
    assertTrue(s, s.contains("还挂着的 APEX 有 1 个，文件可能在 /data/apex 里（那样就会占住 /data）：com.vendor.x\n"));
    assertFalse("系统分区里的 APEX 不占 /data", s.contains("i18n") || s.contains("runtime"));
    assertTrue(s, s.contains("apexd 没卸掉的 APEX，1 行") && s.contains("Failed to unmount bind-mount /apex/com.android.art: Device or resource busy"));
    assertFalse("开机时的不算", s.contains("com.android.early"));
    assertTrue(s, s.contains("不能说明是内核占着") && !s.contains("有可能是内核"));
  }

  /**
   * 假设的情况，不是哪个真实的镜像：调试版的 init（会跑 lsof）配上会直接摘掉挂载的 apexd。不报错，挂载表里也没有，
   * 进程的路径里没有 /apex。安卓 17 的 GSI 有这种 apexd，但它的 init 不跑 lsof，见 aUserBuildListsNothing
   */
  @Test public void aDetachedApexShowsOnlyInLsof() {
    busy(new String[] {
        "app_process 902       root  mem       REG             254,9     10240        200 /lib64/libart.so",
        "app_process 902       root  mem       REG              7,15     10240        202 /lib64/bionic/libc.so"}, new String[] {});
    String s = section();
    assertTrue(s, s.contains("app_process 902：mem /lib64/libart.so（挂载点已经摘掉）\n"));
    assertFalse(s, s.contains("bionic") || s.contains("有可能是内核"));
  }

  @Test public void theDumpDoesNotFloodTheRest() {
    String[] rows = new String[2000];
    for (int i = 0; i < rows.length; i++) rows[i] = "system_server " + (1000 + i) + " system mem REG 98,80 1 1 /data/app/" + "a" + "b".repeat(i % 60) + "/base.apk";
    at(20, "init: starting service 'marker'...");
    busy(rows, rows);
    String d = LogDigest.digest(log, "dev", VmEngine.ERR_LINE), s = section();
    dumped();
    assertTrue(s, s.contains("的进程至少有 ") && !s.contains("2000") && s.length() <= LogDigest.Shut.MAX + 100);
    assertFalse("lsof 的行不进「最后 120 行」", d.substring(d.indexOf("==最后")).contains("lsof: "));
    assertTrue(d, d.substring(d.indexOf("==最后")).contains("service 'marker'"));
  }

  @Test public void aCleanShutdownAndTheNextBoot() {
    at(1.8, "EXT4-fs (ubdf): recovery complete");
    assertEquals("==关机==\n这次开机重放了 /data 的日志：上次没有正常卸掉（卸不掉，或者是强制停止）\n", section());
    at(21, "init: Reboot start, reason: reboot,, reboot_target: ");
    at(22, "init: Umounted " + DATA);
    at(22.2, "init: powerctl_shutdown_time_ms:1200:0");
    at(1.8, "EXT4-fs (ubdf): mounted filesystem x r/w with ordered data mode. Quota mode: journalled.");
    String s = section();
    assertTrue(s, s.contains("/data 正常卸掉了") && s.contains("1200:0"));
    assertFalse("重启以后那次没有重放", s.contains("重放了"));
  }

  /** 真实日志（安卓 17，2026-12-25）：/data/user/0 那行「Invalid argument」不是 /data 没卸掉 */
  @Test public void aRealCleanShutdown() {
    at(5.4, "init: Reboot start, reason: reboot,netd1shot-fail, reboot_target: netd1shot-fail");
    at(5.8, "apexd-unmount-all: Found \"/apex/com.android.art@373041800\" backed by file /data/apex/decompressed/com.android.art@373041800.decompressed.apex loop=/dev/block/loop14 verity=254:9");
    at(7.0, "apexd-unmount-all: Unmounting /data/apex/decompressed/com.android.art@373041800.decompressed.apex mounted on /apex/com.android.art@373041800");
    at(10.8, "init: Unmounting /dev/block/ubdd:/data/user/0 opts rw,seclabel,nosuid,nodev,noatime,errors=panic");
    at(10.8, "init: Cannot umount /dev/block/ubdd:/data/user/0 opts rw,seclabel,nosuid,nodev,noatime,errors=panic: Invalid argument");
    at(10.8, "init: Unmounting /dev/block/ubdd:/data opts rw,seclabel,nosuid,nodev,noatime,errors=panic");
    at(10.8, "init: Umounted /dev/block/ubdd:/data opts rw,seclabel,nosuid,nodev,noatime,errors=panic");
    at(10.8, "init: sync() after umount...");
    at(10.8, "init: sync() after umount took0ms");
    at(10.9, "init: powerctl_shutdown_time_ms:5531:0");
    assertEquals("==关机==\n/data 正常卸掉了\ninit 报的用时和结果（毫秒:结果，0 = 卸掉，2 = 到时限没卸掉）：5531:0\n", section());
  }

  @Test public void nothingToSay() {
    at(1, "EXT4-fs (ubda): mounted filesystem x ro without journal. Quota mode: none.");
    at(2, "init: starting service 'a'...");
    assertEquals("", section());
  }
}
