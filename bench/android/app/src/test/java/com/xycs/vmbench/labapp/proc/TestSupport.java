package com.xycs.vmbench.labapp.proc;

import com.xycs.vmbench.lab.LabClock;
import java.security.GeneralSecurityException;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

/** :lab 进程单元测试的公共假件。金丝雀都是编出来的串，不是真令牌。 */
final class TestSupport {
    private TestSupport() {}

    /** 合格的细粒度令牌格式（github_pat_ + 字母数字下划线），内容是金丝雀。 */
    static final String CANARY_TOKEN = "github_pat_11CANARYX0_canaryCANARYcanary0123456789zz";

    static final class FakeClock implements LabClock {
        final AtomicLong elapsed = new AtomicLong(1_000_000), wall = new AtomicLong(1_800_000_000L);

        @Override
        public long wallSec() {
            return wall.get();
        }

        @Override
        public long elapsedMs() {
            return elapsed.get();
        }

        void advance(long ms) {
            elapsed.addAndGet(ms);
            wall.addAndGet(ms / 1000);
        }
    }

    /** 软件 AES 密钥（JVM 里没有 AndroidKeyStore）。 */
    static final class SoftKeyProvider implements KeyProvider {
        private SecretKey k;
        int deletes;

        @Override
        public synchronized SecretKey key() throws GeneralSecurityException {
            if (k == null) {
                KeyGenerator g = KeyGenerator.getInstance("AES");
                g.init(256);
                k = g.generateKey();
            }
            return k;
        }

        @Override
        public synchronized void delete() {
            k = null;
            deletes++;
        }
    }

    static boolean contains(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) if (hay[i + j] != needle[j]) continue outer;
            return true;
        }
        return false;
    }
}
