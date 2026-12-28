package com.ps3usb.core;

import java.io.*;
import java.util.List;

/** Split into name.iso.0, name.iso.1 ... (parts fit on FAT32) and merge back. */
public final class Split {
    public static final long PART = 4294901760L; // 4 GiB - 64 KiB

    public interface Sink { OutputStream open(int index) throws IOException; }

    public static int split(InputStream in, long partSize, Sink sink) throws IOException {
        byte[] buf = new byte[1 << 20];
        int n = in.read(buf, 0, (int) Math.min(buf.length, partSize)), index = 0;
        while (n >= 0) {
            long room = partSize;
            try (OutputStream out = sink.open(index++)) {
                while (n >= 0) {
                    out.write(buf, 0, n);
                    room -= n;
                    if (room == 0) break;
                    n = in.read(buf, 0, (int) Math.min(buf.length, room));
                }
            }
            if (room == 0) n = in.read(buf, 0, (int) Math.min(buf.length, partSize));
        }
        return index;
    }

    public static void merge(List<Iso.Src> parts, OutputStream out) throws IOException {
        byte[] buf = new byte[1 << 20];
        for (Iso.Src p : parts)
            try (InputStream in = p.open()) {
                for (int n; (n = in.read(buf)) >= 0; ) out.write(buf, 0, n);
            }
        out.flush();
    }
}
