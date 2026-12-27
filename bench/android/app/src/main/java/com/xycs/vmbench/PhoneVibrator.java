package com.xycs.vmbench;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;

/** {@link VibHub} 的手机这一端：手机的马达。短的按「触感」、长的按「媒体」报给手机，手机自己的触感开关、振动强度照样管得着 */
final class PhoneVibrator implements VibHub.Motor {
  /** 手机照实说会不会的几个效果（安卓 11 起能问） */
  private static final int[] EFFECTS = {0 /* CLICK */, 1 /* DOUBLE_CLICK */, 2 /* TICK */, 5 /* HEAVY_CLICK */};

  private final Context ctx;
  private final Vibrator v;
  private Handler h;

  PhoneVibrator(Context c) {
    ctx = c;
    VibratorManager m = Build.VERSION.SDK_INT >= 31 ? c.getSystemService(VibratorManager.class) : null;
    v = m != null ? m.getDefaultVibrator() : (Vibrator) c.getSystemService(Context.VIBRATOR_SERVICE);
  }

  @Override
  public VibHub.Can can() {
    try {
      if (v == null || !v.hasVibrator()) return null;
      int fx = 0;
      int[] prims = new int[VibHub.PRIMS];
      if (Build.VERSION.SDK_INT >= 30) {
        int[] yes = v.areEffectsSupported(EFFECTS);
        for (int i = 0; i < yes.length; i++) if (yes[i] == Vibrator.VIBRATION_EFFECT_SUPPORT_YES) fx |= 1 << EFFECTS[i];
      }
      if (Build.VERSION.SDK_INT >= 31) {  // 多长要 12 起才问得到；8 号（LOW_TICK）也是 12 才有
        int[] ids = new int[VibHub.PRIMS - 1];
        for (int i = 0; i < ids.length; i++) ids[i] = i + 1;
        boolean[] yes = v.arePrimitivesSupported(ids);
        int[] ms = v.getPrimitiveDurations(ids);
        for (int i = 0; i < ids.length; i++) if (yes[i]) prims[ids[i]] = ms[i];
      }
      return new VibHub.Can(Build.VERSION.SDK_INT >= 26 && v.hasAmplitudeControl(), fx, prims);
    } catch (RuntimeException e) {
      return null;
    }
  }

  @Override
  public void once(int ms, int amp, boolean touch) {
    if (Build.VERSION.SDK_INT >= 26) play(VibrationEffect.createOneShot(ms, amp), touch);
    else v.vibrate(ms, audio(touch));
  }

  @Override
  public void effect(int fx) {
    if (Build.VERSION.SDK_INT >= 29) play(VibrationEffect.createPredefined(fx), true);
  }

  @Override
  public void mix(int[] delay, int[] prim, float[] scale) {
    if (Build.VERSION.SDK_INT < 30) return;
    VibrationEffect.Composition c = VibrationEffect.startComposition();
    for (int i = 0; i < prim.length; i++) c.addPrimitive(prim[i], scale[i], delay[i]);
    play(c.compose(), true);
  }

  private void play(VibrationEffect e, boolean touch) {
    if (Build.VERSION.SDK_INT >= 33) v.vibrate(e, VibrationAttributes.createForUsage(touch ? VibrationAttributes.USAGE_TOUCH : VibrationAttributes.USAGE_MEDIA));
    else if (Build.VERSION.SDK_INT >= 26) v.vibrate(e, audio(touch));
  }

  private static AudioAttributes audio(boolean touch) {
    return new AudioAttributes.Builder().setUsage(touch ? AudioAttributes.USAGE_ASSISTANCE_SONIFICATION : AudioAttributes.USAGE_MEDIA).build();
  }

  @Override
  public void cancel() {
    v.cancel();
  }

  @Override
  public boolean silent() {
    AudioManager a = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
    return a != null && a.getRingerMode() == AudioManager.RINGER_MODE_SILENT;
  }

  @Override
  public boolean shown() {
    return VmService.visible && VmGfx.hasSurface();
  }

  private synchronized Handler handler() {
    if (h == null) {
      HandlerThread t = new HandlerThread("vm-vibrator", Process.THREAD_PRIORITY_DISPLAY);
      t.setDaemon(true);
      t.start();
      h = new Handler(t.getLooper());
    }
    return h;
  }

  @Override
  public void post(Runnable r, long delayMs) {
    handler().postDelayed(r, delayMs);
  }

  @Override
  public void cancel(Runnable r) {
    handler().removeCallbacks(r);
  }

  @Override
  public long now() {
    return SystemClock.uptimeMillis();
  }

  @Override
  public long nano() {
    return System.nanoTime();
  }

  @Override
  public long wall() {
    return System.currentTimeMillis();
  }
}
