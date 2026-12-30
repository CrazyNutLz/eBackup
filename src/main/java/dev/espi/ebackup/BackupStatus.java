package dev.espi.ebackup;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Observation only. No reference to a Bukkit object, archive or scheduler is retained.
 * The existing backup admission and upload policy remain the sole decision makers.
 */
final class BackupStatus {
    private static final String VERSION = "1.3.1-nut.4-nsm.3";
    // High bits count submitted uploads, low bits count workers. An upload transitions
    // in one atomic operation, even when execution starts before submission returns.
    private static final long QUEUED = 1L << 32;
    private final AtomicLong uploads = new AtomicLong();
    private final AtomicInteger manual = new AtomicInteger();

    // Local backups have a single writer, serialized by the plugin's admission flag.
    private volatile Local current = new Local("idle", 0, "", 0);

    private static final class Local {
        final String phase, last;
        final long start, end;

        Local(String phase, long start, String last, long end) {
            this.phase = phase;
            this.start = start;
            this.last = last;
            this.end = end;
        }
    }

    void begin() {
        Local old = current;
        current = new Local("preparing", System.currentTimeMillis(), old.last, old.end);
    }

    void copying() { phase("copying"); }
    void restoring() { phase("restoring"); }

    private void phase(String phase) {
        Local old = current;
        current = new Local(phase, old.start, old.last, old.end);
    }

    void finish(boolean ok) {
        current = new Local(ok ? "idle" : "failed", 0, ok ? "ok" : "failed", System.currentTimeMillis());
    }

    // Count the gap before the scheduler runs. Do not change approval, execution order,
    // failure propagation or the number of submissions. Also handles an inline scheduler.
    void submit(boolean upload, Consumer<Runnable> schedule, Runnable work) {
        AtomicBoolean pending = new AtomicBoolean(true);
        if (upload) uploads.addAndGet(QUEUED);
        else manual.incrementAndGet();
        try {
            schedule.accept(() -> {
                boolean tracked = pending.getAndSet(false);
                if (tracked && upload) uploads.addAndGet(1 - QUEUED);
                try {
                    work.run();
                } finally {
                    if (tracked) {
                        if (upload) uploads.decrementAndGet();
                        else manual.decrementAndGet();
                    }
                }
            });
        } catch (RuntimeException | Error failure) {
            if (pending.getAndSet(false)) {
                if (upload) uploads.addAndGet(-QUEUED);
                else manual.decrementAndGet();
            }
            throw failure;
        }
    }

    String snapshot(boolean stopping, boolean admitted, boolean paused) {
        Local local = current;
        long transfers = uploads.get();
        boolean queued = (transfers >>> 32) != 0, active = (int) transfers != 0;
        String phase = local.phase;
        if (stopping) phase = "stopping";
        else if (local.start == 0) {
            if (paused) phase = "restoring";
            else if (admitted || manual.get() != 0) phase = "preparing";
            else if (active || queued) phase = "uploading";
        }
        StringBuilder b = new StringBuilder(256);
        b.append("{\"v\":1,\"source\":\"backup\",\"version\":\"").append(VERSION)
                .append("\",\"sampledAtMs\":").append(System.currentTimeMillis())
                .append(",\"phase\":\"").append(phase)
                .append("\",\"savingPaused\":").append(paused)
                .append(",\"uploadQueued\":").append(queued)
                .append(",\"uploadActive\":").append(active);
        if (local.start != 0) b.append(",\"startedAtMs\":").append(local.start);
        if (local.end != 0) b.append(",\"lastResult\":\"").append(local.last)
                .append("\",\"lastResultAtMs\":").append(local.end);
        return b.append('}').toString();
    }
}
