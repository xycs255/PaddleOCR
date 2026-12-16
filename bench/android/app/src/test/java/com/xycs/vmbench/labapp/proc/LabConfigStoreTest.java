package com.xycs.vmbench.labapp.proc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.xycs.vmbench.lab.GithubApi;
import com.xycs.vmbench.labapp.LabSettings;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Random;
import java.util.regex.Pattern;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class LabConfigStoreTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private LabSettings good() {
        return LabSettings.defaults().withRepo("me", "lab-private");
    }

    @Test
    public void defaultsAndRoundTrip() throws Exception {
        File dir = tmp.newFolder();
        LabConfigStore c = new LabConfigStore(dir);
        assertEquals(LabSettings.defaults(), c.load());
        LabSettings s = good().withBranches("c1", "r1").withKid("k7").withHeadlessBoot(true).withTextPreviewed(true).withTextReturn(true).withAllowGuestNet(true);
        assertNull(c.save(s));
        assertEquals(s, new LabConfigStore(dir).load());
    }

    @Test
    public void validateCodesAndSaveRefusesBadSettings() throws Exception {
        LabConfigStore c = new LabConfigStore(tmp.newFolder());
        assertEquals("bad_owner", c.save(LabSettings.defaults().withRepo("a b", "r")));
        assertEquals("bad_repo", c.save(LabSettings.defaults().withRepo("o", "")));
        assertEquals("bad_branch", c.save(good().withBranches("..x", "res")));
        assertEquals("same_branch", c.save(good().withBranches("x", "x")));
        assertEquals("bad_kid", c.save(good().withKid("k100")));
        assertEquals("bad_kid", c.save(good().withKid("kk")));
        assertEquals("text_not_previewed", c.save(good().withTextReturn(true)));
        // 还没配置仓库：允许保存默认值，但文字回传仍要先预览
        assertNull(c.save(LabSettings.defaults()));
        assertEquals("text_not_previewed", c.save(LabSettings.defaults().withTextReturn(true)));
        assertEquals(LabSettings.defaults(), c.load());
    }

    @Test
    public void corruptFilesFallBackToDefaults() throws Exception {
        File dir = tmp.newFolder();
        LabConfigStore c = new LabConfigStore(dir);
        File f = new File(dir, "config.json");
        String[] bad = {"", "not json", "{", "{\"o\":1}", "[]", "{\"o\":\"a\",\"r\":\"b\"}", "{\"o\":\"a\",\"r\":\"b\",\"c\":\"c\",\"s\":\"s\",\"k\":\"k1\",\"h\":\"x\",\"t\":false,\"p\":false,\"g\":false}"};
        for (String b : bad) {
            Files.write(f.toPath(), b.getBytes(StandardCharsets.US_ASCII));
            assertEquals("input: " + b, LabSettings.defaults(), c.load());
        }
        Files.write(f.toPath(), new byte[5000]);
        assertEquals(LabSettings.defaults(), c.load());
        Files.write(f.toPath(), new byte[] {(byte) 0xe4, (byte) 0xb8, (byte) 0xad});
        assertEquals(LabSettings.defaults(), c.load());
    }

    @Test
    public void kidIncrementsToLimit() {
        assertEquals("k2", LabConfigStore.nextKid("k1"));
        assertEquals("k10", LabConfigStore.nextKid("k9"));
        assertEquals("k99", LabConfigStore.nextKid("k98"));
        assertNull(LabConfigStore.nextKid("k99"));
        assertNull(LabConfigStore.nextKid("x1"));
        assertNull(LabConfigStore.nextKid(null));
        assertNull(LabConfigStore.nextKid("k100"));
    }

    /** 与 GithubChannel 的段正则 / GithubApi.validRef 对拍：随机串上 validate() 与核心的接受结果一致。 */
    @Test
    public void validateAgreesWithCoreOnRandomNames() {
        Pattern seg = Pattern.compile("[A-Za-z0-9._-]{1,100}");
        String alphabet = "abcXYZ019._-/ @中~";
        Random r = new Random(7);
        for (int i = 0; i < 3000; i++) {
            int n = r.nextInt(6);
            StringBuilder b = new StringBuilder();
            for (int j = 0; j < n; j++) b.append(alphabet.charAt(r.nextInt(alphabet.length())));
            String name = b.toString();
            LabSettings s = LabSettings.defaults().withRepo(name, "repo");
            assertEquals(name, seg.matcher(name).matches(), s.validate() == null);
            LabSettings br = good().withBranches(name, "res-branch");
            boolean ok = GithubApi.validRef(name) && !name.equals("res-branch");
            assertEquals(name, ok, br.validate() == null);
        }
        assertTrue(good().validate() == null);
        assertFalse(good().withKid("").validate() == null);
    }
}
