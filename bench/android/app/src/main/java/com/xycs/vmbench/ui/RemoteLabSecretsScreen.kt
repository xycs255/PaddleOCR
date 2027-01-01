package com.xycs.vmbench

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.delay

// 令牌与密钥页。令牌：输入框遮盖，保存后只显示末 4 位。密钥：只在生成的那一刻显示一次，点「已复制，关闭」就再也取不回。
// 所有输入、显示的明文只放在本页的普通状态里；页面离开、App 退到后台、屏幕旋转都会清空。窗口带 FLAG_SECURE。

private const val CLIP_LABEL = "远程测试密钥"

@Composable
fun RemoteLabSecretsScreen() {
  SecureWindow()
  val ctx = LocalContext.current
  val app = ctx.applicationContext
  val info = LabUi.rememberInfo()
  val ctl = remember(app) { LabUi.control(app) }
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
        say(true, Words.get(R.string.setting_rs_saved, last4))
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

  SubPage(stringResource(R.string.setting_rs_title)) {
    item("token") {
      Column(verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
        GroupLabel(stringResource(R.string.setting_rs_token), right = LabLogic.tokenLine(info))
        SecretField(input, { input = it }, stringResource(R.string.setting_rs_hint), enabled = !busy && !live)
        Two(
          bigText(), { GlassButton(stringResource(R.string.setting_rs_paste), { paste() }, it, enabled = !busy && !live) },
          { MainButton(stringResource(R.string.setting_btn_save), { saveToken() }, it, enabled = !busy && !live && input.isNotEmpty()) },
        )
        NoteText(stringResource(R.string.setting_rs_note))
        if (msg.isNotEmpty()) LabNote(msg, msgOk, Modifier.padding(horizontal = 16.dp))
        if (live) LabNote(stringResource(R.string.setting_rs_live), modifier = Modifier.padding(horizontal = 16.dp))
      }
    }
    item("secret") {
      Column(verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
        GroupLabel(stringResource(R.string.setting_rs_key), right = LabLogic.keyLine(info))
        val k = shown
        if (k != null) GlassCard(gap = 10.dp) {
          CardHead(stringResource(R.string.setting_rs_once), stringResource(R.string.setting_rs_once_sub))
          RawBox(k)
          Two(
            bigText(), {
              GlassButton(stringResource(R.string.setting_t_copy), {
                copySecret(app, k)
                copied++
              }, it)
            },
            {
              GlassButton(stringResource(R.string.setting_rs_close), {
                shown = null
                clearOurClip(app)
              }, it)
            },
          )
        }
        GlassButton(stringResource(if (info.keySet) R.string.setting_rs_remake else R.string.setting_rs_make), {
          val again = info.keySet
          if (again) AppState.confirm(Words.get(R.string.setting_rs_make_ask), Words.get(R.string.setting_rs_make_body), Words.get(R.string.setting_rs_make_yes), danger = true) { makeSecret() }
          else makeSecret()
        }, Modifier.fillMaxWidth(), enabled = !busy && !live && shown == null)
      }
    }
    item("manage") {
      Column(verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
        GroupLabel(stringResource(R.string.setting_rs_manage))
        GlassGroup {
          GlassRow(stringResource(R.string.setting_rs_check), onClick = {
            ctl.selfCheck { _, err -> if (err != null) say(false, Words.get(R.string.setting_rs_check_bad, LabText.reason(err))) else say(true, Words.get(R.string.setting_rs_check_ok)) }
          })
          GlassRow(stringResource(R.string.setting_rl_token_clear), red = true, arrow = false, enabled = info.tokenSet && !live, onClick = { confirmClearToken() })
          GlassRow(stringResource(R.string.setting_rl_key_clear), red = true, arrow = false, enabled = info.keySet && !live, onClick = { confirmClearKey() })
          GlassRow(stringResource(R.string.setting_rs_reset), sub = stringResource(R.string.setting_rs_reset_sub), red = true, arrow = false, enabled = !live, onClick = {
            AppState.confirm(Words.get(R.string.setting_rs_reset_ask), Words.get(R.string.setting_rs_reset_body), Words.get(R.string.setting_rs_reset_yes), true) {
              ctl.resetAll { _, err -> if (err != null) say(false, LabText.reason(err)) else say(true, Words.get(R.string.setting_rs_reset_done)) }
              shown = null
              input = ""
            }
          })
        }
      }
    }
    item("howto") {
      Column(verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
        GroupLabel(stringResource(R.string.setting_rs_cloud))
        GlassCard(gap = 10.dp) {
          listOf(R.string.setting_rs_step1, R.string.setting_rs_step2, R.string.setting_rs_step3).forEachIndexed { i, t ->
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
              StepDot(false, false, i + 1)
              Txt(stringResource(t), Ty.Body, modifier = Modifier.weight(1f))
            }
          }
        }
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
