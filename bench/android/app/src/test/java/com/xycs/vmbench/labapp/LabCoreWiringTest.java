package com.xycs.vmbench.labapp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.xycs.vmbench.lab.ActionRegistry;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.Test;

/** 证明 gradle 真的把核心（bench/android/lab/src）编进了 App：类能加载，白名单动作数与数据表一致。 */
public class LabCoreWiringTest {
  @Test
  public void coreClassesAreInTheApp() throws Exception {
    assertNotNull(Class.forName("com.xycs.vmbench.lab.LabRunner"));
    assertNotNull(Class.forName("com.xycs.vmbench.lab.Executor"));
    assertNotNull(Class.forName("com.xycs.vmbench.lab.CommandVerifier$Command"));
  }

  @Test
  public void actionCountMatchesTheSharedTable() throws Exception {
    File f = new File("../lab/tools/lab-actions.json");  // 单测的工作目录是 app/
    assertTrue("找不到 " + f.getAbsolutePath(), f.isFile());
    String json = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    Matcher m = Pattern.compile("\\{\"name\": \"[a-z0-9_.]{1,32}\"").matcher(json);
    int n = 0;
    while (m.find()) n++;
    assertEquals(n, ActionRegistry.all().size());
  }
}
