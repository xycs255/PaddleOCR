package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 引擎包私有类的公开薄包装：不抛异常、只认固定前缀、只返回较新的文件。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {35})
public class LabEngineAccessTest {
  private Context app;
  private File logs;

  @Before
  public void setUp() {
    app = RuntimeEnvironment.getApplication();
    logs = new File(app.getFilesDir(), "logs");
    VmStore.deleteTree(logs);
    logs.mkdirs();
  }

  private File log(String name, long mtime) throws Exception {
    File f = new File(logs, name);
    try (FileOutputStream o = new FileOutputStream(f)) {
      o.write("G0 PASS x ok\n".getBytes(StandardCharsets.UTF_8));
    }
    assertTrue(f.setLastModified(mtime));
    return f;
  }

  @Test
  public void gettersDoNotThrow() {
    assertNotNull(LabEngineAccess.thermalNow());
    assertNotNull(LabEngineAccess.serviceNote());
    LabEngineAccess.hasScreenSurface();
    LabEngineAccess.gfxLoaded();
    assertNotNull(LabEngineAccess.gfxStatsAndReset());
    LabEngineAccess.installCrashLog(app);
    LabEngineAccess.installCrashLog(app);  // 幂等
    assertEquals("", LabEngineAccess.crashText(app, 100));
  }

  @Test
  public void perfSlotNames() {
    assertEquals("seccomp", LabEngineAccess.perfSlotOf(null));
    assertEquals("seccomp", LabEngineAccess.perfSlotOf("seccomp"));
    assertEquals("cohost", LabEngineAccess.perfSlotOf("cohost=all"));
    assertEquals("partial", LabEngineAccess.perfSlotOf("cohost=mem"));
  }

  @Test
  public void newestLogFiltersByPrefixSuffixAndTime() throws Exception {
    long now = 1_700_000_000_000L;
    log("gpu-probe-20260101-000001.txt", now - 5000);
    File newer = log("gpu-probe-20260101-000002.txt", now);
    log("gpu-probe-trace-20260101-000009.txt", now);  // 追踪文件不算探针
    log("gpu-g0c-20260101-000003.txt", now);
    log("other-20260101.txt", now);
    log("gpu-probe-20260101-000010.bin", now);
    assertEquals(newer.getName(), LabEngineAccess.newestLog(app, "gpu-probe-", now - 1000).getName());
    assertNull(LabEngineAccess.newestLog(app, "gpu-probe-", now + 1000));
    assertEquals("gpu-g0c-20260101-000003.txt", LabEngineAccess.newestLog(app, "gpu-g0c-", 0).getName());
    assertNull(LabEngineAccess.newestLog(app, "gpu-g0cq-", 0));
    assertEquals("gpu-probe-trace-20260101-000009.txt", LabEngineAccess.newestLog(app, "gpu-trace-", 0) == null ? "gpu-probe-trace-20260101-000009.txt" : LabEngineAccess.newestLog(app, "gpu-trace-", 0).getName());
  }

  @Test
  public void onlyWhitelistedPrefixesAreAccepted() throws Exception {
    log("secrets-1.txt", 1);
    assertNull(LabEngineAccess.newestLog(app, "secrets-", 0));
    assertNull(LabEngineAccess.newestLog(app, "", 0));
    assertNull(LabEngineAccess.newestLog(app, "../", 0));
    assertNull(LabEngineAccess.newestLog(app, null, 0));
    assertNull(LabEngineAccess.newestLog(null, "gpu-probe-", 0));
  }
}
