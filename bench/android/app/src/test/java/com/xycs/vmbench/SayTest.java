package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 引擎的中文原话显示出来是什么：中文照系统设置的写法，英文里没有中文；拼起来的、以前存下的也认得；不认得的原样 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class SayTest {
  @Before
  public void setUp() {
    Words.init(RuntimeEnvironment.getApplication());
  }

  private static void eq(String want, String zh) {
    assertEquals(want, Say.of(zh));
  }

  @Test
  public void chinese() {
    eq("启动中：启动内核", "启动中：内核");
    eq("正在重启", "重启中……");
    eq("需要先关机", "先关机");
    eq("开机失败：本机内存不足", "开机失败：手机内存不够。");
    eq("导入失败：无权读写此文件", "导入失败：系统不让读写这个文件");
    eq("正在下载“Android 14”，同时只能下载一个", "正在下载「Android 14」，一次只下一个");
  }

  @Test
  @Config(qualifiers = "+en")
  public void english() {
    eq("Starting: Kernel", "启动中：内核");
    eq("Restarting", "重启中……");
    eq("Shut down first", "先关机");
    eq("Couldn’t start: Not enough memory on this phone", "开机失败：手机内存不够。");
    eq("In progress: Create snapshot", "拍快照，等它做完");
    eq("Import backup failed: Not enough storage on this phone", "导入备份失败：手机空间不够");
    eq("Create snapshot: canceled", "拍快照：已取消");
    eq("Not enough storage: needs about 6.1 GB, 2.0 GB available", "手机空间不够：约要 6.1 GB，只剩 2.0 GB");
  }

  /** 几段拼起来的：每段都认得才拼，句子中间的小写；两句以上每句带句号；名字里的字不动 */
  @Test
  @Config(qualifiers = "+en")
  public void joined() {
    eq("12 passed, 1 failed, 2 with warnings", "通过 12 项，没过 1 项，留意 2 项");
    eq("Connection lost. Retrying in 15s (attempt 3).", "网络断了，15 秒后自动重试（第 3 次）");
    eq("Android 16, 17 lacks required kernel features and probably won’t start", "安卓 16、17 缺开机必需的内核能力，多半开不了机");
    eq("Shut down 小明的手机 first", "「小明的手机」还开着，先关掉它");
    eq("From the VM: Vibrated\n\nThis phone: Muted", "第一下，从虚拟手机里发的：已经叫手机振。\n\n手机这边：手机静音着");
    eq("Fast mode failed to start (startup timed out)", "快速模式没开成（开了很久没到桌面）");
  }

  /** 认不得的那句原样，别的句子照样译；没有中文的、空的不动 */
  @Test
  @Config(qualifiers = "+en")
  public void unknownStays() {
    eq("这句话没有对照", "这句话没有对照");
    eq("Canceled. 这句话没有对照。", "已取消。这句话没有对照。");
    eq("EIO 5", "EIO 5");
    eq("", "");
    assertNull(Say.of(null));
  }

  @Test
  public void unknownStaysInChinese() {
    eq("已取消。这句话没有对照", "已取消。这句话没有对照。");
    // 短的对照（「先{s}」）不乱套：后半句认不得就整句不动
    eq("先喝口水", "先喝口水");
  }

  /** 每一条对照的左边在引擎源码里找得到：引擎改了字，这里会红，跟着改 SayTable */
  @Test
  public void tableFollowsTheEngine() throws IOException {
    StringBuilder b = new StringBuilder();
    try (Stream<Path> s = Files.walk(new File("src/main/java").toPath())) {
      for (Path p : s.filter(x -> x.toString().matches(".*\\.(java|kt)") && !x.endsWith("SayTable.java")).collect(Collectors.toList())) {
        b.append('\n').append(new String(Files.readAllBytes(p), StandardCharsets.UTF_8));
      }
    }
    String src = b.toString().replaceAll("\"\\s*\\+\\s*\"", "");
    // 源码里是几段拼出来的
    Set<String> joined = new HashSet<>(Arrays.asList("系统的服务", "系统的一个服务没启动成功", "系统的一个服务反复退出", "开了很久没开到桌面", "虚拟机里的程序要求重启或关机",
        "或者请复制诊断摘要发给开发者", "在手机的 Download/灵卓 里", "原版系统带着第", "只看了不到", "虚拟机的时间快", "虚拟机的时间慢", "抽样有很多种颜色",
        "它要的库都在系统这一边", "个核心程序要的库都在系统这一边", "重开 App就好", "虚拟机关机再开就好", "手机上的 App 自己能解析", "手机上的 App 自己也解析不了",
        "% 到", "倍或多", "手机上没画错", "虚拟机里画坏了", "手机没让清掉缓存", "网络程序没在运行", "网络程序还没说过解析的结果", "但安卓还没确认能上网"));
    List<String> lost = new ArrayList<>();
    for (SayTable.Row r : SayTable.ROWS) {
      for (String p : r.zh.split("\\{\\w?\\}|[，。；：、（）「」]| ?\\d+ ?")) {
        String t = p.trim();
        if (t.length() >= 2 && !src.contains(t) && !joined.contains(t)) lost.add(r.zh + " ← " + t);
      }
    }
    assertEquals("引擎里没有这些字了，改 SayTable 的左边", new ArrayList<>(), lost);
  }

  /** 左边不重样，空位和资源对得上，没有空位的资源里没有占位符 */
  @Test
  public void tableIsWellFormed() {
    Set<String> seen = new HashSet<>();
    for (SayTable.Row r : SayTable.ROWS) {
      assertTrue("写了两遍：" + r.zh, seen.add(r.zh));
      for (int i = 1; i < r.kind.length; i++) assertFalse("两个空位挨着：" + r.zh, r.text[i].isEmpty());
      if (r.id == 0) continue;
      String s = Words.get(r.id);
      java.util.regex.Matcher m = java.util.regex.Pattern.compile("%(\\d)\\$s").matcher(s);
      while (m.find()) assertTrue(r.zh + " → " + s, Integer.parseInt(m.group(1)) <= r.kind.length);
    }
  }

  /** 引擎里成表的名字、标题，英文里一个都不漏 */
  @Test
  @Config(qualifiers = "+en")
  public void tablesInEnglish() {
    List<String> l = new ArrayList<>();
    for (String[] s : VmEngine.STAGES) l.add(s[1]);
    for (String[] a : new String[][] {SelfCheck.MARK, CohostCheck.MARK, DiskCheck.MARK, DiskCheck.NAME, DiskCheck.PHASE_NAME, KPerf.MARK, KPerf.STATE, RunMode.NAME, RunMode.DESC,
        RunMode.JIT_NAME, RunMode.DIRECT_NAME, MakerBoost.NAME, GpuCheck.NAME}) {
      l.addAll(Arrays.asList(a));
    }
    l.addAll(Arrays.asList(SelfCheck.TITLE, CohostCheck.TITLE, KernelCheck.TITLE, DiskCheck.TITLE, GpuCheck.TITLE, GpuCheck.GLYPH_TITLE, GpuSpeed.TITLE, KPerf.TITLE, Gap.TITLE,
        FrameLedger.TITLE, SlideTest.TITLE, SlideCompare.TITLE, RunMode.DIRECT_TITLE, RunMode.JIT_TITLE, GpuPass.TITLE, PhoneVsync.TITLE, MakerBoost.TITLE, MakerBoost.STOCK_TITLE, AppOpens.TITLE,
        RomScan.TITLE, SelinuxMode.ABOUT, VmEngine.TRIAL_FIRST));
    for (GuestWifi.State x : GuestWifi.State.values()) l.add(x.text);
    for (Identity.Field x : Identity.Field.values()) l.add(x.title);
    for (CohostCheck.Step x : CohostCheck.STEPS) l.add(x.name);
    for (com.xycs.vmbench.rom.RomReport.Result x : com.xycs.vmbench.rom.RomReport.Result.values()) l.add(x.label);
    for (com.xycs.vmbench.rom.RomReport.State x : com.xycs.vmbench.rom.RomReport.State.values()) l.add(x.label);
    for (com.xycs.vmbench.rom.RomReport.Fate x : com.xycs.vmbench.rom.RomReport.Fate.values()) l.add(x.label);
    for (com.xycs.vmbench.rom.RomReport.Group x : com.xycs.vmbench.rom.RomReport.Group.values()) l.add(x.label);
    for (String n : com.xycs.vmbench.rom.RomReport.NOTICES) l.add(n);
    List<String> bad = new ArrayList<>();
    for (String s : l) if (s != null && Say.han(Say.of(s))) bad.add(s + " → " + Say.of(s));
    assertEquals(new ArrayList<>(), bad);
  }
}
