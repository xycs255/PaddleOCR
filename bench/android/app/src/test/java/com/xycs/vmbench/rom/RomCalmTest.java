package com.xycs.vmbench.rom;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/** 开机广播那一阵：清单里写了什么，和虚拟机里每 10 秒数一次进程的那段脚本（romlog.sh starts） */
public class RomCalmTest {
  @Rule public TemporaryFolder dir = new TemporaryFolder();
  private static final String FILE = "file /mnt/vendor/my_company/etc/sysconfig/com.vm.boot.xml ";

  private static RomSlot slot() {
    return RomSlot.parse("vmrom-facts 1\npart system 4096 " + "0".repeat(64) + "\npart my_product 4096 " + "1".repeat(64) + "\nblank my_company\nid x\nend\n");
  }

  /** 关着：没有这几行，和 v161 一字不差。减负开着：只多一个文件，同时收广播的进程数不动；那个另有开关，默认关，两个各管各的 */
  @Test
  public void theSwitchTurnsItAllOff() throws Exception {
    StringBuilder none = new StringBuilder("x");
    RomCalm.plan(none, false, false);
    assertEquals("x", none.toString());
    String off = slot().plan(false), on = slot().plan(true);
    assertFalse(off, off.contains("bcast_") || off.contains("com.vm.boot.xml"));
    List<String> mine = new ArrayList<>();
    for (String l : on.split("\n")) if (l.contains("bcast_") || l.contains("com.vm.boot.xml")) mine.add(l);
    assertEquals(on, 1, mine.size());
    // 名字错一个字母系统就当没写。前缀是 BroadcastConstants 里盖得过 DeviceConfig 的那个。少了的普通名额补给急的，一共还是 4 + 1 个
    String few = "prop persist.sys.activity_manager_native_boot.bcast_max_running_process_queues=2\n"
        + "prop persist.sys.activity_manager_native_boot.bcast_extra_running_urgent_process_queues=3\n";
    assertEquals(off, slot().plan(false, false));
    assertEquals(on, slot().plan(true, false));
    assertEquals(off, slot().plan(false, true).replace(few, ""));
    assertEquals(on, slot().plan(true, true).replace(few, ""));
    assertTrue(slot().plan(false, true).contains(few) && slot().plan(true, true).contains(few));
    assertTrue(on.endsWith("\nend\n") && on.split("\n").length < 256);
    for (byte b : on.getBytes(StandardCharsets.UTF_8)) assertTrue(b == '\n' || b >= 0x20 && b < 0x7f);
    assertEquals("", wrong(mine.get(0)));
  }

  /** 这份名单哪里不对；没有是空串 */
  private static String wrong(String line) throws Exception {
    if (!line.startsWith(FILE + "<")) return "路径";
    Element root = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(new ByteArrayInputStream(line.substring(FILE.length()).getBytes(StandardCharsets.UTF_8))).getDocumentElement();
    if (!root.getTagName().equals("config")) return "根";
    NodeList l = root.getChildNodes();
    List<String> seen = new ArrayList<>();
    for (int i = 0; i < l.getLength(); i++) {
      Element p = (Element) l.item(i);
      String pkg = p.getAttribute("package");
      if (!p.getTagName().equals("component-override") || p.getChildNodes().getLength() != 1) return "格式 " + pkg;
      Element c = (Element) p.getFirstChild();
      if (!c.getTagName().equals("component") || !"false".equals(c.getAttribute("enabled"))) return "没停 " + pkg;
      String cls = c.getAttribute("class");
      // 只停接收者：停了服务，来绑它的会反复重试；全名，免得和包名拼错
      if (!cls.startsWith(pkg + ".") || !cls.matches(".*(Receiver|Recevier|Autoboot)")) return "不是接收者 " + cls;
      if (pkg.matches("com\\.(google|heytap|coloros|nearme|oneplus|microsoft)\\..*|com\\.android\\.(phone|systemui|settings|launcher|providers\\..*|vending|chrome)|com\\.oplus\\.(athena|subsys|exsystemservice|romupdate|blur|ota|sau)"))
        return "不能停 " + pkg;
      if (seen.contains(cls)) return "重复 " + cls;
      seen.add(cls);
    }
    return seen.size() == RomCalm.BOOT_OFF.length ? "" : "个数";
  }

  /** 故意写坏的名单都要抓得到 */
  @Test
  public void brokenListsAreCaught() throws Exception {
    StringBuilder b = new StringBuilder();
    RomCalm.plan(b, true, false);
    String good = b.toString().split("\n")[0];
    assertEquals("", wrong(good));
    for (String[] x : new String[][] {{"sysconfig/", "permissions/", "路径"}, {"enabled=\"false\"", "enabled=\"true\"", "没停"}, {"BootCompletedRecevier", "PowerStatsService", "不是接收者"},
        {"com.mediatek.omacp", "com.google.android.gms", "不能停"}, {"com.android.dynsystem.BootCompletedReceiver", ".BootCompletedReceiver", "不是接收者"}, {"<config>", "<app>", ""}}) {
      String bad = good.replace(x[0], x[1]);
      assertNotEquals(good, bad);
      String w;
      try {
        w = wrong(bad);
      } catch (org.xml.sax.SAXException e) {
        w = "不是 XML";
      }
      assertTrue(x[1] + "：" + w, !w.isEmpty() && w.startsWith(x[2]));
    }
  }

  // ---- romlog.sh starts ----

  /** 真日志里的格式（v160 第二份，一加 16.0.7），前面换成 -v epoch 的样子；开机在 1000000 */
  private static final String[] EVENTS = {
      ev(4.0, "am_proc_start", "[0,900,1000,old.boot,service,{a/b},{ callingPackage = android, serviceType = bindService }]"),
      ev(12.1, "am_proc_start", "[0,1292,10285,com.oplus.romupdate,content provider,{com.oplus.romupdate/c.P},{ callingPackage = android }]"),
      ev(12.2, "am_proc_start", "[0,1300,1000,com.android.phone,added application,com.android.phone]"),
      ev(80.0, "am_proc_start", "[0,5743,10200,com.coloros.lockassistant,broadcast,{com.coloros.lockassistant/c.R},{ callingUid = 1000, callingAction = android.intent.action.BOOT_COMPLETED }]"),
      ev(80.1, "am_proc_start", "[0,7246,10282,com.coloros.activation,broadcast,{com.coloros.activation/com.coloros.activation.receiver.BootReceiver},{ callingUid = 1000, callingAction = android.intent.action.MEDIA_MOUNTED }]"),
      ev(81.0, "am_proc_start", "[0,7092,10329,com.qualcomm.qti.workloadclassifier,broadcast,{x/y},{ callingUid = 1000, callingAction = android.intent.action.LOCKED_BOOT_COMPLETED }]"),
      ev(82.0, "am_proc_start", "[0,7300,10330,com.x,pre-top-activity,{x/y}]"),
      ev(82.5, "am_kill ", "[0,7092,com.qualcomm.qti.workloadclassifier,100,crash,0]"),
      ev(82.6, "am_proc_died", "[0,7092,com.qualcomm.qti.workloadclassifier,100,19]"),
      ev(91.0, "am_kill ", "[0,900,old.boot,999,o-kill(4010) K|null with 0MB, 0MB, 0MB]"),
      ev(91.1, "am_kill ", "[0,900,old.boot,999,o-kill(4010) K|null with 0MB, 0MB, 0MB]"),
      ev(91.2, "am_kill ", "[0,1300,com.android.phone,999,empty #33,0]"),
      ev(92.0, "am_proc_died", "[0,7300,com.x,500,10]"),
      ev(93.0, "BroadcastQueue", "Finished processing BOOT_COMPLETED for u0"),
      ev(108.4, "BroadcastQueue", "BOOT_COMPLETED_BROADCAST_COMPLETION_LATENCY_REPORTED action:android.intent.action.BOOT_COMPLETED dispatchLatency:117 completeLatency:48076 dispatchRealLatency:117 completeRealLatency:48076 receiversSize:202 userId:0 userType:android.os.usertype.full.SYSTEM"),
      ev(125.0, "am_proc_start", "[0,7600,10330,com.late,service,{x/y},{ callingPackage = android, serviceType = startService }]")};

  private static String ev(double at, String tag, String msg) {
    return String.format(java.util.Locale.ROOT, "%19.3f   881   963 I %s: %s", 1000000 + at, tag, msg);
  }

  private static final String WANT = "== 每 10 秒拉起几个进程（开机后的秒数）\n"
      + "同时收广播的进程上限 2，开机时不叫醒的接收者 6 个\n"
      + "0-10 秒：拉起 1（服务 1），没了 0：old.boot\n"
      + "10-20 秒：拉起 2（内容提供者 1、别的 1），没了 0：com.oplus.romupdate com.android.phone\n"
      + "80-90 秒：拉起 4（开机广播 2、别的广播 1、界面 1），没了 1（崩溃 1），其中 1 个起来不到一分钟：com.coloros.lockassistant com.coloros.activation com.qualcomm.qti.workloadclassifier com.x\n"
      + "90-100 秒：拉起 0，没了 3（厂商清理 1、系统收的 1、自己退的 1），其中 1 个起来不到一分钟\n"
      + "108 秒：android.intent.action.BOOT_COMPLETED 发完，202 个接收者用了 48.1 秒；开机到这时一共拉起 7，没了 4\n"
      + "120-130 秒：拉起 1（服务 1），没了 0：com.late\n";

  /** 一下拉起很多：写最多的三个是谁要的，只要过一个的不写；下一个 10 秒从头数 */
  @Test
  public void saysWhoAskedForThem() throws Exception {
    String[] who = {"android", "com.b", "com.b", "com.b", "android", "com.c", "com.c", "com.d", "com.d", "com.e", "com.b"}, l = new String[12];
    for (int i = 0; i < who.length; i++) l[i] = ev(21 + i * 0.1, "am_proc_start", "[0," + (500 + i) + ",10001,com.p" + i + ",service,{x/y},{ callingPackage = " + who[i] + ", serviceType = bindService }]");
    l[11] = ev(31, "am_proc_start", "[0,600,10001,com.q,service,{x/y},{ callingPackage = android, serviceType = bindService }]");
    String s = starts("", "", l);
    assertTrue(s, s.contains("20-30 秒：拉起 11（服务 11），没了 0：com.p0 com.p1 com.p2 com.p3 com.p4 com.p5 com.p6 com.p7 com.p8 com.p9 等；谁要的：com.b 4、android 2、com.c 2\n"));
    assertTrue(s, s.contains("30-40 秒：拉起 1（服务 1），没了 0：com.q\n"));
  }

  private int runs;

  /** logd 中途断过一次：第二回从头给出全部，数过的不能再数一遍 */
  private String starts(String from, String to) throws Exception {
    return starts(from, to, EVENTS);
  }

  private String starts(String from, String to, String[] events) throws Exception {
    return starts(from, to, events, "my_company");
  }

  /** 标准布局没有 my_company，名单在安卓自己的三个目录之一（{@link RomSlot#sysconfig}）：都要数得到；没放的是 0 个 */
  @Test
  public void findsTheListOnAStandardLayout() throws Exception {
    for (String at : new String[] {"/product", "/system_ext", "/system"}) assertEquals(at, WANT.replace("接收者 6 个", "接收者 5 个"), starts("", "", EVENTS, at));
    assertEquals(WANT.replace("接收者 6 个", "接收者 0 个"), starts("", "", EVENTS, "/"));
  }

  /** at = 名单在哪个分区；/ 开头的是标准布局，只有一个 / 是没放 */
  private String starts(String from, String to, String[] events, String at) throws Exception {
    File b = dir.newFolder("run" + runs++), bin = new File(b, "bin"), d = new File(b, "d");
    assertTrue(bin.mkdirs() && d.mkdirs());
    String sh = new String(Files.readAllBytes(new File("src/main/assets/romlog.sh").toPath()), StandardCharsets.UTF_8);
    assertTrue("要改坏的地方没有：" + from, sh.contains(from));
    put(new File(b, "r.sh"), sh.replace(from, to).replace("D=/mnt/vendor/vmlog/romlog\n", "D=" + d + "\n").replace("/proc/uptime", b + "/up").replace("/mnt/vendor/my_company", b + (at.startsWith("/") ? "/no" : "/my_company")).replace("in /product /system_ext /system;", "in " + b + "/product " + b + "/system_ext " + b + "/system;"));
    put(new File(b, "up"), "7.93 3.00\n");
    put(new File(b, "all"), String.join("\n", events) + "\n");
    put(new File(b, "part"), String.join("\n", Arrays.copyOf(events, events == EVENTS ? 9 : events.length)) + "\n");
    StringBuilder plan = new StringBuilder();
    if (at.startsWith("/")) RomCalm.plan(plan, true, true, at + "/etc/sysconfig", RomCalm.standard());
    else RomCalm.plan(plan, true, true);
    File list = new File(b, at + "/etc/sysconfig");
    if (!at.equals("/")) {
      assertTrue(list.mkdirs());
      put(new File(list, "com.vm.boot.xml"), plan.substring(plan.indexOf("<config>")));
    }
    fake(bin, "date", "echo 1000007");
    fake(bin, "getprop", "[ \"$1=2\" = " + RomCalm.FEW[0] + " ] && echo 2");
    fake(bin, "logcat", "echo \"$*\" >>" + b + "/args\nif [ -e " + b + "/again ]; then cat " + b + "/all; else : >" + b + "/again; cat " + b + "/part; fi");
    fake(bin, "sleep", "[ $(wc -l <" + b + "/args) -lt 2 ] || : >" + d + "/stop");
    ProcessBuilder p = new ProcessBuilder("sh", b + "/r.sh", "starts");
    p.environment().put("PATH", bin + ":" + System.getenv("PATH"));
    Process r = p.start();
    assertTrue(r.waitFor(20, java.util.concurrent.TimeUnit.SECONDS));
    assertEquals(0, r.exitValue());
    // 时间要用不受时区影响的写法；只要这几个标签，别的一行也不过管道
    assertEquals("-b events,system -v threadtime -v epoch am_proc_start:I am_proc_died:I am_kill:I BroadcastQueue:I *:S", Files.readAllLines(new File(b, "args").toPath()).get(0));
    return new String(Files.readAllBytes(new File(d, "diag-starts.txt").toPath()), StandardCharsets.UTF_8);
  }

  /** 有交换区时才写「压缩内存」那一节：用量、kswapd0 在哪几个核、厂商按用量关后台应用的线 */
  @Test
  public void theDeskReportSaysHowMuchIsCompressed() throws Exception {
    String sh = new String(Files.readAllBytes(new File("src/main/assets/romlog.sh").toPath()), StandardCharsets.UTF_8);
    for (int swap = 0; swap < 2; swap++) {
      File b = dir.newFolder("desk" + swap), bin = new File(b, "bin"), d = new File(b, "d"), ext = new File(b, "my_product/etc/extension");
      for (File f : new File[] {bin, d, ext, new File(b, "proc/75"), new File(b, "proc/76")}) assertTrue(f.mkdirs());
      put(new File(b, "proc/75/comm"), "kcompactd0\n");
      put(new File(b, "proc/76/comm"), "kswapd0\n");
      put(new File(b, "proc/76/status"), "Name:\tkswapd0\nCpus_allowed:\t0f\nCpus_allowed_list:\t0-3\n");
      put(new File(b, "proc/swaps"), "Filename Type Size Used Priority\n" + (swap == 1 ? "/dev/block/zram0 partition 2359292 400000 -2\n" : ""));
      put(new File(ext, "sys_osense_memory_decisionmaker_config.xml"), "<level id=\"1\" triggerUsedSwapPercent=\"75\" x=\"3\"/>\n");
      put(new File(b, "r.sh"), sh.replace("D=/mnt/vendor/vmlog/romlog\n", "D=" + d + "\n").replace("/proc/", b + "/proc/").replace("/my_product", b + "/my_product").replace("/data/oplus", b + "/no"));
      fake(bin, "getprop", "");
      fake(bin, "logcat", "case \"$*\" in *events*) echo '1 I am_kill : [0,9,a,999,o-kill(4010) x]'; echo '1 I am_kill : [0,9,a,999,empty #3,0]';; esac");
      ProcessBuilder p = new ProcessBuilder("sh", b + "/r.sh", "desk");
      p.environment().put("PATH", bin + ":" + System.getenv("PATH"));
      Process r = p.start();
      assertTrue(r.waitFor(20, java.util.concurrent.TimeUnit.SECONDS));
      String s = new String(Files.readAllBytes(new File(d, "diag-desk.txt").toPath()), StandardCharsets.UTF_8);
      assertEquals(s, swap == 1, s.contains("== 压缩内存"));
      assertTrue(s, s.endsWith("== 完\n"));
      if (swap == 1) for (String x : new String[] {"/dev/block/zram0 partition 2359292 400000", "kswapd0 Cpus_allowed_list:\t0-3\n", "1 triggerUsedSwapPercent=\"75\n", "厂商关掉的 1 个"}) assertTrue(x + " 不在\n" + s, s.contains(x));
    }
  }

  /** 内存一节：匿名内存最多的 15 个，只写进程名和 MB。界面线程排队：读线程名不起进程 */
  @Test
  public void theDeskReportSaysWhoseMemoryItIs() throws Exception {
    String sh = new String(Files.readAllBytes(new File("src/main/assets/romlog.sh").toPath()), StandardCharsets.UTF_8);
    File b = dir.newFolder("anon"), bin = new File(b, "bin"), d = new File(b, "d");
    for (File f : new File[] {bin, d}) assertTrue(f.mkdirs());
    put(new File(b, "r.sh"), sh.replace("D=/mnt/vendor/vmlog/romlog\n", "D=" + d + "\n").replace("/proc/", b + "/proc/"));
    for (int i = 1; i <= 20; i++) {
      File p = new File(b, "proc/" + (100 + i));
      assertTrue(p.mkdirs());
      put(new File(p, "status"), "Name:\tx\nVmRSS:\t 9999999 kB\nRssAnon:\t" + String.format("%8d", i * 10 * 1024) + " kB\nRssFile:\t 5 kB\n");
      put(new File(p, "cmdline"), i == 20 ? "system_server\0\0\0\0" : i == 19 ? "/system/bin/surfaceflinger\0-secret\0" : i == 18 ? "com.a.b:remote\0" : i == 17 ? "/vendor/bin/x --key=secret\0" : "com.app" + i + "\0");
    }
    File k = new File(b, "proc/7");  // 内核线程：没有这一行
    assertTrue(k.mkdirs());
    put(new File(k, "status"), "Name:\tkswapd0\n");
    put(new File(k, "cmdline"), "");
    File t = new File(b, "proc/120/task/120"), r2 = new File(b, "proc/120/task/121"), r3 = new File(b, "proc/120/task/122");
    for (File f : new File[] {t, r2, r3}) assertTrue(f.mkdirs());
    put(new File(t, "comm"), "ndroid.launcher\n");
    put(new File(r2, "comm"), "RenderThread\n");
    put(new File(r3, "comm"), "a b\n");
    for (File f : new File[] {t, r2, r3}) put(new File(f, "schedstat"), "5000000 7000000 3\n");
    fake(bin, "getprop", "");
    fake(bin, "logcat", "");
    fake(bin, "pidof", "[ $1 = com.android.launcher ] && echo 120");
    fake(bin, "cat", "echo \"$*\" >>" + b + "/cats; exec /bin/cat \"$@\"");
    String tools = System.getenv("VMBENCH_GUEST_TOOLS");
    ProcessBuilder p = new ProcessBuilder(tools != null ? tools + "/sh" : "sh", b + "/r.sh", "desk", "0");
    p.environment().put("PATH", bin + ":" + (tools != null ? tools + ":" : "") + System.getenv("PATH"));
    Process r = p.start();
    assertTrue(r.waitFor(20, java.util.concurrent.TimeUnit.SECONDS));
    String s = new String(Files.readAllBytes(new File(d, "diag-desk.txt").toPath()), StandardCharsets.UTF_8);
    StringBuilder want = new StringBuilder("== 匿名内存最多的 15 个进程（MB）\nsystem_server 200\nsurfaceflinger 190\ncom.a.b:remote 180\nx 170\n");
    for (int i = 16; i > 5; i--) want.append("com.app").append(i).append(' ').append(i * 10).append('\n');
    assertTrue(s, s.contains(want + "== 网页内核\n"));
    assertFalse(s, s.contains("secret"));
    assertTrue(s, s.contains("排队 com.android.launcher 主线程：") && s.contains("排队 com.android.launcher RenderThread：") && !s.contains("a b"));
    String cats = new String(Files.readAllBytes(new File(b, "cats").toPath()), StandardCharsets.UTF_8);
    assertFalse(cats, cats.contains("/task/"));
  }

  private static void put(File f, String s) throws Exception {
    Files.write(f.toPath(), s.getBytes(StandardCharsets.UTF_8));
  }

  private static void fake(File bin, String name, String sh) throws Exception {
    put(new File(bin, name), "#!/bin/sh\n" + sh + "\n");
    assertTrue(new File(bin, name).setExecutable(true));
  }

  @Test
  public void countsWhoStartedWhom() throws Exception {
    assertEquals(WANT, starts("", ""));
  }

  /** 故意写坏的脚本都要抓得到 */
  @Test
  public void brokenCountsAreCaught() throws Exception {
    for (String[] x : new String[][] {{"BOOT_COMPLETED/) boot++", "MEDIA_MOUNTED/) boot++"}, {"if (f[2] in dying) next", ""}, {" && cur * 10 >= from", ""}, {"t - born[pid] < 60", "t - born[pid] < 600"},
        {"int(t / 10) != cur", "int(t / 20) != cur"}, {"delete dying[f[2]]; else {", "{"}, {"/o-kill/", "/lmk/"}, {"l / 1000", "l"}, {"now - up", "now"}, {"\"content provider\"", "\"provider\""}})
      assertNotEquals(x[0], WANT, starts(x[0], x[1]));
  }

  /** log 会把它带起来；它也要在有了 stop 以后停 */
  @Test
  public void theLogStartsItAndStopEndsIt() throws Exception {
    String sh = new String(Files.readAllBytes(new File("src/main/assets/romlog.sh").toPath()), StandardCharsets.UTF_8);
    int a = sh.indexOf("rm -f $D/stop"), b = sh.indexOf("  sh $0 starts &\n"), c = sh.indexOf("    logcat -b all ");
    assertTrue(a > 0 && a < b && b < c);
    assertTrue(sh.contains("(getline x < stop) >= 0 { exit }"));
  }
}
