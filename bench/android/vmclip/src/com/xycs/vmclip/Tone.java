package com.xycs.vmclip;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Looper;

/** 自检用：在虚拟机里放一声「滴」（0.6 秒，声音不大），走安卓正常的放音路径。放完退出码 0，放不了把原因写到标准错误 */
public final class Tone {
  static final int RATE = 48000, FRAMES = RATE * 6 / 10;

  private Tone() {}

  /** 立体声 16 位正弦，头尾各 20 毫秒渐强渐弱，免得「啪」一下 */
  static short[] pcm() {
    short[] b = new short[FRAMES * 2];
    int ramp = RATE / 50;
    for (int i = 0; i < FRAMES; i++) {
      double g = Math.min(1, Math.min(i, FRAMES - 1 - i) / (double) ramp);
      b[i * 2] = b[i * 2 + 1] = (short) (6000 * g * Math.sin(2 * Math.PI * 880 * i / RATE));
    }
    return b;
  }

  public static void main(String[] args) {
    int rc = 1;
    try {
      if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
      short[] b = pcm();
      AudioTrack t = new AudioTrack.Builder()
          .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
          .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
              .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
          .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(b.length * 2).build();
      int n = t.write(b, 0, b.length);
      if (n != b.length) throw new IllegalStateException("写不进去 " + n);
      t.play();
      // 声卡没在走的话位置一直不动，等 5 秒就算没放出来。放完后有的版本会把位置归零，所以记最大的
      long end = System.nanoTime() + 5_000_000_000L;
      int at = 0;
      while (at < FRAMES && System.nanoTime() < end) {
        Thread.sleep(50);
        int p = t.getPlaybackHeadPosition();
        if (p < at) break;
        at = p;
      }
      t.release();
      if (at < FRAMES / 2) throw new IllegalStateException("开始放了但没有往前走 " + at + "/" + FRAMES);
      rc = 0;
    } catch (Throwable e) {
      System.err.println((e.getClass().getSimpleName() + " " + e.getMessage()).replace('\n', ' '));
    }
    System.err.flush();
    System.exit(rc);
  }
}
