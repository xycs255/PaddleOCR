package com.xycs.vmbench;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.view.Surface;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import org.junit.Before;
import org.junit.Test;

/** 录屏的状态机：先后顺序、失败回滚、一帧都没有、开始途中就停、编码器改小尺寸。编码器和渲染器都是假的 */
public class VmRecorderTest {
  private final List<String> log = new ArrayList<>();
  private final List<String> msgs = new ArrayList<>();
  private final ArrayDeque<Runnable> bg = new ArrayDeque<>();
  private String fail = "";
  private int[] clip = {9999, 9999};
  private int files;
  private VmRecorder.Trouble trouble;
  private VmRecorder rec;

  private void step(String s) throws IOException {
    log.add(s);
    if (s.startsWith(fail) && !fail.isEmpty()) throw new IOException("坏在" + s);
  }

  @Before public void setUp() {
    rec = new VmRecorder((w, h, rate, tr) -> {
      step("open " + w + "x" + h);
      files++;
      trouble = tr;
      return new VmRecorder.Encoder() {
        @Override public Surface surface() {
          return null;
        }

        @Override public void start() throws Exception {
          step("start");
        }

        @Override public void finish() throws Exception {
          step("finish");
        }

        @Override public String close(boolean keep) throws IOException {
          log.add(keep ? "keep" : "drop");
          if (!keep) files--;
          if (keep && fail.equals("keep")) throw new IOException("相册不让写");
          return keep ? "Movies/x.mp4" : null;
        }
      };
    }, new VmRecorder.Link() {
      @Override public int[] attach(Surface s, int w, int h) throws IOException {
        step("attach");
        return new int[] {Math.min(w, clip[0]), Math.min(h, clip[1])};
      }

      @Override public void detach() {
        log.add("detach");
      }
    }, bg::add, Runnable::run);
    rec.setListener((st, msg) -> {
      if (msg != null) msgs.add(msg);
    });
  }

  private void run() {
    while (!bg.isEmpty()) bg.poll().run();
  }

  @Test public void recordsAndSavesInTheRightOrder() {
    assertTrue(rec.start(720, 1584));
    assertEquals(VmRecorder.STARTING, rec.state());
    assertFalse(rec.start(720, 1584));  // 连点
    run();
    assertEquals(VmRecorder.RECORDING, rec.state());
    assertTrue(msgs.toString(), msgs.get(0).contains("没有声音"));
    assertFalse(rec.start(720, 1584));
    rec.stop("");
    // 返回时渲染器已经放开，文件还没写完
    assertEquals("[open 720x1584, start, attach, detach]", log.toString());
    assertEquals(VmRecorder.STOPPING, rec.state());
    assertFalse(rec.start(720, 1584));
    rec.stop("");  // 连点
    run();
    assertEquals("[open 720x1584, start, attach, detach, finish, keep]", log.toString());
    assertEquals(VmRecorder.IDLE, rec.state());
    assertEquals("录像已存到相册：Movies/x.mp4", msgs.get(1));
    assertTrue(rec.start(720, 1584));  // 能再录
  }

  @Test public void nothingDrawnLeavesNoFile() {
    fail = "finish";
    rec.start(720, 1584);
    run();
    rec.stop("画面关了");
    run();
    assertEquals(0, files);
    assertEquals("画面关了，录屏停了。没录到画面，没有保存", msgs.get(1));
    assertEquals(VmRecorder.IDLE, rec.state());
  }

  @Test public void anyFailedStepRollsBack() {
    for (String at : new String[] {"open", "start", "attach"}) {
      log.clear();
      msgs.clear();
      files = 0;
      fail = at;
      assertTrue(rec.start(720, 1584));
      run();
      assertEquals(at, VmRecorder.IDLE, rec.state());
      assertEquals(at, 0, files);
      assertTrue(msgs.toString(), msgs.get(0).startsWith("录不了：坏在" + at));
      if (!at.equals("open")) assertTrue(log.toString(), log.indexOf("detach") < log.indexOf("drop"));
      rec.stop("");  // 没在录：什么也不发生
      assertTrue(bg.isEmpty());
    }
  }

  @Test public void leavingWhileStillStartingStopsRightAfter() {
    rec.start(720, 1584);
    rec.stop("离开了画面");
    assertEquals(VmRecorder.STARTING, rec.state());
    run();
    assertEquals(VmRecorder.IDLE, rec.state());
    assertEquals("[open 720x1584, start, attach, detach, finish, keep]", log.toString());
    assertEquals(1, msgs.size());
    assertTrue(msgs.get(0).startsWith("离开了画面，录屏停了。"));
  }

  @Test public void clippedEncoderIsReopenedOnceSmaller() {
    clip = new int[] {4096, 2160};
    rec.start(1264, 2780);
    run();
    assertEquals(VmRecorder.RECORDING, rec.state());
    assertEquals("open 1264x2784", log.get(0));
    assertArrayEquals(new Object[] {"start", "attach", "detach", "drop"}, log.subList(1, 5).toArray());
    int[] s = GuestGeometry.recordRetry(new int[] {1264, 2784}, new int[] {1264, 2160});
    assertEquals("open " + s[0] + "x" + s[1], log.get(5));
    assertEquals(1, files);
    // 怎么都对不上的编码器：第二次就这样录，不会没完没了地重开
    rec.stop("");
    run();
    log.clear();
    clip = new int[] {64, 64};
    rec.start(1264, 2780);
    run();
    assertEquals(VmRecorder.RECORDING, rec.state());
    assertEquals(2, log.stream().filter(x -> x.startsWith("open")).count());
  }

  @Test public void encoderStoppingByItselfSavesWhatThereIs() {
    rec.start(720, 1584);
    run();
    trouble.on("文件太大或手机空间快满了");
    run();
    assertEquals("文件太大或手机空间快满了，录屏停了。录像已存到相册：Movies/x.mp4", msgs.get(1));
  }

  @Test public void galleryRefusingAtTheEndIsReported() {
    fail = "keep";
    rec.start(720, 1584);
    run();
    rec.stop("");
    run();
    assertEquals("录像没存成：相册不让写", msgs.get(1));
    assertEquals(VmRecorder.IDLE, rec.state());
  }
}
