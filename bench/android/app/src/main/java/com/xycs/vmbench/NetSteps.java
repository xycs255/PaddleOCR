package com.xycs.vmbench;

import java.io.EOFException;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.cert.CertificateException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * 手机自己上网断在哪一步：对 {@link NetProbe#HOSTS} 各试一次查域名、连 443、加密握手，记一行，诊断摘要里用大白话说。
 * 只为了写日志：挑哪个地址还是 {@link NetProbe} 的事。日志和摘要里都不写网址、地址，只写是谁家的。
 */
final class NetSteps {
  /** 日志里两种行的开头；{@link #line}、{@link #network} 写，{@link Say} 认，一起改 */
  static final String PREFIX = "网络：手机逐步试（毫秒）：", PHONE = "网络：手机现在用 ";
  /** 和 {@link NetProbe#HOSTS} 一一对应 */
  static final String[] NAMES = {"谷歌", "谷歌中国", "小米", "欧加", "华为", "vivo", "高通中国"};
  static final int MAX = 700;
  private static final int TIMEOUT_MS = 4000;

  interface Dialer {
    /** 试一个，返回它那一段（不带名字）。在后台线程里调 */
    String go(String host);
  }

  private NetSteps() {}

  /** 一起试，最多等 waitMs；没答完的写「没等到」 */
  static String[] look(Dialer d, long waitMs) {
    int n = NAMES.length;
    String[] r = new String[n];
    int[] left = {n};
    for (int i = 0; i < n; i++) {
      final int k = i;
      Thread t = new Thread(() -> {
        String s = d.go(NetProbe.HOSTS.get(k));
        synchronized (r) {
          r[k] = s;
          left[0]--;
          r.notifyAll();
        }
      }, "net-steps");
      t.setDaemon(true);
      t.start();
    }
    long end = System.nanoTime() + waitMs * 1_000_000;
    synchronized (r) {
      try {
        for (long ms; left[0] > 0 && (ms = (end - System.nanoTime()) / 1_000_000) > 0; ) r.wait(ms);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return r.clone();
    }
  }

  /** 「谷歌 查到 4 代理假地址 连上 1 加密断开 30；小米 查不到 4758；……」 */
  static String line(String[] steps) {
    StringBuilder b = new StringBuilder();
    for (int i = 0; i < steps.length; i++) b.append(i == 0 ? "" : "；").append(NAMES[i]).append(' ').append(steps[i] == null ? "没等到" : steps[i]);
    return b.toString();
  }

  /** 真的去连。不走 App 的 HTTP 客户端：那个分不出断在哪一步 */
  static String connect(String host) {
    return connect(host, 443, (SSLSocketFactory) SSLSocketFactory.getDefault());
  }

  static String connect(String host, int port, SSLSocketFactory tls) {
    long t = System.nanoTime();
    InetAddress to = null;
    boolean fake = false;
    try {
      for (InetAddress a : InetAddress.getAllByName(host)) {
        fake |= fake(a);
        if (to == null || a instanceof Inet4Address && !(to instanceof Inet4Address)) to = a;
      }
    } catch (IOException | RuntimeException e) {
      return "查不到 " + ms(t);
    }
    String s = "查到 " + ms(t) + (fake ? " 代理假地址" : "");
    t = System.nanoTime();
    try (Socket c = new Socket()) {
      try {
        c.connect(new InetSocketAddress(to, port), TIMEOUT_MS);
      } catch (IOException | RuntimeException e) {
        return s + " 连不上 " + ms(t);
      }
      s += " 连上 " + ms(t);
      t = System.nanoTime();
      try {
        c.setSoTimeout(TIMEOUT_MS);
        SSLSocket x = (SSLSocket) tls.createSocket(c, host, port, true);
        x.startHandshake();
        return s + " 加密通 " + ms(t);
      } catch (IOException | RuntimeException e) {
        return s + " 加密" + why(e) + " " + ms(t);
      }
    } catch (IOException e) {  // 关的时候出错：结果已经有了
      return s;
    }
  }

  private static long ms(long since) {
    return (System.nanoTime() - since) / 1_000_000;
  }

  /** 握手为什么没成 */
  static String why(Throwable e) {
    boolean cut = false;
    int n = 0;
    for (Throwable x = e; x != null && n++ < 10; x = x.getCause()) {
      if (x instanceof CertificateException) return "证书不对";
      if (x instanceof SocketTimeoutException) return "没回话";
      String m = x.getMessage() == null ? "" : x.getMessage().toLowerCase(java.util.Locale.ROOT);
      cut |= x instanceof EOFException || m.contains("closed") || m.contains("reset") || m.contains("terminated") || m.contains("broken pipe");
    }
    return cut ? "断开" : "没成";
  }

  /** 198.18.0.0/15：留给测试用的地址，网上没有；代理软件拿来当假地址，查域名时先给一个，连的时候再换成真的 */
  static boolean fake(InetAddress a) {
    byte[] b = a.getAddress();
    return b.length == 4 && (b[0] & 0xff) == 198 && (b[1] & 0xfe) == 18;
  }

  /** 手机现在的网络，变了才写一行。kind：Wi-Fi、移动…… */
  static String network(String kind, boolean vpn, boolean valid) {
    return PHONE + kind + "，经过 VPN：" + (vpn ? "是" : "否") + "，手机确认能上网：" + (valid ? "是" : "否");
  }

  /** 诊断摘要的「手机的网络」：认上面两种行，都只看最后一次 */
  static final class Say {
    private static final Pattern STEP = Pattern.compile("(\\S+) (?:(没等到)|(查不到) \\d+|查到 \\d+( 代理假地址)?(?: (连不上) \\d+| 连上 \\d+(?: 加密(通|断开|没回话|证书不对|没成) \\d+)?))");
    private String steps, phone;

    void add(String s) {
      if (s.startsWith(PREFIX)) steps = s.substring(PREFIX.length());
      else if (s.startsWith(PHONE)) phone = s.substring(PHONE.length());
    }

    List<String> lines() {
      List<String> l = new ArrayList<>(), ok = new ArrayList<>(), cut = new ArrayList<>(), dns = new ArrayList<>(), tcp = new ArrayList<>(), cert = new ArrayList<>(), slow = new ArrayList<>();
      boolean vpn = phone != null && phone.contains("经过 VPN：是"), fake = false;
      int n = 0;
      for (String s : steps == null ? new String[0] : steps.split("；")) {
        Matcher m = STEP.matcher(s.trim());
        if (!m.matches()) continue;  // 日志断在半行
        n++;
        fake |= m.group(4) != null;
        String tls = m.group(6);
        (m.group(3) != null ? dns : m.group(5) != null ? tcp : tls == null || tls.equals("没回话") || tls.equals("没成") ? slow : tls.equals("通") ? ok : tls.equals("断开") ? cut : cert).add(m.group(1));
      }
      if (vpn) l.add("手机上开着 VPN 或代理，虚拟机上网也经过它" + (fake ? "（查到的是代理用的假地址）" : ""));
      else if (fake) l.add("手机上开着 VPN 或代理，也可能是开在路由器上：查域名得到的是代理用的假地址");
      if (n == 0) return l;
      if (ok.size() == n) l.add("手机自己试了 " + n + " 个网站，都连得上");
      else {
        l.add("手机自己试了 " + n + " 个网站，" + (ok.isEmpty() ? "一个都不通" : "通的有 " + String.join("、", ok)));
        if (!cut.isEmpty()) l.add("这些网站连得上，但加密握手被断开：" + String.join("、", cut));
        if (!dns.isEmpty()) l.add("这些网站的域名手机自己也查不到：" + String.join("、", dns));
        if (!tcp.isEmpty()) l.add("这些网站连不上：" + String.join("、", tcp));
        if (!cert.isEmpty()) l.add("这些网站给的证书不对（要先登录的网络、会拆开加密的代理都会这样）：" + String.join("、", cert));
        if (!slow.isEmpty()) l.add("这些网站没等到结果：" + String.join("、", slow));
        l.add(vpn || fake ? "是不是它造成的：把手机和路由器上的 VPN、代理都关掉，再开一次虚拟机，对着看就知道"
            : "没看出手机上开着 VPN 或代理；开在路由器上的话，这里不一定看得出来");
      }
      return l;
    }
  }
}
