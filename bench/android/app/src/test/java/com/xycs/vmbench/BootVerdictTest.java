package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 没到桌面的原因。行的写法和 RebootDigestTest 一样：安卓 17 照真实日志，别的版本照 AOSP 的 init */
public class BootVerdictTest {
  private static final String ROF = "init: Service %s has 'reboot_on_failure' option and failed, shutting down system.";

  private static BootVerdict v(int exit, int stage, String... lines) {
    BootVerdict v = new BootVerdict();
    for (String l : lines) v.line(l, 5);
    return v.end(exit, stage, false);
  }

  private static void is(BootVerdict.Kind k, BootVerdict v) {
    assertEquals(v.cause(), k, v.kind);
    assertFalse(v.cause(), LogDigest.isCrash(v.cause()));
  }

  @Test public void android17() {
    BootVerdict v = v(99, 4, "init: starting service 'netd1shot'...", "init: Service 'netd1shot' (pid 515) received SIGABRT waiting took 0.299000 seconds",
        String.format(ROF, "netd1shot"), "init: Got shutdown_command 'reboot,netd1shot-fail' Calling HandlePowerctlMessage()", "init: Entering shutdown mode",
        "init: Reboot start, reason: reboot,netd1shot-fail, reboot_target: netd1shot-fail",
        "init: Service 'vold' (pid 271) received SIGKILL", String.format(ROF, "vold"), "reboot: Restarting system with command 'netd1shot-fail'");
    is(BootVerdict.Kind.SERVICE, v);
    assertEquals("netd1shot", v.service);
    assertEquals("reboot,netd1shot-fail", v.reason);
    assertEquals(String.format(ROF, "netd1shot"), v.evidence);
    assertTrue(v.selfTest());
    assertEquals("系统自检没通过：netd1shot", v.cause());
  }

  /** 安卓 11 到 13 那一行没有名字，取前面刚结束的那个 */
  @Test public void android13() {
    BootVerdict v = v(99, 3, "init: Service 'bpfloader' (pid 241) received signal 11 waiting took 1.0 seconds",
        "init: Service with 'reboot_on_failure' option failed, shutting down system.", "init: Got shutdown_command 'reboot,bpfloader-failed' Calling HandlePowerctlMessage()");
    is(BootVerdict.Kind.SERVICE, v);
    assertEquals("bpfloader", v.service);
    assertTrue(v.selfTest());
  }

  @Test public void otherReasons() {
    BootVerdict v = v(99, 4, String.format(ROF, "myservice"));
    is(BootVerdict.Kind.SERVICE, v);
    assertFalse(v.selfTest() || v.notGpu());
    v = v(99, 7, "init: Service 'surfaceflinger' (pid 3) received signal 6", "init: critical process 'surfaceflinger' exited 4 times before boot completed",
        "init: InitFatalReboot: signal 6", "reboot: Restarting system with command 'bootloader'");
    is(BootVerdict.Kind.CRITICAL, v);
    assertEquals("surfaceflinger", v.service);
    is(BootVerdict.Kind.INIT_FATAL, v(99, 2, "init: InitFatalReboot: signal 6"));
    is(BootVerdict.Kind.PANIC, v(134, 1, "[   33.1] Kernel panic - not syncing: Attempted to kill init!", String.format(ROF, "vold")));
    is(BootVerdict.Kind.DATA_ERROR, v(134, 5, "Kernel panic - not syncing: EXT4-fs (ubdd): panic forced after error"));
    is(BootVerdict.Kind.DATA_ERROR, v(134, 5, "EXT4-fs error (device ubdd): ext4_lookup:1700: inode #2: comm init: deleted inode referenced: 12", "Kernel panic - not syncing: x"));
    is(BootVerdict.Kind.DATA_ERROR, v(99, 3, "init: Got shutdown_command 'reboot,mount_userdata_failed' Calling HandlePowerctlMessage()"));
    v = v(99, 3, "init: Got shutdown_command 'reboot,bootloader,bootstrap-apexd-failed' Calling HandlePowerctlMessage()");
    assertTrue(v.cause(), v.selfTest());
    is(BootVerdict.Kind.HOST_KILLED, v(137, 6));
    is(BootVerdict.Kind.HOST_KILLED, v(9, 0));
    is(BootVerdict.Kind.NO_START, v(1, 0));
    is(BootVerdict.Kind.UNKNOWN, v(1, 6));
    assertEquals("丢了一个同址进程（lost）", v(1, 6, "cohost: lost pid 88 (zygote64): step=spawn err=-11").cause());
    is(BootVerdict.Kind.STALLED, new BootVerdict().end(143, 7, true));
  }

  /** 数据分区出事：内核说了盘上有错的，和 init 只说没挂上的，要分得开 */
  @Test public void diskErrorsOrJustNotMounted() {
    String failed = "init: Got shutdown_command 'reboot,mount_userdata_failed' Calling HandlePowerctlMessage()", err = "EXT4-fs error (device ubdd): ext4_lookup:1700: inode #2: x";
    assertFalse(v(99, 3, failed).diskErrors());
    is(BootVerdict.Kind.PANIC, v(134, 5, "EXT4-fs error (device ubdh1): ext4_lookup:1700: inode #2", "Kernel panic - not syncing: Attempted to kill init!"));  // 底层分区的，不怪 /data
    assertFalse("第一次开机盘还没格式化，不是出错", v(99, 3, "EXT4-fs (ubdd): VFS: Can't find ext4 filesystem", failed).diskErrors());
    assertTrue(v(99, 3, "[    3.1] " + err, failed).diskErrors());
    assertTrue(v(134, 5, err, "Kernel panic - not syncing: x").diskErrors());
    assertTrue(v(134, 5, "Kernel panic - not syncing: EXT4-fs (ubdd): panic forced after error").diskErrors());
    assertFalse("别的原因停的", v(134, 5, "Kernel panic - not syncing: x").diskErrors());
  }

  /** 要求清空数据：谁引起的都一样 */
  @Test public void wipeRequests() {
    is(BootVerdict.Kind.WIPE_REQUEST, v(99, 3, "init: Got shutdown_command 'reboot,recovery' Calling HandlePowerctlMessage()"));
    is(BootVerdict.Kind.WIPE_REQUEST, v(99, 7, "init: Received sys.powerctl='reboot,recovery' from pid: 900 (system_server)"));
    is(BootVerdict.Kind.WIPE_REQUEST, v(99, 3, String.format(ROF, "vdc"), "reboot: Restarting system with command 'recovery'"));
  }

  /** 程序自己要的重启不是出错；理由写着出了事的不算 */
  @Test public void somebodyAskedForIt() {
    for (String r : new String[] {"reboot", "reboot,", "reboot,shell", "reboot,userrequested", "shutdown,"}) {
      BootVerdict v = v(99, 6, "init: Received sys.powerctl='" + r + "' from pid: 5000 (reboot)", "init: Service 'vold' (pid 271) received SIGKILL", String.format(ROF, "vold"));
      is(BootVerdict.Kind.ASKED, v);
      assertTrue(v.cause(), v.cause().contains("（reboot）") && v.notGpu());
    }
    is(BootVerdict.Kind.UNKNOWN, v(99, 6, "init: Received sys.powerctl='reboot,rescueparty' from pid: 900 (system_server)"));
    is(BootVerdict.Kind.SERVICE, v(99, 6, String.format(ROF, "x"), "init: Received sys.powerctl='reboot,shell' from pid: 5000 (reboot)"));
  }

  /** init 中止：原因是它停下前说的那一句，不是「signal 6」；上一句不是在说出错就不拿 */
  @Test public void whyInitAborted() {
    String l = "init: Failed to copy \"/system/xbin/overlay_remounter\" to \"/second_stage_resources/overlay_remounter\" No such file or directory";
    BootVerdict v = v(99, 2, "[    0.9] init: Loading SELinux policy", "[    0.9] " + l, "[    0.9] init: InitFatalReboot: signal 6", "[    0.9] init:   #00 pc 0000000000198ad4  /system/bin/init (x)");
    is(BootVerdict.Kind.INIT_FATAL, v);
    assertEquals(l, v.evidence);
    assertEquals("init: InitFatalReboot: signal 6", v(99, 2, "init: Failed to open a: b", "init: Loading SELinux policy", "init: InitFatalReboot: signal 6").evidence);
  }

  /** vinit 说「失败」以后就一直等着：原因就是它，带不带时间戳都认；别的程序说的不算 */
  @Test public void vinitGaveUp() {
    String l = "vinit: 失败：挂载 vendor（/dev/ubdb，ext4）到 /newroot/vendor（errno 22 Invalid argument）";
    for (String s : new String[] {l, "[    1.204] " + l}) {
      BootVerdict v = v(143, 1, s, "init: InitFatalReboot: signal 6");
      is(BootVerdict.Kind.NO_START, v);
      assertTrue(v.stuck() && v.notGpu());
      assertEquals(l, v.evidence);
      assertEquals("虚拟机没能运行起来：挂载 vendor（/dev/ubdb，ext4）到 /newroot/vendor（errno 22 Invalid argument）", v.cause());
    }
    assertFalse(v(1, 1, "# echo " + l, "vinit: selftest fork 失败（x）").stuck());
  }

  /** 到过桌面才重启、又没说为什么：不能说成没到桌面 */
  @Test public void noReasonAfterTheDesktop() {
    assertEquals("虚拟机自己重启了，日志里没看出原因", v(99, VmEngine.DONE).cause());
    assertEquals("没到桌面就停了，日志里没看出原因", v(99, 6).cause());
  }

  /** 控制台回显的命令、别的程序说的话都不算 */
  @Test public void echoesDoNotCount() {
    is(BootVerdict.Kind.UNKNOWN, v(1, 6, "# echo " + String.format(ROF, "netd1shot"), "dmesg | grep -E 'init: Service'", "$ reboot: Restarting system with command 'recovery'",
        "logd: init: InitFatalReboot: signal 6", "W/x: Kernel panic - not syncing: y", "init: $(echo Service x has 'reboot_on_failure' option and failed)",
        "reboot: Restarting system", "init: Service 'x' (pid 5) exited with status 1"));
  }
}
