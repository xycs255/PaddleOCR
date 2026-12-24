package com.xycs.vmbench;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 给虚拟机挑联网检测的地址。安卓默认连 www.google.com，国内不通，网络会被标成「没有互联网」；换成固定的两个谷歌中国域名也不行，
 * 有的网络照样解析不了（v131 主力机）。所以每次开机由手机挨个试，挑真的答 204 的，写进虚拟机的设置；一键自检也先连它。
 * HTTP 和 HTTPS 分开挑：安卓要 HTTPS 那个答 204 才算网络正常，只有 HTTP 通的算「部分连接」；所以 HTTPS 一个都不通时，
 * 告诉虚拟机只看 HTTP。
 *
 * HTTPS 尽量和 HTTP 用同一个主机，宁可多等一会儿：主力机上 www.google.cn 答得比排第一的快，手机上能通，虚拟机里却一直
 * 解析不了，网络就停在「部分连接」（2026-12-24，v135、v136）。虚拟机里没连成的那个（{@link #failed}）下次排到最后。
 *
 * 虚拟机只在网络连上时（主力机上开机约 23 秒）读一次这些地址，之后再写要到下次连上才有用：挑的时候不能等慢的。
 */
final class NetProbe {
  /** 手机厂商和谷歌自己做联网检测用的主机，路径都是 /generate_204；排前面的优先 */
  static final List<String> HOSTS = Collections.unmodifiableList(Arrays.asList(
      "connectivitycheck.gstatic.com", "www.google.cn", "connect.rom.miui.com", "conn1.coloros.com",
      "connectivitycheck.platform.hicloud.com", "wifi.vivo.com.cn", "www.qualcomm.cn"));
  private static final int TIMEOUT_MS = 5000;
  private static final int CHECK_HOSTS = 4;

  interface Try {
    /** 连一次，答的是 204 才返回 true。在后台线程里调 */
    boolean ok(String host, boolean https);
  }

  final String http;
  /** null = 没有一个 HTTPS 通的 */
  final String https;

  NetProbe(String http, String https) {
    this.http = http;
    this.https = https;
  }

  /** 存着下次开机用 */
  String text() {
    return http + " " + (https == null ? "-" : https);
  }

  /** 不认识的（旧版本存的、改坏了的）返回 null */
  static NetProbe parse(String s) {
    String[] p = s == null ? new String[0] : s.split(" ");
    if (p.length != 2 || !HOSTS.contains(p[0]) || !p[1].equals("-") && !HOSTS.contains(p[1])) return null;
    return new NetProbe(p[0], p[1].equals("-") ? null : p[1]);
  }

  /**
   * 所有主机的 HTTP 和 HTTPS 一起试。上次挑中的是同一个主机、两样都通就马上用它；不然有一个主机两样都通以后再等 graceMs，用排在最前的。
   * 两样只在不同的主机上通：等满 pairMs 还没有成对的才分开用。最多等 waitMs，到时候有什么用什么。
   * bad = 上次虚拟机里没连成的主机（可以是 null），别的都不行才用它。一个都不通（手机没网）返回 null
   */
  static NetProbe pick(NetProbe last, String bad, Try t, long waitMs, long graceMs, long pairMs) {
    int n = HOSTS.size();
    boolean[] ok = new boolean[2 * n];
    int[] left = {2 * n};
    for (int i = 0; i < 2 * n; i++) {
      final int k = i;
      Thread th = new Thread(() -> {
        boolean r = t.ok(HOSTS.get(k % n), k >= n);
        synchronized (ok) {
          ok[k] = r;
          left[0]--;
          ok.notifyAll();
        }
      }, "net-probe");
      th.setDaemon(true);
      th.start();
    }
    int b = HOSTS.indexOf(bad), l = last == null || !last.http.equals(last.https) || last.http.equals(bad) ? -1 : HOSTS.indexOf(last.http);
    long end = System.nanoTime() + waitMs * 1_000_000;
    boolean both = false, paired = false;
    synchronized (ok) {
      while (true) {
        if (l >= 0 && ok[l] && ok[n + l]) return last;
        int pair = -1;
        for (int i = 0; i < n && pair < 0; i++) if (i != b && ok[i] && ok[n + i]) pair = i;
        int http = pair >= 0 ? pair : first(ok, 0, n, b), https = pair >= 0 ? pair : first(ok, n, n, b);
        long now = System.nanoTime();
        if (!both && http >= 0 && https >= 0) {
          both = true;
          end = Math.min(end, now + pairMs * 1_000_000);
        }
        if (!paired && pair >= 0) {
          paired = true;
          end = Math.min(end, now + graceMs * 1_000_000);
        }
        if (left[0] == 0 || now >= end) {
          if (http < 0 && https < 0) return null;
          return new NetProbe(HOSTS.get(http >= 0 ? http : https), https >= 0 ? HOSTS.get(https) : null);
        }
        try {
          ok.wait(Math.max(1, (end - now) / 1_000_000));
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return null;
        }
      }
    }
  }

  /** 最前面一个通的，bad 排最后 */
  private static int first(boolean[] ok, int from, int n, int bad) {
    for (int i = 0; i < n; i++) if (i != bad && ok[from + i]) return i;
    return bad >= 0 && ok[from + bad] ? bad : -1;
  }

  private static final Pattern FAILED = Pattern.compile("(?:PROBE_DNS (\\S+) \\d+ms FAIL\\b|https://([^/\\s]+)/generate_204 Probe failed\\b)");

  /** 虚拟机的 NetworkMonitor 说没连成的主机；不是这种行、不是列表里的返回 null */
  static String failed(String line) {
    if (line == null || !line.contains("PROBE_DNS ") && !line.contains(" Probe failed")) return null;
    Matcher m = FAILED.matcher(line);
    if (!m.find()) return null;
    String h = m.group(1) != null ? m.group(1) : m.group(2);
    return HOSTS.contains(h) ? h : null;
  }

  /** 自检要连的主机：挑中的在最前 */
  static List<String> checkHosts(NetProbe p) {
    Set<String> s = new LinkedHashSet<>();
    if (p != null) s.add(p.http);
    s.addAll(HOSTS);
    return new ArrayList<>(s).subList(0, CHECK_HOSTS);
  }

  /**
   * 写进虚拟机设置的控制台命令；p = null 时用列表里的第一个。写进去的下次开机还在。
   * 后台任务碰终端会被 SIGTTOU 停住，所以用 setsid 放进新会话。
   */
  static String command(NetProbe p) {
    return command(p, 0);
  }

  /** api：安卓的 API 级别，0 = 新的。安卓 10 的「用不用 HTTPS」还在普通设置里，不看 device_config */
  static String command(NetProbe p, int api) {
    String http = p != null ? p.http : HOSTS.get(0), https = p != null && p.https != null ? p.https : http;
    String set = "settings put global captive_portal_";
    return "setsid sh -c 'until " + set + "http_url http://" + http + "/generate_204; do sleep 1; done; "
        + set + "https_url https://" + https + "/generate_204; "
        + set + "fallback_url http://" + http + "/generate_204; "
        + set + "other_fallback_urls http://" + http + "/generate_204; "
        + "device_config put connectivity captive_portal_use_https " + (p != null && p.https == null ? 0 : 1)
        + (api == 29 ? "; " + set + "use_https " + (p != null && p.https == null ? 0 : 1) : "") + "' </dev/null >/dev/null 2>&1 &";
  }

  static boolean connect(String host, boolean https) {
    try {
      return https ? secure(host) : plain(host, 80);
    } catch (IOException | RuntimeException e) {
      return false;
    }
  }

  /** 不用 HttpURLConnection：App 的网络配置不许明文 */
  static boolean plain(String host, int port) throws IOException {
    try (Socket s = new Socket()) {
      s.connect(new InetSocketAddress(host, port), TIMEOUT_MS);
      s.setSoTimeout(TIMEOUT_MS);
      s.getOutputStream().write(("GET /generate_204 HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
      InputStream in = s.getInputStream();
      StringBuilder b = new StringBuilder();
      for (int c; b.length() < 64 && (c = in.read()) >= 0 && c != '\n';) b.append((char) c);
      return b.toString().matches("HTTP/1\\.[01] 204\\b.*\\s*");
    }
  }

  private static boolean secure(String host) throws IOException {
    HttpURLConnection c = (HttpURLConnection) new URL("https://" + host + "/generate_204").openConnection();
    try {
      c.setConnectTimeout(TIMEOUT_MS);
      c.setReadTimeout(TIMEOUT_MS);
      c.setInstanceFollowRedirects(false);
      c.setUseCaches(false);
      return c.getResponseCode() == 204;
    } finally {
      c.disconnect();
    }
  }
}
