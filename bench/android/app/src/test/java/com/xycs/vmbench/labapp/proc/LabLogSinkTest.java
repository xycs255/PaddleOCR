package com.xycs.vmbench.labapp.proc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

public class LabLogSinkTest {
    @Test
    public void ringIsBounded() {
        LabLogSink s = new LabLogSink(false);
        for (int i = 0; i < 500; i++) s.log("line " + i);
        List<String> l = s.lines();
        assertEquals(LabLogSink.MAX_LINES, l.size());
        assertEquals("line 300", l.get(0));
        assertEquals("line 499", l.get(l.size() - 1));
    }

    @Test
    public void linesAreCleanedAndBounded() {
        LabLogSink s = new LabLogSink(false);
        s.log("a\nb\u0000c\u007f" + "z".repeat(1000));
        String l = s.lines().get(0);
        assertEquals(LabLogSink.MAX_LINE, l.length());
        assertTrue(l.startsWith("a?b?c?z"));
        s.log(null);
        assertEquals("", s.lines().get(1));
    }

    @Test
    public void logcatFailureIsHarmless() {
        LabLogSink s = new LabLogSink(true);   // JVM 单元测试里 android.util.Log 抛 "not mocked"：要吞掉
        s.log("hello");
        assertFalse(s.lines().isEmpty());
    }
}
