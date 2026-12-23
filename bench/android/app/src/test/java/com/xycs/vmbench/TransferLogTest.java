package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.util.List;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** 传输记录：增删、截断、重开 App、坏文件、那台删了以后 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class TransferLogTest {
  private File dir, file;

  @Before public void setUp() throws Exception {
    dir = Files.createTempDirectory("tl").toFile();
    file = new File(dir, "transfers.json");
  }

  @Test public void survivesReopenAndRunningBecomesBroken() {
    TransferLog l = new TransferLog(file);
    long a = l.add(TransferLog.SEND, "甲.txt", 5);
    long b = l.add(TransferLog.FETCH, "乙.txt", -1);
    l.edit(a, i -> {
      i.state = TransferLog.OK;
      i.uri = "content://x/1";
      i.mime = "text/plain";
    });
    List<TransferLog.Item> r = new TransferLog(file).list();
    assertEquals(2, r.size());
    assertEquals("乙.txt", r.get(0).name);
    assertEquals(TransferLog.BROKEN, r.get(0).state);
    assertEquals(b, r.get(0).id);
    assertEquals("content://x/1", r.get(1).uri);
    assertEquals(5, r.get(1).size);
    // 「中断」要写回去：再开一次还是它
    assertEquals(TransferLog.BROKEN, new TransferLog(file).list().get(0).state);
    assertFalse(new File(dir, "transfers.json.tmp").exists());
  }

  @Test public void keepsTheNewestHundred() {
    TransferLog l = new TransferLog(file);
    for (int i = 0; i < 105; i++) l.end(l.add(TransferLog.APK, "a" + i, 1), TransferLog.OK, "");
    assertEquals(100, l.list().size());
    assertEquals("a104", l.list().get(0).name);
    assertEquals("a5", new TransferLog(file).list().get(99).name);
    // 一批超过上限：挤掉的再改也没事
    long[] ids = l.addAll(TransferLog.SEND, new String[150], new long[150]);
    l.end(ids[149], TransferLog.OK, "");
    assertEquals(100, l.list().size());
    assertEquals(ids[0], l.list().get(0).id);
  }

  @Test public void idsNeverRepeat() {
    TransferLog l = new TransferLog(file);
    java.util.Set<Long> s = new java.util.HashSet<>();
    for (int i = 0; i < 20; i++) for (long id : l.addAll(TransferLog.SEND, new String[] {"a", "b", "c"}, new long[3])) assertTrue(s.add(id));
  }

  @Test public void clearKeepsWhatIsRunning() {
    TransferLog l = new TransferLog(file);
    l.end(l.add(TransferLog.SEND, "done", 1), TransferLog.OK, "");
    l.add(TransferLog.SEND, "now", 1);
    l.clear();
    assertEquals(1, l.list().size());
    assertEquals("now", l.list().get(0).name);
  }

  @Test public void brokenFileCountsAsEmpty() throws Exception {
    Files.write(file.toPath(), "[{\"id\":1,".getBytes());
    TransferLog l = new TransferLog(file);
    assertEquals(0, l.list().size());
    l.add(TransferLog.SEND, "a", 1);
    assertEquals(1, new TransferLog(file).list().size());
  }

  /** 编号会重新用：删掉那台再新建，不能带着旧记录；删了以后还在收尾的活也不能把目录建回来 */
  @Test public void deletedPhoneTakesItsRecordsAlong() {
    TransferLog l = TransferLog.of(dir);
    l.add(TransferLog.SEND, "a", 1);
    assertSame(l, TransferLog.of(dir));
    VmStore.deleteTree(dir);
    l.add(TransferLog.SEND, "b", 1);
    assertFalse(dir.exists());
    dir.mkdirs();
    assertNotSame(l, TransferLog.of(dir));
    assertEquals(0, TransferLog.of(dir).list().size());
  }
}
