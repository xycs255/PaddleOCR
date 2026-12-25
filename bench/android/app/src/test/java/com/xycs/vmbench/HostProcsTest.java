package com.xycs.vmbench;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** 宿主进程的 CPU 账：/proc 文字的解析、进程树、两次之间的差、排版；用临时目录冒充 /proc 走一遍扫描 */
public class HostProcsTest {
  private static final int VM = 100;
  @Rule public final TemporaryFolder dir = new TemporaryFolder();

  /** cu / cs：已收尸的孩子的用量；start：起来的时刻 */
  private static String stat(int pid, String comm, int ppid, long u, long s, long cu, long cs, int threads, long start) {
    return pid + " (" + comm + ") S " + ppid + " 1 1 0 -1 4194560 100 0 " + 10 * pid + " 0 " + u + " " + s + " " + cu + " " + cs + " 12 -8 " + threads + " 0 " + start + " 1000000 50 18446744073709551615\n";
  }

  private void put(String path, String text) throws IOException {
    File f = new File(dir.getRoot(), path);
    f.getParentFile().mkdirs();
    Files.write(f.toPath(), text.getBytes(StandardCharsets.UTF_8));
  }

  /** 一个进程；threads 是 {tid, 运行 ns, 等核 ns}，主线程也要写 */
  private void proc(int pid, String comm, int ppid, long u, long s, long cu, long cs, long start, String cores, String cpuset, long[]... threads) throws IOException {
    String p = "proc/" + pid + "/";
    put(p + "stat", stat(pid, comm, ppid, u, s, cu, cs, threads.length, start));
    put(p + "status", "Name:\t" + comm + "\nUid:\t10396\t10396\t10396\t10396\nVmSwap:\t   " + 1024 * pid + " kB\nCpus_allowed:\tff\nCpus_allowed_list:\t" + cores + "\n");
    put(p + "cgroup", "4:schedtune:/\n3:cpuset:" + cpuset + "\n1:memory:/x\n0::/uid_10396/pid_90\n");
    for (long[] t : threads) {
      if (t[0] == pid) put(p + "schedstat", t[1] + " " + t[2] + " 7\n");
      put(p + "task/" + t[0] + "/schedstat", t[1] + " " + t[2] + " 7\n");
      put(p + "task/" + t[0] + "/comm", "libkernel.so\n");
    }
  }

  private void rm(int pid) {
    File d = new File(dir.getRoot(), "proc/" + pid);
    assertTrue(del(d));
  }

  private static boolean del(File f) {
    File[] l = f.listFiles();
    if (l != null) for (File x : l) del(x);
    return f.delete();
  }

  /** 扫描线程用掉的 CPU（假的）：每问一次加 cpuStep 毫秒 */
  private long cpuMs, cpuStep;

  private HostProcs scanner() {
    HostProcs p = new HostProcs(new File(dir.getRoot(), "proc"), new File(dir.getRoot(), "cpu"), VM, () -> cpuMs += cpuStep);
    p.slackMs = 60_000;
    return p;
  }

  private static long s(double sec) {
    return (long) (sec * 1e9);
  }

  @Test public void parsesProcText() {
    HostProcs.Stat a = HostProcs.parseStat(stat(18941, "a) b (c", 100, 6020, 3010, 7, 8, 210, 555));
    assertEquals("a) b (c", a.comm);
    assertEquals(18941, a.pid);
    assertEquals(100, a.ppid);
    assertEquals(6020, a.user);
    assertEquals(3010, a.sys);
    assertEquals(7, a.childUser);
    assertEquals(8, a.childSys);
    assertEquals(210, a.threads);
    assertEquals(189410, a.majflt);
    assertEquals(555, a.start);
    for (String bad : new String[] {null, "", "12", "12 (x) S 1", "x (y) S 1 1 0 -1 4194560 100 0 0 0 1 2 3 4 12 -8 1 0 5 6 7", "12 (x)"}) assertNull(HostProcs.parseStat(bad));

    assertArrayEquals(new long[] {12, 34}, HostProcs.parseSchedstat("12 34 5\n"));
    for (String bad : new String[] {null, "", "0 0 0", "a b c", "12"}) assertNull(HostProcs.parseSchedstat(bad));

    String st = "Name:\tx\nCpus_allowed:\tff\nCpus_allowed_list:\t0-3,6\n";
    assertEquals("0-3,6", HostProcs.statusField(st, "Cpus_allowed_list"));
    assertEquals("0-3,6", HostProcs.statusField(st.trim(), "Cpus_allowed_list"));
    assertNull(HostProcs.statusField(st, "Uid"));
    assertNull(HostProcs.statusField(null, "Uid"));
  }

  @Test public void cgroupsAreComparedOnlyWhereSchedulingIsConcerned() {
    Map<String, String> vm = HostProcs.parseCgroup("5:cpu,cpuacct:/fg\n3:cpuset:/top-app\n1:memory:/a\n0::/uid_1/pid_2\n");
    assertEquals("/top-app", vm.get("cpuset"));
    assertEquals("", HostProcs.cgroupDiff(vm, HostProcs.parseCgroup("5:cpu,cpuacct:/fg\n3:cpuset:/top-app\n1:memory:/b\n0::/uid_1/pid_2\n")));
    assertEquals("，cpuset /background", HostProcs.cgroupDiff(vm, HostProcs.parseCgroup("3:cpuset:/background\n0::/uid_1/pid_2\n")));
    assertEquals("", HostProcs.cgroupDiff(vm, null));
    assertNull(HostProcs.parseCgroup(null));
  }

  @Test public void treeFollowsTheParentChainAndSurvivesLoops() {
    List<HostProcs.Stat> all = new ArrayList<>();
    for (int[] p : new int[][] {{1, 0}, {90, 1}, {VM, 90}, {101, VM}, {102, 101}, {200, 90}, {300, 301}, {301, 300}, {400, 9999}})
      all.add(HostProcs.parseStat(stat(p[0], "x", p[1], 1, 1, 0, 0, 1, 1)));
    assertEquals(new java.util.TreeSet<>(Arrays.asList(VM, 101, 102)), new java.util.TreeSet<>(HostProcs.tree(all, VM).keySet()));
    assertTrue(HostProcs.tree(all, 12345).isEmpty());
  }

  @Test public void frequenciesOfAlikeNeighboursShareAnEntry() {
    assertEquals("核0-1 1190/3532，核2 2200/2000（硬件 4320）",
        HostProcs.freqs(new long[] {1190000, 1190000, 2200000}, new long[] {3532000, 3532000, 2000000}, new long[] {3532000, 3532000, 4320000}));
    assertEquals("核0 ?/3532", HostProcs.freqs(new long[] {-1}, new long[] {-1}, new long[] {3532000}));
    assertEquals("读不到", HostProcs.freqs(new long[] {-1, -1}, new long[] {-1, -1}, new long[] {-1, -1}));
    assertEquals("读不到", HostProcs.freqs(new long[0], new long[0], new long[0]));
  }

  @Test public void scansTheWholeVmAndReportsTheDifference() throws Exception {
    // App（90）、网络程序（95）不算虚拟机的
    proc(90, "app", 1, 9000, 9000, 0, 0, 1, "0-7", "/top-app", new long[] {90, s(1), 0});
    proc(95, "vmnet", 90, 9000, 9000, 0, 0, 2, "0-7", "/top-app", new long[] {95, s(1), 0});
    proc(VM, "libkernel.so", 90, 500, 100, 200, 100, 10, "0-7", "/top-app", new long[] {VM, s(5), s(0.5)}, new long[] {110, s(1), 0});
    proc(101, "libkernel.so", VM, 300, 100, 0, 0, 20, "0-7", "/top-app", new long[] {101, s(4), s(1)});
    proc(102, "libkernel.so", VM, 1000, 1000, 0, 0, 30, "0-3", "/background",
        new long[] {102, s(2), s(1)}, new long[] {120, s(15), s(4)}, new long[] {121, s(3), s(0.1)});
    for (int c = 0; c < 2; c++) {
      put("cpu/cpu" + c + "/cpufreq/scaling_cur_freq", "1190000\n");
      put("cpu/cpu" + c + "/cpufreq/scaling_max_freq", "3532000\n");
      put("cpu/cpu" + c + "/cpufreq/cpuinfo_max_freq", "3532000\n");
    }
    HostProcs p = scanner();
    String a = p.scan(20);
    // 第一次：从开机算起。用户 5+3+10+2（已退出的）= 20，系统 1+1+10+1 = 13
    has(a, "全部进程 0–20 秒：3 个，6 个线程；CPU 33.0 秒（用户 20.0，系统 13.0），平均占 1.7 个核；等核 6.6 秒；其中退出了的进程 3.0 秒；虚拟机进程的 cpuset /top-app");
    has(a, "1) 102 用户 10.0 系统 10.0 等核 5.1，3 线程，允许的核 0-3，cpuset /background，读盘缺页 1020 次，换出 102 MB\n");
    has(a, "2) 100（虚拟机主进程） 用户 5.0 系统 1.0 等核 0.5，2 线程，允许的核 0-7\n");
    has(a, "102 最忙的线程：120 libkernel.so 15.0 等核 4.0；121 libkernel.so 3.0 等核 0.1；102 libkernel.so 2.0 等核 1.0\n");
    has(a, "    第二忙的 100 的线程：100 libkernel.so 5.0 等核 0.5；110 libkernel.so 1.0 等核 0.0\n");
    has(a, "核频 MHz 此刻/上限：核0-1 1190/3532");
    assertFalse(a, a.contains("vmnet") || a.contains(" 95 ") || a.contains(" 90 "));

    // 20 秒以后：101 退出（总共用了 6 秒，其中 4 秒上次算过），102 又用了 12 + 6，103 新来（等核读不到）
    proc(VM, "libkernel.so", 90, 510, 100, 650, 250, 10, "0-7", "/top-app", new long[] {VM, s(5.1), s(0.5)}, new long[] {110, s(1), 0});
    rm(101);
    proc(102, "libkernel.so", VM, 2200, 1600, 0, 0, 30, "0-7", "/top-app",
        new long[] {102, s(2), s(1)}, new long[] {120, s(16), s(4)}, new long[] {122, s(17), s(9)});
    proc(103, "libkernel.so", VM, 100, 0, 0, 0, 40, "0-7", "/top-app");
    String b = p.scan(40);
    has(b, "全部进程 20–40 秒：3 个，5 个线程；CPU 21.1 秒（用户 14.6，系统 6.5），平均占 1.1 个核；等核 9.0 秒；其中退出了的进程 2.0 秒");
    has(b, "1) 102 用户 12.0 系统 6.0 等核 9.0，3 线程，允许的核 0-7，读盘缺页 0 次，换出 102 MB\n");
    has(b, "2) 103 用户 1.0 系统 0.0 等核 读不到");
    has(b, "102 最忙的线程：122 libkernel.so 17.0 等核 9.0；120 libkernel.so 1.0 等核 0.0");

    // 换了最忙的进程：它上次就在，但线程上次没读到，写明是从进程起累计的，不混进总数
    proc(103, "libkernel.so", VM, 2100, 0, 0, 0, 40, "0-7", "/top-app", new long[] {103, s(21), s(8)});
    proc(102, "libkernel.so", VM, 2300, 1600, 0, 0, 30, "0-7", "/top-app",
        new long[] {102, s(2), s(1)}, new long[] {120, s(16.5), s(4)}, new long[] {122, s(17.5), s(9)});
    String c = p.scan(60);
    has(c, "1) 103 用户 20.0 系统 0.0 等核 8.0（从进程起），1 线程");
    has(c, "103 最忙的线程（从进程起累计）：103 libkernel.so 21.0 等核 8.0");
    has(c, "第二忙的 102 的线程：120 libkernel.so 0.5");
    // 第二忙的线程上次也留着：换它最忙时就是这一段的数
    proc(102, "libkernel.so", VM, 4300, 1600, 0, 0, 30, "0-7", "/top-app",
        new long[] {102, s(2), s(1)}, new long[] {120, s(36.5), s(5)}, new long[] {122, s(17.5), s(9)});
    has(p.scan(80), "102 最忙的线程：120 libkernel.so 20.0 等核 1.0；");
  }

  /** 读进程的那一会儿里有进程退出：它一辈子的用量不能这次少算、下次又多算 */
  @Test public void exitsDuringTheScanAreCountedOnce() throws Exception {
    proc(VM, "k", 1, 100, 0, 0, 0, 10, "0-7", "/", new long[] {VM, 1, 0});
    proc(101, "k", VM, 5000, 0, 0, 0, 20, "0-7", "/", new long[] {101, 1, 0});
    proc(102, "k", VM, 3000, 0, 0, 0, 21, "0-7", "/", new long[] {102, 1, 0});
    final Runnable[] after = new Runnable[1];
    final int[] fail = {0};
    HostProcs p = new HostProcs(new File(dir.getRoot(), "proc"), new File(dir.getRoot(), "cpu"), VM, () -> 0) {
      @Override String read(String path) {
        if (path.endsWith("/102/stat") && fail[0] > 0) {
          fail[0]--;
          return null;
        }
        String r = super.read(path);
        if (path.endsWith("/101/stat") && after[0] != null) {
          Runnable x = after[0];
          after[0] = null;
          x.run();
        }
        return r;
      }
    };
    p.slackMs = 60_000;
    p.scan(20);
    // 刚读完 101 的 stat 它就退出、被收尸了，又多用了 1 秒；102 第一次没读到
    fail[0] = 1;
    after[0] = () -> {
      try {
        rm(101);
        proc(VM, "k", 1, 100, 0, 5100, 0, 10, "0-7", "/", new long[] {VM, 1, 0});
      } catch (IOException e) {
        throw new AssertionError(e);
      }
    };
    String a = p.scan(40);
    has(a, "全部进程 20–40 秒：2 个，2 个线程；CPU 1.0 秒（用户 1.0，系统 0.0）");
    has(a, "其中退出了的进程 1.0 秒");
    has(p.scan(60), "全部进程 40–60 秒：2 个，2 个线程；CPU 0.0 秒");
  }

  /** 「M0 基准」空着的那一段：以前就用了很多 CPU 的进程中途退出，只算它这一段的；起了又退的也算；对不上账就没有数 */
  @Test public void lapCountsWhatExitedInBetween() throws Exception {
    long[] t = {VM, 1, 0};
    proc(VM, "k", 1, 100, 50, 0, 0, 10, "0-7", "/", t);
    proc(101, "k", VM, 300, 0, 0, 0, 20, "0-7", "/", t);  // 开机到现在用了 3 秒
    proc(102, "k", VM, 1000, 0, 0, 0, 21, "0-7", "/", t);
    HostProcs p = scanner();
    assertEquals(-1, p.lap(), 0);
    // 101 又用了 0.2 秒后退出；103 起了又退，用了 0.3 秒；102 用了 0.4 秒；主进程用了 0.1 秒
    rm(101);
    proc(VM, "k", 1, 105, 55, 350, 0, 10, "0-7", "/", t);
    proc(102, "k", VM, 1030, 10, 0, 0, 21, "0-7", "/", t);
    assertEquals("活着的加起来相减是 -2.5 秒", 1.0, p.lap(), 1e-9);
    assertEquals(0.0, p.lap(), 0);
    // 主进程换了人、没了
    proc(VM, "k", 1, 5, 5, 0, 0, 999, "0-7", "/", t);
    assertEquals(-1, p.lap(), 0);
    rm(VM);
    assertEquals(-1, p.lap(), 0);
    assertEquals(-1, new HostProcs(0, () -> 0).lap(), 0);
    // 每读一次都又有人退出：没有数，也不会一直读下去
    final long[] cu = {0};
    final int[] n = {0};
    HostProcs busy = new HostProcs(new File(dir.getRoot(), "proc"), new File(dir.getRoot(), "cpu"), VM, () -> 0) {
      @Override String read(String path) {
        n[0]++;
        return path.endsWith("/100/stat") ? stat(VM, "k", 1, 100, 0, cu[0]++, 0, 1, 10) : super.read(path);
      }
    };
    put("proc/100/stat", "");
    busy.slackMs = 60_000;
    assertEquals(-1, busy.lap(), 0);
    assertEquals(-1, busy.lap(), 0);
    assertTrue("" + n[0], n[0] < 100);
  }

  /** 核对退出的进程也受时限管：每次读虚拟机进程都又有人退出，也不会没完没了地读 */
  @Test public void checkingForExitsIsBounded() throws Exception {
    proc(VM, "k", 1, 100, 0, 0, 0, 10, "0-7", "/", new long[] {VM, 1, 0});
    for (int i = 1; i < 30; i++) proc(VM + i, "k", VM, 100 * i, 0, 0, 0, 10, "0-7", "/", new long[] {VM + i, 5, 5});
    final int[] n = {0, 0};  // 读 stat 几次；核对时每读一次用掉多少 CPU
    final long[] t = {0, 0};  // 用掉的 CPU；cutime，每读一次都涨
    HostProcs p = new HostProcs(new File(dir.getRoot(), "proc"), new File(dir.getRoot(), "cpu"), VM, () -> t[0]) {
      @Override String read(String path) {
        if (!path.endsWith("/stat")) return super.read(path);
        if (++n[0] > 30) t[0] += n[1];
        return path.endsWith("/100/stat") ? stat(VM, "k", 1, 100, 0, t[1]++, 0, 1, 10) : super.read(path);
      }
    };
    p.slackMs = 60_000;
    String a = p.scan(20);
    has(a, "全部进程 0–20 秒：30 个");
    has(a, "来不及核对");
    assertEquals("读一遍，核对三遍，最后再看一眼", 30 + 3 * 30 + 1, n[0]);
    // 核对的时候 CPU 到了时限：马上停，这一次照样有结果
    n[0] = 0;
    n[1] = 20_000;
    a = p.scan(40);
    has(a, "全部进程 20–40 秒：30 个");
    has(a, "来不及核对");
    assertEquals(30 + 4, n[0]);
  }

  /** 时限看扫描自己用掉的 CPU：墙上的时间长一点（手机忙，扫描线程没轮到核）照样扫完 */
  @Test public void theLimitsAreCpuTime() throws Exception {
    proc(VM, "k", 1, 100, 0, 0, 0, 10, "0-7", "/", new long[] {VM, 1, 0});
    for (int i = 1; i < 30; i++) proc(VM + i, "k", VM, 100 * i, 0, 0, 0, 10, "0-7", "/", new long[] {VM + i, 5, 5});
    HostProcs slow = new HostProcs(new File(dir.getRoot(), "proc"), new File(dir.getRoot(), "cpu"), VM, () -> 7) {
      @Override String read(String path) {
        if (path.endsWith("/stat")) try {
          Thread.sleep(5);  // 30 个进程 150 毫秒以上
        } catch (InterruptedException ignored) {
        }
        return super.read(path);
      }
    };
    slow.slackMs = 5_000;  // 只放宽墙上的
    String a = slow.scan(20);
    has(a, "全部进程 0–20 秒：30 个");
    has(a, "扫描用了 CPU 0 ms，一共 ");
    // CPU 真用多了：每看一次加 10 毫秒
    cpuStep = 10;
    HostProcs busy = scanner();
    busy.slackMs = 0;
    has(busy.scan(20), "读得太慢，这次没扫完（CPU ");
  }

  @Test public void pidTakenByAnotherProcessCountsFromItsStart() throws Exception {
    proc(VM, "k", 1, 0, 0, 0, 0, 10, "0-7", "/", new long[] {VM, 1, 0});
    proc(101, "k", VM, 5000, 0, 0, 0, 20, "0-7", "/", new long[] {101, s(50), 0});
    HostProcs p = scanner();
    p.scan(20);
    proc(101, "k", VM, 5100, 0, 0, 0, 99, "0-7", "/", new long[] {101, s(51), 0});
    has(p.scan(40), "1) 101 用户 51.0");
  }

  @Test public void orphansAreFoundByNameAndUid() throws Exception {
    proc(VM, "k", 90, 100, 0, 0, 0, 10, "0-7", "/", new long[] {VM, 1, 0});
    proc(50, "k", 1, 700, 0, 0, 0, 5, "0-7", "/", new long[] {50, 1, 0});
    proc(51, "other", 1, 900, 0, 0, 0, 5, "0-7", "/", new long[] {51, 1, 0});
    String a = scanner().scan(20);
    has(a, "2 个，2 个线程；CPU 8.0 秒");
    has(a, "；1 个是孤儿（父进程是 1）");
    has(a, "1) 50（孤儿） 用户 7.0");
  }

  @Test public void whatCannotBeReadIsSaidNotThrown() throws Exception {
    has(scanner().scan(20), "全部进程：读不到（列不出 /proc）");
    has(new HostProcs(0, () -> 0).scan(20), "不知道虚拟机进程的 pid");
    put("proc/self/stat", "x");
    has(scanner().scan(20), "全部进程：读不到虚拟机进程（100）");
    put("proc/100/stat", stat(VM, "k", 1, 100, 200, 0, 0, 3, 10));  // 只有 stat 能读
    String a = scanner().scan(20);
    has(a, "全部进程 0–20 秒：1 个，3 个线程；CPU 3.0 秒（用户 1.0，系统 2.0），平均占 0.2 个核；等核 读不到 秒；虚拟机进程的 cpuset 读不到");
    has(a, "1) 100（虚拟机主进程） 用户 1.0 系统 2.0 等核 读不到，3 线程，允许的核 读不到，读盘缺页 1000 次，换出 读不到\n");
    has(a, "100 最忙的线程：读不到\n");
    has(a, "核频 MHz 此刻/上限：读不到");
    // 没有 schedstat：线程的 CPU 用 stat 的
    put("proc/100/task/100/stat", stat(VM, "k", 1, 100, 200, 0, 0, 3, 10));
    has(scanner().scan(20), "100 最忙的线程：100 ? 3.0 等核 读不到\n");
  }

  /** 100 个进程、600 个线程：字数有上限；时间打出来看（电脑的临时目录，不当判据，只防失控） */
  @Test public void oneScanIsBounded() throws Exception {
    long[][] main = new long[300][];
    for (int i = 0; i < main.length; i++) main[i] = new long[] {i == 0 ? VM + 1 : 5000 + i, s(i + 1), s(i)};
    proc(VM, "k", 1, 100, 0, 0, 0, 10, "0-7", "/", new long[] {VM, 1, 0});
    proc(VM + 1, "k", VM, 99999, 99999, 0, 0, 11, "0-7", "/", main);
    for (int i = 2; i < 100; i++) proc(VM + i, "k", VM, i, i, 0, 0, 10 + i, "0-7", "/", new long[] {VM + i, 1, 0}, new long[] {9000 + i, 1, 0}, new long[] {9500 + i, 1, 0});
    HostProcs p = scanner();
    // 时限到了也有结果，写明没读完
    p.slackMs = -1_000;
    has(p.scan(1), "读得太慢，这次没扫完");
    p.slackMs = 60_000;
    for (int i = 1; i <= 5; i++) {
      String a = p.scan(20 * i);
      assertTrue(a, a.length() < 1200);
      System.out.println(a.substring(a.indexOf("扫描用了"), a.indexOf('\n')) + "，" + a.length() + " 字");
    }
  }

  @Test public void scansComeAt20And40SecondsAndThenWithEveryMinute() {
    assertFalse(HostWatch.scanDue(19.9, 0, false));
    assertTrue(HostWatch.scanDue(20.1, 0, false));
    assertFalse(HostWatch.scanDue(21.1, 20.1, false));
    assertTrue(HostWatch.scanDue(40.2, 20.1, false));
    assertFalse(HostWatch.scanDue(59, 40.2, false));
    assertTrue(HostWatch.scanDue(60.2, 40.2, true));
    // 被冻住过、错过了 20 秒：补一次，不连着扫两次
    assertTrue(HostWatch.scanDue(55, 0, false));
    assertFalse(HostWatch.scanDue(56, 55, false));
  }

  /** 每次扫描在完整日志里都有；内存里的满了丢中间的，但总数对 */
  @Test public void scansAreCountedAndLogged() {
    int before = HostWatch.scanTotal();
    for (int i = 0; i < 20; i++) HostWatch.addScan("host " + i);
    assertEquals(before + 20, HostWatch.scanTotal());
    assertEquals(14, HostWatch.procScans().size());
    assertEquals("[  20.1] 宿主扫描：a\n[  20.1] 宿主扫描：    1) b", LogDigest.scanLog(20.1, "a\n    1) b"));
    has(HostProcs.LEGEND, "用户 = 客户机程序 + 客户机内核");
  }

  private static void has(String all, String part) {
    assertTrue("要有「" + part + "」，实际：\n" + all, all.contains(part));
  }
}
