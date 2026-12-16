package com.xycs.vmbench.labapp.proc;

import com.xycs.vmbench.lab.GithubApi;
import com.xycs.vmbench.lab.GithubChannel;
import com.xycs.vmbench.lab.LabLog;
import com.xycs.vmbench.lab.LabSleeper;
import com.xycs.vmbench.labapp.LabControl;
import com.xycs.vmbench.labapp.LabSettings;
import java.util.ArrayList;
import java.util.List;

/** 「测试连接」：只读的 GET 两次（仓库信息、可见仓库数），不写任何东西。令牌只经核心的 GithubApi 出现。 */
public final class GithubProbe implements LabAdmin.Probe {
    @Override
    public List<LabControl.Check> probe(String token, LabSettings s) {
        List<LabControl.Check> c = new ArrayList<LabControl.Check>();
        GithubApi api;
        GithubChannel ch;
        try {
            api = new GithubApi(token);
            ch = new GithubChannel(api, s.owner, s.repo, s.cmdBranch, s.resBranch, LabSleeper.SYSTEM, LabLog.NONE);
        } catch (IllegalArgumentException e) {
            c.add(new LabControl.Check("token_format", false, "bad_token"));
            return c;
        }
        GithubChannel.RepoCheck rc = ch.checkRepo();
        boolean reach = rc.ok || "name_mismatch".equals(rc.code) || "not_private".equals(rc.code);
        c.add(new LabControl.Check("repo_reachable", reach, reach ? "" : rc.code));
        if (reach) {
            c.add(new LabControl.Check("name_match", !"name_mismatch".equals(rc.code), "name_mismatch".equals(rc.code) ? rc.code : ""));
            c.add(new LabControl.Check("repo_private", !"not_private".equals(rc.code), "not_private".equals(rc.code) ? rc.code : ""));
            int n = ch.visibleRepoCount();
            // 细粒度令牌是否只列出被授权的仓库，文档没写：这一项只是提示（过宽 / 查不到都标 false，由界面显示成警告）
            c.add(new LabControl.Check("token_scope", n == 1, n == 1 ? "" : n < 0 ? "unknown" : "too_wide"));
        }
        return c;
    }
}
