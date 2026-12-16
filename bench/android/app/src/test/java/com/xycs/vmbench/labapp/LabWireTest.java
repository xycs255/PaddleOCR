package com.xycs.vmbench.labapp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.os.Bundle;
import com.xycs.vmbench.lab.ActionRegistry;
import com.xycs.vmbench.lab.ActionSpec;
import com.xycs.vmbench.lab.EngineLink;
import com.xycs.vmbench.lab.Params;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** LabWire：每种消息往返；非法输入一律 ProtocolException 且异常信息不含参数原文；随机 Bundle fuzz 不抛别的异常。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {35})
public class LabWireTest {
  static final String CANARY = "CANARY-7c21-not-a-secret";

  private static EngineLink.Request req(String action, Object... kv) throws Exception {
    ActionSpec spec = ActionRegistry.get(action);
    Map<String, Object> raw = new LinkedHashMap<String, Object>();
    for (int i = 0; i + 1 < kv.length; i += 2) raw.put((String) kv[i], kv[i + 1]);
    return new EngineLink.Request("20261215T031500Z-0000a1", spec, Params.validate(spec, raw));
  }

  @Test
  public void helloRoundTrip() throws Exception {
    LabWire.Hello h = new LabWire.Hello();
    h.session = "s-0a0b0c";
    h.tiers = new HashSet<String>(Arrays.asList("T0", "T1", "T2"));
    h.headless = true;
    h.textReturn = true;
    h.ramp = true;
    h.guestNet = true;
    LabWire.Hello g = LabWire.hello(LabWire.hello(h));
    assertEquals("s-0a0b0c", g.session);
    assertEquals(h.tiers, g.tiers);
    assertTrue(g.headless && g.textReturn && g.ramp && g.guestNet);
    // T0 总是在
    h.tiers = Collections.singleton("T1");
    assertTrue(LabWire.hello(LabWire.hello(h)).tiers.contains("T0"));
  }

  @Test
  public void helloRejectsBadFields() {
    LabWire.Hello h = new LabWire.Hello();
    h.session = "s-0a0b0c";
    h.tiers = Collections.singleton("T0");
    Bundle b = LabWire.hello(h);
    b.putInt(LabProtocol.K_PROTO, 99);
    expectBad(b, "hello");
    b = LabWire.hello(h);
    b.putString(LabProtocol.K_SESSION, "s-" + CANARY);
    expectBad(b, "hello");
    b = LabWire.hello(h);
    b.putStringArray(LabProtocol.K_TIERS, new String[] {"T9"});
    expectBad(b, "hello");
    b = LabWire.hello(h);
    b.remove(LabProtocol.K_TIERS);
    expectBad(b, "hello");
    expectBad(null, "hello");
  }

  private static void expectBad(Bundle b, String kind) {
    try {
      if (kind.equals("hello")) LabWire.hello(b);
      else if (kind.equals("call")) LabWire.call(b);
      else LabWire.result(b);
      fail("应该抛 ProtocolException");
    } catch (LabWire.ProtocolException e) {
      assertFalse("异常信息不含原文", String.valueOf(e.getMessage()).contains(CANARY));
    }
  }

  @Test
  public void callRoundTripKeepsTypes() throws Exception {
    EngineLink.Request r = req("vm.boot", "vm", "first", "mode", "fast", "cohostTest", Boolean.TRUE, "waitSec", Integer.valueOf(120), "digest", Boolean.TRUE);
    LabWire.Call c = LabWire.call(LabWire.call(r));
    assertEquals(r.id, c.id);
    assertEquals("vm.boot", c.spec.name);
    assertEquals("fast", c.params.getStr("mode"));
    assertTrue(c.params.getBool("cohostTest"));
    assertEquals(120, c.params.getInt("waitSec"));
    assertEquals(r.params.asMap(), c.params.asMap());
  }

  @Test
  public void callIsRevalidatedOnTheMainProcessSide() throws Exception {
    Bundle good = LabWire.call(req("log.tail", "source", "errors", "lines", Integer.valueOf(50)));
    // 未知动作
    Bundle b = new Bundle(good);
    b.putString(LabProtocol.K_ACTION, "shell.run");
    expectBad(b, "call");
    // :lab 本地动作永远不该到主进程
    b = new Bundle(good);
    b.putString(LabProtocol.K_ACTION, "root.virt");
    expectBad(b, "call");
    // 参数越界（lines 最大 400）
    b = new Bundle(good);
    b.putStringArray(LabProtocol.K_PVALS, new String[] {"errors", "9999"});
    expectBad(b, "call");
    // 类型码与值不匹配
    b = new Bundle(good);
    b.putStringArray(LabProtocol.K_PTYPES, new String[] {"i", "i"});
    expectBad(b, "call");
    // 数组长度不一致
    b = new Bundle(good);
    b.putStringArray(LabProtocol.K_PTYPES, new String[] {"s"});
    expectBad(b, "call");
    // 未知参数键，且值是金丝雀：异常里不能出现金丝雀
    b = new Bundle(good);
    b.putStringArray(LabProtocol.K_PKEYS, new String[] {"source", "evil"});
    b.putStringArray(LabProtocol.K_PTYPES, new String[] {"s", "s"});
    b.putStringArray(LabProtocol.K_PVALS, new String[] {"errors", CANARY});
    expectBad(b, "call");
    // 枚举参数值是金丝雀
    b = new Bundle(good);
    b.putStringArray(LabProtocol.K_PVALS, new String[] {CANARY, "5"});
    expectBad(b, "call");
    // 重复键
    b = new Bundle(good);
    b.putStringArray(LabProtocol.K_PKEYS, new String[] {"lines", "lines"});
    b.putStringArray(LabProtocol.K_PTYPES, new String[] {"i", "i"});
    b.putStringArray(LabProtocol.K_PVALS, new String[] {"5", "6"});
    expectBad(b, "call");
    // 命令 id 格式
    b = new Bundle(good);
    b.putString(LabProtocol.K_CID, "../" + CANARY);
    expectBad(b, "call");
    // 字符串太长
    b = new Bundle(good);
    char[] big = new char[200];
    Arrays.fill(big, 'a');
    b.putStringArray(LabProtocol.K_PVALS, new String[] {new String(big), "5"});
    expectBad(b, "call");
  }

  @Test
  public void resultRoundTrip() throws Exception {
    Map<String, Object> m = new LinkedHashMap<String, Object>();
    m.put("boot_s", Integer.valueOf(42));
    m.put("ok", Boolean.TRUE);
    m.put("tag", "seccomp");
    EngineLink.Result r = new EngineLink.Result("done", "ok", "", m, "G0 PASS 中文 ok");
    Bundle b = LabWire.result("20261215T031500Z-0000a1", r);
    assertEquals("20261215T031500Z-0000a1", LabWire.callId(b));
    EngineLink.Result g = LabWire.result(b);
    assertEquals("done", g.state);
    assertEquals(m, g.metrics);
    assertEquals("G0 PASS 中文 ok", g.digestText);
    // 没有 digest 的结果
    assertNull(LabWire.result(LabWire.result("20261215T031500Z-0000a1", EngineLink.Result.failed("blocked:no_vm", "x"))).digestText);
  }

  @Test
  public void resultDigestIsCutAndTotalStaysBounded() throws Exception {
    char[] big = new char[LabProtocol.MAX_DIGEST_CHARS * 3];
    Arrays.fill(big, 'z');
    Bundle b = LabWire.result("20261215T031500Z-0000a1", EngineLink.Result.done(null, new String(big)));
    EngineLink.Result g = LabWire.result(b);
    assertEquals(LabProtocol.MAX_DIGEST_CHARS, g.digestText.length());
    int total = 0;
    for (String k : b.keySet()) {
      Object v = b.get(k);
      if (v instanceof String) total += ((String) v).length();
      if (v instanceof String[]) for (String s : (String[]) v) total += s.length();
    }
    assertTrue(total <= LabProtocol.MAX_BUNDLE_CHARS);
  }

  @Test
  public void invalidResultsAreReplacedOnEncodeAndRejectedOnDecode() throws Exception {
    Map<String, Object> bad = new LinkedHashMap<String, Object>();
    bad.put("Bad-Key", Integer.valueOf(1));
    EngineLink.Result g = LabWire.result(LabWire.result("20261215T031500Z-0000a1", EngineLink.Result.done(bad, null)));
    assertEquals("failed", g.state);
    assertEquals("bad_result", g.code);
    // 非 ASCII 的字符串指标
    bad = new LinkedHashMap<String, Object>();
    bad.put("tag", "caf\u00e9");
    assertEquals("bad_result", LabWire.result(LabWire.result("20261215T031500Z-0000a1", EngineLink.Result.done(bad, null))).code);
    // 解码侧：手工拼一个坏包
    Bundle b = LabWire.result("20261215T031500Z-0000a1", EngineLink.Result.done(null, null));
    b.putString(LabProtocol.K_STATE, "blocked");
    expectBad(b, "result");
    b = LabWire.result("20261215T031500Z-0000a1", EngineLink.Result.done(null, null));
    b.putString(LabProtocol.K_CODE, "Bad Code " + CANARY);
    expectBad(b, "result");
    b = LabWire.result("20261215T031500Z-0000a1", EngineLink.Result.done(null, null));
    b.putStringArray(LabProtocol.K_MKEYS, new String[] {"n"});
    b.putStringArray(LabProtocol.K_MTYPES, new String[] {"i"});
    b.putStringArray(LabProtocol.K_MVALS, new String[] {"9999999999"});
    expectBad(b, "result");
    b = LabWire.result("20261215T031500Z-0000a1", EngineLink.Result.done(null, null));
    b.putString(LabProtocol.K_DIGEST, new String(new char[LabProtocol.MAX_DIGEST_CHARS + 1]).replace('\0', 'a'));
    expectBad(b, "result");
    // 25 个指标
    String[] k = new String[25], t = new String[25], v = new String[25];
    for (int i = 0; i < 25; i++) {
      k[i] = "m" + i;
      t[i] = "i";
      v[i] = "1";
    }
    b = LabWire.result("20261215T031500Z-0000a1", EngineLink.Result.done(null, null));
    b.putStringArray(LabProtocol.K_MKEYS, k);
    b.putStringArray(LabProtocol.K_MTYPES, t);
    b.putStringArray(LabProtocol.K_MVALS, v);
    expectBad(b, "result");
  }

  @Test
  public void engineStateAndSessionInfoRoundTrip() {
    LabWire.EngineState s = new LabWire.EngineState();
    s.fg = true;
    s.interactive = true;
    s.engineRunning = true;
    s.booted = false;
    s.uiBusyVm = "perf";
    s.uiBusyGpu = null;
    s.ts = 123456L;
    LabWire.EngineState g = LabWire.state(LabWire.state(s));
    assertTrue(g.fg && g.interactive && g.engineRunning);
    assertFalse(g.booted);
    assertEquals("perf", g.uiBusyVm);
    assertNull(g.uiBusyGpu);
    assertEquals(123456L, g.ts);
    // 占用说明不合规 -> 换成 "busy"，不原样转发
    Bundle b = LabWire.state(s);
    b.putString(LabProtocol.K_UI_BUSY_GPU, "x y \n" + CANARY);
    assertEquals("busy", LabWire.state(b).uiBusyGpu);
    // 缺字段 = 假/空闲
    LabWire.EngineState e = LabWire.state(new Bundle());
    assertFalse(e.fg);
    assertNull(e.uiBusyVm);
    assertFalse(LabWire.state((Bundle) null).fg);

    SessionInfo.Builder sb = new SessionInfo.Builder();
    sb.phase = SessionInfo.Phase.ON;
    sb.sessionId = "s-0a0b0c";
    sb.tiers = new HashSet<String>(Arrays.asList("T0", "T1", "TR"));
    sb.rampOk = true;
    sb.remainingMs = 1234;
    sb.durationMs = 5678;
    sb.currentAction = "bench.m0";
    sb.queued = 2;
    sb.handled = 3;
    sb.badCmds = 1;
    sb.pendingWrites = 4;
    sb.lastError = "rate_limited";
    sb.engineLinked = true;
    sb.tokenSet = true;
    sb.keySet = true;
    sb.tokenLast4 = "ab12";
    sb.kid = "k3";
    sb.notificationsOk = true;
    SessionInfo i = LabWire.sessionInfo(LabWire.sessionInfo(sb.build()));
    assertEquals(SessionInfo.Phase.ON, i.phase);
    assertEquals("s-0a0b0c", i.sessionId);
    assertEquals(sb.tiers, i.tiers);
    assertTrue(i.rampOk && i.engineLinked && i.tokenSet && i.keySet && i.notificationsOk);
    assertEquals(1234, i.remainingMs);
    assertEquals("bench.m0", i.currentAction);
    assertEquals("ab12", i.tokenLast4);
    assertEquals("k3", i.kid);
    assertEquals("rate_limited", i.lastError);
    // 未知阶段 -> OFF
    Bundle ib = LabWire.sessionInfo(sb.build());
    ib.putString(LabProtocol.K_PHASE, "BOGUS");
    assertEquals(SessionInfo.Phase.OFF, LabWire.sessionInfo(ib).phase);
    assertNotNull(SessionInfo.off());
  }

  @Test
  public void randomBundlesNeverThrowAnythingButProtocolException() throws Exception {
    Random rnd = new Random(20261215L);
    String[] keys = {LabProtocol.K_PROTO, LabProtocol.K_CID, LabProtocol.K_ACTION, LabProtocol.K_PKEYS, LabProtocol.K_PTYPES, LabProtocol.K_PVALS,
        LabProtocol.K_STATE, LabProtocol.K_CODE, LabProtocol.K_DETAIL, LabProtocol.K_MKEYS, LabProtocol.K_MTYPES, LabProtocol.K_MVALS,
        LabProtocol.K_DIGEST, LabProtocol.K_SESSION, LabProtocol.K_TIERS};
    String[] atoms = {"", "i", "b", "s", "1", "0", "-1", "99999999999", "vm.boot", "log.tail", "lines", "source", "errors", "done", "failed",
        "20261215T031500Z-0000a1", "s-0a0b0c", "T0", "T9", "x\u0000y", "\u4e2d\u6587", "n", "m1"};
    for (int n = 0; n < 2000; n++) {
      Bundle b = new Bundle();
      for (String k : keys) {
        if (rnd.nextInt(3) == 0) continue;
        switch (rnd.nextInt(5)) {
          case 0:
            b.putInt(k, rnd.nextInt());
            break;
          case 1:
            b.putBoolean(k, rnd.nextBoolean());
            break;
          case 2:
            b.putString(k, atoms[rnd.nextInt(atoms.length)]);
            break;
          case 3: {
            String[] a = new String[rnd.nextInt(4)];
            for (int i = 0; i < a.length; i++) a[i] = rnd.nextInt(8) == 0 ? null : atoms[rnd.nextInt(atoms.length)];
            b.putStringArray(k, a);
            break;
          }
          default:
            b.putLong(k, rnd.nextLong());
        }
      }
      try {
        LabWire.hello(b);
      } catch (LabWire.ProtocolException ok) {
        // 预期
      }
      try {
        LabWire.call(b);
      } catch (LabWire.ProtocolException ok) {
        // 预期
      }
      try {
        LabWire.result(b);
      } catch (LabWire.ProtocolException ok) {
        // 预期
      }
      LabWire.state(b);
      LabWire.sessionInfo(b);
      LabWire.callId(b);
    }
  }

  @Test
  public void everyNonLocalActionSurvivesTheCallRoundTripWithDefaults() throws Exception {
    for (ActionSpec s : ActionRegistry.all()) {
      if (LabProtocol.PROC_LOCAL.contains(s.name)) continue;
      Params p = Params.validate(s, Collections.<String, Object>emptyMap());
      LabWire.Call c = LabWire.call(LabWire.call(new EngineLink.Request("20261215T031500Z-0000a1", s, p)));
      assertEquals(s.name, c.spec.name);
      assertEquals(s.name, p.asMap(), c.params.asMap());
    }
  }
}
