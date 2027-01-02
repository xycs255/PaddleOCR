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
    assertNull("user 版的 init 不认它，不能说一定宽容", SelinuxMode.forced(LOOSE + " b"));
    assertEquals(LOOSE, SelinuxMode.maybe("a " + LOOSE + " b"));
    assertNull(SelinuxMode.maybe("androidboot.selinux=enforcing x" + LOOSE));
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
    assertTrue(SelinuxMode.fact(false, new SelinuxMode.Watch(false, false, "")).length() <= 64);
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

  /** 只写了 androidboot.selinux=permissive：user 版的系统照样是严格。不说「还是宽容」，照样看护，实际的听 getenforce */
  @Test public void anArgumentOnlySomeSystemsKnow() throws Exception {
    e.setSelinux(c, SelinuxMode.STRICT);
    extra(LOOSE);
    String[] b = boot(ON + DESK + "echo VMSEL_NOW=Enforcing; exit 0");
    assertTrue(b[0], b.length == 1 && b[0].contains("vm.selinux=strict") && b[0].endsWith(" " + LOOSE) && !b[0].contains("selinux_permissive"));
    String d = e.digestNow(c);
    assertTrue(d, d.contains("（附加内核参数里有 " + LOOSE + "，有的系统会因此保持宽容）；实际：getenforce 答 Enforcing（严格）\n") && !d.contains("注意：实际的和用的不一样"));
    assertFalse(d, d.contains("实际还是宽容"));
    assertEquals("附加内核参数里有 " + LOOSE + "，有的系统会因此保持宽容，以开到桌面后问到的 getenforce 为准", e.selinuxStatus(c));
    // 从日志文件里也读得回来
    SelinuxMode.Watch w = SelinuxMode.read(new StringReader(SelinuxMode.bootLine(true, true, null, LOOSE) + "\n"));
    assertTrue(w.strict && w.enforcing() && w.forced == null && LOOSE.equals(w.maybe));
    assertEquals("selinux_permissive=1", SelinuxMode.read(new StringReader(SelinuxMode.bootLine(true, true, null, "selinux_permissive=1"))).forced);
    // 没开成照样算到严格头上，马上退回，不用等自动恢复去掉附加参数
    b = boot("case \"$*\" in *vm.selinux=strict*) " + ON + PANIC + ";; esac; " + DESK + "exit 0");
    assertEquals(2, b.length);
    assertTrue(b[1], loose(b[1]));
    assertNotNull(e.selinuxRecord(c));
    assertNull(e.recoveryWay(c));
    // 问到了真是宽容：说出来，也不再当严格看护
    w.line("VMSEL_NOW=Permissive");
    assertFalse(w.enforcing());
    assertEquals("注意：这次开机用的是严格，虚拟机里实际是 Permissive（附加内核参数里有 " + LOOSE + "）", SelinuxMode.status(true, null, LOOSE, true, w));
  }

  // ---- 没开成 ----

  /** 记录写不进去（存储满了）：不能一直用严格重开。退出码 99 的那条路没有次数上限 */
  @Test public void aFullDiskDoesNotLoopForever() throws Exception {
    e.setSelinux(c, SelinuxMode.STRICT);
    File f = new File(c.dir, SelinuxMode.FILE);
    assertTrue(new File(f, "x").mkdirs());  // 占着这个名字的目录：改名一定失败
    String body = "case \"$*\" in *vm.selinux=strict*) " + ON + "echo 'init: InitFatalReboot: signal 6'; exit %d;; esac; " + DESK + "exit 0";
    for (int exit : new int[] {99, 134}) {
      String[] b = boot(String.format(body, exit));
      assertEquals(2, b.length);
      assertTrue(b[1], strict(b[0]) && loose(b[1]));
      assertTrue(f.isDirectory());
      if (exit == 99)  // 停掉再开的那条路会换新的日志
        assertTrue(e.exportLog(), e.exportLog().contains("记不下 SELinux 的情况") && e.exportLog().contains("App 重开以后会再用严格试一次"));
      assertNotNull("界面照样说得出原因", e.selinuxRecord(c));
      assertTrue("下一次点开机也是宽容", loose(boot(DESK + "exit 0")[0]));
      e.setSelinux(c, SelinuxMode.STRICT);  // 再试一次
      assertNull(e.selinuxRecord(c));
    }
  }

  /** 开到一半记录没了：同一次点开机里严格也只许失败一次 */
  @Test public void onlyOnceForOneTap() throws Exception {
    e.setSelinux(c, SelinuxMode.STRICT);
    String[] b = boot("case \"$*\" in *vm.selinux=strict*) " + ON + PANIC + ";; esac; [ $(wc -l <" + lib + "/boots) = 2 ] && { rm '" + new File(c.dir, SelinuxMode.FILE)
        + "'; " + INIT + PANIC + "; }; " + DESK + "exit 0");
    assertEquals(3, b.length);
    assertTrue(strict(b[0]) && loose(b[1]));
    assertTrue(b[2], loose(b[2]));
  }

  private static final String NO_DATA = "echo \"init: Got shutdown_command 'reboot,mount_userdata_failed' Calling HandlePowerctlMessage()\"; exit 99";

  /** init 说 /data 没挂上，盘上没有出错的记录：可能是规则拦了 fsck、init。改用宽容再开，不吓人说数据坏了 */
  @Test public void dataNotMountedButTheDiskIsFine() throws Exception {
    e.setSelinux(c, SelinuxMode.STRICT);
    String[] b = boot("case \"$*\" in *vm.selinux=strict*) " + ON + NO_DATA + ";; esac; " + DESK + "exit 0");
    assertEquals(2, b.length);
    assertTrue(strict(b[0]) && loose(b[1]));
    assertEquals("数据分区没挂上，但没看到磁盘出错，多半是被规则拦了", e.selinuxRecord(c).why);
    assertFalse(e.exportLog(), e.exportLog().contains("恢复快照"));
  }

  /** 内核自己说盘上有错：不怪严格，也不再开 */
  @Test public void dataReallyBroken() throws Exception {
    e.setSelinux(c, SelinuxMode.STRICT);
    String err = "echo 'EXT4-fs error (device ubdd): ext4_lookup:1700: inode #2: comm init: deleted inode referenced: 12'; ";
    for (String end : new String[] {err + NO_DATA, err + PANIC, "echo 'Kernel panic - not syncing: EXT4-fs (ubdd): panic forced after error'; exit 134"}) {
      String[] b = boot(ON + end);
      assertEquals(end, 1, b.length);
      assertNull(end, e.selinuxRecord(c));
      assertTrue(e.status, e.status.contains("数据分区读写有问题") && e.status.contains("恢复快照"));
    }
  }

  // ---- 卡住 ----

  /** 开着不停、见到 reboot 才退出的内核；目录里有 go 时往前走一步。到点时一行可能只读了一半，要留着接上（k），不然 reboot 会丢 */
  private static final String WAITS = "while :; do [ -f \"$0.go\" ] && { rm \"$0.go\"; echo \"init: ... started service 'servicemanager' has pid 5\"; }; "
      + "IFS= read -r -t 0.05 l; r=$?; k=$k$l; [ $r -gt 128 ] && continue; l=$k; k=; [ $r = 0 ] || exit 1; case \"$l\" in *'su 0 reboot'*) exit 99;; esac; done";

  private void strictKernel(String wait) throws Exception {
    kernelIs("case \"$*\" in *vm.selinux=strict*) " + ON + wait + ";; esac; " + DESK + "exit 0");
    File f = new File(lib, "libumlandroid.so");
    Files.write(f.toPath(), new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).replace("#!/bin/sh", "#!/bin/bash").getBytes(StandardCharsets.UTF_8));
    e.start(c);
    for (int i = 0; i < 1000 && !e.exportLog().contains("VMSEL labels ok"); i++) pump(1, 0);
    assertTrue(e.exportLog(), e.running() && e.exportLog().contains("VMSEL labels ok"));
  }

  /** 真的等 n 个 10 毫秒，再让钟走 min 分钟 */
  private static void pump(int n, int min) throws Exception {
    for (int i = 0; i < n; i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
    }
    if (min > 0) shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(min));
  }

  /** 卡着不动，不崩也不停：十分钟后替用户重启一次，换成宽容；不怪直通，也不算自动恢复 */
  @Test public void stuckForever() throws Exception {
    e.setSelinux(c, SelinuxMode.STRICT);
    strictKernel(WAITS);
    pump(20, 9);
    assertTrue(e.running());
    assertEquals(1, boots().length);
    pump(1, 2);
    idle();
    assertEquals(e.exportLog(), 2, boots().length);
    assertTrue(loose(boots()[1]));
    assertEquals("开了 10 分钟还没到桌面，卡在「安卓 init 启动」", e.selinuxRecord(c).why);
    assertFalse("不能说「App 不会停它」", e.exportLog().contains(BootDoctor.slowText()));
    assertNull(e.recoveryWay(c));
    assertEquals("那次的日志留着", 1, VmEngine.failedLogs(c).size());
  }

  /** 控制台也不理人：30 秒后停掉再开 */
  @Test public void stuckAndDeaf() throws Exception {
    e.setSelinux(c, SelinuxMode.STRICT);
    strictKernel("exec sleep 600");
    pump(20, 11);
    pump(1, 1);
    idle();
    assertEquals(e.exportLog(), 2, boots().length);
    assertTrue(loose(boots()[1]));
  }

  /** 慢，但还在往前走：先不动它；停住了才换 */
  @Test public void slowButMoving() throws Exception {
    e.setSelinux(c, SelinuxMode.STRICT);
    strictKernel(WAITS);
    pump(20, 9);
    assertTrue(new File(lib, "libumlandroid.so.go").createNewFile());
    pump(50, 2);
    assertTrue(e.running() && e.bootSlow(c));
    assertEquals(1, boots().length);
    assertEquals(SelinuxMode.movingText(), e.slowText());
    assertTrue(e.exportLog(), e.exportLog().contains(SelinuxMode.movingText()));
    pump(1, 2);
    idle();
    assertEquals(2, boots().length);
    assertEquals("开了 10 分钟还没到桌面，卡在「servicemanager（进程间通信）」", e.selinuxRecord(c).why);
  }

  /** 等了几分钟自己关掉的：下次用宽容，不再卡一次；刚开就关掉的不算 */
  @Test public void givingUpBeforeTenMinutes() throws Exception {
    e.setSelinux(c, SelinuxMode.STRICT);
    strictKernel(WAITS);
    pump(20, 1);
    e.forceStop();
    idle();
    assertNull(e.selinuxRecord(c));
    strictKernel(WAITS);
    assertTrue(strict(boots()[0]));
    pump(20, 4);
    e.forceStop();
    idle();
    assertEquals("开了 4 分钟没到桌面，被你关掉了", e.selinuxRecord(c).why);
    assertTrue(loose(boot(DESK + "exit 0")[0]));
  }

  /** 以前开过机的厂商系统：平常半分钟就到桌面，停住两分钟就换；等了一分多钟自己关掉的也算，不再回回都用严格黑着 */
  @Test public void aMakerSystemDoesNotStayBlackForTenMinutes() throws Exception {
    SystemImport g = StoreFixture.gsi(store, "厂商包");
    StoreFixture.put(new File(g.dir, "ROM"), ("vmrom-facts 1\npart system 1 " + "a".repeat(64) + "\nblank my_company\nend").getBytes(StandardCharsets.UTF_8));
    c.system = VmConfig.gsi(g.id());
    c.save();
    StoreFixture.reopen();
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    store = e.store;
    c = store.find(c.id);
    assertTrue(store.isMaker(c));
    StoreFixture.put(c.userdata(), new byte[2 << 20]);
    e.setSelinux(c, SelinuxMode.STRICT);
    strictKernel(WAITS);
    pump(20, 1);
    assertEquals(1, boots().length);
    pump(1, 1);
    idle();
    assertEquals(e.exportLog(), 2, boots().length);
    assertTrue(strict(boots()[0]) && loose(boots()[1]));
    assertEquals("开了 2 分钟还没到桌面，卡在「安卓 init 启动」", e.selinuxRecord(c).why);
    e.setSelinux(c, SelinuxMode.STRICT);
    strictKernel(WAITS);
    pump(20, 1);
    e.forceStop();
    idle();
    assertEquals("开了 1 分钟没到桌面，被你关掉了", e.selinuxRecord(c).why);
    assertTrue(loose(boot(DESK + "exit 0")[0]));
  }

  /** 宽容时照旧：App 不停它 */
  @Test public void aSlowPermissiveBootIsLeftAlone() throws Exception {
    kernelIs(INIT + "exec sleep 600");
    e.start(c);
    for (int i = 0; i < 1000 && !e.running(); i++) pump(1, 0);
    pump(20, 15);
    assertTrue(e.running());
    assertEquals(1, boots().length);
    assertEquals(BootDoctor.slowText(), e.slowText());
    e.forceStop();
    idle();
  }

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

  /** 厂商系统那段名单还没算完 vinit 就崩了，内核跟着停：也要换宽容，不能回回都用严格 */
  @Test public void vinitCrashingWhileWorkingOutTheListCounts() throws Exception {
    e.setSelinux(c, SelinuxMode.STRICT);
    String[] b = boot("case \"$*\" in *vm.selinux=strict*) echo '[    1.0] vinit: VMSEL begin'; " + PANIC + ";; esac; " + DESK + "exit 0");
    assertEquals(e.exportLog(), 2, b.length);
    assertTrue(strict(b[0]) && loose(b[1]));
  }

  /** 到了桌面，系统界面却反复崩：应用是真拦的，这也算开不成。别的应用、只崩一两次的不算，回显的命令不算 */
  @Test public void theSystemUiCrashingOverAndOver() {
    for (String[] s : new String[][] {{"VMSEL_UI= 4 Process: com.android.systemui", "com.android.systemui"}, {"VMSEL_UI=      3 Process: com.android.launcher", "com.android.launcher"},
        {"VMSEL_UI= 2 Process: com.android.systemui", null}, {"VMSEL_UI=", null}, {"console:/ # " + SelinuxMode.UI_PROBE, null}}) {
      SelinuxMode.Watch w = new SelinuxMode.Watch(true, true, "");
      w.line("VMSEL on labels=54");
      w.line(s[0]);
      assertEquals(s[0], s[1] != null, w.crashes(s[0], 80));
      if (s[1] != null) assertEquals("到了桌面以后「" + s[1] + "」反复退出", SelinuxMode.blame(w, new BootVerdict(), true, true, 90_000));
    }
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
    SelinuxMode.Watch w = new SelinuxMode.Watch(true, true, "");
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
    assertTrue(SelinuxMode.status(true, null, "", true, w).contains("虚拟机里实际是 Permissive"));
    w.line("VMSEL_NOW=Enforcing");
    assertEquals("下次开机生效。现在实际是严格（getenforce 答 Enforcing）", SelinuxMode.status(true, null, "", true, w));
    assertEquals("现在开着的是严格，下次开机换成宽容", SelinuxMode.status(false, null, "", true, w));
    assertNull(SelinuxMode.status(false, null, "", false, w));
    for (int i = 0; i < 5000; i++) w.line(avc("read", "a" + i, "b", "file", 0));
    assertTrue(w.kinds() <= 600);
  }

  /** 厂商系统：多少个只记录、多少个真拦，照实写；没算出来也照实写 */
  @Test public void howManyAreOnlyLogged() {
    SelinuxMode.Watch w = new SelinuxMode.Watch(true, true, "");
    w.line("[    1.0] VMSEL soft=358 hard=80 ms=40");
    w.line("VMSEL on labels=54");
    w.line("VMSEL_NOW=Enforcing");
    assertTrue(w.loaded);
    assertEquals("下次开机生效。现在实际是严格（getenforce 答 Enforcing）。358 类系统服务只记录不拦截", SelinuxMode.status(true, null, "", true, w));
    assertTrue(SelinuxMode.section(true, null, w).contains("\n厂商系统：358 类系统服务只记录不拦截，应用和 shell 照拦（80 类）\n"));
    w.line("VMSEL soft=0 parens");
    assertTrue(SelinuxMode.section(true, null, w).contains("没算出哪些只记录，全部照拦"));
    assertFalse(SelinuxMode.status(true, null, "", true, w).contains("只记录"));
  }

  @Test public void theLastBootInTheLogFile() throws Exception {
    String log = SelinuxMode.bootLine(true, true, null, "") + "\nVMSEL on labels=3\n" + avc("read", "a", "b", "file", 0) + "\n"
        + SelinuxMode.bootLine(true, false, "停在哪", "") + "\nVMSEL_NOW=Permissive\n";
    SelinuxMode.Watch w = SelinuxMode.read(new StringReader(log));
    assertTrue(w.chosen && !w.strict && !w.loaded && w.blocked == 0);
    assertEquals("Permissive", w.now);
  }

  /** 只有严格真的在用、又没有别的说法时才算到它头上 */
  @Test public void blameIsNarrow() {
    SelinuxMode.Watch w = new SelinuxMode.Watch(true, true, "");
    w.loaded = true;
    BootVerdict v = new BootVerdict();
    v.kind = BootVerdict.Kind.HOST_KILLED;
    assertNull("手机杀的", SelinuxMode.blame(w, v, false, false, 0));
    v.kind = BootVerdict.Kind.ASKED;
    assertNull(SelinuxMode.blame(w, v, false, false, 0));
    assertNull("自己很快停掉的", SelinuxMode.blame(w, new BootVerdict(), false, true, SelinuxMode.WAIT_MS - 1));
    assertEquals("等了一阵才停的", "开了 2 分钟没到桌面，被你关掉了", SelinuxMode.blame(w, new BootVerdict(), false, true, SelinuxMode.WAIT_MS));
    assertNull("到过桌面、好好的", SelinuxMode.blame(w, new BootVerdict(), true, false, 0));
    assertNull(SelinuxMode.blame(new SelinuxMode.Watch(true, false, ""), new BootVerdict(), false, false, 0));
    w = new SelinuxMode.Watch(true, true, LOOSE);
    w.loaded = true;
    assertNotNull("只有这个参数：照样算到严格头上", SelinuxMode.blame(w, new BootVerdict().end(134, 3, false), false, false, 0));
    w = new SelinuxMode.Watch(true, true, "selinux_permissive=1");
    w.loaded = true;
    assertNull("内核一定宽容的才不算", SelinuxMode.blame(w, new BootVerdict().end(134, 3, false), false, false, 0));
  }
}
