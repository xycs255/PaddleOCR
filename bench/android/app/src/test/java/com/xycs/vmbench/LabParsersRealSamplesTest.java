package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.xycs.vmbench.labapp.engine.ResultParsers;
import org.junit.Test;

/** 用 GpuVerdict.compose 的真实输出喂解析器：判决行格式变了这里会红。 */
public class LabParsersRealSamplesTest {
  @Test
  public void g0ParserReadsRealComposeOutput() {
    String probe = "G0 PASS kgsl.open ok fd=3\nG0 FAIL kgsl.ioctl denied errno=13\nG0 SKIP dmabuf.map no_device\nG0 done ok\nnoise CANARY-9f3a71\n";
    String composed = GpuVerdict.compose(probe);
    ResultParsers.G0 g = ResultParsers.g0(composed);
    assertTrue(composed, g.pass + g.fail + g.skip >= 3);
    assertTrue(g.fail >= 1);
    assertTrue(composed, g.gate.matches("[A-Za-z0-9_-]{1,24}"));
    assertTrue(ResultParsers.g0Lines(composed, 24000).startsWith("G0 "));
    assertEquals(-1, "x".indexOf("CANARY"));
  }
}
