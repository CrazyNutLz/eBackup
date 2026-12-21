package dev.espi.ebackup;

import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.util.logging.*;
import java.util.zip.*;

public class RegionRace {
    static byte[] region(int seed, int x) throws Exception {
        byte[] payload = new byte[96000];
        new Random(seed).nextBytes(payload);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream n = new DataOutputStream(new DeflaterOutputStream(bytes))) {
            n.writeByte(10); n.writeUTF("");
            n.writeByte(10); n.writeUTF("Level");
            n.writeByte(3); n.writeUTF("xPos"); n.writeInt(x);
            n.writeByte(3); n.writeUTF("zPos"); n.writeInt(-1);
            n.writeByte(7); n.writeUTF("payload"); n.writeInt(payload.length); n.write(payload);
            n.writeShort(0);
        }
        ByteBuffer b = ByteBuffer.allocate(26 * 4096);
        b.putInt(1023 * 4, 2 * 256 + 24);
        b.position(8192);
        b.putInt(bytes.size() + 1).put((byte)2).put(bytes.toByteArray());
        return b.array();
    }

    static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    public static void main(String[] args) throws Exception {
        boolean old = args.length > 1;
        Path root = Files.createDirectory(Paths.get(args[0])).toRealPath();
        Path world = Files.createDirectories(root.resolve("World/region"));
        Path file = world.resolve("r.-1.-1.mca"), zip = root.resolve("out/race.zip");
        byte[] a = region(5, -1), b = region(7, -1);
        Files.write(file, a);
        Logger log = Logger.getAnonymousLogger();
        log.setLevel(Level.OFF);
        int[] calls = {0};
        BackupArchive.create(root.toFile(), zip.toFile(), 4, List.of(), () -> {
            // preVisitDirectory, visitFile, first ZIP block: the source has been read up to 64 KiB.
            if (++calls[0] == 3) {
                try { Files.write(file, b); } catch (IOException e) { throw new UncheckedIOException(e); }
            }
            return true;
        }, log, archive -> archive.addWorld(world));
        check(Arrays.equals(Files.readAllBytes(file), b));
        try (ZipFile z = new ZipFile(zip.toFile())) {
            ZipEntry e = z.getEntry("World/region/r.-1.-1.mca");
            byte[] data = z.getInputStream(e).readAllBytes();
            CRC32 crc = new CRC32();
            crc.update(data);
            check(crc.getValue() == e.getCrc());
            try (InflaterInputStream in = new InflaterInputStream(new ByteArrayInputStream(data, 8197,
                    ByteBuffer.wrap(data).getInt(8192) - 1))) {
                in.readAllBytes();
                check(!old && Arrays.equals(a, data));
            } catch (IOException expected) { check(old); }
        }
        System.out.println(old ? "REPRO nut.2 CRC OK, inner zlib broken" : "PASS snapshot survived concurrent rewrite");
        if (old) return;
        byte[] corrupt = a.clone(), overlap = a.clone(), truncated = a.clone(), header = a.clone();
        corrupt[72000] ^= 1;
        ByteBuffer.wrap(overlap).putInt(2 * 256 + 24);
        ByteBuffer.wrap(truncated).putInt(8192, ByteBuffer.wrap(a).getInt(8192) - 1);
        ByteBuffer.wrap(header).putInt(8192, 999999);
        Path failed = root.resolve("out/failure.zip");
        for (byte[] bad : List.of(corrupt, overlap, truncated, header, region(3, -2))) {
            Files.write(file, bad);
            try {
                BackupArchive.create(root.toFile(), failed.toFile(), 4, List.of(), () -> true, log, BackupArchive::addRemaining);
                throw new AssertionError("published broken region");
            } catch (IOException ex) { check(ex.getMessage().contains("slot")); }
            try (var files = Files.list(zip.getParent())) { check(files.toList().equals(List.of(zip))); }
        }
        System.out.println("PASS corruption, overlap, truncation, length, coordinates, no publication");
        Files.write(file, corrupt);
        log.setLevel(Level.ALL);
        log.addHandler(new Handler() {
            public void publish(LogRecord r) {
                if (r.getMessage().startsWith("Retrying")) {
                    try { Files.write(file, b); } catch (IOException e) { throw new UncheckedIOException(e); }
                }
            }
            public void flush() {}
            public void close() {}
        });
        BackupArchive.create(root.toFile(), failed.toFile(), 4, List.of(), () -> true, log, BackupArchive::addRemaining);
        try (ZipFile z = new ZipFile(failed.toFile())) {
            check(Arrays.equals(z.getInputStream(z.getEntry("World/region/r.-1.-1.mca")).readAllBytes(), b));
        }
        System.out.println("PASS transient damage recovered on retry");
    }
}
