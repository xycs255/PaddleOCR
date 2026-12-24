package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.Test;

public class NetProbeTest {
  private static final String A = NetProbe.HOSTS.get(0), C = NetProbe.HOSTS.get(2), D = NetProbe.HOSTS.get(3);

  @Test public void picksTheFirstThatWorks() {
    NetProbe p = NetProbe.pick(null, (h, s) -> h.equals(D) || h.equals(C) && !s, 3000, 50);
    assertEquals(C + " " + D, p.text());
    assertEquals("只有 HTTP 通", D + " -", NetProbe.pick(null, (h, s) -> h.equals(D) && !s, 3000, 50).text());
    assertEquals("只有 HTTPS 通：两样都用它", D + " " + D, NetProbe.pick(null, (h, s) -> h.equals(D) && s, 3000, 50).text());
  }

  @Test public void keepsTheLastOneWhileItWorks() {
    NetProbe last = new NetProbe(C, D);
    assertSame(last, NetProbe.pick(last, (h, s) -> true, 3000, 50000));
    assertNull(NetProbe.pick(last, (h, s) -> false, 3000, 50));
    assertEquals(A + " " + A, NetProbe.pick(last, (h, s) -> h.equals(A), 3000, 50).text());
  }

  @Test public void stuckHostsDoNotHoldItUp() {
    long t = System.nanoTime();
    NetProbe p = NetProbe.pick(null, (h, s) -> {
      if (h.equals(C)) return true;
      try {
        Thread.sleep(20_000);
      } catch (InterruptedException ignored) {
      }
      return true;
    }, 3000, 100);
    assertEquals(C + " " + C, p.text());
    assertTrue((System.nanoTime() - t) / 1_000_000 < 2000);
  }

  @Test public void textRoundTrip() {
    assertEquals(C + " " + D, NetProbe.parse(new NetProbe(C, D).text()).text());
    assertNull(NetProbe.parse(C + " -").https);
    for (String s : new String[] {null, "- " + C, "", C, "x'; reboot;' " + C, C + " " + D + " " + A}) assertNull(s, NetProbe.parse(s));
  }

  @Test public void commandAndCheckHosts() {
    String c = NetProbe.command(new NetProbe(C, D));
    assertTrue(c, c.contains("captive_portal_http_url http://" + C + "/generate_204;") && c.contains("captive_portal_https_url https://" + D + "/generate_204;"));
    assertEquals("控制台一行放得下（终端一行最多 4095 字节）", true, c.length() < 1000);
    assertTrue(c, c.contains("captive_portal_use_https 1'"));
    assertTrue(NetProbe.command(new NetProbe(C, null)).contains("captive_portal_use_https 0'"));
    assertTrue(NetProbe.command(null).contains(A) && NetProbe.command(null).contains("use_https 1"));
    assertEquals(Arrays.asList(D, A, NetProbe.HOSTS.get(1), C), NetProbe.checkHosts(new NetProbe(D, C)));
    assertEquals(NetProbe.HOSTS.subList(0, 4), NetProbe.checkHosts(null));
  }

  @Test public void only204Counts() throws Exception {
    assertTrue(serve("HTTP/1.1 204 No Content\r\n\r\n"));
    assertTrue(serve("HTTP/1.0 204\r\n\r\n"));
    assertFalse("要登录的网络会跳转", serve("HTTP/1.1 302 Found\r\nLocation: http://x/\r\n\r\n"));
    assertFalse(serve("HTTP/1.1 200 OK\r\n\r\n204"));
    assertFalse(serve(""));
  }

  private static boolean serve(String answer) throws Exception {
    try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      Thread t = new Thread(() -> {
        try (Socket s = ss.accept()) {
          byte[] b = new byte[512];
          int n = 0;
          while (n < b.length && !new String(b, 0, n, StandardCharsets.US_ASCII).endsWith("\r\n\r\n")) {
            int r = s.getInputStream().read(b, n, b.length - n);
            if (r < 0) break;
            n += r;
          }
          s.getOutputStream().write(answer.getBytes(StandardCharsets.US_ASCII));
        } catch (Exception ignored) {
        }
      });
      t.start();
      boolean r = NetProbe.plain("127.0.0.1", ss.getLocalPort());
      t.join(3000);
      return r;
    }
  }
}
