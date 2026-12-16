package com.xycs.vmbench.labapp.proc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.xycs.vmbench.lab.LabClock;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public class WakeableSleeperTest {
    /** 真实单调时钟（毫秒）。 */
    static final LabClock REAL = new LabClock() {
        @Override public long wallSec() { return System.currentTimeMillis() / 1000; }
        @Override public long elapsedMs() { return System.nanoTime() / 1_000_000L; }
    };

    @Test
    public void pokeWakesALongSleepImmediately() throws Exception {
        final WakeableSleeper s = new WakeableSleeper(REAL, null, 1000);
        final CountDownLatch done = new CountDownLatch(1);
        final long[] took = new long[1];
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                long t0 = System.nanoTime();
                try { s.sleep(20_000); } catch (InterruptedException e) { return; }
                took[0] = (System.nanoTime() - t0) / 1_000_000;
                done.countDown();
            }
        });
        t.start();
        Thread.sleep(100);
        s.poke();
        assertTrue(done.await(2, TimeUnit.SECONDS));
        assertTrue("took " + took[0], took[0] < 1500);
    }

    @Test
    public void pokeBeforeSleepIsNotLostButOnlyOnce() throws Exception {
        WakeableSleeper s = new WakeableSleeper(REAL, null, 50);
        s.poke();
        long t0 = System.nanoTime();
        s.sleep(10_000);
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 500);
        t0 = System.nanoTime();
        s.sleep(200);   // 第二次不再被叫醒
        assertTrue((System.nanoTime() - t0) / 1_000_000 >= 150);
    }

    @Test
    public void sliceCallbackRunsEachSlice() throws Exception {
        final AtomicInteger n = new AtomicInteger();
        WakeableSleeper s = new WakeableSleeper(REAL, new Runnable() { @Override public void run() { n.incrementAndGet(); } }, 40);
        s.sleep(330);
        assertTrue("slices " + n.get(), n.get() >= 6 && n.get() <= 10);
    }

    @Test
    public void callbackFailureDoesNotBreakSleep() throws Exception {
        final AtomicInteger n = new AtomicInteger();
        WakeableSleeper s = new WakeableSleeper(REAL, new Runnable() { @Override public void run() { n.incrementAndGet(); throw new IllegalStateException(); } }, 20);
        s.sleep(100);
        assertTrue(n.get() >= 2);
    }

    @Test
    public void interruptThrows() throws Exception {
        final WakeableSleeper s = new WakeableSleeper(REAL, null, 1000);
        final CountDownLatch got = new CountDownLatch(1);
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try { s.sleep(20_000); } catch (InterruptedException e) { got.countDown(); }
            }
        });
        t.start();
        Thread.sleep(50);
        t.interrupt();
        assertTrue(got.await(2, TimeUnit.SECONDS));
    }

    @Test
    public void zeroAndNegativeReturnImmediately() throws Exception {
        WakeableSleeper s = new WakeableSleeper(REAL, null, 1000);
        long t0 = System.nanoTime();
        s.sleep(0);
        s.sleep(-5);
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 200);
    }

    @Test
    public void nowIsMonotonicAndFromTheInjectedClock() {
        TestSupport.FakeClock c = new TestSupport.FakeClock();
        WakeableSleeper s = new WakeableSleeper(c, null);
        long a = s.nowMs();
        c.advance(500);
        assertEquals(a + 500, s.nowMs());
    }

    @Test
    public void usesInjectedClockForDeadline() throws Exception {
        final TestSupport.FakeClock c = new TestSupport.FakeClock();
        final AtomicInteger slices = new AtomicInteger();
        WakeableSleeper s = new WakeableSleeper(c, new Runnable() {
            @Override public void run() {
                if (slices.incrementAndGet() == 2) c.advance(10_000);   // 假时钟过了期限：下一圈就该返回
            }
        }, 30);
        long t0 = System.nanoTime();
        s.sleep(5_000);
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 1000);
        if (slices.get() < 2) fail("slices " + slices.get());
    }
}
