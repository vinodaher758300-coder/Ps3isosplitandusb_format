package com.ps3usb;

import android.hardware.usb.*;
import com.ps3usb.core.Formatter;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** USB Mass Storage (Bulk-Only Transport, SCSI) without root. LUN 0 only. */
final class UsbDisk implements Formatter.BlockDevice, AutoCloseable {
    private final UsbDeviceConnection conn;
    private final UsbInterface intf;
    private UsbEndpoint in, out;
    private int tag;
    private final long sectors;

    static UsbInterface massStorage(UsbDevice d) {
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface f = d.getInterface(i);
            if (f.getInterfaceClass() == UsbConstants.USB_CLASS_MASS_STORAGE
                    && f.getInterfaceProtocol() == 0x50) return f;
        }
        return null;
    }

    UsbDisk(UsbManager m, UsbDevice d) throws IOException {
        intf = massStorage(d);
        conn = m.openDevice(d);
        // force=true detaches Android's own driver
        if (conn == null || intf == null || !conn.claimInterface(intf, true))
            throw new IOException("Cannot open the USB drive");
        for (int i = 0; i < intf.getEndpointCount(); i++) {
            UsbEndpoint e = intf.getEndpoint(i);
            if (e.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
            if (e.getDirection() == UsbConstants.USB_DIR_IN) in = e; else out = e;
        }
        boolean ready = false;
        for (int i = 0; i < 10 && !ready; i++) {
            try { command(new byte[6], null, false); ready = true; }
            catch (IOException e) {
                command(new byte[]{0x03, 0, 0, 0, 18, 0}, new byte[18], true); // REQUEST SENSE
                try { Thread.sleep(300); } catch (InterruptedException ignored) {}
            }
        }
        if (!ready) throw new IOException("Drive is not ready");
        byte[] cap = new byte[8];
        command(new byte[]{0x25, 0, 0, 0, 0, 0, 0, 0, 0, 0}, cap, true);
        ByteBuffer b = ByteBuffer.wrap(cap);
        long last = b.getInt() & 0xFFFFFFFFL;
        if (b.getInt() != 512) throw new IOException("Only 512-byte sector drives are supported");
        if (last == 0xFFFFFFFFL) throw new IOException("Drives over 2 TB are not supported");
        sectors = last + 1;
    }

    private void transfer(UsbEndpoint ep, byte[] data, int len) throws IOException {
        for (int off = 0; off < len; ) {
            int n = conn.bulkTransfer(ep, data, off, Math.min(16384, len - off), 20000);
            if (n <= 0) throw new IOException("USB transfer failed");
            off += n;
        }
    }

    private void command(byte[] cdb, byte[] data, boolean read) throws IOException {
        int len = data == null ? 0 : data.length;
        ByteBuffer cbw = ByteBuffer.allocate(31).order(ByteOrder.LITTLE_ENDIAN);
        cbw.putInt(0x43425355).putInt(++tag).putInt(len).put((byte) (read ? 0x80 : 0))
           .put((byte) 0).put((byte) cdb.length).put(cdb);
        transfer(out, cbw.array(), 31);
        if (len > 0) transfer(read ? in : out, data, len);
        byte[] csw = new byte[13];
        transfer(in, csw, 13);
        if (csw[0] != 'U' || csw[1] != 'S' || csw[2] != 'B' || csw[3] != 'S' || csw[12] != 0)
            throw new IOException("Drive rejected command " + cdb[0]);
    }

    @Override public long sectorCount() { return sectors; }

    @Override public void write(long lba, byte[] data) throws IOException {
        int n = data.length / 512;
        ByteBuffer c = ByteBuffer.allocate(10);
        c.put((byte) 0x2A).put((byte) 0).putInt((int) lba).put((byte) 0).putShort((short) n);
        command(c.array(), data, false);
    }

    @Override public void flush() {
        try { command(new byte[]{0x35, 0, 0, 0, 0, 0, 0, 0, 0, 0}, null, false); }
        catch (IOException ignored) {} // many flash drives don't support SYNCHRONIZE CACHE
    }

    @Override public void close() {
        conn.releaseInterface(intf);
        conn.close();
    }
}
