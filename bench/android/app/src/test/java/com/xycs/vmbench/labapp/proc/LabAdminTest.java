package com.xycs.vmbench.labapp.proc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.xycs.vmbench.lab.Hmac;
import com.xycs.vmbench.labapp.LabControl;
import com.xycs.vmbench.labapp.LabSettings;
import java.io.File;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;
import javax.crypto.SecretKey;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class LabAdminTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    MemSecretStore secrets;
    LabConfigStore config;
    LabHistory history;
    SafetyMonitorTest.Src dev;
    boolean active;
    int sdk = 35;
    String probeToken;
    LabAdmin admin;
    KeyProvider kp;

    @Before
    public void setUp() throws Exception {
        File dir = tmp.newFolder();
        secrets = new MemSecretStore();
        config = new LabConfigStore(dir);
        history = new LabHistory(dir);
        dev = new SafetyMonitorTest.Src();
        kp = new TestSupport.SoftKeyProvider();
        build();
    }

    private void build() {
        admin = new LabAdmin(secrets, config, history, kp, dev, sdk, new LabAdmin.Probe() {
            @Override public List<LabControl.Check> probe(String token, LabSettings s) {
                probeToken = token;
                List<LabControl.Check> l = new ArrayList<LabControl.Check>();
                l.add(new LabControl.Check("repo_private", true, ""));
                return l;
            }
        }, new LabAdmin.Activity() {
            @Override public boolean sessionActive() { return active; }
        });
    }

    @Test
    public void saveTokenCodes() {
        assertEquals("bad_prefix", admin.saveToken("ghp_" + "a".repeat(36)).error);
        assertEquals("bad_prefix", admin.saveToken(null).error);
        assertEquals("bad_format", admin.saveToken("github_pat_x y").error);
        assertEquals("bad_format", admin.saveToken("github_pat_short").error);
        assertFalse(secrets.hasToken());
        LabAdmin.R<String> r = admin.saveToken("  " + TestSupport.CANARY_TOKEN + "\n");
        assertNull(r.error);
        assertEquals(TestSupport.CANARY_TOKEN.substring(TestSupport.CANARY_TOKEN.length() - 4), r.value);
        assertEquals(TestSupport.CANARY_TOKEN, secrets.token());
    }

    @Test
    public void errorsNeverContainTheToken() {
        LabAdmin.R<String> r = admin.saveToken("github_pat_" + "bad chars " + "canarycanary");
        assertFalse(String.valueOf(r.error).contains("canary"));
    }

    @Test
    public void secretsLockedWhileSessionActive() {
        admin.saveToken(TestSupport.CANARY_TOKEN);
        admin.generateKey();
        active = true;
        assertEquals("session_active", admin.saveToken(TestSupport.CANARY_TOKEN).error);
        assertEquals("session_active", admin.clearToken().error);
        assertEquals("session_active", admin.generateKey().error);
        assertEquals("session_active", admin.clearKey().error);
        assertEquals("session_active", admin.saveSettings(LabSettings.defaults()).error);
        assertTrue(secrets.hasToken() && secrets.hasKey());
        active = false;
        assertNull(admin.clearToken().error);
    }

    @Test
    public void generateKeyFirstKeepsKidThenIncrements() throws Exception {
        assertNull(admin.saveSettings(LabSettings.defaults().withRepo("me", "lab")).error);
        LabAdmin.R<String> a = admin.generateKey();
        assertNull(a.error);
        assertEquals(43, a.value.length());
        assertEquals("k1", config.load().kid);
        assertEquals(a.value, Hmac.encodeKey(secrets.key()));
        LabAdmin.R<String> b = admin.generateKey();
        assertEquals("k2", config.load().kid);
        assertFalse(a.value.equals(b.value));
        assertEquals(b.value, Hmac.encodeKey(secrets.key()));
    }

    @Test
    public void kidExhaustedAndReset() throws Exception {
        config.save(LabSettings.defaults().withRepo("me", "lab").withKid("k99"));
        assertNull(admin.generateKey().error);   // 还没有 K：不递增
        assertEquals("kid_exhausted", admin.generateKey().error);
        assertTrue(secrets.hasKey());
        assertNull(admin.clearKey().error);
        assertEquals("k1", config.load().kid);
        assertNull(admin.generateKey().error);
    }

    @Test
    public void saveSettingsValidates() {
        assertEquals("bad_owner", admin.saveSettings(LabSettings.defaults().withRepo("a b", "r")).error);
        assertNull(admin.saveSettings(LabSettings.defaults().withRepo("me", "lab")).error);
        assertEquals("me", admin.settings().owner);
    }

    @Test
    public void preflightFlagsEachProblem() {
        LabControl.TestReport r = admin.preflight();
        assertFalse(r.allOk());
        assertEquals("no_token", code(r, "token"));
        assertEquals("no_key", code(r, "key"));
        assertEquals("bad_owner", code(r, "settings"));
        admin.saveToken(TestSupport.CANARY_TOKEN);
        admin.generateKey();
        admin.saveSettings(LabSettings.defaults().withRepo("me", "lab"));
        assertTrue(admin.preflight().allOk());
        dev.notif = false;
        assertEquals("notif_off", code(admin.preflight(), "notifications"));
        dev.notif = true;
        dev.pct = 10;
        assertEquals("low_battery", code(admin.preflight(), "battery"));
        dev.pct = 80;
        dev.thermal = 3;
        assertEquals("thermal", code(admin.preflight(), "thermal"));
        dev.thermal = 0;
        sdk = 25;
        build();
        assertEquals("sdk_too_old", code(admin.preflight(), "sdk"));
    }

    private static String code(LabControl.TestReport r, String name) {
        for (LabControl.Check c : r.checks) if (c.name.equals(name)) return c.ok ? "ok" : c.code;
        return "missing";
    }

    @Test
    public void testConnectionNeedsTokenAndValidSettings() {
        assertEquals("no_token", code(admin.testConnection(), "token_format"));
        admin.saveToken(TestSupport.CANARY_TOKEN);
        LabControl.TestReport r = admin.testConnection();
        assertEquals("bad_owner", code(r, "settings"));
        assertNull(probeToken);
        admin.saveSettings(LabSettings.defaults().withRepo("me", "lab"));
        r = admin.testConnection();
        assertTrue(r.allOk());
        assertEquals(TestSupport.CANARY_TOKEN, probeToken);
    }

    @Test
    public void selfCheckRoundTrip() {
        assertEquals("ok", admin.selfCheck().value);
        kp = new KeyProvider() {
            @Override public SecretKey key() throws GeneralSecurityException { throw new GeneralSecurityException("no keystore"); }
            @Override public void delete() {}
        };
        build();
        assertEquals("keystore_failed", admin.selfCheck().error);
    }

    @Test
    public void resetAllWipesEverythingAndRestartsKid() {
        admin.saveToken(TestSupport.CANARY_TOKEN);
        admin.generateKey();
        admin.generateKey();   // k2
        assertEquals("k2", config.load().kid);
        active = true;
        assertEquals("session_active", admin.resetAll().error);
        assertTrue(secrets.hasToken());
        active = false;
        assertNull(admin.resetAll().error);
        assertFalse(secrets.hasToken());
        assertFalse(secrets.hasKey());
        assertEquals("k1", config.load().kid);
    }

    /** 能让 newKey 失败的存储（其余转给内存实现）。 */
    private static final class FailingNewKey implements SecretStore {
        final MemSecretStore m = new MemSecretStore();
        boolean fail;
        @Override public boolean hasToken() { return m.hasToken(); }
        @Override public boolean hasKey() { return m.hasKey(); }
        @Override public void putToken(String t) throws java.io.IOException { m.putToken(t); }
        @Override public String token() { return m.token(); }
        @Override public String tokenLast4() { return m.tokenLast4(); }
        @Override public void clearToken() throws java.io.IOException { m.clearToken(); }
        @Override public byte[] newKey() throws java.io.IOException {
            if (fail) throw new java.io.IOException("keystore_unavailable");
            return m.newKey();
        }
        @Override public byte[] key() { return m.key(); }
        @Override public void clearKey() throws java.io.IOException { m.clearKey(); }
        @Override public void wipe() { m.wipe(); }
        @Override public boolean takeLost() { return m.takeLost(); }
    }

    @Test
    public void failedKeyGenerationRestoresTheKid() {
        FailingNewKey fs = new FailingNewKey();
        LabAdmin a = new LabAdmin(fs, config, history, kp, dev, sdk, new LabAdmin.Probe() {
            @Override public List<LabControl.Check> probe(String token, LabSettings s) { return new ArrayList<LabControl.Check>(); }
        }, new LabAdmin.Activity() {
            @Override public boolean sessionActive() { return false; }
        });
        assertNull(a.generateKey().error);
        assertEquals("k1", config.load().kid);
        fs.fail = true;   // 已有 K，kid 会先加一；新 K 没存成就要退回 k1（否则云端按旧 K 签的命令全被 kid 拒）
        assertEquals("keystore_unavailable", a.generateKey().error);
        assertEquals("k1", config.load().kid);
        assertTrue(fs.hasKey());
        fs.fail = false;
        assertNull(a.generateKey().error);
        assertEquals("k2", config.load().kid);
    }

    @Test
    public void historyMapping() throws Exception {
        history.append(new LabHistory.Row(5, "s-000001", "vm.stop", "done", "ok", 12, "hi"));
        List<LabControl.HistoryRow> h = admin.history(10);
        assertEquals(1, h.size());
        assertEquals("vm.stop", h.get(0).action);
        assertEquals(12, h.get(0).ms);
        admin.clearHistory();
        assertTrue(admin.history(10).isEmpty());
    }
}
