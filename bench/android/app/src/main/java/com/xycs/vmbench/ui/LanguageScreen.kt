package com.xycs.vmbench

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource

// 设置 › 语言（样稿 GLang）。选了马上换，不动引擎；怎么存、怎么换见 Words.java。

/** 设置里那一行的值 */
@Composable
internal fun langNow(): String {
  val ctx = LocalContext.current
  val tag = remember(LocalConfiguration.current) { Words.chosen(ctx) }
  return stringResource(when (tag) {
    Words.ZH -> R.string.base_lang_zh
    Words.EN -> R.string.base_lang_en
    else -> R.string.base_lang_system
  })
}

@Composable
fun LanguageScreen() {
  val ctx = LocalContext.current
  val look = LocalConfiguration.current
  val now = remember(look) { Words.chosen(ctx) }
  // 跟随系统会是哪个：手机是中文就是中文，别的语言都是英文
  val phone = remember(look) { Words.phone(ctx) }
  val sys = stringResource(R.string.base_lang_now, stringResource(if (phone.language == "zh" && phone.script != "Hant" && phone.country !in listOf("TW", "HK", "MO")) R.string.base_lang_name_zh else R.string.base_lang_name_en))
  val pick = { tag: String -> ctx.activity()?.let { Words.choose(it, tag) } ?: Unit }
  SubPage(stringResource(R.string.base_lang)) {
    item("list") {
      GlassGroup(Modifier.selectableGroup()) {
        PickRow(stringResource(R.string.base_lang_system), now == Words.SYSTEM, { pick(Words.SYSTEM) }, sub = sys)
        PickRow(stringResource(R.string.base_lang_zh), now == Words.ZH, { pick(Words.ZH) }, sub = stringResource(R.string.base_lang_zh_sub).ifEmpty { null })
        PickRow(stringResource(R.string.base_lang_en), now == Words.EN, { pick(Words.EN) }, sub = stringResource(R.string.base_lang_en_sub).ifEmpty { null })
      }
    }
    item("note") { NoteText(stringResource(R.string.base_lang_note)) }
  }
}

internal tailrec fun Context.activity(): Activity? = this as? Activity ?: (this as? ContextWrapper)?.baseContext?.activity()
