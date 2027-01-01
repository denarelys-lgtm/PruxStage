package com.example.detectcamera;

import android.os.Debug;
import android.os.Process;
import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.FileReader;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lightweight process-level streaming telemetry. Sampling is pull-based so it
 * creates no permanent timer and cannot keep a service alive by itself.
 */
public final class PruxPerformanceMonitor {
    private final AtomicLong capturedFrames = new AtomicLong();
    private final AtomicLong droppedFrames = new AtomicLong();
    private final AtomicLong encodedBytes = new AtomicLong();
    private final AtomicLong lastFrameNanos = new AtomicLong();
    private volatile long lastSampleMs;

    public void onFrameCaptured() {
        capturedFrames.incrementAndGet();
        lastFrameNanos.set(System.nanoTime());
    }

    public void onFrameDropped() { droppedFrames.incrementAndGet(); }
    public void onBytesEncoded(long count) {
        if (count > 0) encodedBytes.addAndGet(count);
    }

    public Snapshot snapshot() {
        Runtime runtime = Runtime.getRuntime();
        long now = SystemClock.elapsedRealtime();
        long elapsed = lastSampleMs == 0 ? 0 : Math.max(1, now - lastSampleMs);
        long frames = capturedFrames.getAndSet(0);
        long drops = droppedFrames.getAndSet(0);
        long bytes = encodedBytes.getAndSet(0);
        lastSampleMs = now;

        Debug.MemoryInfo memory = new Debug.MemoryInfo();
        Debug.getMemoryInfo(memory);
        long javaUsed = (runtime.totalMemory() - runtime.freeMemory()) / 1024L;
        long nativeUsed = Debug.getNativeHeapAllocatedSize() / 1024L;
        long pss = memory.getTotalPss();

        return new Snapshot(Process.myPid(), javaUsed, nativeUsed, pss,
                elapsed == 0 ? 0 : frames * 1000.0 / elapsed,
                elapsed == 0 ? 0 : drops * 1000.0 / elapsed,
                elapsed == 0 ? 0 : bytes * 8.0 / elapsed,
                lastFrameNanos.get() == 0 ? -1 :
                        (System.nanoTime() - lastFrameNanos.get()) / 1_000_000L);
    }

    public static final class Snapshot {
        public final int pid;
        public final long javaHeapKb, nativeHeapKb, pssKb;
        public final double fps, droppedPerSecond, bitrateBitsPerSecond;
        public final long lastFrameAgeMs;

        Snapshot(int pid, long javaHeapKb, long nativeHeapKb, long pssKb,
                 double fps, double droppedPerSecond, double bitrateBitsPerSecond,
                 long lastFrameAgeMs) {
            this.pid = pid;
            this.javaHeapKb = javaHeapKb;
            this.nativeHeapKb = nativeHeapKb;
            this.pssKb = pssKb;
            this.fps = fps;
            this.droppedPerSecond = droppedPerSecond;
            this.bitrateBitsPerSecond = bitrateBitsPerSecond;
            this.lastFrameAgeMs = lastFrameAgeMs;
        }

        @Override public String toString() {
            return "pid=" + pid + ", fps=" + String.format(java.util.Locale.US, "%.1f", fps)
                    + ", drops/s=" + String.format(java.util.Locale.US, "%.1f", droppedPerSecond)
                    + ", bitrate=" + (long) bitrateBitsPerSecond
                    + ", heapKB=" + javaHeapKb + "/" + nativeHeapKb
                    + ", pssKB=" + pssKb + ", frameAgeMs=" + lastFrameAgeMs;
        }
    }
}
