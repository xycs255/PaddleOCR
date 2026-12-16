package com.xycs.vmbench.labapp.engine;

import com.xycs.vmbench.labapp.engine.handlers.HeavyHandlers;
import com.xycs.vmbench.labapp.engine.handlers.ReadHandlers;
import com.xycs.vmbench.labapp.engine.handlers.RunHandlers;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 动作名 -> 主进程里的处理器。覆盖白名单里所有「不在 :lab 里就地处理」的动作，每个恰好一个处理器；
 * 重名直接抛（开发期就会发现）。LabBridgeTest 断言它和 ActionRegistry 去掉 PROC_LOCAL 之后的集合完全相等。
 */
public final class HandlerCatalog {
  private HandlerCatalog() {}

  public static Map<String, ActionHandler> build() {
    Map<String, ActionHandler> m = new LinkedHashMap<String, ActionHandler>();
    add(m, ReadHandlers.all());
    add(m, RunHandlers.all());
    add(m, HeavyHandlers.all());
    return Collections.unmodifiableMap(m);
  }

  private static void add(Map<String, ActionHandler> into, Map<String, ActionHandler> from) {
    for (Map.Entry<String, ActionHandler> e : from.entrySet()) {
      if (into.put(e.getKey(), e.getValue()) != null) throw new IllegalStateException("dup_handler:" + e.getKey());
    }
  }
}
