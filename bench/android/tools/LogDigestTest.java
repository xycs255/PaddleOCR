package com.xycs.vmbench;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.regex.Pattern;

/**
 * LogDigest（诊断摘要）的测试：普通 main 程序，不用 JUnit，不用 Android。
 *
 * <pre>
 * cd bench/android
 * javac -encoding UTF-8 -d /tmp/logdigest app/src/main/java/com/xycs/vmbench/{LogDigest,HostProcs,GpuVerdict,SlideLog}.java tools/LogDigestTest.java
 * java -cp /tmp/logdigest com.xycs.vmbench.LogDigestTest                 # 只跑合成日志
 * java -cp /tmp/logdigest com.xycs.vmbench.LogDigestTest ../../android/.work   # 再拿真实日志冒烟（目录里最大的 6 份 *.log，或直接给文件）
 * java -cp /tmp/logdigest com.xycs.vmbench.LogDigestTest --print         # 把合成日志的摘要打出来看
 * </pre>
 *
 * 合成日志（约 20 万行，全是编的）重现一次「同址模式开机」里见过的情形：SurfaceFlingerAIDL 每秒轮询 90 秒、
 * 50 秒没有任何输出、crash_dump64 夹在一堆 Untracked pid 里、composer3 很晚才 Found、boot_completed、
 * 不带时间的 vmnet 行、几百行 runs co-hosted、最后 UML 段错误退出。
 */
public final class LogDigestTest {
  /** 和 VmEngine.ERR_LINE 一样（这里不能引用 VmEngine：它依赖 Android） */
  static final Pattern ERR = Pattern.compile(
      "Kernel panic|BUG:|Oops|FATAL|InitFatalReboot|received signal|exited with status [1-9]|失败|出错|崩溃|注意：|Segmentation fault|Unable to|cannot |Failed to mount|G2 [a-z0-9_.]+ FAIL");
  static final String DEVICE = "App 版本 0.0-test，Android 99（API 99），TestCo TestPhone 1，testhw";

  static int pass, fail;

  static void ok(boolean cond, String what) {
    if (cond) {
      pass++;
    } else {
      fail++;
      System.out.println("  失败：" + what);
    }
  }

  /** 内核错误现场：行的样子和 arch/um/os-Linux/crash.c 写的一样 */
  static void faults() {
    List<String> l = new ArrayList<>();
    l.add("[   1.0] Linux version 7.2.0");
    l.add("[   9.0] cohost: fault #9: lost: signal 11 code 1 addr 0xdead pc 0x5000000000 lr 0x0");
    l.add("[   1.1] Linux version 7.2.0");  // 时间倒退：重启过，上一次的不算
    for (int no = 1; no <= 30; no++) {
      String h = String.format(Locale.ROOT, "[%6.1f] cohost: fault #%d: ", 13 + no / 10.0, no);
      l.add(h + "lost: signal 11 code 1 addr 0x5f000" + no + "000 pc 0x5000123456 lr 0x5000123000 sp 0x500100f000 esr 0x92000047 err -14 host 812/812");
      l.add(h + "pid 812 (RenderThread" + no + ") of 700 (ndroid.systemui) on cpu 3, in its borrower");
      // 另一个进程同时在报，行交错
      if (no == 2) l.add("[  13.2] cohost: fault #1: called from kgslpt_ioctl+0x10/0x40");
      l.add(h + "write to 0x5f000" + no + "000: vmalloc, no page table");
      l.add("[  16.5] [   16.500000] cohost: lost pid 812 (RenderThread): step=thread err=-1011, see fault #" + no);
      l.add("[  16.5] [   16.500000] kgslpt: lost pid 812 (RenderThread) of 700: gpu files 1 ctx 2 objs 31 bytes 1048576");
    }
    l.add("[  30.4] cohost: fault: that thread has stopped, the kernel goes on");
    String d = LogDigest.digest(l, DEVICE, ERR);
    has(d, "==内核错误现场==\n现场报告 30 次", "现场报告有自己的一节");
    has(d, "13.1 #1 lost: signal 11 code 1 addr 0x5f0001000 pc", "第一次给全：第一行");
    has(d, "write to 0x5f0001000: vmalloc", "第一次给全：地址");
    has(d, "called from kgslpt_ioctl", "交错的行归到它的编号");
    has(d, "write to 0x5f00030000: vmalloc", "最后一次给全");
    has(d, "16.0 #30 lost", "最后一次的第一行");
    has(d, " #5 lost: signal 11", "中间的有第一行");
    ok(!d.contains("write to 0x5f0005000"), "中间的只有第一行");
    has(d, "step=thread err=-1011, see fault #1\n", "丢进程的行");
    has(d, "gpu files 1 ctx 2", "GPU 的行");
    int a = d.indexOf("==内核错误现场=="), b = d.indexOf("==", a + 12);
    ok(b > a && b - a <= LogDigest.Faults.MAX + 200, "这一节有上限");
    ok(b > a && !d.substring(a, b).contains("0xdead"), "重启以前的不算");
    ok(!LogDigest.digest(Arrays.asList("[   1.0] cohost: heartbeat 60s"), DEVICE, ERR).contains("内核错误现场"), "没出事就没有这一节");
  }

  static void has(String d, String needle, String what) {
    ok(d.contains(needle), what + "（摘要里应该有「" + needle + "」）");
  }

  /** 摘要里某一节的正文 */
  static String sec(String d, String title) {
    int a = d.indexOf("==" + title);
    if (a < 0) return "";
    int b = d.indexOf("\n==", a + 2);
    return b < 0 ? d.substring(a) : d.substring(a, b);
  }

  static String lineWith(String text, String needle) {
    for (String l : text.split("\n")) if (l.contains(needle)) return l;
    return "";
  }

  // ---- 合成日志 ----

  static final class Synth {
    final List<String> lines = new ArrayList<>();
    final Random rnd = new Random(20240601);
    int cohost, cohostSh, sfLines, vmnet, suppressed, untracked;
    double sfFirst = -1, sfLast;

    void at(double t, String s) {
      lines.add(String.format(Locale.ROOT, "[%6.1f] %s", t, s));
    }

    void raw(String s) {
      lines.add(s);
    }

    void co(double t, int pid, String name) {
      at(t, "cohost: pid " + pid + " (" + name + ") runs co-hosted in host pid " + (pid + 1000));
      cohost++;
      if (name.equals("sh")) cohostSh++;
    }

    static final String[] WORDS = {"alpha", "bravo", "charlie", "delta", "echo", "foxtrot", "golf", "hotel", "india", "juliet",
      "kilo", "lima", "mike", "november", "oscar", "papa", "quebec", "romeo", "sierra", "tango"};
    static final String[] PROGS = {"sh", "sh", "sh", "sh", "sh", "sh", "toybox", "btfloader", "android.hardwar", "iptables-restor",
      "ip6tables-resto", "logcat", "getprop", "installd", "netd", "idmap2", "dex2oat64", "apexd"};

    /** 从 t0 到 t1 均匀铺 n 行普通日志（各种各样的行，相邻两行最多差零点几秒） */
    void fill(double t0, double t1, int n) {
      for (int i = 0; i < n; i++) {
        double t = t0 + (t1 - t0) * i / n;
        int k = rnd.nextInt(100);
        if (k < 45) {
          at(t, "type=1400 audit(" + (1700000000 + i) + "." + rnd.nextInt(999) + ":" + i + "): avc:  denied  { "
              + WORDS[rnd.nextInt(6)] + " } for comm=\"" + WORDS[rnd.nextInt(20)] + "\" scontext=u:r:" + WORDS[rnd.nextInt(20)] + ":s0 permissive=1");
        } else if (k < 80) {
          at(t, "init: " + WORDS[rnd.nextInt(20)] + " " + WORDS[rnd.nextInt(20)] + " " + WORDS[rnd.nextInt(20)] + " took " + rnd.nextInt(900) + "ms");
        } else if (k < 97) {
          at(t, "logd: " + WORDS[rnd.nextInt(20)] + "-" + WORDS[rnd.nextInt(20)] + "-" + WORDS[rnd.nextInt(20)] + "-" + WORDS[rnd.nextInt(20)] + " ok");
        } else if (k < 99) {
          co(t, 300 + cohost, PROGS[rnd.nextInt(PROGS.length)]);
        } else {
          raw("vmnet: tcp 10.0.2.15:" + (30000 + rnd.nextInt(9999)) + " -> 192.0.2." + rnd.nextInt(200) + ":443 open");
          vmnet++;
        }
      }
    }

    void build() {
      raw("渲染器：异步交换、异步合成、glBufferData 不等回话");
      raw("图形渲染器已就绪");
      raw("vmnet: listening on /cache/vmnet.sock");
      vmnet++;
      raw("运行模式：同址模式（cohost=all），4 核");
      raw("启动：mem=2048M ncpus=4 initrd=/data/boot-ramdisk.img reboot_exit ubd0r=system.img ubd1r=vendor.img ubd3=userdata.img kimage=shared cohost_layout=1");
      at(0.0, "Linux version 7.2.0-test (builder@example) (clang version 18.0.0) #1 SMP");
      at(0.0, "Co-hosted layout: guests below 0x5000000000, vmalloc up to 0x5fffffe000");
      at(0.0, "Userspace mode: SECCOMP");
      at(0.0, "Kernel image shared: 14684 KiB in the physmem file, cross-process check ok (0)");
      at(0.0, "Kernel command line: mem=2048M ncpus=4 initrd=/data/boot-ramdisk.img reboot_exit kimage=shared cohost_layout=1 root=/dev/ram0");
      at(0.1, "cohost: policy /system/bin/servicemanager,/system/bin/logd,ueventd,vold,apexd,surfaceflinger,/system/bin/app_process64, spawner tid 138");
      at(0.2, "Calibrating delay loop... 6000.00 BogoMIPS");
      at(0.3, "vinit: USB：声明 android.hardware.usb.accessory（system_server 因此启动 usb 服务；不声明 usb.host）");
      fill(0.2, 1.0, 400);
      co(1.0, 1, "init");
      fill(1.0, 12.0, 12000);
      at(12.0, "init: starting service 'zygote'...");
      co(12.1, 250, "app_process64");
      fill(12.1, 14.2, 2000);
      at(14.2, "init: starting service 'surfaceflinger'...");
      fill(14.2, 20.0, 5000);
      // (a) SurfaceFlingerAIDL 每秒 2~3 行，连着约 90 秒，中间夹着别的行
      for (int s = 0; s < 90; s++) {
        double t = 20.0 + s;
        int k = 2 + (s % 2);
        for (int j = 0; j < k; j++) {
          double tt = t + j * 0.3;
          at(tt, "ServiceManager: Waiting for service 'SurfaceFlingerAIDL' on '/dev/binder'... (try " + (s * 3 + j) + ")");
          sfLines++;
          if (sfFirst < 0) sfFirst = tt;
          sfLast = tt;
          fill(tt, tt + 0.3, 250);
        }
        if (s % 20 == 5) {
          at(t + 0.9, "cohost_exec_flush: " + (30 + s) + " callbacks suppressed");
          suppressed += 30 + s;
        }
      }
      fill(110.0, 112.7, 3000);
      at(112.7, "init: last line before the silence");
      // (b) 112.7 到 163.0 之间什么都没有
      at(163.0, "init: first line after the silence");
      at(163.2, "init: Service 'media' (pid 900) received signal 6");
      // (c) 163.5–165.9：10 个 crash_dump64 夹在 60 行 Untracked pid 里
      for (int i = 0; i < 10; i++) {
        double t = 163.5 + i * (2.4 / 9);
        co(t, 2000 + i, "crash_dump64");
        for (int j = 0; j < 6; j++) {
          at(t + 0.02 * (j + 1), "init: Untracked pid " + (3000 + i * 6 + j) + " exited with status 0");
          untracked++;
        }
      }
      fill(166.0, 170.0, 6000);
      at(170.0, "init: Control message: Processed ctl.start for 'idmap2d' from pid: 500 (system_server)");
      fill(170.0, 175.4, 9000);
      // (d)
      at(175.4, "servicemanager: Found android.hardware.graphics.composer3.IComposer/default in device VINTF manifest.");
      fill(175.4, 195.7, 38000);
      // (e)
      at(195.7, "init: processing action (sys.boot_completed=1) from (/system/etc/init/hw/init.rc:1234)");
      fill(195.7, 200.7, 5000);
      // 自动诊断：控制台先回显命令（里面什么关键字都有），再是结果
      at(200.7, "console:/ # echo ==自动诊断==; echo 崩溃次数：$(logcat -d -b crash | grep -c \"Process: \"); logcat -d | grep -E \"Abort message|>>> |Fatal signal\"; echo 开机动画结束：$(getprop service.bootanim.exit)");
      at(200.8, "==自动诊断==");
      at(200.9, "崩溃次数：3");
      at(201.0, "F/DEBUG   ( 2001): Abort message: 'composer never came up'");
      at(201.0, "F/DEBUG   ( 2001): >>> /system/bin/surfaceflinger <<<");
      at(201.1, "开机动画结束：1");
      at(201.2, "==自动诊断结束==");
      fill(201.2, 290.0, 58000);
      at(290.0, "F libc    : Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x10 in tid 2211 (RenderThread), pid 2100 (test.app)");
      fill(290.0, 296.2, 2000);
      at(296.2, "init: about to lose the console");
      raw("（虚拟机结束，运行 296.3 秒，退出码 139）");
    }
  }

  static void synthetic(boolean print) throws Exception {
    Synth s = new Synth();
    s.build();
    System.out.println("合成日志：" + s.lines.size() + " 行，同址行 " + s.cohost + "，vmnet 行 " + s.vmnet);
    ok(s.lines.size() >= 190_000 && s.lines.size() <= 230_000, "合成日志应该约 20 万行，实际 " + s.lines.size());
    ok(s.cohost >= 300, "合成日志里要有几百行 runs co-hosted，实际 " + s.cohost);

    long t0 = System.nanoTime();
    String d = LogDigest.digest(s.lines, DEVICE, ERR);
    double sec = (System.nanoTime() - t0) / 1e9;
    System.out.printf(Locale.ROOT, "合成日志摘要：%d 字符，%.2f 秒%n", d.length(), sec);
    if (print) System.out.println(d);

    ok(d.length() <= LogDigest.MAX_CHARS, "摘要不超过 24000 字符，实际 " + d.length());
    ok(d.length() > 3000, "摘要不该是空的");
    ok(sec < 5, "20 万行应该 5 秒内做完，实际 " + sec);
    for (String t : new String[] {"诊断摘要", "启动信息", "里程碑", "同址统计", "崩溃线索", "时间空档", "重复最多的行", "最后 120 行", "出错行"})
      has(d, "==" + t + "==", "小标题");
    has(d, DEVICE, "设备行");
    has(d, "日志：" + s.lines.size() + " 行", "行数");
    // 别的段把篇幅占满时（reserve 的上限是 16000），这几节也要在
    for (int reserve : new int[] {6300, 11_500, 16_000}) {
      String r = LogDigest.digest(s.lines, DEVICE, ERR, reserve);
      ok(r.length() <= LogDigest.MAX_CHARS - reserve + 3000 && !r.contains("超长截断"), "留 " + reserve + " 时基础摘要 " + r.length());
      for (String t : new String[] {"启动信息", "里程碑", "崩溃线索", "最后 120 行", "出错行"}) ok(sec(r, t).length() >= Math.min(sec(d, t).length(), 150), "留 " + reserve + " 时「" + t + "」有内容，实际 " + sec(r, t).length() + " / " + sec(d, t).length());
    }

    String info = sec(d, "启动信息");
    has(info, "启动：mem=2048M", "App 的启动行");
    has(info, "运行模式：同址模式（cohost=all），4 核", "运行模式行");
    has(info, "Kernel command line: mem=2048M", "内核命令行");
    has(info, "Linux version 7.2.0-test", "内核版本");
    has(info, "cohost: policy /system/bin/servicemanager", "策略行");
    has(info, "Co-hosted layout", "布局行");
    has(info, "Kernel image shared", "镜像共享行");
    has(info, "Userspace mode: SECCOMP", "用户态模式行");

    String ms = sec(d, "里程碑");
    ok(!ms.contains("没出现  "), "合成日志里每个里程碑都有：\n" + ms);
    ok(lineWith(ms, "cohost 策略").trim().startsWith("0.1 "), "策略行 0.1 秒");
    ok(lineWith(ms, "pid 1 同址").trim().startsWith("1.0 "), "pid 1 同址 1.0 秒");
    ok(lineWith(ms, "zygote 启动").trim().startsWith("12.0 "), "zygote 12.0 秒");
    ok(lineWith(ms, "system_server 出现").trim().startsWith("170.0 "), "system_server 170.0 秒：" + lineWith(ms, "system_server"));
    ok(lineWith(ms, "surfaceflinger 启动").trim().startsWith("14.2 "), "surfaceflinger 14.2 秒");
    ok(lineWith(ms, "composer3").trim().startsWith("175.4 "), "(d) composer3 Found 175.4 秒：" + lineWith(ms, "composer3"));
    ok(lineWith(ms, "第一次找不到").trim().startsWith("20.0 "), "(a) SurfaceFlingerAIDL 第一次找不到 20.0 秒");
    ok(lineWith(ms, "sys.boot_completed=1").trim().startsWith("195.7 "), "(e) boot_completed 195.7 秒");
    ok(lineWith(ms, "开机动画结束").trim().startsWith("201.1 "), "开机动画结束取结果行（不是回显的命令）：" + lineWith(ms, "开机动画结束"));
    ok(lineWith(ms, "崩溃次数").trim().startsWith("200.9 ") && lineWith(ms, "崩溃次数").endsWith("崩溃次数：3"), "崩溃次数取结果行：" + lineWith(ms, "崩溃次数"));
    ok(lineWith(ms, "UML 退出").contains("163.") == false && lineWith(ms, "UML 退出").contains("退出码 139") && lineWith(ms, "UML 退出").trim().startsWith("~296.2 "),
        "UML 退出：不带时间的行用前一行的时间：" + lineWith(ms, "UML 退出"));

    String co = sec(d, "同址统计");
    has(co, "runs co-hosted 共 " + s.cohost + " 行", "(g) 同址行总数");
    has(co, s.cohostSh + " sh", "sh 的个数");
    has(co, "10 crash_dump64", "crash_dump64 的个数");
    has(co, " android.hardwar", "被内核截成 15 个字符的名字照原样");
    has(co, "被抑制 " + s.suppressed + " 条", "callbacks suppressed 累加");
    ok(!co.contains("cohost_exec_flush"), "callbacks suppressed 的行不算进程序名");

    String cr = sec(d, "崩溃线索");
    has(cr, "(crash_dump64) runs co-hosted", "(c) crash_dump64");
    has(cr, "（×10，163.5–165.9 秒）", "(c) 10 个 crash_dump64 折成一行");
    has(cr, "init: Untracked pid", "(c) 上下文里看得到 Untracked pid");
    has(cr, "init: first line after the silence", "事件前 3 行上下文");
    has(cr, "Fatal signal 11 (SIGSEGV)", "原生崩溃");
    has(cr, "Abort message: 'composer never came up'", "Abort message");
    has(cr, ">>> /system/bin/surfaceflinger <<<", ">>> <<<");
    has(cr, "received signal 6", "signal N 不算，但 died/…：这里靠上下文带出");
    ok(!lineWith(cr, "  > ").isEmpty() && !cr.contains("  > [ 200.7]"), "回显的命令行不算崩溃事件");
    ok(cr.split("\n").length < 60, "崩溃线索不该很长：" + cr.split("\n").length + " 行");

    String gap = sec(d, "时间空档");
    has(gap, "112.7 → 163.0（50.3 秒）", "(b) 空档");
    has(gap, "有 1 处", "(b)(f) 只有这一处空档（不带时间的 vmnet 行不造成空档）");
    has(gap, "init: last line before the silence", "空档前的行");
    has(gap, "init: first line after the silence", "空档后的行");

    String rep = sec(d, "重复最多的行");
    String sf = lineWith(rep, "SurfaceFlingerAIDL");
    ok(sf.endsWith(String.format(Locale.ROOT, "（×%d，%.1f–%.1f 秒）", s.sfLines, s.sfFirst, s.sfLast)), "(a) 轮询折成一行，带次数和起止时间：" + sf);
    ok(s.sfLines >= 180 && s.sfLines <= 270 && s.sfLast - s.sfFirst > 88, "合成日志 (a) 的规模");
    ok(rep.split("\n").length <= 12, "重复最多的行最多 10 种");
    String all = d;
    ok(count(all, "Waiting for service 'SurfaceFlingerAIDL'") <= 4, "轮询行在整份摘要里只出现几次：" + count(all, "Waiting for service 'SurfaceFlingerAIDL'"));

    String tail = sec(d, "最后 120 行");
    has(tail, "（虚拟机结束，运行 296.3 秒，退出码 139）", "最后一行在");
    has(tail, "init: about to lose the console", "倒数第二行在");
    ok(tail.trim().endsWith("退出码 139）"), "最后 120 行按时间顺序，最后一行在最后");
    ok(tail.split("\n").length <= 123, "最后 120 行不超过 120 行");

    String er = sec(d, "出错行");
    has(er, "received signal 6", "出错行里有 received signal");
    ok(er.split("\n").length <= 32, "出错行最多 30 种");
    ok(!er.contains("$("), "回显的命令不算出错行");
    has(d, "vmnet: ", "(f) vmnet 行没丢（重复行或最后几行里看得到）");

    // 文件版：全读时和内存版一样
    File tmp = File.createTempFile("logdigest", ".log");
    tmp.deleteOnExit();
    try (Writer w = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
      for (String l : s.lines) {
        w.write(l);
        w.write('\n');
      }
    }
    t0 = System.nanoTime();
    String df = LogDigest.digest(tmp, 40L << 20, DEVICE, ERR);
    sec = (System.nanoTime() - t0) / 1e9;
    System.out.printf(Locale.ROOT, "文件版（%.1f MB，全读）：%d 字符，%.2f 秒%n", tmp.length() / 1048576.0, df.length(), sec);
    ok(df.equals(d), "文件版（全读）和内存版结果一样");
    ok(sec < 5, "文件版 5 秒内");

    // 文件比「最后一段」长：只读开头 512KB + 最后 2MB
    String dt = LogDigest.digest(tmp, 2L << 20, DEVICE, ERR);
    System.out.println("文件版（开头 512KB + 最后 2MB）：" + dt.length() + " 字符");
    ok(dt.length() <= LogDigest.MAX_CHARS, "截尾版不超过 24000");
    has(dt, "没看）", "说明中间跳过了");
    has(sec(dt, "启动信息"), "Kernel command line: mem=2048M", "截尾版仍有开头的启动信息");
    has(sec(dt, "最后 120 行"), "退出码 139", "截尾版仍有最后一行");
    ok(!sec(dt, "时间空档").contains("（"  + "2") || !sec(dt, "时间空档").contains(" → 2"), "跳过的那段不算时间空档：" + sec(dt, "时间空档"));
    has(sec(dt, "时间空档"), "没有超过", "截尾版里跳过的那段不算空档");
    tmp.delete();
  }

  static int count(String s, String needle) {
    int c = 0;
    for (int i = s.indexOf(needle); i >= 0; i = s.indexOf(needle, i + 1)) c++;
    return c;
  }

  // ---- 小东西和边角 ----

  static void units() {
    ok(LogDigest.tsOf("[ 123.4] x") == 123.4, "时间 [ 123.4]");
    ok(LogDigest.tsOf("[   0.2] x") == 0.2, "时间 [   0.2]");
    ok(LogDigest.tsOf("[12345.6] x") == 12345.6, "时间 [12345.6]");
    ok(Math.abs(LogDigest.tsOf("[    3.460000] cohost") - 3.46) < 1e-9, "内核自己的时间格式也认");
    ok(Double.isNaN(LogDigest.tsOf("vmnet: hi")), "没有时间");
    ok(Double.isNaN(LogDigest.tsOf("[abc] x")) && Double.isNaN(LogDigest.tsOf("[ 1.] x")) && Double.isNaN(LogDigest.tsOf("[") ) && Double.isNaN(LogDigest.tsOf("")), "不是时间的方括号");
    ok(LogDigest.bodyAt("[  12.3] [   12.300000] init: x") == "[  12.3] [   12.300000] ".length(), "两层时间戳都去掉");
    ok(LogDigest.norm("[  12.3] pid 82 at 0x7f00ab12 took 15ms", 9).equals("pid # at #x# took #ms"), "去数字：" + LogDigest.norm("[  12.3] pid 82 at 0x7f00ab12 took 15ms", 9));
    ok(LogDigest.isCrash("init: Service 'x' received signal 11 (SIGKILL)") && LogDigest.isCrash("a >>> b <<< c") && LogDigest.isCrash("x died")
        && !LogDigest.isCrash("avc:  denied  { read }")
        && LogDigest.crashLevel("init: starting service 'tombstoned'...") == 0 && LogDigest.crashLevel("init: Parsing file /system/etc/init/tombstoned.rc...") == 0
        && LogDigest.crashLevel("init: Service 'vendor.dlkm_loader' (pid 185) received signal 6 oneshot service took 0.19") == 2
        && LogDigest.crashLevel("init: Service 'idmap2d' (pid 459) received signal 9") == 0
        && LogDigest.crashLevel("cohost: pid 192 (crash_dump64) runs co-hosted in host pid 32097") == 1 && LogDigest.crashLevel("Kernel panic - not syncing") == 2 && !LogDigest.isCrash("signal handler (SIGNAL)") && !LogDigest.isCrash(">>> only"), "崩溃线索的判断");

    String[] lit = LogDigest.literals(ERR.pattern());
    ok(lit != null && lit.length == 16 && Arrays.asList(lit).contains("exited with status ") && Arrays.asList(lit).contains("cannot "), "出错行正则的固定文字：" + Arrays.toString(lit));
    ok(LogDigest.literals("a(b|c)") == null && LogDigest.literals("ab|\\d+") == null && LogDigest.literals("abc|x") == null
        && Arrays.equals(LogDigest.literals("abc?d|xyz+"), new String[] {"ab", "xyz"}), "看不懂的正则不筛");
    List<String> pe = Arrays.asList("[   1.0] a.c hit", "[   2.0] abc miss", "[   3.0] xyz9 hit");
    ok(sec(LogDigest.digest(pe, null, Pattern.compile("a\\.c|z[0-9]|(q)")), "出错行").contains("共 2 行"), "带括号的正则照常用");

    String e = LogDigest.digest(new ArrayList<String>(), DEVICE, ERR);
    ok(e.contains("（没有日志）") && e.contains(DEVICE) && e.contains("没出现"), "空日志也出摘要");
    ok(LogDigest.digest((List<String>) null, null, null).contains("==诊断摘要=="), "全是 null 也不崩");
    ok(LogDigest.digest(new File("/nonexistent/none.log"), 1000, DEVICE, null).contains("==诊断摘要=="), "文件不存在不抛异常");

    // 很长的行、乱码、时间倒退（虚拟机里重启）、很多种崩溃
    List<String> l = new ArrayList<>();
    char[] big = new char[50_000];
    Arrays.fill(big, 'x');
    l.add("[   1.0] " + new String(big));
    l.add("\u0000\u0001�[[[]]]");
    for (int i = 0; i < 300; i++) {
      l.add(String.format(Locale.ROOT, "[%6.1f] F libc: Fatal signal 11 (SIGSEGV) in tid %d (%s)", 2.0 + i * 40, i, "t" + Integer.toString(i, 36).replaceAll("[0-9]", "z") + "q"));
      for (int j = 0; j < 400; j++) l.add(String.format(Locale.ROOT, "[%6.1f] %s", 2.0 + i * 40 + j * 0.09, "filler " + new String(big, 0, 150)));
    }
    l.add("[   3.0] init: after reboot");
    String g = LogDigest.digest(l, DEVICE, ERR);
    ok(g.length() <= LogDigest.MAX_CHARS, "极端输入也不超过 24000，实际 " + g.length());
    has(g, "时间倒退 1 次", "时间倒退认出来");
    has(sec(g, "崩溃线索"), "共 300 个事件", "300 个不同的崩溃各算一个事件");
    has(sec(g, "崩溃线索"), "个没列", "超过 40 个的写还有 M 个没列");
    ok(count(sec(g, "崩溃线索"), "  > ") <= 40, "最多列 40 个事件，实际 " + count(sec(g, "崩溃线索"), "  > "));
    has(sec(g, "最后 120 行"), "init: after reboot", "极端输入的最后一行");
    ok(sec(g, "时间空档").split("\n").length <= 2 + 12 * 6, "空档最多 12 处");
    // 留余地：基础摘要压到 MAX_CHARS - reserve
    String gr = LogDigest.digest(l, DEVICE, ERR, 7000);
    ok(gr.length() <= LogDigest.MAX_CHARS - 7000, "留 7000 余地后基础摘要不超过 17000，实际 " + gr.length());
    // 调用方插完段落后 fit 保证总长不超：先去掉「最后 N 行」里旧的
    StringBuilder fb = new StringBuilder("==诊断摘要==\n头\n==M0 对比==\n");
    for (int i = 0; i < 100; i++) fb.append("插入行 ").append(i).append('\n');
    fb.append("==最后 120 行==\n");
    for (int i = 0; i < 120; i++) fb.append("[ 1.0] tail line ").append(i).append(" ").append("y".repeat(180)).append('\n');
    fb.append("==出错行==\nE1\n");
    String big2 = fb.toString();
    ok(big2.length() > LogDigest.MAX_CHARS - 1500 && big2.length() < LogDigest.MAX_CHARS + 6000, "构造的摘要接近上限，实际 " + big2.length());
    StringBuilder pad = new StringBuilder();
    while (big2.length() + pad.length() <= LogDigest.MAX_CHARS) pad.append("补一行\n");
    big2 = big2.replace("==最后 120 行==", pad + "==最后 120 行==");
    ok(big2.length() > LogDigest.MAX_CHARS, "插入后确实超了 " + big2.length());
    String fit = LogDigest.fit(big2);
    ok(fit.length() <= LogDigest.MAX_CHARS, "fit 之后不超过 24000，实际 " + fit.length());
    has(fit, "==M0 对比==", "fit 不动插入的段落");
    has(fit, "tail line 119", "fit 去掉的是最后 N 行里旧的，最后一行还在");
    has(fit, "==出错行==", "后面的段落还在");
    ok(!fit.contains("tail line 0 "), "最旧的一行被去掉了");
    ok(LogDigest.fit("abc").equals("abc"), "不超就原样");
  }


  // ---- v106 摘要里的噪声：测速输出不算崩溃、不进最后 120 行；运行模式取最后一次开机的 ----

  /** 用户 v106 摘要里出现过的样子（没拿到原文件时按那几行编的）：vmperf 的 STAT/PERF、交接计数、M0 对比表 */
  static final String[] V106_NOISE = {
    "STAT syscall_p0 cohost reaper registered 0 reaped 0 died 0 foreign 0",
    "STAT syscall_p0 policy 0 spin_us 20 ticks_per_us 2400",
    "STAT syscall_p0 cohost borrowers live 0 total 3",
    "syscall_p0 cohost reaper registered 0 reaped 0 died 0 foreign 0",
    "syscall_p1 cohost lost 0 early 0",
    "PERF cpu_loop 0.62 ns/op",
    "PERF syscall 52000 ns",
    "PERF-ENV kernel 7.2.99-rc4-android14-vm #47 SMP PREEMPT",
    "PERF-ENV cohost 1",
    "PERF-CH syscall 14 0 20",
    "手机：PERF syscall 120 ns",
    "测速结果（App 版本 106，4 核）：",
    "纯计算               0.6 ns/op      0.7 ns/op  慢 1.1 倍",
    "系统调用              120 ns       52000 ns  慢 433.3 倍",
    "交接计数（/proc/umlstat）：",
    "两种模式对比（越小越快）",
    "安全模式：12-12 10:00，4 核，测速程序不在同址里，开始时 CPU 3%，开机后 61 秒",
    "项目           手机    安全    同址    目标 判定",
    "系统调用     120ns  52.0us  1.2us  <1.0us 没达标",
    "判定：达标 = 到了目标；没达标 = 没到目标但比安全模式快（不超过 1.25 倍）；比安全慢 = 超过安全模式的 1.25 倍",
    "注意：同址那次测速程序自己不在同址里（/proc/cohost 里没有它），数字多半是安全模式的，所以不下判定",
    "su 0 sh -c 'mkdir -p /mnt/vmshare; cp /mnt/vmshare/vmperf /data/local/tmp/vmperf && /data/local/tmp/vmperf'",
    "su 0 sh /mnt/vmshare/vmscene.sh",
    // v121：fork 拆分（内核补丁 0075 / 0076 / 0077）：vmperf 的 PERF-SPAWN / PERF-KPROC / 调参，/proc/umlstat 里新增的 cohost 行
    "PERF-SPAWN fork_exit_wait 371 371 371 371 1645227599 28800000 740000 40000 66780000 900000 1150000000 9000000 55650000 700000 81620000 800000 33390000 400000 14840000 100000 222600000 3000000",
    "PERF-KPROC fork_exit_wait 1234 5120 33000 1500 600 0 0",
    "PERF-ENV spawn_tune spin_us 2000 cpus -1 mask 0xc0 pin_err 0 req_spin 90/100 spawner_spin 80/100",
    "PERF-ENV tlb_batch 1",
    "STAT syscall_p0 cohost spawn_n 371 child_n 371 binit_n 371 sync_n 371",
    "STAT syscall_p0 cohost spawn_ns wait 1645227599 28800000 lock 1000 50 wake 100000 900 clone 1100000000 9000000 ack 50000 700 child 200000 800 binit 90000 400 setup 40000 100 sync 600000 3000",
    "STAT syscall_p0 cohost spawn_avg_us wait 4434 lock 0 wake 0 clone 3000 ack 0 child 540 binit 220 setup 90 sync 600",
    "STAT syscall_p0 cohost spawn_tune spin_us 0 cpus 0 mask 0 pin_err 0 req_spin 0/0 spawner_spin 0/0",
    "STAT syscall_p0 cohost kproc vmas 1234 pte_kb 5120 held_pages 33000",
    "STAT syscall_p0 cohost tlb_mmaps total 1500 old 600 batched 3 saved 30",
  };

  static void noise() {
    ok(LogDigest.crashLevel("syscall_p0 cohost reaper registered 0 reaped 0 died 0 foreign 0") == 0, "died 0 是计数器，不是崩溃");
    ok(LogDigest.crashLevel("cohost reaper registered 1 reaped 0 died 2 foreign 0") == 1, "died 2 还是可能有关");
    ok(LogDigest.crashLevel("cohost reaper registered 0 reaped 0 died 0 foreign 0 died 3") == 1, "有一处 died 不是 0 就算");
    ok(LogDigest.crashLevel("x died") == 1 && LogDigest.crashLevel("x died 05") == 1 && LogDigest.crashLevel("died 0.5s") == 1, "别的 died 照旧");
    ok(LogDigest.crashLevel("died 0 but Fatal signal 11 (SIGSEGV)") == 2, "明确的崩溃字样不受计数器影响");
    // v125：自动诊断开始抓 tombstone 的 signal 行（VmEngine.autoDiagnose 的 grep）；命令行回显里的「signal [0-9]+ 」不能算崩溃
    ok(LogDigest.crashLevel("F/DEBUG   (  560): signal 11 (SIGSEGV), code 2 (SEGV_ACCERR), fault addr 0x0000007f5a3c1000") == 2, "tombstone 的 signal 行");
    ok(LogDigest.crashLevel("logcat -d -b crash -v brief|grep -E \"signal [0-9]+ |#0[0-9] \"|tail -30") == 0, "抓 signal 行的命令回显不算崩溃");
    ok(LogDigest.crashLevel("Binder: process died 0x1234") == 1 && LogDigest.crashLevel("x died 0:") == 1 && LogDigest.crashLevel("died 0 (foo)") == 0
        && LogDigest.crashLevel("died 0, foreign 0") == 0 && LogDigest.crashLevel("x died 0") == 0, "died 0x1 / died 0: 不是计数器，died 0 后面跟分隔符才是");
    for (String n : V106_NOISE) {
      ok(LogDigest.perfNoise(n, 0), "该算测速噪声：" + n);
      ok(LogDigest.perfNoise("[ 321.5] " + n, LogDigest.bodyAt("[ 321.5] " + n)), "带时间戳也算测速噪声：" + n);
    }
    for (String n : new String[] {"init: Service 'zygote' (pid 80) received signal 11", "[ 12.0] cohost: pid 192 (sh) runs co-hosted in host pid 3",
        "F libc: Fatal signal 11 (SIGSEGV), code 1 in tid 9 (Binder:1_1)", "init: starting service 'vold'...", "Kernel panic - not syncing: x"})
      ok(!LogDigest.perfNoise(n, 0), "别把真的日志当噪声：" + n);

    // 整份摘要：第一次开机（安全模式）→ 测速 → 第二次开机（同址模式）→ 最后还有测速输出和对比表
    List<String> l = new ArrayList<>();
    l.add("运行模式：安全模式（seccomp），4 核");
    l.add("附加内核参数：（无）");
    l.add("启动：mem=2048M ncpus=4 initrd=/x seccomp=on");
    l.add("[   0.0] Linux version 7.2.99-rc4-android14-vm (b@c) #47 SMP");
    l.add("[   0.0] Userspace mode: SECCOMP");
    l.add("[   0.1] Kernel command line: mem=2048M ncpus=4 root=/dev/ubda");
    l.add("[  10.0] init: starting service 'zygote'...");
    l.add("[ 100.0] init: sys.boot_completed=1");
    l.add("—— 虚拟机里要求重启：重新读 init_boot，再开机 ——");
    l.add("运行模式：同址模式（cohost=all），4 核");
    l.add("附加内核参数：（无）；运行模式补的：kimage=shared cohost_layout=1 cohost=all");
    l.add("启动：mem=2048M ncpus=4 initrd=/x seccomp=on kimage=shared cohost_layout=1 cohost=all");
    l.add("[   0.0] Linux version 7.2.99-rc4-android14-vm (b@c) #47 SMP");
    l.add("[   0.0] Userspace mode: COHOST");
    l.add("[   0.1] Kernel command line: mem=2048M ncpus=4 root=/dev/ubda kimage=shared cohost=all");
    l.add("[   0.2] cohost: policy all");
    l.add("[  12.0] init: starting service 'zygote'...");
    l.add("[ 150.0] init: sys.boot_completed=1");
    l.add("[ 160.0] init: real final line A");
    l.add("[ 161.0] logd: real final line B");
    for (String n : V106_NOISE) l.add(n);
    for (int i = 0; i < 30; i++) l.add("STAT syscall_p" + (i % 2) + " cohost reaper registered 0 reaped 0 died 0 foreign 0");
    l.add("PERF mmap_munmap 4100 ns");
    String d = LogDigest.digest(l, DEVICE, ERR);
    String crash = sec(d, "崩溃线索");
    ok(crash.contains("（没有）"), "测速输出不该出崩溃线索：\n" + crash);
    ok(!crash.contains("reaper") && !crash.contains("PERF"), "崩溃线索里没有 reaper / PERF：\n" + crash);
    String tail = sec(d, "最后 120 行");
    has(tail, "real final line A", "最后 120 行留着真的最后几行");
    has(tail, "real final line B", "最后 120 行留着真的最后几行 B");
    ok(!tail.contains("STAT ") && !tail.contains("PERF") && !tail.contains("两种模式对比") && !tail.contains("vmscene") && !tail.contains("vmperf") && !tail.contains("倍"),
        "最后 120 行里没有测速输出、对比表和命令回显：\n" + tail);
    ok(!sec(d, "重复最多的行").contains("STAT"), "重复最多的行里也没有 STAT");
    // 运行模式：取最后一次开机的，放在启动信息最前面
    String info = sec(d, "启动信息");
    ok(info.split("\n").length > 2 && info.split("\n")[1].startsWith("运行模式：同址模式（cohost=all），4 核"), "启动信息第一行是最后一次开机的运行模式：\n" + info);
    ok(!info.contains("安全模式"), "第一次开机的模式不在摘要里：\n" + info);
    ok(info.split("\n")[2].startsWith("附加内核参数：（无）；运行模式补的：kimage=shared"), "第二行是附加内核参数：\n" + info);
    has(info, "启动：mem=2048M ncpus=4 initrd=/x seccomp=on kimage=shared", "启动行也是最后一次开机的");
    has(info, "Userspace mode: COHOST", "内核用户态也是最后一次开机的");
    ok(!info.contains("Userspace mode: SECCOMP"), "第一次开机的 Userspace mode 不在摘要里");
    ok(info.contains("cohost: policy all"), "策略行");
    ok(d.indexOf("==启动信息==") < d.indexOf("==里程碑=="), "启动信息在里程碑前面");
    // 测速噪声只管弱线索：测速程序自己段错误是真证据，崩溃线索和最后 120 行里都要有
    List<String> pf = new ArrayList<>(Arrays.asList("[  1.0] init: a", "[  2.0] F libc: Fatal signal 11 (SIGSEGV), code 1 in tid 9 (vmperf)",
        "[  3.0] DEBUG: name: vmperf >>> /data/local/tmp/vmperf <<<", "[  4.0] STAT syscall_p0 cohost reaper registered 0 reaped 0 died 0 foreign 0", "[  5.0] init: b"));
    String dp = LogDigest.digest(pf, DEVICE, ERR);
    has(sec(dp, "崩溃线索"), "Fatal signal 11 (SIGSEGV)", "vmperf 自己崩了要进崩溃线索");
    has(sec(dp, "最后 120 行"), "Fatal signal 11", "也在最后 120 行");
    ok(!sec(dp, "最后 120 行").contains("STAT syscall_p0"), "弱噪声照旧不进最后 120 行");
    // 回显的命令行（带 $( 或 grep -）不进最后 120 行
    List<String> e = new ArrayList<>(Arrays.asList("[  1.0] init: a", "echo 崩溃次数：$(K|grep -c \"Process: \")", "logcat -d|grep -E \"x\"|head -4", "[  2.0] init: b"));
    String de = sec(LogDigest.digest(e, DEVICE, ERR), "最后 120 行");
    ok(!de.contains("$(") && !de.contains("grep -") && de.contains("init: b"), "控制台回显的命令不进最后 120 行：\n" + de);
  }

  // ---- 现场（自动诊断 + Settings 复现并抓崩溃）----

  static void feedAll(LogDigest.Scene sc, String... lines) {
    for (String l : lines) sc.feed(l);
  }

  /** 现场进行中夹进来的控制台杂音（audit/avc、服务日志、panic、回显、提示符）不收，feed 返回 false 让调用方照常处理 */
  static void sceneChatter() {
    LogDigest.Scene sc = new LogDigest.Scene();
    String avc = "type=1400 audit(1797072284.008:713): avc:  denied  { write } for  comm=\"HwBinder:477_4\" name=\"x\"";
    String[] chat = {avc, "logd: logdr: UID=0 GID=2000 PID=1628 n tail=0 logMask=10 pid=0 start=0ns deadline=0ns",
        "init: Service 'zygote' (pid 80) received signal 11", "libprocessgroup: Successfully killed process cgroup uid 0 pid 418 in 0ms",
        "servicemanager: Could not find x in the VINTF manifest.", "reboot: Restarting system", "Kernel panic - not syncing: Attempted to kill init!",
        "console:/ $ ", "> logcat -d|grep -E \"$V\"", "echo ==现场$(echo 结束)==", "F=\"CurrentFocus|FocusedApp\"; timeout 20 dumpsys window|grep -E \"$F\"",
        "cohost: pid 1469 (logcat) runs co-hosted in host pid 28338", "cohost_exec_flush: 8 callbacks suppressed", "binder: undelivered transaction 5, process died.",
        "BUG: unable to handle kernel paging request", "[  12.3] init: 夹进来的内核行", "[  12.4] type=1400 audit(1.2:3): avc:  denied  { read }"};
    ok(sc.feed("==现场开始:手动==") && sc.feed("==现场:repro=="), "开始");
    sc.feed("am rc=0");
    for (String l : chat) ok(!sc.feed(l), "杂音不收，交给普通日志：" + l);
    sc.feed("settings pid=4242 （空 = 没在跑）");
    for (String l : chat) ok(!sc.feed(l), "杂音不收（后面）：" + l);
    sc.feed("==现场:focus==");
    for (String l : chat) sc.feed(l);
    sc.feed("==现场:crash==");
    // logcat 的行（月-日 时:分:秒.毫秒 开头）是现场的，哪怕里面有 init、logd、avc 字样的服务名；avc 本身任何格式都不要
    ok(sc.feed("12-12 10:00:00.000   1   1 I init    : Service 'x' exited with status 0") && sc.feed("12-12 10:00:00.000   1   1 E AndroidRuntime: Process: com.android.settings, PID: 4"),
        "logcat 格式的行收");
    ok(!sc.feed("12-12 10:00:00.000   1   1 W auditd  : type=1400 audit(1.2:3): avc:  denied"), "logcat 格式的 avc 也不收");
    sc.feed("==现场:dmesg==");
    ok(sc.feed("[    5.000000] cohost: pid 5 died") && sc.feed("[    5.100000] Oops: 0002 [#1] SMP") && sc.feed("[    5.2] BUG: x"), "dmesg 段里的内核行收");
    ok(!sc.feed("[    5.3] audit: type=1400 audit(1.2:3): avc:  denied { read }"), "dmesg 段里的 avc 不收");
    sc.feed("==现场结束:手动==");
    String r = sc.section(6500);
    String repro = r.substring(r.indexOf("--repro"), r.indexOf("--focus") > 0 ? r.indexOf("--focus") : r.length());
    has(r, "settings pid=4242", "pid 行在 repro 里");
    ok(!r.contains("avc:") && !r.contains("logdr") && !r.contains("Kernel panic") && !r.contains("$(") && !r.contains("grep -") && !r.contains("console:/"),
        "杂音和回显没进现场：\n" + r);
    ok(!r.contains("CurrentFocus") && !r.contains("Android System"), "焦点那一段不会因为回显里的字样像有系统错误对话框");
    has(r, "（没有匹配的行）", "只有回显的段仍然是空的（没有匹配的行），不是回显垃圾");
    has(r, "cohost: pid 5 died", "dmesg 行");
    has(r, "AndroidRuntime: Process: com.android.settings", "logcat 行");
    ok(repro.contains("am rc=0"), "repro 里有 am 的输出：" + repro);

    // 空段不被回显顶替：第一次抓到的 vintf，第二次只有回显（被挡掉）就仍是空的，不盖掉第一次
    sc.clear();
    feedAll(sc, "==现场开始==", "==现场:vintf==", "12-12 10:00:00.000 1 1 W VintfObject: No kernel entry found", "==现场结束==");
    feedAll(sc, "==现场开始==", "==现场:vintf==", "logcat -d -b main,system -v threadtime|grep -E \"$V\"|cut -c1-420|head -12", "==现场结束==");
    has(sc.section(6500), "No kernel entry found", "第二次只有回显：第一次的 vintf 还在");
    // 小段排在大段前面：repro、control 不会被 crash 挤掉
    LogDigest.Scene big = new LogDigest.Scene();
    big.feed("==现场开始:手动==");
    for (String name : new String[] {"vintf", "repro", "control", "crash", "events"}) {
      big.feed("==现场:" + name + "==");
      for (int i = 0; i < 60; i++) big.feed(name + " 第 " + i + " 行 " + "y".repeat(150));
    }
    big.feed("==现场结束:手动==");
    String bs = big.section(LogDigest.SCENE_BUDGET);
    has(bs, "--repro", "repro 在");
    has(bs, "--control", "control 在");
    has(bs, "repro 第 0 行", "repro 的开头在");
    // 摘要预留：现场段加上别的段的余地不超过 MAX_CHARS 的一半（VmEngine.DIGEST_RESERVE 就是这么算的）
    ok(bs.length() + (LogDigest.MAX_CHARS / 2 - LogDigest.SCENE_BUDGET - 200) <= LogDigest.MAX_CHARS / 2, "现场段不超出预留，实际 " + bs.length());
  }

  // ---- v110 画面流畅度：控制台分段输出收进 Smooth，摘要里放在现场后面、启动信息前面 ----

  static final String[] SEG_NAMES = {"idle", "hswipe", "drawer", "settings"};

  /** 一段客户机输出（和 vmsmooth.sh 打出来的格式一致） */
  static String[] guestSeg(String name) {
    return new String[] {"==流畅:" + name + "==", "==流畅动作:" + (name.equals("idle") ? "idle" : "vscroll") + ":10:" + name + "==",
        "窗口 10.0s 帧 " + name.length() + "00；CPU 用户 33% 内核 20% 空闲 47%；切换 4100/s；CPU 压力 3%；同址 每秒 系统调用 90000 缺页 1200 切换 8000 新进程 2；每帧 系统调用 150 缺页 2.0 切换 13.3",
        "帧 543 卡顿 120(22.10%) p50 14ms p90 28ms p95 34ms p99 73ms；漏 vsync 40 慢 UI 12 慢发令 33 超期 77",
        "T n=100 p50=34.0 p90=54.0 p95=57.0 p99=59.0 max=60.0", "G n=99 p50=33.3 p90=50.0 p95=50.0 p99=50.0 max=50.0",
        "P n=99 p50=16.7 p90=33.3 p95=33.3 p99=33.3 max=33.3", "阶段 ms：起步 0.0 录制 0.0 等RT 0.0 同步 0.0 发令 32.9 交换 0.0；周期 16.7 间隔 1倍 49 2倍 25 3倍+ 25",
        "L n=49 p50=16.7 p90=16.7 p95=16.7 p99=16.7 max=16.7", "调度（运行/排队等 ms，上 CPU 次数）： main 500/40 ms 60 次; RenderThread 900/50 ms 300 次;",
        "SF totalFrames=543 missedFrames=40 clientCompositionFrames=12 "};
  }

  static void smooth() {
    LogDigest.Smooth sm = new LogDigest.Smooth();
    ok(sm.section(LogDigest.SMOOTH_BUDGET) == null, "没测过：不出这一段（没有空标题）");
    ok(!sm.feed("==流畅:idle==") && !sm.feed("帧 1") && !sm.feed("==流畅结束:手动==") && !sm.feed("==流畅度==") && !sm.feed("==流畅度结束=="), "没开始的时候什么都不收，旧版的「流畅度」标记也不是");
    ok(!sm.feed("echo ==流畅开始$(echo :手动)==") && !sm.running(), "命令回显不是标记");

    // 完整的一次：meta + 4 段，每段 App 再补渲染器和手机侧
    ok(sm.feed("==流畅开始:手动==") && sm.running(), "开始标记");
    ok(sm.section(LogDigest.SMOOTH_BUDGET).contains("（没收完）"), "还在收的时候标没收完");
    feedSm(sm, "==流畅:meta==", "kernel 7.2.99 nproc 8 load 0.1 0.2 0.3", "cmdline cohost=all ncpus=8 androidboot.qemu.vsync=30");
    ok(!sm.feed("[  12.3] init: 夹进来的内核行") && !sm.feed("type=1400 audit(1.2:3): avc:  denied  { read }") && !sm.feed("logd: x")
        && !sm.feed("su 0 sh -c 'echo $(date)'"), "杂音和回显不收，留给普通日志");
    for (String n : SEG_NAMES) {
      if (n.equals("settings")) feedSm(sm, "==流畅:launch==", "am rc=0 Status: ok TotalTime: 500");
      feedSm(sm, guestSeg(n));
    }
    ok(sm.feed("==流畅结束:手动==") && sm.endSeq() == 1 && sm.endTag().equals("手动") && !sm.running(), "结束标记");
    String hostText = "10.0 秒：客户机→主机 4000 条 1.2 MB；往返 900 次，每次主机耗时 0.80 ms；" + "x".repeat(900)
        + "；合成/送显到达间隔（毫秒档 <9、<13、<20、<28、<40、<60、≥60）：rcComposeAsync 300 次，平均 16.9 ms，分档 0/2/200/60/30/8/0";
    String phoneText = "编舞者间隔 <6ms 0 <10ms 0 <14ms 0 <20ms 500 <28ms 20 <40ms 10 ≥40ms 2；刷新率 120Hz×9；\n线程：vcpu0(n-8,核5) 812/9 ms；" + "y".repeat(500);
    for (String n : SEG_NAMES) {
      sm.put(n, 'h', hostText);
      sm.put(n, 'p', phoneText);
    }
    String d = sm.section(LogDigest.SMOOTH_BUDGET);
    ok(d.startsWith("==画面流畅度==\n"), "标题");
    for (String l : LogDigest.Smooth.LEGEND) has(d, l.substring(0, 12), "三行读法都在");
    ok(LogDigest.Smooth.LEGEND.length == 3, "读法正好 3 行");
    ok(d.length() <= LogDigest.SMOOTH_BUDGET + 250, "不超预算太多，预算 " + LogDigest.SMOOTH_BUDGET + "，实际 " + d.length());
    int last = -1;
    for (String n : SEG_NAMES) {
      int at = d.indexOf("--" + n + "：");
      ok(at > last, "段按顺序放：" + n);
      last = at;
    }
    ok(d.indexOf("--meta") < d.indexOf("--idle"), "meta 在最前");
    has(d, "cmdline cohost=all ncpus=8 androidboot.qemu.vsync=30", "meta 内容");
    has(d, "am rc=0 Status: ok", "Settings 段带着启动那一行");
    has(d, "p50=34.0", "T 分位数（每段客户机行靠前，预算里留得住）");
    has(d, "渲染器（主机侧）：", "渲染器块");
    has(d, "rcComposeAsync 300 次", "到达间隔在渲染器块的尾部，不被截掉");
    has(d, "手机侧：", "手机侧块");
    ok(!d.contains("==流畅动作") && !d.contains("avc:") && !d.contains("夹进来的内核行") && !d.contains("$("), "暗号、杂音没进来");
    ok(count(d, "渲染器（主机侧）：") == 4 && count(d, "手机侧：") == 4 && count(d, "客户机：") == 4, "4 段各 3 块");
    for (int budget : new int[] {6500, 4000, 2500}) {
      String db = sm.section(budget);
      ok(db.length() <= budget + 700, "预算 " + budget + " 时总长大致跟着缩，实际 " + db.length());
      has(db, "--settings", "预算小也每段都在");
      has(db, "--idle", "idle 也在");
    }

    // 缺数据：整段没测、客户机没收到、渲染器/手机侧没有
    LogDigest.Smooth part = new LogDigest.Smooth();
    feedSm(part, "==流畅开始:手动==");
    feedSm(part, guestSeg("idle"));
    feedSm(part, "==流畅结束:手动==");
    part.put("hswipe", 'h', "只有渲染器");
    String pd = part.section(LogDigest.SMOOTH_BUDGET);
    has(pd, "--meta：系统和显示--\n（没测）", "meta 缺：没测");
    has(pd, "--idle：主页静止--\n客户机：\n窗口 10.0s", "idle 的客户机行在");
    has(pd, "渲染器（主机侧）：\n（没测）", "idle 没补渲染器：没测");
    has(pd, "--hswipe：桌面横滑--\n客户机：\n（没收到）", "hswipe 客户机没收到");
    has(pd, "只有渲染器", "hswipe 的渲染器在");
    has(pd, "--drawer：应用抽屉竖滑--\n（没测）", "整段没测写一行");
    has(pd, "--settings：Settings 列表竖滑--\n（没测）", "settings 整段没测");
    ok(!pd.contains("（没收完）"), "收完了不标没收完");
    part.setNote("开机不满 10 分钟，着色器还在编译，数字会偏差");
    has(part.section(LogDigest.SMOOTH_BUDGET), "注意：开机不满 10 分钟，着色器还在编译，数字会偏差", "提醒写进去");

    // 没等到结束标记（看门狗）：收到的留着，标没收完；clear 之后什么都没有；新开始的一次盖掉上一次
    LogDigest.Smooth ab = new LogDigest.Smooth();
    feedSm(ab, "==流畅开始:手动==", "==流畅:idle==", "帧 5");
    ab.abort();
    ok(!ab.running(), "abort 后不在收了");
    has(ab.section(LogDigest.SMOOTH_BUDGET), "（没收完）", "abort：标没收完");
    has(ab.section(LogDigest.SMOOTH_BUDGET), "帧 5", "abort：收到的留着");
    feedSm(ab, "==流畅开始:手动==", "==流畅:idle==", "帧 77", "==流畅结束:手动==");
    ab.put("idle", 'h', "新的渲染器");
    String ad = ab.section(LogDigest.SMOOTH_BUDGET);
    ok(!ad.contains("帧 5\n") && ad.contains("帧 77") && !ad.contains("（没收完）"), "新一次盖掉上一次：" + ad);
    ab.clear();
    ok(ab.section(LogDigest.SMOOTH_BUDGET) == null, "clear 之后没有");

    // 放进摘要：现场之后、启动信息之前；总长在 MAX_CHARS 以内
    List<String> lines = new ArrayList<>();
    lines.add("[   0.1] Linux version 7.2.99 (x)");
    for (int i = 0; i < 400; i++) lines.add(String.format(Locale.ROOT, "[%6.1f] init: filler %d %s", 1.0 + i * 0.5, i, "z".repeat(120)));
    LogDigest.Scene sc = new LogDigest.Scene();
    feedAll(sc, "==现场开始:手动==", "==现场:repro==", "am rc=0", "==现场结束:手动==");
    String scs = sc.section(LogDigest.SCENE_BUDGET);
    int reserve = (LogDigest.MAX_CHARS / 2 - LogDigest.SCENE_BUDGET - 200) + scs.length() + d.length();
    String base = LogDigest.digest(lines, DEVICE, ERR, reserve);
    ok(base.length() <= LogDigest.MAX_CHARS - Math.min(reserve, LogDigest.MAX_CHARS * 2 / 3), "留的余地算上流畅度这一段，基础摘要 " + base.length());
    String full = LogDigest.insertTop(base, scs);
    full = LogDigest.insertTop(full, d);
    full = LogDigest.fit(full);
    int iScene = full.indexOf("==现场=="), iSmooth = full.indexOf("==画面流畅度=="), iBoot = full.indexOf("==启动信息==");
    ok(iScene >= 0 && iScene < iSmooth && iSmooth < iBoot, "顺序：现场 < 画面流畅度 < 启动信息：" + iScene + " " + iSmooth + " " + iBoot);
    ok(full.length() <= LogDigest.MAX_CHARS, "总长不超 " + LogDigest.MAX_CHARS + "，实际 " + full.length());
    has(full, "--settings：Settings 列表竖滑--", "放进去之后 4 段都在");
    has(sec(full, "最后 120 行"), "filler 399", "最后 120 行还在");
    // 没有现场时，流畅度直接在启动信息前面
    String only = LogDigest.insertTop(LogDigest.digest(lines, DEVICE, ERR), d);
    ok(only.indexOf("==画面流畅度==") < only.indexOf("==启动信息==") && only.indexOf("==诊断摘要==") < only.indexOf("==画面流畅度=="), "没有现场也在启动信息前面");
    ok(LogDigest.insertTop(only, null).equals(only), "没测过（null）不改摘要");
  }

  /** 真实长度的一段客户机输出：行的形状和 vmsmooth.sh（check-vmsmooth.sh --print 的假数据）打出来的一样，不填充 */
  static String[] realGuest(String name, boolean idle) {
    List<String> l = new ArrayList<>();
    l.add("==流畅:" + name + "==");
    l.add("==流畅动作:" + (idle ? "idle" : name.equals("hswipe") ? "hswipe" : "vscroll") + ":10:" + name + "==");
    l.add("窗口 10.0s 帧 543；CPU 用户 33% 内核 20% 空闲 47%；切换 4100/s；CPU 压力 3%；同址 每秒 系统调用 90000 缺页 1200 切换 8000 新进程 2；每帧 系统调用 150 缺页 2.0 切换 13.3");
    if (!idle) l.add("焦点 com.android.launcher3/com.android.launcher3.uioverrides.QuickstepLauncher");
    if (!idle) l.add("帧 543 卡顿 120(22.10%) p50 14ms p90 28ms p95 34ms p99 73ms；漏 vsync 40 慢 UI 12 慢发令 33 超期 77");
    l.add("T（最近）n=120 p50=34.0 p90=54.0 p95=57.0 p99=59.0 max=60.0");
    if (!idle) {
      l.add("G（最近）n=119 p50=33.3 p90=50.0 p95=50.0 p99=50.0 max=50.0");
      l.add("P（最近）n=106 p50=16.7 p90=33.3 p95=33.3 p99=33.3 max=33.3");
      l.add("调度（运行/排队等 ms，上 CPU 次数）： com.android.launcher3 500/40 ms 60 次; RenderThread 900/50 ms 300 次; surfaceflinger 300/20 ms 600 次; gfpiped 200/10 ms 900 次; gfpiped 100/5 ms 300 次;");
    }
    l.add("SF totalFrames=543 missedFrames=40 clientCompositionFrames=12 ");
    if (!idle) {
      l.add("阶段 ms：起步 0.0 录制 0.0 等RT 0.0 同步 0.0 发令 32.9 交换 0.0；周期 16.7 间隔 1倍 49 2倍 25 3倍+ 25");
      l.add("L（最近）n=126 p50=16.7 p90=16.7 p95=16.7 p99=16.7 max=16.7");
      l.add("gfpipe pipes 12,msgs 3400,bytes 880000;reads 3300,waits 12,sleeps 4;writes 3400,wake 3300,x 1;open 2,close 1,y 0;a 1,b 2,c 3;d 4,e 5,f 6;");
    }
    return l.toArray(new String[0]);
  }

  static final String REAL_HOST = "10.0 秒：客户机→主机 54321 条 12.3 MB，主机→客户机 20000 条 3.4 MB；"
      + "往返 9000 次，每次主机耗时 0.80 ms（超 1ms 的 1200 次），客户机耗时 0.55 ms（超 1ms 的 300 次）；栅栏等待 12 次；"
      + "客户机耗时分布 <0.1ms 100、<0.3ms 2000、<1ms 4000、<3ms 1500、<10ms 300、≥10ms 100（≥10ms 的多半是两帧之间闲着，不算进平均）；"
      + "主机耗时分布 <0.1ms 100、<0.3ms 2000、<1ms 4000、<3ms 1500、<10ms 300、≥10ms 100，最长 12.3 ms；"
      + "栅栏放行 500 次，平均 0.20 ms，最长 3.1 ms，分布 <1ms 400、<3ms 90、<10ms 9、≥10ms 1；"
      + "往返最多的调用（次数/主机平均 ms）：rcReadColorBuffer 12/3.40、rcCreateSyncKHR 600/0.90、rcComposeAsync 600/12.50、rcSetViewportFlag 400/0.01、"
      + "rcGetGLString 300/0.02、rcFlushWindowColorBuffer 200/0.10、rcCreateDisplayById 100/0.30、rcMakeCurrent 90/0.05、rcDestroySyncKHR 80/0.02、"
      + "rcGetFBParam 70/0.01、rcColorBufferCacheFlush 60/0.01、rcWaitSyncKHR 50/0.20、rcTriggerWait 40/0.01、rcSetDisplayColorTransform 30/0.01；"
      + "合成/送显到达间隔（毫秒档 <9、<13、<20、<28、<40、<60、≥60；≥500ms 的空闲间隔只进末档，不算平均和最长）：rcComposeAsync 300 次，平均 16.9 ms，最长 40.1 ms，分档 0/2/200/60/30/8/0；"
      + "rcFBPost 300 次，平均 16.9 ms，最长 40.1 ms，分档 0/2/200/60/30/8/0；全部 pipe 往返 9000 次 / 合成 300 次 = 每次合成对应 30.0 次（含应用自己的 GL 往返）";

  static final String REAL_PHONE = "编舞者间隔 n=580（ms） <6 0 <10 1 <14 3 <20 520 <28 40 <40 10 ≥40 6，最长 83；刷新率 120Hz×10\n"
      + "合计：虚拟机进程 运行 8200 ms（约 0.8 核）排队等 450 ms；App 运行 1500 ms（约 0.2 核）排队等 90 ms；所有子进程 CPU 合计 90%（约 0.9 核）\n"
      + "各核频率 MHz（最低/平均，4 次/秒）：c0 300/1200 c1 300/1300 c2 300/1100 c3 300/1250 c4 700/2100 c5 700/2200 c6 700/2300 c7 800/2800\n"
      + "发热等级 0→1\n"
      + "线程（运行/排队等 ms，nice，末次所在核，前 6）：虚拟机 vcpu0 812/9 n-8 c5；虚拟机 vmgfx-render 700/30 n-8 c6；虚拟机 gfpipe-post 400/80 n0 c1；"
      + "App smooth-probe 90/1 n0 c2；虚拟机 vcpu1 80/3 n-8 c4；App main 70/20 n-10 c7";

  static void smoothRealistic() {
    LogDigest.Smooth sm = new LogDigest.Smooth();
    feedSm(sm, "==流畅开始:手动==", "==流畅:meta==", "kernel 7.2.99 nproc 8 load 0.10 0.20 0.30",
        "cmdline cohost=all ncpus=8 seccomp=on androidboot.qemu.vsync=30 ",
        "  renderFrameRate=60.0 activeMode=1",
        "  refresh rate: 60.00 Hz (Active mode: {id=1, width=720, height=1280, fps=60.0, vsyncPeriod=16666666})",
        "[qemu.vsync]: [30]", "[debug.sf.hw]: [1]", "[ro.hwui.renderer]: [skiagl]");
    for (String n : SEG_NAMES) {
      if (n.equals("settings")) feedSm(sm, "==流畅:launch==", "am rc=0 Status: ok TotalTime: 500 ");
      feedSm(sm, realGuest(n, n.equals("idle")));
    }
    feedSm(sm, "==流畅结束:手动==");
    for (String n : SEG_NAMES) {
      sm.put(n, 'h', REAL_HOST);
      sm.put(n, 'p', REAL_PHONE);
    }
    String d = sm.section(LogDigest.SMOOTH_BUDGET);
    ok(d.length() <= LogDigest.SMOOTH_BUDGET + 600, "真实长度：不超预算太多，实际 " + d.length());
    // 区分「出帧慢 / 调度 / 节奏」的行都在（没有填充，这些行就是原来被单行 240 字和头 / 尾压缩切掉的）
    has(d, "qemu.vsync", "meta：qemu.vsync");
    has(d, "renderFrameRate=60.0", "meta：显示刷新率");
    has(d, "refresh rate: 60.00 Hz", "meta：合成服务的刷新率");
    ok(count(d, "调度（") == 3, "三个动作段各有一行调度：" + count(d, "调度（"));
    ok(count(d, "gfpiped 100/5 ms 300 次") == 3, "调度行尾部（最后一个线程）没被截掉：" + count(d, "gfpiped 100/5 ms 300 次"));
    ok(count(d, "SF totalFrames=543") == 4, "四段各有 SF：" + count(d, "SF totalFrames=543"));
    ok(count(d, "T（最近）n=120") == 4, "四段各有 T：" + count(d, "T（最近）n=120"));
    ok(count(d, "G（最近）n=119") == 3 && count(d, "P（最近）n=106") == 3, "三个动作段各有 G 和 P");
    ok(count(d, "合计：") == 4, "四段手机侧各有合计：" + count(d, "合计："));
    ok(count(d, "各核频率") == 4, "四段手机侧各有各核频率：" + count(d, "各核频率"));
    ok(count(d, "c7 800/2800") >= 3, "各核频率的最后一核在");
    ok(count(d, "往返最多的调用") >= 3, "三个动作段的渲染器各有往返最多的调用：" + count(d, "往返最多的调用"));
    ok(count(d, "rcSetDisplayColorTransform") >= 3, "往返最多的调用列表到最后一项");
    ok(count(d, "合成/送显到达间隔") >= 3 && count(d, "rcFBPost 300 次") >= 3, "到达间隔和送显那一项也在");
    ok(count(d, "主机耗时分布") >= 3, "主机耗时分布在");
    ok(count(d, "刷新率 120Hz×10") == 4, "编舞者那一行的刷新率在");
    ok(count(d, "发热等级 0→1") == 4, "发热等级在");
    ok(count(d, "焦点 com.android.launcher3/") == 3, "三个动作段各有焦点行：" + count(d, "焦点 com.android.launcher3/"));
    ok(!d.contains("…（"), "没有行被硬切（行尾「…」）");
    // 单行超过 240 字的没有（wrap 拆过）
    int maxLine = 0;
    for (String l : d.split("\n")) maxLine = Math.max(maxLine, l.length());
    ok(maxLine <= 240, "最长的一行 " + maxLine + " 字，没被 240 字上限切到");

    // 放进摘要：有流畅度时现场只留 SCENE_BUDGET_WITH_SMOOTH，总长在 MAX_CHARS 以内，现场、流畅度、最后 120 行都在
    List<String> lines = new ArrayList<>();
    lines.add("[   0.1] Linux version 7.2.99 (x)");
    for (int i = 0; i < 400; i++) lines.add(String.format(Locale.ROOT, "[%6.1f] init: filler %d %s", 1.0 + i * 0.5, i, "z".repeat(120)));
    LogDigest.Scene sc = new LogDigest.Scene();
    feedAll(sc, "==现场开始:手动==", "==现场:vintf==", "VINTF " + "v".repeat(300), "==现场:repro==", "am rc=0", "==现场:dmesg==", "[ 1.0] x", "==现场结束:手动==");
    String scs = sc.section(LogDigest.SCENE_BUDGET_WITH_SMOOTH);
    ok(scs.length() <= LogDigest.SCENE_BUDGET_WITH_SMOOTH + 300, "现场收窄后的长度 " + scs.length());
    has(scs, "--vintf", "收窄的现场还有头一段");
    int reserve = (LogDigest.MAX_CHARS / 2 - LogDigest.SCENE_BUDGET - 200) + scs.length() + d.length();
    String base = LogDigest.digest(lines, DEVICE, ERR, reserve);
    String full = LogDigest.fit(LogDigest.insertTop(LogDigest.insertTop(base, scs), d));
    ok(full.length() <= LogDigest.MAX_CHARS, "总长不超 " + LogDigest.MAX_CHARS + "，实际 " + full.length());
    ok(!full.contains("超长截断") && !full.contains("为了总长不超限"), "放得下，不用截断也不用去掉旧行：" + full.length());
    has(full, "--settings：Settings 列表竖滑--", "4 段都在");
    has(sec(full, "最后 120 行"), "filler 399", "最后 120 行还在");
  }

  static void smoothParse() {
    // 动作暗号解析（VmEngine.checkSmooth 用）
    String[] a = LogDigest.Smooth.actionOf("==流畅动作:hswipe:10:hswipe==");
    ok(a != null && a[0].equals("hswipe") && a[1].equals("10") && a[2].equals("hswipe"), "动作 秒 段名");
    a = LogDigest.Smooth.actionOf("  ==流畅动作:home:1:==  \r");
    ok(a != null && a[0].equals("home") && a[1].equals("1") && a[2].isEmpty(), "段名为空 = 只动手，前后空白不碍事");
    a = LogDigest.Smooth.actionOf("==流畅动作:vscroll:600:drawer==");
    ok(a != null && a[1].equals("60"), "秒夹在 60 以内");
    a = LogDigest.Smooth.actionOf("==流畅动作:vscroll:-5:drawer==");
    ok(a != null && a[1].equals("0"), "秒不小于 0");
    a = LogDigest.Smooth.actionOf("==流畅动作:idle:10==");
    ok(a != null && a[0].equals("idle") && a[2].isEmpty(), "只有动作和秒，没有段名");
    ok(LogDigest.Smooth.actionOf("==流畅动作:hswipe==") == null, "缺秒数不是暗号");
    ok(LogDigest.Smooth.actionOf("==流畅动作:hswipe:abc:x==") == null, "秒不是数字不是暗号");
    ok(LogDigest.Smooth.actionOf("A() { echo ==流畅动作:$1:$2:$3==; }") == null, "命令回显不是暗号");
    ok(LogDigest.Smooth.actionOf("echo ==流畅动作:$(echo hswipe):10:x==") == null, "带 $( 的伪造行不是暗号");
    ok(LogDigest.Smooth.actionOf("==流畅:idle==") == null && LogDigest.Smooth.actionOf("普通行") == null && LogDigest.Smooth.actionOf(null) == null, "别的行不是暗号");
    ok(LogDigest.Smooth.actionOf("==流畅动作:") == null && LogDigest.Smooth.actionOf("==流畅动作:==") == null, "残缺的暗号不炸");

    // wrap：短行不动，长行在分隔符处拆开，每行不超过 140（除非一项自己就更长），内容不丢
    ok(LogDigest.Smooth.wrap(null) == null && LogDigest.Smooth.wrap("短行").equals("短行") && LogDigest.Smooth.wrap("").equals(""), "短行 / null / 空");
    String longLine = "调度：" + String.join("；", java.util.Collections.nCopies(30, "线程名 123/45 ms 678 次"));
    String w = LogDigest.Smooth.wrap(longLine);
    boolean within = true;
    for (String l : w.split("\n")) within &= l.length() <= 140;
    ok(within && w.split("\n").length >= 4, "长行拆成几行：" + w.split("\n").length);
    ok(w.replace("\n", "").equals(longLine), "拆开不丢字");
    String noDelim = "x".repeat(500);
    ok(LogDigest.Smooth.wrap(noDelim).equals(noDelim), "没有分隔符的长行不动（交给 240 字上限）");
  }

  static void feedSm(LogDigest.Smooth sm, String... lines) {
    for (String l : lines) sm.feed(l);
  }


  // ---------------------------------------------------------------- GPU 直通探路（数据全是编的）

  static final String[] GPU_FAKE = {
    "G0 PASS env.page page=4096 kernel=6.1.99-fake arch=aarch64 selinux=u:r:untrusted_app:s0 seccomp=2 maps_max=65530 nofile=32768/32768 memtotal_kb=15900000 va_256g=ok va_64t=ok",
    "G0 PASS kgsl.open rdev=506:0 mode=0666",
    "G0 INFO kgsl.prop.device_info ok=1 size=40 chip_id=0x44050001 gpu_id=830 gmem_kb=3072",
    "G0 INFO kgsl.prop.gpu_model ok=1 size=32 model=Adreno_FAKE",
    "G0 INFO kgsl.prop.ubwc_mode ok=1 size=4 val=5",
    "G0 INFO kgsl.prop.vk_device_id err=EINVAL",
    "G0 PASS kgsl.prop devinfo=ok model=ok",
    "G0 INFO kgsl.xperm.1 GPUMEM_FREE_ID=EINVAL GPUOBJ_FREE=EINVAL GPUOBJ_INFO=EINVAL",
    "G0 INFO kgsl.xperm.2 PERFCOUNTER_QUERY=EACCES DRAWCTXT_DESTROY=EINVAL",
    "G0 PASS kgsl.xperm denied=PERFCOUNTER_QUERY(optional) notty=none allowed=11",
    "G0 PASS kgsl.ctx flags=0x00100000 ctx_id=3",
    "G0 PASS kgsl.mem alloc=ok map=ok rw=ok id=7 size=4096 mmapsize=4096 gpuaddr=0x1ff00000 addr=0x1ff00000 svm_identity=1 in_window=1 hint_honored=0 remap_same_addr=EBUSY remap_any=EBUSY free=ok",
    "G0 PASS lib.core unreadable=none absent=none mapper=mapper.qti.so",
    "G0 INFO lib.inventory total=34 readable=33 unreadable=1 bytes=96000000 closure_depth=3 maps_given=21",
    "G0 INFO lib.file name=libfake_denied.so size=1234 rd=EACCES elf=0 exec=EACCES sum=0000000000000000 src=needed",
    "G0 INFO lib.props ro.hardware.egl=adreno ro.hardware.vulkan=adreno ro.board.platform=fake8 ro.opengles.version=196610",
    "G0 INFO sys.inventory path=/sys/class/kgsl/kgsl-3d0/gpu_model rd=ok txt=Adreno_FAKE",
    "G0 PASS egl.info egl=1.5 gl_version=OpenGL_ES_3.2 renderer=Adreno_(TM)_FAKE es32=1 maxtex=16384",
    "G0 PASS vk.info inst=1.3.275 dev=Adreno_(TM)_FAKE api=1.3.0 vendor=0x5143",
    "G0 INFO ahb.support rgba8888=CGO rgbx8888=CGO rgb565=CG- fp16=CGO rgb10a2=CGO ycbcr=C-- blob=C--",
    "G0 PASS ahb.alloc w=1264 h=2780 stride=1280 pitch_eq=0",
    "G0 PASS ahb.dmabuf fds=1 ints=13 magic=GB01 fd0_dmabuf=1 fd0_size=14000000 row_match=1 sync=ok",
    "G0 PASS ahb.roundtrip same_desc=1 same_id=1 content=1",
    "G0 PASS ahb.kgsl_import import=ok info=ok map=ok content=1 free=ok",
    "G0 INFO display.modes hz=60,120 cur=120 size=1264x2780",
    "G0 INFO verdict gate=PASSTHROUGH_CANDIDATE scope=G0A routeH=OK display=unmeasured reason=none",
    "G0 done checks=24 pass=19 fail=0 skip=0",
  };

  static String gpuRaw(String... extra) {
    StringBuilder b = new StringBuilder();
    for (String l : GPU_FAKE) b.append(l).append('\n');
    for (String l : extra) b.append(l).append('\n');
    return b.toString();
  }

  static LogDigest.Gpu gpuWith(String raw) {
    LogDigest.Gpu g = new LogDigest.Gpu();
    g.set(raw);
    return g;
  }

  static void gpuSection() {
    // 1. 没数据
    ok(new LogDigest.Gpu().section(3000) == null, "Gpu 没测过 → null");
    LogDigest.Gpu g = new LogDigest.Gpu();
    g.set(null);
    ok(g.section(3000) == null, "set(null) 后仍是 null");
    g.set("");
    ok(g.section(3000) == null, "set(空串) 后仍是 null");
    g.set("普通行\n别的");
    ok(g.section(3000) == null, "没有 G0 行 → null");
    g.set(gpuRaw());
    ok(g.section(3000) != null, "有数据就有段");
    g.clear();
    ok(g.section(3000) == null, "clear 后 null");
    g.set(gpuRaw());
    g.set("没有 G0 行");
    ok(g.section(3000) == null, "再 set 一份没有 G0 行的 = 清空");

    // 2. 版式
    String s = gpuWith(gpuRaw()).section(LogDigest.GPU_BUDGET);
    ok(s.startsWith("==GPU 直通探路==\n"), "标题在最前");
    String[] ls = s.split("\n");
    ok(ls.length > 2 && ls[1].startsWith("GpuGate=PASSTHROUGH_CANDIDATE") && ls[1].contains("范围=G0A") && ls[1].contains("routeH=OK"), "第二行是 GpuGate，实际 " + ls[1]);
    for (String t : new String[] {"--环境--", "--kgsl--", "--库--", "--缓冲和 EGL--", "--节点--"}) has(s, t, "GPU 段分块 " + t);
    has(s, "未测（G0B）", "读法里写明 G0B 没测");
    int kg = s.indexOf("--kgsl--"), lb = s.indexOf("--库--"), mem = s.indexOf("svm_identity=1");
    ok(mem > kg && mem < lb, "svm_identity=1 在 kgsl 块里");
    ok(s.indexOf("--环境--") < kg && lb < s.indexOf("--缓冲和 EGL--") && s.indexOf("--缓冲和 EGL--") < s.indexOf("--节点--"), "分块顺序");
    ok(s.indexOf("lib.props") > s.indexOf("--环境--") && s.indexOf("lib.props") < kg, "lib.props 在环境块");
    ok(s.indexOf("ahb.kgsl_import") > s.indexOf("--缓冲和 EGL--") && s.indexOf("sys.inventory") > s.indexOf("--节点--"), "ahb 在缓冲块、sys.inventory 在节点块");
    ok(!s.contains("G0 PASS"), "行里不重复 G0 前缀");
    LogDigest.Gpu nov = gpuWith(gpuRaw().replace("G0 INFO verdict", "G0 INFO other"));
    ok(nov.section(3000).split("\n")[1].startsWith("GpuGate=未知"), "没有判决行 → GpuGate=未知");

    // 3. 预算
    ok(s.length() <= LogDigest.GPU_BUDGET + 120, "section(3000) 不超 3120，实际 " + s.length());
    String s8 = gpuWith(gpuRaw()).section(800);
    ok(s8.length() <= 800 + 120, "section(800) 不超 920，实际 " + s8.length());
    ok(s8.startsWith("==GPU 直通探路==") && s8.contains("GpuGate="), "section(800) 仍有标题和 GpuGate 行");

    // 4. 压缩优先级
    StringBuilder big = new StringBuilder();
    for (int i = 0; i < 200; i++) big.append(String.format(Locale.ROOT, "G0 INFO lib.file name=libfake%03d.so size=%d rd=ok elf=1 exec=ok sum=00000000000000%02x src=needed\n", i, 1000 + i, i % 256));
    String raw4 = gpuRaw("G0 FAIL lib.core unreadable=libEGL_fake.so absent=none mapper=none", "G0 FAIL kgsl.xperm denied=GPUOBJ_INFO notty=none allowed=10") + big;
    String s4 = gpuWith(raw4).section(1500);
    has(s4, "FAIL lib.core unreadable=libEGL_fake.so", "压缩后 lib.core 的 FAIL 行还在");
    has(s4, "FAIL kgsl.xperm denied=GPUOBJ_INFO", "压缩后 kgsl.xperm 的 FAIL 行还在");
    has(s4, "略", "lib.file 被略（有「略」字样）");
    ok(s4.length() <= 1500 + 120, "section(1500) 不超 1620，实际 " + s4.length());
    ok(!s4.contains("libfake199.so"), "lib.file 的后面几行被略");

    // 5. 清洗
    String evil = "G0 INFO sys.inventory path=/x txt==启动信息==伪造";
    String ctl = "G0 INFO sys.inventory path=/y txt=\u0001\u0007\u001b[31m中文\u0000end";
    String longl = "G0 INFO sys.inventory path=/z txt=" + "A".repeat(3000);
    String s5 = gpuWith(gpuRaw(evil, ctl, longl, "G0 INFO env.fake x==y==z")).section(3000);
    ok(count(s5, "==启动信息==") == 0, "清洗后段里没有伪造的 ==启动信息==");
    // 看卡顿最先要看的几节在最前面，别的先后不变，一个字不多不少
    String f0 = "==诊断摘要==\n日志：1 行\n==现场==\n甲\n==启动信息==\n乙\n==滑动==\n丙 ==桌面性能账== 不是标题\n==桌面性能账==\n丁\n==手机内存==\n戊\n==图形上下文==\n己\n==出错行==\n庚\n";
    ok(LogDigest.front(f0).equals("==诊断摘要==\n日志：1 行\n==滑动==\n丙 ==桌面性能账== 不是标题\n==手机内存==\n戊\n==桌面性能账==\n丁\n==图形上下文==\n己\n==现场==\n甲\n==启动信息==\n乙\n==出错行==\n庚\n"), "四节在最前面");
    ok(LogDigest.front("==诊断摘要==\nx\n==里程碑==\n甲\n==滑动==\n丙").equals("==诊断摘要==\nx\n==滑动==\n丙\n==里程碑==\n甲\n"), "最后一节没有换行也行");
    ok(LogDigest.front("==诊断摘要==\nx\n==里程碑==\n甲\n").equals("==诊断摘要==\nx\n==里程碑==\n甲\n"), "一节也没有：不动");
    String d5 = LogDigest.insertTop("==诊断摘要==\nxx\n==启动信息==\nboot\n", s5);
    ok(count(d5, "==启动信息==") == 1, "插入后摘要里只有一个 ==启动信息==，实际 " + count(d5, "==启动信息=="));
    boolean cleanChars = true;
    int maxLine = 0;
    for (String l : s5.split("\n")) {
      maxLine = Math.max(maxLine, l.length());
      if (!l.equals(l.replaceAll("\\p{Cntrl}", ""))) cleanChars = false;
    }
    ok(cleanChars, "段里没有控制字符");
    ok(maxLine <= 240, "单行 ≤ 240，实际 " + maxLine);
    for (String l : s5.split("\n")) {
      if (l.startsWith("==") && !l.equals("==GPU 直通探路==")) ok(false, "段里不该有别的 == 标题：" + l);
    }
    ok(s5.length() <= 3000 + 120, "有恶意行时仍不超预算，实际 " + s5.length());

    // 超 600 行只收前 600 行，不崩
    StringBuilder many = new StringBuilder();
    for (int i = 0; i < 5000; i++) many.append("G0 INFO lib.file name=x").append(i).append(" rd=ok\n");
    String sm = gpuWith(many.toString()).section(3000);
    ok(sm != null && sm.length() <= 3000 + 120, "5000 行输入不崩且不超预算");
  }

  /** 摘要里各段的顺序：现场 → 画面流畅度 → GPU 直通探路 → 启动信息；fit 之后 GPU 段还在 */
  /** 真实一轮的行数：15 条 kgsl.prop.<名> + 5 条 xperm + kgsl.mem（2 条 INFO + PASS）+ ctx。证据行（svm_identity 等）不能被明细挤掉 */
  static void gpuFull() {
    String[] names = {"device_info", "version", "gpu_model", "ubwc_mode", "highest_bank_bit", "uche_gmem_vaddr", "device_bitness", "vk_device_id",
        "speed_bin", "gaming_bin", "secure_ctxt", "secure_align", "min_access_len", "qtimer", "mmu_enable"};
    StringBuilder b = new StringBuilder();
    b.append("G0 PASS env.page page=4096 kernel=5.10.209-android12-9-fake selinux=u:r:untrusted_app:s0 seccomp=2\n");
    b.append("G0 PASS kgsl.open rdev=506:0 mode=0666\n");
    for (String n : names) b.append("G0 INFO kgsl.prop.").append(n).append(" ok=1 size=4 val=").append(n.length()).append(" hex=0102030405060708\n");
    b.append("G0 PASS kgsl.prop devinfo=ok model=ok\n");
    for (int i = 1; i <= 5; i++) b.append("G0 INFO kgsl.xperm.").append(i).append(" GPUMEM_FREE_ID=EINVAL GPUOBJ_FREE=EINVAL GPUOBJ_INFO=EINVAL\n");
    b.append("G0 INFO kgsl.xperm covered=12 untested=GPU_COMMAND,GPUOBJ_ALLOC,SYNCSOURCE_CREATE,TIMESTAMP_EVENT,TIMELINE_CREATE,WAITTIMESTAMP\n");
    b.append("G0 PASS kgsl.xperm denied=none notty=none allowed=12\n");
    b.append("G0 INFO kgsl.mem flags_out=0x10300010 cpumap_kept=1 gpuaddr=0x1000000000 va_addr=0x1000000000 addr=0x1000000000 info_after_map=1 svm_identity=1 in_window=1 hint_honored=0\n");
    b.append("G0 INFO kgsl.mem remap_same_addr=EBUSY remap_any=EBUSY\n");
    b.append("G0 PASS kgsl.mem alloc=ok map=ok rw=ok id=7 size=4096 mmapsize=4096 free=ok\n");
    b.append("G0 PASS kgsl.ctx flags=0x00100000 ctx_id=3 destroy=ok\n");
    b.append("G0 PASS lib.core unreadable=none absent=none mapper=mapper.qti.so found=egl,gles,vulkan\n");
    b.append("G0 INFO verdict gate=PASSTHROUGH_CANDIDATE complete=0 scope=G0A routeH=OK display=unmeasured reason=none\n");
    b.append("G0 done checks=9 pass=9 fail=0 skip=0\n");
    LogDigest.Gpu g = gpuWith(b.toString());
    String s = g.section(LogDigest.GPU_BUDGET);
    for (String k : new String[] {"svm_identity=1", "in_window=1", "remap_same_addr=EBUSY", "hint_honored=0", "kgsl.ctx", "kgsl.xperm covered=12", "devinfo=ok"})
      has(s, k, "整轮 kgsl 行数下证据行还在：" + k);
    ok(s.split("\n")[1].startsWith("GpuGate=PASSTHROUGH_CANDIDATE 不完整 范围=G0A") && !s.split("\n")[1].contains("?"), "不完整时 GpuGate 一行是纯枚举 + 中文「不完整」，实际 " + s.split("\n")[1]);
    g.setMeta("2026-12-13 07:40", true);
    String s2 = g.section(LogDigest.GPU_BUDGET);
    ok(s2.split("\n")[1].contains("时间=2026-12-13 07:40") && s2.split("\n")[1].contains("旧版本"), "带时间和旧版本标记，实际 " + s2.split("\n")[1]);
    LogDigest.Gpu legacy = gpuWith("G0 INFO verdict gate=PASSTHROUGH_CANDIDATE(\u4e0d\u5b8c\u6574) scope=G0A routeH=OK display=unmeasured reason=none\nG0 done checks=0 pass=0 fail=0 skip=0\n");
    ok(legacy.section(3000).split("\n")[1].startsWith("GpuGate=PASSTHROUGH_CANDIDATE 不完整 "), "旧格式（gate 后带括号）也显示成纯枚举 + 不完整，实际 " + legacy.section(3000).split("\n")[1]);
    g.set(b.toString());
    ok(!g.section(3000).contains("旧版本"), "set 之后清掉旧版本标记");
  }


  // ---------------------------------------------------------------- GPU 直通 G0B 探路（数据全是编的）

  static final String[] GPU_G0B_FAKE = {
    "G0 PASS exe.g0b.stage exit=0 ms=9000",
    "G0 INFO kgsl.prop.g0b ok=7 err=0 va64=0x4000000000 va64_expected=1",
    "G0 INFO kgsl.mem.matrix.4k_cpu wc=ok wb=ok uc=ok",
    "G0 INFO kgsl.mem.matrix.2m_nocpu wc=ok wb=ok uc=ok",
    "G0 PASS kgsl.mem.matrix ok=12/12 cpu_wb_4k=ok nocpu_ok=1",
    "G0 PASS kgsl.svm in_ok=5/5 id_ok=5 lo=0x1000000000 hi=0x4000000000 va64=0x4000000000 bis_exact=11 allocs=60",
    "G0 INFO kgsl.svm out_below=ENOMEM out_above=ENOMEM cross=ENOMEM unaligned=EINVAL len_mismatch=ERANGE partial=ENOMEM",
    "G0 PASS kgsl.sync src_create=ok fence=ok signal=ok poll_p50_us=2.1 poll_p99_us=5.0 n=200 pre_signaled=0 poll_timeouts=0",
    "G0 INFO kgsl.wait to1_p50_ms=1.1 to1_p99_ms=1.4 to5_p50_ms=5.1 to5_p99_ms=5.5 tv0=EBUSY wake_p50_us=60 n1=20 n5=20 nw=20",
    "G0 INFO kgsl.wait.restart_a sa_restart=1 ret=EINTR elapsed_ms=20 handler=3 retimed=1",
    "G0 INFO heap.matrix.dev_dma_heap_system open=ok alloc=ok mmap=ok sync=ok seek=ok import=ok info_va=in_256_512G cpumap=EINVAL free=ok",
    "G0 INFO heap.matrix nodes=3 alloc_ok=2 import_ok=2 shim_backend=system",
    "G0 INFO ahb.alloc.gpu w=1264 h=2780 stride=1280 usage_ok=1 stride_mod64=1",
    "G0 PASS trace.stage via=msg ms=26000",
    "G0 PASS trace.real proc=ok filt=ok kgsl_calls=420 total_calls=900 threads=5 dur_ms=22000 events_dropped=0 gl_gpucmd=30 vk_gpucmd=25",
    "G0 PASS trace.gl result=ok ver=OpenGL_ES_3.2_FAKE draws=21 readback=ok csum=00ff00ff",
    "G0 PASS ahb.egl_import cpu=ok gpu=ok",
    "G0 INFO trace.type kgsl=420 dmabuf=30 sync=20 dmaheap=0 ion=0 binder=300 other=130",
    "G0 INFO trace.cost trap_p50_ns=1500 trap_p99_ns=3200 svc_p50_ns=900 svc_p99_ns=2100 calib_n=2000 via=seccomp",
    "G0 INFO trace.fwd est_p50_us=3.2 est_p99_us=6.1 model=v1 gate=ok iter_kgsl_p50=40 frame_est_ms=0.13 frame_gate=ok review=0",
    "G0 INFO trace.verdict fwd=NEEDS_RULES unknown=1 denied=1 useaddr=0 heap_direct=0 map_user_mem=0 reason=unknown_cmd",
    "G0 INFO trace.cmd.01 cmd=GPU_COMMAND cls=kgsl val=0xc040094a n=240 err=0 sz=64 dir=rw p50_us=3.1 p99_us=21.0 max_us=40.0 shape=ptr@8,24,40 fdout=none",
    "G0 INFO trace.cmd.02 cmd=GPUOBJ_ALLOC cls=kgsl val=0xc0300945 n=60 err=2 sz=48 dir=rw p50_us=5.5 p99_us=18.0 max_us=33.0 shape=ptr@40 fdout=none",
    "G0 INFO trace.cmd.03 cmd=UNK_09_99 cls=kgsl val=0xc0100999 n=2 err=0 sz=16 dir=rw p50_us=1.0 p99_us=2.0 max_us=2.0 shape=none fdout=none",
    "G0 INFO trace.phase.gl_iter n=20 kgsl=800 ioctls=700 mmaps=3 kgsl_p50=40 kgsl_max=44 ms_p50=4.2",
    "G0 INFO trace.phase.vk_iter n=20 kgsl=500 ioctls=480 mmaps=1 kgsl_p50=25 kgsl_max=30 ms_p50=3.0",
    "G0 INFO trace.unknown.1 cmd=0xc0100999 type=0x09 nr=0x99 dir=rw size=16 n=2 ret=ok ptrs=none hex0=01020304",
    "G0 INFO trace.denied.1 cmd=PERFCOUNTER_GET err=EPERM n=2",
    "G0 INFO trace.field.1 cmd=GPU_COMMAND f=numcmds min=1 max=4 vals=1,2,4",
    "G0 INFO trace.fdout.1 cmd=SYNCSOURCE_CREATE_FENCE off=@4 n=20",
    "G0 INFO trace.mmap.kgsl n=40 len_min=4096 len_max=2097152 fixed=0 hint=40 in_svm=40 err=0 prot=rw",
    "G0 INFO trace.open.1 path=/dev/kgsl-3d0 cls=kgsl n=3 err=0",
    "G0 INFO trace.block n=2 max_ms=15.0 cmds=TIMELINE_WAIT:2 errs=ETIMEDOUT:1",
    "G0 PASS surf.stage ms=14000",
    "G0 PASS surf.loop default=ok",
    "G0 INFO surf.loop fps60=ok",
    "G0 INFO surf.loop.default hz=120 frames=300 submitted=300 completes=300 releases=297 latch_p50_ms=8.3 latch_p95_ms=8.6 latch_p99_ms=9.0 over2x=0 p2r_p50_ms=17.0 p2r_p99_ms=25.0 fr_ret=na eff_hz=120",
    "G0 INFO surf.loop.fps60 hz=60 frames=300 latch_p50_ms=16.6 latch_p95_ms=16.9 over2x=0 fr_ret=0 eff_hz=60 pass60=1",
    "G0 PASS mem.ramp peak_mb=256 freed=ok avail_recovered=1 killed=0 stop=limit ms=9000",
  };

  static String g0bRaw(String... extra) {
    StringBuilder b = new StringBuilder();
    for (String l : GPU_FAKE) {
      if (l.startsWith("G0 INFO verdict") || l.startsWith("G0 done")) continue;
      b.append(l).append('\n');
    }
    for (String l : GPU_G0B_FAKE) b.append(l).append('\n');
    for (String l : extra) b.append(l).append('\n');
    b.append("G0 INFO verdict gate=PASSTHROUGH_CANDIDATE complete=1 scope=G0B routeH=OK display=P1 g0b=PASS fwd=NEEDS_RULES reason=none\n");
    b.append("G0 done checks=30 pass=29 fail=0 skip=0\n");
    return b.toString();
  }

  static void gpuG0b() {
    String s = gpuWith(g0bRaw()).section(LogDigest.GPU_BUDGET);
    ok(s.startsWith("==GPU 直通探路==\n"), "G0B 段标题仍在最前");
    String gl = s.split("\n")[1];
    ok(gl.startsWith("GpuGate=PASSTHROUGH_CANDIDATE") && gl.contains("范围=G0B") && gl.contains("display=P1") && gl.contains("g0b=PASS") && gl.contains("fwd=NEEDS_RULES"), "GpuGate 行带范围 / display / g0b / fwd，实际 " + gl);
    ok(s.contains("--G0B--") && s.indexOf("--G0B--") > s.indexOf("--节点--"), "G0B 块在节点块后面");
    has(s, "系数是占位", "G0B 的读法写明估计是占位");
    ok(!s.contains("未测（G0B）"), "跑过 G0B 读法里不再写「未测（G0B）」");
    ok(s.length() <= LogDigest.GPU_BUDGET + 160, "G0B 段不超 GPU_BUDGET，实际 " + s.length());
    String blk = s.substring(s.indexOf("--G0B--"));
    // 压成一行一个的 ioctl 表
    has(blk, "ioctl GPU_COMMAND n=240 p50=3.1us p99=21.0us sz=64", "ioctl 表一行一个（n / p50 / p99）");
    has(blk, "ioctl GPUOBJ_ALLOC n=60 err=2 p50=5.5us", "出错的 cmd 带 err");
    ok(!blk.contains("shape=") && !blk.contains("max_us="), "ioctl 表去掉 shape / max");
    has(blk, "phase gl_iter n=20 kgsl_p50=40", "各阶段稳态 kgsl 调用数");
    has(blk, "est_p50_us=3.2", "转发估计（对着 10 us 门槛）");
    has(blk, "kgsl_calls=420", "追踪总览");
    has(blk, "latch_p50_ms=8.3", "出图 latch p50");
    has(blk, "latch_p99_ms=9.0", "出图 latch p99");
    has(blk, "releases=297", "出图释放计数");
    // 未知 / 被拒放最前
    ok(blk.indexOf("trace.unknown.1") >= 0 && blk.indexOf("trace.unknown.1") < blk.indexOf("trace.real"), "unknown 在追踪总览前面");
    ok(blk.indexOf("trace.denied.1") >= 0 && blk.indexOf("trace.denied.1") < blk.indexOf("trace.real"), "denied 在追踪总览前面");
    ok(blk.indexOf("trace.verdict") > blk.indexOf("trace.real") && blk.indexOf("trace.verdict") < blk.indexOf("ioctl GPU_COMMAND"), "总览 → 初判 → ioctl 表");
    // kgsl 块的 G0B 证据
    String kg = s.substring(s.indexOf("--kgsl--"), s.indexOf("--库--"));
    has(kg, "kgsl.svm in_ok=5/5", "svm 证据在 kgsl 块");
    has(kg, "kgsl.sync src_create=ok", "sync 证据在 kgsl 块");
    // 只有 G0A 的数据没有 G0B 块
    String a = gpuWith(gpuRaw()).section(LogDigest.GPU_BUDGET);
    ok(!a.contains("--G0B--") && a.contains("未测（G0B）"), "没跑过 G0B 就没有 G0B 块、读法照旧");
    ok(a.length() <= 3000 + 160, "G0A 数据的段仍然不长，实际 " + a.length());
    // 失败行永远排前
    String f = gpuWith(g0bRaw("G0 FAIL trace.gl result=bad reason=timeout", "G0 SKIP surf.loop reason=no_surface")).section(LogDigest.GPU_BUDGET);
    String fb = f.substring(f.indexOf("--G0B--"));
    ok(fb.indexOf("FAIL trace.gl") >= 0 && fb.indexOf("FAIL trace.gl") < fb.indexOf("trace.unknown.1") && fb.indexOf("SKIP surf.loop") < fb.indexOf("trace.unknown.1"), "G0B 块里 FAIL / SKIP 在 unknown 前面");
    // 预算紧：标题 + GpuGate 还在；失败行不丢
    String t = gpuWith(g0bRaw("G0 FAIL trace.real proc=ok reason=watchdog")).section(1800);
    ok(t.length() <= 1800 + 160, "section(1800) 不超 1960，实际 " + t.length());
    ok(t.contains("FAIL trace.real proc=ok reason=watchdog") && t.contains("GpuGate="), "预算紧时 trace.real 的 FAIL 行还在");
    // 清洗：追踪行里伪造的标题
    String e = gpuWith(g0bRaw("G0 INFO trace.unknown.2 cmd==启动信息==x type=0x09", "G0 INFO trace.open.2 path=/dev/\u0001中文==x==")).section(LogDigest.GPU_BUDGET);
    ok(count(e, "==启动信息==") == 0, "追踪行里的 ==启动信息== 被拆开");
    for (String l : e.split("\n")) {
      if (l.startsWith("==") && !l.equals("==GPU 直通探路==")) ok(false, "段里不该有别的 == 标题：" + l);
      ok(l.length() <= 240, "单行 ≤ 240：" + l.length());
    }
    // 行数：G0B 一整份（约 1000 行）不崩
    StringBuilder many = new StringBuilder(g0bRaw());
    for (int i = 0; i < 1500; i++) many.append("G0 INFO trace.open.").append(i).append(" path=/dev/x").append(i).append(" cls=other n=1 err=0\n");
    String big = gpuWith(many.toString()).section(LogDigest.GPU_BUDGET);
    ok(big != null && big.length() <= LogDigest.GPU_BUDGET + 160, "1500 行追踪明细不崩且不超预算，实际 " + big.length());
    // condense 单测
    ok(LogDigest.Gpu.condense("trace.cmd.01", "INFO trace.cmd.01 cmd=X cls=dmabuf n=3 err=0 sz=8 p50_us=1.0 p99_us=2.0").equals("ioctl X(dmabuf) n=3 p50=1.0us p99=2.0us sz=8"), "condense 非 kgsl 类别带括号，实际 " + LogDigest.Gpu.condense("trace.cmd.01", "INFO trace.cmd.01 cmd=X cls=dmabuf n=3 err=0 sz=8 p50_us=1.0 p99_us=2.0"));
    ok(LogDigest.Gpu.condense("trace.cmd.01", "garbage").equals("garbage"), "condense 没有 cmd= 原样");
    ok(LogDigest.Gpu.condense("trace.phase.gl_first", "INFO trace.phase.gl_first n=1 kgsl=300 ioctls=290 mmaps=5 kgsl_p50=300 kgsl_max=300 ms_p50=120").startsWith("phase gl_first n=1 kgsl_p50=300"), "condense phase");
    // 摘要整体顺序：G0B 段仍在启动信息前面，fit 之后还在
    LogDigest.Gpu gp = gpuWith(g0bRaw());
    String gps = gp.section(LogDigest.GPU_BUDGET);
    int reserve = LogDigest.SMOOTH_BUDGET + LogDigest.GPU_BUDGET + 4000;
    List<String> lines = new ArrayList<>();
    for (int i = 0; i < 4000; i++) lines.add("12:00:" + String.format(Locale.ROOT, "%02d", i % 60) + " I boot: line " + i);
    String d = LogDigest.insertTop(LogDigest.digest(lines, DEVICE, ERR, reserve), gps);
    String fit = LogDigest.fit(d);
    ok(fit.length() <= LogDigest.MAX_CHARS && fit.contains("--G0B--") && fit.indexOf("==GPU 直通探路==") < fit.indexOf("==启动信息=="), "G0B 段 fit 之后还在、在启动信息前面");
  }

  static void gpuOrder() {
    LogDigest.Scene sc = new LogDigest.Scene();
    feedAll(sc, "==现场开始==", "==现场:vintf==", "VintfObject: No kernel entry found for kernel version 7.2.99", "==现场结束==");
    LogDigest.Smooth sm = new LogDigest.Smooth();
    feedSm(sm, "==流畅开始:手动==", "==流畅:meta==", "refresh 60 Hz", "==流畅:idle==", "T p50=8", "==流畅结束:手动==");
    LogDigest.Gpu gp = gpuWith(gpuRaw());
    String scs = sc.section(LogDigest.SCENE_BUDGET), sms = sm.section(LogDigest.SMOOTH_BUDGET), gps = gp.section(LogDigest.GPU_BUDGET);
    ok(scs != null && sms != null && gps != null, "三段都有内容");
    int reserve = LogDigest.SMOOTH_BUDGET + LogDigest.GPU_BUDGET + 4000;
    List<String> lines = new ArrayList<>();
    for (int i = 0; i < 4000; i++) lines.add("12:00:" + String.format(Locale.ROOT, "%02d", i % 60) + " I boot: line " + i);
    String d = LogDigest.digest(lines, DEVICE, ERR, reserve);
    d = LogDigest.insertTop(d, scs);
    d = LogDigest.insertTop(d, sms);
    d = LogDigest.insertTop(d, gps);
    int a = d.indexOf("==现场=="), b = d.indexOf("==画面流畅度=="), c = d.indexOf("==GPU 直通探路=="), e = d.indexOf("==启动信息==");
    ok(a >= 0 && b > a && c > b, "现场 < 画面流畅度 < GPU 直通探路，实际 " + a + " " + b + " " + c);
    ok(e < 0 || c < e, "GPU 直通探路在启动信息前面");
    String f = LogDigest.fit(d);
    ok(f.length() <= LogDigest.MAX_CHARS, "fit 后不超 MAX_CHARS，实际 " + f.length());
    ok(f.contains("==GPU 直通探路=="), "fit 后 GPU 段还在");
  }

  static void scene() {
    LogDigest.Scene sc = new LogDigest.Scene();
    ok(sc.section(6500) == null, "没抓过现场：不出这一段（没有空标题）");
    ok(!sc.feed("[  1.0] 内核行") && !sc.feed("普通行") && !sc.feed("==现场:vintf==") && !sc.feed("==现场结束=="), "没开始的时候什么都不收");
    ok(sc.section(6500) == null, "还是 null");
    // 键入的命令回显带 $(echo …)，不是标记
    ok(!sc.feed("echo ==现场$(echo 开始)==") && !sc.feed("S(){ echo ==现场$(echo :$1)==; }"), "命令回显不是标记");
    ok(sc.section(6500) == null, "回显之后仍然是 null");

    // 自动诊断那一次：收 4 段
    ok(sc.feed("==现场开始==") && sc.running(), "开始标记");
    ok(sc.section(6500).contains("（没收完）"), "还在收的时候标没收完");
    feedAll(sc, "==现场:vintf==",
        "12-12 10:00:00.000 1 1 W VintfObject: VintfObject.verifyWithoutAvb() returns 1: No kernel entry found for kernel version 7.2.99",
        "12-12 10:00:00.000 1 1 E Build: Vendor interface is incompatible, error=1");
    ok(!sc.feed("[  12.3] init: 夹进来的内核行"), "现场进行中夹进来的内核行不收（留给普通日志）");
    feedAll(sc, "==现场:meta==", "7.2.99-rc4-android14-vm", "ro.build.type=userdebug", "ro.treble.enabled=true");
    feedAll(sc, "==现场:focus==", "  mCurrentFocus=Window{1 u0 Android System}");
    feedAll(sc, "==现场:crashcount==", "crash缓冲行数=0 Process行数=0", "main: ring buffer is 1 MiB (1048576 B)");
    ok(sc.feed("==现场结束==") && sc.endSeq() == 1 && sc.endTag().isEmpty() && !sc.running(), "自动诊断结束标记，没有「手动」标签");
    String a = sc.section(6500);
    ok(a.startsWith("==现场==\n") && !a.contains("没收完"), "收完了：" + a);
    has(a, "No kernel entry found for kernel version 7.2.99", "VINTF 原因");
    has(a, "Android System", "焦点");
    ok(a.indexOf("--vintf") < a.indexOf("--focus") && a.indexOf("--focus") < a.indexOf("--meta") || a.indexOf("--vintf") < a.indexOf("--meta"), "按优先级排：vintf 在最前");
    ok(!a.contains("没抓到"), "只有自动诊断时，不预期崩溃堆栈那些段：" + a);
    ok(!a.contains("内核行"), "内核行没进来");

    // 第二次自动诊断：vintf 这回是空的（logd 里被挤掉了）不盖掉第一次的；meta 有新内容就盖掉
    feedAll(sc, "==现场开始==", "==现场:vintf==", "==现场:meta==", "ro.build.type=userdebug", "sys.boot_completed=1", "==现场结束==");
    String a2 = sc.section(6500);
    has(a2, "No kernel entry found", "后来是空的不盖前面的");
    has(a2, "sys.boot_completed=1", "后来有内容的盖掉");
    ok(!a2.contains("ro.treble.enabled"), "meta 是后来那份");

    // 手动抓：开始标记带标签；缺的段写没抓到；dmesg 段里的 [时间] 行要收
    sc.clear();
    ok(sc.section(6500) == null, "clear 之后没有");
    feedAll(sc, "==现场开始:手动==", "==现场:repro==", "am rc=0", "settings pid= （空 = 没在跑）",
        "==现场:crash==", "crash 缓冲 7 行，Process: 2 个", "12-12 10:00:01.000  100  100 E AndroidRuntime: FATAL EXCEPTION: main",
        "12-12 10:00:01.000  100  100 E AndroidRuntime: Process: com.android.settings, PID: 4242",
        "12-12 10:00:01.000  100  100 E AndroidRuntime: Caused by: java.lang.NullPointerException: x",
        "==现场:dmesg==", "[    5.000000] cohost: pid 5 died", "[    6.000000] cohost: lost 1");
    ok(sc.section(6500).contains("（没收完）"), "没有结束标记：没收完");
    ok(sc.feed("==现场结束:手动==") && sc.endSeq() == 3 && "手动".equals(sc.endTag()), "手动结束：endSeq 增加、标签是手动");
    String m = sc.section(6500);
    ok(!m.contains("没收完"), "收完了不标没收完");
    has(m, "cohost: pid 5 died", "dmesg 段里的时间行收了");
    has(m, "（没抓到：vintf）", "手动抓取预期有 vintf 段");
    has(m, "（没抓到：events）", "没抓到的段按名字写");
    has(m, "（没抓到：dropbox）", "没抓到 dropbox");
    has(m, "--crash：", "有 crash 段");
    ok(m.indexOf("--crash") < m.indexOf("--dmesg"), "crash 在 dmesg 前面（优先级）");

    // 没等到结束标记：看门狗 abort，收到的留着，标没收完
    sc.clear();
    feedAll(sc, "==现场开始:手动==", "==现场:crash==", "FATAL EXCEPTION 半截");
    sc.abort();
    String ab = sc.section(6500);
    has(ab, "（没收完）", "abort 之后标没收完");
    has(ab, "FATAL EXCEPTION 半截", "已收到的留着");
    ok(!sc.running(), "abort 之后不在跑");
    // 上一次没结束又来了新的开始：也标没收完
    sc.clear();
    feedAll(sc, "==现场开始==", "==现场:meta==", "a=1", "==现场开始:手动==", "==现场:focus==", "b", "==现场结束:手动==");
    has(sc.section(6500), "（没收完）", "新的开始来时上一次没结束：标没收完");
    has(sc.section(6500), "a=1", "没结束的那次已收到的也留着");
    feedAll(sc, "==现场开始==", "==现场:meta==", "a=2", "==现场结束==");
    ok(!sc.section(6500).contains("没收完"), "同一种的再收完一次，不再标没收完");

    // 预算：每段都很长，总长不超预算；优先级靠前的先拿到篇幅
    sc.clear();
    StringBuilder big = new StringBuilder();
    sc.feed("==现场开始:手动==");
    for (String[] def : LogDigest.Scene.SECTIONS) {
      sc.feed("==现场:" + def[0] + "==");
      for (int i = 0; i < 80; i++) sc.feed(String.format(Locale.ROOT, "%s 第 %02d 行 %s", def[0], i, "x".repeat(100)));
    }
    sc.feed("==现场结束:手动==");
    String bg = sc.section(LogDigest.SCENE_BUDGET);
    ok(bg.length() <= LogDigest.SCENE_BUDGET + 200, "现场段不超预算（约 6500），实际 " + bg.length());
    ok(bg.length() > 4000, "预算用得差不多，实际 " + bg.length());
    has(bg, "--vintf", "最优先的在");
    has(bg, "--crash", "crash 在");
    has(bg, "--events", "events 在");
    has(bg, "vintf 第 00 行", "H 段留开头");
    has(bg, "events 第 79 行", "T 段留结尾");
    ok(!bg.contains("events 第 00 行"), "T 段前面略掉了");
    has(bg, "crash 第 00 行", "M 段头尾都留：头");
    has(bg, "crash 第 79 行", "M 段头尾都留：尾");
    has(bg, "中间略", "M 段中间略");
    ok(bg.contains("篇幅不够") || bg.contains("--dmesg"), "排在最后的在篇幅不够时让位");
    // 总长：放进一份很满的摘要，fit 之后不超
    List<String> lines = new ArrayList<>();
    for (int i = 0; i < 3000; i++) lines.add(String.format(Locale.ROOT, "[%6.1f] init: line %d %s", i * 0.1, i, "z".repeat(60 + i % 50)));
    String base = LogDigest.digest(lines, DEVICE, ERR, 7000 + bg.length());
    ok(base.length() <= LogDigest.MAX_CHARS - 12000 + 12000 - Math.min(12000, 7000 + bg.length()), "留了余地：" + base.length());
    String full = LogDigest.insertTop(base, bg);
    int at = full.indexOf("==现场==");
    ok(at > 0 && at < full.indexOf("==启动信息=="), "现场段在启动信息前面");
    ok(full.indexOf("==诊断摘要==") == 0 && full.indexOf("日志：") < at, "头两行还在最前面");
    ok(LogDigest.fit(full).length() <= LogDigest.MAX_CHARS, "加上现场段 fit 之后不超 24000，实际 " + LogDigest.fit(full).length());
    ok(LogDigest.insertTop(base, null).equals(base) && LogDigest.insertTop(base, "").equals(base), "没有现场段就原样");
    ok(LogDigest.insertTop("==诊断摘要==\nx\n", "==现场==\ny\n").endsWith("==现场==\ny\n"), "没有启动信息和里程碑时接在后面");
  }

  // ---- 真实日志冒烟 ----

  static void smoke(List<File> files) {
    for (File f : files) {
      long t0 = System.nanoTime();
      String d = LogDigest.digest(f, 40L << 20, DEVICE, ERR);
      double sec = (System.nanoTime() - t0) / 1e9;
      String ms = sec(d, "里程碑");
      int found = 0;
      for (String l : ms.split("\n")) if (l.contains(" | ")) found++;
      System.out.printf(Locale.ROOT, "冒烟 %s（%.1f MB）：%d 字符，%.2f 秒，里程碑 %d 个，%s%n", f.getName(), f.length() / 1048576.0, d.length(), sec, found,
          lineWith(d, "日志："));
      ok(d.length() < LogDigest.MAX_CHARS, f + " 摘要小于 24000，实际 " + d.length());
      ok(sec < 5, f + " 5 秒内，实际 " + sec);
      ok(d.contains("==最后 120 行==") && d.contains("==里程碑=="), f + " 各节都在");
    }
  }

  // ---- GPU 直通 G2 自检（客户机 /kgslpt-selftest 的输出，值全是编的） ----

  /** 契约 1.7 的黄金样例（不带时间戳；pass=35） */
  static List<String> g2Golden() {
    return new ArrayList<>(Arrays.asList(
        "G2 begin PASS ver=1 pid=37 uid=0 page=4096 cohost=1",
        "G2 open PASS fd=3",
        "G2 getprop.devinfo PASS size=40 chip_id=0x1234 gpu_id=999 gmem_kb=3072 device_id=0",
        "G2 getprop.model PASS size=32 model=AdrenoTEST",
        "G2 getprop.repeat PASS same=1 guard=1",
        "G2 ctx PASS id=1 destroy=ok",
        "G2 mem.alloc PASS id=2 size=4096 mmapsize=4096 flags=0x34000000",
        "G2 mem.mmap PASS addr=0x2000000000 in_window=1 hint=1",
        "G2 mem.identity PASS gpuaddr=0x2000000000 addr=0x2000000000 same=1",
        "G2 mem.rw PASS n=4096",
        "G2 mem.getinfo PASS gpuaddr=0x2000000000 size=4096 same=1",
        "G2 mem.munmap PASS",
        "G2 mem.remap PASS errno=EBUSY",
        "G2 mem.free PASS",
        "G2 neg.unknown PASS errno=ENOTTY counter=1",
        "G2 neg.mismatch PASS errno=ENOTTY guard=1 counter=1",
        "G2 neg.e2big PASS errno=E2BIG",
        "G2 neg.sizebytes PASS errno=EINVAL",
        "G2 neg.badptr PASS errno=EFAULT efault_pre=1",
        "G2 neg.tagged PASS rc=-14 tag=efault",
        "G2 perf.loop PASS n=1000 total_us=6.8 host_p50_us=2.5 ovh_p50_us=3.0 ovh_p99_us=7.5 fwd_us=4.3 review=0",
        "G2 close PASS",
        "G2 proc.reconcile PASS opens=1 releases=1 hostfds=0 hostmaps=0 efault_pre=1 efault_post=0",
        "G2 acl.fork PASS errno=EACCES acl_denied=2 hostfds=0 live=0",
        "G2 k.gate PASS borrower=1 cohost=1",
        "G2 k.rules PASS rules=7",
        "G2 k.unknown PASS",
        "G2 k.mismatch PASS",
        "G2 k.e2big PASS",
        "G2 k.getprop PASS",
        "G2 k.efault PASS",
        "G2 k.rollback PASS",
        "G2 k.hist PASS",
        "G2 k.timing PASS ns_per_call=180 distinct=900",
        "G2 k.done PASS pass=10 fail=0",
        "G2 done pass=35 fail=0 skip=0"));
  }

  /** 给每行加 "[ 41.2] " 时间戳（App 加的那个） */
  static List<String> stamp(List<String> l, double t) {
    List<String> o = new ArrayList<>();
    for (String s : l) o.add(String.format(Locale.ROOT, "[%5.1f] %s", t, s));
    return o;
  }

  /** 一份带「启动信息」的开机日志，里面夹着 G2 行，做成摘要 */
  static String g2Digest(List<String> g2lines) {
    List<String> l = new ArrayList<>();
    l.add("[  0.1] Linux version 7.2.0-rc4 (test) #1 SMP");
    l.add("[  0.2] cohost: policy all");
    l.add("[ 40.0] vinit: gpu-selftest 开始（only）");
    l.addAll(g2lines);
    l.add("[ 41.5] vinit: gpu-selftest exit 0");
    l.add("[ 41.6] vinit: gpu-selftest 完，关机");
    return LogDigest.digest(l, DEVICE, ERR);
  }

  static LogDigest.G2 g2Of(List<String> lines) {
    LogDigest.G2 g = new LogDigest.G2();
    for (String s : lines) g.add(s);
    return g;
  }

  static void g2() {
    // 1. 黄金样例（带时间戳）：通过
    String d = g2Digest(stamp(g2Golden(), 41.2));
    String s = sec(d, "G2 自检");
    ok(!s.isEmpty() && d.contains("==G2 自检==\n"), "有 ==G2 自检== 一节");
    has(s, "G2 自检 结论：通过（通过 35 失败 0 跳过 0；只含最近一次运行）", "黄金样例：结论通过、计数 35/0/0");
    ok(d.indexOf("==G2 自检==") > d.indexOf("日志：") && d.indexOf("==G2 自检==") < d.indexOf("==启动信息=="), "G2 一节在「日志」行之后、「启动信息」之前");
    ok(d.length() <= LogDigest.MAX_CHARS, "整份摘要 <= MAX_CHARS，实际 " + d.length());
    ok(s.length() + 1 <= LogDigest.G2.G2_BUDGET, "G2 一节 <= 2600 字，实际 " + s.length());
    ok(!s.contains("略"), "35 行放得下，没有「略」");
    // 顺序：perf.loop / mem.identity / mem.mmap / getprop.devinfo / getprop.model 在最前面，其余 PASS 按原顺序
    int pl = s.indexOf("G2 perf.loop PASS"), mi = s.indexOf("G2 mem.identity PASS"), mm = s.indexOf("G2 mem.mmap PASS"), gd = s.indexOf("G2 getprop.devinfo PASS"),
        gm = s.indexOf("G2 getprop.model PASS"), be = s.indexOf("G2 begin PASS");
    ok(pl > 0 && pl < mi && mi < mm && mm < gd && gd < gm && gm < be, "先看的 PASS 行在前：perf.loop、mem.identity、mem.mmap、devinfo、model，然后才是 begin，实际 "
        + pl + " " + mi + " " + mm + " " + gd + " " + gm + " " + be);
    ok(s.indexOf("G2 open PASS") > be && s.indexOf("G2 k.done PASS") > s.indexOf("G2 acl.fork PASS"), "其余 PASS 行保持原顺序");
    LogDigest.G2 g = g2Of(g2Golden());
    ok(g.gate().equals("PASS") && g.passCount() == 35 && g.failCount() == 0 && g.skipCount() == 0, "G2.gate()=PASS 与计数");
    ok(new LogDigest.G2().gate().equals("NONE") && new LogDigest.G2().section() == null, "空收集器：NONE、section null");

    // 2. 双时间戳（App 的 + 内核的）照样认
    List<String> dbl = new ArrayList<>();
    for (String x : g2Golden()) dbl.add("[ 41.2] [   12.345678] " + x);
    String d2 = g2Digest(dbl);
    has(sec(d2, "G2 自检"), "G2 自检 结论：通过（通过 35 失败 0 跳过 0", "双时间戳：照样识别");

    // 3. 一个 FAIL：结论失败，FAIL 行在最前面（begin 之前）
    List<String> f = g2Golden();
    f.set(8, "G2 mem.identity FAIL gpuaddr=0x2000000000 addr=0x3000000000 same=0");
    f.set(f.size() - 1, "G2 done pass=34 fail=1 skip=0");
    String sf = sec(g2Digest(stamp(f, 41.2)), "G2 自检");
    has(sf, "G2 自检 结论：失败（通过 34 失败 1 跳过 0", "一个 FAIL：结论失败");
    ok(sf.indexOf("G2 mem.identity FAIL") > 0 && sf.indexOf("G2 mem.identity FAIL") < sf.indexOf("G2 begin PASS"), "FAIL 行排在 begin 之前");
    ok(sf.indexOf("G2 mem.identity FAIL") < sf.indexOf("G2 perf.loop PASS"), "FAIL 行排在所有 PASS 行之前");
    ok(g2Of(f).gate().equals("FAIL"), "gate()=FAIL");
    // FAIL 的行也进「出错行」（ERR 的新分支）
    has(sec(g2Digest(stamp(f, 41.2)), "出错行"), "G2 mem.identity FAIL", "FAIL 行进「出错行」");

    // 4. 缺 done 行（被杀）：不完整
    List<String> nd = g2Golden();
    nd.remove(nd.size() - 1);
    nd.subList(nd.size() - 12, nd.size()).clear();  // 被杀在 acl.fork 之前
    String sn = sec(g2Digest(stamp(nd, 41.2)), "G2 自检");
    has(sn, "G2 自检 结论：不完整（没有 done 行：被杀或超时）", "缺 done：不完整并提示缺 done");
    ok(g2Of(nd).gate().equals("INCOMPLETE"), "gate()=INCOMPLETE（缺 done）");
    // 缺 done 又有 FAIL：失败
    List<String> nf = new ArrayList<>(nd);
    nf.add("G2 acl.fork FAIL child=exit1 acl_denied_before=0 acl_denied=0");
    has(sec(g2Digest(stamp(nf, 41.2)), "G2 自检"), "G2 自检 结论：失败（还没有 done 行）", "缺 done 且有 FAIL：失败");

    // 5. 缺必需步骤（删掉 mem.free，但有 done）：不完整，第二行列出
    List<String> mf = g2Golden();
    mf.remove("G2 mem.free PASS");
    mf.set(mf.size() - 1, "G2 done pass=34 fail=0 skip=0");
    String sm = sec(g2Digest(stamp(mf, 41.2)), "G2 自检");
    has(sm, "G2 自检 结论：不完整（缺必需步骤）（通过 34 失败 0 跳过 0", "缺必需步骤：不完整");
    ok(sm.split("\n")[2].startsWith("缺少必需步骤：") && sm.split("\n")[2].contains("mem.free"), "第二行列出 mem.free，实际 " + sm.split("\n")[2]);
    ok(g2Of(mf).gate().equals("INCOMPLETE"), "gate()=INCOMPLETE（缺 mem.free）");
    // 必需步骤是 SKIP 也不算
    List<String> ms = g2Golden();
    ms.set(13, "G2 mem.free SKIP reason=no_alloc");
    ok(g2Of(ms).gate().equals("INCOMPLETE"), "必需步骤是 SKIP 不算通过");
    // REQUIRED 表整个钉住：每个必需步骤各删一次（连同 done 的计数），都必须是不完整，且第二行点名它；
    // 表里少了任何一项（或被改成别的），这里会有一条过不了；表本身 17 项，和契约一致
    ok(LogDigest.G2.REQUIRED.length == 17, "REQUIRED 有 17 项，实际 " + LogDigest.G2.REQUIRED.length);
    for (String req : LogDigest.G2.REQUIRED) {
      List<String> rl = new ArrayList<>();
      for (String x : g2Golden()) if (!x.startsWith("G2 " + req + " ")) rl.add(x);
      ok(rl.size() == g2Golden().size() - 1, "删 " + req + "：恰好少一行");
      rl.set(rl.size() - 1, "G2 done pass=34 fail=0 skip=0");
      LogDigest.G2 rg = g2Of(rl);
      String rs = sec(g2Digest(stamp(rl, 41.2)), "G2 自检");
      ok(rg.gate().equals("INCOMPLETE"), "缺必需步骤 " + req + "：gate()=INCOMPLETE，实际 " + rg.gate());
      String l2 = rs.split("\n").length > 2 ? rs.split("\n")[2] : "";
      ok(l2.startsWith("缺少必需步骤：") && (" " + l2.substring(7) + " ").contains(" " + req + " "), "缺必需步骤 " + req + "：第二行点名它，实际 " + l2);
    }
    // 失败计数 = max(收到的 FAIL 行数, done 自己写的 fail)：两边谁大取谁，不漏报
    List<String> f0 = g2Golden();
    f0.set(f0.indexOf("G2 mem.free PASS"), "G2 mem.free FAIL errno=EIO");
    f0.set(f0.size() - 1, "G2 done pass=34 fail=0 skip=0");  // done 说 0，其实有 1 行 FAIL
    ok(g2Of(f0).failCount() == 1 && g2Of(f0).gate().equals("FAIL"), "done 写 fail=0 但有一行 FAIL：失败 1，gate()=FAIL");
    has(sec(g2Digest(stamp(f0, 41.2)), "G2 自检"), "G2 自检 结论：失败（通过 34 失败 1 跳过 0", "done fail=0 + 一行 FAIL：报失败 1");
    List<String> f2 = g2Golden();
    f2.set(f2.size() - 1, "G2 done pass=33 fail=2 skip=0");  // done 说 2，一行 FAIL 都没收到（被丢了）
    ok(g2Of(f2).failCount() == 2 && g2Of(f2).gate().equals("FAIL"), "done 写 fail=2 但一行 FAIL 都没有：失败 2，gate()=FAIL");
    has(sec(g2Digest(stamp(f2, 41.2)), "G2 自检"), "G2 自检 结论：失败（通过 33 失败 2 跳过 0", "done fail=2 + 没有 FAIL 行：报失败 2");
    // 1 行 FAIL、done 写 fail=3：取大
    List<String> f3 = g2Golden();
    f3.set(f3.indexOf("G2 mem.free PASS"), "G2 mem.free FAIL errno=EIO");
    f3.set(f3.size() - 1, "G2 done pass=32 fail=3 skip=0");
    ok(g2Of(f3).failCount() == 3, "1 行 FAIL + done fail=3：取大 = 3");
    // 没有 done 行：只有收到的行数
    List<String> f4 = g2Golden();
    f4.remove(f4.size() - 1);
    f4.set(f4.indexOf("G2 mem.free PASS"), "G2 mem.free FAIL errno=EIO");
    ok(g2Of(f4).failCount() == 1 && g2Of(f4).passCount() == 34, "没有 done：计数用收到的行（失败 1，通过 34）");
    // open SKIP reason=disabled（内核没带 kgslpt=1）：和 not_cohost 一样是跳过，不是失败
    List<String> dis = new ArrayList<>();
    dis.add("G2 begin PASS ver=1 pid=37 uid=0 page=4096 cohost=1");
    dis.add("G2 open SKIP reason=disabled");
    dis.add("G2 done pass=1 fail=0 skip=1");
    ok(g2Of(dis).gate().equals("SKIP"), "open SKIP reason=disabled：gate()=SKIP");
    // k.* / acl.fork / perf.loop 缺席不影响通过
    List<String> nk = new ArrayList<>();
    for (String x : g2Golden()) if (!x.startsWith("G2 k.") && !x.startsWith("G2 acl.fork") && !x.startsWith("G2 perf.loop")) nk.add(x);
    nk.set(nk.size() - 1, "G2 done pass=20 fail=0 skip=0");
    ok(g2Of(nk).gate().equals("PASS"), "k.* / acl.fork / perf.loop 缺席：仍是通过");

    // 6. 没开同址：open SKIP，其余 no_open
    List<String> sk = new ArrayList<>();
    sk.add("G2 begin PASS ver=1 pid=37 uid=0 page=4096 cohost=0");
    sk.add("G2 open SKIP reason=not_cohost");
    String[] rest = {"getprop.devinfo", "getprop.model", "getprop.repeat", "ctx", "mem.alloc", "mem.mmap", "mem.identity", "mem.rw", "mem.getinfo", "mem.munmap",
        "mem.remap", "mem.free", "neg.unknown", "neg.mismatch", "neg.e2big", "neg.sizebytes", "neg.badptr", "neg.tagged", "perf.loop", "close", "proc.reconcile", "acl.fork",
        "k.done"};
    for (String r : rest) sk.add("G2 " + r + " SKIP reason=no_open");
    sk.add("G2 done pass=1 fail=0 skip=24");
    String ss = sec(g2Digest(stamp(sk, 41.2)), "G2 自检");
    has(ss, "G2 自检 结论：跳过（没开同址，open 得 ENODEV）（通过 1 失败 0 跳过 24", "没开同址：结论跳过");
    ok(!ss.contains("G2 自检 结论：通过") && g2Of(sk).gate().equals("SKIP"), "跳过不是通过，gate()=SKIP");
    ok(ss.indexOf("G2 open SKIP") > 0 && ss.indexOf("G2 open SKIP") < ss.indexOf("G2 begin PASS"), "SKIP 行排在 PASS 行前面");
    // 驱动没编进去：open FAIL ENOENT
    List<String> en = new ArrayList<>(sk.subList(0, 1));
    en.add("G2 open FAIL errno=ENOENT");
    en.add("G2 done pass=1 fail=1 skip=23");
    has(sec(g2Digest(stamp(en, 41.2)), "G2 自检"), "G2 自检 结论：失败（通过 1 失败 1 跳过 23", "open ENOENT：失败");

    // 7. 两次运行：只留第二次
    List<String> two = new ArrayList<>(g2Golden());
    List<String> second = new ArrayList<>(sk);
    two.addAll(second);
    String s2 = sec(g2Digest(stamp(two, 41.2)), "G2 自检");
    has(s2, "G2 自检 结论：跳过", "两次运行：只看第二次（跳过）");
    ok(!s2.contains("G2 mem.rw PASS") && !s2.contains("通过 35"), "第一次运行的行和计数被清掉");
    ok(g2Of(two).passCount() == 1 && g2Of(two).skipCount() == 24, "G2 计数是第二次的");
    // 第二次没跑完（被杀）：不能拿第一次的 done 凑
    List<String> half = new ArrayList<>(g2Golden());
    half.add("G2 begin PASS ver=1 pid=40 uid=0 page=4096 cohost=1");
    half.add("G2 open PASS fd=3");
    ok(g2Of(half).gate().equals("INCOMPLETE"), "第二次没 done：不完整（第一次的 done 作废）");

    // 8. 超长 / 注入
    List<String> inj = g2Golden();
    char[] big = new char[600];
    Arrays.fill(big, 'v');
    inj.add(inj.size() - 1, "G2 mem.rw PASS \u0001ctl\u007f x=" + new String(big) + " ==诊断摘要== end");
    inj.add(inj.size() - 1, "这是一行 G2 mem.fake FAIL 出现在行中间");
    inj.add(inj.size() - 1, "==诊断摘要==");
    inj.add(inj.size() - 1, "G2 mem.evil FAIL ==启动信息== 冒充");
    inj.add(inj.size() - 1, "G2 x PASSING nope");
    inj.set(inj.size() - 1, "G2 done pass=36 fail=1 skip=0");
    String di = g2Digest(stamp(inj, 41.2));
    String si = sec(di, "G2 自检");
    ok(!si.contains("\u0001") && !si.contains("\u007f"), "控制字符被换掉");
    ok(!si.contains("==诊断摘要==") && !si.contains("==启动信息=="), "== 被拆成 = =");
    // G2 一节本身不含「==」（除了自己的标题）；原始日志行在「最后 120 行」里照旧原样出现，那是别的节的事
    ok(!si.substring(si.indexOf('\n')).contains("=="), "G2 一节里除了自己的标题行没有 ==");
    for (String l : si.split("\n")) ok(l.length() <= 200, "G2 节每行 <= 200 字，实际 " + l.length());
    ok(!si.contains("mem.fake") && !si.contains("G2 x PASSING"), "行中间的 G2、状态词不对的行不收");
    ok(si.contains("G2 mem.evil FAIL = =") && si.contains("= = "), "G2 开头的行照收，但 == 被拆开（非 ASCII 字符换成 ?）");
    boolean ascii = true;
    for (int i = 0; i < si.length(); i++) {
      char c = si.charAt(i);
      if (c < 0x20 && c != '\n') ascii = false;
    }
    ok(ascii, "没有控制字符");

    // 9. 100 行：只留 <= 80 行，节 <= 2600 字，末尾有「…（略 N 行）」
    List<String> hundred = new ArrayList<>();
    hundred.add("G2 begin PASS ver=1 pid=37 uid=0 page=4096 cohost=1");
    for (int i = 0; i < 99; i++) hundred.add("G2 step" + i + " PASS n=" + i + " addr=0x2000000000 same=1 guard=1");
    hundred.add("G2 done pass=100 fail=0 skip=0");
    String sh = sec(g2Digest(stamp(hundred, 41.2)), "G2 自检");
    String[] shl = sh.split("\n");
    ok(shl.length <= 2 + 80 + 1 + 1, "100 行：节不超过 header + 80 行 + 略，实际 " + shl.length + " 行");
    ok(sh.length() + 1 <= LogDigest.G2.G2_BUDGET, "100 行：节 <= 2600 字，实际 " + sh.length());
    ok(Pattern.compile("…（略 \\d+ 行）").matcher(sh).find(), "100 行：末尾有略几行");
    ok(shl[shl.length - 1].matches("…（略 \\d+ 行）"), "「略」在最后一行，实际 " + shl[shl.length - 1]);
    // 超出 80 行后的 FAIL 要挤掉 PASS 行留下来
    List<String> late = new ArrayList<>(hundred.subList(0, 100));
    late.add("G2 neg.badptr FAIL errno=0 before=0 efault_post=0");
    late.add("G2 done pass=100 fail=1 skip=0");
    String sl = sec(g2Digest(stamp(late, 41.2)), "G2 自检");
    ok(sl.contains("G2 neg.badptr FAIL") && sl.indexOf("G2 neg.badptr FAIL") < sl.indexOf("G2 begin PASS"), "晚到的 FAIL 行留下并排在最前面");
    ok(sl.length() + 1 <= LogDigest.G2.G2_BUDGET, "晚到 FAIL：节 <= 2600 字");

    // 10. 与 Gpu 段共存：G2 < GPU 直通探路 < 启动信息
    LogDigest.Gpu gp = gpuWith(gpuRaw());
    String gps = gp.section(LogDigest.GPU_BUDGET);
    String dc = LogDigest.insertTop(g2Digest(stamp(g2Golden(), 41.2)), gps);
    int a = dc.indexOf("==G2 自检=="), b = dc.indexOf("==GPU 直通探路=="), c = dc.indexOf("==启动信息==");
    ok(a >= 0 && b > a && c > b, "G2 自检 < GPU 直通探路 < 启动信息，实际 " + a + " " + b + " " + c);
    ok(LogDigest.fit(dc).length() <= LogDigest.MAX_CHARS, "共存后 fit 不超 MAX_CHARS");
    ok(LogDigest.fit(dc).contains("==G2 自检=="), "fit 后 G2 段还在");

    // 11. 没有 G2 行：没有这一节
    List<String> none = new ArrayList<>();
    none.add("[  0.1] Linux version 7.2.0-rc4 (test) #1 SMP");
    none.add("[  1.0] G3 other line");
    none.add("[  2.0] 开头不是 G2: G2 begin PASS");
    ok(!LogDigest.digest(none, DEVICE, ERR).contains("==G2 自检=="), "没有 G2 行：摘要里没有 ==G2 自检==");
    // 控制台回显的命令行（带 $( 或 grep -）不算
    List<String> echo = new ArrayList<>();
    echo.add("[  2.0] G2 begin PASS $(echo hi)");
    ok(!LogDigest.digest(echo, DEVICE, ERR).contains("==G2 自检=="), "命令回显里的 G2 行不算");

    // 12. ERR 正则
    ok(ERR.matcher("G2 mem.mmap FAIL errno=ENOMEM").find(), "G2 ... FAIL 是出错行");
    ok(!ERR.matcher("G2 mem.mmap PASS addr=0x2000000000 in_window=1 hint=1").find() && !ERR.matcher("G2 open SKIP reason=not_cohost").find()
        && !ERR.matcher("G2 done pass=35 fail=0 skip=0").find(), "G2 PASS / SKIP / done 不是出错行");
    String[] lit = LogDigest.literals(ERR.pattern());
    ok(lit != null && Arrays.asList(lit).contains("G2 "), "出错行的固定文字里有 \"G2 \"（前置筛选仍可用）");
    // VmEngine 的 KEY_LINE 同款分支：不能引用 VmEngine（依赖 Android），这里只验分支本身
    Pattern key = Pattern.compile("G2 [a-z0-9_.]+ (?:PASS|FAIL|SKIP)|G2 done");
    ok(key.matcher("[ 41.2] G2 mem.rw PASS n=4096").find() && key.matcher("G2 done pass=1 fail=0 skip=0").find() && !key.matcher("G2 mem.rw MAYBE").find(), "KEY_LINE 的 G2 分支");
  }

  /** v120 #64：zygote poll() 返回 -1（非 EINTR）——内核 0035 的警告和 Zygote 的 "poll failed" 要进崩溃线索；普通文字不误报 */
  static void zygotePoll() {
    String w = "[ 12.3] um: syscall 73 returned -516 to user space (main, pid 612)";
    ok(LogDigest.crashLevel(w) == 2, "0035 的警告是明确的崩溃线索");
    ok(LogDigest.crashLevel("E AndroidRuntime: java.lang.RuntimeException: poll failed") == 2, "Zygote 的 poll failed 是明确的崩溃线索");
    ok(LogDigest.crashLevel("[ 5.0] back to user space now") == 0 && LogDigest.crashLevel("returned to user space") == 0, "不带 ( 的 to user space 不误报");
    ok(LogDigest.crashLevel("sync stalled, will not be polled") == 0, "别的 poll 字样不误报");
    ok(LogDigest.crashLevel("E/AndroidRuntime: epoll failed") == 0 && LogDigest.crashLevel("adbd: ppoll failed") == 0
        && LogDigest.crashLevel("pollOnce: poll failed: Interrupted") == 0, "epoll / ppoll / 普通 poll failed 不误报（只认 RuntimeException: poll failed）");
    List<String> l = new ArrayList<>();
    l.add("[   0.0] Linux version 7.2.99-rc4-android14-vm (b@c) #47 SMP");
    l.add("[  10.0] init: starting service 'zygote'...");
    l.add("[  11.0] back to user space now");
    l.add(w);
    l.add("E AndroidRuntime: java.lang.RuntimeException: poll failed");
    l.add("[ 100.0] init: sys.boot_completed=1");
    l.add("[ 101.0] init: real final line");
    String d = LogDigest.digest(l, DEVICE, ERR);
    String cr = sec(d, "崩溃线索");
    ok(cr.contains("to user space (main, pid 612)") && cr.contains("poll failed"), "崩溃线索里有 0035 警告和 poll failed：\n" + cr);
    boolean badEv = false;
    for (String ln : cr.split("\n")) if (ln.startsWith("  > ") && ln.contains("back to user space now")) badEv = true;
    ok(!badEv && cr.contains("共 2 个事件"), "普通 to user space 不成事件（上下文里出现不算）：\n" + cr);
    // 自动诊断命令的回显（grep -E "…poll failed…"）不算线索
    List<String> e = new ArrayList<>();
    e.add("[   0.0] Linux version 7.2.99-rc4-android14-vm (b@c) #47 SMP");
    e.add("echo zygote poll：; logcat -d -b main,system,crash -v brief|grep -E \"poll failed|Zygote.*(error|abort)|ErrnoException\"|cut -c1-200|tail -6");
    e.add("echo 内核警告：; dmesg|grep -E \"to user space \\(|stale|cohost: lost\"|cut -c1-200|tail -5");
    String de = LogDigest.digest(e, DEVICE, ERR);
    ok(sec(de, "崩溃线索").contains("（没有）"), "自动诊断命令回显不进崩溃线索：\n" + sec(de, "崩溃线索"));
  }

  /** v120：M0 基准的倍数块（摘要里插的那种）若出现在日志里，要当测速噪声，不进崩溃线索 / 重复最多 / 最后 120 行 */
  static void m0Block() {
    String[] rows = {
      "M0 基准（安全模式，虚拟机相对手机，越接近 ×1 越好）",
      "M0 基准（虚拟机相对手机，越接近 ×1 越好）",
      "M0 基准（手机基线，还没测虚拟机）",
      "系统调用            71ns    214ns ×3.0",
      "futex 往返 P99    45.7us  137.2us ×3.0",
      "迟到>4ms 帧数          0        3 ×-",
      "帧间隔 σ          0.0113   0.0340 ×1.8",
      "[ 321.5] getpid              85ns    256ns ×12.5",
    };
    for (String n : rows) {
      ok(LogDigest.perfNoise(n, 0) || LogDigest.perfNoise(n, LogDigest.bodyAt(n)), "该算测速噪声：" + n);
      ok(LogDigest.crashLevel(n) == 0, "倍数行不是崩溃线索：" + n);
    }
    ok(!LogDigest.perfNoise("init: starting service 'vold'...", 0) && !LogDigest.perfNoise("E libc: x ×2 failed", 0), "普通行不当噪声");
    ok(!LogDigest.perfNoise("分辨率 1080×2400", 0) && !LogDigest.perfNoise("display 720×1280", 0) && !LogDigest.perfNoise("[ 3.1] mode 1080×2400", 0),
        "分辨率这类「数×数」的行不当测速噪声（倍数行要求「名字 手机 虚拟机 ×倍数」）");
    ok(LogDigest.crashLevel("F libc: Fatal signal 11 (SIGSEGV) in vmperf ×3.0") == 2, "测速程序自己段错误仍是明确的崩溃线索（和已有的规则一致）");
    List<String> l = new ArrayList<>();
    l.add("[   0.0] Linux version 7.2.99-rc4-android14-vm (b@c) #47 SMP");
    l.add("[ 100.0] init: sys.boot_completed=1");
    l.add("[ 160.0] init: real final line");
    for (String n : rows) l.add(n);
    l.add("PERF getpid_p99 96.3 ns");
    l.add("PERF frame_sigma 0.01234 ratio");
    l.add("PERF-ERR futex pthread_create: Operation not permitted");
    String d = LogDigest.digest(l, DEVICE, ERR);
    String crash = sec(d, "崩溃线索");
    ok(crash.contains("（没有）"), "倍数块不出崩溃线索：\n" + crash);
    String tail = sec(d, "最后 120 行");
    has(tail, "real final line", "最后 120 行里有真的最后一行");
    ok(!tail.contains("×") && !tail.contains("M0 基准") && !tail.contains("PERF"), "最后 120 行里没有倍数块 / PERF 行：\n" + tail);
  }

  /** GSI(A16) 重启：bpfloader 退出码、JIT 检查失败、init 因 bpfloader 重启，都要从开机日志里收进「bpf 加载」一节 */
  static void bpfLoad() {
    // 安卓 16 失败（v120 的手机日志形状）：JIT 检查失败 → sleep 20 秒 → return 38 → reboot_on_failure
    List<String> a = new ArrayList<>();
    a.add("[   0.0] Linux version 7.2.99-rc4-android14-vm (b@c) #47 SMP");
    a.add("[   0.0] Kernel command line: mem=3000M ubd0r=/x/system.img selinux_permissive=1 seccomp=on");
    a.add("[   7.7] init: processing action (load-bpf-programs) from (/system/etc/init/hw/init.rc:1137)");
    a.add("[   7.7] init: starting service 'bpfloader'...");
    a.add("[   7.8] <6>NetBpfLoad: NetBpfLoad (platform) v1.0");
    a.add("[   7.9] <3>NetBpfLoad: Kernel eBPF JIT failure for /sys/fs/bpf/prog_dscpPolicy_schedcls_set_dscp_ipv6");
    a.add("[   7.9] <3>NetBpfLoad: Kernel eBPF JIT failure for /sys/fs/bpf/prog_netd_cgroupsock_inet_create");
    a.add("[   7.9] <3>NetBpfLoad: === CRITICAL FAILURE LOADING BPF PROGRAMS ===");
    a.add("[  26.1] init: Service 'bpfloader' (pid 241) exited with status 38 waiting took 20.153000 seconds");
    a.add("[  26.1] init: Service with 'reboot_on_failure' option failed, shutting down system.");
    a.add("[  26.1] init: Received sys.powerctl='reboot,bpfloader-failed' from pid: 1 (/system/bin/init)");
    a.add("[  26.2] reboot: Restarting system with command 'bpfloader-failed'");
    a.add("[  26.3] type=1400 audit(1.0:9): avc:  denied  { read } for  comm=\"bpfloader\" name=\"x\" scontext=u:r:bpfloader:s0");
    a.add("[  26.3] echo bpf诊断：; dmesg|grep -E \"NetBpfLoad|bpfloader|Kernel eBPF JIT\"|cut -c1-220|tail -16");
    String d = LogDigest.digest(a, DEVICE, ERR);
    String b = sec(d, "bpf 加载");
    ok(!b.isEmpty(), "有「bpf 加载」一节：\n" + d);
    ok(b.contains("bpfloader exit code：38\n"), "单独一行 bpfloader exit code：38：\n" + b);
    ok(b.contains("38 = ") && b.contains("netbpfload 的 loadAllObjects 失败") && b.contains("等了 20.153 秒"), "说明 38 的意思和等了几秒：\n" + b);
    ok(b.contains("Kernel eBPF JIT failure ×2") && b.contains("/sys/fs/bpf/prog_dscpPolicy_schedcls_set_dscp_ipv6") && b.contains("0074"), "JIT 检查失败 ×2、第一个路径、指到补丁 0074：\n" + b);
    ok(b.contains("CRITICAL FAILURE LOADING BPF PROGRAMS ×1"), "CRITICAL FAILURE：\n" + b);
    ok(b.contains("init 因 bpfloader 重启：是") && b.contains("sys.powerctl 共 1 行"), "init 因 bpfloader 重启单列：\n" + b);
    ok(b.contains("bpf 加载成功的迹象：没看到"), "没有成功迹象：\n" + b);
    ok(b.contains("应急开关 vm.bpf_skip：没开"), "应急开关没开：\n" + b);
    ok(!b.contains("audit(") && !b.contains("dmesg|grep"), "avc 行和自动诊断回显不收进这一节：\n" + b);
    ok(b.indexOf("bpfloader exit code") < b.indexOf("根因线索") && b.indexOf("根因线索") < b.indexOf("init 因 bpfloader 重启"), "顺序：退出码、根因、重启：\n" + b);
    ok(d.indexOf("==里程碑==") < d.indexOf("==bpf 加载==") && d.indexOf("==bpf 加载==") < d.indexOf("==同址统计=="), "这一节放在里程碑后面：\n" + d);

    // 重启了三次（反复重启），退出码 ×3；另一次是被信号杀掉
    List<String> r = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      r.add("[   7." + i + "] <3>NetBpfLoad: Kernel eBPF JIT failure for /sys/fs/bpf/prog_x" + i);
      r.add("[  26." + i + "] init: Service 'bpfloader' (pid 24" + i + ") exited with status 38 waiting took 20.15" + i + "000 seconds");
      r.add("[  26." + i + "] init: Received sys.powerctl='reboot,bpfloader-failed' from pid: 1 (/system/bin/init)");
    }
    r.add("[  90.0] init: Service 'bpfloader' (pid 99) killed by signal 11 waiting took 0.5 seconds");
    String br = sec(LogDigest.digest(r, DEVICE, ERR), "bpf 加载");
    ok(br.contains("bpfloader exit code：38 ×3，信号 11"), "同一个码数次数，信号另列：\n" + br);
    ok(br.contains("Kernel eBPF JIT failure ×3"), "JIT ×3：\n" + br);

    // 安卓 14 成功（退出码 0 和 exec_start 行是 android/.work/boot-gsi.log 里的真实写法；Loaded total objects 和 setprop 两行按 A16 源码推测，真实日志里没出现过）：没有 JIT 失败、没有重启
    List<String> g = new ArrayList<>();
    g.add("[   9.0] init: starting service 'bpfloader'...");
    g.add("[   9.0] init: SVC_EXEC service 'bpfloader' pid 324 (uid 0 gid 0+7 context default) started; waiting...");
    g.add("[  10.3] init: Command 'exec_start bpfloader' action=load_bpf_programs (/system/etc/init/bpfloader.rc:18) took 1265ms and succeeded");
    for (int i = 0; i < 30; i++) g.add("[  10.4] LibBpfLoader: Section bpfloader_min_ver value is 2 [0x2]");
    g.add("[  11.0] bpfloader: Loaded object: /apex/com.android.tethering/etc/bpf/test.o");
    g.add("[  12.0] NetBpfLoad: Loaded total objects took 1190 ms");
    g.add("[  12.1] init: Service 'bpfloader' (pid 324) exited with status 0 waiting took 167.947998 seconds");
    g.add("[  12.2] init: Setting property 'bpf.progs_loaded' to '1'");
    String bg = sec(LogDigest.digest(g, DEVICE, ERR), "bpf 加载");
    ok(bg.contains("bpfloader exit code：0\n") && bg.contains("0 = 成功"), "成功：退出码 0：\n" + bg);
    ok(!bg.contains("根因线索"), "成功时没有根因线索：\n" + bg);
    ok(bg.contains("init 因 bpfloader 重启：没看到"), "成功时没有重启：\n" + bg);
    ok(bg.contains("Loaded total objects took 1190 ms") && bg.contains("bpf.progs_loaded=1") && bg.contains("exec_start bpfloader 用了 1265 ms"), "成功迹象：\n" + bg);
    ok(bg.contains("中间") && bg.contains("行略"), "LibBpfLoader 刷屏只留头尾：\n" + bg);
    ok(bg.length() < 2300, "这一节不长（" + bg.length() + "）");

    // 退出码是 38 但没有 JIT 失败的行：不是 JIT 检查
    List<String> n = new ArrayList<>();
    n.add("[   7.9] <3>NetBpfLoad: === CRITICAL FAILURE LOADING BPF PROGRAMS ===");
    n.add("[  26.1] init: Service 'bpfloader' (pid 241) exited with status 38 waiting took 20.153000 seconds");
    String bn = sec(LogDigest.digest(n, DEVICE, ERR), "bpf 加载");
    ok(bn.contains("没有 Kernel eBPF JIT failure 的行") && bn.contains("verifier"), "38 但没有 JIT 失败：指向 verifier / BTF：\n" + bn);
    ok(bn.contains("init 因 bpfloader 重启：没看到"), "没有 reboot 行就如实说没看到：\n" + bn);

    // vm.bpf_skip=1：命令行里有，vinit 说跳过了；没有 exit code
    List<String> k = new ArrayList<>();
    k.add("[   0.0] Kernel command line: mem=3000M vm.bpf_skip=1 seccomp=on");
    k.add("[   5.0] vinit: /system/etc/init/hw/init.rc：「exec_start bpfloader」→「setprop bpf.progs_loaded 1」");
    k.add("[   5.0] vinit: bpf：vm.bpf_skip=1，已跳过 exec_start bpfloader（1 处）。应急，不是修复：没有 bpf map / prog，联网多半不可用");
    String bk = sec(LogDigest.digest(k, DEVICE, ERR), "bpf 加载");
    ok(bk.contains("bpfloader exit code：没出现"), "跳过时没有退出码：\n" + bk);
    ok(bk.contains("应急开关：vm.bpf_skip=1 开着") && bk.contains("不是修复") && !bk.contains("没找到 exec_start"), "标出应急开关开着：\n" + bk);
    ok(!bk.contains("mem=3000M"), "不把整条启动命令行收进来：\n" + bk);
    // vm.bpf_skip=1 但 rc 里找不到
    List<String> f = new ArrayList<>();
    f.add("[   0.0] Kernel command line: mem=3000M vm.bpf_skip=1");
    f.add("[   5.0] vinit: bpf：vm.bpf_skip=1，但三个 rc 里都没找到「exec_start bpfloader」，没有跳过（init 的写法变了，看上面的日志）");
    String bf = sec(LogDigest.digest(f, DEVICE, ERR), "bpf 加载");
    ok(bf.contains("没有跳过（init 的写法变了）"), "开着但没跳成：\n" + bf);
    // vm.bpf_skip 没开时 vinit 的那一行
    List<String> o = new ArrayList<>();
    o.add("[   5.0] vinit: bpf：vm.bpf_skip 没开，bpfloader 照常加载（失败时看诊断摘要的「bpf 加载」一节）");
    String bo = sec(LogDigest.digest(o, DEVICE, ERR), "bpf 加载");
    ok(bo.contains("应急开关 vm.bpf_skip：没开"), "vinit 说没开就是没开：\n" + bo);
    // 补丁 0074 的开关被关
    List<String> j = new ArrayList<>();
    j.add("[   0.0] Kernel command line: mem=3000M um_bpf_jited_len=0");
    j.add("[   7.9] <3>NetBpfLoad: Kernel eBPF JIT failure for /sys/fs/bpf/p");
    ok(sec(LogDigest.digest(j, DEVICE, ERR), "bpf 加载").contains("um_bpf_jited_len=0（补丁 0074 的开关被关了）"), "0074 开关被关要标出来");
    // 日志里什么都没有
    List<String> z = new ArrayList<>();
    z.add("[   0.0] Linux version 7.2.99-rc4-android14-vm (b@c) #47 SMP");
    z.add("[   1.0] init: starting service 'zygote'...");
    ok(sec(LogDigest.digest(z, DEVICE, ERR), "bpf 加载").contains("日志里没有 bpfloader / NetBpfLoad / sys.powerctl 的行"), "没有相关行：一行说明");
    // v121 审查修复 1：正常关机时别的服务（vold）的 reboot_on_failure 不是 bpfloader 重启（真实日志里 5/5 是这样）
    List<String> vo = new ArrayList<>();
    vo.add("[  12.1] init: Service 'bpfloader' (pid 324) exited with status 0 waiting took 1.2 seconds");
    vo.add("[ 300.0] init: Received sys.powerctl='reboot,shell' from pid: 5000 (reboot)");
    vo.add("[ 300.1] init: Service vold has 'reboot_on_failure' option and failed, shutting down system.");
    String bvo = sec(LogDigest.digest(vo, DEVICE, ERR), "bpf 加载");
    ok(bvo.contains("init 因 bpfloader 重启：没看到") && !bvo.contains("init 因 bpfloader 重启：是"), "vold 的 reboot_on_failure 不算 bpfloader 重启：\n" + bvo);
    List<String> vb = new ArrayList<>();
    vb.add("[  26.1] init: Service bpfloader has 'reboot_on_failure' option and failed, shutting down system.");
    ok(sec(LogDigest.digest(vb, DEVICE, ERR), "bpf 加载").contains("init 因 bpfloader 重启：是"), "带 bpfloader 名字的 reboot_on_failure 才算");
    // 审查修复 2a：exec_start bpfloader 用了 N ms and failed 是失败证据，不能写进「成功的迹象」
    List<String> tf = new ArrayList<>();
    tf.add("[  27.1] init: Command 'exec_start bpfloader' action=load-bpf-programs (/system/etc/init/hw/init.rc:1137) took 20153ms and failed: Service 'bpfloader' (pid 241) exited with status 38");
    String btf = sec(LogDigest.digest(tf, DEVICE, ERR), "bpf 加载");
    ok(btf.contains("用了 20153 ms 后失败") && btf.contains("bpf 加载成功的迹象：没看到") && !btf.contains("exec_start bpfloader 用了 20153 ms；"), "and failed 单列为失败：\n" + btf);
    ok(btf.contains("没有 Kernel eBPF JIT failure 的行"), "只有 and failed 也算 bad，给根因线索：\n" + btf);
    // 审查修复 2b：应急开关开着时，vinit 自己打的 setprop bpf.progs_loaded 1 不是 bpfloader 成功
    String bk2 = sec(LogDigest.digest(k, DEVICE, ERR), "bpf 加载");
    ok(bk2.contains("bpf 加载成功的迹象：没看到") && !bk2.contains("bpf.progs_loaded=1；") && !bk2.contains("成功的迹象：bpf.progs_loaded=1"), "跳过时不把 vinit 的 setprop 当成功：\n" + bk2);
    // 审查修复 3：同一行出现两次（控制台一次、dmesg 又一次）不是「重启过」——这里只验证 autoDiagnose 不再发那条 dmesg|grep
    //   （VmEngine 源码里没有 bpf诊断 的 dmesg 行，见下面的源码检查）
    // 审查修复 8：被换行截断的诊断命令回显不收
    List<String> ec = new ArrayList<>();
    ec.add("[  50.0] ll -d|bpfloader|vold)|boot_completed\"; logcat -d -b all -v brief|grep -E x");
    ec.add("[  50.1] bpf.progs_loaded=1 init.svc.bpfloader=stopped");
    String bec = sec(LogDigest.digest(ec, DEVICE, ERR), "bpf 加载");
    ok(!bec.contains("logcat -d") && bec.contains("相关行共 1 行"), "回显残片不收，属性行收：\n" + bec);
    // 审查修复：第一个 vm.bpf_skip 为准
    List<String> s01 = new ArrayList<>();
    s01.add("[   0.0] Kernel command line: mem=3000M vm.bpf_skip=0 vm.bpf_skip=1");
    ok(sec(LogDigest.digest(s01, DEVICE, ERR), "bpf 加载").contains("应急开关 vm.bpf_skip：没开") || sec(LogDigest.digest(s01, DEVICE, ERR), "bpf 加载").contains("日志里没有"),
        "vm.bpf_skip=0 在前：算关");
    ok(sec(LogDigest.digest(Arrays.asList("[   0.0] Kernel command line: mem=3000M vm.bpf_skip=on"), DEVICE, ERR), "bpf 加载").contains("vm.bpf_skip=1 开着"), "vm.bpf_skip=on 算开");
    // 真实云端日志（有就测，没有跳过）：没有 bpfloader-failed / 带 bpfloader 名字的 reboot_on_failure 的，不许写「重启：是」
    File[] reals = new File("../../android/.work").listFiles((dir, nm) -> nm.startsWith("boot-") && nm.endsWith(".log"));
    int realN = 0;
    if (reals != null) {
      for (File rf : reals) {
        try {
          List<String> lines = java.nio.file.Files.readAllLines(rf.toPath(), StandardCharsets.UTF_8);
          boolean hasFail = false;
          for (String ln : lines) {
            if (ln.contains("bpfloader-failed") || (ln.contains("reboot_on_failure") && (ln.contains("bpfloader") || ln.contains("netbpfload")))) hasFail = true;
          }
          String br2 = sec(LogDigest.digest(lines, DEVICE, ERR), "bpf 加载");
          ok(hasFail || !br2.contains("init 因 bpfloader 重启：是"), "真实日志 " + rf.getName() + " 没有 bpfloader 重启的证据，却写了「是」：\n" + br2);
          realN++;
        } catch (java.io.IOException | RuntimeException e) {
          // 读不了的跳过
        }
      }
    }
    System.out.println("bpfLoad：真实云端日志核对 " + realN + " 份");
    // 摘要的总长度上限还在
    List<String> big = new ArrayList<>(a);
    for (int i = 0; i < 30000; i++) big.add("[  " + (30 + i / 100.0) + "] LibBpfLoader: Section bpfloader_min_ver value is " + i);
    ok(LogDigest.digest(big, DEVICE, ERR).length() <= LogDigest.MAX_CHARS, "bpf 行刷屏也不超过摘要上限");
  }

  public static void main(String[] args) throws Exception {
    System.setOut(new java.io.PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), true, "UTF-8"));
    boolean print = false;
    List<File> real = new ArrayList<>();
    for (String a : args) {
      if (a.equals("--print")) {
        print = true;
        continue;
      }
      File f = new File(a);
      if (f.isDirectory()) {
        File[] fs = f.listFiles((d, n) -> n.endsWith(".log"));
        if (fs == null) continue;
        Arrays.sort(fs, (x, y) -> Long.compare(y.length(), x.length()));
        real.addAll(Arrays.asList(fs).subList(0, Math.min(6, fs.length)));
      } else if (f.isFile()) {
        real.add(f);
      } else {
        System.out.println("没有这个文件：" + a);
      }
    }
    units();
    faults();
    noise();
    zygotePoll();
    bpfLoad();
    m0Block();
    scene();
    gpuSection();
    gpuOrder();
    gpuFull();
    gpuG0b();
    g2();
    sceneChatter();
    smooth();
    smoothRealistic();
    smoothParse();
    synthetic(print);
    smoke(real);
    System.out.println((fail == 0 ? "全部通过：" : "有失败：") + pass + " 条通过，" + fail + " 条失败");
    if (fail != 0) System.exit(1);
  }
}
