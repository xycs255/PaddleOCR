package com.xycs.vmbench.labapp;

import com.xycs.vmbench.lab.GithubApi;
import java.util.regex.Pattern;

/** 持久配置（S 的 LabConfigStore 存取，U 编辑）。纯 Java 不可变；令牌和密钥不在这里。 */
public final class LabSettings {
  static final Pattern SEG = Pattern.compile("[A-Za-z0-9_.-]{1,100}");
  static final Pattern KID = Pattern.compile("k[0-9]{1,2}");

  public final String owner, repo, cmdBranch, resBranch, kid;
  /** 默认 false：息屏/后台时 vm.boot 返回 blocked:headless（真机验证后才开） */
  public final boolean headlessBoot;
  /** 默认 false：digest.collect / log.tail 等文字不回传 */
  public final boolean textReturn;
  /** 在手机上预览过一次才允许把 textReturn 设为 true */
  public final boolean textPreviewed;
  /** 默认 false：vm.boot 遇到虚拟机开着网络 -> blocked:guest_net_on */
  public final boolean allowGuestNet;

  public LabSettings(String owner, String repo, String cmdBranch, String resBranch, String kid,
      boolean headlessBoot, boolean textReturn, boolean textPreviewed, boolean allowGuestNet) {
    this.owner = nz(owner);
    this.repo = nz(repo);
    this.cmdBranch = nz(cmdBranch);
    this.resBranch = nz(resBranch);
    this.kid = nz(kid);
    this.headlessBoot = headlessBoot;
    this.textReturn = textReturn;
    this.textPreviewed = textPreviewed;
    this.allowGuestNet = allowGuestNet;
  }

  private static String nz(String s) {
    return s == null ? "" : s;
  }

  public static LabSettings defaults() {
    return new LabSettings("", "", "lab-cmd", "lab-res", "k1", false, false, false, false);
  }

  public LabSettings withRepo(String owner, String repo) {
    return new LabSettings(owner, repo, cmdBranch, resBranch, kid, headlessBoot, textReturn, textPreviewed, allowGuestNet);
  }

  public LabSettings withBranches(String cmd, String res) {
    return new LabSettings(owner, repo, cmd, res, kid, headlessBoot, textReturn, textPreviewed, allowGuestNet);
  }

  public LabSettings withKid(String kid) {
    return new LabSettings(owner, repo, cmdBranch, resBranch, kid, headlessBoot, textReturn, textPreviewed, allowGuestNet);
  }

  public LabSettings withHeadlessBoot(boolean v) {
    return new LabSettings(owner, repo, cmdBranch, resBranch, kid, v, textReturn, textPreviewed, allowGuestNet);
  }

  public LabSettings withTextReturn(boolean v) {
    return new LabSettings(owner, repo, cmdBranch, resBranch, kid, headlessBoot, v, textPreviewed, allowGuestNet);
  }

  public LabSettings withTextPreviewed(boolean v) {
    return new LabSettings(owner, repo, cmdBranch, resBranch, kid, headlessBoot, textReturn, v, allowGuestNet);
  }

  public LabSettings withAllowGuestNet(boolean v) {
    return new LabSettings(owner, repo, cmdBranch, resBranch, kid, headlessBoot, textReturn, textPreviewed, v);
  }

  /** null=ok，否则 ASCII 码：bad_owner/bad_repo/bad_branch/same_branch/bad_kid/text_not_previewed */
  public String validate() {
    if (!SEG.matcher(owner).matches()) return "bad_owner";
    if (!SEG.matcher(repo).matches()) return "bad_repo";
    if (!GithubApi.validRef(cmdBranch) || !GithubApi.validRef(resBranch)) return "bad_branch";
    if (cmdBranch.equals(resBranch)) return "same_branch";
    if (!KID.matcher(kid).matches()) return "bad_kid";
    if (textReturn && !textPreviewed) return "text_not_previewed";
    return null;
  }

  @Override
  public boolean equals(Object o) {
    if (!(o instanceof LabSettings)) return false;
    LabSettings s = (LabSettings) o;
    return owner.equals(s.owner) && repo.equals(s.repo) && cmdBranch.equals(s.cmdBranch) && resBranch.equals(s.resBranch)
        && kid.equals(s.kid) && headlessBoot == s.headlessBoot && textReturn == s.textReturn
        && textPreviewed == s.textPreviewed && allowGuestNet == s.allowGuestNet;
  }

  @Override
  public int hashCode() {
    return (owner + "/" + repo + cmdBranch + resBranch + kid).hashCode() * 31 + (headlessBoot ? 1 : 0) + (textReturn ? 2 : 0)
        + (textPreviewed ? 4 : 0) + (allowGuestNet ? 8 : 0);
  }
}
