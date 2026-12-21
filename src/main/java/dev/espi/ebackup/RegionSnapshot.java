package dev.espi.ebackup;

import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import java.util.zip.*;

/** Worker-owned, bounded snapshot of one Crucible 1.7.10 Anvil file. */
final class RegionSnapshot {
    private static final Pattern NAME = Pattern.compile("r[.](-?[0-9]+)[.](-?[0-9]+)[.]mca", Pattern.CASE_INSENSITIVE);
    private byte[] image = new byte[0], raw = new byte[65536];
    private final BitSet used = new BitSet();
    int regions;
    long chunks;

    int capture(Path path, byte[] scratch) throws IOException {
        long size = Files.size(path);
        if (size < 8192 || size > (128L << 20) || size % 4096 != 0)
            throw new IOException("Invalid or unsupported region size " + size);
        int n = (int) size;
        if (image.length < n) image = new byte[n];
        try (DataInputStream in = new DataInputStream(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS))) {
            in.readFully(image, 0, n);
            if (in.read() != -1) throw new IOException("Region grew");
        }
        try (InputStream in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            int pos = 0, count;
            while ((count = in.read(scratch)) != -1) {
                if (count > n - pos) throw new IOException("Region grew");
                for (int i = 0; i < count; i++)
                    if (scratch[i] != image[pos++]) throw new IOException("Region changed between reads");
            }
            if (pos != n) throw new IOException("Region shrank");
        }
        chunks += validate(path.getFileName().toString(), image, n);
        regions++;
        return n;
    }

    InputStream open(int size) { return new ByteArrayInputStream(image, 0, size); }

    int validate(String name, byte[] data, int size) throws IOException {
        Matcher m = NAME.matcher(name);
        if (!m.matches()) throw new IOException("Unexpected region name " + name);
        int rx, rz;
        try {
            rx = Math.multiplyExact(Integer.parseInt(m.group(1)), 32);
            rz = Math.multiplyExact(Integer.parseInt(m.group(2)), 32);
        } catch (ArithmeticException | NumberFormatException bad) {
            throw new IOException("Invalid region coordinates", bad);
        }
        ByteBuffer b = ByteBuffer.wrap(data, 0, size);
        used.clear();
        used.set(0, 2);
        int slot = 0, count = 0;
        Inflater inflater = new Inflater();
        try {
            for (; slot < 1024; slot++) {
                int entry = b.getInt(slot * 4);
                if (entry == 0) continue;
                int first = entry >>> 8, span = entry & 255;
                if (first < 2 || first >= size / 4096 || span == 0) throw new IOException("offset");
                int p = first * 4096, length = b.getInt(p);
                if (length < 2 || length > size - p - 4) throw new IOException("length");
                if (span == 255) span = (length + 4) / 4096 + 1;
                int next = used.nextSetBit(first);
                if (first + span > size / 4096 || length + 4 > span * 4096 ||
                        (next >= 0 && next < first + span)) throw new IOException("sector bounds/overlap");
                used.set(first, first + span);
                int n = inflate(inflater, data, p + 5, length - 1, data[p + 4]);
                ByteBuffer tag = ByteBuffer.wrap(raw, 0, n);
                if (tag.get() != 10) throw new IOException("NBT root");
                skip(tag, tag.getChar());
                compound(tag, 0, 1, rx + slot % 32, rz + slot / 32);
                if (tag.hasRemaining()) throw new IOException("trailing NBT");
                count++;
            }
            return count;
        } catch (IOException | DataFormatException | BufferUnderflowException ex) {
            throw new IOException(name + " slot " + slot + ": " + ex, ex);
        } finally {
            inflater.end();
        }
    }

    private int inflate(Inflater z, byte[] data, int pos, int len, int type)
            throws IOException, DataFormatException {
        int n = 0;
        if (type == 1) {
            try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(data, pos, len))) {
                for (;;) {
                    ensure(n);
                    int k = in.read(raw, n, raw.length - n);
                    if (k < 0) return n;
                    n += k;
                }
            }
        }
        if (type != 2) throw new IOException("compression " + type);
        z.reset();
        z.setInput(data, pos, len);
        while (!z.finished()) {
            ensure(n);
            int k = z.inflate(raw, n, raw.length - n);
            if (k == 0 && !z.finished()) throw new IOException("incomplete zlib stream");
            n += k;
        }
        if (z.getRemaining() != 0) throw new IOException("trailing zlib");
        return n;
    }

    private void ensure(int n) throws IOException {
        if (n < raw.length) return;
        if (n >= (32 << 20)) throw new IOException("NBT exceeds limit");
        raw = Arrays.copyOf(raw, n * 2);
    }

    private static void skip(ByteBuffer b, long n) throws IOException {
        if (n < 0 || n > b.remaining()) throw new IOException("NBT bounds");
        b.position(b.position() + (int)n);
    }

    private static boolean key(ByteBuffer b, int len, String s) {
        if (len != s.length()) return false;
        for (int i = 0; i < len; i++) if (b.get(b.position() - len + i) != s.charAt(i)) return false;
        return true;
    }

    // Only the root's direct Level compound may supply chunk coordinates.
    private static void compound(ByteBuffer b, int depth, int scope, int x, int z) throws IOException {
        int seen = 0;
        for (;;) {
            int type = b.get() & 255;
            if (type == 0) break;
            int len = b.getChar();
            skip(b, len);
            if (scope == 1 && key(b, len, "Level")) {
                if (type != 10 || seen != 0) throw new IOException("invalid Level");
                seen = 1;
                compound(b, depth + 1, 2, x, z);
            } else if (scope == 2 && (key(b, len, "xPos") || key(b, len, "zPos"))) {
                int bit = key(b, len, "xPos") ? 1 : 2;
                if (type != 3 || (seen & bit) != 0 || b.getInt() != (bit == 1 ? x : z))
                    throw new IOException("coordinate mismatch");
                seen |= bit;
            } else payload(b, depth + 1, type);
        }
        if ((scope == 1 && seen != 1) || (scope == 2 && seen != 3))
            throw new IOException("missing Level/coordinates");
    }

    private static void payload(ByteBuffer b, int depth, int type) throws IOException {
        if (depth > 128) throw new IOException("NBT nesting limit");
        switch (type) {
            case 1: case 2: case 3: case 4: skip(b, 1 << (type - 1)); break;
            case 5: skip(b, 4); break;
            case 6: skip(b, 8); break;
            case 7: skip(b, b.getInt()); break;
            case 8: skip(b, b.getChar()); break;
            case 9:
                int child = b.get() & 255, count = b.getInt();
                if (count < 0 || count > b.remaining() || child > 11 || (count > 0 && child == 0))
                    throw new IOException("invalid NBT list");
                for (int i = 0; i < count; i++) payload(b, depth + 1, child);
                break;
            case 10: compound(b, depth, 0, 0, 0); break;
            case 11: skip(b, 4L * b.getInt()); break;
            default: throw new IOException("unknown NBT type " + type);
        }
    }
}
