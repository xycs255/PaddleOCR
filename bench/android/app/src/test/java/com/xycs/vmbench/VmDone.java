package com.xycs.vmbench;

import java.lang.reflect.Field;
import org.junit.rules.ExternalResource;

/**
 * 开过假虚拟机的测试都带上：等虚拟机的线程真的结束才收场。engine 说「没在开着」以后，那条线程还要存日志、发「意外停止」的通知，
 * 这时测试收了场，安卓的环境就没了，它一碰就抛异常，整个测试进程跟着退出（退出码 10），后面的测试全都没跑。
 */
public final class VmDone extends ExternalResource {
  @Override protected void after() {
    long end = System.nanoTime() + 20_000_000_000L;
    for (Thread t; (t = alive()) != null; ) {
      if (System.nanoTime() > end) throw new AssertionError("虚拟机的线程没有结束，停在：" + java.util.Arrays.toString(t.getStackTrace()));
      try {
        Field f = VmEngine.class.getDeclaredField("inst");
        f.setAccessible(true);
        VmEngine e = (VmEngine) f.get(null);
        if (e != null && e.running()) e.forceStop();
        t.join(50);
      } catch (ReflectiveOperationException | InterruptedException x) {
        throw new AssertionError(x);
      }
    }
  }

  /** 虚拟机那条线程，收尾做完才没有；没有是 null */
  static Thread alive() {
    for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().equals("vm")) return t;
    return null;
  }
}
