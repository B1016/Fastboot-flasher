package com.b1016.fastbootflasher;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Splits raw or Android-sparse images into sparse "pieces" that each fit in the
 * device's max-download-size. Pure Java, no Android classes.
 */
final class Sparse {
    interface Sink { void write(byte[] b, int off, int len) throws IOException; }

    /** Random-access input, so a piece can be built without reading the whole file. */
    interface Source {
        long size() throws IOException;
        int read(long pos, byte[] dst, int off, int len) throws IOException;
    }

    static final long MAGIC = 0xED26FF3AL;
    static final int RAW_BLK = 4096;
    static final int T_RAW = 0xCAC1, T_FILL = 0xCAC2, T_DONT = 0xCAC3, T_CRC = 0xCAC4;
    private static final int FILE_HDR = 28, CHUNK_HDR = 12;

    static final class Seg {
        final int type;
        final long start, blocks, srcOff, srcLen, fill;
        Seg(int type, long start, long blocks, long srcOff, long srcLen, long fill) {
            this.type = type; this.start = start; this.blocks = blocks;
            this.srcOff = srcOff; this.srcLen = srcLen; this.fill = fill;
        }
    }

    static final class Image {
        int blk;
        long totalBlocks;
        final List<Seg> segs = new ArrayList<>();
    }

    static final class Piece {
        final List<Seg> segs = new ArrayList<>();
        long size = FILE_HDR + CHUNK_HDR; // file header + worst-case trailing gap chunk
    }

    // ---- little-endian helpers ----
    static long u32(byte[] b, int o) {
        return (b[o] & 0xFFL) | (b[o + 1] & 0xFFL) << 8 | (b[o + 2] & 0xFFL) << 16 | (b[o + 3] & 0xFFL) << 24;
    }
    static int u16(byte[] b, int o) { return (b[o] & 0xFF) | (b[o + 1] & 0xFF) << 8; }
    static void put32(byte[] b, int o, long v) {
        b[o] = (byte) v; b[o + 1] = (byte) (v >> 8); b[o + 2] = (byte) (v >> 16); b[o + 3] = (byte) (v >> 24);
    }
    static void put16(byte[] b, int o, int v) { b[o] = (byte) v; b[o + 1] = (byte) (v >> 8); }

    static void readFully(Source s, long pos, byte[] b, int off, int len) throws IOException {
        while (len > 0) {
            int n = s.read(pos, b, off, len);
            if (n <= 0) throw new IOException("Unexpected end of file at byte " + pos);
            pos += n; off += n; len -= n;
        }
    }

    static boolean isSparse(Source s) throws IOException {
        if (s.size() < FILE_HDR) return false;
        byte[] b = new byte[4];
        readFully(s, 0, b, 0, 4);
        return u32(b, 0) == MAGIC;
    }

    /** A plain (raw) image is treated as one big RAW chunk of 4 KiB blocks. */
    static Image fromRaw(long len) {
        Image img = new Image();
        img.blk = RAW_BLK;
        img.totalBlocks = (len + RAW_BLK - 1) / RAW_BLK;
        img.segs.add(new Seg(T_RAW, 0, img.totalBlocks, 0, len, 0));
        return img;
    }

    static Image fromSparse(Source src) throws IOException {
        long fileLen = src.size();
        byte[] h = new byte[FILE_HDR];
        readFully(src, 0, h, 0, FILE_HDR);
        if (u32(h, 0) != MAGIC) throw new IOException("Not a sparse image");
        int major = u16(h, 4);
        int fhs = u16(h, 8), chs = u16(h, 10);
        long blk = u32(h, 12), total = u32(h, 16), chunks = u32(h, 20);
        if (major != 1) throw new IOException("Unsupported sparse image version " + major);
        if (fhs < FILE_HDR || chs < CHUNK_HDR || blk == 0 || blk % 4 != 0 || blk > (1 << 24))
            throw new IOException("Corrupt sparse image header");

        Image img = new Image();
        img.blk = (int) blk;
        img.totalBlocks = total;
        byte[] c = new byte[CHUNK_HDR];
        byte[] f = new byte[4];
        long pos = fhs, block = 0;
        for (long i = 0; i < chunks; i++) {
            readFully(src, pos, c, 0, CHUNK_HDR);
            int type = u16(c, 0);
            long csz = u32(c, 4), tsz = u32(c, 8);
            long data = pos + chs, dlen = tsz - chs;
            if (dlen < 0 || pos + tsz > fileLen) throw new IOException("Corrupt sparse image (chunk " + i + ")");
            switch (type) {
                case T_RAW:
                    if (dlen != csz * blk) throw new IOException("Corrupt sparse image (raw chunk " + i + ")");
                    if (csz > 0) img.segs.add(new Seg(T_RAW, block, csz, data, dlen, 0));
                    block += csz;
                    break;
                case T_FILL:
                    if (dlen < 4) throw new IOException("Corrupt sparse image (fill chunk " + i + ")");
                    readFully(src, data, f, 0, 4);
                    if (csz > 0) img.segs.add(new Seg(T_FILL, block, csz, 0, 0, u32(f, 0)));
                    block += csz;
                    break;
                case T_DONT:
                    block += csz;
                    break;
                case T_CRC:
                    break;
                default:
                    throw new IOException("Unknown sparse chunk type 0x" + Integer.toHexString(type));
            }
            pos += tsz;
        }
        if (block != total) throw new IOException("Corrupt sparse image (block count mismatch)");
        return img;
    }

    /** Groups the image's chunks into pieces whose total size stays within maxDl. */
    static List<Piece> plan(Image img, long maxDl) throws IOException {
        long blk = img.blk;
        List<Piece> out = new ArrayList<>();
        Piece cur = new Piece();
        for (Seg s : img.segs) {
            if (s.type == T_FILL) {
                long cost = 2 * CHUNK_HDR + 4;
                if (cur.size + cost > maxDl) {
                    if (cur.segs.isEmpty()) throw new IOException("Device max download size is too small");
                    out.add(cur);
                    cur = new Piece();
                }
                cur.segs.add(s);
                cur.size += cost;
                continue;
            }
            long off = 0;
            while (off < s.blocks) {
                long room = maxDl - cur.size - 2 * CHUNK_HDR;
                long n = Math.min(s.blocks - off, room / blk);
                if (n <= 0) {
                    if (cur.segs.isEmpty()) throw new IOException("Device max download size is too small");
                    out.add(cur);
                    cur = new Piece();
                    continue;
                }
                long rem = s.srcLen - off * blk;
                long len = Math.max(0, Math.min(rem, n * blk));
                cur.segs.add(new Seg(T_RAW, s.start + off, n, s.srcOff + off * blk, len, 0));
                cur.size += 2 * CHUNK_HDR + n * blk;
                off += n;
            }
        }
        if (!cur.segs.isEmpty() || out.isEmpty()) out.add(cur);
        return out;
    }

    /** The piece's chunks with "don't care" gaps filled in so it covers the whole image. */
    static List<Seg> expand(Piece p, Image img) {
        List<Seg> out = new ArrayList<>();
        long end = 0;
        for (Seg s : p.segs) {
            if (s.start > end) out.add(new Seg(T_DONT, end, s.start - end, 0, 0, 0));
            out.add(s);
            end = s.start + s.blocks;
        }
        if (end < img.totalBlocks) out.add(new Seg(T_DONT, end, img.totalBlocks - end, 0, 0, 0));
        return out;
    }

    static long dataLen(Seg s, long blk) {
        if (s.type == T_RAW) return s.blocks * blk;
        if (s.type == T_FILL) return 4;
        return 0;
    }

    static long pieceSize(List<Seg> segs, long blk) {
        long n = FILE_HDR;
        for (Seg s : segs) n += CHUNK_HDR + dataLen(s, blk);
        return n;
    }

    /** Writes one piece as a complete sparse image. */
    static void emit(List<Seg> segs, Image img, Source src, Sink out, byte[] buf) throws IOException {
        byte[] h = new byte[FILE_HDR];
        put32(h, 0, MAGIC);
        put16(h, 4, 1);
        put16(h, 6, 0);
        put16(h, 8, FILE_HDR);
        put16(h, 10, CHUNK_HDR);
        put32(h, 12, img.blk);
        put32(h, 16, img.totalBlocks);
        put32(h, 20, segs.size());
        put32(h, 24, 0);
        out.write(h, 0, h.length);

        byte[] c = new byte[CHUNK_HDR];
        for (Seg s : segs) {
            put16(c, 0, s.type);
            put16(c, 2, 0);
            put32(c, 4, s.blocks);
            put32(c, 8, CHUNK_HDR + dataLen(s, img.blk));
            out.write(c, 0, CHUNK_HDR);
            if (s.type == T_RAW) {
                copyPadded(src, s.srcOff, s.srcLen, s.blocks * img.blk, out, buf);
            } else if (s.type == T_FILL) {
                byte[] f = new byte[4];
                put32(f, 0, s.fill);
                out.write(f, 0, 4);
            }
        }
    }

    /** Copies len bytes from the source, then zero-pads up to total bytes. */
    static void copyPadded(Source src, long off, long len, long total, Sink out, byte[] buf) throws IOException {
        long done = 0;
        while (done < len) {
            int n = (int) Math.min(buf.length, len - done);
            readFully(src, off + done, buf, 0, n);
            out.write(buf, 0, n);
            done += n;
        }
        if (done < total) {
            Arrays.fill(buf, (byte) 0);
            while (done < total) {
                int n = (int) Math.min(buf.length, total - done);
                out.write(buf, 0, n);
                done += n;
            }
        }
    }
}
