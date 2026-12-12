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
 * javac -encoding UTF-8 -d /tmp/logdigest app/src/main/java/com/xycs/vmbench/LogDigest.java tools/LogDigestTest.java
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
      "Kernel panic|BUG:|Oops|FATAL|InitFatalReboot|received signal|exited with status [1-9]|失败|出错|崩溃|注意：|Segmentation fault|Unable to|cannot |Failed to mount");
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
    ok(lit != null && lit.length == 15 && Arrays.asList(lit).contains("exited with status ") && Arrays.asList(lit).contains("cannot "), "出错行正则的固定文字：" + Arrays.toString(lit));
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
  };

  static void noise() {
    ok(LogDigest.crashLevel("syscall_p0 cohost reaper registered 0 reaped 0 died 0 foreign 0") == 0, "died 0 是计数器，不是崩溃");
    ok(LogDigest.crashLevel("cohost reaper registered 1 reaped 0 died 2 foreign 0") == 1, "died 2 还是可能有关");
    ok(LogDigest.crashLevel("cohost reaper registered 0 reaped 0 died 0 foreign 0 died 3") == 1, "有一处 died 不是 0 就算");
    ok(LogDigest.crashLevel("x died") == 1 && LogDigest.crashLevel("x died 05") == 1 && LogDigest.crashLevel("died 0.5s") == 1, "别的 died 照旧");
    ok(LogDigest.crashLevel("died 0 but Fatal signal 11 (SIGSEGV)") == 2, "明确的崩溃字样不受计数器影响");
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
    noise();
    scene();
    sceneChatter();
    synthetic(print);
    smoke(real);
    System.out.println((fail == 0 ? "全部通过：" : "有失败：") + pass + " 条通过，" + fail + " 条失败");
    if (fail != 0) System.exit(1);
  }
}
