package com.xycs.vmbench.labapp.engine;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 测试用假引擎（EngineFacade 的动态代理）：记录每个被调用的方法名，snap() 返回可替换的快照，其它方法返回类型的零值。
 * 不依赖 A 的真实现，所以 E 的测试在 A 还没写完时也能跑。
 */
final class FakeFacade implements InvocationHandler {
  final List<String> calls = new CopyOnWriteArrayList<String>();
  volatile EngineFacade.Snap snap = EngineFacade.Snap.idle();

  EngineFacade facade() {
    return (EngineFacade) Proxy.newProxyInstance(EngineFacade.class.getClassLoader(), new Class<?>[] {EngineFacade.class}, this);
  }

  @Override
  public Object invoke(Object proxy, Method m, Object[] args) {
    String n = m.getName();
    if ("toString".equals(n)) return "FakeFacade";
    if ("hashCode".equals(n)) return 1;
    if ("equals".equals(n)) return proxy == args[0];
    if ("snap".equals(n)) return snap;
    calls.add(n);
    Class<?> r = m.getReturnType();
    if (r == boolean.class) return Boolean.FALSE;
    if (r == int.class) return Integer.valueOf(0);
    if (r == long.class) return Long.valueOf(0);
    if (r == String.class) return "";
    if (r == List.class) return new ArrayList<Object>();
    if (r == Map.class) return Collections.emptyMap();
    if ("listen".equals(n)) {
      return new AutoCloseable() {
        @Override
        public void close() {}
      };
    }
    return null;
  }
}
