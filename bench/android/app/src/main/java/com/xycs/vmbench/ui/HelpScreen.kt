package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

// 使用说明（设置 › 关于，样稿 GHelp）：四组，一行一个题目，点开是几条短句，同时只开一个。写的都是现在界面上真有的东西，改了按钮名字这里也要改。

private class Ask(val title: Int, vararg val lines: Int)

private val HELP = listOf(
  R.string.setting_h_start to listOf(
    Ask(R.string.setting_h_create, R.string.setting_h_create_1, R.string.setting_h_create_2, R.string.setting_h_create_3, R.string.setting_h_create_4),
    Ask(R.string.setting_h_many, R.string.setting_h_many_1, R.string.setting_h_many_2, R.string.setting_h_many_3),
    Ask(R.string.setting_h_limit, R.string.setting_h_limit_1, R.string.setting_h_limit_2, R.string.setting_h_limit_3),
  ),
  R.string.setting_h_use to listOf(
    Ask(R.string.setting_h_screen, R.string.setting_h_screen_1, R.string.setting_h_screen_2, R.string.setting_h_screen_3),
    Ask(R.string.setting_h_sound, R.string.setting_h_sound_1, R.string.setting_h_sound_2, R.string.setting_h_sound_3),
    Ask(R.string.setting_h_land, R.string.setting_h_land_1, R.string.setting_h_land_2, R.string.setting_h_land_3),
    Ask(R.string.setting_h_rec, R.string.setting_h_rec_1, R.string.setting_h_rec_2, R.string.setting_h_rec_3),
    Ask(R.string.setting_h_apps, R.string.setting_h_apps_1, R.string.setting_h_apps_2),
    Ask(R.string.setting_h_files, R.string.setting_h_files_1, R.string.setting_h_files_2, R.string.setting_h_files_3),
  ),
  R.string.setting_h_data to listOf(
    Ask(R.string.setting_h_priv, R.string.setting_h_priv_1, R.string.setting_h_priv_2, R.string.setting_h_priv_3),
    Ask(R.string.setting_h_cap, R.string.setting_h_cap_1, R.string.setting_h_cap_2, R.string.setting_h_cap_3),
    Ask(R.string.setting_h_back, R.string.setting_h_back_1, R.string.setting_h_back_2, R.string.setting_h_back_3),
  ),
  R.string.setting_h_fix to listOf(
    Ask(R.string.setting_h_ksu, R.string.setting_h_ksu_1, R.string.setting_h_ksu_2, R.string.setting_h_ksu_3),
    Ask(R.string.setting_h_imp, R.string.setting_h_imp_1, R.string.setting_h_imp_2, R.string.setting_h_imp_3),
    Ask(R.string.setting_check, R.string.setting_h_check_1, R.string.setting_h_check_2),
    Ask(R.string.setting_log_share, R.string.setting_h_log_1, R.string.setting_h_log_2),
  ),
)

/** 句子里要填的：下载多大、相册和下载里的文件夹名（别的句子没有占位符，多给的不会出现） */
@Composable
private fun line(id: Int) = when (id) {
  R.string.setting_h_create_2 -> stringResource(id, VmStore.sizeText(AndroidImage.ZIP_SIZE))
  R.string.setting_h_rec_1, R.string.setting_h_files_2 -> stringResource(id, "灵卓")
  else -> stringResource(id)
}

@Composable
fun HelpScreen() {
  var open by rememberSaveable { mutableIntStateOf(0) }  // 第几题开着（从头数），-1 = 都收着
  SubPage(stringResource(R.string.setting_help)) {
    var n = 0
    for ((g, asks) in HELP) {
      val from = n
      n += asks.size
      item("t-$g") { GroupLabel(stringResource(g)) }
      item("g-$g") { GlassGroup { asks.forEachIndexed { i, a -> AskRow(a, open == from + i) { open = if (open == from + i) -1 else from + i } } } }
    }
  }
}

@Composable
private fun AskRow(a: Ask, open: Boolean, onClick: () -> Unit) {
  val p = LocalPal.current
  val say = stringResource(if (open) R.string.setting_t_expanded else R.string.setting_t_collapsed)
  Column {
    Row(
      Modifier.fillMaxWidth().semantics { stateDescription = say }.tap(onClick, area = true).heightIn(min = 50.dp).padding(horizontal = 16.dp, vertical = 6.dp),
      verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Txt(stringResource(a.title), Ty.Row, modifier = Modifier.weight(1f))
      AppIcon(Ic.Down, null, p.grey, 20.dp, Modifier.rotate(if (open) 180f else 0f))
    }
    Reveal(open) {
      Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (l in a.lines) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
          Box(Modifier.padding(top = 9.dp).size(4.dp).drawBehind { drawCircle(p.accent) })
          Txt(line(l), Ty.Value, p.grey, Modifier.weight(1f))
        }
      }
    }
  }
}
