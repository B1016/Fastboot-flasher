package com.b1016.fastbootflasher;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Uploads an image to the device (splitting it if needed) and flashes or boots it. */
final class Flasher {
    interface Progress { void update(int percent); }

    private Flasher() { }

    /** Parses values like "0x10000000" or "268435456". Returns 0 if unreadable. */
    static long parseSize(String v) {
        if (v == null) return 0;
        v = v.trim();
        try {
            if (v.startsWith("0x") || v.startsWith("0X")) return Long.parseLong(v.substring(2), 16);
            return Long.parseLong(v);
        } catch (NumberFormatException e) {
            try { return Long.parseLong(v, 16); } catch (NumberFormatException e2) { return 0; }
        }
    }

    /**
     * @param partition target partition, or null to boot the image without flashing it
     */
    static void send(FastbootDevice dev, Sparse.Source src, long maxDl, String partition,
                     Progress pr, FastbootDevice.Log log) throws IOException {
        long len = src.size();
        if (len <= 0) throw new IOException("The file is empty or its size can't be read.");
        boolean sparse = Sparse.isSparse(src);
        byte[] buf = new byte[1 << 20];

        if (len <= maxDl) {
            log.log("Uploading " + len + " bytes" + (sparse ? " (sparse image)" : "") + "...");
            Counter c = new Counter(dev, len, pr);
            dev.beginDownload(len);
            Sparse.copyPadded(src, 0, len, len, c, buf);
            dev.endDownload();
            if (partition == null) {
                log.log("Booting...");
                dev.command("boot", 60000);
            } else {
                log.log("Flashing " + partition + "...");
                dev.command("flash:" + partition, 600000);
            }
            return;
        }

        if (partition == null) {
            throw new IOException("This image is bigger than the device's max download size, so it can't be booted.");
        }
        log.log("Image is bigger than the device's download limit (" + maxDl + " bytes), splitting it...");
        Sparse.Image img = sparse ? Sparse.fromSparse(src) : Sparse.fromRaw(len);
        List<Sparse.Piece> pieces = Sparse.plan(img, maxDl);
        List<List<Sparse.Seg>> expanded = new ArrayList<>();
        long total = 0;
        for (Sparse.Piece p : pieces) {
            List<Sparse.Seg> segs = Sparse.expand(p, img);
            expanded.add(segs);
            total += Sparse.pieceSize(segs, img.blk);
        }
        Counter c = new Counter(dev, total, pr);
        for (int i = 0; i < pieces.size(); i++) {
            List<Sparse.Seg> segs = expanded.get(i);
            long size = Sparse.pieceSize(segs, img.blk);
            log.log("Part " + (i + 1) + " of " + pieces.size() + " (" + size + " bytes)");
            dev.beginDownload(size);
            Sparse.emit(segs, img, src, c, buf);
            dev.endDownload();
            dev.command("flash:" + partition, 600000);
        }
    }

    private static final class Counter implements Sparse.Sink {
        private final FastbootDevice dev;
        private final long total;
        private final Progress pr;
        private long done;
        private int last = -1;

        Counter(FastbootDevice dev, long total, Progress pr) {
            this.dev = dev;
            this.total = Math.max(1, total);
            this.pr = pr;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            dev.write(b, off, len);
            done += len;
            int p = (int) Math.min(100, done * 100 / total);
            if (p != last) {
                last = p;
                pr.update(p);
            }
        }
    }
}
