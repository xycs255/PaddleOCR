package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAudioManager;

/** 虚拟机声音的收包、播放、出错重开、静音、音频焦点和内核参数。真的 socket 和 AudioTrack 只能上手机看 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class VmSoundTest {
  /** 假的 AudioTrack：记下写了什么，head 由测试推进 */
  private static final class FakeSink implements VmSound.Sink {
    final int rate, ch;
    final ByteArrayOutputStream out = new ByteArrayOutputStream();
    int head, underruns, start, space = Integer.MAX_VALUE, fail;
    float vol = 1f;
    boolean playing, released;

    FakeSink(int rate, int ch) {
      this.rate = rate;
      this.ch = ch;
    }

    @Override public int write(byte[] b, int off, int len) {
      assertFalse("放掉了还在写", released);
      if (fail != 0) return fail;
      int n = Math.min(len, space);
      out.write(b, off, n);
      return n;
    }

    @Override public int head() { return head; }
    @Override public int underruns() { return underruns; }
    @Override public int startFrames() { return start; }
    @Override public void volume(float v) { vol = v; }
    @Override public void play() { playing = true; }
    @Override public void release() { released = true; }

    int frames() { return out.size() / (2 * ch); }
  }

  private static final class FakeGate implements VmSound.Gate {
    float vol = 1f;
    int audibleMs, silentMs;

    @Override public float volume() { return vol; }
    @Override public void played(int ms, boolean audible) {
      if (audible) audibleMs += ms;
      else silentMs += ms;
    }
  }

  private static final int CUSHION = 48000 * VmSound.CUSHION_MS / 1000;
  private final List<FakeSink> sinks = new ArrayList<>();
  private final FakeGate gate = new FakeGate();
  private final VmSound.Stats st = new VmSound.Stats();
  private boolean openFails;
  private VmSound.Player p;
  private int seq;
  private Application app;

  @Before public void setUp() {
    app = RuntimeEnvironment.getApplication();
    VmSound.prepare(app, false);  // 清掉上一个测试留下的静音、统计、错误
    p = new VmSound.Player((r, c) -> {
      if (openFails) throw new UnsupportedOperationException("Cannot create AudioTrack");
      sinks.add(new FakeSink(r, c));
      return sinks.get(sinks.size() - 1);
    }, gate, st);
  }

  private static byte[] msg(int type, int seq, int... body) {
    ByteBuffer b = ByteBuffer.allocate(16 + 4 * body.length).order(ByteOrder.LITTLE_ENDIAN);
    b.putInt(0x31444e53).putInt(type).putInt(4 * body.length).putInt(seq);
    for (int v : body) b.putInt(v);
    return b.array();
  }

  private boolean send(byte[] m, boolean muted, long now) {
    byte[] buf = Arrays.copyOf(m, VmSound.Player.MAX_MSG + 1);  // 和真的一样：放在大缓冲的开头，后面是别的东西
    return p.onMessage(buf, m.length, muted, now);
  }

  private boolean config(int rate, int ch) {
    return send(msg(1, seq++, 0, rate, ch, 544, 2176), false, 0);
  }

  /** 一包 frames 帧，每个采样都是 v */
  private byte[] pcm(int frames, int ch, int v) {
    ByteBuffer b = ByteBuffer.allocate(16 + frames * 2 * ch).order(ByteOrder.LITTLE_ENDIAN);
    b.putInt(0x31444e53).putInt(2).putInt(frames * 2 * ch).putInt(seq++);
    for (int i = 0; i < frames * ch; i++) b.putShort((short) v);
    return b.array();
  }

  @Test public void playsAfterAShortCushionAndKeepsTheSamples() {
    assertTrue(config(48000, 2));
    FakeSink s = sinks.get(0);
    assertFalse("还没东西就开始放会马上断流", s.playing);
    assertTrue(send(pcm(544, 2, -1234), false, 0));
    assertTrue(s.playing);
    assertEquals(CUSHION + 544, s.frames());
    ByteBuffer b = ByteBuffer.wrap(s.out.toByteArray()).order(ByteOrder.LITTLE_ENDIAN);
    assertEquals(0, b.getShort(CUSHION * 4 - 2));
    assertEquals(-1234, b.getShort(CUSHION * 4));
    send(pcm(544, 2, 7), false, 11);
    assertEquals("第二包不再垫", CUSHION + 1088, s.frames());
    // 虚拟机断流后重新准备，格式没变：同一个播放器接着放
    assertTrue(config(48000, 2));
    send(pcm(544, 2, 7), false, 22);
    assertEquals(1, sinks.size());
    assertEquals(CUSHION + 1632, s.frames());
    assertEquals(1, st.opens);
  }

  @Test public void formatChangeReopensThePlayer() {
    config(48000, 2);
    send(pcm(544, 2, 1), false, 0);
    assertTrue(config(8000, 1));
    assertTrue(sinks.get(0).released);
    assertEquals(8000, sinks.get(1).rate);
    assertTrue(send(pcm(96, 1, 1), false, 0));
    assertEquals(8000 * VmSound.CUSHION_MS / 1000 + 96, sinks.get(1).frames());
    p.close();
    assertTrue(sinks.get(1).released);
  }

  @Test public void rejectsWhatIsNotOurs() {
    assertFalse("没有格式就来声音", send(pcm(10, 2, 1), false, 0));
    assertFalse(config(96000, 2));
    assertFalse(config(48000, 6));
    assertFalse("录音还没做", send(msg(1, 0, 1, 48000, 1, 544, 2176), false, 0));
    assertFalse("格式消息太短", send(msg(1, 0, 0, 48000), false, 0));
    assertEquals(0, sinks.size());
    assertTrue(config(48000, 2));
    byte[] m = pcm(10, 2, 1);
    m[0] ^= 1;
    assertFalse("魔数", send(m, false, 0));
    m = pcm(10, 2, 1);
    m[8]++;
    assertFalse("长度对不上", send(m, false, 0));
    m = pcm(1, 1, 1);  // 立体声里来了半帧
    assertFalse(send(m, false, 0));
    assertFalse(p.onMessage(new byte[8], 8, false, 0));
    assertTrue("以后的内核多出来的消息跳过", send(msg(9, seq++, 1, 2, 3), false, 0));
    assertEquals(0, sinks.get(0).frames());
  }

  @Test public void backlogIsDroppedNotDelayed() {
    config(48000, 2);
    FakeSink s = sinks.get(0);
    for (int i = 0; i < 100; i++) send(pcm(544, 2, 1), false, 0);  // 播放头不动：手机这边没在放
    assertEquals(48000 * VmSound.MAX_MS / 1000, s.frames());
    assertTrue(st.dropped > 900_000);
    s.head = s.frames() - 100;  // 恢复以后接着放
    int before = s.frames();
    send(pcm(544, 2, 1), false, 0);
    assertEquals(before + 544, s.frames());
  }

  @Test public void headWrapsAround() {
    config(48000, 1);
    FakeSink s = sinks.get(0);
    // 连着放一天多，32 位的帧数会绕回：排队的帧数还得是对的，不能从此全丢。直接把两个位置设到 2^31 和 2^32 附近
    send(pcm(544, 1, 1), false, 0);
    for (int i = 0; i < 3; i++) {
      try {
        java.lang.reflect.Field w = VmSound.Player.class.getDeclaredField("written");
        w.setAccessible(true);
        int base = i == 0 ? Integer.MAX_VALUE - 10 : i == 1 ? -20 : 5;
        w.setInt(p, base);
        s.head = base - 1000;
      } catch (Exception e) {
        throw new AssertionError(e);
      }
      int before = s.frames();
      send(pcm(544, 1, 1), false, 0);
      send(pcm(544, 1, 1), false, 0);
      assertEquals(before + 1088, s.frames());
    }
    assertEquals(0, st.dropped);
  }

  @Test public void deadPlayerIsReopened() {
    config(48000, 2);
    send(pcm(544, 2, 1), false, 0);
    sinks.get(0).fail = -6;  // ERROR_DEAD_OBJECT：拔了耳机、音频服务重启
    assertTrue("连接不断", send(pcm(544, 2, 1), false, 5000));
    assertTrue(sinks.get(0).released);
    openFails = true;
    assertTrue(send(pcm(544, 2, 1), false, 5011));
    assertTrue(VmSound.error(), VmSound.error().contains("播放器开不了"));
    openFails = false;
    send(pcm(544, 2, 1), false, 5022);
    assertEquals("一秒内不再试", 1, sinks.size());
    send(pcm(544, 2, 1), false, 6100);
    assertEquals(2, sinks.size());
    assertEquals(CUSHION + 544, sinks.get(1).frames());
    assertTrue(sinks.get(1).playing);
    assertNull("好了就不再报", VmSound.error());
    assertEquals(1, st.reopens);
  }

  @Test public void muteAndFocusOnlyChangeTheVolume() {
    config(48000, 2);
    FakeSink s = sinks.get(0);
    send(pcm(480, 2, 500), true, 0);
    assertEquals(0f, s.vol, 0);
    assertEquals("静音时照收照放，取消静音不会断一下", CUSHION + 480, s.frames());
    assertEquals(0, gate.audibleMs);
    send(pcm(480, 2, 500), false, 0);
    assertEquals(1f, s.vol, 0);
    gate.vol = 0f;
    send(pcm(480, 2, 500), false, 0);
    assertEquals(0f, s.vol, 0);
    send(pcm(480, 2, 0), false, 0);
    assertEquals("全零不算有声", 20, gate.audibleMs);
    assertEquals(20, gate.silentMs);
  }

  @Test public void statsTellSilenceFromSoundAndCountLostPackets() {
    assertEquals("虚拟机还没放过声音", st.text(0));
    config(44100, 2);
    send(pcm(441, 2, 0), false, 1000);
    assertTrue(st.text(3000), st.text(3000).contains("收到的全是静音"));
    seq += 3;  // 内核那边队列满，丢了三包
    send(pcm(441, 2, -32768), false, 1000);
    String t = st.text(3000);
    assertTrue(t, t.startsWith("44100 Hz 立体声，放了 1 次、共 0.0 秒，最近一次在 2 秒前，最大音量 100%，"));
    assertTrue(t, t.endsWith("路上丢 3 包"));
  }

  @Test public void kernelArgs() {
    List<String> none = Collections.emptyList();
    assertEquals(Arrays.asList("vmsnd=/c/vmsnd.sock", "vm.prop.ro.config.media_vol_default=12"), VmSound.args("/c/vmsnd.sock", none));
    assertTrue(VmSound.live());
    assertEquals("设置里关了：和没有声卡的旧内核一样", none, VmSound.args(null, none));
    assertFalse(VmSound.live());
    assertEquals("附加参数里写空的 = 不要声卡", none, VmSound.args("/c/s", Collections.singletonList("vmsnd=")));
    assertFalse(VmSound.live());
    assertEquals(Collections.singletonList("vmsnd=/c/s"),
        VmSound.args("/c/s", Collections.singletonList("vm.prop.ro.config.media_vol_default=3")));
  }

  @Test public void digestSectionSaysWhy() {
    assertEquals("==声音==\n设置里关了声音\n", VmSound.section(app));
    VmSound.prepare(app, true);  // Robolectric 里 socket 起不来也没关系，这里只看文字
    VmSound.args(null, Collections.<String>emptyList());
    assertTrue(VmSound.section(app), VmSound.section(app).startsWith("==声音==\n这次开机没有声卡"));
    VmSound.args("/s", Collections.<String>emptyList());
    VmSound.setMuted(true);
    String s = "==声音==\n声卡已交给内核；虚拟机还没放过声音；现在静音（工具面板里关的）";
    assertTrue(VmSound.section(app), VmSound.section(app).startsWith(s));
    VmSound.vmStopped();
    assertFalse("停了以后「静音」没有意义", VmSound.live());
    assertTrue("摘要说的还是刚才那次", VmSound.section(app).startsWith(s));
    VmSound.prepare(app, false);
    assertFalse("下次开机恢复有声", VmSound.muted());
  }

  // ---- 音频焦点 ----

  /** 手机媒体音量是 0：放了一阵有声的才提示，一次开机只说一次；自己点了静音的不说 */
  @Test public void phoneVolumeZeroIsToldOnce() {
    AudioManager am = app.getSystemService(AudioManager.class);
    am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0);
    assertTrue(VmSound.phoneZero(app));
    VmSound.prepare(app, true);
    VmSound.args("/s", Collections.<String>emptyList());
    assertTrue(VmSound.section(app), VmSound.section(app).contains("手机的媒体音量现在是 0"));
    List<String> said = new ArrayList<>();
    VmEngine.Listener l = new VmEngine.Listener() {
      @Override public void onToast(String m) { said.add(m); }
      @Override public void onChange() {}
      @Override public void onResult(String t, String x) {}
      @Override public void onBooted(VmConfig c) {}
    };
    VmEngine.get(app).addListener(l);
    VmSound.Focus f = new VmSound.Focus(app);
    f.played(1500, true);
    shadowOf(android.os.Looper.getMainLooper()).idle();
    assertTrue("点按音这种短的不说", said.isEmpty());
    f.played(1000, true);
    f.played(1000, true);
    shadowOf(android.os.Looper.getMainLooper()).idle();
    assertEquals(1, said.size());
    assertTrue(said.get(0).contains("手机的媒体音量是 0"));
    VmEngine.get(app).removeListener(l);
    am.setStreamVolume(AudioManager.STREAM_MUSIC, 5, 0);
    assertFalse(VmSound.phoneZero(app));
    assertFalse(VmSound.section(app).contains("媒体音量"));
  }

  private ShadowAudioManager audio() {
    return shadowOf(app.getSystemService(AudioManager.class));
  }

  @Test public void focusOnlyAfterThreeSecondsOfRealSound() {
    VmSound.Focus f = new VmSound.Focus(app);
    f.played(2990, true);
    f.played(3000, false);  // 停了 3 秒：之前的不算
    f.played(2990, true);
    assertNull("短提示音不抢", audio().getLastAudioFocusRequest());
    f.played(10, true);
    AudioFocusRequest r = audio().getLastAudioFocusRequest().audioFocusRequest;
    assertEquals(AudioManager.AUDIOFOCUS_GAIN, r.getFocusGain());
    assertEquals(1f, f.volume(), 0);
    f.release();
    assertEquals(r, audio().getLastAbandonedAudioFocusRequest());
  }

  @Test public void losesAndRegainsFocus() {
    VmSound.Focus f = new VmSound.Focus(app);
    f.played(3000, true);
    f.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT);  // 来电
    assertEquals(0f, f.volume(), 0);
    f.regain();
    assertEquals("临时的不抢回来，系统会还", 0f, f.volume(), 0);
    f.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN);
    assertEquals(1f, f.volume(), 0);
    f.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS);  // 开了音乐 App
    assertTrue(f.quiet());
    f.regain();  // 用户回到虚拟机
    assertFalse(f.quiet());
    f.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS);
    f.played(3000, false);
    assertFalse("停过再放也恢复", f.quiet());
    f.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS);
    assertFalse("交回去以后晚到的通知不算", f.quiet());
  }

  @Test public void refusedFocusIsSilentOnlyDuringACall() {
    VmSound.Focus f = new VmSound.Focus(app);
    audio().setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED);
    f.played(3000, true);
    assertEquals("在后台要不到：照常放", 1f, f.volume(), 0);
    app.getSystemService(AudioManager.class).setMode(AudioManager.MODE_IN_CALL);
    f.played(3000, true);
    assertEquals(0f, f.volume(), 0);
    audio().setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED);
    f.played(3000, true);
    assertEquals("打完电话，三秒内恢复", 1f, f.volume(), 0);
  }

  /** 蓝牙耳机、安卓 11 及以前：系统要积够整个缓冲才出声，缓冲可能比积压上限大。要能积够，不然永远没有声音 */
  @Test public void bigOutputBufferStillStarts() {
    config(48000, 2);
    FakeSink s = sinks.get(0);
    s.start = 48000 / 4;  // 250 毫秒
    for (int i = 0; i < 100; i++) send(pcm(544, 2, 1), false, i * 11);
    assertEquals("刚好积够，不多积", s.start, s.frames());
    // 放着放着换了输出设备，门槛变大、播放头停住
    s.head = s.frames();
    s.start = 48000 * VmSound.MAX_MS / 1000;
    for (int i = 0; i < 100; i++) send(pcm(544, 2, 1), false, i * 11);
    assertEquals(s.start, s.frames() - s.head);
    s.start = 48000 / 4;
    for (int i = 0; i < 100; i++) send(pcm(544, 2, 1), false, i * 11);
    assertEquals(s.start, s.frames() - s.head);
  }
}
