package com.xycs.vmbench.labapp.proc;

import com.xycs.vmbench.lab.LabSession;

/** 会话结束 / 开始失败的原因码 -> 通知里的中文（纯 Java）。界面有自己的一张表，由测试对拍。 */
public final class EndText {
    private EndText() {}

    public static String of(String code) {
        if (code == null) return "已结束";
        switch (code) {
            case "user_off": return "已手动关闭";
            case "expired": return "时间到了，已自动关闭";
            case "remote": return "云端助手结束了会话";
            case "token_invalid": return "令牌失效或被撤销，已关闭";
            case "rate_limited": return "GitHub 限额，已关闭";
            case "repo_gone": return "仓库不可用或变成了公开，已关闭";
            case "low_battery": return "电量低于 20%，已关闭";
            case "thermal": return "手机过热，已关闭";
            case "engine_stuck": return "引擎卡住，已关闭";
            case "process_died": return "测试进程被系统结束";
            case "write_blocked": return "结果无法写回仓库，已关闭";
            case "error": return "出错了，已关闭";
            // 开始失败
            case "sdk_too_old": return "此功能需要安卓 8.0 及以上";
            case "notif_off": return "通知被关了，没有「立即关闭」按钮就不能开启";
            case "no_token": return "还没有保存令牌";
            case "no_key": return "还没有生成密钥";
            case "bad_settings": return "仓库设置不完整或格式不对";
            case "bad_token": return "令牌格式不对";
            case "bad_args": return "开启参数不对";
            case "not_private": return "仓库不是私有的，不能开启";
            case "name_mismatch": return "仓库名与设置不一致";
            case "not_found": return "找不到仓库或分支";
            case "unauthorized": return "令牌没有权限";
            case "fgs_failed": return "系统不让开启前台服务";
            default: return "已结束（" + code + "）";
        }
    }

    /** 所有核心结束原因都有专门的文案（测试用）。 */
    static boolean covers(LabSession.EndReason r) {
        return !of(r.code).startsWith("已结束（");
    }
}
