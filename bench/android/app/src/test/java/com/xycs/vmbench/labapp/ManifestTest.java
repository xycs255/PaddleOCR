package com.xycs.vmbench.labapp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 清单：labapp 组件不导出、没有 intent-filter、LabService 在 :lab 进程且是 specialUse 前台服务；备份关闭；权限没有悄悄增加。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {35})
public class ManifestTest {
  private static final String PKG = "com.xycs.vmbench";

  private ServiceInfo service(String cls) throws Exception {
    Context c = RuntimeEnvironment.getApplication();
    return c.getPackageManager().getServiceInfo(new ComponentName(PKG, cls), PackageManager.GET_META_DATA);
  }

  @Test
  public void labServiceRunsInItsOwnProcessAsASpecialUseForegroundService() throws Exception {
    ServiceInfo si = service("com.xycs.vmbench.labapp.proc.LabService");
    assertTrue("进程名 " + si.processName, si.processName.endsWith(":lab"));
    assertFalse(si.exported);
    assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, si.getForegroundServiceType());
  }

  @Test
  public void engineServiceIsInTheMainProcessAndNotExported() throws Exception {
    ServiceInfo si = service("com.xycs.vmbench.labapp.engine.EngineCommandService");
    assertFalse(si.exported);
    assertEquals(PKG, si.processName);
  }

  @Test
  public void backupIsOffAndNoLabComponentIsReachableImplicitly() throws Exception {
    Context c = RuntimeEnvironment.getApplication();
    ApplicationInfo ai = c.getApplicationInfo();
    assertEquals("allowBackup 必须关", 0, ai.flags & ApplicationInfo.FLAG_ALLOW_BACKUP);
    PackageInfo pi = c.getPackageManager().getPackageInfo(PKG, PackageManager.GET_SERVICES);
    int labComponents = 0;
    for (ServiceInfo si : pi.services) {
      if (!si.name.contains(".labapp.")) continue;
      labComponents++;
      assertFalse(si.name, si.exported);
    }
    assertEquals(2, labComponents);
    // 用实验室相关的动作做隐式查询：一个都查不到
    for (String a : new String[] {LabProtocol.ACTION_START, LabProtocol.ACTION_STOP}) {
      List<?> r = c.getPackageManager().queryIntentServices(new Intent(a), 0);
      assertTrue(a, r.isEmpty());
    }
  }

  @Test
  public void permissionsHaveNotGrown() throws Exception {
    Context c = RuntimeEnvironment.getApplication();
    PackageInfo pi = c.getPackageManager().getPackageInfo(PKG, PackageManager.GET_PERMISSIONS);
    Set<String> want = new HashSet<String>(Arrays.asList("INTERNET", "ACCESS_NETWORK_STATE", "FOREGROUND_SERVICE",
        "FOREGROUND_SERVICE_SPECIAL_USE", "POST_NOTIFICATIONS", "WAKE_LOCK",
        // v146「隐私权限」：虚拟机里的定位、相机，默认关，用户选了才问
        "ACCESS_COARSE_LOCATION", "ACCESS_FINE_LOCATION", "FOREGROUND_SERVICE_LOCATION",
        "CAMERA",
        // v169「震动」：虚拟机要震时手机跟着震，只在画面开着时；安装时就给，不弹窗
        "VIBRATE"));
    Set<String> got = new HashSet<String>();
    assertNotNull(pi.requestedPermissions);
    for (String p : pi.requestedPermissions) {
      // androidx 自己声明的「本包私有」权限（动态广播接收器不导出）不算新增
      if (p.startsWith(PKG + ".")) continue;
      got.add(p.replace("android.permission.", ""));
    }
    // 合并清单可能带进依赖库自己声明的权限（本项目目前没有）；只要求现有集合都在、且除了上面写明的，没有任何看起来像「root/相机/定位/通讯录/忽略电池优化」的新权限
    assertTrue("缺少 " + want, got.containsAll(want));
    for (String p : got) {
      if (want.contains(p)) continue;
      assertFalse("多出权限 " + p, p.contains("CAMERA") || p.contains("LOCATION") || p.contains("CONTACTS") || p.contains("BATTERY_OPTIMIZATIONS")
          || p.contains("SUPERUSER") || p.contains("SYSTEM_ALERT") || p.contains("RECORD_AUDIO") || p.contains("READ_SMS"));
    }
    assertEquals("权限集合应与基线完全一致: " + got, want, got);
  }
}
