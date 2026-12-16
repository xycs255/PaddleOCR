package com.xycs.vmbench.labapp.proc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.xycs.vmbench.lab.LabSession;
import org.junit.Test;

public class SafetyMonitorTest {
    static final class Src implements SafetyMonitor.Source {
        int pct = 80, thermal;
        boolean charging, notif = true;
        int notifCalls;

        @Override public int batteryPct() { return pct; }
        @Override public boolean charging() { return charging; }
        @Override public int thermalStatus() { return thermal; }
        @Override public boolean notificationsOk() { notifCalls++; return notif; }
    }

    @Test
    public void batteryBoundaries() {
        assertTrue(SafetyMonitor.lowBattery(19, false));
        assertFalse(SafetyMonitor.lowBattery(20, false));
        assertFalse(SafetyMonitor.lowBattery(19, true));
        assertFalse("读不到电量不结束", SafetyMonitor.lowBattery(-1, false));
        assertTrue(SafetyMonitor.lowBattery(0, false));
    }

    @Test
    public void thermalThresholds() {
        assertFalse(SafetyMonitor.thermalSevere(2));
        assertTrue(SafetyMonitor.thermalSevere(3));
        assertTrue(SafetyMonitor.thermalSevere(5));
        assertFalse(SafetyMonitor.blocksHeavy(1));
        assertTrue(SafetyMonitor.blocksHeavy(2));
        assertTrue(SafetyMonitor.blocksHeavy(3));
    }

    @Test
    public void verdicts() {
        Src s = new Src();
        TestSupport.FakeClock c = new TestSupport.FakeClock();
        SafetyMonitor m = new SafetyMonitor(s, c);
        assertNull(m.check());
        s.pct = 19;
        SafetyMonitor.Verdict v = m.check();
        assertNotNull(v);
        assertEquals(LabSession.EndReason.LOW_BATTERY, v.reason);
        s.charging = true;
        assertNull(m.check());
        s.thermal = 2;
        assertNull("MODERATE 不结束会话", m.check());
        s.thermal = 3;
        assertEquals(LabSession.EndReason.THERMAL, m.check().reason);
    }

    @Test
    public void notificationCheckedEvery30Seconds() {
        Src s = new Src();
        TestSupport.FakeClock c = new TestSupport.FakeClock();
        SafetyMonitor m = new SafetyMonitor(s, c);
        assertNull(m.check());
        assertEquals(1, s.notifCalls);
        c.advance(5_000);
        assertNull(m.check());
        assertEquals(1, s.notifCalls);
        s.notif = false;
        assertNull("还没到 30 秒", m.check());
        c.advance(25_000);
        SafetyMonitor.Verdict v = m.check();
        assertNotNull(v);
        assertEquals(LabSession.EndReason.ERROR, v.reason);
        assertEquals("notif_off", v.lastError);
        assertEquals(2, s.notifCalls);
    }
}
