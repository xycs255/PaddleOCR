package com.xycs.vmbench;

import static com.xycs.vmbench.StoreFixture.*;
import static org.junit.Assert.*;

import java.io.File;
import java.io.IOException;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** 复制一台：拷完才出现；编号不复用；删除连快照一起、删到一半也不留残缺的 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class CloneVmTest {
  private VmStore st;
  private VmConfig c;

  @Before public void up() throws Exception {
    st = fresh();
    c = vm(st, "主力机", 1);
    c.cpus = 7;
    c.autoBoot = true;
    c.sensors = c.location = c.camera = DevHub.REAL;
    c.noCapture = true;
    c.selinux = SelinuxMode.STRICT;
    c.save();
  }

  @Test public void copyIsIdenticalAndSkipsSnapshots() throws Exception {
    SnapshotStore.take(st, c, "a", null);
    long[] last = {0, 0};
    VmConfig n = st.cloneVm(c, "副本", (d, a) -> { last[0] = d; last[1] = a; });
    assertEquals("进度走到头", last[1], last[0]);
    assertArrayEquals(all(c.userdata()), all(n.userdata()));
    assertArrayEquals(all(BootLoader.initBoot(c.dir)), all(BootLoader.initBoot(n.dir)));
    assertEquals("config.json init_boot.img userdata.img", ls(n.dir));
    VmConfig r = reopen().find(n.id);
    assertEquals(7, r.cpus);
    assertFalse(r.autoBoot);
    assertEquals("副本", r.name);
    assertEquals("隐私权限要自己再选一次", "off off off", r.sensors + " " + r.location + " " + r.camera);
    assertTrue("防截屏跟着走：复制出来的不能比原来的松", r.noCapture);
    assertEquals("SELinux 也跟着走", SelinuxMode.STRICT, r.selinux);
  }

  @Test public void failureLeavesNoTrace() throws Exception {
    assertEquals("已取消", why(() -> st.cloneVm(c, "x", (d, a) -> {
      assertEquals("没拷完之前不在列表里", 1, st.list().size());
      throw new GuestShell.Cancelled();
    })));
    assertEquals("手机空间不够", why(() -> st.cloneVm(c, "x", failAt(2, new IOException("write failed: ENOSPC (No space left on device)")))));
    space(VmStore.RESERVE);
    assertTrue(why(() -> st.cloneVm(c, "x", null)).startsWith("手机空间不够：要"));
    assertEquals(c.id, ls(st.root));
    assertEquals(1, st.list().size());
  }

  /** 拷到一半（甚至 config.json 都写好了、就差改名）被杀：重开以后没有残缺的一台 */
  @Test public void halfCopyIsGoneAfterReopening() throws Exception {
    File d = new File(st.root, ".new-1");
    d.mkdirs();
    img(new File(d, "userdata.img"), 9, false);
    put(new File(d, "config.json"), "{\"name\":\"半台\"}".getBytes("UTF-8"));
    File x = new File(st.root, ".del-vm8");
    put(new File(x, "config.json"), "{\"name\":\"删了一半\"}".getBytes("UTF-8"));
    VmStore s = reopen();
    assertEquals(1, s.list().size());
    assertEquals(c.id, ls(s.root));
    assertEquals(1, mark(s.find(c.id).userdata()));
  }

  @Test public void idsAreNeverReused() throws Exception {
    VmConfig b = st.create("b");
    assertNotEquals(c.id, b.id);
    SnapshotStore.take(st, b2(b), "a", null);
    st.delete(b);
    assertNull(st.find(b.id));
    assertFalse("连快照一起没了", b.dir.exists());
    st = reopen();
    VmConfig d = st.create("d");
    assertNotEquals(b.id, d.id);
    st.delete(d);
    assertFalse(d.id.equals(st.cloneVm(st.find(c.id), "e", null).id));
  }

  private static VmConfig b2(VmConfig b) throws IOException {
    img(b.userdata(), 3, false);
    return b;
  }

  /** 从旧版本升级上来：没记过编号，接着现有最大的往下 */
  @Test public void upgradeContinuesAfterTheLargest() throws Exception {
    put(new File(st.root, "vm12/config.json"), "{\"name\":\"旧的\"}".getBytes("UTF-8"));
    st.prefs().edit().remove("vmNext").commit();
    assertEquals("vm13", reopen().create("新的").id);
  }
}
