package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.security.cert.CertificateException;
import java.util.Collections;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocketFactory;
import org.junit.Test;

/** 手机自己上网断在哪一步：真的连本机的假服务器；写的行摘要要认得，摘要里没有网址 */
public class NetStepsTest {
  private static String say(String... lines) {
    NetSteps.Say s = new NetSteps.Say();
    for (String l : lines) s.add(l);
    return String.join("\n", s.lines());
  }

  private static String[] all(String x) {
    String[] r = new String[NetSteps.NAMES.length];
    java.util.Arrays.fill(r, x);
    return r;
  }

  @Test public void oneNameForEachHost() {
    assertEquals(NetProbe.HOSTS.size(), NetSteps.NAMES.length);
  }

  @Test public void theFakeRange() throws Exception {
    for (String a : new String[] {"198.18.0.0", "198.18.0.19", "198.19.255.255"}) assertTrue(a, NetSteps.fake(InetAddress.getByName(a)));
    for (String a : new String[] {"198.17.255.255", "198.20.0.0", "198.51.100.1", "10.18.0.1", "::1", "192.168.1.1"}) assertFalse(a, NetSteps.fake(InetAddress.getByName(a)));
  }

  /** close = 接了就关；不然连一个没人听的口 */
  private static String against(boolean close) throws Exception {
    try (ServerSocket ss = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
      if (!close) return NetSteps.connect("127.0.0.1", 1, (SSLSocketFactory) SSLSocketFactory.getDefault());
      Thread t = new Thread(() -> {
        try {
          ss.accept().close();
        } catch (IOException ignored) {
        }
      });
      t.start();
      return NetSteps.connect("127.0.0.1", ss.getLocalPort(), (SSLSocketFactory) SSLSocketFactory.getDefault());
    }
  }

  @Test public void reallyConnects() throws Exception {
    String s = against(true);
    assertTrue(s, s.matches("查到 \\d+ 连上 \\d+ 加密断开 \\d+"));
    s = against(false);
    assertTrue(s, s.matches("查到 \\d+ 连不上 \\d+"));
    s = NetSteps.connect("no.such.host.invalid", 443, null);
    assertTrue(s, s.matches("查不到 \\d+"));
  }

  @Test public void whyTheHandshakeFailed() {
    assertEquals("断开", NetSteps.why(new SSLHandshakeException("connection closed")));
    assertEquals("断开", NetSteps.why(new IOException("x", new EOFException())));
    assertEquals("没回话", NetSteps.why(new SocketTimeoutException("Read timed out")));
    assertEquals("证书不对", NetSteps.why(new SSLHandshakeException("x").initCause(new CertificateException("y"))));
    assertEquals("没成", NetSteps.why(new SSLHandshakeException("Received fatal alert: handshake_failure")));
  }

  @Test public void slowOnesDoNotHoldItUp() {
    long t = System.nanoTime();
    String[] r = NetSteps.look(h -> {
      if (h.equals(NetProbe.HOSTS.get(1))) try {
        Thread.sleep(20_000);
      } catch (InterruptedException ignored) {
      }
      return "查到 1 连上 2 加密通 3";
    }, 300);
    assertTrue((System.nanoTime() - t) / 1_000_000 < 5000);
    String l = NetSteps.line(r);
    assertTrue(l, l.startsWith("谷歌 查到 1 连上 2 加密通 3；谷歌中国 没等到；小米 "));
    assertTrue(say(NetSteps.PREFIX + l), say(NetSteps.PREFIX + l).contains("这些网站没等到结果：谷歌中国"));
  }

  /** v166 那种情形：代理给假地址，国外通、国内连上就断 */
  @Test public void aProxyThatOnlyDoesHalf() {
    String[] r = all("查到 4 代理假地址 连上 1 加密断开 30");
    r[0] = "查到 5 代理假地址 连上 3 加密通 210";
    r[3] = "查不到 4758";
    r[4] = "查到 5 连不上 4000";
    r[5] = "查到 5 连上 7 加密证书不对 9";
    String line = NetSteps.PREFIX + NetSteps.line(r), t = say(line);
    assertEquals("手机上开着 VPN 或代理，也可能是开在路由器上：查域名得到的是代理用的假地址\n手机自己试了 7 个网站，通的有 谷歌\n"
        + "这些网站连得上，但加密握手被断开：谷歌中国、小米、高通中国\n这些网站的域名手机自己也查不到：欧加\n这些网站连不上：华为\n"
        + "这些网站给的证书不对（要先登录的网络、会拆开加密的代理都会这样）：vivo\n"
        + "是不是它造成的：把手机和路由器上的 VPN、代理都关掉，再开一次虚拟机，对着看就知道", t);
    assertTrue(t.length() < NetSteps.MAX);
    for (String h : NetProbe.HOSTS) assertFalse(line + t, (line + t).contains(h));
    assertFalse("不能被当成出错的行", VmEngine.ERR_LINE.matcher(line).find() || LogDigest.crashLevel(line) > 0);
    assertTrue(say(line, NetSteps.network("Wi-Fi", true, true)).startsWith("手机上开着 VPN 或代理，虚拟机上网也经过它（查到的是代理用的假地址）\n"));
  }

  @Test public void nothingWrong() {
    assertEquals("", say());
    assertEquals("", say(NetSteps.network("Wi-Fi", false, true)));
    assertEquals("手机上开着 VPN 或代理，虚拟机上网也经过它", say(NetSteps.network("Wi-Fi", false, true), NetSteps.network("Wi-Fi", true, true)));
    String ok = NetSteps.PREFIX + NetSteps.line(all("查到 4 连上 1 加密通 30"));
    assertEquals("手机自己试了 7 个网站，都连得上", say(ok));
    String bad = NetSteps.PREFIX + NetSteps.line(all("查到 4 连上 1 加密断开 30"));
    assertTrue(say(bad), say(bad).contains("一个都不通\n") && say(bad).endsWith("没看出手机上开着 VPN 或代理；开在路由器上的话，这里不一定看得出来"));
    say(bad.substring(0, bad.length() / 2));  // 断在半行：不出错
  }

  @Test public void inTheDigest() {
    String[] r = all("查到 4 代理假地址 连上 1 加密断开 30");
    String d = LogDigest.digest(java.util.Arrays.asList(NetSteps.network("Wi-Fi", false, true), NetSteps.PREFIX + NetSteps.line(r), "[    1.0] x"), null, VmEngine.ERR_LINE, 0, Collections.emptyList(), 0);
    assertTrue(d, d.contains("==手机的网络==\n手机上开着 VPN 或代理"));
    assertTrue(d, d.contains("加密握手被断开：谷歌、谷歌中国"));
  }

  @Test public void theDiagnosisDoesNotPrintTheWholeLog() {
    String own = VmEngine.netDiagnoseCommand(false), rom = VmEngine.netDiagnoseCommand(true);
    assertTrue(own, own.contains("; logcat -d -e \"PROBE|isCaptivePortal\" | grep -F NetworkMonitor/ | cut -c1-200 | tail -6; echo ==网络诊断结束=="));
    assertTrue(rom, rom.contains("cat /mnt/vendor/vmlog/romlog/boot.txt.1 /mnt/vendor/vmlog/romlog/boot.txt 2>/dev/null | grep -F NetworkMonitor/ | grep -E \"PROBE|isCaptivePortal\"; else logcat -d -e "));
    assertFalse((own + rom).contains("logcat -d |"));
  }

  /** 真的在 sh 里跑：正在收时只看收着的那份，停了以后才问 logcat */
  @Test public void theDiagnosisReadsTheKeptLog() throws Exception {
    java.io.File b = java.nio.file.Files.createTempDirectory("netdiag").toFile();
    try {
      // 中间那回：那份刚写满换过，要的几行在上一份里
      for (int stop : new int[] {0, 2, 1}) {
        put(b, stop == 2 ? "boot.txt.1" : "boot.txt", "12-27 12:53:12.1 1 2 D NetworkMonitor/100: PROBE_DNS kept\n12-27 1 D Other: PROBE no\n");
        if (stop == 2) put(b, "boot.txt", "12-27 1 D Other: PROBE no\n");
        if (stop == 1) put(b, "stop", "");
        put(b, "logcat", "#!/bin/sh\n[ \"$*\" = '-d -e PROBE|isCaptivePortal' ] || exit 9\necho 'D NetworkMonitor/100: PROBE_DNS live'\n");
        for (String x : new String[] {"ip", "dumpsys"}) put(b, x, "#!/bin/sh\n");
        for (String x : new String[] {"logcat", "ip", "dumpsys"}) assertTrue(new java.io.File(b, x).setExecutable(true));
        put(b, "go", VmEngine.netDiagnoseCommand(true).replace("/mnt/vendor/vmlog/romlog/", b + "/") + "\n");
        String sh = GuestKit.TOOLS != null ? GuestKit.TOOLS + "/sh" : "sh";
        ProcessBuilder p = new ProcessBuilder(sh, b + "/go").redirectErrorStream(true);
        p.environment().put("PATH", b + ":" + (GuestKit.TOOLS != null ? GuestKit.TOOLS + ":" : "") + System.getenv("PATH"));
        Process r = p.start();
        String out = new String(r.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertEquals("==网络诊断==\n" + (stop != 1 ? "12-27 12:53:12.1 1 2 D NetworkMonitor/100: PROBE_DNS kept" : "D NetworkMonitor/100: PROBE_DNS live") + "\n==网络诊断结束==\n", out);
      }
    } finally {
      VmStore.deleteTree(b);
    }
  }

  private static void put(java.io.File d, String n, String s) throws IOException {
    java.nio.file.Files.write(new java.io.File(d, n).toPath(), s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }
}
