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
 * 「后台常驻通知」：虚拟手机开着时跑一个前台服务，切到别的 App 时系统不轻易杀这个进程（虚拟机是它的子进程）。
 * 设置里可以关。另外负责「开机完成」的通知。
 */
public class VmService extends Service {
  private static final String CH_RUN = "vm-run", CH_DONE = "vm-done";
  private static final int ID_RUN = 1, ID_DONE = 2;

  /** 前台服务现在是什么情况（给诊断摘要的「宿主状态」用：进程在后台被判成「缓存」就是这个服务没起来） */
  static volatile String note = "还没请求过";
  /** 请求过启动、onStartCommand 还没走完 startForeground */
  private static volatile boolean starting;

  /** 按虚拟机的状态和设置开 / 关前台服务 */
  public static void update(Context c) {
    VmEngine e = VmEngine.get(c);
    boolean want = e.working();
    boolean pref = VmStore.get(c).prefs().getBoolean("fgService", true);
    if (want && !pref) note = "设置里关了「后台常驻通知」，没有前台服务";
    want &= pref;
    Intent i = new Intent(c, VmService.class);
    try {
      if (want) {
        starting = true;
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
        else c.startService(i);
        if (note.startsWith("还没") || note.startsWith("已停") || note.startsWith("设置里")) note = "已请求启动，等 startForeground";
      } else {
        // 刚请求启动、还没走到 startForeground 就 stopService，系统会判违规让 App 崩溃：这种交给 onStartCommand 自己停
        if (!starting) c.stopService(i);
        if (!note.startsWith("设置里")) note = "已停（虚拟机没在跑）";
      }
    } catch (Exception ex) {
      starting = false;  // 在后台时安卓 12 起不让开前台服务：这次就算了
      note = "startForegroundService 失败：" + ex;
    }
  }

  private static void channels(Context c) {
    if (Build.VERSION.SDK_INT < 26) return;
    NotificationManager nm = c.getSystemService(NotificationManager.class);
    nm.createNotificationChannel(new NotificationChannel(CH_RUN, "虚拟手机运行中", NotificationManager.IMPORTANCE_LOW));
    nm.createNotificationChannel(new NotificationChannel(CH_DONE, "开机完成", NotificationManager.IMPORTANCE_DEFAULT));
  }

  private static PendingIntent open(Context c) {
    Intent i = new Intent(c, VmActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
    return PendingIntent.getActivity(c, 0, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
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
        .setSmallIcon(android.R.drawable.stat_sys_download_done)
        .setContentTitle("「" + vm.name + "」开机完成")
        .setContentText("点这里进入")
        .setContentIntent(open(c))
        .setAutoCancel(true)
        .build();
    c.getSystemService(NotificationManager.class).notify(ID_DONE, n);
  }

  /** 开完机以后意外停了（被系统杀掉、内核崩溃）：App 可能在后台，弹提示看不到 */
  public static void notifyStopped(Context c, VmConfig vm, String why) {
    channels(c);
    if (Build.VERSION.SDK_INT >= 33
        && c.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
      return;
    Notification n = builder(c, CH_DONE)
        .setSmallIcon(android.R.drawable.stat_notify_error)
        .setContentTitle("「" + vm.name + "」意外停止了")
        .setContentText(why)
        .setStyle(new Notification.BigTextStyle().bigText(why))
        .setContentIntent(open(c))
        .setAutoCancel(true)
        .build();
    c.getSystemService(NotificationManager.class).notify(ID_DONE, n);
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    channels(this);
    VmEngine e = VmEngine.get(this);
    VmConfig c = e.current;
    String name = c != null ? c.name : "虚拟手机";
    boolean vm = e.running() || e.busy;
    String title = vm ? "「" + name + "」" + (e.booted() ? "运行中" : "开机中")
        : e.downloading ? "正在下载系统" : e.importingSys ? "正在导入系统" : e.job != null ? "正在" + e.job : "正在收尾";
    Notification n = builder(this, CH_RUN)
        .setSmallIcon(android.R.drawable.ic_menu_manage)
        .setContentTitle(title)
        .setContentText(vm ? "点这里回到虚拟手机" : "做完会自动消失，点这里看进度")
        .setContentIntent(open(this))
        .setOngoing(true)
        .build();
    try {
      if (Build.VERSION.SDK_INT >= 34) startForeground(ID_RUN, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
      else startForeground(ID_RUN, n);
      note = "前台服务在运行（startForeground 成功"
          + (getSystemService(NotificationManager.class).areNotificationsEnabled() ? "）" : "，但通知被关了）");
    } catch (Throwable t) {
      note = "startForeground 失败：" + t;
    }
    starting = false;
    if (!e.working()) stopSelf(startId);  // 请求之后活已经做完了
    return START_NOT_STICKY;
  }

  @Override
  public void onDestroy() {
    note = "前台服务被停掉了（onDestroy）";
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }
}
