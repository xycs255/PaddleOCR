package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/** 摘要的「启动信息」里：厂商系统把 my_* 叠到 product 上了没有。行照一加 13 的真机日志写的 */
public class StackedDigestTest {
  private static final String FIVE = "/product/app /product/priv-app /product/lib64 /product/lib /product/overlay";
  private final List<String> log = new ArrayList<>();

  private void plan() {
    log.add("[   0.2] vinit: rom plan lines=60");
  }

  private void init(String dir, String ret) {
    log.add("[   1.1] init: [libfs_mgr] __mount(source=overlay" + (dir.endsWith("/") ? "" : "-overlay") + ",target=" + dir + ",type=overlay,lowerdir=/mnt/vendor/my_region/x:/mnt/vendor/my_product/x:/product/x,userxattr)=" + ret);
  }

  private String line() {
    String r = null;
    for (String l : LogDigest.digest(log, "", null).split("\n")) if (l.startsWith("厂商叠加：")) r = l;
    return r;
  }

  @Test
  public void whatInitDid() {
    plan();
    for (String d : FIVE.split(" ")) init(d, "0");
    init("/product/etc/permissions/", "0");
    assertEquals("厂商叠加：它自己的 init 叠上 6 处 " + FIVE.replace(" ", "、") + "、/product/etc/permissions", line());
  }

  @Test
  public void whatIsMissingIsSaid() {
    plan();
    log.add("[   0.3] vinit: rom ok overlay /product/app 3 层，没有 /my_preload/app");
    log.add("[   0.3] vinit: rom ok overlay /product/lib 没有这个目录，不用挂");
    log.add("[   0.3] vinit: rom warn overlay /product/x 叠不上（Invalid argument）");
    assertEquals("厂商叠加：没看到它自己的 init 叠；vinit 叠上 /product/app；出错 /product/x（vinit）；没看到叠 /product/priv-app、/product/lib64、/product/lib、/product/overlay，init 起来了还这样的话，那里的厂商应用、库或资源会缺", line());
    init("/product/lib64", "-1: Invalid argument");
    init("/product/lib", "0");
    assertTrue(line(), line().contains("init 叠上 1 处 /product/lib；") && line().contains("、/product/lib64（-1: Invalid argument）") && line().contains("；没看到叠 /product/priv-app、/product/lib64、/product/overlay，"));
    // 中途重启过：说的是最后一次
    plan();
    for (String d : FIVE.split(" ")) init(d, "0");
    assertFalse(line(), line().contains("没看到叠") || line().contains("vinit"));
    plan();
    assertTrue(line(), line().startsWith("厂商叠加：没看到它自己的 init 叠；没看到叠 /product/app、"));
  }

  /** 系统里缺的、开机时补上的（硬件服务管理器），和停掉的用不了的服务：说成人话，只说最后一次开机 */
  @Test
  public void whatTheSystemLacksIsSaid() {
    plan();
    assertFalse(LogDigest.digest(log, "", null).contains("系统缺的"));
    log.add("[   0.3] vinit: rom warn hidl /system_ext/bin/hwservicemanager vm.disks 里没有这块盘");
    assertTrue(LogDigest.digest(log, "", null).contains("\n系统缺的：系统里没有硬件服务管理器，也没补上，多半到不了桌面：/system_ext/bin/hwservicemanager vm.disks 里没有这块盘\n"));
    plan();
    log.add("[   0.3] vinit: rom ok hidl /system_ext/bin/hwservicemanager 系统里没有，用安卓 14 原版的");
    log.add("[   9.1] vinit: rom ok svc edgetpu_app_service 一直崩（SIGILL，这颗处理器没有它要的指令），停掉了");
    log.add("[  19.1] vinit: rom ok svc edgetpu_app_service 一直崩（SIGILL，这颗处理器没有它要的指令），停掉了");
    String d = LogDigest.digest(log, "", null);
    assertTrue(d, d.contains("\n系统缺的：系统里没有硬件服务管理器，开机时用安卓 14 原版的补上了；停掉了一起来就崩的厂商服务 edgetpu_app_service，它们要的处理器指令这部手机没有\n"));
    log.add("[  28.1] E/hwservicemanager(  267): getFrameworkHalManifest: status from fetching VINTF information: -2");
    assertTrue(LogDigest.digest(log, "", null).contains("补上了，但它没读成系统清单，Wi-Fi、声音的服务会崩；"));
    log.add("[  29.1] init: Service 'hwservicemanager' (pid 301) received SIGABRT");
    log.add("[  39.1] init: Service 'hwservicemanager' (pid 302) received SIGTERM");
    assertTrue(LogDigest.digest(log, "", null).contains("补上了，但它自己退出过 1 次，也没读成系统清单，Wi-Fi、声音的服务会崩；"));
  }

  /** vinit 说的亮度补丁、媒体模块补丁（安卓 17 放视频）那一行留在摘要里，好认出打上没有；没有那一行就不提 */
  @Test
  public void theBrightnessPatchIsKept() {
    assertFalse(LogDigest.digest(log, "", null).contains("brightness"));
    assertFalse(LogDigest.digest(log, "", null).contains("swcodec"));
    for (String w : new String[] {"brightness patch ok", "brightness patch skipped (unknown hwc3)", "swcodec libui patch ok (2)", "swcodec libui patch skipped (unknown code)"}) {
      log.add("[   0.4] vinit: " + w);
      for (int i = 0; i < 3000; i++) log.add("[  " + (5 + i / 100) + "." + i % 100 + "] init: x");  // 末尾那几行里看不到它了
      String t = LogDigest.digest(log, "", null);
      assertTrue(t, t.contains("vinit: " + w));
    }
  }

  /** 标准布局的厂商系统没有 my_*：不能说它缺；以后又开了一加的照说 */
  @Test
  public void aStandardLayoutHasNothingToStack() {
    plan();
    log.add("[   0.2] vinit: rom layout standard（只给一加、OPPO、realme 的几处改动不做）");
    log.add("[   0.3] vinit: rom ok overlay /product/app 2 层");
    assertEquals(null, line());
    plan();
    assertTrue(line(), line().contains("没看到叠 /product/app、"));
  }

  @Test
  public void otherSystemsSayNothing() {
    init("/product/app", "0");
    assertEquals(null, line());
    plan();
    for (int i = 0; i < 5000; i++) init("/product/" + i, "0");
    assertTrue(line(), line().contains("叠上 40 处") && line().length() < 640);
  }
}
