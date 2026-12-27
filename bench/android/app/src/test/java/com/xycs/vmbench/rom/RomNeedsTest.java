package com.xycs.vmbench.rom;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.HashSet;
import java.util.Set;
import org.junit.Test;

public class RomNeedsTest {
  @Test public void namesAreMatchedWhole() {
    assertEquals("ICryptoeng", RomNeeds.of("vendor.oplus.hardware.cryptoeng.ICryptoeng/default").key);
    assertEquals("IWifi", RomNeeds.of("android.hardware.wifi@1.0::IWifi/default").key);
    assertEquals("ISubsysRadio", RomNeeds.of("ISubsysRadio/slot1").key);
    assertEquals("activity", RomNeeds.of("activity").key);
    // IPerf 和 IPerformance、IRadioConfig 和 IRadio 不是一回事
    assertEquals("IPerf", RomNeeds.of("vendor.qti.hardware.perf2.IPerf/default").key);
    assertEquals("IPerformance", RomNeeds.of("vendor.oplus.hardware.performance.IPerformance/default").key);
    for (String s : new String[] {null, "", "/", ".", "android.hardware.radio.IRadio/default", "x.ICryptoengX/default", "ICryptoeng.x", "activity_task"}) assertNull(s, RomNeeds.of(s));
    assertEquals("ICryptoeng", RomNeeds.brief("vendor.oplus.hardware.cryptoeng.ICryptoeng/default"));
    assertEquals("IWifi/a.b", RomNeeds.brief("android.hardware.wifi@1.0::IWifi/a.b"));
    assertEquals("activity", RomNeeds.brief("activity"));
  }

  private static String off(String feature) {
    return "<unavailable-oplus-feature name=\"oplus.software." + feature + "\"/>";
  }

  /** 每条都有一句人话和依据；不建议停桌面这些；说「处理了」的，计划里真的有 */
  @Test public void everyRowSaysWhyAndNothingImportantIsStopped() {
    Set<String> keys = new HashSet<>();
    for (RomNeeds.Need n : RomNeeds.ALL) {
      assertTrue(n.key, keys.add(n.key) && n.say.length() > 4 && n.say.length() < 60 && n.basis.length() > 4);
      for (String no : new String[] {"桌面", "SystemUI", "launcher", "com.android.phone", "拨号", "建议停"}) assertFalse(n.say, n.say.contains(no));
      assertFalse("不许说有", n.say.contains("假装"));
    }
    for (String k : new String[] {"ICryptoeng", "IOplusProject", "IRadioConfig", "ocenter"}) assertEquals(k, RomNeeds.Tier.HANDLED, RomNeeds.of(k).tier);
    // 说处理了的，开机清单里就要有那一行；多说一条这里也会红
    String plan = RomSlot.parse("vmrom-facts 1\npart system 4096 " + "0".repeat(64) + "\nblank my_company\nend\n").plan(true);
    java.util.Map<String, String[]> did = new java.util.HashMap<>();
    did.put("ICryptoeng", new String[] {"\nblank /system/lib64/lib_oplus_security.so\n"});
    did.put("IOplusProject", new String[] {"\nblank /system_ext/bin/minidumpreader\n", "\nprop persist.sys.saupwk_test=true\n"});
    did.put("IRadioConfig", new String[] {"\nprop ro.radio.noril=true\n"});
    did.put("ocenter", new String[] {"\nprop persist.sys.ocenter.enable=false\n"});
    did.put("IDmtpService", new String[] {off("radio.virtualmodem_support")});
    did.put("IDisplayColorFeature", new String[] {off("display.color_space_support"), off("display.game_color_space_support"), "\nfeature-off " + RomSlot.DISPLAY_TABLE + " Sharpness\n"});
    for (RomNeeds.Need n : RomNeeds.ALL) {
      assertEquals(n.key, n.tier == RomNeeds.Tier.HANDLED, did.containsKey(n.key));
      if (did.containsKey(n.key)) for (String s : did.get(n.key)) assertTrue(n.key + s, plan.contains(s));
    }
    // 真的有东西在等它，不能说没有等待
    assertEquals(RomNeeds.Tier.OPEN, RomNeeds.of("vendor.oplus.hardware.performance.IPerformance/default").tier);
    assertTrue(RomNeeds.of("IPerformance").say.contains("等 5 秒"));
    for (String k : new String[] {"vendor.qti.hardware.wifi.keystore@1.0::IKeystoreExt/default", "vendor.oplus.hardware.touch.IOplusTouch/default"}) assertEquals(k, RomNeeds.Tier.IGNORE, RomNeeds.of(k).tier);
    for (String k : new String[] {"IGameOptHalService", "IOplusMisc", "IQspmhal", "Idiag", "IOplusLogCore", "IRadioStable", "IOplusWifiService", "IOplusSupplicant", "ISubsys", "IImsRtp", "IOplusEsim"}) {
      RomNeeds.Need n = RomNeeds.of("vendor.x." + k + "/default");
      assertEquals(k, RomNeeds.Tier.IGNORE, n.tier);
      assertTrue(n.say, n.say.endsWith("查不到就走") && n.basis.contains("v165、v166"));
    }
    // 一直有人在找它，写成「不用管」就看不见了，所以走 RomWhy.FIXED。
    // 相机的那个（真名是 ICameraRfiService）v165、v166 各找过一次，会不会等没有核过，不猜
    assertNull(RomNeeds.of("oplusnetworkstack"));
    for (String k : new String[] {"vendor.x.ICameraRfi/default", "vendor.oplus.hardware.camera_rfi.ICameraRfiService/default"}) assertNull(k, RomNeeds.of(k));
    Set<String> lean = new HashSet<>(java.util.Arrays.asList(RomSlot.LEAN_PROPS));
    assertTrue(lean.contains("ro.radio.noril=true") && lean.contains("persist.sys.ocenter.enable=false"));
    assertEquals(RomNeeds.Tier.IGNORE, RomNeeds.of("a.ICharger/default").tier);
    assertTrue(RomNeeds.of("ISubsysRadio").say.contains("不能停"));
  }
}
