package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.junit.Test;

/**
 * 摘要最前面的「谁引起的重启」。安卓 17 的行照 2026-12-25 的真实日志（netd1shot 失败，开机 5 秒就重启，来回三次）；
 * 别的版本的写法照 AOSP 10 到 14 的 init/service.cpp、sigchld_handler.cpp、init.cpp
 */
public class RebootDigestTest {
  private final List<String> log = new ArrayList<>();

  private void at(double t, String s) {
    log.add(String.format(Locale.ROOT, "[%6.1f] %s", t, s));
  }

  private String digest() {
    return LogDigest.digest(log, "dev", VmEngine.ERR_LINE);
  }

  private String section() {
    String d = digest();
    int a = d.indexOf("==谁引起的重启==");
    if (a < 0) return "";
    assertTrue("在启动信息前面", a < d.indexOf("==启动信息=="));
    return d.substring(a, d.indexOf("\n==", a) + 1);
  }

  private void boot() {
    at(0.0, "Address space: host top 0x8000000000, stub at 0x7fffffb000, guest TASK_SIZE 0x7fc0000000");
    at(0.3, "Linux version 7.2.99-rc4-android14 (build-user@build-host)");
    at(1.4, "init: Parsing file /system/etc/init/netd.rc...");
  }

  /** 安卓 17 的一次：t 是 netd1shot 启动的时间，took 是它跑了多久 */
  private void netd1shot(double t, double took, int pid) {
    double e = t + took;
    at(t, "init: Service 'bpfloader' (pid " + (pid - 9) + ") exited with status 0 waiting took 0.386000 seconds");
    at(t, "init: starting service 'netd1shot'...");
    at(t, "libprocessgroup: Created cgroup /sys/fs/cgroup/system/uid_0/pid_" + pid);
    at(t, "init: ... started service 'netd1shot' has pid " + pid);
    at(t, "init: SVC_EXEC service 'netd1shot' pid " + pid + " (uid 0 gid 0+1 context default) started; waiting...");
    at(t, "cohost: pid " + pid + " (netd) runs co-hosted in host pid 9093");
    at(t, "cohost: pid " + (pid + 2) + " (crash_dump64) runs co-hosted in host pid 9096");
    at(e, "init: Untracked process (pid: " + (pid + 3) + " name: (crash_dump64) ppid: 1 pgrp: " + (pid + 2) + " state: Z) exited with status 0");
    at(e, "init: Untracked process (pid: " + (pid + 5) + " name: (netd) ppid: 1 pgrp: " + (pid + 5) + " state: Z) exited with status 0");
    at(e, "init: Service 'netd1shot' (pid " + pid + ") received SIGABRT waiting took 0.299000 seconds");
    at(e, "init: Sending SIGKILL to service 'netd1shot' (pid " + pid + ") process group...");
    at(e, "libprocessgroup: Removed cgroup /sys/fs/cgroup/system/uid_0/pid_" + pid);
    at(e, "init: Service netd1shot has 'reboot_on_failure' option and failed, shutting down system.");
    at(e, "init: Got shutdown_command 'reboot,netd1shot-fail' Calling HandlePowerctlMessage()");
    at(e, "init: Clear action queue and start shutdown trigger");
    at(e, "init: Entering shutdown mode");
    at(e, "init: Reboot start, reason: reboot,netd1shot-fail, reboot_target: netd1shot-fail");
    // 关机时 init 自己杀掉 vold，也打这一行：是结果，不是原因
    at(e + 0.3, "init: Service 'vold' (pid 271) received SIGKILL");
    at(e + 0.3, "init: Service vold has 'reboot_on_failure' option and failed, shutting down system.");
    at(e + 5.7, "init: powerctl_shutdown_time_ms:5747:0");
    at(e + 5.7, "init: Reboot ending, jumping to kernel");
    at(e + 5.7, "reboot: Restarting system with command 'netd1shot-fail'");
  }

  @Test public void android17BootLoop() {
    boot();
    netd1shot(5.6, 0.3, 515);
    boot();
    netd1shot(12.4, 0.9, 501);
    boot();
    netd1shot(5.0, 0.3, 512);
    assertEquals("==谁引起的重启==\n"
        + "服务 netd1shot 失败，让虚拟机重启了 3 次（各次开机的第 5.9、13.3、5.3 秒）：它被信号 SIGABRT 结束（程序自己发现出错，中止了）；init 记的原因是 reboot,netd1shot-fail\n"
        + "  没看到它往内核日志里写东西；为什么失败要看它的崩溃记录（「原生崩溃」一节，或者虚拟机里的 /data/tombstones）\n", section());
    String d = digest();
    assertTrue(d, d.contains("init 因 bpfloader 重启：不是，是服务 netd1shot 失败引起的"));
    assertFalse(d, d.contains("没看到 reboot_on_failure"));
  }

  /** 程序名（cohost 那行里有）开头的行是它写的，别的服务的不是 */
  @Test public void showsWhatItWrote() {
    boot();
    at(5.0, "init: starting service 'netd1shot'...");
    at(5.0, "init: ... started service 'netd1shot' has pid 512");
    at(5.0, "init: SVC_EXEC service 'netd1shot' pid 512 (uid 0 gid 0+1 context default) started; waiting...");
    at(5.0, "cohost: pid 512 (netd) runs co-hosted in host pid 9093");
    for (int i = 1; i <= 6; i++) at(5.1, "netd: step " + i);
    at(5.1, "servicemanager: Found android.x in device VINTF manifest.");
    at(5.2, "healthd: battery l=50");
    at(5.3, "init: Service 'netd1shot' (pid 512) exited with status 3 waiting took 0.299000 seconds");
    at(5.3, "init: Service netd1shot has 'reboot_on_failure' option and failed, shutting down system.");
    String s = section();
    assertTrue(s, s.contains("重启了 1 次（开机第 5.3 秒）：它退出了，退出码 3；没看到 init 记的原因\n  它在内核日志里写的最后几行：\n    netd: step 3\n"));
    assertTrue(s, s.contains("netd: step 6\n") && !s.contains("step 2") && !s.contains("healthd") && !s.contains("servicemanager"));
  }

  /** 安卓 11 到 13：那一行里没有名字，也没有「... started service」；信号写数字。程序名对不上时给等它那段时间的行，并说明不一定 */
  @Test public void android13HasNoNameInTheLine() {
    boot();
    at(7.0, "init: starting service 'bpfloader'...");
    at(7.0, "init: SVC_EXEC service 'bpfloader' pid 241 (uid 0 gid 0+7 context default) started; waiting...");
    at(7.5, "LibBpfLoader: Loading ELF object /system/etc/bpf/x.o with 4 maps");
    at(7.9, "NetBpfLoad: === CRITICAL FAILURE LOADING BPF PROGRAMS ===");
    at(8.0, "init: Service 'bpfloader' (pid 241) received signal 11 waiting took 1.0 seconds");
    at(8.0, "init: Sending signal 9 to service 'bpfloader' (pid 241) process group...");
    at(8.0, "init: Service with 'reboot_on_failure' option failed, shutting down system.");
    at(8.0, "init: Got shutdown_command 'reboot,bpfloader-failed' Calling HandlePowerctlMessage()");
    String s = section();
    assertTrue(s, s.contains("服务 bpfloader 失败，让虚拟机重启了 1 次（开机第 8.0 秒）：它被信号 SIGSEGV 结束"));
    assertTrue(s, s.contains("原因是 reboot,bpfloader-failed\n  init 等它的那段时间里内核日志的最后几行（多半是它写的，不一定）："));
    assertTrue(s, s.contains("    NetBpfLoad: === CRITICAL FAILURE LOADING BPF PROGRAMS ===\n"));
  }

  /** critical 服务反复退出，init 自己中止重启 */
  @Test public void aCriticalServiceThatKeepsDying() {
    boot();
    for (int i = 0; i < 5; i++) {
      at(5 + i, "init: starting service 'surfaceflinger'...");
      at(5 + i, "init: Service 'surfaceflinger' (pid " + (300 + i) + ") received signal 6");
    }
    at(9.0, "init: critical process 'surfaceflinger' exited 4 times before boot completed");
    at(9.1, "init: InitFatalReboot: signal 6");
    at(9.2, "reboot: Restarting system with command 'bootloader'");
    assertTrue(section(), section().contains("服务 surfaceflinger 失败，让虚拟机重启了 1 次（开机第 9.0 秒）：它反复退出，最后一次被信号 SIGABRT 结束（程序自己发现出错，中止了）；init 记的原因是 bootloader\n"));
  }

  @Test public void aServiceThatCouldNotStart() {
    boot();
    at(4.0, "init: Command 'exec_start apexd-bootstrap' action=early-init (/system/etc/init/hw/init.rc:60) took 1ms and failed: Could not start exec service: Cannot find '/system/bin/apexd': No such file or directory");
    at(4.0, "init: Got shutdown_command 'reboot,bootloader,bootstrap-apexd-failed' Calling HandlePowerctlMessage()");
    String s = section();
    assertTrue(s, s.contains("init 自己让虚拟机重启了 1 次（开机第 4.0 秒）：没看到是哪个服务；重启前 1 秒内服务 apexd-bootstrap 没能启动，可能有关，不一定；init 记的原因是 reboot,bootloader,bootstrap-apexd-failed\n"));
    assertTrue(s, s.contains("Cannot find '/system/bin/apexd'"));
  }

  /** 真实日志里每次开机都有的一行（安卓 17，无关的），后面 1 秒内 init 因为 /data 自己重启：不能说是那个服务引起的 */
  @Test public void anUnrelatedServiceThatCouldNotStart() {
    boot();
    at(1.5, "init: Command 'exec_start init_dev_config' action=early-init (/system/etc/init/hw/init.rc:83) took 0ms and failed: Could not start exec service: Cannot expand path: property 'ro.vendor.init_dev_config.path' doesn't exist while expanding '${ro.vendor.init_dev_config.path}': No such file or directory");
    at(1.6, "init: Service 'bpfloader' (pid 241) exited with status 0 waiting took 0.1 seconds");
    at(2.4, "init: Got shutdown_command 'reboot,mount_userdata_failed' Calling HandlePowerctlMessage()");
    String s = section(), d = digest();
    assertTrue(s, s.contains("init 自己让虚拟机重启了 1 次（开机第 2.4 秒）：没看到是哪个服务；重启前 1 秒内服务 init_dev_config 没能启动，可能有关，不一定；init 记的原因是 reboot,mount_userdata_failed\n"));
    assertFalse(s, s.contains("服务 init_dev_config 失败"));
    assertTrue(d, d.contains("init 因 bpfloader 重启：没看到"));
    assertFalse("bpf 一节也不能怪它", d.contains("不是，是服务"));
  }

  /** 后来开起来了：照样说，但注明最后一次没再出现 */
  @Test public void theLastBootWasFine() {
    boot();
    netd1shot(5.6, 0.3, 515);
    boot();
    at(9.0, "init: starting service 'zygote'...");
    assertTrue(section(), section().contains("reboot,netd1shot-fail。最后一次开机里没再出现\n"));
  }

  /** 用户自己关机、重启：vold 那一行不是原因 */
  @Test public void aNormalRebootIsNotBlamed() {
    boot();
    at(300.0, "init: Received sys.powerctl='reboot,shell' from pid: 5000 (reboot)");
    at(300.0, "init: Got shutdown_command 'reboot,shell' Calling HandlePowerctlMessage()");
    at(300.1, "init: Service 'vold' (pid 271) received SIGKILL");
    at(300.1, "init: Service vold has 'reboot_on_failure' option and failed, shutting down system.");
    at(300.2, "reboot: Restarting system with command 'shell'");
    assertEquals("", section());
  }

  /** 日志太长只读头尾：后半段从关机中间开始时，不能怪到 vold 头上 */
  @Test public void aHoleInTheLogBeforeTheShutdown() {
    LogDigest.Reboots r = new LogDigest.Reboots();
    r.skip();
    r.add("init: Service 'vold' (pid 271) received SIGKILL", 0, 10);
    r.add("init: Service vold has 'reboot_on_failure' option and failed, shutting down system.", 0, 10);
    assertTrue(r.lines(true).isEmpty());
  }

  /** 内核自测 JIT 的结果、快慢放在「bpf 加载」这一节最前面；命令行里带着开关的那行不算 */
  @Test public void saysHowTheBpfCompilerDid() {
    LogDigest.Bpf b = new LogDigest.Bpf();
    for (String l : new String[] {"Kernel command line: um_bpf_jit=1", "um_bpf_jit: self test starts", "um_bpf_jit: arithmetic and jumps: 1199 instructions, 0x9ba8e24b, 8 CPUs",
        "um_bpf_jit: speed: 1.021 ns an instruction compiled, 9.120 interpreted", "um_bpf_jit: self test passed in 85 ms, the JIT is on"}) {
      assertFalse(l, LogDigest.isCrash("[    0.61] " + l));
      b.add("[    0.61] " + l, 0);
    }
    java.util.List<String> l = b.lines(null);
    org.junit.Assert.assertEquals("[编译 bpf 程序：self test starts, 编译 bpf 程序：speed: 1.021 ns an instruction compiled, 9.120 interpreted, 编译 bpf 程序：self test passed in 85 ms, the JIT is on]", l.subList(0, 3).toString());
    assertFalse(l.subList(3, l.size()).toString(), l.subList(3, l.size()).toString().contains("编译 bpf 程序"));
  }
}
