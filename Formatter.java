package com.ps3usb.core;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/** FAT32 and exFAT formatting over a raw 512-byte-sector device. Writes an MBR with one partition. */
public final class Formatter {
    public interface BlockDevice {
        long sectorCount() throws IOException;
        void write(long lba, byte[] data) throws IOException; // length is a multiple of 512
        default void flush() throws IOException {}
    }

    private static final int S = 512, START = 2048;

    private static ByteBuffer le(int size) { return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN); }

    private static long volumeSectors(BlockDevice d) throws IOException {
        long total = d.sectorCount();
        if (total > 0xFFFFFFFFL) throw new IOException("Drives over 2 TB are not supported");
        if (total < START + 131072) throw new IOException("Drive is too small");
        return total - START;
    }

    private static void zero(BlockDevice d, long lba, long count) throws IOException {
        byte[] block = new byte[128 * S];
        while (count > 0) {
            int n = (int) Math.min(count, 128);
            d.write(lba, n == 128 ? block : new byte[n * S]);
            lba += n;
            count -= n;
        }
    }

    private static void mbr(BlockDevice d, int type, long sectors) throws IOException {
        ByteBuffer b = le(S);
        b.position(446);
        b.put((byte) 0).put(new byte[]{(byte) 0xFE, (byte) 0xFF, (byte) 0xFF}).put((byte) type)
         .put(new byte[]{(byte) 0xFE, (byte) 0xFF, (byte) 0xFF}).putInt(START).putInt((int) sectors);
        b.putShort(510, (short) 0xAA55);
        zero(d, 0, START); // wipes old partition tables
        zero(d, d.sectorCount() - 34, 34); // and a backup GPT
        d.write(0, b.array());
    }

    public static void fat32(BlockDevice d) throws IOException {
        long total = volumeSectors(d);
        long gib = total / 2097152;
        int spc = gib >= 32 ? 64 : gib >= 16 ? 32 : gib >= 8 ? 16 : gib >= 1 ? 8 : 1;
        int reserved = 32;
        long fatSize = ((total / spc + 2) * 4 + S - 1) / S;
        long dataStart = reserved + 2 * fatSize;
        long clusters = (total - dataStart) / spc;
        if (clusters < 65525 || clusters > 0x0FFFFFF5L) throw new IOException("Size not valid for FAT32");

        mbr(d, 0x0C, total);
        ByteBuffer b = le(S);
        b.put(new byte[]{(byte) 0xEB, 0x58, (byte) 0x90}).put("MSWIN4.1".getBytes(StandardCharsets.US_ASCII));
        b.putShort((short) S).put((byte) spc).putShort((short) reserved).put((byte) 2);
        b.putShort((short) 0).putShort((short) 0).put((byte) 0xF8).putShort((short) 0);
        b.putShort((short) 63).putShort((short) 255).putInt(START).putInt((int) total);
        b.putInt((int) fatSize).putShort((short) 0).putShort((short) 0).putInt(2);
        b.putShort((short) 1).putShort((short) 6).put(new byte[12]);
        b.put((byte) 0x80).put((byte) 0).put((byte) 0x29).putInt((int) System.currentTimeMillis());
        b.put("PS3USB     FAT32   ".getBytes(StandardCharsets.US_ASCII));
        b.putShort(510, (short) 0xAA55);

        ByteBuffer info = le(S);
        info.putInt(0, 0x41615252).putInt(484, 0x61417272).putInt(488, (int) (clusters - 1))
            .putInt(492, 3).putInt(508, 0xAA550000);

        zero(d, START, dataStart + spc);
        for (int copy : new int[]{0, 6}) {
            d.write(START + copy, b.array());
            d.write(START + copy + 1, info.array());
        }
        ByteBuffer fat = le(S);
        fat.putInt(0x0FFFFFF8).putInt(0x0FFFFFFF).putInt(0x0FFFFFFF);
        d.write(START + reserved, fat.array());
        d.write(START + reserved + fatSize, fat.array());
        ByteBuffer root = le(S);
        root.put("PS3USB     ".getBytes(StandardCharsets.US_ASCII)).put((byte) 0x08);
        d.write(START + dataStart, root.array());
        d.flush();
    }

    public static void exfat(BlockDevice d) throws IOException {
        long total = volumeSectors(d);
        int shift = total < 524288 ? 3 : total <= 32L * 2097152 ? 6 : 8;
        int spc = 1 << shift, clusterBytes = spc * S;
        long fatOffset = 2048;
        long fatLength = ((total / spc + 2) * 4 + S - 1) / S;
        long heap = (fatOffset + fatLength + 2047) / 2048 * 2048;
        long clusters = (total - heap) / spc;
        long bitmapBytes = (clusters + 7) / 8;
        int bitmapClusters = (int) ((bitmapBytes + clusterBytes - 1) / clusterBytes);
        int upcaseCluster = 2 + bitmapClusters, rootCluster = upcaseCluster + 1;
        int used = bitmapClusters + 2;

        mbr(d, 0x07, total);

        ByteBuffer up = le(60); // compressed table: only a-z are folded
        up.putShort((short) 0xFFFF).putShort((short) 0x61);
        for (char c = 'A'; c <= 'Z'; c++) up.putShort((short) c);
        up.putShort((short) 0xFFFF).putShort((short) 0xFF85);

        ByteBuffer boot = le(12 * S);
        boot.put(new byte[]{(byte) 0xEB, 0x76, (byte) 0x90}).put("EXFAT   ".getBytes(StandardCharsets.US_ASCII));
        boot.position(64);
        boot.putLong(START).putLong(total).putInt((int) fatOffset).putInt((int) fatLength)
            .putInt((int) heap).putInt((int) clusters).putInt(rootCluster)
            .putInt((int) System.currentTimeMillis()).putShort((short) 0x100).putShort((short) 0)
            .put((byte) 9).put((byte) shift).put((byte) 1).put((byte) 0x80).put((byte) 0);
        for (int i = 0; i < 9; i++) boot.putShort(i * S + 510, (short) 0xAA55);
        int sum = 0;
        for (int i = 0; i < 11 * S; i++) {
            if (i == 106 || i == 107 || i == 112) continue;
            sum = Integer.rotateRight(sum, 1) + (boot.get(i) & 0xFF);
        }
        for (int i = 11 * S; i < 12 * S; i += 4) boot.putInt(i, sum);

        zero(d, START, heap + (long) used * spc);
        d.write(START, boot.array());
        d.write(START + 12, boot.array());

        int fatSectors = ((rootCluster + 1) * 4 + S - 1) / S;
        ByteBuffer fat = le(fatSectors * S);
        fat.putInt(0xFFFFFFF8).putInt(0xFFFFFFFF);
        for (int c = 2; c <= rootCluster; c++)
            fat.putInt(c < upcaseCluster - 1 ? c + 1 : 0xFFFFFFFF);
        d.write(START + fatOffset, fat.array());

        byte[] bitmap = new byte[(used / 8 / S + 1) * S];
        for (int i = 0; i < used; i++) bitmap[i / 8] |= 1 << (i % 8);
        d.write(START + heap, bitmap);

        byte[] upSector = new byte[S];
        System.arraycopy(up.array(), 0, upSector, 0, 60);
        d.write(START + heap + (long) (upcaseCluster - 2) * spc, upSector);

        int upSum = 0;
        for (byte x : up.array()) upSum = Integer.rotateRight(upSum, 1) + (x & 0xFF);
        ByteBuffer root = le(S);
        root.put(0, (byte) 0x83);
        root.put(32, (byte) 0x81).putInt(52, 2).putLong(56, bitmapBytes);
        root.put(64, (byte) 0x82).putInt(68, upSum).putInt(84, upcaseCluster).putLong(88, 60);
        d.write(START + heap + (long) (rootCluster - 2) * spc, root.array());
        d.flush();
    }
}
