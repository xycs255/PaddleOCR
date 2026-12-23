package com.xycs.vmbench;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 把一段文字输进虚拟机当前的输入框。英文、数字、符号用 input text 模拟按键；虚拟键盘上没有的字（中文、表情、带声调的字母）
 * input text 会直接崩，改成放进虚拟机的剪贴板再按粘贴键。文字可能是密码：全走共享目录，不经过控制台，不写日志。
 */
public final class VmInput {
  public static final int TEXT = 0, ENTER = 1, PASTE = 2;
  /** input text 是一个字一个字按的，太长的一条分开发 */
  private static final int MAX_TEXT = 400;

  public static final class Step {
    public final int kind;
    /** TEXT / PASTE 的原文 */
    public final String text;

    Step(int kind, String text) {
      this.kind = kind;
      this.text = text;
    }
  }

  private VmInput() {}

  /** 分成几步。换行统一成 \n，其余控制字符丢掉；什么都不剩就是空的 */
  public static List<Step> plan(String s) {
    StringBuilder b = new StringBuilder();
    boolean keys = true;
    s = s.replace("\r\n", "\n").replace('\r', '\n');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c < ' ' && c != '\n' && c != '\t' || c == 0x7f) continue;
      b.append(c);
      if (c > '~' || c == '\t') keys = false;  // 制表符按键会把焦点挪走，也当文字粘贴
    }
    List<Step> r = new ArrayList<>();
    if (b.length() == 0) return r;
    if (!keys) {
      r.add(new Step(PASTE, b.toString()));
      return r;
    }
    int from = 0;
    for (int i = 0; i <= b.length(); i++) {
      boolean nl = i < b.length() && b.charAt(i) == '\n';
      // input text 把 %s 当空格，原文里就有「%s」时从中间断开，两边各发一条
      boolean cut = i == b.length() || nl || i - from >= MAX_TEXT || i > from && b.charAt(i) == 's' && b.charAt(i - 1) == '%';
      if (!cut) continue;
      if (i > from) r.add(new Step(TEXT, b.substring(from, i)));
      if (nl) r.add(new Step(ENTER, null));
      from = nl ? i + 1 : i;
    }
    return r;
  }

  /** TEXT / ENTER 那几步的脚本：一步失败就停 */
  static String script(List<Step> steps) {
    StringBuilder b = new StringBuilder();
    for (Step s : steps) {
      if (b.length() > 0) b.append(" && ");
      if (s.kind == ENTER) b.append("input keyevent 66");
      else b.append("input text ").append(GuestShell.sq(s.text.replace(" ", "%s")));
    }
    return b.toString();
  }

  /** 输进去；阻塞，在后台线程调。返回给人看的结果，没做成抛 IOException */
  public static String type(GuestShell sh, GuestClip clip, String text) throws IOException {
    List<Step> steps = plan(text);
    if (steps.isEmpty()) return "没有能输入的字";
    if (steps.get(0).kind != PASTE) {
      ok(sh.run(script(steps), 30_000 + 60L * text.length()), "虚拟机没收下这段文字");
      return "已输入";
    }
    // 粘贴键返回时应用不一定已经读了剪贴板（浏览器要转给另一个进程），等一下再把原来的放回去
    boolean back = clip.paste(steps.get(0).text, () -> ok(sh.run("input keyevent 279 && sleep 1", 30_000), "粘贴键没按成"));
    return "已粘贴到虚拟机的输入框" + (back ? "" : "；但虚拟机原来的剪贴板没能放回去") + "。没看到字的话，是那个输入框不支持粘贴";
  }

  private static void ok(GuestShell.Res r, String what) throws IOException {
    // 有的版本出错也返回 0，只在输出里写 Exception occurred / Error
    String o = r.errText() + "\n" + r.outText();
    // 不带它的输出：里面可能有刚才输入的文字，提示和日志里都不该出现
    if (r.rc != 0 || o.contains("Exception occurred") || o.contains("Error:")) throw new IOException(what + "（代码 " + r.rc + "）");
  }
}
