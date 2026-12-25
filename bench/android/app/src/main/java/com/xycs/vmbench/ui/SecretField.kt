package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 令牌输入框：内容一律用圆点遮住；键盘按密码框处理（不联想、不纠错、不记输入历史）；读屏当密码框读。
 * value 只存在调用方的普通状态里，不写进任何保存状态，页面一离开就清空。
 */
@Composable
fun SecretField(value: String, onChange: (String) -> Unit, hint: String = "", enabled: Boolean = true, modifier: Modifier = Modifier) {
  val p = LocalPal.current
  val src = remember { MutableInteractionSource() }
  val focused by src.collectIsFocusedAsState()
  val shape = RoundedCornerShape(Dim.RGroup)
  BasicTextField(
    value = value, onValueChange = onChange, enabled = enabled, singleLine = true,
    textStyle = TextStyle(color = p.ink, fontSize = 16.sp, lineHeight = 22.sp, fontFamily = Mono),
    visualTransformation = PasswordVisualTransformation(),
    keyboardOptions = KeyboardOptions(
      capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Password,
    ),
    cursorBrush = SolidColor(p.violet), interactionSource = src,
    modifier = modifier.fillMaxWidth().semantics { password() },
    decorationBox = { inner ->
      Row(
        Modifier.fillMaxWidth().heightIn(min = Dim.ButtonBig).clip(shape).background(p.surface)
          .border(if (focused) 2.dp else 1.dp, if (focused) p.violet else p.edge, shape).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Box(Modifier.weight(1f)) {
          if (value.isEmpty() && hint.isNotEmpty()) Txt(hint, Ty.Row, p.grey, maxLines = 1)
          inner()
        }
      }
    },
  )
}
