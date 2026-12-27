package com.xycs.vmbench;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 把手机当前网络的 DNS 服务器告诉网络程序（libvmnet.so）：它先问手机系统的解析器，不行就直接问这几个（android/net/dns_patch.go）。
 * 顺带看它按不按流量计费，变了告诉 meter（虚拟机里的 Wi-Fi 要跟着标，{@link GuestWifi}）。
 * 每次换网络送一行「dns 地址,地址」到它的标准输入。没有网络送「-」；手机指定了私人 DNS（严格模式）送「private」，不能绕开它用明文查。
 */
final class NetDns {
  private final OutputStream to;
  private final ConnectivityManager cm;
  private ConnectivityManager.NetworkCallback cb;
  private String last;
  /** 写日志；手机的网络变了才写 */
  private final java.util.function.Consumer<String> note;
  private String said;

  private NetDns(ConnectivityManager cm, OutputStream to, java.util.function.Consumer<String> note) {
    this.note = note;
    this.cm = cm;
    this.to = to;
  }

  /** 开始盯着；拿不到网络服务也没关系，网络程序就只问系统解析器。返回的东西在网络程序结束时 stop */
  static NetDns start(Context ctx, Process net, java.util.function.Consumer<String> note, java.util.function.Consumer<Boolean> meter) {
    NetDns d = new NetDns(ctx.getSystemService(ConnectivityManager.class), net.getOutputStream(), note);
    if (d.cm == null) return d;
    try {
      if (Build.VERSION.SDK_INT >= 24) {
        d.cb = new ConnectivityManager.NetworkCallback() {
          @Override
          public void onLinkPropertiesChanged(Network n, LinkProperties p) {
            d.send(line(p));
          }

          @Override
          public void onCapabilitiesChanged(Network n, NetworkCapabilities c) {
            d.say(c);
            meter.accept(metered(c));
          }

          @Override
          public void onLost(Network n) {
            d.send("dns -");
          }
        };
        d.cm.registerDefaultNetworkCallback(d.cb);  // 注册完马上会报一次现在的网络
      } else {
        d.send(line(d.cm.getLinkProperties(d.cm.getActiveNetwork())));
        meter.accept(d.cm.isActiveNetworkMetered());
      }
    } catch (RuntimeException e) {
      d.cb = null;  // 回调太多、系统服务出错：只是少一条路
    }
    return d;
  }

  void stop() {
    ConnectivityManager.NetworkCallback c = cb;
    cb = null;
    if (c == null) return;
    try {
      cm.unregisterNetworkCallback(c);
    } catch (RuntimeException ignored) {
    }
  }

  /** 信号强弱一变也会叫，写出来的不变就不写 */
  private synchronized void say(NetworkCapabilities c) {
    String kind = c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "Wi-Fi" : c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? "移动网络"
        : c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ? "网线" : "别的网络";
    String s = NetSteps.network(kind, c.hasTransport(NetworkCapabilities.TRANSPORT_VPN), c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED));
    if (s.equals(said) || cb == null) return;
    said = s;
    note.accept(s);
  }

  /** 安卓 11 起运营商能说「这会儿不限流量」（5G），那也不算 */
  static boolean metered(NetworkCapabilities p) {
    return !p.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        && !(Build.VERSION.SDK_INT >= 30 && p.hasCapability(NetworkCapabilities.NET_CAPABILITY_TEMPORARILY_NOT_METERED));
  }

  private static String line(LinkProperties p) {
    if (p == null) return "dns -";
    boolean strict = Build.VERSION.SDK_INT >= 28 && p.getPrivateDnsServerName() != null;
    return line(p.getDnsServers(), strict);
  }

  /** 送过去的一行（不带换行）；strict = 手机指定了私人 DNS */
  static String line(List<InetAddress> servers, boolean strict) {
    if (strict) return "dns private";
    StringBuilder b = new StringBuilder("dns ");
    boolean first = true;
    for (InetAddress a : servers) {
      String s = a.getHostAddress();
      if (s == null) continue;
      int zone = s.indexOf('%');  // 本地链路地址带的网卡名字，网络程序查不到编号（安卓 11 起不让 App 查），直接给编号
      if (zone >= 0) s = s.substring(0, zone);
      if (a instanceof Inet6Address && ((Inet6Address) a).getScopeId() != 0) s += "%" + ((Inet6Address) a).getScopeId();
      if (!first) b.append(',');
      b.append(s);
      first = false;
    }
    return b.toString();
  }

  private synchronized void send(String line) {
    if (line.equals(last)) return;
    last = line;
    say(line);
  }

  /** 直接送一行，不管和上次一不一样 */
  synchronized void say(String line) {
    try {
      to.write((line + "\n").getBytes(StandardCharsets.UTF_8));
      to.flush();
    } catch (IOException ignored) {  // 网络程序已经退出
    }
  }
}
