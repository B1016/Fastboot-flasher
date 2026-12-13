package com.b1016.fastbootflasher;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** Minimal fastboot protocol client on top of Android's USB host API. */
final class FastbootDevice {
    interface Log { void log(String line); }

    private static final int CHUNK = 16384;

    private final UsbManager manager;
    private final UsbDevice device;
    private final Log log;
    private UsbDeviceConnection conn;
    private UsbInterface iface;
    private UsbEndpoint epIn;
    private UsbEndpoint epOut;

    FastbootDevice(UsbManager manager, UsbDevice device, Log log) {
        this.manager = manager;
        this.device = device;
        this.log = log;
    }

    /** Fastboot exposes a vendor interface: class 0xFF, subclass 0x42, protocol 0x03. */
    static boolean isFastboot(UsbDevice d) {
        return findInterface(d) != null;
    }

    private static UsbInterface findInterface(UsbDevice d) {
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface f = d.getInterface(i);
            if (f.getInterfaceClass() == 0xFF && f.getInterfaceSubclass() == 0x42 && f.getInterfaceProtocol() == 0x03) {
                return f;
            }
        }
        return null;
    }

    UsbDevice usbDevice() { return device; }

    boolean attached() {
        return manager.getDeviceList().containsKey(device.getDeviceName());
    }

    void open() throws IOException {
        iface = findInterface(device);
        if (iface == null) throw new IOException("This USB device has no fastboot interface.");
        conn = manager.openDevice(device);
        if (conn == null) throw new IOException("Could not open the USB device (permission missing?).");
        if (!conn.claimInterface(iface, true)) {
            close();
            throw new IOException("Could not claim the fastboot interface.");
        }
        for (int i = 0; i < iface.getEndpointCount(); i++) {
            UsbEndpoint e = iface.getEndpoint(i);
            if (e.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (e.getDirection() == UsbConstants.USB_DIR_IN) epIn = e; else epOut = e;
            }
        }
        if (epIn == null || epOut == null) {
            close();
            throw new IOException("Fastboot interface has no bulk endpoints.");
        }
    }

    void close() {
        UsbDeviceConnection c = conn;
        conn = null;
        if (c != null) {
            try { if (iface != null) c.releaseInterface(iface); } catch (Exception ignored) { }
            try { c.close(); } catch (Exception ignored) { }
        }
    }

    // ---------------------------------------------------------------- raw I/O

    void write(byte[] b, int off, int len) throws IOException {
        UsbDeviceConnection c = conn;
        if (c == null) throw new IOException("Not connected.");
        int done = 0;
        int zeros = 0;
        while (done < len) {
            int n = Math.min(CHUNK, len - done);
            int r = c.bulkTransfer(epOut, b, off + done, n, 15000);
            if (r < 0) throw new IOException(attached() ? "USB write failed." : "Device disconnected.");
            if (r == 0 && ++zeros > 5) throw new IOException("USB write stalled.");
            done += r;
        }
    }

    private static final class Resp {
        final String status;
        final String text;
        Resp(String status, String text) { this.status = status; this.text = text; }
    }

    private Resp read(long timeoutMs) throws IOException {
        UsbDeviceConnection c = conn;
        if (c == null) throw new IOException("Not connected.");
        byte[] buf = new byte[512];
        long end = System.currentTimeMillis() + timeoutMs;
        while (true) {
            int r = c.bulkTransfer(epIn, buf, buf.length, 1000);
            if (r >= 4) {
                String st = new String(buf, 0, 4, StandardCharsets.US_ASCII);
                String tx = new String(buf, 4, r - 4, StandardCharsets.UTF_8).trim();
                if (st.equals("INFO") || st.equals("TEXT")) {
                    log.log("(bootloader) " + tx);
                    end = System.currentTimeMillis() + timeoutMs;
                    continue;
                }
                return new Resp(st, tx);
            }
            if (!attached()) throw new IOException("Device disconnected.");
            if (System.currentTimeMillis() > end) throw new IOException("Timed out waiting for the device.");
        }
    }

    private void send(String cmd) throws IOException {
        byte[] c = cmd.getBytes(StandardCharsets.UTF_8);
        if (c.length > 64) throw new IOException("A fastboot command can't be longer than 64 bytes.");
        write(c, 0, c.length);
    }

    // ------------------------------------------------------------- commands

    /** Sends a command and waits for OKAY. Returns the text after OKAY. */
    String command(String cmd, long timeoutMs) throws IOException {
        send(cmd);
        Resp r = read(timeoutMs);
        if (r.status.equals("OKAY")) return r.text;
        if (r.status.equals("FAIL")) throw new IOException("Device said FAIL: " + r.text);
        throw new IOException("Unexpected reply: " + r.status + r.text);
    }

    /** Returns the variable's value, or null if the device doesn't have it. */
    String getvar(String name) {
        try {
            return command("getvar:" + name, 10000);
        } catch (IOException e) {
            return null;
        }
    }

    /** Reboot-style commands: the device usually disconnects right after answering. */
    void reboot(String cmd) throws IOException {
        send(cmd);
        Resp r = null;
        try { r = read(5000); } catch (IOException ignored) { }
        if (r != null && r.status.equals("FAIL")) throw new IOException("Device said FAIL: " + r.text);
    }

    void beginDownload(long size) throws IOException {
        if (size <= 0 || size > 0xFFFFFFFFL) throw new IOException("Bad download size " + size);
        send(String.format(Locale.US, "download:%08x", size));
        Resp r = read(15000);
        if (r.status.equals("FAIL")) throw new IOException("Device said FAIL: " + r.text);
        if (!r.status.equals("DATA")) throw new IOException("Unexpected reply: " + r.status + r.text);
        long want;
        try {
            want = Long.parseLong(r.text, 16);
        } catch (NumberFormatException e) {
            throw new IOException("Bad DATA reply: " + r.text);
        }
        if (want != size) throw new IOException("Device expects " + want + " bytes, not " + size + ".");
    }

    void endDownload() throws IOException {
        Resp r = read(180000);
        if (r.status.equals("OKAY")) return;
        if (r.status.equals("FAIL")) throw new IOException("Device said FAIL: " + r.text);
        throw new IOException("Unexpected reply: " + r.status + r.text);
    }
}
