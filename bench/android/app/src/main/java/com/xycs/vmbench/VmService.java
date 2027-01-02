package com.xycs.vmbench;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/**
 * 「留在后台」：虚拟手机开着时跑一个前台服务，切到别的 App 时系统不轻易杀这个进程（虚拟机是它的子进程）。
 * 设置里可以关。下载、导入系统、复制时也用它。另外负责「开机完成」「系统下好了」这些做完了的提醒。
 */
public class VmService extends Service {
  private static final String CH_RUN = "vm-run", CH_DONE = "vm-done";
  private static final int ID_RUN = 1, ID_DONE = 2, ID_CRASH = 3;
  static final String ACTION_STOP = "com.xycs.vmbench.STOP_VM";
  /** VmActivity 认的去向：直接进虚拟机画面、「和真机对比」那一页 */
  static final String EXTRA_OPEN = "open", OPEN_SCREEN = "screen", OPEN_GAP = "gap";

  /** 前台服务现在是什么情况（给诊断摘要的「宿主状态」用：进程在后台被判成「缓存」就是这个服务没起来） */
  static volatile String note = "还没请求过";
  /** 请求过启动、onStartCommand 还没走完 startForeground */
  private static volatile boolean starting;
  /** 服务已经在前台：之后只换通知内容，不再请求启动（App 在后台时安卓 12 起会拒绝） */
  private static volatile boolean up;
  private static volatile long lastProgress;
  /** 现在这个前台服务带着「定位」这一类（带上了，切到后台虚拟机里的 App 才接着有位置） */
  private static volatile boolean located;
  /** 界面看得见。安卓 14 起只有这时才能给前台服务加上「定位」 */
  static volatile boolean visible;

  /** 按虚拟机的状态和设置开 / 关前台服务 */
  public static void update(Context c) {
    VmEngine e = VmEngine.get(c);
    boolean want = e.working();
    boolean pref = VmStore.get(c).prefs().getBoolean("fgService", true);
    if (want && !pref) note = "设置里关了「留在后台」，没有前台服务";
    want &= pref;
    Intent i = new Intent(c, VmService.class);
    try {
      if (want && up && (!visible || located == e.wantsLocation())) {
        c.getSystemService(NotificationManager.class).notify(ID_RUN, running(c));
      } else if (want) {
        starting = true;
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
        else c.startService(i);
        if (note.startsWith("还没") || note.startsWith("已停") || note.startsWith("设置里")) note = "已请求启动，等 startForeground";
      } else {
        // 刚请求启动、还没走到 startForeground 就 stopService，系统会判违规让 App 崩溃：这种交给 onStartCommand 自己停
        if (!starting) {
          up = false;
          c.stopService(i);
        }
        if (!note.startsWith("设置里")) note = "已停（虚拟机没在跑）";
      }
    } catch (Exception ex) {
      starting = false;  // 在后台时安卓 12 起不让开前台服务：这次就算了
      note = "startForegroundService 失败：" + ex;
    }
  }

  /** 下载 / 导入有了新进度：换通知上的百分比，最多 2 秒一次。哪个线程调都行 */
  static void progress(Context c) {
    long now = android.os.SystemClock.elapsedRealtime();
    if (!up || now - lastProgress < 2000) return;
    lastProgress = now;
    try {
      c.getSystemService(NotificationManager.class).notify(ID_RUN, running(c));
    } catch (Exception ignored) {
    }
  }

  /** 每次都建一遍：渠道已经有了时系统只更新名字，换了语言也跟得上 */
  private static void channels(Context c) {
    Words.init(c);
    if (Build.VERSION.SDK_INT < 26) return;
    NotificationManager nm = c.getSystemService(NotificationManager.class);
    nm.createNotificationChannel(new NotificationChannel(CH_RUN, Words.get(R.string.engine_ch_run), NotificationManager.IMPORTANCE_LOW));
    nm.createNotificationChannel(new NotificationChannel(CH_DONE, Words.get(R.string.engine_ch_done), NotificationManager.IMPORTANCE_DEFAULT));
  }

  /** 打开 App；toScreen = 直接进虚拟机画面（两种用不同的 requestCode，不然系统当成同一个） */
  private static PendingIntent open(Context c, boolean toScreen) {
    Intent i = new Intent(c, VmActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
    if (toScreen) i.putExtra(EXTRA_OPEN, OPEN_SCREEN);
    return PendingIntent.getActivity(c, toScreen ? 1 : 0, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
  }

  private static Notification.Action action(Context c, int icon, String text, PendingIntent pi) {
    return new Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(c, icon), text, pi).build();
  }

  @SuppressWarnings("deprecation")
  private static Notification.Builder builder(Context c, String ch) {
    return Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, ch) : new Notification.Builder(c);
  }

  /** 开机完成的通知（设置里「开机完成时通知我」） */
  public static void notifyBooted(Context c, VmConfig vm) {
    channels(c);
    if (Build.VERSION.SDK_INT >= 33
        && c.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
      return;
    Notification n = builder(c, CH_DONE)
        .setSmallIcon(R.drawable.ic_stat_vm)
        .setContentTitle(Words.get(R.string.engine_done_boot, vm.name))
        .setContentText(Words.get(R.string.engine_note_to_screen))
        .setContentIntent(open(c, true))
        .setAutoCancel(true)
        .build();
    c.getSystemService(NotificationManager.class).notify(ID_DONE, n);
  }

  /** 下载这种长活做完了：人在 App 里自己看得到，只有在别处时才发。title、text 是引擎的中文原话，这里换成给人看的 */
  static void notifyDone(Context c, String title, String text) {
    android.app.ActivityManager.RunningAppProcessInfo me = new android.app.ActivityManager.RunningAppProcessInfo();
    android.app.ActivityManager.getMyMemoryState(me);
    if (me.importance == android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) return;
    channels(c);
    if (Build.VERSION.SDK_INT >= 33
        && c.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
      return;
    Notification n = builder(c, CH_DONE)
        .setSmallIcon(R.drawable.ic_stat_vm)
        .setContentTitle(Say.of(title))
        .setContentText(Say.of(text))
        .setContentIntent(open(c, false))
        .setAutoCancel(true)
        .build();
    c.getSystemService(NotificationManager.class).notify(ID_DONE, n);
  }

  /** 开完机以后意外停了（被系统杀掉、内核崩溃）：App 可能在后台，弹提示看不到 */
  public static void notifyStopped(Context c, VmConfig vm, String why) {
    notifyBad(c, Words.get(R.string.engine_bad_stopped, vm.name), why, ID_DONE);
  }

  /** 还开着，但看得出开不到桌面了：不用再等 */
  static void notifyFailed(Context c, VmConfig vm, String why) {
    notifyBad(c, Words.get(R.string.engine_bad_stuck, vm.name), why, ID_DONE);
  }

  static void cancelFailed(Context c) {
    c.getSystemService(NotificationManager.class).cancel(ID_DONE);
  }

  /** 到桌面以后有东西反复崩：停了谁、没停谁、放回了谁（{@link CrashWatch}）。what 是标题里名字后面那半句，带着「」」 */
  static void notifyCrash(Context c, VmConfig vm, String what, String why) {
    notifyBad(c, Say.of("「" + vm.name + what), why, ID_CRASH);
  }

  private static void notifyBad(Context c, String title, String reason, int id) {
    channels(c);
    String why = Say.of(reason);
    if (Build.VERSION.SDK_INT >= 33
        && c.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
      return;
    Notification n = builder(c, CH_DONE)
        .setSmallIcon(R.drawable.ic_stat_vm)
        .setContentTitle(title)
        .setContentText(why)
        .setStyle(new Notification.BigTextStyle().bigText(why))
        .setContentIntent(open(c, false))
        .setAutoCancel(true)
        .build();
    c.getSystemService(NotificationManager.class).notify(id, n);
  }

  /** 在忙的事，后面带百分之几 */
  private static String pct(String what, long done, long all) {
    return all > 0 && done >= 0 ? Words.get(R.string.engine_note_pct, what, String.valueOf(Math.min(100, done * 100 / all))) : what;
  }

  /** 常驻通知现在该是什么样：虚拟机开着时带「打开画面」「关机」；没开着就写在忙什么、到百分之几 */
  static Notification running(Context x) {
    channels(x);
    VmEngine e = VmEngine.get(x);
    VmConfig c = e.active();
    String name = c != null ? c.name : Words.get(R.string.engine_vm);
    boolean vm = e.running() || e.busy, booted = e.booted(), closing = e.running() && e.shuttingDown;
    String[] t = vm && !closing ? e.trialLine(c) : null;  // 自己试：中间会重启，先不让进画面
    if (t != null) booted = false;
    String title = t != null ? Words.get(e.running() ? R.string.engine_note_trying : R.string.engine_note_try_wait, name)
        : vm ? Words.get(closing ? R.string.engine_note_closing : booted ? R.string.engine_note_running : R.string.engine_note_booting, name)
        : e.downloading ? pct(e.canPause() ? Words.get(R.string.engine_note_getting) : Words.get(R.string.engine_note_image, Say.of(e.dlWhat)), e.dlDone, e.dlTotal)
        : e.gsi.active ? pct(Words.get(R.string.engine_note_gsi, e.gsi.name(), Say.of(e.gsi.what)), e.gsi.done, e.gsi.total)
        : e.rom.phase == RomScan.Phase.UNPACK ? pct(Words.get(R.string.engine_note_unpack), e.rom.percent, 100)
        : e.importingSys ? pct(Words.get(R.string.engine_note_importing), e.sysDone, e.sysAll)
        : e.job != null ? pct(Words.get(R.string.engine_note_job, Say.of(e.job)), e.jobDone, e.jobAll)
        : e.gap.busy ? Say.of(Gap.TITLE)
        : e.direct.active() && !e.rom.busy() ? (e.direct.resting ? Words.get(R.string.engine_note_direct_wait, Say.of(RunMode.DIRECT_TITLE)) : pct(Words.get(R.string.engine_note_direct, Say.of(RunMode.DIRECT_TITLE)), e.direct.percent, 100))
        : e.rom.busy() ? (e.rom.phase == RomScan.Phase.COPY ? pct(Words.get(R.string.engine_note_copy), e.rom.done, e.rom.all) : pct(Words.get(R.string.engine_note_check), e.rom.percent, 100))
        : Words.get(R.string.engine_note_finishing);
    String text = t != null ? Say.of(t[0]) : vm && booted && !closing ? Words.get(R.string.engine_note_to_screen)
        : !vm && e.downloading && e.dlNote != null ? Say.of(e.dlNote) : !vm && !e.downloading && e.gsi.active && e.gsi.note != null ? Say.of(e.gsi.note)
        : Words.get(R.string.engine_note_to_app);
    Notification.Builder b = builder(x, CH_RUN)
        .setSmallIcon(R.drawable.ic_stat_vm)
        .setContentTitle(title)
        .setContentText(text)
        .setContentIntent(open(x, booted && !closing))
        .setOnlyAlertOnce(true)
        .setOngoing(true);
    if (t != null) b.setStyle(new Notification.BigTextStyle().bigText(text + "\n"
        + (t[1].isEmpty() ? "" : Words.get(R.string.engine_note_last, Say.of(t[1])) + "\n") + Words.get(R.string.engine_note_now, Say.of(t[2]))));
    if (booted && !closing) b.addAction(action(x, android.R.drawable.ic_menu_view, Words.get(R.string.engine_act_screen), open(x, true)));
    if (e.stoppable()) {
      Intent stop = new Intent(x, VmService.class).setAction(ACTION_STOP);
      b.addAction(action(x, android.R.drawable.ic_lock_power_off, Words.get(t != null ? R.string.engine_act_halt : R.string.engine_act_off),
          PendingIntent.getService(x, 2, stop, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)));
    }
    return b.build();
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    VmEngine e = VmEngine.get(this);
    // 通知上的「关机」：正常关机。已经在关了就不理（再调一次 shutdown 是强制停止，手抖连点两下不该拔电源）
    if (intent != null && ACTION_STOP.equals(intent.getAction()) && e.stoppable()) e.shutdown();
    Notification n = running(this);
    try {
      foreground(n, e.wantsLocation());
      up = true;
      note = "前台服务在运行（startForeground 成功"
          + (getSystemService(NotificationManager.class).areNotificationsEnabled() ? "）" : "，但通知被关了）");
    } catch (Throwable t) {
      note = "startForeground 失败：" + t;
    }
    starting = false;
    if (!e.working()) {  // 请求之后活已经做完了
      up = false;
      stopSelf(startId);
    }
    return START_NOT_STICKY;
  }

  /** 平时只有「特殊用途」；这台要用手机的定位、用户也允许了，才加上「定位」 */
  private void foreground(Notification n, boolean loc) {
    located = false;
    if (Build.VERSION.SDK_INT < 29) {
      startForeground(ID_RUN, n);
      return;
    }
    int base = Build.VERSION.SDK_INT >= 34 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE : 0;
    if (loc) {
      try {
        startForeground(ID_RUN, n, base | ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
        located = true;
        return;
      } catch (SecurityException | IllegalStateException e) {
        // 权限刚被收回，或者人不在 App 里：照平常的来，回到 App 时再试
      }
    }
    startForeground(ID_RUN, n, base);
  }

  @Override
  public void onDestroy() {
    up = false;
    located = false;
    note = "前台服务被停掉了（onDestroy）";
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }
}
