package dev.espi.ebackup;

import java.util.ArrayDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public final class BackupStatusTest {
    private static void expect(String json, String... fields) {
        if (json.length() > 16384 || !json.startsWith("{\"v\":1,\"source\":\"backup\"") || !json.endsWith("}"))
            throw new AssertionError(json);
        for (String field : fields)
            if (field.startsWith("!") ? json.contains(field.substring(1)) : !json.contains(field))
                throw new AssertionError(field + " in " + json);
    }

    private static String view(BackupStatus b) { return b.snapshot(false, false, false); }

    public static void main(String[] args) throws Exception {
        BackupStatus b = new BackupStatus();
        ArrayDeque<Runnable> jobs = new ArrayDeque<>();
        expect(view(b), "\"phase\":\"idle\"", "!startedAtMs", "!lastResult", "\"uploadActive\":false");
        b.submit(false, jobs::add, () -> {
            b.begin();
            expect(b.snapshot(false, true, false), "\"phase\":\"preparing\"", "startedAtMs");
            b.copying();
            expect(b.snapshot(false, true, true), "\"phase\":\"copying\"", "\"savingPaused\":true");
            b.restoring();
            expect(b.snapshot(false, true, true), "\"phase\":\"restoring\"");
            b.copying();
            b.finish(true);
        });
        expect(view(b), "\"phase\":\"preparing\"", "!lastResult");
        jobs.remove().run();
        expect(view(b), "\"phase\":\"idle\"", "\"lastResult\":\"ok\"", "lastResultAtMs", "!startedAtMs");
        expect(b.snapshot(false, false, true), "\"phase\":\"restoring\"");
        b.begin();
        b.finish(false);
        expect(view(b), "\"phase\":\"failed\"", "\"lastResult\":\"failed\"");
        expect(b.snapshot(true, false, false), "\"phase\":\"stopping\"");

        RuntimeException error = new RuntimeException("not exported");
        for (boolean upload : new boolean[]{true, false}) {
            try {
                b.submit(upload, task -> { throw error; }, () -> { throw new AssertionError(); });
                throw new AssertionError("rejection was swallowed");
            } catch (RuntimeException e) { if (e != error) throw e; }
            try {
                b.submit(upload, Runnable::run, () -> { throw error; });
                throw new AssertionError("inline worker failure was swallowed");
            } catch (RuntimeException e) { if (e != error) throw e; }
            expect(view(b), "\"phase\":\"failed\"", "\"uploadActive\":false", "\"uploadQueued\":false", "!not exported");
        }
        b.begin();
        b.finish(true);
        CountDownLatch ready = new CountDownLatch(1), done = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        b.submit(true, jobs::add, () -> {
            ready.countDown();
            try {
                if (!done.await(5, TimeUnit.SECONDS)) throw new AssertionError("timeout");
            } catch (InterruptedException e) { throw new AssertionError(e); }
        });
        expect(view(b), "\"uploadQueued\":true", "\"uploadActive\":false", "\"phase\":\"uploading\"");
        Thread worker = new Thread(jobs.remove());
        worker.setUncaughtExceptionHandler((thread, thrown) -> failure.set(thrown));
        worker.start();
        try {
            if (!ready.await(5, TimeUnit.SECONDS)) throw new AssertionError("no worker");
            expect(view(b), "\"uploadQueued\":false", "\"uploadActive\":true");
            b.submit(true, jobs::add, () -> {});
            expect(view(b), "\"uploadQueued\":true", "\"uploadActive\":true");
            jobs.remove().run();
            expect(view(b), "\"uploadQueued\":false", "\"uploadActive\":true");
        } finally {
            done.countDown();
            worker.join(5000);
        }
        if (worker.isAlive() || failure.get() != null) throw new AssertionError(failure.get());
        expect(view(b), "\"phase\":\"idle\"", "\"uploadActive\":false", "\"uploadQueued\":false");
        System.out.println("PASS backup phase, manual queue, failure, restore, upload handoff and concurrent observation");
    }
}
