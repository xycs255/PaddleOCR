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

  /** 每条都有一句人话和依据；不建议停桌面这些；说「处理了」的，计划里真的有 */
  @Test public void everyRowSaysWhyAndNothingImportantIsStopped() {
    Set<String> keys = new HashSet<>();
    for (RomNeeds.Need n : RomNeeds.ALL) {
      assertTrue(n.key, keys.add(n.key) && n.say.length() > 4 && n.say.length() < 60 && n.basis.length() > 4);
      for (String no : new String[] {"桌面", "SystemUI", "launcher", "com.android.phone", "拨号", "建议停"}) assertFalse(n.say, n.say.contains(no));
      assertFalse("不许说有", n.say.contains("假装"));
    }
    for (String k : new String[] {"ICryptoeng", "IOplusProject", "IRadioConfig", "ocenter"}) assertEquals(k, RomNeeds.Tier.HANDLED, RomNeeds.of(k).tier);
    Set<String> lean = new HashSet<>(java.util.Arrays.asList(RomSlot.LEAN_PROPS));
    assertTrue(lean.contains("ro.radio.noril=true") && lean.contains("persist.sys.ocenter.enable=false"));
    assertEquals(RomNeeds.Tier.IGNORE, RomNeeds.of("a.ICharger/default").tier);
    assertTrue(RomNeeds.of("ISubsysRadio").say.contains("不能停"));
  }
}
