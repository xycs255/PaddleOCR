package com.xycs.vmbench;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;

/**
 * 下一个大文件：断点续传、认出登录页和错的文件、随时能停。官方镜像（{@link AndroidImage}）和 GSI（{@link GsiDownloads}）共用。
 * 一次 {@link #fetch} 只连一次；断了要不要再来由 {@link DownloadRetry} 管：网络上的错抛 NetError（重试），服务器明确拒绝、
 * 内容不对的抛别的（重试没用）。
 */
final class Downloader {
  /** 一次下载连接 */
  interface Conn {
    int code() throws IOException;

    /** 这次会收到多少字节；不知道是 -1 */
    long length();

    /** Content-Type；不知道是 null */
    default String type() {
      return null;
    }

    InputStream in() throws IOException;

    void close();
  }

  interface Net {
    /** 从第 from 个字节开始下（0 = 从头） */
    Conn open(long from) throws IOException;
  }

  interface Progress {
    void step(String what, long done, long total) throws IOException;
  }

  interface Stop {
    boolean now();
  }

  private static final int MAX_HOPS = 5;

  private final Stop stop;
  private volatile Conn conn;

  Downloader(Stop stop) {
    this.stop = stop;
  }

  /** 网络卡住时读会一直等到超时，所以停的时候把连接也断掉（断开可能要收发数据，不能在界面线程做） */
  void disconnect() {
    Conn c = conn;
    if (c != null) new Thread(c::close, "download-stop").start();
  }

  void checkStop() throws IOException {
    if (stop.now()) throw new DownloadRetry.Stopped();
  }

  /** 把 to 接着下到正好 size 字节。已经够了就直接返回；比 size 还大的是坏的，从头来 */
  void fetch(File to, long size, Net net, Progress pr) throws IOException {
    checkStop();
    long have = to.length();
    if (have == size) return;
    if (have > size) {
      to.delete();
      have = 0;
    }
    Conn c = null;
    try {
      InputStream in;
      boolean append;
      try {
        c = net.open(have);
        conn = c;
        int code = c.code();
        if (code == 408 || code == 429 || code >= 500) throw new DownloadRetry.NetError("下载服务器现在忙（HTTP " + code + "）", null);
        if (code != 200 && code != 206) throw new Refused("下载服务器不给这个文件（HTTP " + code + "）");
        append = code == 206;
        // 公共 Wi-Fi 的登录页也是 200：长度对不上、或者来的是网页，就别把已经下好的部分冲掉
        long len = c.length();
        String type = c.type();
        if (len >= 0 && len != (append ? size - have : size) || type != null && type.toLowerCase(Locale.ROOT).startsWith("text/html"))
          throw new Refused("网络返回的不是系统镜像，公共 Wi-Fi 可能要先登录");
        in = new BufferedInputStream(c.in(), 1 << 16);
      } catch (Refused | DownloadRetry.NetError e) {
        throw e;
      } catch (IOException e) {
        throw netError(e);
      }
      if (!append) have = 0;
      pr.step("下载", have, size);
      try (FileOutputStream out = new FileOutputStream(to, append)) {
        byte[] buf = new byte[1 << 16];
        long last = have;
        while (true) {
          int n;
          try {
            n = in.read(buf);
          } catch (IOException e) {
            throw netError(e);
          }
          if (n <= 0) break;
          checkStop();
          if (n > size - have) throw new Refused("下载服务器给的文件比该有的大，不是要的那个");
          out.write(buf, 0, n);  // 这里出错是手机空间的事，不重试
          have += n;
          if (have - last > (1 << 20)) {
            pr.step("下载", have, size);
            last = have;
          }
        }
      }
    } finally {
      conn = null;
      if (c != null) c.close();
    }
    if (have < size) throw new DownloadRetry.NetError("网络断了", null);
    pr.step("下载", have, size);
  }

  /** 整个文件的摘要（小写十六进制） */
  String digest(File f, String algo, long total, Progress pr) throws Exception {
    MessageDigest md = MessageDigest.getInstance(algo);
    try (InputStream in = new FileInputStream(f)) {
      byte[] buf = new byte[1 << 20];
      int n;
      long done = 0, last = 0;
      while ((n = in.read(buf)) > 0) {
        checkStop();
        md.update(buf, 0, n);
        done += n;
        if (done - last > (32 << 20)) {
          pr.step("校验", done, total);
          last = done;
        }
      }
    }
    StringBuilder sb = new StringBuilder();
    for (byte b : md.digest()) sb.append(String.format(Locale.ROOT, "%02x", b));
    return sb.toString();
  }

  /** 服务器明确拒绝：重试没用 */
  static final class Refused extends IOException {
    Refused(String m) {
      super(m);
    }
  }

  private IOException netError(IOException e) {
    return stop.now() ? new DownloadRetry.Stopped() : new DownloadRetry.NetError("网络断了（" + e.getMessage() + "）", e);
  }

  // ---- 真的连网 ----

  private static HttpURLConnection connect(URL u, long from) throws IOException {
    HttpURLConnection c = (HttpURLConnection) u.openConnection();
    c.setConnectTimeout(20000);
    c.setReadTimeout(60000);
    if (from > 0) c.setRequestProperty("Range", "bytes=" + from + "-");
    return c;
  }

  /** 固定地址，跳转交给系统 */
  static Conn http(String url, long from) throws IOException {
    return new Http(connect(new URL(url), from), null, from);
  }

  /**
   * 自己跟跳转：每一步都得是 https，主机得是原来那个或者 hosts 里列的（「*.x.net」= x.net 下面的任何一个）。
   * GitHub、SourceForge 跳过去的地址带签名、一阵子就过期，所以每次（续传也是）都从 url 重新走一遍。
   */
  static Conn https(String url, List<String> hosts, long from) throws IOException {
    return https(new URL(url), hosts, from);
  }

  static Conn https(URL u, List<String> hosts, long from) throws IOException {
    if (!u.getProtocol().equals("https")) throw new Refused("下载地址不是 https，不下");
    return new Http(connect(u, from), new Allowed(u.getHost(), hosts), from);
  }

  static final class Allowed {
    private final String first;
    private final List<String> hosts;

    Allowed(String first, List<String> hosts) {
      this.first = first;
      this.hosts = hosts;
    }

    boolean ok(String host) {
      String h = host.toLowerCase(Locale.ROOT);
      if (h.equals(first)) return true;
      for (String p : hosts) if (p.startsWith("*.") ? h.endsWith(p.substring(1)) && h.length() > p.length() - 1 : h.equals(p)) return true;
      return false;
    }

    /** 跳到 to（Location 头，可以是相对地址）；不许去的抛 {@link Refused} */
    URL next(URL from, String to) throws IOException {
      if (to == null || to.isEmpty()) throw new Refused("下载服务器让转到别处，但没说去哪");
      URL u;
      try {
        u = new URL(from, to);
      } catch (java.net.MalformedURLException e) {
        throw new Refused("下载服务器让转到一个看不懂的地址");
      }
      if (!u.getProtocol().equals("https") || u.getPort() != -1 && u.getPort() != 443 || u.getUserInfo() != null || !ok(u.getHost()))
        throw new Refused("下载被转到了别的网站（" + u.getHost() + "），没有跟过去；公共 Wi-Fi 可能要先登录");
      return u;
    }
  }

  private static final class Http implements Conn {
    /** null = 系统自己跟跳转 */
    private final Allowed allowed;
    private final long from;
    private volatile HttpURLConnection c;
    private volatile boolean closed;

    Http(HttpURLConnection c, Allowed allowed, long from) {
      this.c = c;
      this.allowed = allowed;
      this.from = from;
      if (allowed != null) c.setInstanceFollowRedirects(false);
    }

    @Override
    public int code() throws IOException {
      for (int hop = 0; ; hop++) {
        int code = c.getResponseCode();
        if (allowed == null || code != 301 && code != 302 && code != 303 && code != 307 && code != 308) return code;
        if (hop >= MAX_HOPS) throw new Refused("下载地址转来转去，没有个头");
        URL u = allowed.next(c.getURL(), c.getHeaderField("Location"));
        c.disconnect();
        HttpURLConnection n = connect(u, from);
        n.setInstanceFollowRedirects(false);
        c = n;
        if (closed) {  // 换连接的时候正好点了停：上面断掉的是旧的
          n.disconnect();
          throw new IOException("closed");
        }
      }
    }

    @Override
    public long length() {
      try {
        return Long.parseLong(c.getHeaderField("Content-Length"));  // getContentLengthLong 是 API 24
      } catch (RuntimeException e) {
        return -1;
      }
    }

    @Override
    public String type() {
      return c.getContentType();
    }

    @Override
    public InputStream in() throws IOException {
      return c.getInputStream();
    }

    @Override
    public void close() {
      closed = true;
      c.disconnect();
    }
  }
}
