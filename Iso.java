package com.ps3usb.core;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** PS3 (decrypted) ISO reader and writer: ISO9660 + Joliet, multi-extent files over 4 GB. */
public final class Iso {
    private static final int S = 2048;
    private static final long MAX_EXTENT = 0xFFFFF800L;

    public interface Src { InputStream open() throws IOException; }

    /** Random access to an existing ISO. */
    public interface Image { void read(long pos, byte[] buf, int off, int len) throws IOException; }

    public static final class Node {
        public final String name;
        public final boolean dir;
        public long size;
        public Src src;
        public final List<Node> children = new ArrayList<>();
        public Node(String name, boolean dir) { this.name = name; this.dir = dir; }
        public Node(String name, long size, Src src) { this(name, false); this.size = size; this.src = src; }
        public Node child(String n) {
            for (Node c : children) if (c.name.equalsIgnoreCase(n)) return c;
            return null;
        }
        /** Adds or replaces. */
        public void put(Node n) {
            Node old = child(n.name);
            if (old != null) children.remove(old);
            children.add(n);
        }
    }

    // ---------- reading ----------

    private static int le32(byte[] b, int o) {
        return ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
    }

    public static Node read(Image img) throws IOException {
        byte[] head = new byte[8];
        img.read(0, head, 0, 8);
        if (ByteBuffer.wrap(head).getInt() > 1)
            throw new IOException("This ISO has encrypted regions. Decrypt it first.");
        byte[] vd = new byte[S], chosen = null;
        boolean joliet = false;
        for (int lba = 16; lba < 32; lba++) {
            img.read((long) lba * S, vd, 0, S);
            if (!new String(vd, 1, 5, StandardCharsets.US_ASCII).equals("CD001")) break;
            if (vd[0] == 1 && chosen == null) chosen = vd.clone();
            if (vd[0] == 2 && vd[88] == '%' && vd[89] == '/') { chosen = vd.clone(); joliet = true; }
            if ((vd[0] & 0xFF) == 255) break;
        }
        if (chosen == null) throw new IOException("Not an ISO9660 image");
        Node root = new Node("", true);
        readDir(img, root, le32(chosen, 158) & 0xFFFFFFFFL, le32(chosen, 166),
                joliet ? StandardCharsets.UTF_16BE : StandardCharsets.US_ASCII, 0);
        return root;
    }

    private static void readDir(Image img, Node dir, long lba, int len, Charset cs, int depth) throws IOException {
        if (depth > 32 || len < 0 || len > 1 << 24) throw new IOException("Damaged directory");
        byte[] d = new byte[len];
        img.read(lba * S, d, 0, len);
        List<long[]> parts = new ArrayList<>();
        for (int p = 0; p < len; ) {
            int rec = d[p] & 0xFF;
            if (rec == 0) { p = (p / S + 1) * S; continue; }
            long ext = le32(d, p + 2) & 0xFFFFFFFFL, size = le32(d, p + 10) & 0xFFFFFFFFL;
            int flags = d[p + 25], n = d[p + 32] & 0xFF;
            boolean self = n == 1 && (d[p + 33] == 0 || d[p + 33] == 1);
            if (!self) {
                String name = new String(d, p + 33, n, cs);
                int semi = name.indexOf(';');
                if (semi >= 0) name = name.substring(0, semi);
                if ((flags & 2) != 0) {
                    Node c = new Node(name, true);
                    dir.children.add(c);
                    readDir(img, c, ext, (int) size, cs, depth + 1);
                } else {
                    parts.add(new long[]{ext * S, size});
                    if ((flags & 0x80) == 0) {
                        List<long[]> mine = parts;
                        parts = new ArrayList<>();
                        long total = 0;
                        for (long[] x : mine) total += x[1];
                        dir.children.add(new Node(name, total, () -> extentStream(img, mine)));
                    }
                }
            }
            p += rec;
        }
    }

    private static InputStream extentStream(Image img, List<long[]> parts) {
        return new InputStream() {
            int i; long done;
            @Override public int read() throws IOException {
                byte[] one = new byte[1];
                return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
            }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                while (i < parts.size() && done >= parts.get(i)[1]) { i++; done = 0; }
                if (i >= parts.size()) return -1;
                int n = (int) Math.min(len, parts.get(i)[1] - done);
                img.read(parts.get(i)[0] + done, b, off, n);
                done += n;
                return n;
            }
        };
    }

    // ---------- writing ----------

    private static final class Dir {
        Node node; Dir parent; int number;
        final List<Entry> entries = new ArrayList<>();
        final long[] lba = new long[2]; final int[] len = new int[2];
        final byte[][] id = {{0}, {0}};
    }

    private static final class Entry {
        Node node; Dir sub; long lba;
        final byte[][] id = new byte[2][];
    }

    private static long sectors(long bytes) { return (bytes + S - 1) / S; }

    private static void both32(ByteBuffer b, long v) {
        b.order(ByteOrder.LITTLE_ENDIAN).putInt((int) v);
        b.order(ByteOrder.BIG_ENDIAN).putInt((int) v);
    }

    private static void both16(ByteBuffer b, int v) {
        b.order(ByteOrder.LITTLE_ENDIAN).putShort((short) v);
        b.order(ByteOrder.BIG_ENDIAN).putShort((short) v);
    }

    private static byte[] record(long lba, long size, int flags, byte[] id) {
        int len = 33 + id.length + (id.length % 2 == 0 ? 1 : 0);
        ByteBuffer b = ByteBuffer.allocate(len);
        b.put((byte) len).put((byte) 0);
        both32(b, lba);
        both32(b, size);
        b.put(new byte[]{126, 1, 1, 0, 0, 0, 0}).put((byte) flags).put((byte) 0).put((byte) 0);
        both16(b, 1);
        b.put((byte) id.length).put(id);
        return b.array();
    }

    private static byte[] dirBytes(Dir d, int t) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<byte[]> recs = new ArrayList<>();
        recs.add(record(d.lba[t], d.len[t], 2, new byte[]{0}));
        recs.add(record(d.parent.lba[t], d.parent.len[t], 2, new byte[]{1}));
        List<Entry> sorted = new ArrayList<>(d.entries);
        sorted.sort((a, b) -> compare(a.id[t], b.id[t]));
        for (Entry e : sorted) {
            if (e.sub != null) { recs.add(record(e.sub.lba[t], e.sub.len[t], 2, e.id[t])); continue; }
            long left = e.node.size, at = e.lba;
            do {
                long n = Math.min(left, MAX_EXTENT);
                left -= n;
                recs.add(record(at, n, left > 0 ? 0x80 : 0, e.id[t]));
                at += sectors(n);
            } while (left > 0);
        }
        for (byte[] r : recs) {
            if (out.size() % S + r.length > S) out.write(new byte[S - out.size() % S], 0, S - out.size() % S);
            out.write(r, 0, r.length);
        }
        int pad = (S - out.size() % S) % S;
        out.write(new byte[pad], 0, pad);
        return out.toByteArray();
    }

    private static int compare(byte[] a, byte[] b) {
        for (int i = 0; i < Math.min(a.length, b.length); i++)
            if (a[i] != b[i]) return (a[i] & 0xFF) - (b[i] & 0xFF);
        return a.length - b.length;
    }

    private static byte[] name(String n, int t, boolean dir, Set<String> used) throws IOException {
        String base = t == 0 ? n.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9_.\\-]", "_") : n;
        int max = t == 0 ? 200 : 103;
        if (base.length() > max) throw new IOException("Name too long: " + n);
        String unique = base;
        for (int i = 1; !used.add(unique.toUpperCase(Locale.ROOT)); i++) unique = base + "_" + i;
        if (!dir) unique += ";1";
        return unique.getBytes(t == 0 ? StandardCharsets.US_ASCII : StandardCharsets.UTF_16BE);
    }

    private static byte[] pathTable(List<Dir> dirs, int t, ByteOrder order) {
        ByteBuffer b = ByteBuffer.allocate(dirs.size() * 300).order(order);
        for (Dir d : dirs) {
            b.put((byte) d.id[t].length).put((byte) 0).putInt((int) d.lba[t])
             .putShort((short) d.parent.number).put(d.id[t]);
            if (d.id[t].length % 2 == 1) b.put((byte) 0);
        }
        return Arrays.copyOf(b.array(), b.position());
    }

    public static String titleId(Node root) throws IOException {
        Node game = root.child("PS3_GAME"), sfo = game == null ? null : game.child("PARAM.SFO");
        if (sfo == null || sfo.size > 65536) throw new IOException("PS3_GAME/PARAM.SFO not found");
        byte[] b = new byte[(int) sfo.size];
        try (InputStream in = sfo.src.open()) { new DataInputStream(in).readFully(b); }
        int keys = le32(b, 8), data = le32(b, 12), count = le32(b, 16);
        for (int i = 0; i < count; i++) {
            int e = 20 + i * 16;
            int k = keys + (le32(b, e) & 0xFFFF), end = k;
            while (b[end] != 0) end++;
            if (new String(b, k, end - k, StandardCharsets.US_ASCII).equals("TITLE_ID"))
                return new String(b, data + le32(b, e + 12), 9, StandardCharsets.US_ASCII);
        }
        throw new IOException("TITLE_ID missing from PARAM.SFO");
    }

    public static void write(Node root, OutputStream out) throws IOException {
        String tid = titleId(root);
        List<Dir> dirs = new ArrayList<>();
        Dir r = new Dir();
        r.node = root; r.parent = r; r.number = 1;
        dirs.add(r);
        for (int i = 0; i < dirs.size(); i++) { // breadth-first, the order path tables need
            Dir d = dirs.get(i);
            List<Node> kids = new ArrayList<>(d.node.children);
            kids.sort(Comparator.comparing(n -> n.name.toUpperCase(Locale.ROOT)));
            Set<String> a = new HashSet<>(), b = new HashSet<>();
            for (Node n : kids) {
                Entry e = new Entry();
                e.node = n;
                e.id[0] = name(n.name, 0, n.dir, a);
                e.id[1] = name(n.name, 1, n.dir, b);
                if (n.dir) {
                    Dir s = new Dir();
                    s.node = n; s.parent = d; s.number = dirs.size() + 1;
                    s.id[0] = e.id[0]; s.id[1] = e.id[1];
                    e.sub = s;
                    dirs.add(s);
                }
                d.entries.add(e);
            }
        }
        if (dirs.size() > 65535) throw new IOException("Too many folders");

        long next = 19;
        int[] tableLen = new int[2];
        long[][] tableLba = new long[2][2];
        for (int t = 0; t < 2; t++) {
            tableLen[t] = pathTable(dirs, t, ByteOrder.LITTLE_ENDIAN).length;
            for (int e = 0; e < 2; e++) { tableLba[t][e] = next; next += sectors(tableLen[t]); }
        }
        for (int t = 0; t < 2; t++)
            for (Dir d : dirs) {
                d.len[t] = dirBytes(d, t).length;
                d.lba[t] = next;
                next += d.len[t] / S;
            }
        for (Dir d : dirs)
            for (Entry e : d.entries)
                if (e.sub == null) { e.lba = next; next += sectors(e.node.size); }
        long total = (next + 31) / 32 * 32;
        if (total > 0xFFFFFFFFL) throw new IOException("Image too large");

        ByteBuffer sys = ByteBuffer.allocate(16 * S); // PS3 disc header
        sys.putInt(1).putInt(0).putInt(0).putInt((int) total - 1);
        sys.position(S);
        sys.put("PlayStation3\0\0\0\0".getBytes(StandardCharsets.US_ASCII));
        sys.put(String.format("%-32s", tid.substring(0, 4) + "-" + tid.substring(4)).getBytes(StandardCharsets.US_ASCII));
        out.write(sys.array());

        for (int t = 0; t < 2; t++) {
            Charset cs = t == 0 ? StandardCharsets.US_ASCII : StandardCharsets.UTF_16BE;
            ByteBuffer v = ByteBuffer.allocate(S);
            v.put((byte) (t + 1)).put("CD001".getBytes(cs == null ? null : StandardCharsets.US_ASCII)).put((byte) 1);
            text(v, 8, 32, "", cs);
            text(v, 40, 32, "PS3VOLUME", cs);
            v.position(80); both32(v, total);
            if (t == 1) { v.position(88); v.put(new byte[]{'%', '/', 'E'}); }
            v.position(120); both16(v, 1); both16(v, 1); both16(v, S); both32(v, tableLen[t]);
            v.order(ByteOrder.LITTLE_ENDIAN).putInt(140, (int) tableLba[t][0]);
            v.order(ByteOrder.BIG_ENDIAN).putInt(148, (int) tableLba[t][1]);
            v.position(156); v.put(record(r.lba[t], r.len[t], 2, new byte[]{0}));
            text(v, 190, 128, "PS3VOLUME", cs);
            text(v, 318, 128, "", cs);
            text(v, 446, 128, "", cs);
            text(v, 574, 128, "", cs);
            text(v, 702, 111, "", cs);
            for (int o = 813; o < 881; o += 17) {
                v.position(o);
                v.put("0000000000000000".getBytes(StandardCharsets.US_ASCII)).put((byte) 0);
            }
            v.put(881, (byte) 1);
            out.write(v.array());
        }
        byte[] term = new byte[S];
        term[0] = (byte) 255; term[6] = 1;
        System.arraycopy("CD001".getBytes(StandardCharsets.US_ASCII), 0, term, 1, 5);
        out.write(term);

        for (int t = 0; t < 2; t++)
            for (ByteOrder o : new ByteOrder[]{ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN}) {
                out.write(pathTable(dirs, t, o));
                pad(out, tableLen[t]);
            }
        for (int t = 0; t < 2; t++) for (Dir d : dirs) out.write(dirBytes(d, t));

        byte[] buf = new byte[1 << 20];
        for (Dir d : dirs)
            for (Entry e : d.entries) {
                if (e.sub != null) continue;
                long left = e.node.size;
                try (InputStream in = e.node.src.open()) {
                    while (left > 0) {
                        int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                        if (n < 0) throw new EOFException("File changed while reading: " + e.node.name);
                        out.write(buf, 0, n);
                        left -= n;
                    }
                }
                pad(out, e.node.size);
            }
        for (long i = next; i < total; i++) out.write(new byte[S]);
        out.flush();
    }

    private static void pad(OutputStream out, long written) throws IOException {
        int n = (int) ((S - written % S) % S);
        out.write(new byte[n]);
    }

    private static void text(ByteBuffer v, int off, int len, String s, Charset cs) {
        byte[] space = " ".getBytes(cs), t = s.getBytes(cs);
        for (int i = 0; i + space.length <= len; i += space.length)
            for (int j = 0; j < space.length; j++) v.put(off + i + j, i + j < t.length ? t[i + j] : space[j]);
    }
}
