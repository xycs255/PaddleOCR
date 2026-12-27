package com.xycs.vmclip;

import java.util.List;

/** KeepNet.keep 是包里自己用的，从这里调；接口的样子照 IConnectivityManager */
public final class KeepNetProbe {
  public static final class Net {
    @Override public String toString() {
      return "net7";
    }
  }

  public interface Api {
    Net getActiveNetwork();

    void setAcceptUnvalidated(Net n, boolean accept, boolean always);
  }

  public static void run(List<String> got) throws ReflectiveOperationException {
    KeepNet.keep(Api.class, new Api() {
      @Override public Net getActiveNetwork() {
        return new Net();
      }

      @Override public void setAcceptUnvalidated(Net n, boolean accept, boolean always) {
        got.add(n + " " + accept + " " + always);
      }
    }, Net.class);
  }
}
