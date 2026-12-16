package com.xycs.vmbench.labapp.proc;

import com.xycs.vmbench.lab.Hmac;
import com.xycs.vmbench.labapp.LabControl;
import com.xycs.vmbench.labapp.LabSettings;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 令牌 / 密钥 / 配置 / 历史 / 自检 / 连接测试 的业务（纯 Java，LabService 把 UI 的请求转给它）。
 * 会话开着的时候不许换令牌和密钥（返回 session_active）。所有错误都是 ASCII 码，不带令牌或 K 的内容。
 */
public final class LabAdmin {
    /** 仓库连通性检查（真实现是 {@link GithubProbe}，会联网）。 */
    public interface Probe {
        List<LabControl.Check> probe(String token, LabSettings s);
    }

    /** 当前有没有会话（STARTING / ON / ENDING）。 */
    public interface Activity {
        boolean sessionActive();
    }

    public static final class R<T> {
        public final T value;
        public final String error;

        R(T value, String error) {
            this.value = value;
            this.error = error;
        }

        static <T> R<T> ok(T v) {
            return new R<T>(v, null);
        }

        static <T> R<T> err(String e) {
            return new R<T>(null, e);
        }
    }

    private final SecretStore secrets;
    private final LabConfigStore config;
    private final LabHistory history;
    private final KeyProvider keys;
    private final SafetyMonitor.Source dev;
    private final int sdk;
    private final Probe probe;
    private final Activity activity;

    public LabAdmin(SecretStore secrets, LabConfigStore config, LabHistory history, KeyProvider keys, SafetyMonitor.Source dev,
            int sdk, Probe probe, Activity activity) {
        this.secrets = secrets;
        this.config = config;
        this.history = history;
        this.keys = keys;
        this.dev = dev;
        this.sdk = sdk;
        this.probe = probe;
        this.activity = activity;
    }

    // ---------------------------------------------------------------- 令牌

    /** 成功值 = 令牌末 4 位。码：session_active / bad_prefix / bad_format / store_failed。 */
    public R<String> saveToken(String raw) {
        if (activity.sessionActive()) return R.err("session_active");
        String t = raw == null ? "" : raw.trim();
        if (!t.startsWith("github_pat_")) return R.err("bad_prefix");
        try {
            secrets.putToken(t);
        } catch (IllegalArgumentException e) {
            return R.err("bad_format");
        } catch (IOException e) {
            return R.err(storeError(e));
        }
        return R.ok(secrets.tokenLast4());
    }

    public R<Void> clearToken() {
        if (activity.sessionActive()) return R.err("session_active");
        try {
            secrets.clearToken();
        } catch (IOException e) {
            return R.err(storeError(e));
        }
        return R.ok(null);
    }

    // ---------------------------------------------------------------- 密钥 K

    /** 成功值 = K 的 43 字符 base64url（只此一次）。已有 K 时 kid 递增（k1..k99）。 */
    public R<String> generateKey() {
        if (activity.sessionActive()) return R.err("session_active");
        LabSettings cur = config.load();
        try {
            boolean bumped = false;
            if (secrets.hasKey()) {
                String next = LabConfigStore.nextKid(cur.kid);
                if (next == null) return R.err("kid_exhausted");
                String bad = config.save(cur.withKid(next));
                if (bad != null) return R.err("bad_settings");
                bumped = true;
            }
            byte[] k;
            try {
                k = secrets.newKey();
            } catch (IOException | RuntimeException e) {
                // 新 K 没存成：编号退回去，免得云端按旧 K 签的命令因为 kid 对不上全被拒
                if (bumped) {
                    try {
                        config.save(cur);
                    } catch (IOException | RuntimeException ignore) {
                        // 退不回去就保持新编号（下次生成成功后和 K 一致）
                    }
                }
                throw e;
            }
            try {
                return R.ok(Hmac.encodeKey(k));
            } finally {
                Arrays.fill(k, (byte) 0);
            }
        } catch (IOException e) {
            return R.err(storeError(e));
        }
    }

    /** 密钥库暂时不可用单独报（可以重试 / 重置），其余都是 store_failed。 */
    private static String storeError(IOException e) {
        return "keystore_unavailable".equals(e.getMessage()) ? "keystore_unavailable" : "store_failed";
    }

    /** 清除 K。kid 已经是 k99 时顺便回到 k1（这样才能重新开始）。 */
    public R<Void> clearKey() {
        if (activity.sessionActive()) return R.err("session_active");
        try {
            secrets.clearKey();
            LabSettings cur = config.load();
            if (LabConfigStore.nextKid(cur.kid) == null) config.save(cur.withKid("k1"));
        } catch (IOException e) {
            return R.err(storeError(e));
        }
        return R.ok(null);
    }

    /** 重置全部：删文件和包装密钥（密钥库坏了、读不出来时唯一的出路），kid 回到 k1。会话开着时不许。 */
    public R<Void> resetAll() {
        if (activity.sessionActive()) return R.err("session_active");
        secrets.wipe();
        try {
            LabSettings cur = config.load();
            if (!"k1".equals(cur.kid)) config.save(cur.withKid("k1"));
        } catch (IOException | RuntimeException e) {
            return R.err("store_failed");
        }
        return R.ok(null);
    }

    // ---------------------------------------------------------------- 配置

    public LabSettings settings() {
        return config.load();
    }

    public R<Void> saveSettings(LabSettings s) {
        if (activity.sessionActive()) return R.err("session_active");
        try {
            String bad = config.save(s);
            return bad == null ? R.<Void>ok(null) : R.<Void>err(bad);
        } catch (IOException e) {
            return R.err("store_failed");
        }
    }

    // ---------------------------------------------------------------- 检查

    /** 开启前的本地检查（不联网）。全部 ok 才可以点开启。 */
    public LabControl.TestReport preflight() {
        List<LabControl.Check> c = new ArrayList<LabControl.Check>();
        c.add(new LabControl.Check("sdk", sdk >= 26, sdk >= 26 ? "" : "sdk_too_old"));
        c.add(new LabControl.Check("notifications", dev.notificationsOk(), dev.notificationsOk() ? "" : "notif_off"));
        boolean tok = secrets.hasToken();
        c.add(new LabControl.Check("token", tok, tok ? "" : "no_token"));
        boolean key = secrets.hasKey();
        c.add(new LabControl.Check("key", key, key ? "" : "no_key"));
        String bad = config.load().validate();
        c.add(new LabControl.Check("settings", bad == null, bad == null ? "" : bad));
        boolean batt = !SafetyMonitor.lowBattery(dev.batteryPct(), dev.charging());
        c.add(new LabControl.Check("battery", batt, batt ? "" : "low_battery"));
        boolean th = !SafetyMonitor.thermalSevere(dev.thermalStatus());
        c.add(new LabControl.Check("thermal", th, th ? "" : "thermal"));
        return new LabControl.TestReport(c);
    }

    /** 联网检查：令牌格式、仓库是否私有、名字是否一致、令牌是否过宽（只是提示）。 */
    public LabControl.TestReport testConnection() {
        List<LabControl.Check> c = new ArrayList<LabControl.Check>();
        String t = secrets.token();
        if (t == null) {
            c.add(new LabControl.Check("token_format", false, "no_token"));
            return new LabControl.TestReport(c);
        }
        c.add(new LabControl.Check("token_format", true, ""));
        LabSettings s = config.load();
        String bad = s.validate();
        if (bad != null) {
            c.add(new LabControl.Check("settings", false, bad));
            return new LabControl.TestReport(c);
        }
        c.addAll(probe.probe(t, s));
        return new LabControl.TestReport(c);
    }

    /** 包装密钥的加密 -> 解密往返。成功值 "ok"；码 keystore_failed。 */
    public R<String> selfCheck() {
        byte[] plain = new byte[32];
        new SecureRandom().nextBytes(plain);
        try {
            SecretKey k = keys.key();
            Cipher e = Cipher.getInstance("AES/GCM/NoPadding");
            e.init(Cipher.ENCRYPT_MODE, k);   // 不传 IV：密钥库的包装密钥要求随机 IV 由它自己生成
            byte[] iv = e.getIV();
            byte[] ct = e.doFinal(plain);
            Cipher d = Cipher.getInstance("AES/GCM/NoPadding");
            d.init(Cipher.DECRYPT_MODE, k, new GCMParameterSpec(128, iv));
            byte[] back = d.doFinal(ct);
            return Arrays.equals(plain, back) ? R.ok("ok") : R.<String>err("keystore_failed");
        } catch (Exception | LinkageError e) {
            return R.err("keystore_failed");
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    // ---------------------------------------------------------------- 历史

    public List<LabControl.HistoryRow> history(int n) {
        List<LabControl.HistoryRow> out = new ArrayList<LabControl.HistoryRow>();
        for (LabHistory.Row r : history.recent(Math.max(1, Math.min(200, n)))) {
            out.add(new LabControl.HistoryRow(r.wallSec, r.session, r.action, r.state, r.code, r.ms, r.first));
        }
        return out;
    }

    public void clearHistory() {
        history.clear();
    }
}
