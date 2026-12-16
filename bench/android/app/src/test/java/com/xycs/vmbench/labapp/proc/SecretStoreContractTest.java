package com.xycs.vmbench.labapp.proc;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.xycs.vmbench.lab.Hmac;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** 同一套契约跑 MemSecretStore 与 KeystoreSecretStore（软件密钥）；后者另测文件格式、篡改、原子写。 */
public class SecretStoreContractTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private interface Factory {
        SecretStore make() throws Exception;
    }

    private void contract(Factory f) throws Exception {
        SecretStore s = f.make();
        assertFalse(s.hasToken());
        assertFalse(s.hasKey());
        assertNull(s.token());
        assertNull(s.key());
        assertEquals("", s.tokenLast4());

        s.putToken(TestSupport.CANARY_TOKEN);
        assertTrue(s.hasToken());
        assertEquals(TestSupport.CANARY_TOKEN, s.token());
        assertEquals("9zz".length() + 1, s.tokenLast4().length());
        assertEquals(TestSupport.CANARY_TOKEN.substring(TestSupport.CANARY_TOKEN.length() - 4), s.tokenLast4());

        byte[] k = s.newKey();
        assertEquals(32, k.length);
        assertEquals(43, Hmac.encodeKey(k).length());
        assertArrayEquals(k, Hmac.decodeKey(Hmac.encodeKey(k)));
        assertTrue(s.hasKey());
        assertArrayEquals(k, s.key());
        byte[] k2 = s.key();
        k2[0] ^= 1;   // 拷贝：改了不影响存的
        assertArrayEquals(k, s.key());
        byte[] kNew = s.newKey();
        assertFalse(Arrays.equals(k, kNew));
        assertArrayEquals(kNew, s.key());
        assertEquals(TestSupport.CANARY_TOKEN, s.token());   // 换 K 不影响令牌

        s.clearToken();
        assertFalse(s.hasToken());
        assertTrue(s.hasKey());
        s.clearKey();
        assertFalse(s.hasKey());

        s.putToken(TestSupport.CANARY_TOKEN);
        s.newKey();
        s.wipe();
        assertFalse(s.hasToken());
        assertFalse(s.hasKey());
    }

    private void badTokens(Factory f) throws Exception {
        SecretStore s = f.make();
        String[] bad = {null, "", "ghp_" + "a".repeat(36), "github_pat_", "github_pat_short", "github_pat_" + "a".repeat(300),
                "github_pat_11CANARYX0_canary canary0123", "github_pat_11CANARYX0_canary\ncanary0123", " github_pat_11CANARYX0_canary0123",
                "github_pat_11CANARYX0_canary0123\r"};
        for (String b : bad) {
            try {
                s.putToken(b);
                fail("应拒绝: " + b);
            } catch (IllegalArgumentException e) {
                String m = String.valueOf(e.getMessage());
                if (b != null && b.length() > 6) assertFalse("异常消息含输入", m.contains(b.trim()));
                assertEquals("bad_token", m);
            }
            assertFalse(s.hasToken());
        }
    }

    @Test
    public void memContract() throws Exception {
        contract(MemSecretStore::new);
        badTokens(MemSecretStore::new);
    }

    @Test
    public void keystoreContract() throws Exception {
        contract(() -> new KeystoreSecretStore(tmp.newFolder(), new TestSupport.SoftKeyProvider()));
        badTokens(() -> new KeystoreSecretStore(tmp.newFolder(), new TestSupport.SoftKeyProvider()));
    }

    private File secretsFile(File dir) {
        return new File(dir, "secrets.bin");
    }

    @Test
    public void fileHasNoPlaintext() throws Exception {
        File dir = tmp.newFolder();
        KeystoreSecretStore s = new KeystoreSecretStore(dir, new TestSupport.SoftKeyProvider());
        s.putToken(TestSupport.CANARY_TOKEN);
        byte[] k = s.newKey();
        byte[] raw = Files.readAllBytes(secretsFile(dir).toPath());
        assertFalse(TestSupport.contains(raw, TestSupport.CANARY_TOKEN.getBytes(StandardCharsets.US_ASCII)));
        assertFalse(TestSupport.contains(raw, "canaryCANARY".getBytes(StandardCharsets.US_ASCII)));
        assertFalse(TestSupport.contains(raw, k));
        assertFalse(TestSupport.contains(raw, Hmac.encodeKey(k).getBytes(StandardCharsets.US_ASCII)));
        assertEquals('V', raw[0]);
        assertEquals('1', raw[3]);
        // 同样内容再存一次，iv 不同 -> 文件不同
        s.putToken(TestSupport.CANARY_TOKEN);
        assertFalse(Arrays.equals(raw, Files.readAllBytes(secretsFile(dir).toPath())));
    }

    @Test
    public void tamperTruncateOrOtherKeyIsLost() throws Exception {
        File dir = tmp.newFolder();
        TestSupport.SoftKeyProvider kp = new TestSupport.SoftKeyProvider();
        KeystoreSecretStore s = new KeystoreSecretStore(dir, kp);
        s.putToken(TestSupport.CANARY_TOKEN);
        s.newKey();
        byte[] good = Files.readAllBytes(secretsFile(dir).toPath());

        // 任意一个字节被改
        for (int i = 0; i < good.length; i++) {
            byte[] bad = good.clone();
            bad[i] ^= 0x01;
            Files.write(secretsFile(dir).toPath(), bad);
            assertFalse("byte " + i, s.hasToken());
            assertFalse(s.hasKey());
            assertFalse("坏文件要被清掉", secretsFile(dir).exists());
            assertTrue("丢失只报告一次", s.takeLost());
            assertFalse(s.takeLost());
        }
        // 截断
        for (int len : new int[] {0, 3, 4, 10, 16, good.length - 1}) {
            Files.write(secretsFile(dir).toPath(), Arrays.copyOf(good, len));
            assertFalse("len " + len, s.hasToken());
            assertFalse(secretsFile(dir).exists());
        }
        s.takeLost();
        // 换了包装密钥（比如换机还原）
        Files.write(secretsFile(dir).toPath(), good);
        KeystoreSecretStore other = new KeystoreSecretStore(dir, new TestSupport.SoftKeyProvider());
        assertNull(other.token());
        assertNull(other.key());
        assertTrue(other.takeLost());
        assertFalse(secretsFile(dir).exists());
        // 之后仍能正常写
        other.putToken(TestSupport.CANARY_TOKEN);
        assertEquals(TestSupport.CANARY_TOKEN, other.token());
    }

    @Test
    public void atomicWriteKeepsOldFileWhenRenameFails() throws Exception {
        File dir = tmp.newFolder();
        KeystoreSecretStore s = new KeystoreSecretStore(dir, new TestSupport.SoftKeyProvider());
        s.putToken(TestSupport.CANARY_TOKEN);
        byte[] before = Files.readAllBytes(secretsFile(dir).toPath());
        // 让改名失败：把临时文件的位置占成非空目录
        File tmpFile = new File(secretsFile(dir).getPath() + ".tmp");
        assertTrue(tmpFile.mkdir());
        new FileOutputStream(new File(tmpFile, "x")).close();
        try {
            s.newKey();
            fail("写临时文件应失败");
        } catch (java.io.IOException expected) {
            // ok
        }
        assertArrayEquals(before, Files.readAllBytes(secretsFile(dir).toPath()));
        assertEquals(TestSupport.CANARY_TOKEN, s.token());
        assertFalse(s.hasKey());
    }

    /** 能开关的包装密钥来源：down=true 时像密钥库瞬时故障那样抛异常 */
    private static final class FlakyKeys implements KeyProvider {
        final TestSupport.SoftKeyProvider real = new TestSupport.SoftKeyProvider();
        volatile boolean down;
        volatile boolean runtime;

        @Override
        public javax.crypto.SecretKey key() throws java.security.GeneralSecurityException {
            if (down) {
                if (runtime) throw new java.security.ProviderException("busy");
                throw new java.security.GeneralSecurityException("keystore_busy");
            }
            return real.key();
        }

        @Override
        public void delete() {
            real.delete();
        }
    }

    @Test
    public void transientKeystoreFailureKeepsTheFileAndRefusesWrites() throws Exception {
        for (boolean runtime : new boolean[] {false, true}) {
            File dir = tmp.newFolder();
            FlakyKeys kp = new FlakyKeys();
            KeystoreSecretStore s = new KeystoreSecretStore(dir, kp);
            s.putToken(TestSupport.CANARY_TOKEN);
            byte[] k = s.newKey();
            byte[] before = Files.readAllBytes(secretsFile(dir).toPath());
            kp.runtime = runtime;
            kp.down = true;
            assertFalse(s.hasToken());
            assertNull(s.key());
            assertTrue("瞬时故障不能删文件", secretsFile(dir).exists());
            assertFalse("瞬时故障不算丢失", s.takeLost());
            for (int i = 0; i < 4; i++) {
                try {
                    if (i == 0) s.putToken(TestSupport.CANARY_TOKEN);
                    else if (i == 1) s.newKey();
                    else if (i == 2) s.clearToken();
                    else s.clearKey();
                    fail("不可用时写操作应失败 " + i);
                } catch (java.io.IOException e) {
                    assertEquals("keystore_unavailable", e.getMessage());
                }
            }
            assertArrayEquals(before, Files.readAllBytes(secretsFile(dir).toPath()));
            kp.down = false;   // 恢复后内容原样还在
            assertEquals(TestSupport.CANARY_TOKEN, s.token());
            assertArrayEquals(k, s.key());
            assertFalse(s.takeLost());
        }
    }

    @Test
    public void wipeIsTheWayOutWhenTheKeystoreStaysBroken() throws Exception {
        File dir = tmp.newFolder();
        FlakyKeys kp = new FlakyKeys();
        KeystoreSecretStore s = new KeystoreSecretStore(dir, kp);
        s.putToken(TestSupport.CANARY_TOKEN);
        kp.down = true;
        assertFalse(s.hasToken());
        s.wipe();
        assertFalse(secretsFile(dir).exists());
        kp.down = false;
        s.putToken(TestSupport.CANARY_TOKEN);
        assertEquals(TestSupport.CANARY_TOKEN, s.token());
    }

    /** 密钥库的包装密钥要求随机 IV 由它自己生成：加密时给 IV 会被拒（JVM 里测不出，所以盯源码）。解密路径传 IV 是允许的。 */
    @Test
    public void encryptNeverPassesACallerIv() throws Exception {
        for (String f : new String[] {"KeystoreSecretStore.java", "LabAdmin.java"}) {
            File src = new File("src/main/java/com/xycs/vmbench/labapp/proc/" + f);
            if (!src.isFile()) src = new File("app/src/main/java/com/xycs/vmbench/labapp/proc/" + f);
            assertTrue(f, src.isFile());
            String text = new String(Files.readAllBytes(src.toPath()), StandardCharsets.UTF_8);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("ENCRYPT_MODE,[^;]*;").matcher(text);
            int n = 0;
            while (m.find()) {
                n++;
                assertFalse(f + " 加密不许传参数（IV）：" + m.group(), m.group().contains("GCMParameterSpec"));
            }
            assertTrue(f + " 应有加密调用", n >= 1);
        }
    }

    @Test
    public void wipeRemovesFilesAndWrappingKey() throws Exception {
        File dir = tmp.newFolder();
        TestSupport.SoftKeyProvider kp = new TestSupport.SoftKeyProvider();
        KeystoreSecretStore s = new KeystoreSecretStore(dir, kp);
        s.putToken(TestSupport.CANARY_TOKEN);
        s.newKey();
        s.wipe();
        assertFalse(secretsFile(dir).exists());
        assertFalse(new File(secretsFile(dir).getPath() + ".tmp").exists());
        assertEquals(1, kp.deletes);
        assertNotNull(kp.key());
    }

    @Test
    public void oversizedFileIsRejected() throws Exception {
        File dir = tmp.newFolder();
        KeystoreSecretStore s = new KeystoreSecretStore(dir, new TestSupport.SoftKeyProvider());
        Files.write(secretsFile(dir).toPath(), new byte[100_000]);
        assertFalse(s.hasToken());
        assertFalse(secretsFile(dir).exists());
    }
}
