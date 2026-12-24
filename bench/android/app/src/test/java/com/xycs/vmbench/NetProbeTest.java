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
  private static final String A = NetProbe.HOSTS.get(0), B = NetProbe.HOSTS.get(1), C = NetProbe.HOSTS.get(2), D = NetProbe.HOSTS.get(3);

  private static NetProbe pick(NetProbe last, String bad, NetProbe.Try t) {
    return NetProbe.pick(last, bad, t, 3000, 50, 200);
  }

  private static boolean after(long ms) {
    try {
      Thread.sleep(ms);
    } catch (InterruptedException ignored) {
    }
    return true;
  }

  @Test public void picksTheFirstThatWorks() {
    assertEquals("只在不同的主机上通", C + " " + D, pick(null, null, (h, s) -> h.equals(s ? D : C)).text());
    assertEquals("同一个主机两样都通的优先", D + " " + D, pick(null, null, (h, s) -> h.equals(D) || h.equals(C) && !s).text());
    assertEquals("只有 HTTP 通", D + " -", pick(null, null, (h, s) -> h.equals(D) && !s).text());
    assertEquals("只有 HTTPS 通：两样都用它", D + " " + D, pick(null, null, (h, s) -> h.equals(D) && s).text());
  }

  @Test public void waitsForTheSameHost() {
    // 主力机：第一个的 HTTPS 要一秒多，第二个只有 HTTPS 通而且快得多
    NetProbe.Try t = (h, s) -> h.equals(A) ? !s || after(1200) : h.equals(B) && s;
    assertEquals(A + " " + A, NetProbe.pick(null, null, t, 6000, 700, 3500).text());
    assertEquals("记着的是分开的两个：不再马上用它", A + " " + A, NetProbe.pick(new NetProbe(A, B), null, t, 6000, 700, 3500).text());
  }

  @Test public void theOneTheGuestCouldNotReachComesLast() {
    assertEquals(B + " " + B, pick(new NetProbe(A, A), A, (h, s) -> true).text());
    assertEquals("别的都不行才用它", A + " " + A, pick(null, A, (h, s) -> h.equals(A)).text());
    assertEquals(B + " " + C, pick(null, A, (h, s) -> h.equals(A) || h.equals(s ? C : B)).text());
    assertEquals(A + " " + A, pick(null, "不认识的", (h, s) -> true).text());
  }

  @Test public void readsWhatTheGuestSays() {
    String l = "12-24 21:13:23.392   892  1100 D NetworkMonitor/100: PROBE_HTTPS https://www.google.cn/generate_204 Probe failed with exception java.net.UnknownHostException: Unable to resolve host";
    assertEquals(B, NetProbe.failed(l));
    assertEquals(B, NetProbe.failed("D/NetworkMonitor/100(  876): PROBE_DNS www.google.cn 8024ms FAIL in type ADDRCONFIG android.net.DnsResolver$DnsException"));
    assertNull(NetProbe.failed("D NetworkMonitor/100: PROBE_DNS connectivitycheck.gstatic.com 20ms OK 198.18.0.17"));
    assertNull(NetProbe.failed("D NetworkMonitor/100: PROBE_HTTPS https://connectivitycheck.gstatic.com/generate_204 time=1187ms ret=204 request={"));
    assertNull(NetProbe.failed(l.replace("www.google.cn", "example.com")));
    assertNull(NetProbe.failed(null));
  }

  @Test public void keepsTheLastOneWhileItWorks() {
    NetProbe last = new NetProbe(C, C);
    assertSame(last, NetProbe.pick(last, null, (h, s) -> h.equals(C) || after(2000), 3000, 50000, 50000));
    assertNull(pick(last, null, (h, s) -> false));
    assertEquals(A + " " + A, pick(last, null, (h, s) -> h.equals(A)).text());
  }

  @Test public void stuckHostsDoNotHoldItUp() {
    long t = System.nanoTime();
    NetProbe p = NetProbe.pick(null, null, (h, s) -> h.equals(C) || after(20_000), 3000, 100, 2500);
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
    assertEquals("安卓 11 以上不变", c, NetProbe.command(new NetProbe(C, D), 30));
    assertTrue(NetProbe.command(new NetProbe(C, null), 29).contains("captive_portal_use_https 0; settings put global captive_portal_use_https 0'"));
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
