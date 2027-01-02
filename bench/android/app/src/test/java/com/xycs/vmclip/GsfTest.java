package com.xycs.vmclip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import android.database.sqlite.SQLiteDatabase;
import java.io.File;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class GsfTest {
  private static String read(String value) {
    File f = new File(RuntimeEnvironment.getApplication().getCacheDir(), "g.db");
    f.delete();
    try (SQLiteDatabase d = SQLiteDatabase.openOrCreateDatabase(f, null)) {
      d.execSQL("CREATE TABLE main (name TEXT PRIMARY KEY, value TEXT)");
      d.execSQL("INSERT INTO main VALUES ('android_id_x', '1')");
      if (value != null) d.execSQL("INSERT INTO main VALUES ('android_id', ?)", new Object[] {value});
    }
    return Gsf.read(f.getPath());
  }

  @Test public void readsTheIdAndNothingElse() {
    assertEquals("4123456789012345678", read("4123456789012345678"));
    assertNull(read(null));
    assertNull(read("0"));
    assertNull(read("3; rm"));
  }

  /** 虚拟机里跑的那段：拷出来读、拷的那份随后删掉；没有数据库回 3 */
  @Test public void theScriptReadsACopyAndCleansUp() throws Exception {
    File d = new File(RuntimeEnvironment.getApplication().getCacheDir(), "gsfroot"), db = new File(d, "data/user/0/com.google.android.gsf/databases"), bin = new File(d, "bin");
    String sh = com.xycs.vmbench.GsfScript.get().replace("/data/", d + "/data/").replace("cat j.jar", "echo jar");
    for (File f : new File[] {db, bin, new File(d, "data/local/tmp")}) assertEquals(true, f.isDirectory() || f.mkdirs());
    File app = new File(bin, "app_process");
    java.nio.file.Files.write(app.toPath(), "#!/bin/sh\nfor x; do :; done\necho \"gsf=$(cat $x)\"\n".getBytes());
    assertEquals(true, app.setExecutable(true));
    assertEquals("3:", run(sh, bin));
    java.nio.file.Files.write(new File(db, "gservices.db").toPath(), "42".getBytes());
    assertEquals("0:gsf=42\n", run(sh, bin));
    assertEquals(0, new File(d, "data/local/tmp").list().length);
    assertEquals("原来那份不动", 1, db.list().length);
  }

  private static String run(String sh, File bin) throws Exception {
    ProcessBuilder b = new ProcessBuilder("sh", "-c", sh);
    b.environment().put("PATH", bin + ":" + System.getenv("PATH"));
    b.environment().put("BOOTCLASSPATH", "x");
    Process p = b.start();
    p.getOutputStream().close();
    String out = new String(p.getInputStream().readAllBytes());
    return p.waitFor() + ":" + out;
  }
}
