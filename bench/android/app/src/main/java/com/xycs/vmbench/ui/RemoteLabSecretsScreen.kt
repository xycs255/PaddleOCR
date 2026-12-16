package com.xycs.vmbench

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.delay

// 令牌与密钥页。令牌：输入框遮盖，保存后只显示末 4 位。密钥：只在生成的那一刻显示一次，点「我已复制，关闭」就再也取不回。
// 所有输入、显示的明文只放在本页的普通状态里；页面离开、App 退到后台、屏幕旋转都会清空。窗口带 FLAG_SECURE。

private const val CLIP_LABEL = "远程测试密钥"

@Composable
fun RemoteLabSecretsScreen() {
  SecureWindow()
  val ctx = LocalContext.current
  val app = ctx.applicationContext
  val info = LabUi.rememberInfo()
  val ctl = remember(app) { LabUi.control(app) }
  val p = LocalPal.current
  val orient = LocalConfiguration.current.orientation

  // 旋转后这几个状态重新开始（明文不跟着留下）
  var input by remember(orient) { mutableStateOf("") }
  var shown by remember(orient) { mutableStateOf<String?>(null) }
  var msg by remember { mutableStateOf("") }
  var msgOk by remember { mutableStateOf(true) }
  var busy by remember { mutableStateOf(false) }
  var copied by remember { mutableIntStateOf(0) }
  val live = info.phase != com.xycs.vmbench.labapp.SessionInfo.Phase.OFF

  // App 退到后台：清掉输入框和显示着的密钥
  DisposableEffect(ctx) {
    val owner = ctx.findActivity() as? LifecycleOwner
    val ob = LifecycleEventObserver { _, e ->
      if (e == Lifecycle.Event.ON_STOP) {
        input = ""
        shown = null
      } else if (e == Lifecycle.Event.ON_START && copied > 0) {
        // 复制完去别处粘贴，回到本 App 时把剪贴板清掉（后台里清不了，所以这里是主要的一道）
        clearOurClip(app)
      }
    }
    owner?.lifecycle?.addObserver(ob)
    onDispose {
      owner?.lifecycle?.removeObserver(ob)
      input = ""
      shown = null
      if (copied > 0) clearOurClip(app)
    }
  }
  // 复制过密钥：60 秒后（页面还在的话）尽力把剪贴板清掉
  LaunchedEffect(copied) {
    if (copied > 0) {
      delay(60_000)
      clearOurClip(app)
    }
  }

  fun say(ok: Boolean, t: String) {
    msgOk = ok
    msg = t
  }

  fun saveToken() {
    val raw = input.trimEnd()
    val e = LabLogic.tokenPrefixError(raw)
    if (e != null) {
      say(false, LabText.reason(e))
      return
    }
    busy = true
    ctl.saveToken(raw) { last4, err ->
      busy = false
      if (err != null) say(false, LabText.reason(err)) else {
        input = ""
        say(true, "已保存 · 末 4 位 $last4")
      }
    }
  }

  fun paste() {
    val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val clip = cm.primaryClip
    val t = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).coerceToText(app).toString().trimEnd() else ""
    input = t
    // 读到的确实是令牌才把剪贴板清掉，别的内容不动
    if (LabLogic.tokenPrefixError(t) == null) clearClip(cm)
  }

  fun makeSecret() {
    busy = true
    ctl.generateKey { k, err ->
      busy = false
      if (err != null || k == null) say(false, LabText.reason(err ?: "timeout")) else {
        shown = k
        say(true, "")
      }
    }
  }

  AppPage(header = { BackHeader("令牌与密钥") }) {
    item("token") {
      Column(Modifier.fillMaxWidth()) {
        SectionLabel("GitHub 令牌", LabLogic.tokenLine(info))
        Box(Modifier.padding(horizontal = Dim.Gutter)) {
          SecretField(input, { input = it }, "粘贴 github_pat_ 开头的令牌", enabled = !busy && !live)
        }
        Spacer(Modifier.height(10.dp))
        Row(Modifier.padding(horizontal = Dim.Gutter), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
          PillButton("粘贴", { paste() }, Modifier.weight(1f), PillKind.Secondary, enabled = !busy && !live)
          PillButton("保存", { saveToken() }, Modifier.weight(1f), enabled = !busy && !live && input.isNotEmpty())
        }
        Spacer(Modifier.height(6.dp))
        T(
          "只接受细粒度令牌，并且只授权给上一页填的那一个私有仓库（权限：Contents 读写）。保存后不会再显示，只留末 4 位。",
          12, p.text3, lineHeight = 17, modifier = Modifier.padding(horizontal = Dim.TextGutter),
        )
        if (msg.isNotEmpty()) {
          Spacer(Modifier.height(10.dp))
          Callout(msg, if (msgOk) Tone.Success else Tone.Danger, if (msgOk) Ic.Check else Ic.Warn, CalloutStyle.Box)
        }
        if (live) {
          Spacer(Modifier.height(10.dp))
          Callout("远程测试开着时不能改令牌和密钥，先关闭。", Tone.Warn, Ic.Warn, CalloutStyle.Box)
        }
      }
    }
    item("secret") {
      Column(Modifier.fillMaxWidth()) {
        SectionLabel("签名密钥", LabLogic.keyLine(info))
        val k = shown
        if (k != null) {
          AppCard(padding = androidx.compose.foundation.layout.PaddingValues(16.dp), borderColor = p.warnBorder) {
            T("只显示这一次", 15, p.text, FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            T("先复制，填到云端环境的变量里（不要发到聊天里）。点「我已复制，关闭」后就再也看不到，只能重新生成（剪贴板里的这份也会同时清掉）。", 12, p.text2, lineHeight = 17)
            Spacer(Modifier.height(10.dp))
            T(
              k, 14, p.consoleText, mono = true, lineHeight = 21,
              modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(p.console).padding(12.dp),
            )
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
              PillButton("复制", {
                copySecret(app, k)
                copied++
              }, Modifier.weight(1f), PillKind.Tint, icon = Ic.Copy, height = 48.dp)
              PillButton("我已复制，关闭", {
                shown = null
                clearOurClip(app)
              }, Modifier.weight(1f), height = 48.dp)
            }
          }
          Spacer(Modifier.height(8.dp))
        }
        Box(Modifier.padding(horizontal = Dim.Gutter)) {
          PillButton(
            if (info.keySet) "重新生成密钥" else "生成密钥", {
              if (info.keySet) {
                val why = "旧密钥会作废：云端环境里对应的变量要同步更新，密钥编号也会加一。"
                AppState.confirm("生成新密钥？", why, "生成", true) { makeSecret() }
              } else makeSecret()
            },
            Modifier.fillMaxWidth(), PillKind.Secondary, enabled = !busy && !live && shown == null,
          )
        }
      }
    }
    item("manage") {
      Column(Modifier.fillMaxWidth()) {
        SectionLabel("管理")
        ListGroup {
          ListRow("加密自检", "把一段测试内容加密再解密一遍，确认手机的密钥库能用", chevron = true, onClick = {
            ctl.selfCheck { r, err -> if (err != null) say(false, "自检没通过：" + LabText.reason(err)) else say(true, "自检通过：" + (r ?: "ok")) }
          })
          ListRow("清除令牌", danger = true, enabled = info.tokenSet && !live, onClick = { confirmClearToken() })
          ListRow("清除密钥", danger = true, enabled = info.keySet && !live, onClick = { confirmClearKey() })
          ListRow("重置全部", "令牌和密钥都清掉（含手机密钥库里的那把）", danger = true, enabled = !live, divider = false, onClick = {
            val why = "令牌和密钥都会从手机上删除，云端助手立刻不能再用；要再开启需要重新填写和生成。"
            AppState.confirm("重置全部？", why, "重置", true) {
              ctl.resetAll { _, err -> if (err != null) say(false, LabText.reason(err)) else say(true, "已全部清除") }
              shown = null
              input = ""
            }
          })
        }
      }
    }
    item("howto") {
      Column(Modifier.fillMaxWidth().padding(horizontal = Dim.TextGutter, vertical = 16.dp)) {
        T("云端设置（3 步）", 13, p.text2, FontWeight.Medium)
        Spacer(Modifier.height(6.dp))
        T(
          "1. 在 GitHub 上建一个私有仓库，名字和上一页填的一致。\n" +
            "2. 建一个只授权给这个仓库、权限是 Contents 读写的细粒度令牌，粘贴到上面保存。\n" +
            "3. 把上面生成的密钥填进云端环境变量 VMLAB_KEY（不要发到聊天里）。",
          12, p.text3, lineHeight = 18,
        )
      }
    }
  }
}

private fun copySecret(app: Context, k: String) {
  val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
  val clip = ClipData.newPlainText(CLIP_LABEL, k)
  // 安卓 13 起：标成敏感内容，键盘和剪贴板预览会把它遮住
  if (Build.VERSION.SDK_INT >= 33) {
    clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
  }
  cm.setPrimaryClip(clip)
}

private fun clearOurClip(app: Context) {
  try {
    val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    // 只清我们放进去的那一份，不动用户后来复制的东西
    if (cm.primaryClipDescription?.label?.toString() == CLIP_LABEL) clearClip(cm)
  } catch (e: Exception) {  // 清不掉就算了
  }
}

private fun clearClip(cm: ClipboardManager) {
  try {
    if (Build.VERSION.SDK_INT >= 28) cm.clearPrimaryClip() else cm.setPrimaryClip(ClipData.newPlainText("", ""))
  } catch (e: Exception) {  // 尽力而为
  }
}
