package dev.espi.ebackup;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Read-only adapter for Hodgepodge's threaded world-data saver (2.7.221). */
final class WorldDataWait {
    private static final String SAVER = "com.mitchej123.hodgepodge.util.WorldDataSaver";
    private final Object saver;
    private final Map<?, ?> pending, failed;
    private final Field queued;

    static WorldDataWait detect(ClassLoader loader) throws IOException {
        try {
            Class<?> type = Class.forName(SAVER, false, loader);
            return new WorldDataWait(type.getField("INSTANCE").get(null));
        } catch (ClassNotFoundException absent) {
            return null;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException ex) {
            throw new IOException("Cannot check Hodgepodge world writes; refusing an unsafe backup", ex);
        }
    }

    private static Field field(Class<?> type, String name) throws ReflectiveOperationException {
        Field f = type.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    WorldDataWait(Object saver) throws ReflectiveOperationException {
        this.saver = saver;
        Class<?> type = saver.getClass();
        pending = (Map<?, ?>) field(type, "pendingData").get(saver);
        failed = (Map<?, ?>) field(type, "failedData").get(saver);
        queued = field(type, "queued");
        if (pending == null || failed == null || queued.getType() != boolean.class)
            throw new IllegalStateException("Unsupported Hodgepodge saver");
    }

    void await(String world, BooleanSupplier running, long timeoutMs) throws IOException, InterruptedException {
        long start = System.nanoTime();
        long limit = TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (true) {
            if (Thread.currentThread().isInterrupted() || !running.getAsBoolean())
                throw new InterruptedException("Cancelled while waiting for " + world);
            // The saver removes a job BEFORE writing it. queued stays true until the
            // drain task returns for another pass. Both maps and the flag use this lock.
            // Never call flush(): it also waits for unrelated Minecraft chunk IO.
            Object failure = null;
            synchronized (pending) {
                try {
                    if (!queued.getBoolean(saver) && pending.isEmpty()) {
                        if (failed.isEmpty()) return;
                        failure = failed.keySet().iterator().next();
                    }
                } catch (IllegalAccessException ex) {
                    throw new IOException("Cannot inspect Hodgepodge write status", ex);
                }
            }
            if (failure != null) throw new IOException("Hodgepodge failed to write " + failure);
            if (System.nanoTime() - start >= limit)
                throw new IOException("Timed out waiting for Hodgepodge world writes after saving " + world);
            Thread.sleep(10);
        }
    }
}
