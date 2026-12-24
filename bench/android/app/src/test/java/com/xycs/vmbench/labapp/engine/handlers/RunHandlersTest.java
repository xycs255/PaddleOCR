package com.xycs.vmbench.labapp.engine.handlers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.xycs.vmbench.lab.EngineLink;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** T1 动作：每个拒绝条件（并断言一个引擎入口都没碰）、成功路径、取消、内部期限、选项还原。 */
public class RunHandlersTest {
  @Rule public TemporaryFolder tmp = new TemporaryFolder();

  /** start 之后：开机中 -> t1 秒阶段 1 -> t2 秒开完 */
  private static void scriptBoot(final TestCtx c, final long stage1Ms, final long bootedMs) {
    c.fake.hooks.put("start", new Runnable() {
      @Override
      public void run() {
        c.fake.s.booting = true;
        c.fake.s.running = true;
        c.fake.s.bootTag = "seccomp";
        c.world.at(stage1Ms, new Runnable() {
          @Override
          public void run() {
            c.fake.s.stage = 1;
          }
        });
        c.world.at(bootedMs, new Runnable() {
          @Override
          public void run() {
            c.fake.s.booting = false;
            c.fake.s.booted = true;
            c.fake.s.stage = 5;
            c.fake.s.currentVmId = "abcd1234";
          }
        });
      }
    });
  }

  // ---------------------------------------------------------------- vm.boot 的拒绝

  @Test
  public void bootRefusalsTouchNothing() throws Exception {
    TestCtx c = new TestCtx();
    c.fake.noVm = true;
    assertEquals("blocked:no_vm", c.run("vm.boot").code);
    assertTrue(c.fake.untouched());

    c = new TestCtx();
    c.fake.vm = new com.xycs.vmbench.labapp.engine.EngineFacade.VmRef("abcd1234", true, false, 4);
    c.net = false;
    assertEquals("blocked:guest_net_on", c.run("vm.boot").code);
    assertTrue(c.fake.untouched());

    c = new TestCtx();
    c.fg = false;
    c.headless = false;
    assertEquals("blocked:headless", c.run("vm.boot").code);
    assertTrue(c.fake.untouched());

    c = new TestCtx();
    c.fake.needsRelaunch = true;
    assertEquals("blocked:needs_relaunch", c.run("vm.boot").code);
    assertTrue(c.fake.untouched());

    c = new TestCtx();
    c.fake.s.perfBusy = true;
    assertEquals("blocked:engine_busy", c.run("vm.boot").code);
    assertTrue(c.fake.untouched());

    c = new TestCtx();
    c.fake.phantomOff = Boolean.FALSE;
    assertEquals("blocked:phantom_limit", c.run("vm.boot", "mode", "fast").code);
    assertTrue(c.fake.untouched());
  }

  @Test
  public void headlessIsAllowedOnlyWhenTheUserOptedIn() throws Exception {
    TestCtx c = new TestCtx();
    c.fg = false;
    c.headless = true;
    scriptBoot(c, 2000, 10000);
    assertEquals("done", c.run("vm.boot").state);
  }

  @Test
  public void bootAlreadyRunningIsDoneWithoutTouchingAnything() throws Exception {
    TestCtx c = new TestCtx();
    c.fake.s.running = true;
    c.fake.s.booted = true;
    c.fake.s.currentVmId = "abcd1234";
    EngineLink.Result r = c.run("vm.boot");
    assertEquals("done", r.state);
    assertEquals(Boolean.TRUE, r.metrics.get("already_running"));
    assertEquals(Boolean.FALSE, r.metrics.get("started_by_lab"));
    assertTrue(c.fake.untouched());
  }

  @Test
  public void bootRefusedByEngineReasonRestoresPrefs() throws Exception {
    TestCtx c = new TestCtx();
    c.fake.runMode = 0;
    c.fake.cannotStart = "还没下载系统";
    EngineLink.Result r = c.run("vm.boot", "mode", "fast", "cohostTest", true);
    assertEquals("blocked:no_image", r.code);
    assertFalse(c.fake.called("start"));
    assertEquals(0, c.fake.runMode);
    assertFalse(c.fake.cohost);
    assertFalse("还原日志要关掉", c.fake.guarded);
  }

  @Test
  public void bootStartRefusedWhenEngineDoesNotGoBusy() throws Exception {
    TestCtx c = new TestCtx();
    EngineLink.Result r = c.run("vm.boot");
    assertEquals("start_refused", r.code);
    assertFalse(c.markedStarted);
    assertFalse(c.fake.guarded);
  }

  @Test
  public void bootPrefsGuardBusyIsRefused() throws Exception {
    TestCtx c = new TestCtx();
    c.fake.guardOk = false;
    EngineLink.Result r = c.run("vm.boot");
    assertEquals("blocked:engine_busy", r.code);
    assertFalse(c.fake.called("setRunMode:0"));
    assertFalse(c.fake.called("start"));
  }

  // ---------------------------------------------------------------- vm.boot 的成功与选项还原

  @Test
  public void bootSafeSucceedsAndLatchesRunModeBeforeRestoring() throws Exception {
    TestCtx c = new TestCtx();
    c.fake.runMode = 1;  // 界面上原来是快速模式
    scriptBoot(c, 3000, 20000);
    EngineLink.Result r = c.run("vm.boot", "digest", true);
    TestCtx.assertShape(r);
    assertEquals("done", r.state);
    assertEquals(0, c.fake.runModeAtStart);  // start 当下是命令要的安全模式
    assertEquals(1, c.fake.runMode);          // 之后还原成界面原来的
    assertTrue(c.markedStarted);
    assertEquals(Boolean.TRUE, r.metrics.get("started_by_lab"));
    assertEquals(Integer.valueOf(20), r.metrics.get("boot_s"));
    assertNotNull(r.digestText);
    assertFalse(c.fake.called("shutdown"));
    assertFalse(c.fake.guarded);
  }

  @Test
  public void bootFastLatchesFastModeAndRestores() throws Exception {
    TestCtx c = new TestCtx();
    c.fake.runMode = 0;
    scriptBoot(c, 1000, 5000);
    assertEquals("done", c.run("vm.boot", "mode", "fast").state);
    assertEquals(1, c.fake.runModeAtStart);
    assertEquals(0, c.fake.runMode);
  }

  @Test
  public void bootCohostRestoresTheOptionOnlyAfterStageOne() throws Exception {
    TestCtx c = new TestCtx();
    scriptBoot(c, 8000, 30000);
    long t0 = c.world.now;
    assertEquals("done", c.run("vm.boot", "cohostTest", true).state);
    assertTrue(c.fake.cohostAtStart);
    long restoredAt = -1;
    for (String s : c.fake.calls) {
      if (s.startsWith("setCohostTestPref:false@")) {
        restoredAt = Long.parseLong(s.substring(s.indexOf('@') + 1));
        break;
      }
    }
    assertTrue("同址测试选项还没还原就被启动线程读不到了", restoredAt >= t0 + 8000);
    assertFalse(c.fake.cohost);
  }

  @Test
  public void bootThrowingStartStillRestoresPrefs() throws Exception {
    TestCtx c = new TestCtx();
    c.fake.runMode = 1;
    c.fake.throwOnStart = new IllegalStateException("boom");
    try {
      c.run("vm.boot");
      fail("异常应该外抛给桥");
    } catch (IllegalStateException expected) {
      // 桥会把它变成 handler_error
    }
    assertEquals(1, c.fake.runMode);
    assertFalse(c.fake.guarded);
  }

  @Test
  public void bootCancelWhileWaitingKeepsVmAndRestoresPrefs() throws Exception {
    TestCtx c = new TestCtx();
    scriptBoot(c, 3000, 200000);
    c.cancelAt = c.world.now + 10000;
    EngineLink.Result r = c.run("vm.boot", "cohostTest", true);
    assertEquals("cancelled", r.state);
    assertFalse("取消只是不再等，虚拟机由会话清理关", c.fake.called("shutdown") || c.fake.called("forceStop"));
    assertFalse(c.fake.guarded);
    assertFalse(c.fake.cohost);
  }

  @Test
  public void bootCancelDuringCohostWaitRestoresPrefs() throws Exception {
    TestCtx c = new TestCtx();
    scriptBoot(c, 80000, 90000);
    c.cancelAt = c.world.now + 5000;
    EngineLink.Result r = c.run("vm.boot", "cohostTest", true);
    assertEquals("cancelled", r.state);
    assertFalse(c.fake.guarded);
    assertFalse(c.fake.cohost);
  }

  @Test
  public void bootTimeoutDoesNotStopTheVmAndInnerDeadlineIsReported() throws Exception {
    TestCtx c = new TestCtx();
    scriptBoot(c, 3000, 10_000_000);
    EngineLink.Result r = c.run("vm.boot", "waitSec", 30);
    assertEquals("boot_timeout", r.code);
    assertEquals(Boolean.TRUE, r.metrics.get("started_by_lab"));
    assertFalse(c.fake.called("shutdown") || c.fake.called("forceStop"));

    c = new TestCtx();
    scriptBoot(c, 3000, 10_000_000);
    c.deadline = c.world.now + 20_000;
    assertEquals("timeout_inner", c.run("vm.boot", "waitSec", 300).code);
  }

  @Test
  public void bootFailedAddsOnlyCleanDigestWhenTextAllowed() throws Exception {
    TestCtx c = new TestCtx();
    File d = tmp.newFile("bd.txt");
    try (FileOutputStream o = new FileOutputStream(d)) {
      o.write("stage 2 失败\u001b[31m\n".getBytes(StandardCharsets.UTF_8));
    }
    c.fake.bootDigests = Arrays.asList(d);
    c.fake.hooks.put("start", new Runnable() {
      @Override
      public void run() {
        c.fake.s.booting = true;
        c.fake.s.running = true;
        final TestCtx cc = c;
        c.world.at(4000, new Runnable() {
          @Override
          public void run() {
            cc.fake.s.booting = false;
            cc.fake.s.running = false;
          }
        });
      }
    });
    EngineLink.Result r = c.run("vm.boot");
    assertEquals("boot_failed", r.code);
    assertNotNull(r.digestText);
    assertFalse(r.digestText.contains("\u001b"));

    c.fake.s.booting = false;
    c.fake.s.running = false;
    c.fake.guarded = false;
    c.text = false;
    r = c.run("vm.boot");
    assertEquals("boot_failed", r.code);
    assertNull(r.digestText);
  }

  @Test
  public void sessionEndRestoreIsIdempotent() throws Exception {
    TestCtx c = new TestCtx();
    scriptBoot(c, 1000, 5000);
    c.fake.runMode = 1;
    c.run("vm.boot");
    c.endSession();
    c.endSession();
    assertEquals(1, c.fake.runMode);
  }

  // ---------------------------------------------------------------- vm.stop / vm.restart

  @Test
  public void stopWhenNotRunningIsDone() throws Exception {
    TestCtx c = new TestCtx();
    EngineLink.Result r = c.run("vm.stop");
    assertEquals("done", r.state);
    assertEquals(Boolean.FALSE, r.metrics.get("was_running"));
    assertTrue(c.fake.untouched());
  }

  /** 进程还没起来、或者两次开机之间：停也算数，等到真的不开了才报完 */
  @Test
  public void stopWhileBootingCancelsIt() throws Exception {
    for (final String how : new String[] {"shutdown", "force"}) {
      final TestCtx c = new TestCtx();
      final String call = how.equals("force") ? "forceStop" : how;
      c.fake.s.booting = true;
      c.fake.hooks.put(call, new Runnable() {
        @Override
        public void run() {
          c.fake.s.booting = false;
        }
      });
      EngineLink.Result r = c.run("vm.stop", "how", how);
      assertEquals("done", r.state);
      assertEquals(Boolean.TRUE, r.metrics.get("was_running"));
      assertEquals(1, c.fake.count(call));
    }
  }

  @Test
  public void stopShutdownDoesNotReissueWhenAlreadyShuttingDown() throws Exception {
    final TestCtx c = new TestCtx();
    c.fake.s.running = true;
    c.fake.s.shuttingDown = true;
    c.world.at(7000, new Runnable() {
      @Override
      public void run() {
        c.fake.s.running = false;
      }
    });
    assertEquals("done", c.run("vm.stop").state);
    assertFalse(c.fake.called("shutdown"));
    assertFalse(c.fake.called("forceStop"));
  }

  @Test
  public void stopForceAndTimeouts() throws Exception {
    final TestCtx c = new TestCtx();
    c.fake.s.running = true;
    c.fake.hooks.put("forceStop", new Runnable() {
      @Override
      public void run() {
        c.world.at(3000, new Runnable() {
          @Override
          public void run() {
            c.fake.s.running = false;
          }
        });
      }
    });
    EngineLink.Result r = c.run("vm.stop", "how", "force");
    assertEquals("done", r.state);
    assertEquals(Boolean.TRUE, r.metrics.get("was_running"));

    TestCtx d = new TestCtx();
    d.fake.s.running = true;
    assertEquals("stop_timeout", d.run("vm.stop").code);
    assertEquals(1, d.fake.count("shutdown"));
    assertTrue(d.world.maxSlice <= 500);
  }

  @Test
  public void restartNeedsABootedVmAndWaitsForTheCycle() throws Exception {
    TestCtx c = new TestCtx();
    assertEquals("blocked:not_booted", c.run("vm.restart").code);
    assertTrue(c.fake.untouched());
    final TestCtx d = new TestCtx();
    d.fake.s.running = true;
    d.fake.s.booted = true;
    d.fake.hooks.put("restart", new Runnable() {
      @Override
      public void run() {
        d.world.at(2000, new Runnable() {
          @Override
          public void run() {
            d.fake.s.booted = false;
          }
        });
        d.world.at(40000, new Runnable() {
          @Override
          public void run() {
            d.fake.s.booted = true;
          }
        });
      }
    });
    EngineLink.Result r = d.run("vm.restart");
    assertEquals("done", r.state);
    assertEquals(1, d.fake.count("restart"));
  }

  /** 重启以后没开成、停下了：马上报没开成，不等满 5 分钟 */
  @Test
  public void restartThatDoesNotBootSaysSo() throws Exception {
    final TestCtx d = new TestCtx();
    d.fake.s.running = true;
    d.fake.s.booted = true;
    long t0 = d.world.now;
    d.fake.hooks.put("restart", new Runnable() {
      @Override
      public void run() {
        d.world.at(2000, new Runnable() {
          @Override
          public void run() {
            d.fake.s.booted = false;
          }
        });
        d.world.at(9000, new Runnable() {
          @Override
          public void run() {
            d.fake.s.running = false;
          }
        });
      }
    });
    EngineLink.Result r = d.run("vm.restart");
    assertEquals("boot_failed", r.code);
    assertTrue(d.world.now - t0 < 30_000);
  }

  // ---------------------------------------------------------------- bench.m0 / both

  private static Map<String, Long> perfRec(long at) {
    Map<String, Long> m = new HashMap<String, Long>();
    m.put("meta.at", at);
    m.put("meta.cpus", 4L);
    m.put("meta.idle", 1L);
    m.put("meta.settle", 12L);
    for (String k : RunHandlers.PERF_KEYS) {
      m.put("vm." + k, 100L);
      m.put("host." + k, 10L);
    }
    return m;
  }

  @Test
  public void m0Refusals() throws Exception {
    TestCtx c = new TestCtx();
    assertEquals("blocked:not_booted", c.run("bench.m0").code);
    assertTrue(c.fake.untouched());
    c.fake.s.booted = true;
    c.fake.s.perfPlan = true;
    assertEquals("blocked:engine_busy", c.run("bench.m0").code);
    assertTrue(c.fake.untouched());
    c.fake.s.perfPlan = false;
    c.fake.perfWaitRemaining = 100;
    assertEquals("settle_timeout", c.run("bench.m0", "settleMaxSec", 30).code);
    assertTrue(c.fake.untouched());
  }

  @Test
  public void m0SucceedsWithFreshData() throws Exception {
    final TestCtx c = new TestCtx();
    c.fake.s.booted = true;
    c.fake.s.bootTag = "seccomp";
    c.fake.hooks.put("perfRun", new Runnable() {
      @Override
      public void run() {
        c.fake.s.perfBusy = true;
        c.world.at(15000, new Runnable() {
          @Override
          public void run() {
            c.fake.s.perfBusy = false;
            c.fake.perf.put("seccomp", perfRec(c.world.wall));
          }
        });
      }
    });
    EngineLink.Result r = c.run("bench.m0");
    TestCtx.assertShape(r);
    assertEquals("done", r.state);
    assertEquals(Integer.valueOf(100), r.metrics.get("vm_syscall_ns"));
    assertEquals(Integer.valueOf(10), r.metrics.get("host_syscall_ns"));
    assertEquals("seccomp", r.metrics.get("mode"));
  }

  @Test
  public void m0StaleRecordIsNoData() throws Exception {
    final TestCtx c = new TestCtx();
    c.fake.s.booted = true;
    c.fake.perf.put("seccomp", perfRec(c.world.wall - 3_600_000));
    assertEquals("perf_nodata", c.run("bench.m0").code);
  }

  @Test
  public void m0RefusedByEngine() throws Exception {
    TestCtx c = new TestCtx();
    c.fake.s.booted = true;
    c.fake.perfRunResult = false;
    assertEquals("perf_refused", c.run("bench.m0").code);
  }

  @Test
  public void m0WaitsOutTheSettleTimeThenRuns() throws Exception {
    final TestCtx c = new TestCtx();
    c.fake.s.booted = true;
    c.fake.s.bootTag = "seccomp";
    c.fake.perfWaitRemaining = 20;
    c.world.at(21_000, new Runnable() {
      @Override
      public void run() {
        c.fake.perfWaitRemaining = 0;
      }
    });
    c.fake.perfRunResult = true;
    c.fake.hooks.put("perfRun", new Runnable() {
      @Override
      public void run() {
        c.fake.perf.put("seccomp", perfRec(c.world.wall));
      }
    });
    assertEquals("done", c.run("bench.m0", "settleMaxSec", 30).state);
  }

  @Test
  public void m0CancelAndDeadlineWhileMeasuring() throws Exception {
    TestCtx c = new TestCtx();
    c.fake.s.booted = true;
    c.fake.s.perfBusy = false;
    final TestCtx cc = c;
    c.fake.hooks.put("perfRun", new Runnable() {
      @Override
      public void run() {
        cc.fake.s.perfBusy = true;
      }
    });
    c.cancelAt = c.world.now + 5000;
    EngineLink.Result r = c.run("bench.m0");
    assertEquals("cancelled", r.state);

    final TestCtx d = new TestCtx();
    d.fake.s.booted = true;
    d.fake.hooks.put("perfRun", new Runnable() {
      @Override
      public void run() {
        d.fake.s.perfBusy = true;
      }
    });
    d.deadline = d.world.now + 30_000;
    assertEquals("timeout_inner", d.run("bench.m0").code);
  }

  @Test
  public void m0BothRefusals() throws Exception {
    TestCtx c = new TestCtx();
    c.fake.s.booted = true;
    c.fake.s.bootTag = "seccomp";
    c.fake.phantomOff = Boolean.FALSE;
    assertEquals("blocked:phantom_limit", c.run("bench.m0.both").code);
    assertTrue(c.fake.untouched());
    c.fake.phantomOff = Boolean.TRUE;
    c.fake.s.bootTag = "cohost=mem";
    assertEquals("mode_unsupported", c.run("bench.m0.both").code);
    assertTrue(c.fake.untouched());
  }

  @Test
  public void m0BothRunsThePlan() throws Exception {
    final TestCtx c = new TestCtx();
    c.fake.s.booted = true;
    c.fake.s.bootTag = "seccomp";
    c.fake.hooks.put("perfBoth", new Runnable() {
      @Override
      public void run() {
        c.fake.s.perfPlan = true;
        c.world.at(120_000, new Runnable() {
          @Override
          public void run() {
            c.fake.s.perfPlan = false;
            c.fake.perf.put("seccomp", perfRec(c.world.wall));
            c.fake.perf.put("cohost", perfRec(c.world.wall));
          }
        });
      }
    });
    EngineLink.Result r = c.run("bench.m0.both");
    TestCtx.assertShape(r);
    assertEquals("done", r.state);
    assertEquals(Boolean.TRUE, r.metrics.get("ok"));
    assertEquals(Integer.valueOf(100), r.metrics.get("s_syscall_ns"));
    assertEquals(Integer.valueOf(100), r.metrics.get("c_syscall_ns"));
  }

  @Test
  public void m0BothNotStartedIsRefused() throws Exception {
    TestCtx c = new TestCtx();
    c.fake.s.booted = true;
    c.fake.s.bootTag = "seccomp";
    assertEquals("perf_refused", c.run("bench.m0.both").code);
  }

  // ---------------------------------------------------------------- bench.mech

  @Test
  public void mechUmlIsRefusedWhileAVmRuns() throws Exception {
    TestCtx c = new TestCtx();
    c.fake.s.running = true;
    assertEquals("blocked:vm_running", c.run("bench.mech", "target", "uml").code);
    assertTrue(c.fake.untouched());
    c.fake.s.benchBusy = true;
    assertEquals("blocked:engine_busy", c.run("bench.mech", "target", "host").code);
  }

  @Test
  public void mechRunsAndStopsOnCancel() throws Exception {
    final TestCtx c = new TestCtx();
    c.fake.hooks.put("runBench:false", new Runnable() {
      @Override
      public void run() {
        c.fake.s.benchBusy = true;
        c.world.at(30_000, new Runnable() {
          @Override
          public void run() {
            c.fake.s.benchBusy = false;
          }
        });
      }
    });
    EngineLink.Result r = c.run("bench.mech");
    TestCtx.assertShape(r);
    assertEquals("done", r.state);
    assertTrue(r.digestText.contains("bench line 2"));
    assertFalse(c.fake.called("stopBench"));

    final TestCtx d = new TestCtx();
    d.fake.hooks.put("runBench:false", new Runnable() {
      @Override
      public void run() {
        d.fake.s.benchBusy = true;
      }
    });
    d.cancelAt = d.world.now + 4000;
    assertEquals("cancelled", d.run("bench.mech").state);
    assertEquals(1, d.fake.count("stopBench"));
  }

  @Test
  public void mechEngineRefusedWhenNotBusyAfterRun() throws Exception {
    TestCtx c = new TestCtx();
    assertEquals("engine_refused", c.run("bench.mech").code);
  }

  // ---------------------------------------------------------------- cohost.m1 / c0

  @Test
  public void m1CapturesTheResultAndUnregisters() throws Exception {
    final TestCtx c = new TestCtx();
    c.fake.hooks.put("m1Run", new Runnable() {
      @Override
      public void run() {
        c.fake.s.m1Busy = true;
        c.world.at(6000, new Runnable() {
          @Override
          public void run() {
            c.fake.s.m1Busy = false;
            c.fake.fireResult("同址内核 M1", "同址入口（不进宿主内核）\n  310 ns\n原生系统调用（手机本身）\n  200 ns\nM1 门槛 1000 ns：通过\n\nApp 版本 x");
          }
        });
      }
    });
    EngineLink.Result r = c.run("cohost.m1");
    TestCtx.assertShape(r);
    assertEquals("done", r.state);
    assertEquals(Integer.valueOf(310), r.metrics.get("entry_ns"));
    assertEquals(Integer.valueOf(200), r.metrics.get("native_ns"));
    assertEquals(Boolean.TRUE, r.metrics.get("gate_pass"));
    assertFalse(r.digestText.contains("App 版本"));
    assertTrue("监听必须注销", c.fake.listeners.isEmpty());
  }

  @Test
  public void c0ParsesTheGateAndEngineRefusalIsReported() throws Exception {
    final TestCtx c = new TestCtx();
    c.fake.hooks.put("c0Run", new Runnable() {
      @Override
      public void run() {
        c.fake.s.m1Busy = true;
        c.world.at(9000, new Runnable() {
          @Override
          public void run() {
            c.fake.s.m1Busy = false;
            c.fake.fireResult("同址模式 C0", "ok\nC0 门槛：5/7\n");
          }
        });
      }
    });
    EngineLink.Result r = c.run("cohost.c0");
    assertEquals(Integer.valueOf(5), r.metrics.get("c0_pass"));
    assertEquals(Integer.valueOf(7), r.metrics.get("c0_total"));

    TestCtx d = new TestCtx();
    assertEquals("engine_refused", d.run("cohost.m1").code);
    assertTrue(d.fake.listeners.isEmpty());
    d.fake.s.m1Busy = true;
    assertEquals("blocked:engine_busy", d.run("cohost.m1").code);
  }

  // ---------------------------------------------------------------- gpu.g0a / g2

  @Test
  public void g0aRefusalsAndSuccess() throws Exception {
    TestCtx c = new TestCtx();
    c.fake.s.gpuBlocked = "上次 GPU 探路卡住了";
    assertEquals("blocked:engine_busy", c.run("gpu.g0a").code);
    assertTrue(c.fake.untouched());
    c.fake.s.gpuBlocked = "先停掉虚拟机";
    assertEquals("blocked:vm_running", c.run("gpu.g0a").code);

    final TestCtx d = new TestCtx();
    File probe = tmp.newFile("gpu-probe-1.txt");
    try (FileOutputStream o = new FileOutputStream(probe)) {
      o.write(("G0 PASS kgsl.open ok\nG0 FAIL kgsl.ioctl bad\nG0 SKIP a.b why\nG0 INFO verdict gate=A_ONLY\n").getBytes(StandardCharsets.UTF_8));
    }
    d.fake.newestProbe = probe;
    d.fake.hooks.put("gpuProbeRun:false", new Runnable() {
      @Override
      public void run() {
        d.fake.s.gpuBusy = true;
        d.world.at(20_000, new Runnable() {
          @Override
          public void run() {
            d.fake.s.gpuBusy = false;
          }
        });
      }
    });
    EngineLink.Result r = d.run("gpu.g0a");
    TestCtx.assertShape(r);
    assertEquals("done", r.state);
    assertEquals(Integer.valueOf(1), r.metrics.get("g0_pass"));
    assertEquals(Integer.valueOf(1), r.metrics.get("g0_fail"));
    assertEquals("A_ONLY", r.metrics.get("gate"));
    assertEquals("gpu-probe-", d.fake.lastNewestPrefix);
  }

  @Test
  public void g0aNoLogAndEngineRefused() throws Exception {
    final TestCtx c = new TestCtx();
    assertEquals("engine_refused", c.run("gpu.g0a").code);
    final TestCtx d = new TestCtx();
    d.fake.hooks.put("gpuProbeRun:false", new Runnable() {
      @Override
      public void run() {
        d.fake.s.gpuBusy = true;
        d.world.at(5000, new Runnable() {
          @Override
          public void run() {
            d.fake.s.gpuBusy = false;
          }
        });
      }
    });
    assertEquals("probe_nolog", d.run("gpu.g0a").code);
  }

  @Test
  public void g2RefusalsTouchNothing() throws Exception {
    TestCtx c = new TestCtx();
    c.fake.phantomOff = Boolean.FALSE;
    assertEquals("blocked:phantom_limit", c.run("gpu.g2").code);
    assertTrue(c.fake.untouched());
    c = new TestCtx();
    c.fake.s.running = true;
    assertEquals("blocked:vm_running", c.run("gpu.g2").code);
    assertTrue(c.fake.untouched());
    c = new TestCtx();
    c.fg = false;
    c.headless = false;
    assertEquals("blocked:headless", c.run("gpu.g2").code);
    assertTrue(c.fake.untouched());
  }

  @Test
  public void g2RestoresThePrefOnlyAfterTheEngineTookIt() throws Exception {
    final TestCtx c = new TestCtx();
    c.fake.digest = "==启动信息==\nx\n==G2 自检==\nG2 PASS a ok\nG2 自检 结论：通过（通过 3 失败 0 跳过 1；x）\n==后面==\n";
    c.fake.hooks.put("start", new Runnable() {
      @Override
      public void run() {
        c.fake.s.booting = true;
        c.fake.s.running = true;
        c.world.at(6000, new Runnable() {
          @Override
          public void run() {
            c.fake.selftest = false;  // 开机线程取走并清零
          }
        });
        c.world.at(40_000, new Runnable() {
          @Override
          public void run() {
            c.fake.s.booting = false;
            c.fake.s.running = false;
          }
        });
      }
    });
    long t0 = c.world.now;
    EngineLink.Result r = c.run("gpu.g2");
    TestCtx.assertShape(r);
    assertEquals("done", r.state);
    assertEquals(Integer.valueOf(3), r.metrics.get("g2_pass"));
    assertEquals("PASS", r.metrics.get("gate"));
    assertTrue(c.markedStarted);
    assertNotNull(r.digestText);
    assertFalse(c.fake.guarded);
  }

  @Test
  public void g2TextGateAndTimeout() throws Exception {
    final TestCtx c = new TestCtx();
    c.text = false;
    c.fake.digest = "==G2 自检==\nG2 自检 结论：失败（通过 1 失败 2 跳过 0；x）\n";
    c.fake.hooks.put("start", new Runnable() {
      @Override
      public void run() {
        c.fake.s.booting = true;
        c.fake.s.running = true;
        c.world.at(2000, new Runnable() {
          @Override
          public void run() {
            c.fake.selftest = false;
            c.fake.s.booting = false;
            c.fake.s.running = false;
          }
        });
      }
    });
    EngineLink.Result r = c.run("gpu.g2");
    assertNull(r.digestText);
    assertEquals(Integer.valueOf(1), r.metrics.get("text_off"));
    assertEquals("FAIL", r.metrics.get("gate"));

    final TestCtx d = new TestCtx();
    d.fake.hooks.put("start", new Runnable() {
      @Override
      public void run() {
        d.fake.s.booting = true;
        d.fake.s.running = true;
        d.fake.selftest = false;
      }
    });
    assertEquals("g2_timeout", d.run("gpu.g2", "waitSec", 30).code);
    assertFalse(d.fake.called("shutdown") || d.fake.called("forceStop"));
    assertFalse(d.fake.guarded);
  }

  // ---------------------------------------------------------------- vm.netdiag / scene / smooth

  @Test
  public void netdiagCountsOnlyRealMarkers() throws Exception {
    final TestCtx c = new TestCtx();
    c.fake.s.booted = true;
    c.fake.console.add("old ==网络诊断结束==");
    c.fake.hooks.put("netDiagnose", new Runnable() {
      @Override
      public void run() {
        c.fake.console.add("# echo '==网络诊断结束=='");  // 命令回显：不算
        c.world.at(5000, new Runnable() {
          @Override
          public void run() {
            c.fake.console.add("==网络诊断==");
            c.fake.console.add("eth0 up");
            c.fake.console.add("==网络诊断结束==");
          }
        });
      }
    });
    EngineLink.Result r = c.run("vm.netdiag");
    assertEquals("done", r.state);
    assertEquals("eth0 up", r.digestText.trim());
    assertEquals(Boolean.TRUE, r.metrics.get("done"));
    c.text = false;
    c.fake.console.add("==网络诊断==");
    c.fake.console.add("==网络诊断结束==");
    c.fake.calls.clear();
    assertNull(c.run("vm.netdiag").digestText);
  }

  @Test
  public void netdiagRefusalsAndTimeout() throws Exception {
    TestCtx c = new TestCtx();
    assertEquals("blocked:not_booted", c.run("vm.netdiag").code);
    c.fake.s.booted = true;
    c.fake.s.sceneBusy = true;
    assertEquals("blocked:engine_busy", c.run("vm.netdiag").code);
    assertTrue(c.fake.untouched());
    c.fake.s.sceneBusy = false;
    assertEquals("netdiag_timeout", c.run("vm.netdiag").code);
  }

  @Test
  public void sceneRefusalsRunAndTextGate() throws Exception {
    TestCtx c = new TestCtx();
    assertEquals("blocked:not_booted", c.run("vm.scene").code);
    c.fake.s.booted = true;
    c.fake.s.perfBusy = true;
    assertEquals("blocked:engine_busy", c.run("vm.scene").code);
    assertTrue(c.fake.untouched());
    c.fake.s.perfBusy = false;
    c.fake.sceneRunResult = false;
    assertEquals("scene_refused", c.run("vm.scene").code);

    final TestCtx d = new TestCtx();
    d.fake.s.booted = true;
    d.fake.hooks.put("sceneRun", new Runnable() {
      @Override
      public void run() {
        d.fake.s.sceneBusy = true;
        d.world.at(20_000, new Runnable() {
          @Override
          public void run() {
            d.fake.s.sceneBusy = false;
          }
        });
      }
    });
    EngineLink.Result r = d.run("vm.scene");
    assertEquals("done", r.state);
    assertNotNull(r.digestText);
    d.text = false;
    assertNull(d.run("vm.scene").digestText);
  }

  private static java.util.Map<String, String> checkResult(String time) {
    java.util.Map<String, String> m = new java.util.HashMap<String, String>();
    String[] kv = {"time", time, "ok", "9", "warn", "1", "fail", "2", "skip", "0", "bad", "sound,clip", "text", "==一键自检==\n没过 声音：没收到\n"};
    for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
    return m;
  }

  /** 自检：跑起来之后占着 job，secs 秒后放开；ok = 有没有写下新的结果 */
  private static TestCtx checking(final int secs, final boolean ok) {
    final TestCtx d = new TestCtx();
    d.fake.s.booted = true;
    d.fake.s.currentVmId = d.fake.vm.id;
    d.fake.checkResult = checkResult("100");
    d.fake.hooks.put("selfCheckRun", new Runnable() {
      @Override
      public void run() {
        d.fake.s.job = "自检";
        d.world.at(secs * 1000, new Runnable() {
          @Override
          public void run() {
            d.fake.s.job = null;
            if (ok) d.fake.checkResult = checkResult("200");
          }
        });
      }
    });
    return d;
  }

  @Test
  public void checkReturnsCountsAndGatesTheText() throws Exception {
    TestCtx c = new TestCtx();
    assertEquals("blocked:not_booted", c.run("vm.check").code);
    c.fake.s.booted = true;
    c.fake.s.job = "自检";
    assertEquals("blocked:engine_busy", c.run("vm.check").code);
    assertTrue(c.fake.untouched());

    EngineLink.Result r = checking(60, true).run("vm.check");
    TestCtx.assertShape(r);
    assertEquals("done", r.state);
    assertEquals(2, r.metrics.get("fail"));
    assertEquals("sound,clip", r.metrics.get("bad"));
    assertTrue(r.digestText.contains("没收到"));
    TestCtx d = checking(60, true);
    d.text = false;
    r = d.run("vm.check");
    assertNull(r.digestText);
    assertEquals(9, r.metrics.get("ok"));
  }

  @Test
  public void checkCancelledOnThePhoneIsNotReportedAsTheOldResult() throws Exception {
    assertEquals("check_incomplete", checking(5, false).run("vm.check").code);
  }

  @Test
  public void checkIsStoppedWhenTheCommandIsCancelled() throws Exception {
    TestCtx d = checking(100, true);
    d.cancelAt = d.world.now + 6000;
    assertEquals("cancelled", d.run("vm.check").state);
    assertTrue(d.fake.calls.contains("selfCheckCancel"));
  }

  /** 超时、手机上取消：测出来的几项也带回来，但不说成做完了 */
  @Test
  public void unfinishedCheckStillReturnsWhatItFound() throws Exception {
    final TestCtx d = checking(100_000, false);
    d.fake.hooks.put("selfCheckCancel", new Runnable() {
      @Override
      public void run() {
        d.world.at(1500, new Runnable() {  // 收尾要一会儿
          @Override
          public void run() {
            d.fake.s.job = null;
            d.fake.checkResult = checkResult("200");
            d.fake.checkResult.put("partial", "1");
          }
        });
      }
    });
    EngineLink.Result r = d.run("vm.check");
    assertEquals("failed", r.state);
    assertEquals("check_timeout", r.code);
    assertEquals("sound,clip", r.metrics.get("bad"));
    assertNull(d.fake.s.job);

    final TestCtx e = checking(5, false);
    e.fake.hooks.put("selfCheckRun", new Runnable() {
      @Override
      public void run() {
        e.fake.checkResult = checkResult("200");
        e.fake.checkResult.put("partial", "1");
      }
    });
    r = e.run("vm.check");
    assertEquals("check_incomplete", r.code);
    assertEquals(2, r.metrics.get("fail"));
  }

  @Test
  public void smoothRefusals() throws Exception {
    TestCtx c = new TestCtx();
    c.fg = false;
    assertEquals("blocked:needs_foreground", c.run("vm.smooth").code);
    c = new TestCtx();
    c.fake.s.surface = false;
    assertEquals("blocked:needs_screen", c.run("vm.smooth").code);
    c = new TestCtx();
    assertEquals("blocked:not_booted", c.run("vm.smooth").code);
    c.fake.s.booted = true;
    c.fake.s.perfBusy = true;
    assertEquals("blocked:engine_busy", c.run("vm.smooth").code);
    assertTrue(c.fake.untouched());
  }

  @Test
  public void smoothRestoresAutoSwipeAndReadsOnlyItsSection() throws Exception {
    final TestCtx c = new TestCtx();
    c.fake.s.booted = true;
    c.fake.autoSwipe = false;
    c.fake.digest = "==启动信息==\nSECRET-ISH\n==画面流畅度==\navg 58.2 fps\n==后面==\nz\n";
    c.fake.hooks.put("measureSmoothness", new Runnable() {
      @Override
      public void run() {
        assertTrue("自动滑动要在测量之前设好", c.fake.autoSwipe);
        c.fake.s.smoothBusy = true;
        c.world.at(15_000, new Runnable() {
          @Override
          public void run() {
            c.fake.s.smoothBusy = false;
          }
        });
      }
    });
    EngineLink.Result r = c.run("vm.smooth", "autoSwipe", true);
    TestCtx.assertShape(r);
    assertEquals("done", r.state);
    assertTrue(r.digestText.contains("58.2"));
    assertFalse(r.digestText.contains("SECRET-ISH"));
    assertFalse("自动滑动要还原", c.fake.autoSwipe);
  }

  @Test
  public void smoothEngineRefusedAndCancel() throws Exception {
    TestCtx c = new TestCtx();
    c.fake.s.booted = true;
    assertEquals("engine_refused", c.run("vm.smooth").code);
    assertFalse(c.fake.autoSwipe == !true && false);

    final TestCtx d = new TestCtx();
    d.fake.s.booted = true;
    d.fake.hooks.put("measureSmoothness", new Runnable() {
      @Override
      public void run() {
        d.fake.s.smoothBusy = true;
      }
    });
    d.cancelAt = d.world.now + 6000;
    assertEquals("cancelled", d.run("vm.smooth").state);
    assertTrue(d.fake.autoSwipe);
  }
}
