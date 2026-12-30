package dev.espi.ebackup;

import org.bukkit.Bukkit;
import org.bukkit.World;

import java.io.File;
import java.io.InterruptedIOException;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/** Save and toggle Bukkit worlds on the server thread. Only the worker waits or touches the ZIP. */
final class WorldBackups {
    private final eBackup plugin;
    private static final class Job {
        final World world;
        final File folder;
        final String name;
        Path path;
        Job(World world) {
            this.world = world;
            folder = world.getWorldFolder();
            name = world.getName();
        }
    }

    WorldBackups(eBackup plugin) { this.plugin = plugin; }

    private <T> T sync(Callable<T> action) throws Exception {
        if (plugin.stopping) throw new CancellationException("Server stopping");
        Future<T> future = Bukkit.getScheduler().callSyncMethod(plugin, action);
        try {
            for (;;) {
                try {
                    return future.get(1, TimeUnit.SECONDS);
                } catch (TimeoutException pending) {
                    if (plugin.stopping) throw new CancellationException("Server stopping");
                }
            }
        } finally {
            if (!future.isDone()) future.cancel(false);
        }
    }

    void write(BackupArchive archive) throws Exception {
        if (Bukkit.isPrimaryThread()) throw new IllegalStateException("Backup requires a worker");
        Class<?> io = Class.forName("net.minecraft.world.storage.ThreadedFileIOBase", true,
                Bukkit.getServer().getClass().getClassLoader());
        Object writer = io.getField("field_75741_a").get(null);
        java.lang.reflect.Method busy = io.getMethod("nutHasPendingWrites");
        WorldDataWait saver = WorldDataWait.detect(Bukkit.getServer().getClass().getClassLoader());
        plugin.getLogger().info("Hodgepodge world-data wait=" + (saver == null ? "absent" : "enabled"));
        List<Job> jobs = sync(() -> {
            List<Job> all = new ArrayList<>();
            for (World world : Bukkit.getWorlds()) all.add(new Job(world));
            return all;
        });
        for (Job job : jobs) job.path = job.folder.getCanonicalFile().toPath();
        // Crucible nests dimensions inside World. Write children after their own save
        // and before the parent traversal, which prunes already visited directories.
        jobs.sort(Comparator.comparingInt((Job j) -> j.path.getNameCount()).reversed());
        int count = 0;
        long waited = 0, ioWait = 0, chunkWait = 0;
        Set<Path> scheduled = new HashSet<>();
        plugin.status.copying();
        try {
            for (Job job : jobs) {
                if (archive.excluded(job.path) || !scheduled.add(job.path)) continue;
                long before = System.nanoTime();
                sync(() -> {
                    plugin.resumeWorld(true);
                    if (Bukkit.getWorld(job.name) != job.world)
                        throw new IOException("World changed during backup: " + job.name);
                    plugin.wasAutoSave = job.world.isAutoSave();
                    plugin.paused = job.world;
                    job.world.save();
                    if (plugin.wasAutoSave) job.world.setAutoSave(false);
                    return null;
                });
                waited += System.nanoTime() - before;
                if (saver != null) {
                    long start = System.nanoTime();
                    saver.await(job.name, () -> !plugin.stopping, 30000);
                    ioWait += System.nanoTime() - start;
                }
                // A momentary idle queue is not a lock. Still verify each captured image.
                long drain = System.nanoTime();
                while ((Boolean) busy.invoke(writer)) {
                    if (plugin.stopping) throw new InterruptedIOException("Stopping");
                    if (System.nanoTime() - drain >= TimeUnit.SECONDS.toNanos(30))
                        throw new IOException("Chunk writer busy after saving " + job.name);
                    Thread.sleep(10);
                }
                chunkWait += System.nanoTime() - drain;
                archive.addWorld(job.path);
                count++;
            }
        } finally {
            // onDisable also restores the pending world if the scheduler is shutting down.
            plugin.status.restoring();
            boolean interrupted = Thread.interrupted();
            try {
                if (!plugin.stopping) sync(() -> { plugin.resumeWorld(true); return null; });
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
        plugin.status.copying();
        plugin.getLogger().info("Worlds saved=" + count + ", scheduler wait including saves=" +
                waited / 1_000_000 + " ms, world-data wait=" + ioWait / 1_000_000 + " ms, chunk wait=" + chunkWait / 1_000_000 + " ms");
    }
}
