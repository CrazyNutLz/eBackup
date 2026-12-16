package dev.espi.ebackup;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.logging.Logger;
import java.util.zip.*;

public final class ArchiveTest {
    private static final class Saver {
        private final Map<File, Object> pendingData = new HashMap<>(), failedData = new HashMap<>();
        private boolean queued;
    }

    private static void testWait() throws Exception {
        check(WorldDataWait.detect(ArchiveTest.class.getClassLoader()) == null, "unexpected mod");
        Saver saver = new Saver();
        WorldDataWait wait = new WorldDataWait(saver);
        wait.await("ok", () -> true, 10);
        // A job removed from the pending map can still be writing to disk.
        saver.queued = true;
        try {
            wait.await("busy", () -> true, 20);
            throw new AssertionError("ignored active writer");
        } catch (IOException expected) { check(expected.getMessage().contains("busy"), "timeout"); }
        try {
            wait.await("stop", () -> false, 1000);
            throw new AssertionError("ignored shutdown");
        } catch (InterruptedException expected) { }
        saver.queued = false;
        saver.failedData.put(new File("failed.dat"), new Object());
        try {
            wait.await("failed", () -> true, 10);
            throw new AssertionError("ignored failed write");
        } catch (IOException expected) { check(expected.getMessage().contains("failed.dat"), "failure path"); }
        check(saver.failedData.size() == 1, "changed Hodgepodge state");
        System.out.println("PASS missing mod, active writer, timeout, cancellation, write failure");
    }

    private static final Logger log = Logger.getAnonymousLogger();
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }
    private static Path file(Path path, byte... data) throws IOException {
        return Files.write(Files.createDirectories(path.getParent()).resolve(path.getFileName()), data);
    }
    private static void clean(Path dir) throws IOException {
        try (DirectoryStream<Path> parts = Files.newDirectoryStream(dir, "*.part")) {
            check(!parts.iterator().hasNext(), "incomplete ZIP left behind");
        }
    }

    public static void main(String[] args) throws Exception {
        Path root = Paths.get(args[0]).toRealPath();
        if (args.length == 2 && "zip64".equals(args[1])) {
            long start = System.nanoTime();
            int count = BackupArchive.create(root.toFile(), root.resolve("out/eBackup 2026-01-03 00-00-00.zip").toFile(),
                    4, Collections.emptyList(), () -> true, log, BackupArchive::addRemaining);
            check(count == 0, "unexpected missing files");
            System.out.println("Large ZIP elapsed ms=" + (System.nanoTime() - start) / 1000000);
            return;
        }
        testWait();
        Path world = root.resolve("World"), nested = world.resolve("PERSONAL_DIM_1100");
        Path backups = root.resolve("plugins/eBackup/backups");
        Path zip = backups.resolve("eBackup 2026-01-03.zip");
        Path excluded = world.resolve("DIM1");
        List<File> skip = Arrays.asList(world.resolve("folder/../DIM1").toFile(),
                world.resolve("region").toFile(), root.resolve("config/secret.key").toFile());
        file(excluded.resolve("must-skip"));
        file(world.resolve("DIM12/keep"));
        file(world.resolve("region/r.0.0.mca"));
        file(root.resolve("config/secret.key"));
        file(root.resolve("config/not-secret.key"));
        file(nested.resolve("文件.txt"), (byte)42);
        file(nested.resolve(".level.dat-old-2959510409066241391.tmp"));
        file(nested.resolve(".level.dat-18446744073709551615.tmp"));
        file(world.resolve(".forcedchunks.dat-12.tmp"));
        file(world.resolve("data/.some-map.dat-old-89.tmp"));
        file(nested.resolve("level.dat"), (byte)11);
        file(nested.resolve("level.dat_old"), (byte)10);
        file(world.resolve("opencomputers/.program.dat-123.tmp"));
        file(world.resolve(".level.dat-old-keep.tmp"));
        file(root.resolve("plugins/.level.dat-123.tmp"));
        Files.createDirectories(nested.resolve("empty"));
        byte[] large = new byte[250000];
        new Random(7).nextBytes(large);
        file(world.resolve("data/file.bin"), large);
        Path old = file(backups.resolve("eBackup 2026-01-01.zip"), (byte)11);
        Path other = file(backups.resolve("other.zip"), (byte)22);
        Path old2 = file(backups.resolve("eBackup 2026-01-02.zip"), (byte)33);
        int omitted = BackupArchive.create(root.toFile(), zip.toFile(), 4, skip, () -> true, log, archive -> {
            check(archive.excluded(excluded.resolve("nested")), "ancestor ignore");
            archive.addWorld(nested);
            archive.addWorld(nested);
            archive.addWorld(world);
            archive.addRemaining();
        });
        check(omitted == 0, "unexpected missing files");
        try (ZipFile z = new ZipFile(zip.toFile())) {
            List<String> found = new ArrayList<>();
            for (ZipEntry e : Collections.list(z.entries())) {
                String name = e.getName();
                check(!name.startsWith("/") && !name.contains("\\") && !name.contains(".."), name);
                if (!e.isDirectory()) found.add(name);
            }
            List<String> wanted = Arrays.asList("World/DIM12/keep", "World/PERSONAL_DIM_1100/文件.txt",
                    "World/data/file.bin", "config/not-secret.key", "World/PERSONAL_DIM_1100/level.dat",
                    "World/PERSONAL_DIM_1100/level.dat_old", "World/opencomputers/.program.dat-123.tmp",
                    "World/.level.dat-old-keep.tmp", "plugins/.level.dat-123.tmp");
            check(found.size() == wanted.size() && found.containsAll(wanted), found.toString());
            check(z.getEntry("World/PERSONAL_DIM_1100/empty/").isDirectory(), "empty dir");
            check(z.getEntry("World/DIM12/keep").getSize() == 0, "empty file");
            check(Arrays.equals(z.getInputStream(z.getEntry("World/data/file.bin")).readAllBytes(), large), "content");
        }
        byte[] original = Files.readAllBytes(zip);
        try {
            BackupArchive.create(root.toFile(), zip.toFile(), 4, skip, () -> true, log, BackupArchive::addRemaining);
            throw new AssertionError("collision");
        } catch (FileAlreadyExistsException expected) { }
        check(Arrays.equals(original, Files.readAllBytes(zip)), "lost earlier ZIP");
        for (String mode : Arrays.asList("exception", "missing", "cancel", "empty")) {
            Path failed = backups.resolve(mode + ".zip");
            try {
                BackupArchive.create(root.toFile(), failed.toFile(), 4, skip, () -> !mode.equals("cancel"), log, a -> {
                    if (mode.equals("empty")) return;
                    a.addWorld(nested);
                    if (mode.equals("exception")) throw new IOException("injected");
                    if (mode.equals("missing")) a.addWorld(world.resolve("gone"));
                });
                throw new AssertionError("unexpected success " + mode);
            } catch (IOException expected) { }
            check(!Files.exists(failed) && Files.exists(old), "failure published or removed previous");
            clean(backups);
        }
        Files.setLastModifiedTime(old2, Files.getLastModifiedTime(old));
        BackupUtil.prune(zip.toFile(), 2, "eBackup {DATE}", "yyyy-MM-dd", log);
        check(!Files.exists(old) && Files.exists(old2) && Files.exists(other) && Files.exists(zip), "retention");
        System.out.println("PASS paths, nested worlds, buffered copy, empty files, collisions, failure, cancellation, retention");
    }
}
