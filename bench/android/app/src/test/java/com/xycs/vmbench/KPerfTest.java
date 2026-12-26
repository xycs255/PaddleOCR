package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import org.junit.Test;

/** 性能探针的结果怎么看：每一项的门槛、没测成的原因、摘要放不放得下。数是编的，格式和 kperf.c 真跑出来的一样 */
public class KPerfTest {
  static final String HEAD = "run v=1 app=0.1.160 at=1700000000000 kind=all state=0 few=0 thermal=0 saver=0 headroom=0.50 charging=0 batt_c=33.0\n"
      + "env ver=1 arch=aarch64 kernel=6.6.50 cpus=0-7 hw_mhz=3532/4320 cpuset=/top-app nice=-8 avail_mb=6000 page=4096 quick=0\n";
  static final String E7 = "e7 begin limit_s=6\ne7 app_up_s=3 avail_mb=6000 thp=always_[madvise]_never shmem=always_[never]\n"
      + "e7 kind=memfd done=2 tried=12 errno=0 avg_ms=2.05 max_ms=3.65 mapped_huge_kb=4096 bad=0\ne7 kind=anon done=12 tried=12 errno=0 avg_ms=0.84 max_ms=2.27 mapped_huge_kb=24576 bad=0\ne7 end=ok ms=121\n";
  static final String E5 = "e5 begin limit_s=15\ne5 cpus=0-5 hw=3532 base=2400 cap_min=2400 cap_med=2400 cap_max=2400 cur_med=2400 above=0% full=0% real_first=2399 real_last=2398 gops=2.4\n"
      + "e5 cpus=6-7 hw=4320 base=2438 cap_min=2438 cap_med=2841 cap_max=2841 cur_med=2841 above=62% full=0% real_first=2840 real_last=2438 gops=2.8\ne5 end=ok ms=11000\n";
  static final String E9 = "e9 begin limit_s=6\ne9 cgroup cpu=/top-app uclamp_min=?13 uclamp_max=?13\ne9 load=8 samples=240 size=56 util_min_max=0 util_max_min=1024 below1024=0 nice=-8 err=0\ne9 end=ok ms=3000\n";
  static final String HINT = "hint begin limit_s=10\nhint session=ok api=36 rate_ns=16666666\nhint work_ratio=1.003\nhint cpus=0-5 hw=3532 before_max=2400 with_max=2400 with_min=2400 raised=0%\n"
      + "hint cpus=6-7 hw=4320 before_max=2438 with_max=2438 with_min=2438 raised=0%\nhint other_process=SecurityException\nhint end=ok ms=10600\n";
  static final String E4 = "e4 begin limit_s=40\ne4 setup vcpus=8 procs=48 work_us=20 cpus=8\n" + place("now", 0, 90, 600) + place("short", 0, 60, 500) + place("nospin", 0, 58, 500) + place("here", 0, 20, 120)
      + place("table", 0, 22, 130) + place("now", 2, 129, 3000) + place("short", 2, 72, 2500) + place("nospin", 2, 70, 2400) + place("here", 2, 33, 800) + place("table", 2, 40, 900) + "e4 end=ok ms=21000\n";
  static final String E3 = "e3 begin limit_s=35\ne3 uffd open_err=0 use_err=0 features=0x1ffff ioctls=0x1bc\ne3 check cont=1 dontneed_refault=1 hole_caught=1 minor_only_hole_silent=1\n"
      + mode("base", 6000, 0.44, 0.5) + mode("warm32", 500, 2, 2.1) + mode("uf", 3000, 1, 1.1) + mode("block32", 1100, 0.9, 1) + mode("hole16", 1800, 1, 1.1) + mode("hole16p", 1600, 1, 1.1) + mode("hole32", 1700, 1, 1.1)
      + mode("hole32p", 1500, 1, 1.1) + mode("uz16", 1000, 1.5, 1.6) + mode("r35uz", 2700, 0.6, 0.7) + mode("r35hole16", 2970, 0.8, 0.9) + mode("anon", 1500, 2.5, 3.3)
      + "e3 mremap2m base_us=300 uf_us=9 anon_us=10 base_over_anon=30 uf_err=0 data_ok=1\ne3 punch procs=1 page_ns=1500 page16_ns=460 fill_ns=900 err=0\ne3 punch procs=129 page_ns=8700 page16_ns=940 fill_ns=900 err=0\ne3 end=ok ms=9000\n";
  static final String E2 = "e2 begin limit_s=25\ne2 file mb=512 write_mb_s=1500 fsync_err=0\ne2 map private_rx=0 shared_rx=0 mprotect_rx=0\ne2 exec=private run=ok\ne2 exec=shared run=ok\n"
      + "e2 touch thr=1 pages=45000 scatter_ns=6000 direct_ns=100 ratio=60.0 scatter_mpps=0.16 direct_mpps=10 bad=0\ne2 cold=normal n=400 avg_us=247 p50_us=206 p90_us=312 p99_us=1776 max_us=1900\ne2 end=ok ms=6000\n";
  static final String E6 = "e6 begin limit_s=20\ne6 procs=4 own_mmap_ns=1329 one_mmap_ns=2700 own_touch_ns=1 one_touch_ns=1 own_unmap_ns=1000 one_unmap_ns=1100 own_clone_us=900 one_clone_us=900 mmap_ratio=2.03 unmap_ratio=1.10 clone_ratio=1.00 err=0\ne6 end=ok ms=6000\n";
  static final String E8 = "e8 begin limit_s=15\ne8 pair on=fast old_ns=33.8 inl_ns=22.1 inl_rel_ns=21.1 inl_lse_ns=16.6\ne8 end=ok ms=6000\n";
  static final String END = "done all ms=90000\nrun_end why=done away=0 thermal=1 saver=0 ms=95000\n";

  static String place(String p, int load, double avg, double p99) {
    return "e4 place=" + p + " load=" + load + " n=30000 per_s=100000 avg_us=" + avg + " p50_us=10 p90_us=100 p99_us=" + p99 + " max_us=9000 over200=1% same_cpu=100% sets="
        + (p.equals("here") ? 3000 : p.equals("table") ? 900 : 0) + " miss=0 aff_err=0 aff_us=2.0 idle_late_us=60\n";
  }

  static String mode(String m, int ns, double m4, double m8) {
    return "e3 mode=" + m + " ns1=" + ns + " ns4=" + ns * 2 + " ns8=" + ns * 3 + " mpps1=0.5 mpps2=0.8 mpps4=" + m4 + " mpps8=" + m8 + "\n";
  }

  /** 每行前面补上 kperf-probe: */
  static String pre(String s) {
    return s.replaceAll("(?m)^(?=.)", KPerf.PRE);
  }

  static String all() {
    return pre(HEAD + E7 + E5 + E9 + HINT + E4 + E3 + E2 + E6 + E8 + END);
  }

  private static KPerf.Item item(String exp, String body) {
    KPerf.Report r = KPerf.Report.parse(pre(HEAD + body));
    for (KPerf.Item i : r.items()) if (i.exp.equals(exp)) return i;
    throw new AssertionError("没有 " + exp);
  }

  private static void is(String exp, String body, int state, String part) {
    KPerf.Item i = item(exp, body);
    assertEquals(i.text(), state, i.state);
    assertTrue(i.text(), i.text().contains(part));
    assertFalse(i.text(), i.text().contains("NaN") || i.text().contains("?"));
  }

  @Test public void aGoodRun() {
    KPerf.Report r = KPerf.Report.parse(all());
    assertTrue(r.whole() && r.useful());
    assertEquals("0.1.160", r.app);
    assertEquals(1700000000000L, r.time);
    assertEquals(9, r.items().size());
    assertEquals("过 7 项，没过 2 项", r.summary());
    assertEquals("平时，手机发热（1 级）", r.env());
    assertFalse(r.full(), r.full().contains("NaN"));
    assertTrue(r.full(), r.full().contains("\n过 E4 在同一个核上换人：有别的程序抢核时，交接一次平均：现在 129 微秒，只是不转 70 微秒，就地绑核 33 微秒（要比现在少一半，还要比只是不转再少四分之一）；一百次里最慢的 3000 微秒 → 800 微秒（不能更慢）；没人抢时现在 90 微秒，就地绑核 20 微秒\n"));
    assertEquals("平时：核 0-5 上限 2400（硬件 3532），实际 2399 → 2398 MHz；核 6-7 上限 2841（硬件 4320），实际 2840 → 2438 MHz", r.capLine());
  }

  @Test public void theGates() {
    is("e2", E2, KPerf.YES, "快 60 倍");
    is("e2", E2.replace("ratio=60.0", "ratio=2.9"), KPerf.NO, "快 2.9 倍（要 3 倍）");
    is("e2", E2.replace("private_rx=0", "private_rx=13"), KPerf.NO, "不许，EACCES");
    is("e2", E2.replace("exec=private run=ok", "exec=private run=signal sig=11"), KPerf.NO, "跳进去执行不行（signal 11）");
    is("e3", E3, KPerf.YES, "窗口比整簇授权：连续写快 1.6 倍，零散写快 1.1 倍");
    is("e3", E3, KPerf.YES, "每页 1.5 微秒，v160 现在 0.5 微秒（旧页重用）到 1.1 微秒（现要），全交给手机 1.5 微秒；还一页给手机 1.5 微秒，129 个进程映着时 8.7 微秒");
    is("e3", E3.replace(mode("uz16", 1000, 1.5, 1.6), mode("uz16", 1200, 1.5, 1.6)), KPerf.NO, "先做整簇授权，窗口不做");
    is("e3", E3.replace(mode("r35uz", 2700, 0.6, 0.7), mode("r35uz", 3300, 0.6, 0.7)), KPerf.NO, "零散写快 0.9 倍");
    is("e3", E3.replace(mode("uz16", 1000, 1.5, 1.6), mode("uz16", 1000, 1.5, 1.4)), KPerf.NO, "线程多了反而少");
    is("e3", E3.replace("hole_caught=1", "hole_caught=0"), KPerf.NO, "对不上，用整簇授权");
    is("e3", E3.replace("use_err=0", "use_err=1").replaceAll("e3 (check|mode=(uf|uz16|r35uz)) .*\n", ""), KPerf.NO, "用不了（不许，EPERM），用整簇授权；整簇授权一次 32 页");
    is("e3", E3.replace(mode("block32", 1100, 0.9, 1), ""), KPerf.NONE, "没有得到结果");
    String here = place("here", 2, 33, 800), table = place("table", 2, 40, 900);
    is("e4", E4, KPerf.YES, "33 微秒");
    is("e4", E4.replace(here, place("here", 2, 33, 3100)).replace(table, ""), KPerf.NO, "3100 微秒");
    is("e4", E4.replace(here, place("here", 2, 70, 800)), KPerf.YES, "固定表绑核 40 微秒");
    is("e4", E4.replace(here, place("here", 2, 60, 800)).replace(table, ""), KPerf.NO, "好处多半来自不转，先把 cohost_park_us 改成 0 试");
    is("e4", E4.replace(here, place("here", 2, 80, 800)).replace(table, ""), KPerf.NO, "80 微秒");
    is("e4", E4.replace(here, here.replace("sets=3000", "sets=32")), KPerf.NONE, "几乎没有改过绑核（32 次）");
    is("e4", E4.replace(here, here.replace("aff_err=0", "aff_err=1")), KPerf.NO, "绑核");
    is("e5", E5, KPerf.YES, "最多占 62%");
    is("e5", E5.replace("above=62%", "above=49%"), KPerf.NO, "最多占 49%");
    is("e5", "e5 begin limit_s=15\ne5 cpus=0-3 hw=0 cap_err=13 real_first=2996 real_last=2996 gops=2.93\ne5 end=ok ms=531\n", KPerf.NONE, "读不到核频上限；核 0-3 实际 2996 → 2996 MHz");
    is("hint", HINT, KPerf.NO, "别的进程的线程不收，虚拟机的线程用不上它");
    is("hint", HINT.replace("with_min=2438 raised=0%", "with_min=2438 raised=80%"), KPerf.YES, "占 80%");
    is("hint", "hint begin limit_s=10\nhint session=refused api=36 rate_ns=-1\nhint end=ok ms=5\n", KPerf.NO, "不给建");
    is("e6", E6, KPerf.YES, "映射慢 2.0 倍");
    is("e6", E6.replace("mmap_ratio=2.03", "mmap_ratio=1.40"), KPerf.NO, "映射慢 1.4 倍");
    is("e7", E7, KPerf.YES, "App 开了 3 秒时 2/12");
    is("e7", E7.replace("memfd done=2 tried=12 errno=0", "memfd done=0 tried=12 errno=22"), KPerf.NO, "不支持，EINVAL");
    is("e8", E8, KPerf.YES, "内联省 11.7（要 10），值得，换释放写省 1.0（要 3），换 LSE 省 4.5（要 3），值得");
    is("e8", E8.replace("inl_ns=22.1", "inl_ns=30").replace("inl_rel_ns=21.1", "inl_rel_ns=29").replace("inl_lse_ns=16.6", "inl_lse_ns=28"), KPerf.NO, "内联省 3.8");
    is("e9", E9, KPerf.NO, "整组的限制");
    is("e9", E9.replace("util_max_min=1024 below1024=0", "util_max_min=512 below1024=80"), KPerf.YES, "最低 512");
    is("e9", "e9 load=8 samples=16 uclamp=none\ne9 end=ok ms=1\n", KPerf.NONE, "没有这个功能");
    is("e9vm", "e9vm secs=300 rounds=60 procs=4 threads=30 looked=900 util_max_min=1024 util_min_max=0 below1024=0 low_rounds=0 err=0\n", KPerf.NO, "看了 300 秒");
    is("e9vm", "e9vm secs=300 rounds=60 procs=4 threads=30 looked=900 util_max_min=0 util_min_max=0 below1024=900 low_rounds=60 err=0 uclamp=none\n", KPerf.NONE, "没有这个功能");
    is("e9vm", "e9vm secs=5 rounds=2 procs=0 threads=0 looked=0 util_max_min=1024 util_min_max=0 below1024=0 low_rounds=0 err=0\n", KPerf.NONE, "没找到在忙的线程");
  }

  @Test public void whyThereIsNoResult() {
    is("e4", "e4 begin limit_s=40\ne4 end=timeout ms=40000\n", KPerf.NONE, "做得太久");
    is("e4", "e4 begin limit_s=40\n", KPerf.NONE, "做到一半停了");
    is("e4", "e4 skip reason=budget\n", KPerf.NONE, "时间不够");
    is("e6", "e6 begin limit_s=20\ne6 end=signal sig=11 ms=4\n", KPerf.NONE, "崩了（信号 11）");
    is("e3", "e3 begin limit_s=25\ne3 err=seccomp nr=282\ne3 end=seccomp ms=4\n", KPerf.NONE, "不让 App 用这个系统调用（282 号）");
    is("e2", "e2 begin limit_s=25\ne2 skip reason=space\ne2 end=ok ms=4\n", KPerf.NONE, "手机空间不够");
    is("hint", "hint begin limit_s=10\nhint err=SecurityException\nhint end=error ms=4\n", KPerf.NONE, "出错（SecurityException）");
    is("e8", "e8 begin limit_s=15\ne8 end=nofork ms=0\n", KPerf.NONE, "不让再开进程");
    is("e3", "e3 begin limit_s=35\ne3 xwrite err=0 page_ns=600\ne3 end=ok ms=4\n", KPerf.NONE, "没有得到结果");
    is("e4", "e4 begin limit_s=40\ne4 err=fork errno=11\ne4 end=ok ms=4\n", KPerf.NONE, "出错（fork 错误号 11）");
  }

  @Test public void halfRunsAndRubbish() {
    KPerf.Report r = KPerf.Report.parse(pre(HEAD + E7) + "别的程序的输出\nkperf-probe: \nkperf-probe: e4 beg");
    assertFalse(r.whole());
    assertTrue(r.useful());
    assertEquals("平时，没跑完，App 中途没了", r.env());
    assertFalse("一项都没做完", KPerf.Report.parse(pre(HEAD + "e7 begin limit_s=6\n")).useful());
    assertTrue(KPerf.Report.parse(pre("run app=1 at=x state=9 few=1\nrun_end why=cancel away=1\n")).env().endsWith("子进程限制没停用，换人只用 24 个进程测，中途离开过，核频和换人可能不准，中途停了"));
    assertTrue(KPerf.Report.parse("").lines.isEmpty());
    assertNull(KPerf.Report.parse("").capLine());
    assertNull(KPerf.Report.load(new java.io.File("/没有这个")));
  }

  @Test public void theDigestPart() {
    assertEquals("", KPerf.section(null, Collections.emptyList(), null, 6000));
    KPerf.Report a = KPerf.Report.parse(all()), cap = KPerf.Report.parse(pre(HEAD.replace("state=0", "state=1") + E5 + E9 + END));
    String s = KPerf.section(a, Collections.singletonList(cap), null, 100_000);
    assertTrue(s, s.startsWith("==性能探针==\nApp 0.1.160，平时"));
    assertTrue(s, s.contains("App 0.1.160，高性能模式"));
    assertFalse("开始、正常结束的行不占地方", s.contains(" begin ") || s.contains("end=ok"));
    assertTrue(s, s.contains("\nkperf-probe: e4 place=here load=2 "));
    assertFalse(s.contains("还有"));
    for (int max : new int[] {2500, 4000, 6000}) {
      s = KPerf.section(a, Arrays.asList(cap, cap), null, max);
      assertTrue(max + " → " + s.length(), s.length() <= max || max == 2500);
      assertTrue("结论总是在", s.contains("过 E4") && s.contains("过 E3") && s.contains("没过 HINT 性能提示"));
      assertTrue(s, s.contains("行原始数字，在性能探针那一页点「复制」）"));
    }
    assertNotNull(a.line("e4", "place", "now"));
  }
}
