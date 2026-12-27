package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

public class LogFloodTest {
  private static String l(int s, int ms, int tid, String rest) {
    return String.format("12-27 16:55:%02d.%03d  5762 %5d %s\n", s, ms, tid, rest);
  }

  private static byte[] thin(LogFlood f, byte[] in, int step) throws Exception {
    ByteArrayOutputStream b = new ByteArrayOutputStream();
    try (OutputStream o = f.to(b)) {
      for (int i = 0; i < in.length; i += step) o.write(in, i, Math.min(step, in.length - i));
    }
    return b.toByteArray();
  }

  /** 两句轮着刷、别的线程插在中间：每句每秒留 50 遍，别的一行不少，略去多少写出来 */
  @Test public void aFloodIsThinned() throws Exception {
    StringBuilder b = new StringBuilder("--------- beginning of main\n");
    for (int i = 0; i < 4000; i++) {
      b.append(l(25, i / 4, 7471, "I TapHttp.:  RetryAndFollowUp 第" + i + "次"));
      b.append(l(25, i / 4, 7471, "D TapHttp.:  StreamAllocation"));
      if (i % 100 == 0) b.append(l(25, i / 4, 1501, "D Wifi: other " + (char) ('a' + i / 100)));
    }
    b.append(l(26, 0, 7471, "I TapHttp.:  RetryAndFollowUp 第1次"));
    String in = b.toString();
    for (int step : new int[] {1, 7, 65536}) {
      LogFlood f = new LogFlood();
      String t = new String(thin(f, in.getBytes(StandardCharsets.UTF_8), step), StandardCharsets.UTF_8);
      assertEquals(2 * 3950, f.dropped);
      assertEquals(51, t.split("RetryAndFollowUp 第\\d", -1).length - 1 - (t.contains("略去：I TapHttp.:  RetryAndFollowUp") ? 1 : 0));
      assertEquals(40, t.split("D Wifi: other", -1).length - 1);
      assertTrue(t, t.contains("（16:55:25 这一秒里，线程 5762 7471 同样的话还有 3950 行，略去：I TapHttp.:  RetryAndFollowUp 第49次）\n"));
      assertTrue(t, t.startsWith("--------- beginning of main\n") && t.endsWith("\n" + l(26, 0, 7471, "I TapHttp.:  RetryAndFollowUp 第1次")));
    }
  }

  /** 平常的日志、不是日志的、没有换行的一大块、不是 UTF-8 的字节：一个字节都不变 */
  @Test public void theRestIsUntouched() throws Exception {
    ByteArrayOutputStream b = new ByteArrayOutputStream();
    for (int i = 0; i < 2000; i++) b.write(l(i % 60, 0, i % 30, "I x: 同样的话 " + i).getBytes(StandardCharsets.UTF_8));
    b.write(new byte[] {(byte) 0xff, (byte) 0xfe, '\r', '\n', 0, '\n', '\n'});
    byte[] big = new byte[300_000];
    java.util.Arrays.fill(big, (byte) 'z');
    b.write(big);
    b.write("\nend".getBytes(StandardCharsets.UTF_8));
    LogFlood f = new LogFlood();
    org.junit.Assert.assertArrayEquals(b.toByteArray(), thin(f, b.toByteArray(), 4099));
    assertEquals(0, f.dropped);
  }

  @Test public void theSpinnerIsNamed() {
    LogFlood f = new LogFlood();
    for (int s = 25; s < 27; s++) for (int i = 0; i < 1000 * (s - 24); i++) {
      f.add(l(s, i / 4, 7471, "I TapHttp.:  RetryAndFollowUp").trim());
      f.add(l(s, i / 4, 7471, "D TapHttp.:  StreamAllocation").trim());
    }
    for (int i = 0; i < 499; i++) f.add(l(30, i, 7, "I y: z").trim());
    List<String> l = f.spins(Collections.singletonMap("5762", "com.heytap.browser"));
    assertEquals(l.toString(), 1, l.size());
    assertEquals("com.heytap.browser（进程 5762） 的线程 7471：16:55:25 起有 2 秒在空转，最多一秒 4000 行，一共 6000 行，占收到的系统日志 92%：I TapHttp.:  RetryAndFollowUp", l.get(0));
    assertEquals(0, new LogFlood().spins(Collections.emptyMap()).size());
  }
}
