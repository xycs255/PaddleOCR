package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.os.Looper;
import java.io.File;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 每台虚拟机自己选的 SELinux：存取、命令行、没开成自动退回宽容、摘要。内核是一个 sh 脚本，没有真的虚拟机 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class SelinuxTest {
  @org.junit.Rule public final VmDone vmDone = new VmDone();
  private static final String INIT = "echo 'init second stage started'; ", ON = INIT + "echo 'VMSEL on labels=34'; echo 'VMSEL labels ok=33 bad=1'; ",
      DESK = "echo sys.boot_completed=1; ", PANIC = "echo 'Kernel panic - not syncing: z'; exit 134";
  private static final String LOOSE = "androidboot.selinux=permissive";
  private VmEngine e;
  private VmStore store;
  private VmConfig c;
  private File lib;

  @Before public void setUp() throws Exception {
    store = StoreFixture.fresh();
    File d = new File(StoreFixture.files(), "android14");
    assertTrue(d.isDirectory() || d.mkdirs());
    for (String p : new String[] {"READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img"}) new File(d, p).createNewFile();
    lib = new File(RuntimeEnvironment.getApplication().getCacheDir(), "sellib");
    VmStore.deleteTree(lib);
    assertTrue(lib.mkdirs());
    RuntimeEnvironment.getApplication().getApplicationInfo().nativeLibraryDir = lib.getPath();
    c = store.create("主力机");
    StoreFixture.reopen();
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    store = e.store;
    c = store.find(c.id);
  }

  private void kernelIs(String body) throws Exception {
    File f = new File(lib, "libumlandroid.so");
    Files.write(f.toPath(), ("#!/bin/sh\necho \"$*\" >>" + lib + "/boots\n" + body + "\n").getBytes(StandardCharsets.UTF_8));
    assertTrue(f.setExecutable(true));
    new File(lib, "boots").delete();
  }

  private String[] boots() throws Exception {
    File f = new File(lib, "boots");
    return !f.exists() ? new String[0] : new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim().split("\n");
  }

  private void idle() throws Exception {
    int quiet = 0;
    for (int i = 0; i < 3000 && quiet < 40; i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
      quiet = e.job != null || e.busy || e.running() ? 0 : quiet + 1;
    }
    assertFalse(e.busy || e.running());
  }

  private String[] boot(String body) throws Exception {
    kernelIs(body);
    e.start(c);
    idle();
    return boots();
  }

  private void extra(String s) {
    store.prefs().edit().putString("extraArgs", s).commit();
  }

  private static boolean strict(String cmd) {
    return (cmd + " ").contains(" vm.selinux=strict ") && !cmd.contains("permissive");
  }

  private static boolean loose(String cmd) {
    return (cmd + " ").contains(" " + LOOSE + " ") && !cmd.contains("vm.selinux");
  }

  private static String avc(String perm, String from, String to, String cls, int permissive) {
    return "[    7.1] audit: type=1400 audit(1.2:3): avc:  denied  { " + perm + " } for  pid=9 comm=\"zhang san\" path=\"/data/media/0/身份证.jpg\" dev=\"vdb\" ino=5 scontext=u:r:"
        + from + ":s0:c1,c2 tcontext=u:object_r:" + to + ":s0 tclass=" + cls + " permissive=" + permissive;
  }

  // ---- 选项 ----

  @Test public void theDefaultIsPermissiveAndOldOnesStayThatWay() throws Exception {
    assertEquals(SelinuxMode.PERMISSIVE, c.selinux);
    File f = new File(c.dir, "config.json");
    e.setSelinux(c, SelinuxMode.STRICT);
    assertEquals("strict", VmConfig.load(c.dir).selinux);
    JSONObject o = new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
    o.remove("selinux");  // 以前的版本存的
    Files.write(f.toPath(), o.toString().getBytes(StandardCharsets.UTF_8));
    assertEquals("permissive", VmConfig.load(c.dir).selinux);
    o.put("selinux", "什么");
    Files.write(f.toPath(), o.toString().getBytes(StandardCharsets.UTF_8));
    assertEquals("permissive", VmConfig.load(c.dir).selinux);
  }

  /** 每台一个：改一台不碰另一台 */
  @Test public void eachVmHasItsOwn() throws Exception {
    VmConfig b = store.create("第二台");
    e.setSelinux(c, SelinuxMode.STRICT);
    assertEquals("permissive", VmConfig.load(b.dir).selinux);
  }

  // ---- 命令行 ----

  @Test public void theCommandLine() {
    List<String> a = new ArrayList<>(Arrays.asList("x=1", "selinux_permissive=1", LOOSE)), was = new ArrayList<>(a);
    SelinuxMode.apply(false, a);
    assertEquals("宽容：和以前一模一样", was, a);
    SelinuxMode.apply(true, a);
    assertEquals(Arrays.asList("x=1", "vm.selinux=strict"), a);
    assertNull(SelinuxMode.forced(""));
    assertNull(SelinuxMode.forced("selinux_permissive=0 androidboot.selinux=enforcing xselinux_permissive=1"));
    assertEquals("selinux_permissive=1", SelinuxMode.forced("a  selinux_permissive=1"));
    assertEquals("selinux_permissive=on", SelinuxMode.forced("selinux_permissive=on"));
    assertEquals(LOOSE, SelinuxMode.forced(LOOSE + " b"));
  }

  @Test public void strictBootsStrictAndSaysWhatItReallyIs() throws Exception {
    String[] b = boot(DESK + "exit 0");
    assertTrue(b[0], b.length == 1 && loose(b[0]));
    assertTrue(e.digestNow(c), e.digestNow(c).contains("==SELinux==\n选的：宽容；最近一次开机用的：宽容；实际：还不知道"));
    e.setSelinux(c, SelinuxMode.STRICT);
    b = boot(ON + DESK + "echo 'VMSEL_NOW=Enforcing'; exit 0");
    assertTrue(b[0], b.length == 1 && strict(b[0]));
    assertNull(e.selinuxRecord(c));
    String d = e.digestNow(c);
    assertTrue(d, d.contains("选的：严格；最近一次开机用的：严格；实际：getenforce 答 Enforcing（严格）\n我们的规则：加上了，标签改好 33 个，没改成 1 个\n"));
    assertEquals("chosen=strict boot=strict actual=enforcing", e.selinuxFact());
    assertTrue(SelinuxMode.fact(false, new SelinuxMode.Watch(false, false, null)).length() <= 64);
  }

  /** 附加内核参数里让它宽容：照实说，不装成严格 */
  @Test public void theUsersOwnArgumentWins() throws Exception {
    e.setSelinux(c, SelinuxMode.STRICT);
    extra("selinux_permissive=1");
    String[] b = boot(ON + DESK + "echo VMSEL_NOW=Permissive; exit 0");
    assertTrue(b[0], b[0].contains("vm.selinux=strict") && b[0].endsWith(" selinux_permissive=1"));
    String d = e.digestNow(c);
    assertTrue(d, d.contains("（附加内核参数让它一直宽容）；实际：getenforce 答 Permissive（宽容）\n注意：实际的和用的不一样"));
    assertEquals("附加内核参数里有 selinux_permissive=1，开出来还是宽容", e.selinuxStatus(c));
    // 本来就没有真的拦：没开成不怪它，走平常的自动恢复
    b = boot(ON + PANIC);
    assertNull(e.selinuxRecord(c));
    assertTrue(b[b.length - 1], loose(b[b.length - 1]));
  }

  // ---- 没开成 ----

  @Test public void oneFailureGoesBackToPermissive() throws Exception {
    e.setSelinux(c, SelinuxMode.STRICT);
    String denied = "echo '" + avc("open", "zygote", "thing_file", "file", 0) + "'; echo '" + avc("read", "zygote", "thing_file", "file", 0) + "'; ";
    String[] b = boot("case \"$*\" in *vm.selinux=strict*) " + ON + denied + PANIC + ";; esac; " + DESK + "echo VMSEL_NOW=Permissive; exit 0");
    assertEquals(2, b.length);
    assertTrue(b[0], strict(b[0]));
    assertTrue(b[1], loose(b[1]));
    assertEquals("用户选的没动", SelinuxMode.STRICT, VmConfig.load(c.dir).selinux);
    assertNull("和自动恢复没关系", e.recoveryWay(c));
    SelinuxMode.Record r = e.selinuxRecord(c);
    assertNotNull(r);
    assertEquals(Arrays.asList("zygote → thing_file：file { open read } ×2"), r.denied);
    String raw = new String(Files.readAllBytes(new File(c.dir, SelinuxMode.FILE).toPath()), StandardCharsets.UTF_8);
    assertFalse("只留类型", raw.contains("身份证") || raw.contains("zhang") || raw.contains("media"));
    String d = e.digestNow(c);
    assertTrue(d, d.contains("选的：严格；最近一次开机用的：宽容；实际：getenforce 答 Permissive") && d.contains("上次用严格没开成（下次用宽容）") && d.contains("  zygote → thing_file：file { open read } ×2\n"));
    assertTrue(e.selinuxStatus(c), e.selinuxStatus(c).startsWith("用严格没开成：") && e.selinuxStatus(c).endsWith("想再试就重新选一次严格"));
    // 下一次点开机：还是宽容
    b = boot(DESK + "exit 0");
    assertTrue(b[0], b.length == 1 && loose(b[0]));
    // 用户再选一次严格：再试
    e.setSelinux(c, SelinuxMode.STRICT);
    assertNull(e.selinuxRecord(c));
    b = boot(ON + DESK + "exit 0");
    assertTrue(b[0], b.length == 1 && strict(b[0]));
  }

  /** 怎么都开不了：严格的那次是多出来的，自动恢复照旧从头数，次数一次不少 */
  @Test public void theRecoveryStillGetsAllItsTries() throws Exception {
    int plain = boot(INIT + PANIC).length;
    new File(c.dir, BootDoctor.Memory.FILE).delete();
    e.setSelinux(c, SelinuxMode.STRICT);
    String[] b = boot("case \"$*\" in *vm.selinux=strict*) echo 'VMSEL on labels=1';; esac; " + INIT + PANIC);
    assertEquals(plain + 1, b.length);
    assertTrue(strict(b[0]));
    for (int i = 1; i < b.length; i++) assertTrue(b[i], loose(b[i]));
  }

  /** init 自己要求重启（退出码 99）走的是另一条路，也要退回 */
  @Test public void aRebootingInitToo() throws Exception {
    e.setSelinux(c, SelinuxMode.STRICT);
    String[] b = boot("case \"$*\" in *vm.selinux=strict*) " + ON + "echo 'init: InitFatalReboot: signal 6'; exit 99;; esac; " + DESK + "exit 0");
    assertEquals(2, b.length);
    assertTrue(strict(b[0]) && loose(b[1]));
  }

  /** 这个系统加不了规则：说做不到，不装作有 */
  @Test public void aSystemThatCannot() throws Exception {
    e.setSelinux(c, SelinuxMode.STRICT);
    String[] b = boot("case \"$*\" in *vm.selinux=strict*) echo 'VMSEL FAIL nosplit (errno 2)'; exit 0;; esac; " + DESK + "exit 0");
    assertEquals(2, b.length);
    assertTrue(loose(b[1]));
    assertTrue(e.selinuxRecord(c).cannot);
    assertTrue(e.selinuxStatus(c), e.selinuxStatus(c).contains("做不到严格。开机用的是宽容"));
  }

  /** 还没走到装规则那一步就停了，和严格没关系 */
  @Test public void notBlamedBeforeTheRulesAreIn() throws Exception {
    e.setSelinux(c, SelinuxMode.STRICT);
    String[] b = boot("exit 1");
    assertNull(e.selinuxRecord(c));
    assertTrue(strict(b[b.length - 1]));
  }

  /** 到了桌面以后系统服务反复退出：这次不动它，下次用宽容 */
  @Test public void crashingOnTheDesktop() throws Exception {
    e.setSelinux(c, SelinuxMode.STRICT);
    String die = "for i in 1 2 3 4 5; do echo \"[   9.$i] init: Service 'surfaceflinger' (pid 10$i) received signal 6\"; done; ";
    String[] b = boot(ON + DESK + "sleep 1; " + die + "sleep 1; exit 0");
    assertEquals(1, b.length);
    assertNotNull(e.selinuxRecord(c));
    assertEquals("到了桌面以后「surfaceflinger」反复退出", e.selinuxRecord(c).why);
    assertTrue(loose(boot(DESK + "exit 0")[0]));
    // 宽容时一样的崩溃不关它的事
    e.setSelinux(c, SelinuxMode.PERMISSIVE);
    boot(DESK + "sleep 1; " + die + "exit 0");
    assertFalse(new File(c.dir, SelinuxMode.FILE).exists());
  }

  /** 换了系统或 App：以前的记录不算，再试一次 */
  @Test public void anotherSystemTriesAgain() throws Exception {
    e.setSelinux(c, SelinuxMode.STRICT);
    new SelinuxMode.Record("别的系统", "x", 1, false, 0, new ArrayList<>()).save(new File(c.dir, SelinuxMode.FILE));
    assertNull(e.selinuxRecord(c));
    Files.write(new File(c.dir, SelinuxMode.FILE).toPath(), "坏的".getBytes(StandardCharsets.UTF_8));
    assertNull(e.selinuxRecord(c));
    assertTrue(strict(boot(ON + DESK + "exit 0")[0]));
  }

  // ---- 日志 ----

  @Test public void theWatchCountsOnlyWhatWasReallyStopped() {
    SelinuxMode.Watch w = new SelinuxMode.Watch(true, true, null);
    w.line(avc("read", "untrusted_app", "vm_hostfs", "dir", 0));
    w.line(avc("read", "vm_ctl", "system_data_file", "dir", 1));  // 单个宽容的域
    w.line("$ echo VMSEL_NOW$(echo =)$(getenforce)");
    assertEquals(1, w.blocked);
    w.line(avc("search", "ofm-service", "mnt_vendor_file", "dir", 1));  // 厂商的类型名里有短横
    assertEquals(2, w.logged);
    assertEquals(Arrays.asList("untrusted_app → vm_hostfs：dir { read } ×1"), w.top(9));
    assertEquals("还不知道（开到桌面以后才问）", w.actual());
    w.line("[    2.1] audit: type=1404 audit(1.1:2): enforcing=1 old_enforcing=0 auid=1 ses=1 enabled=1 old-enabled=1 lsm=selinux res=1");
    assertEquals("内核记的是严格（没到桌面，没问 getenforce）", w.actual());
    assertFalse(w.differs());
    w.line("VMSEL_NOW=Permissive");
    assertTrue("和内核说的不一样时听 getenforce 的", w.differs());
    assertTrue(SelinuxMode.status(true, null, null, true, w).contains("虚拟机里实际是 Permissive"));
    w.line("VMSEL_NOW=Enforcing");
    assertEquals("下次开机生效。现在实际是严格（getenforce 答 Enforcing）", SelinuxMode.status(true, null, null, true, w));
    assertEquals("现在开着的是严格，下次开机换成宽容", SelinuxMode.status(false, null, null, true, w));
    assertNull(SelinuxMode.status(false, null, null, false, w));
    for (int i = 0; i < 5000; i++) w.line(avc("read", "a" + i, "b", "file", 0));
    assertTrue(w.kinds() <= 600);
  }

  @Test public void theLastBootInTheLogFile() throws Exception {
    String log = SelinuxMode.bootLine(true, true, null, null) + "\nVMSEL on labels=3\n" + avc("read", "a", "b", "file", 0) + "\n"
        + SelinuxMode.bootLine(true, false, new SelinuxMode.Record("k", "停在哪", 1, false, 0, new ArrayList<>()), null) + "\nVMSEL_NOW=Permissive\n";
    SelinuxMode.Watch w = SelinuxMode.read(new StringReader(log));
    assertTrue(w.chosen && !w.strict && !w.loaded && w.blocked == 0);
    assertEquals("Permissive", w.now);
  }

  /** 只有严格真的在用、又没有别的说法时才算到它头上 */
  @Test public void blameIsNarrow() {
    SelinuxMode.Watch w = new SelinuxMode.Watch(true, true, null);
    w.loaded = true;
    BootVerdict v = new BootVerdict();
    v.kind = BootVerdict.Kind.HOST_KILLED;
    assertNull("手机杀的", SelinuxMode.blame(w, v, false, false, false));
    v.kind = BootVerdict.Kind.ASKED;
    assertNull(SelinuxMode.blame(w, v, false, false, false));
    assertNull("自己很快停掉的", SelinuxMode.blame(w, new BootVerdict(), false, true, false));
    assertNotNull("等了很久才停的", SelinuxMode.blame(w, new BootVerdict(), false, true, true));
    assertNull("到过桌面、好好的", SelinuxMode.blame(w, new BootVerdict(), true, false, false));
    assertNull(SelinuxMode.blame(new SelinuxMode.Watch(true, false, null), new BootVerdict(), false, false, false));
  }
}
