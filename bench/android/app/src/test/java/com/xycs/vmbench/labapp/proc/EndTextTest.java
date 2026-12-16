package com.xycs.vmbench.labapp.proc;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.xycs.vmbench.lab.LabSession;
import org.junit.Test;

public class EndTextTest {
    @Test
    public void everyCoreEndReasonHasChineseText() {
        for (LabSession.EndReason r : LabSession.EndReason.values()) {
            assertTrue(r.code, EndText.covers(r));
            assertTrue(r.code, hasHan(EndText.of(r.code)));
        }
    }

    @Test
    public void everyStartFailureCodeHasText() {
        String[] codes = {"sdk_too_old", "notif_off", "no_token", "no_key", "bad_settings", "bad_token", "bad_args", "low_battery", "thermal",
                "not_private", "name_mismatch", "not_found", "unauthorized", "rate_limited", "fgs_failed"};
        for (String c : codes) {
            String t = EndText.of(c);
            assertFalse(c, t.startsWith("已结束（"));
            assertTrue(c, hasHan(t));
        }
    }

    @Test
    public void unknownCodeStillReadable() {
        assertTrue(EndText.of("zzz").contains("zzz"));
        assertTrue(hasHan(EndText.of(null)));
    }

    private static boolean hasHan(String s) {
        for (char c : s.toCharArray()) if (c >= 0x4e00 && c <= 0x9fff) return true;
        return false;
    }
}
