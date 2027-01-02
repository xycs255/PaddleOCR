package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** {@link BootTrim} 的两段脚本，用假的 device_config 真跑：别人写的不动，自己写的、上次留下的都还原得了 */
public class BootTrimTest {
  private static final String MAX = "max_cached_processes", WAIT = "no_kill_cached_processes_post_boot_completed_duration_millis";
  @Rule public final TemporaryFolder tmp = new TemporaryFolder();
  private File bin, db;

  @Before public void setUp() throws Exception {
    bin = tmp.newFolder("bin");
    db = tmp.newFolder("db");
    File f = new File(bin, "device_config");
    Files.write(f.toPath(), ("#!/bin/sh\n[ \"$2\" = activity_manager ] || exit 9\n[ -e " + db + "/dead ] && exit 1\ncase $1 in\nget) cat " + db + "/$3 2>/dev/null || echo null;;\n"
        + "put) echo \"$4\" > " + db + "/$3;;\ndelete) rm " + db + "/$3 && echo Successfully deleted;;\n*) exit 9;;\nesac\n").getBytes(StandardCharsets.UTF_8));
    f.setExecutable(true);
  }

  private int sh(String script) throws Exception {
    ProcessBuilder b = new ProcessBuilder("sh", "-c", script).redirectErrorStream(true).redirectOutput(new File(tmp.getRoot(), "out"));
    b.environment().put("PATH", bin + ":" + System.getenv("PATH"));
    Process p = b.start();
    if (!p.waitFor(20, TimeUnit.SECONDS)) throw new AssertionError("没完");
    return p.exitValue();
  }

  private String out() throws Exception {
    return new String(Files.readAllBytes(new File(tmp.getRoot(), "out").toPath()), StandardCharsets.UTF_8);
  }

  private String now(String k) throws Exception {
    File f = new File(db, k);
    return f.exists() ? new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim() : null;
  }

  @Test public void putAndTakenBack() throws Exception {
    assertEquals(0, sh(BootTrim.off()));
    assertEquals("没有要删的，一个字不说", "", out());
    assertEquals(0, sh(BootTrim.on()));
    assertEquals(MAX + "=25\n" + WAIT + "=1\n", out());
    assertEquals("上次没来得及还原：再来一次一样", 0, sh(BootTrim.on()));
    assertEquals(0, sh(BootTrim.off()));
    assertEquals(null, now(MAX));
    assertEquals(null, now(WAIT));
  }

  @Test public void whatOthersWroteStays() throws Exception {
    Files.write(new File(db, MAX).toPath(), "64\n".getBytes(StandardCharsets.UTF_8));
    assertEquals(0, sh(BootTrim.on()));
    assertEquals("64", now(MAX));
    assertEquals("1", now(WAIT));
    assertEquals(0, sh(BootTrim.off()));
    assertEquals("64", now(MAX));
    assertEquals(null, now(WAIT));
  }

  @Test public void aFailureIsSaid() throws Exception {
    new File(db, "dead").createNewFile();
    assertEquals(1, sh(BootTrim.on()));
    assertEquals(1, sh(BootTrim.off()));
  }
}
