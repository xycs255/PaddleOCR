package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** HostFacts.phantomLimitOff：与原来 ui/Actions.kt 里的写法同一个映射；界面里的 PagesKt.phantomLimitOff 转发到它。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {35})
public class HostFactsTest {
  @After
  public void restore() {
    HostFacts.setReaderForTest(null);
  }

  @Test
  public void mapsTheFeatureFlagLikeTheOriginal() {
    HostFacts.setReaderForTest(k -> "false");
    assertEquals(Boolean.TRUE, HostFacts.phantomLimitOff());
    HostFacts.setReaderForTest(k -> "true");
    assertEquals(Boolean.FALSE, HostFacts.phantomLimitOff());
    HostFacts.setReaderForTest(k -> "");
    assertNull(HostFacts.phantomLimitOff());
    HostFacts.setReaderForTest(k -> "maybe");
    assertNull(HostFacts.phantomLimitOff());
    HostFacts.setReaderForTest(k -> null);
    assertNull(HostFacts.phantomLimitOff());
    HostFacts.setReaderForTest(k -> {
      throw new IllegalStateException("boom");
    });
    assertNull(HostFacts.phantomLimitOff());
  }

  @Test
  public void readsTheSameKeyAsBefore() {
    final String[] seen = new String[1];
    HostFacts.setReaderForTest(k -> {
      seen[0] = k;
      return "";
    });
    HostFacts.phantomLimitOff();
    assertEquals("persist.sys.fflag.override.settings_enable_monitor_phantom_procs", seen[0]);
  }

  @Test
  public void theKotlinWrapperAgrees() {
    HostFacts.setReaderForTest(k -> "false");
    assertEquals(Boolean.TRUE, PagesKt.phantomLimitOff());
    HostFacts.setReaderForTest(k -> "true");
    assertEquals(Boolean.FALSE, PagesKt.phantomLimitOff());
  }
}
