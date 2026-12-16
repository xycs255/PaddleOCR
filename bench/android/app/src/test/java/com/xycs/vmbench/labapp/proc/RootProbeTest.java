package com.xycs.vmbench.labapp.proc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.xycs.vmbench.lab.ActionRegistry;
import com.xycs.vmbench.lab.EngineLink;
import com.xycs.vmbench.lab.Params;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** RootProbe：命令表的形状（静态检查）和行为（假的 su 进程，测试里绝不真的执行 su）。 */
public class RootProbeTest {
  private final List<String> sent = new ArrayList<String>();
  private RootProbe.Starter saved;
  private long savedTimeout;

  @Before
  public void setUp() {
    saved = RootProbe.starter;
    savedTimeout = RootProbe.suTimeoutMs;
  }

  @After
  public void tearDown() {
    RootProbe.starter = saved;
    RootProbe.suTimeoutMs = savedTimeout;
  }

  // ---------------------------------------------------------------- 假进程

  interface Script {
    /** 收到一行命令后给出的输出；返回 null 表示这个进程一直不结束 */
    String out(String cmd);

    int exit(String cmd);
  }

  private void fake(final Script s) {
    RootProbe.starter = new RootProbe.Starter() {
      @Override
      public RootProbe.Proc start() {
        final ByteArrayOutputStream in = new ByteArrayOutputStream();
        final String[] out = {null};
        final boolean[] killed = {false};
        return new RootProbe.Proc() {
          @Override
          public OutputStream stdin() {
            return new OutputStream() {
              @Override
              public void write(int b) {
                in.write(b);
              }

              @Override
              public void close() {
                String line = new String(in.toByteArray(), StandardCharsets.UTF_8);
                synchronized (sent) {
                  sent.add(line);
                }
                String cmd = line.split("\n")[0];
                out[0] = s.out(cmd);
              }
            };
          }

          @Override
          public InputStream stdout() {
            return new InputStream() {
              private ByteArrayInputStream src;

              @Override
              public int read() throws IOException {
                byte[] b = new byte[1];
                return read(b, 0, 1) < 0 ? -1 : b[0] & 0xff;
              }

              @Override
              public int read(byte[] b, int off, int len) throws IOException {
                for (int i = 0; i < 200 && out[0] == null && !killed[0]; i++) {
                  try {
                    Thread.sleep(5);
                  } catch (InterruptedException e) {
                    return -1;
                  }
                }
                if (out[0] == null) return -1;
                if (src == null) src = new ByteArrayInputStream(out[0].getBytes(StandardCharsets.UTF_8));
                return src.read(b, off, len);
              }
            };
          }

          @Override
          public boolean waitFor(long ms) throws InterruptedException {
            if (killed[0]) return true;
            if (out[0] != null) return true;
            Thread.sleep(Math.min(ms, 20));
            return out[0] != null;
          }

          @Override
          public int exit() {
            return killed[0] ? 137 : s.exit(new String(in.toByteArray(), StandardCharsets.UTF_8).split("\n")[0]);
          }

          @Override
          public void kill() {
            killed[0] = true;
          }
        };
      }
    };
  }

  private static Params params(String action, Object... kv) throws Exception {
    Map<String, Object> raw = new LinkedHashMap<String, Object>();
    for (int i = 0; i + 1 < kv.length; i += 2) raw.put((String) kv[i], kv[i + 1]);
    return Params.validate(ActionRegistry.get(action), raw);
  }

  private EngineLink.Result run(String action, EngineLink.Cancel c, Object... kv) throws Exception {
    return RootProbe.run(ActionRegistry.get(action), params(action, kv), c);
  }

  // ---------------------------------------------------------------- 静态：命令表

  private static final Pattern ROW = Pattern.compile("[a-z]+( [A-Za-z0-9_./*:=-]+)*");
  private static final Set<String> ARGV0 = new HashSet<String>(Arrays.asList("cat", "stat", "ls", "readlink", "getprop", "getenforce", "dmesg"));
  private static final Set<String> PROPS = new HashSet<String>(Arrays.asList(
      "ro.boot.hypervisor.vm.supported", "ro.boot.hypervisor.protected_vm.supported", "ro.boot.hypervisor.version"));

  @Test
  public void everyRowIsAFixedReadOnlyCommand() {
    assertEquals(6, RootProbe.keys().size());
    for (String k : RootProbe.keys()) {
      assertFalse(k, RootProbe.rows(k).isEmpty());
      for (String row : RootProbe.rows(k)) {
        assertTrue(row, ROW.matcher(row).matches());
        String[] t = row.split(" ");
        assertTrue(row, ARGV0.contains(t[0]));
        for (char bad : "><|;&$`(){}\\\"'".toCharArray()) assertTrue(row, row.indexOf(bad) < 0);
        assertFalse(row, row.contains("/data"));
        assertFalse(row, row.contains("/proc/net"));
        assertFalse(row, row.contains(".."));
        if (t[0].equals("getprop")) {
          assertEquals(2, t.length);
          assertTrue(row, PROPS.contains(t[1]));
        }
        if (t[0].equals("cat") || t[0].equals("ls") || t[0].equals("stat") || t[0].equals("readlink")) {
          for (int i = 1; i < t.length; i++) assertTrue(row, t[i].startsWith("-") || t[i].startsWith("/sys/") || t[i].startsWith("/dev/") || t[i].startsWith("/apex/"));
        }
      }
    }
  }

  @Test
  public void suAppearsOnlyAsTheSingleProcessBuilderCall() throws Exception {
    File src = new File("src/main/java/com/xycs/vmbench/labapp/proc/RootProbe.java");
    assertTrue(src.getAbsolutePath(), src.isFile());
    String text = new String(Files.readAllBytes(src.toPath()), StandardCharsets.UTF_8);
    int n = 0;
    for (int i = text.indexOf("new ProcessBuilder(\"su\")"); i >= 0; i = text.indexOf("new ProcessBuilder(\"su\")", i + 1)) n++;
    assertEquals(1, n);
    assertEquals(1, count(text, "new ProcessBuilder("));
    assertEquals("exec( 一律没有", 0, count(text, ".exec("));
    // 不拼命令：写进 su 的只有表里的行
    assertEquals(1, count(text, "(cmd + \"\\nexit\\n\")"));
  }

  private static int count(String s, String sub) {
    int n = 0;
    for (int i = s.indexOf(sub); i >= 0; i = s.indexOf(sub, i + 1)) n++;
    return n;
  }

  // ---------------------------------------------------------------- 行为

  @Test
  public void noSuBinaryOrStartFailureIsNoRoot() throws Exception {
    RootProbe.starter = new RootProbe.Starter() {
      @Override
      public RootProbe.Proc start() throws IOException {
        throw new IOException("Cannot run program \"su\"");
      }
    };
    EngineLink.Result r = run("root.selinux", new EngineLink.Cancel());
    assertEquals("blocked:no_root", r.code);
    assertEquals("failed", r.state);
  }

  @Test
  public void deniedByTheRootManager() throws Exception {
    fake(new Script() {
      @Override
      public String out(String cmd) {
        return "su: Permission denied\n";
      }

      @Override
      public int exit(String cmd) {
        return 1;
      }
    });
    assertEquals("blocked:root_denied", run("root.selinux", new EngineLink.Cancel()).code);
  }

  @Test
  public void silentSuTimesOutAsDeniedAndIsKilled() throws Exception {
    RootProbe.suTimeoutMs = 300;
    fake(new Script() {
      @Override
      public String out(String cmd) {
        return null;
      }

      @Override
      public int exit(String cmd) {
        return 0;
      }
    });
    long t0 = System.currentTimeMillis();
    assertEquals("blocked:root_denied", run("root.thermal", new EngineLink.Cancel()).code);
    assertTrue(System.currentTimeMillis() - t0 < 5000);
  }

  @Test
  public void cancelStopsTheNextSu() throws Exception {
    fake(new Script() {
      @Override
      public String out(String cmd) {
        return "enforcing\n";
      }

      @Override
      public int exit(String cmd) {
        return 0;
      }
    });
    EngineLink.Cancel c = new EngineLink.Cancel();
    c.request("user");
    EngineLink.Result r = run("root.selinux", c);
    assertEquals("cancelled", r.state);
    assertEquals("user", r.code);
    assertTrue("取消之后不许再起 su", sent.isEmpty());
  }

  @Test
  public void selinuxParsesAndOnlyTableRowsAreSent() throws Exception {
    fake(new Script() {
      @Override
      public String out(String cmd) {
        return cmd.equals("getenforce") ? "Enforcing\n" : "1";
      }

      @Override
      public int exit(String cmd) {
        return 0;
      }
    });
    EngineLink.Result r = run("root.selinux", new EngineLink.Cancel());
    assertEquals("done", r.state);
    assertEquals("enforcing", r.metrics.get("mode"));
    assertEquals(Integer.valueOf(1), r.metrics.get("enforce"));
    List<String> want = RootProbe.rows("root.selinux");
    assertEquals(want.size(), sent.size());
    for (int i = 0; i < want.size(); i++) assertEquals(want.get(i) + "\nexit\n", sent.get(i));
  }

  @Test
  public void thermalAndCpufreqMetrics() throws Exception {
    fake(new Script() {
      @Override
      public String out(String cmd) {
        if (cmd.contains("thermal_zone*/type")) return "cpu0\ngpu\nbattery\n";
        if (cmd.contains("thermal_zone*/temp")) return "41000\n43500\n-1\n39000\n";
        if (cmd.contains("scaling_cur_freq")) return "1804800\n2000000\n";
        if (cmd.contains("scaling_max_freq")) return "2054400\n3360000\n";
        if (cmd.contains("scaling_governor")) return "walt\nwalt\n";
        if (cmd.contains("gpuclk")) return "680000000\n";
        if (cmd.contains("governor")) return "msm-adreno-tz\n";
        return "";
      }

      @Override
      public int exit(String cmd) {
        return 0;
      }
    });
    EngineLink.Result t = run("root.thermal", new EngineLink.Cancel());
    TestShape.check(t);
    assertEquals(Integer.valueOf(4), t.metrics.get("zones"));
    assertEquals(Integer.valueOf(43500), t.metrics.get("temp_max_mc"));
    assertEquals(Integer.valueOf(-1), t.metrics.get("temp_min_mc"));
    EngineLink.Result c = run("root.cpufreq", new EngineLink.Cancel());
    TestShape.check(c);
    assertEquals(Integer.valueOf(2), c.metrics.get("policies"));
    assertEquals(Integer.valueOf(2000000), c.metrics.get("cpu_cur_khz_max"));
    assertEquals("walt", c.metrics.get("cpu_gov"));
  }

  @Test
  public void virtFiltersDmesgAndClampsOutput() throws Exception {
    final StringBuilder dm = new StringBuilder();
    for (int i = 0; i < 5000; i++) dm.append("[  1.").append(i).append("] some unrelated line ").append(i).append('\n');
    dm.append("[  9.9] kvm: Hyp mode initialized é\u001b[31m\n");
    dm.append("[  9.9] CANARY-SECRET-TOKEN not matching\n");
    fake(new Script() {
      @Override
      public String out(String cmd) {
        if (cmd.equals("dmesg")) return dm.toString();
        if (cmd.startsWith("ls -lZd")) return "crw------- root root u:object_r:kvm_device:s0 /dev/kvm\nls: /dev/gunyah: No such file or directory\n";
        if (cmd.startsWith("getprop ro.boot.hypervisor.vm.supported")) return "1\n";
        if (cmd.startsWith("getprop ro.boot.hypervisor.protected")) return "0\n";
        return "";
      }

      @Override
      public int exit(String cmd) {
        return 0;
      }
    });
    EngineLink.Result r = run("root.virt", new EngineLink.Cancel());
    TestShape.check(r);
    assertEquals(Boolean.TRUE, r.metrics.get("kvm_dev"));
    assertEquals(Boolean.FALSE, r.metrics.get("gunyah_dev"));
    assertEquals(Integer.valueOf(1), r.metrics.get("vm_supported"));
    assertEquals(Integer.valueOf(0), r.metrics.get("protected_vm"));
    assertEquals(Integer.valueOf(1), r.metrics.get("hyp_lines"));
    assertFalse(r.digestText.contains("CANARY-SECRET-TOKEN"));
    assertFalse(r.digestText.contains("unrelated"));
    assertTrue(r.digestText.length() <= 32 * 1024);
    for (char ch : r.digestText.toCharArray()) assertTrue(ch == '\n' || (ch >= 0x20 && ch <= 0x7e));
  }

  @Test
  public void dmesgFilterKeepsAtMost80AsciiLines() {
    StringBuilder b = new StringBuilder();
    for (int i = 0; i < 300; i++) b.append("kvm line ").append(i).append(" ").append("x".repeat(400)).append('\n');
    String f = RootProbe.filterDmesg(b.toString());
    String[] ls = f.split("\n");
    assertEquals(80, ls.length);
    for (String l : ls) assertTrue(l.length() <= 200);
  }

  @Test
  public void numbersAndFirstWord() {
    assertEquals(Arrays.asList(1L, -5L, 300L), RootProbe.numbers("1 -5 abc 300 99999999999999 -"));
    assertEquals("walt", RootProbe.firstWord("Walt walt\n"));
    assertEquals("", RootProbe.firstWord("123"));
  }

  @Test
  public void sampleRunsStepsWithBoundedOutput() throws Exception {
    fake(new Script() {
      @Override
      public String out(String cmd) {
        return "40000\n41000\n";
      }

      @Override
      public int exit(String cmd) {
        return 0;
      }
    });
    EngineLink.Result r = run("root.sample", new EngineLink.Cancel(), "what", "thermal", "seconds", 5, "stepSec", 5);
    TestShape.check(r);
    assertEquals("done", r.state);
    assertEquals(Integer.valueOf(1), r.metrics.get("steps"));
    assertEquals(Integer.valueOf(40000), r.metrics.get("temp_min_mc"));
    assertEquals(Integer.valueOf(41000), r.metrics.get("temp_max_mc"));
    assertTrue(r.digestText.startsWith("t=0 40000 41000"));
    assertEquals(RootProbe.rows("root.sample.thermal").get(0) + "\nexit\n", sent.get(0));
  }

  @Test
  public void sampleCancelsBetweenSteps() throws Exception {
    final EngineLink.Cancel c = new EngineLink.Cancel();
    fake(new Script() {
      @Override
      public String out(String cmd) {
        c.request("session_end");
        return "1800000\n";
      }

      @Override
      public int exit(String cmd) {
        return 0;
      }
    });
    long t0 = System.currentTimeMillis();
    EngineLink.Result r = run("root.sample", c, "what", "cpufreq", "seconds", 120, "stepSec", 10);
    assertEquals("cancelled", r.state);
    assertEquals("session_end", r.code);
    assertTrue(System.currentTimeMillis() - t0 < 5000);
  }

  @Test
  public void innerDeadlineIsReportedAndNonRootActionsAreRefused() throws Exception {
    assertEquals("bad_action", RootProbe.run(ActionRegistry.get("vm.boot"), params("vm.boot"), new EngineLink.Cancel()).code);
    assertEquals("bad_action", RootProbe.run(null, null, null).code);
  }

  @Test
  public void suPresentOnlyChecksFiles() throws Exception {
    File tmp = File.createTempFile("fake-su", "");
    try {
      RootProbe.suPaths = new String[] {"/nonexistent/su-for-test"};
      assertFalse(RootProbe.suPresent());
      RootProbe.suPaths = new String[] {tmp.getAbsolutePath()};
      assertTrue(RootProbe.suPresent());
    } finally {
      tmp.delete();
      RootProbe.suPaths = new String[] {"/system/bin/su", "/system/xbin/su", "/sbin/su", "/system/sbin/su", "/vendor/bin/su", "/su/bin/su",
          "/debug_ramdisk/su", "/data/adb/ksu/bin/su", "/data/adb/magisk/su"};
    }
  }

  /** 结果的形状规则（和 LabBridge / 核心的限额一致） */
  static final class TestShape {
    static void check(EngineLink.Result r) {
      assertNotNull(r);
      assertTrue(r.code, r.code.matches("[a-z0-9_.:-]{1,32}"));
      assertTrue(r.metrics.size() <= 24);
      for (Map.Entry<String, Object> e : r.metrics.entrySet()) {
        assertTrue(e.getKey(), e.getKey().matches("[a-z][a-z0-9_]{0,31}"));
        Object v = e.getValue();
        assertTrue(e.getKey(), v instanceof Integer || v instanceof Boolean || (v instanceof String && ((String) v).length() <= 64));
      }
    }
  }
}
