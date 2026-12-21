package dev.espi.ebackup;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.zip.*;

/** One backup run. All filesystem traversal and compression happens on the worker. */
final class BackupArchive {
    private static final Pattern ROTATION = Pattern.compile("\\..+\\.dat-(?:old-)?[0-9]{1,20}\\.tmp");
    private static final int MAX_RETRIES = 4;
    interface Plan {
        void write(BackupArchive archive) throws Exception;
    }

    private final Path root;
    private final ZipOutputStream out;
    private final BooleanSupplier running;
    private final Logger log;
    private final Set<Path> ignored = new HashSet<>(), visited = new HashSet<>();
    private final byte[] buffer = new byte[64 * 1024];
    private final RegionSnapshot snapshot = new RegionSnapshot();
    private int entries, files, skipped, temporary, retries;
    private long bytes;
    private final Map<String, Stats> stats = new HashMap<>();

    private static final class Stats {
        long nanos, bytes;
        int files;
    }

    private BackupArchive(Path root, Collection<File> excludes, ZipOutputStream out,
                          BooleanSupplier running, Logger log) throws IOException {
        this.root = root;
        this.running = running;
        this.log = log;
        this.out = out;
        for (File file : excludes) ignored.add(file.getCanonicalFile().toPath());
        if (excluded(root)) throw new IOException("Backup root is excluded: " + root);
    }

    static int create(File server, File target, int level, Collection<File> excludes,
                      BooleanSupplier running, Logger log, Plan plan) throws Exception {
        Path root = server.getCanonicalFile().toPath();
        Path dest = target.getCanonicalFile().toPath();
        Path folder = dest.getParent();
        if (folder == null || root.startsWith(folder))
            throw new IOException("Use a dedicated backup folder");
        Files.createDirectories(folder);
        if (Files.exists(dest)) throw new FileAlreadyExistsException(dest.toString());
        Path tmp = Files.createTempFile(folder, ".ebackup-", ".part");
        try {
            BackupArchive archive;
            try (ZipOutputStream zip = new ZipOutputStream(
                    new BufferedOutputStream(Files.newOutputStream(tmp), 256 * 1024))) {
                zip.setLevel(level);
                archive = new BackupArchive(root, excludes, zip, running, log);
                archive.ignored.add(folder);
                plan.write(archive);
                archive.checkRunning();
                if (archive.files == 0) throw new IOException("Empty backup");
            }
            // Verify the actual closed archive before publication. ZipFile alone does not check CRC.
            try (ZipFile check = new ZipFile(tmp.toFile())) {
                if (check.size() != archive.entries) throw new IOException("ZIP entry count mismatch");
                Enumeration<? extends ZipEntry> entries = check.entries();
                CRC32 crc = new CRC32();
                while (entries.hasMoreElements()) {
                    archive.checkRunning();
                    ZipEntry entry = entries.nextElement();
                    crc.reset();
                    long length = 0;
                    try (InputStream in = check.getInputStream(entry)) {
                        int n;
                        while ((n = in.read(archive.buffer)) != -1) {
                            archive.checkRunning();
                            crc.update(archive.buffer, 0, n);
                            length += n;
                        }
                    }
                    if (length != entry.getSize() || crc.getValue() != entry.getCrc())
                        throw new IOException("ZIP verification failed: " + entry.getName());
                }
            }
            archive.checkRunning();
            // Same folder, no REPLACE_EXISTING: a duplicate timestamp must not destroy an older ZIP.
            Files.move(tmp, dest);
            archive.summary();
            return archive.skipped;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private void checkRunning() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted() || !running.getAsBoolean())
            throw new InterruptedIOException("Backup cancelled");
    }

    boolean excluded(Path path) {
        for (Path dir = path; dir != null; dir = dir.getParent())
            if (ignored.contains(dir)) return true;
        return false;
    }

    void addWorld(Path path) throws IOException {
        if (path.equals(root) || !path.startsWith(root))
            throw new IOException("World outside the server directory: " + path);
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Missing world directory: " + path);
        walk(path, true);
    }

    void addRemaining() throws IOException {
        walk(root, false);
    }

    // Hodgepodge stages both the new NBT and its previous version. Never open
    // either staging file, including when it vanishes during attribute lookup.
    private boolean rotating(Path path, boolean world) {
        String file = path.getFileName().toString();
        if (!file.startsWith(".") || !file.endsWith(".tmp")) return false;
        if (!world && !path.startsWith(root.resolve("World"))) return false;
        if (!file.startsWith(".level.dat-") && !file.startsWith(".forcedchunks.dat-")
                && !file.startsWith(".labyrinth.dat-") && !file.startsWith(".labyrinth_v")
                && !path.getParent().endsWith("data")) return false;
        if (!ROTATION.matcher(file).matches()) return false;
        temporary++;
        return true;
    }

    private void walk(Path start, boolean world) throws IOException {
        if (excluded(start)) return;
        // root, start and configured paths are canonical. Traverse without following links.
        // Prune entire directories, so child files need only one exact hash lookup.
        Files.walkFileTree(start, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attr) throws IOException {
                checkRunning();
                if (ignored.contains(path) || !visited.add(path)) return FileVisitResult.SKIP_SUBTREE;
                if (attr.isOther() || attr.isSymbolicLink()) return skipLink(path, world);
                if (!path.equals(root)) {
                    out.putNextEntry(new ZipEntry(entryName(path) + "/"));
                    out.closeEntry();
                    entries++;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFile(Path path, BasicFileAttributes attr) throws IOException {
                checkRunning();
                if (ignored.contains(path)) return FileVisitResult.CONTINUE;
                if (!attr.isRegularFile()) return skipLink(path, world);
                if (rotating(path, world)) return FileVisitResult.CONTINUE;
                String name = entryName(path);
                long before = System.nanoTime();
                long length = copy(path, name, world || name.startsWith("World/"));
                if (length >= 0) {
                    int slash = name.indexOf('/', name.startsWith("World/") ? 6 : 0);
                    String group = slash < 0 ? "(root)" : name.substring(0, slash);
                    Stats bucket = stats.computeIfAbsent(group, k -> new Stats());
                    bucket.nanos += System.nanoTime() - before;
                    bucket.bytes += length;
                    bucket.files++;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFileFailed(Path path, IOException failure) throws IOException {
                checkRunning();
                if (ignored.contains(path) || rotating(path, world)) return FileVisitResult.CONTINUE;
                throw failure;
            }
        });
    }

    private FileVisitResult skipLink(Path path, boolean world) throws IOException {
        if (world || path.startsWith(root.resolve("World")))
            throw new IOException("Unsupported world link or special file: " + path);
        skipped++;
        log.warning("Skipped link or special file: " + path);
        return FileVisitResult.SKIP_SUBTREE;
    }

    private String entryName(Path path) {
        return root.relativize(path).toString().replace(File.separatorChar, '/');
    }

    private static boolean region(Path path) {
        return path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".mca")
                && "region".equalsIgnoreCase(path.getParent().getFileName().toString());
    }

    private long copy(Path path, String name, boolean required) throws IOException {
        // Locked plugin databases may fail on first read even if open() succeeded.
        // Never create a misleading zero-byte entry or continue after a partial ZIP write.
        InputStream input;
        int n;
        for (int attempt = 0; ; attempt++) {
            input = null;
            try {
                if (region(path)) {
                    input = snapshot.open(snapshot.capture(path, buffer));
                } else {
                    input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS);
                }
                n = input.read(buffer);
                break;
            } catch (IOException ex) {
                if (input != null) input.close();
                if (ex instanceof InterruptedIOException) throw ex;
                if (!required && !region(path)) {
                    skipped++;
                    log.warning("Skipped unreadable file " + name + ": " + ex.getMessage());
                    return -1;
                }
                // Retry only before creating the entry. A mid-stream failure must
                // abort the entire ZIP, never splice data from two file versions.
                if (attempt >= MAX_RETRIES) throw new IOException("Cannot capture " + name + ": " + ex, ex);
                checkRunning();
                if (attempt == 0 && retries < 8)
                    log.warning("Retrying world file " + name + " (" + ex.getClass().getSimpleName() + ")");
                retries++;
                try {
                    Thread.sleep(25L << attempt);
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("Backup cancelled while opening " + name);
                }
                checkRunning();
            }
        }
        long length = 0;
        try (InputStream in = input) {
            out.putNextEntry(new ZipEntry(name));
            while (n >= 0) {
                checkRunning();
                out.write(buffer, 0, n);
                length += n;
                n = in.read(buffer);
            }
            out.closeEntry();
        }
        entries++;
        files++;
        bytes += length;
        return length;
    }

    private void summary() {
        log.info("ZIP files=" + files + " bytes=" + bytes + " skipped=" + skipped
                + " rotationTemps=" + temporary + " worldReadRetries=" + retries + " regions=" + snapshot.regions + " chunks=" + snapshot.chunks);
        stats.entrySet().stream().sorted(Comparator.comparingLong(
                (Map.Entry<String, Stats> e) -> e.getValue().nanos).reversed()).limit(8).forEach(e -> {
            Stats s = e.getValue();
            log.info("Read/compress " + e.getKey() + ": " + s.files + " files, " +
                    s.bytes + " bytes, " + s.nanos / 1_000_000 + " ms");
        });
    }
}
