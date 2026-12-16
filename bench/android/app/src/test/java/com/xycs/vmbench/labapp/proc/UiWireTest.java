package com.xycs.vmbench.labapp.proc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.os.Bundle;
import com.xycs.vmbench.labapp.LabControl;
import com.xycs.vmbench.labapp.LabSettings;
import com.xycs.vmbench.labapp.UiWire;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {35})
public class UiWireTest {
    @Test
    public void settingsRoundTrip() {
        LabSettings s = LabSettings.defaults().withRepo("me", "lab").withBranches("c", "r").withKid("k5").withHeadlessBoot(true)
                .withTextPreviewed(true).withTextReturn(true).withAllowGuestNet(true);
        assertEquals(s, UiWire.settings(UiWire.putSettings(new Bundle(), s)));
        assertNull(UiWire.settings(new Bundle()));
        assertNull(UiWire.settings(null));
    }

    @Test
    public void reportRoundTripAndBadShapes() {
        List<LabControl.Check> l = new ArrayList<LabControl.Check>();
        l.add(new LabControl.Check("a", true, ""));
        l.add(new LabControl.Check("b", false, "no_key"));
        LabControl.TestReport r = UiWire.report(UiWire.putReport(new Bundle(), new LabControl.TestReport(l)));
        assertEquals(2, r.checks.size());
        assertTrue(r.checks.get(0).ok);
        assertEquals("no_key", r.checks.get(1).code);
        assertFalse(r.allOk());
        Bundle bad = UiWire.putReport(new Bundle(), new LabControl.TestReport(l));
        bad.putBooleanArray("co", new boolean[1]);
        assertEquals(0, UiWire.report(bad).checks.size());
        assertEquals(0, UiWire.report(null).checks.size());
    }

    @Test
    public void historyRoundTripAndBadShapes() {
        List<LabControl.HistoryRow> rows = new ArrayList<LabControl.HistoryRow>();
        rows.add(new LabControl.HistoryRow(5L, "s-000001", "vm.stop", "done", "ok", 12, "hi"));
        rows.add(new LabControl.HistoryRow(6L, "s-000001", "vm.boot", "failed", "blocked:no_vm", 3, ""));
        List<LabControl.HistoryRow> back = UiWire.history(UiWire.putHistory(new Bundle(), rows));
        assertEquals(2, back.size());
        assertEquals("blocked:no_vm", back.get(1).code);
        assertEquals(12, back.get(0).ms);
        Bundle bad = UiWire.putHistory(new Bundle(), rows);
        bad.putIntArray("hm", new int[5]);
        assertEquals(0, UiWire.history(bad).size());
        assertEquals(0, UiWire.history(null).size());
        assertEquals(0, UiWire.history(new Bundle()).size());
    }

    @Test
    public void rowsAreCappedAt200() {
        List<LabControl.HistoryRow> rows = new ArrayList<LabControl.HistoryRow>();
        for (int i = 0; i < 300; i++) rows.add(new LabControl.HistoryRow(i, "s", "a", "done", "ok", i, ""));
        assertEquals(200, UiWire.history(UiWire.putHistory(new Bundle(), rows)).size());
    }
}
