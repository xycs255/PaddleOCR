package com.xycs.vmclip;

import android.os.IBinder;
import java.lang.reflect.InvocationTargetException;

/**
 * 让安卓留着现在这个「没有互联网」的 Wi-Fi，等于用户在弹窗里点了「仍然使用、不再询问」。
 * 不然检测地址连不上时，系统以后不会自动连它（{@code cmd wifi} 里没有做这件事的命令）。
 * 系统自己已经确认能上网的，这一下不起作用。成了打印 keep=ok，不成把原因写到标准错误。
 */
public final class KeepNet {
  private KeepNet() {}

  public static void main(String[] args) {
    int rc = 1;
    try {
      IBinder b = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "connectivity");
      if (b == null) throw new IllegalStateException("没有网络服务");
      Object cm = Class.forName("android.net.IConnectivityManager$Stub").getMethod("asInterface", IBinder.class).invoke(null, b);
      keep(Class.forName("android.net.IConnectivityManager"), cm, Class.forName("android.net.Network"));
      System.out.println("keep=ok");
      rc = 0;
    } catch (Throwable e) {
      Throwable t = e instanceof InvocationTargetException && e.getCause() != null ? e.getCause() : e;
      System.err.println(t.getClass().getSimpleName() + "：" + t.getMessage());
    }
    System.exit(rc);
  }

  /** api 是 IConnectivityManager：setAcceptUnvalidated(网络, 接受, 以后一直) */
  static void keep(Class<?> api, Object cm, Class<?> network) throws ReflectiveOperationException {
    Object net = api.getMethod("getActiveNetwork").invoke(cm);
    if (net == null) throw new IllegalStateException("现在没有默认网络");
    api.getMethod("setAcceptUnvalidated", network, boolean.class, boolean.class).invoke(cm, net, true, true);
  }
}
