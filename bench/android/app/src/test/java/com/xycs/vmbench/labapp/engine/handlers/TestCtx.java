package com.xycs.vmbench.labapp.engine.handlers;

import android.content.Context;
import com.xycs.vmbench.lab.ActionRegistry;
import com.xycs.vmbench.lab.EngineLink;
import com.xycs.vmbench.lab.Params;
import com.xycs.vmbench.labapp.engine.ActionCtx;
import com.xycs.vmbench.labapp.engine.ActionHandler;
import com.xycs.vmbench.labapp.engine.EngineFacade;
import com.xycs.vmbench.labapp.engine.Waits;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 假的调用环境：假时钟、假引擎、可调的闸门；会话结束时按「后登记先执行」跑清理。 */
final class TestCtx implements ActionCtx {
  final World world = new World();
  final FakeEngineFacade fake = new FakeEngineFacade(world);
  final Waits waits = new Waits(world);
  final List<Runnable> cleanups = new ArrayList<Runnable>();
  boolean fg = true, headless = true, text = true, ramp = true, net = true;
  Set<String> tiers = new HashSet<String>(Arrays.asList("T0", "T1", "T2"));
  String cancelWhy;
  long deadline = Long.MAX_VALUE;
  boolean markedStarted;
  /** 到这个虚拟时刻自动取消（0 = 不取消） */
  long cancelAt;

  TestCtx() {
    fake.s.surface = true;
  }

  static final Pattern CODE = Pattern.compile("[a-z0-9_.:-]{1,32}");
  static final Pattern KEY = Pattern.compile("[a-z][a-z0-9_]{0,31}");

  static Params params(String action, Object... kv) {
    Map<String, Object> raw = new LinkedHashMap<String, Object>();
    for (int i = 0; i + 1 < kv.length; i += 2) raw.put((String) kv[i], kv[i + 1]);
    try {
      return Params.validate(ActionRegistry.get(action), raw);
    } catch (Params.Bad e) {
      throw new IllegalStateException(e.detail);
    }
  }

  /** 找到处理器并执行 */
  EngineLink.Result run(String action, Object... kv) throws InterruptedException {
    ActionHandler h = com.xycs.vmbench.labapp.engine.HandlerCatalog.build().get(action);
    if (h == null) throw new IllegalStateException("no handler " + action);
    return h.run(params(action, kv), this);
  }

  void endSession() {
    for (int i = cleanups.size() - 1; i >= 0; i--) cleanups.get(i).run();
    cleanups.clear();
  }

  /** 所有结果都要满足的形状规则 */
  static void assertShape(EngineLink.Result r) {
    org.junit.Assert.assertTrue(r.state, "done".equals(r.state) || "failed".equals(r.state) || "cancelled".equals(r.state));
    org.junit.Assert.assertTrue(r.code, CODE.matcher(r.code).matches());
    org.junit.Assert.assertTrue(r.detail.length() <= 200);
    org.junit.Assert.assertTrue(r.metrics.size() <= 24);
    for (Map.Entry<String, Object> e : r.metrics.entrySet()) {
      org.junit.Assert.assertTrue(e.getKey(), KEY.matcher(e.getKey()).matches());
      Object v = e.getValue();
      org.junit.Assert.assertTrue(e.getKey() + "=" + v, v instanceof Integer || v instanceof Boolean
          || (v instanceof String && ((String) v).length() <= 64 && ((String) v).matches("[\\x20-\\x7e]*")));
    }
    if (r.digestText != null) org.junit.Assert.assertTrue(r.digestText.length() <= 30000);
  }

  @Override
  public Context app() {
    return null;
  }

  @Override
  public EngineFacade engine() {
    return fake;
  }

  @Override
  public boolean cancelled() {
    if (cancelAt != 0 && world.now >= cancelAt && cancelWhy == null) cancelWhy = "user";
    return cancelWhy != null;
  }

  @Override
  public String cancelReason() {
    return cancelWhy;
  }

  @Override
  public long deadlineElapsedMs() {
    return deadline;
  }

  @Override
  public boolean foreground() {
    return fg;
  }

  @Override
  public boolean headlessBootAllowed() {
    return headless;
  }

  @Override
  public boolean textReturnAllowed() {
    return text;
  }

  @Override
  public boolean rampAllowed() {
    return ramp;
  }

  @Override
  public boolean guestNetAllowed() {
    return net;
  }

  @Override
  public Set<String> tiers() {
    return tiers;
  }

  @Override
  public void onSessionEnd(Runnable r) {
    cleanups.add(r);
  }

  @Override
  public void markVmStartedByLab() {
    markedStarted = true;
    fake.calls.add("markVmStartedByLab");
  }

  @Override
  public Waits waits() {
    return waits;
  }
}
