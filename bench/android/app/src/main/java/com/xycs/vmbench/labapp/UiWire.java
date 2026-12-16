package com.xycs.vmbench.labapp;

import android.os.Bundle;
import java.util.ArrayList;
import java.util.List;

/**
 * 界面（LabClient）与 :lab（LabService）之间的 Bundle 编解码：设置、检查清单、历史行、令牌 / 密钥的收发。
 * 只放 int / boolean / String / 数组；解码宽松（坏值当默认），不抛异常。令牌与 K 只出现在 K_TOKEN（界面 -> :lab）和 V（:lab -> 界面，只此一次）。
 * 这个类和 {@link LabWire} 一样是纯编解码，不引用引擎类。
 */
public final class UiWire {
    private UiWire() {}

    public static final String K_TOKEN = "tk", V = "v", K_N = "n", K_MIN = "mn";
    // 设置
    private static final String S_OWNER = "so", S_REPO = "sr", S_CMD = "sc", S_RES = "sx", S_KID = "sk", S_HEAD = "sh", S_TEXT = "st",
            S_PREV = "sp", S_GNET = "sg", S_PRESENT = "sa";
    // 检查清单（三个等长数组）
    private static final String C_NAMES = "cn", C_OKS = "co", C_CODES = "cc";
    // 历史（并行数组）
    private static final String H_WALL = "hw", H_SES = "hs", H_ACT = "ha", H_STATE = "hx", H_CODE = "hc", H_MS = "hm", H_FIRST = "hf";
    private static final int MAX_ROWS = 200, MAX_CHECKS = 32;

    public static Bundle putSettings(Bundle b, LabSettings s) {
        b.putBoolean(S_PRESENT, true);
        b.putString(S_OWNER, s.owner);
        b.putString(S_REPO, s.repo);
        b.putString(S_CMD, s.cmdBranch);
        b.putString(S_RES, s.resBranch);
        b.putString(S_KID, s.kid);
        b.putBoolean(S_HEAD, s.headlessBoot);
        b.putBoolean(S_TEXT, s.textReturn);
        b.putBoolean(S_PREV, s.textPreviewed);
        b.putBoolean(S_GNET, s.allowGuestNet);
        return b;
    }

    /** 没带设置返回 null。坏值（非字符串）当空串，由 validate() 在保存时拦住。 */
    public static LabSettings settings(Bundle b) {
        if (b == null || !b.getBoolean(S_PRESENT, false)) return null;
        return new LabSettings(b.getString(S_OWNER, ""), b.getString(S_REPO, ""), b.getString(S_CMD, ""), b.getString(S_RES, ""),
                b.getString(S_KID, ""), b.getBoolean(S_HEAD, false), b.getBoolean(S_TEXT, false), b.getBoolean(S_PREV, false),
                b.getBoolean(S_GNET, false));
    }

    public static Bundle putReport(Bundle b, LabControl.TestReport r) {
        int n = Math.min(MAX_CHECKS, r.checks.size());
        String[] names = new String[n], codes = new String[n];
        boolean[] oks = new boolean[n];
        for (int i = 0; i < n; i++) {
            LabControl.Check c = r.checks.get(i);
            names[i] = c.name;
            oks[i] = c.ok;
            codes[i] = c.code;
        }
        b.putStringArray(C_NAMES, names);
        b.putBooleanArray(C_OKS, oks);
        b.putStringArray(C_CODES, codes);
        return b;
    }

    public static LabControl.TestReport report(Bundle b) {
        List<LabControl.Check> out = new ArrayList<LabControl.Check>();
        String[] names = b == null ? null : b.getStringArray(C_NAMES), codes = b == null ? null : b.getStringArray(C_CODES);
        boolean[] oks = b == null ? null : b.getBooleanArray(C_OKS);
        if (names != null && codes != null && oks != null && names.length == oks.length && names.length == codes.length) {
            for (int i = 0; i < Math.min(MAX_CHECKS, names.length); i++) out.add(new LabControl.Check(names[i] == null ? "" : names[i], oks[i], codes[i]));
        }
        return new LabControl.TestReport(out);
    }

    public static Bundle putHistory(Bundle b, List<LabControl.HistoryRow> rows) {
        int n = Math.min(MAX_ROWS, rows.size());
        long[] wall = new long[n];
        int[] ms = new int[n];
        String[] ses = new String[n], act = new String[n], st = new String[n], code = new String[n], first = new String[n];
        for (int i = 0; i < n; i++) {
            LabControl.HistoryRow r = rows.get(i);
            wall[i] = r.wallSec;
            ses[i] = r.session;
            act[i] = r.action;
            st[i] = r.state;
            code[i] = r.code;
            ms[i] = r.ms;
            first[i] = r.first;
        }
        b.putLongArray(H_WALL, wall);
        b.putStringArray(H_SES, ses);
        b.putStringArray(H_ACT, act);
        b.putStringArray(H_STATE, st);
        b.putStringArray(H_CODE, code);
        b.putIntArray(H_MS, ms);
        b.putStringArray(H_FIRST, first);
        return b;
    }

    public static List<LabControl.HistoryRow> history(Bundle b) {
        List<LabControl.HistoryRow> out = new ArrayList<LabControl.HistoryRow>();
        if (b == null) return out;
        long[] wall = b.getLongArray(H_WALL);
        int[] ms = b.getIntArray(H_MS);
        String[] ses = b.getStringArray(H_SES), act = b.getStringArray(H_ACT), st = b.getStringArray(H_STATE), code = b.getStringArray(H_CODE),
                first = b.getStringArray(H_FIRST);
        if (wall == null || ms == null || ses == null || act == null || st == null || code == null || first == null) return out;
        int n = wall.length;
        if (ms.length != n || ses.length != n || act.length != n || st.length != n || code.length != n || first.length != n) return out;
        for (int i = 0; i < Math.min(MAX_ROWS, n); i++) {
            out.add(new LabControl.HistoryRow(wall[i], nz(ses[i]), nz(act[i]), nz(st[i]), nz(code[i]), ms[i], nz(first[i])));
        }
        return out;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
