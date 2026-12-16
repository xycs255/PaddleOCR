package com.xycs.vmbench.labapp.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.Test;

/** 引擎「开不了机」的中文原因 -> 短码：映射钉死；每个片段都必须还在引擎源文件里（引擎改措辞，这里变红）。 */
public class ReasonCodesTest {
  @Test
  public void everyFragmentIsStillInTheEngineSource() throws Exception {
    File src = new File("src/main/java/com/xycs/vmbench/VmEngine.java");
    assertTrue(src.getAbsolutePath(), src.isFile());
    String text = new String(Files.readAllBytes(src.toPath()), StandardCharsets.UTF_8);
    for (String[] row : ReasonCodes.TABLE) assertTrue("引擎源文件里找不到：" + row[0], text.contains(row[0]));
  }

  @Test
  public void mappingIsPinned() {
    assertEquals("already_running", ReasonCodes.of("已经在运行"));
    assertEquals("other_vm_running", ReasonCodes.of("「我的手机」还开着，先关掉它"));
    assertEquals("booting", ReasonCodes.of("正在启动"));
    assertEquals("gpu_busy", ReasonCodes.of("GPU 探路在跑，等它做完"));
    assertEquals("gpu_busy", ReasonCodes.of("上次 GPU 探路卡住了，请先重启 App"));
    assertEquals("no_kernel", ReasonCodes.of("这个 APK 里没有安卓版内核（编译时没运行 android/build-app.sh）"));
    assertEquals("no_image", ReasonCodes.of("还没下载系统"));
    assertEquals("gsi_missing", ReasonCodes.of("它用的导入系统已经删了，在设置里换一个系统或重新导入"));
    assertEquals("phantom_limit", ReasonCodes.of("同址模式（cohost=all）要先在系统「开发者选项」里停用子进程限制"));
    assertEquals("job_busy", ReasonCodes.of("正在导入，等它做完"));
    assertEquals("cannot_start", ReasonCodes.of("某个没见过的新原因"));
    assertNull(ReasonCodes.of(null));
    assertNull(ReasonCodes.blockedCode(null));
    assertEquals("blocked:no_image", ReasonCodes.blockedCode("还没下载系统"));
  }

  @Test
  public void codesAreValidAndNeverEchoVmNames() {
    String c = ReasonCodes.blockedCode("「CANARY-9f3a71」还开着，先关掉它");
    assertEquals("blocked:other_vm_running", c);
    assertTrue(c.matches("[a-z0-9_.:-]{1,32}"));
    for (String[] row : ReasonCodes.TABLE) assertTrue(("blocked:" + row[1]).matches("[a-z0-9_.:-]{1,32}"));
  }

  @Test
  public void gpuBlockedCodes() {
    assertEquals("blocked:vm_running", ReasonCodes.gpuBlockedCode("要先停掉虚拟机才能跑 GPU 探路"));
    assertEquals("blocked:engine_busy", ReasonCodes.gpuBlockedCode("上次 GPU 探路卡住了"));
    assertNull(ReasonCodes.gpuBlockedCode(null));
  }
}
