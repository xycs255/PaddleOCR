package com.xycs.vmbench.lab;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** 测试公用小工具（文件名不匹配 Lab*Test，不会被 check-lab.sh 当成测试直接运行）。 */
final class LabTestKit {
    /** 测试用的假密钥：字节 00 01 02 … 1f（与 lab-vectors.json 同一把，纯属made-up 常量）。 */
    static final byte[] KEY = new byte[32];
    static {
        for (int i = 0; i < 32; i++) KEY[i] = (byte) i;
    }

    final String name;
    int pass, fail;

    LabTestKit(String name) {
        this.name = name;
    }

    void check(String what, boolean ok) {
        if (ok) {
            pass++;
        } else {
            fail++;
            System.out.println("  失败: " + what);
        }
    }

    void eq(String what, Object want, Object got) {
        boolean ok = want == null ? got == null : want.equals(got);
        if (ok) {
            pass++;
        } else {
            fail++;
            System.out.println("  失败: " + what + "\n    期望: " + want + "\n    实际: " + got);
        }
    }

    /** 打印汇总；有失败就以非 0 退出。 */
    void done() {
        System.out.println(name + ": " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }

    /** 可手动推进的假时钟：wall 是墙钟秒，elapsed 是单调毫秒，两者可以分开动（测「改手机时间延不了会话」）。 */
    static final class FakeClock implements LabClock {
        long wall = 1800000000L;
        long elapsed = 5000;

        @Override
        public long wallSec() {
            return wall;
        }

        @Override
        public long elapsedMs() {
            return elapsed;
        }

        /** 两个时钟一起走。 */
        void advanceSec(long s) {
            wall += s;
            elapsed += s * 1000;
        }
    }

    /** 每次测试一个独立的临时目录：-Dlab.work 下面建（check-lab.sh 会整体清掉）；没给就用系统临时目录。 */
    static File tmpDir(String prefix) throws IOException {
        String w = System.getProperty("lab.work");
        Path base = w == null ? null : Paths.get(w);
        Path d = base != null ? Files.createTempDirectory(base, prefix) : Files.createTempDirectory(prefix);
        return d.toFile();
    }
}
