package com.dangeo.brotherprint;

import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Writes 8-bit greyscale pages as PWG Raster (Mopria) or Apple Raster / URF (AirPrint).
 * Both formats use the same run-length compression; only the headers differ.
 */
public final class RasterWriter implements Closeable {

    public enum Kind { PWG, URF }

    /** Paper sizes the app offers. */
    public enum Paper {
        A4("iso_a4_210x297mm", 210.0, 297.0, 595, 842),
        LETTER("na_letter_8.5x11in", 215.9, 279.4, 612, 792);

        public final String keyword;
        public final double widthMm, heightMm;
        public final int widthPt, heightPt;

        Paper(String keyword, double wMm, double hMm, int wPt, int hPt) {
            this.keyword = keyword;
            this.widthMm = wMm;
            this.heightMm = hMm;
            this.widthPt = wPt;
            this.heightPt = hPt;
        }

        public int widthPx(int dpi) { return (int) Math.round(widthMm / 25.4 * dpi); }
        public int heightPx(int dpi) { return (int) Math.round(heightMm / 25.4 * dpi); }
    }

    private final OutputStream out;
    private final Kind kind;
    private final int totalPages;

    public RasterWriter(File file, Kind kind, int totalPages) throws IOException {
        this(new FileOutputStream(file), kind, totalPages);
    }

    public RasterWriter(OutputStream os, Kind kind, int totalPages) throws IOException {
        this.out = new BufferedOutputStream(os, 256 * 1024);
        this.kind = kind;
        this.totalPages = totalPages;
        if (kind == Kind.PWG) {
            out.write("RaS2".getBytes(StandardCharsets.US_ASCII));
        } else {
            out.write("UNIRAST".getBytes(StandardCharsets.US_ASCII));
            out.write(0);
            writeInt(out, totalPages);
        }
    }

    /**
     * @param gray       width*height bytes, 0 = black, 255 = white
     * @param quality    IPP print-quality: 3 draft, 4 normal, 5 high
     * @param crossFeed  1 normal, -1 if the page was mirrored horizontally
     * @param feed       1 normal, -1 if the page was mirrored vertically
     */
    public void writePage(byte[] gray, int width, int height, int dpi, Paper paper,
                          boolean duplex, boolean tumble, int quality,
                          int crossFeed, int feed) throws IOException {
        if (kind == Kind.PWG) {
            out.write(pwgHeader(width, height, dpi, paper, duplex, tumble, quality, crossFeed, feed));
        } else {
            out.write(urfHeader(width, height, dpi, duplex, tumble, quality));
        }
        compress(out, gray, width, height);
    }

    private byte[] pwgHeader(int w, int h, int dpi, Paper paper, boolean duplex, boolean tumble,
                             int quality, int crossFeed, int feed) {
        byte[] hdr = new byte[1796];
        ByteBuffer bb = ByteBuffer.wrap(hdr); // big-endian
        putString(hdr, 0, "PwgRaster");          // MediaClass / PwgRaster
        bb.putInt(272, duplex ? 1 : 0);          // Duplex
        bb.putInt(276, dpi);                     // HWResolution x
        bb.putInt(280, dpi);                     // HWResolution y
        bb.putInt(340, 1);                       // NumCopies
        bb.putInt(352, paper.widthPt);           // PageSize (points)
        bb.putInt(356, paper.heightPt);
        bb.putInt(368, tumble ? 1 : 0);          // Tumble
        bb.putInt(372, w);                       // Width
        bb.putInt(376, h);                       // Height
        bb.putInt(384, 8);                       // BitsPerColor
        bb.putInt(388, 8);                       // BitsPerPixel
        bb.putInt(392, w);                       // BytesPerLine
        bb.putInt(396, 0);                       // ColorOrder: chunky
        bb.putInt(400, 18);                      // ColorSpace: sGray
        bb.putInt(420, 1);                       // NumColors
        bb.putInt(452, totalPages);              // TotalPageCount
        bb.putInt(456, crossFeed);               // CrossFeedTransform
        bb.putInt(460, feed);                    // FeedTransform
        bb.putInt(480, 0xFFFFFF);                // AlternatePrimary
        bb.putInt(484, quality);                 // PrintQuality
        putString(hdr, 1732, paper.keyword);     // PageSizeName
        return hdr;
    }

    private byte[] urfHeader(int w, int h, int dpi, boolean duplex, boolean tumble, int quality) {
        byte[] hdr = new byte[32];
        ByteBuffer bb = ByteBuffer.wrap(hdr);
        hdr[0] = 8;                                   // bits per pixel
        hdr[1] = 0;                                   // colour space: sGray
        hdr[2] = (byte) (duplex ? (tumble ? 2 : 3) : 1); // 1 simplex, 2 short edge, 3 long edge
        hdr[3] = (byte) quality;
        bb.putInt(12, w);
        bb.putInt(16, h);
        bb.putInt(20, dpi);
        return hdr;
    }

    /** PWG / URF run-length compression (line repeat + PackBits-style pixel runs). */
    static void compress(OutputStream out, byte[] g, int w, int h) throws IOException {
        int y = 0;
        while (y < h) {
            int repeat = 0;
            while (y + repeat + 1 < h && repeat < 255 && rowsEqual(g, w, y, y + repeat + 1)) repeat++;
            out.write(repeat);
            encodeRow(out, g, y * w, w);
            y += repeat + 1;
        }
    }

    private static boolean rowsEqual(byte[] g, int w, int a, int b) {
        int oa = a * w, ob = b * w;
        for (int i = 0; i < w; i++) if (g[oa + i] != g[ob + i]) return false;
        return true;
    }

    private static void encodeRow(OutputStream out, byte[] g, int off, int w) throws IOException {
        int x = 0;
        while (x < w) {
            int run = 1;
            while (x + run < w && run < 128 && g[off + x + run] == g[off + x]) run++;
            if (run >= 2 || x + 1 >= w) {
                out.write(run - 1);          // 0..127: repeat next pixel (n+1) times
                out.write(g[off + x]);
                x += run;
            } else {
                int start = x;
                int n = 1;
                x++;
                while (x < w && n < 128) {
                    if (x + 1 < w && g[off + x] == g[off + x + 1]) break;
                    n++;
                    x++;
                }
                if (n == 1) {
                    out.write(0);
                    out.write(g[off + start]);
                } else {
                    out.write(257 - n);      // 129..255: (257-n) literal pixels follow
                    out.write(g, off + start, n);
                }
            }
        }
    }

    private static void putString(byte[] dst, int off, String s) {
        byte[] b = s.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(b, 0, dst, off, Math.min(b.length, 63));
    }

    private static void writeInt(OutputStream o, int v) throws IOException {
        o.write((v >>> 24) & 0xFF);
        o.write((v >>> 16) & 0xFF);
        o.write((v >>> 8) & 0xFF);
        o.write(v & 0xFF);
    }

    @Override
    public void close() throws IOException {
        out.close();
    }
}
