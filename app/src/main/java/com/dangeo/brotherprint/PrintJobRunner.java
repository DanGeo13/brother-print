package com.dangeo.brotherprint;

import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Turns a PDF, photo or test page into printer-ready data and sends it with IPP. */
public final class PrintJobRunner {

    public interface Callback {
        void onProgress(String message, int percent);
        void onLog(String line);
        void onFinished(boolean success, String message);
    }

    public static final class Options {
        public int copies = 1;
        public boolean duplex = false;
        public RasterWriter.Paper paper = RasterWriter.Paper.A4;
        public int quality = 4; // 3 draft, 4 normal, 5 high
        public String pageRange = "";
    }

    /** Something that can draw page N onto a white bitmap. */
    private interface PageSource {
        int count();
        void draw(int index, Bitmap target) throws IOException;
        void close();
    }

    private final Context ctx;
    private final Printer printer;
    private final Options opt;
    private final Callback cb;
    private final Uri docUri;      // null for a test page
    private final String docMime;
    private final String docName;
    private volatile boolean cancelled;

    public PrintJobRunner(Context ctx, Printer printer, Options opt, Uri docUri, String docMime,
                          String docName, Callback cb) {
        this.ctx = ctx.getApplicationContext();
        this.printer = printer;
        this.opt = opt;
        this.docUri = docUri;
        this.docMime = docMime == null ? "" : docMime;
        this.docName = docName == null ? "Document" : docName;
        this.cb = cb;
    }

    public void cancel() {
        cancelled = true;
    }

    public void run() {
        File tmpDoc = null;
        File tmpOut = null;
        PageSource source = null;
        try {
            cb.onProgress("Talking to printer…", 2);
            Ipp.Response attrs = Ipp.getPrinterAttributes(printer);
            if (!attrs.ok()) throw new IOException("Printer refused status request: " + Ipp.statusName(attrs.status));
            List<String> formats = attrs.strs("document-format-supported");
            cb.onLog("Printer accepts: " + formats);

            boolean isPdf = docMime.equals("application/pdf") || docName.toLowerCase(Locale.ROOT).endsWith(".pdf");
            String format;
            File body;
            int pagesSent;

            if (docUri != null) {
                tmpDoc = new File(ctx.getCacheDir(), "doc.tmp");
                copyToFile(docUri, tmpDoc);
            }

            if (docUri != null && isPdf && formats.contains("application/pdf") && opt.pageRange.trim().isEmpty()) {
                // Best case: printer understands PDF itself.
                format = "application/pdf";
                body = tmpDoc;
                pagesSent = -1;
                cb.onLog("Sending PDF directly");
            } else {
                RasterWriter.Kind kind;
                if (formats.contains("image/pwg-raster")) {
                    kind = RasterWriter.Kind.PWG;
                    format = "image/pwg-raster";
                } else if (formats.contains("image/urf")) {
                    kind = RasterWriter.Kind.URF;
                    format = "image/urf";
                } else {
                    throw new IOException("This printer doesn't accept PWG or Apple raster. It accepts: " + formats);
                }

                int dpi = chooseDpi(attrs, kind);
                String sheetBack = sheetBack(attrs, kind);
                cb.onLog("Format " + format + ", " + dpi + " dpi, back side: " + sheetBack);

                if (docUri == null) source = new TestPageSource(attrs);
                else if (isPdf) source = new PdfSource(tmpDoc);
                else if (docMime.startsWith("image/") || looksLikeImage(docName)) source = new ImageSource(tmpDoc);
                else throw new IOException("Only PDFs and photos can be printed (got " + docMime + ")");

                boolean duplex = opt.duplex && attrs.has("sides-supported", "two-sided-long-edge");
                boolean copiesByPrinter = supportsCopies(attrs, opt.copies);

                List<Integer> pages = parseRange(opt.pageRange, source.count());
                if (pages.isEmpty()) throw new IOException("No pages match \"" + opt.pageRange + "\"");
                List<Integer> sequence = new ArrayList<>();
                int copyLoops = copiesByPrinter ? 1 : opt.copies;
                for (int c = 0; c < copyLoops; c++) {
                    sequence.addAll(pages);
                    // keep each copy starting on a fresh sheet when printing both sides
                    if (duplex && copyLoops > 1 && pages.size() % 2 == 1) sequence.add(-1);
                }

                tmpOut = new File(ctx.getCacheDir(), "job.raster");
                writeRaster(source, sequence, tmpOut, kind, dpi, duplex, sheetBack);
                body = tmpOut;
                pagesSent = sequence.size();
            }

            if (cancelled) throw new IOException("Cancelled");

            Ipp.Request req = new Ipp.Request(Ipp.OP_PRINT_JOB, printer)
                    .str(Ipp.T_NAME, "job-name", docUri == null ? "Test page" : docName)
                    .str(Ipp.T_MIME, "document-format", format);
            req.group(Ipp.TAG_JOB);
            if (opt.copies > 1 && (pagesSent < 0 || supportsCopies(attrs, opt.copies))) {
                req.integer(Ipp.T_INTEGER, "copies", opt.copies);
            }
            if (opt.duplex && attrs.has("sides-supported", "two-sided-long-edge")) {
                req.str(Ipp.T_KEYWORD, "sides", "two-sided-long-edge");
            } else if (attrs.has("sides-supported", "one-sided")) {
                req.str(Ipp.T_KEYWORD, "sides", "one-sided");
            }
            if (attrs.has("media-supported", opt.paper.keyword)) {
                req.str(Ipp.T_KEYWORD, "media", opt.paper.keyword);
            }
            if (attrs.values("print-quality-supported").contains(opt.quality)) {
                req.integer(Ipp.T_ENUM, "print-quality", opt.quality);
            }

            final long size = body.length();
            cb.onLog("Uploading " + (size / 1024) + " KB");
            Ipp.Response resp = Ipp.send(printer, req.end(), body, (sent, total) -> {
                int pct = 60 + (int) (35L * sent / Math.max(1, total));
                cb.onProgress("Sending to printer… " + (sent * 100 / Math.max(1, total)) + "%", pct);
            });
            if (!resp.ok()) {
                String msg = resp.str("status-message");
                throw new IOException("Printer rejected the job: " + Ipp.statusName(resp.status)
                        + (msg != null ? " (" + msg + ")" : ""));
            }
            int jobId = resp.integer("job-id", -1);
            cb.onLog("Job accepted, id " + jobId + " (" + Ipp.statusName(resp.status) + ")");
            watchJob(jobId);
        } catch (OutOfMemoryError oom) {
            cb.onFinished(false, "Ran out of memory preparing the pages. Try fewer pages at once.");
        } catch (Throwable t) {
            cb.onFinished(false, friendly(t));
        } finally {
            if (source != null) source.close();
            if (tmpDoc != null) tmpDoc.delete();
            if (tmpOut != null) tmpOut.delete();
        }
    }

    private void watchJob(int jobId) {
        if (jobId < 0) {
            cb.onFinished(true, "Sent to printer ✓");
            return;
        }
        cb.onProgress("Printing…", 97);
        for (int i = 0; i < 90 && !cancelled; i++) {
            try {
                Thread.sleep(2000);
                byte[] req = new Ipp.Request(Ipp.OP_GET_JOB_ATTRIBUTES, printer)
                        .integer(Ipp.T_INTEGER, "job-id", jobId)
                        .strs(Ipp.T_KEYWORD, "requested-attributes", "job-state", "job-state-reasons")
                        .end();
                Ipp.Response r = Ipp.send(printer, req, null, null);
                int state = r.integer("job-state", 0);
                switch (state) {
                    case 9:
                        cb.onFinished(true, "Printed ✓");
                        return;
                    case 7:
                        cb.onFinished(false, "Job was cancelled at the printer");
                        return;
                    case 8:
                        cb.onFinished(false, "Printer aborted the job: " + r.strs("job-state-reasons"));
                        return;
                    case 6:
                        cb.onProgress("Printer paused: " + r.strs("job-state-reasons"), 97);
                        break;
                    default:
                        cb.onProgress(state == 5 ? "Printing…" : "Waiting in printer queue…", 97);
                }
            } catch (Exception e) {
                // Some printers forget finished jobs quickly; assume success.
                cb.onFinished(true, "Sent to printer ✓");
                return;
            }
        }
        cb.onFinished(true, "Sent to printer ✓ (still printing)");
    }

    // ---------------------------------------------------------------- raster

    private void writeRaster(PageSource src, List<Integer> sequence, File outFile, RasterWriter.Kind kind,
                             int dpi, boolean duplex, String sheetBack) throws IOException {
        int w = opt.paper.widthPx(dpi);
        int h = opt.paper.heightPx(dpi);
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        byte[] gray = new byte[w * h];
        int[] row = new int[w];
        try (RasterWriter rw = new RasterWriter(outFile, kind, sequence.size())) {
            for (int i = 0; i < sequence.size(); i++) {
                if (cancelled) throw new IOException("Cancelled");
                cb.onProgress("Preparing page " + (i + 1) + " of " + sequence.size() + "…",
                        5 + 55 * i / sequence.size());
                bmp.eraseColor(Color.WHITE);
                int idx = sequence.get(i);
                if (idx >= 0) src.draw(idx, bmp);

                // Back side of a sheet may need flipping, depending on the printer.
                boolean back = duplex && (i % 2 == 1);
                boolean flipY = false, flipX = false;
                if (back) {
                    if ("flipped".equals(sheetBack)) {
                        flipY = true;
                    } else if ("rotated".equals(sheetBack)) {
                        flipX = true;
                        flipY = true;
                    }
                }
                for (int y = 0; y < h; y++) {
                    bmp.getPixels(row, 0, w, 0, y, w, 1);
                    int base = (flipY ? (h - 1 - y) : y) * w;
                    for (int x = 0; x < w; x++) {
                        int c = row[x];
                        int lum = (((c >> 16) & 0xFF) * 77 + ((c >> 8) & 0xFF) * 150 + (c & 0xFF) * 29) >> 8;
                        gray[base + (flipX ? (w - 1 - x) : x)] = (byte) lum;
                    }
                }
                rw.writePage(gray, w, h, dpi, opt.paper, duplex, false, opt.quality,
                        flipX ? -1 : 1, flipY ? -1 : 1);
            }
        } finally {
            bmp.recycle();
        }
    }

    private static int chooseDpi(Ipp.Response a, RasterWriter.Kind kind) {
        List<Integer> dpis = new ArrayList<>();
        if (kind == RasterWriter.Kind.PWG) {
            for (int[] r : a.intArrays("pwg-raster-document-resolution-supported")) {
                if (r.length >= 3 && r[2] == 3) dpis.add(r[0]); // units 3 = dots per inch
            }
        } else {
            for (String s : a.strs("urf-supported")) {
                if (s.startsWith("RS")) {
                    for (String part : s.substring(2).split("-")) {
                        try {
                            dpis.add(Integer.parseInt(part.trim()));
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
            }
        }
        if (dpis.isEmpty() || dpis.contains(300)) return 300;
        int best = dpis.get(0);
        for (int d : dpis) if (Math.abs(d - 300) < Math.abs(best - 300)) best = d;
        return best;
    }

    private static String sheetBack(Ipp.Response a, RasterWriter.Kind kind) {
        if (kind == RasterWriter.Kind.PWG) {
            String s = a.str("pwg-raster-document-sheet-back");
            return s == null ? "normal" : s;
        }
        for (String s : a.strs("urf-supported")) {
            switch (s) {
                case "DM2": return "flipped";
                case "DM3": return "rotated";
                case "DM4": return "manual-tumble";
            }
        }
        return "normal";
    }

    private static boolean supportsCopies(Ipp.Response a, int copies) {
        if (copies <= 1) return true;
        for (int[] r : a.intArrays("copies-supported")) {
            if (r.length >= 2 && r[1] >= copies) return true;
        }
        return false;
    }

    /** "1-3,5" -> [0,1,2,4]. Empty means all pages. */
    static List<Integer> parseRange(String text, int count) {
        List<Integer> out = new ArrayList<>();
        String t = text == null ? "" : text.replace(" ", "");
        if (t.isEmpty()) {
            for (int i = 0; i < count; i++) out.add(i);
            return out;
        }
        for (String part : t.split(",")) {
            if (part.isEmpty()) continue;
            try {
                int a, b;
                if (part.contains("-")) {
                    String[] ab = part.split("-", 2);
                    a = ab[0].isEmpty() ? 1 : Integer.parseInt(ab[0]);
                    b = ab[1].isEmpty() ? count : Integer.parseInt(ab[1]);
                } else {
                    a = b = Integer.parseInt(part);
                }
                for (int p = Math.max(1, a); p <= Math.min(count, b); p++) out.add(p - 1);
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    /** Matrix that fits a srcW x srcH page into the target, rotating landscape content to portrait. */
    private static Matrix fitMatrix(float srcW, float srcH, int dstW, int dstH, int margin) {
        float availW = dstW - 2f * margin, availH = dstH - 2f * margin;
        boolean rotate = srcW > srcH;
        Matrix m = new Matrix();
        if (!rotate) {
            float s = Math.min(availW / srcW, availH / srcH);
            m.postScale(s, s);
            m.postTranslate((dstW - srcW * s) / 2f, (dstH - srcH * s) / 2f);
        } else {
            float s = Math.min(availW / srcH, availH / srcW);
            m.postScale(s, s);
            m.postRotate(90);
            m.postTranslate(srcH * s, 0);
            m.postTranslate((dstW - srcH * s) / 2f, (dstH - srcW * s) / 2f);
        }
        return m;
    }

    // ---------------------------------------------------------------- page sources

    private static final class PdfSource implements PageSource {
        private final ParcelFileDescriptor fd;
        private final PdfRenderer renderer;

        PdfSource(File f) throws IOException {
            fd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
            try {
                renderer = new PdfRenderer(fd);
            } catch (IOException | SecurityException e) {
                fd.close();
                throw new IOException("Couldn't open this PDF (it may be password-protected)");
            }
        }

        @Override public int count() { return renderer.getPageCount(); }

        @Override public void draw(int index, Bitmap target) {
            try (PdfRenderer.Page page = renderer.openPage(index)) {
                Matrix m = fitMatrix(page.getWidth(), page.getHeight(), target.getWidth(), target.getHeight(), 0);
                page.render(target, null, m, PdfRenderer.Page.RENDER_MODE_FOR_PRINT);
            }
        }

        @Override public void close() {
            try {
                renderer.close();
            } catch (Exception ignored) {
            }
            try {
                fd.close();
            } catch (Exception ignored) {
            }
        }
    }

    private final class ImageSource implements PageSource {
        private final File file;

        ImageSource(File f) { file = f; }

        @Override public int count() { return 1; }

        @Override public void draw(int index, Bitmap target) throws IOException {
            final int tw = target.getWidth(), th = target.getHeight();
            ImageDecoder.Source src = ImageDecoder.createSource(file);
            Bitmap img = ImageDecoder.decodeBitmap(src, (decoder, info, s) -> {
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                int iw = info.getSize().getWidth(), ih = info.getSize().getHeight();
                boolean rot = iw > ih;
                float scale = rot ? Math.min((float) th / iw, (float) tw / ih)
                        : Math.min((float) tw / iw, (float) th / ih);
                if (scale < 1f) {
                    decoder.setTargetSize(Math.max(1, Math.round(iw * scale)), Math.max(1, Math.round(ih * scale)));
                }
            });
            int margin = Math.round(target.getWidth() * 0.025f); // small white border
            Matrix m = fitMatrix(img.getWidth(), img.getHeight(), tw, th, margin);
            Canvas c = new Canvas(target);
            Paint p = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
            c.drawBitmap(img, m, p);
            img.recycle();
        }

        @Override public void close() {}
    }

    private final class TestPageSource implements PageSource {
        private final Ipp.Response attrs;

        TestPageSource(Ipp.Response a) { attrs = a; }

        @Override public int count() { return 1; }

        @Override public void draw(int index, Bitmap target) {
            Canvas c = new Canvas(target);
            float u = target.getWidth() / 2480f; // scale relative to A4 @ 300 dpi
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(Color.BLACK);

            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(8 * u);
            c.drawRect(150 * u, 150 * u, target.getWidth() - 150 * u, target.getHeight() - 150 * u, p);

            p.setStyle(Paint.Style.FILL);
            p.setTextSize(150 * u);
            p.setFakeBoldText(true);
            c.drawText("Brother Print", 300 * u, 520 * u, p);
            p.setFakeBoldText(false);
            p.setTextSize(70 * u);
            c.drawText("Test page — your app is talking to the printer!", 300 * u, 680 * u, p);

            p.setTextSize(55 * u);
            String model = attrs.str("printer-make-and-model");
            c.drawText("Printer: " + (model != null ? model : printer.name), 300 * u, 860 * u, p);
            c.drawText("Address: " + printer.httpUrl(), 300 * u, 950 * u, p);
            c.drawText("Printed: " + DateFormat.getDateTimeInstance().format(new Date()), 300 * u, 1040 * u, p);
            c.drawText("Paper: " + opt.paper.name() + "   Quality: " + opt.quality, 300 * u, 1130 * u, p);

            // Grey scale bar
            float left = 300 * u, top = 1300 * u, bw = 180 * u;
            for (int i = 0; i < 10; i++) {
                int g = 255 - i * 255 / 9;
                p.setColor(Color.rgb(g, g, g));
                c.drawRect(left + i * bw, top, left + (i + 1) * bw, top + 220 * u, p);
            }
            p.setColor(Color.BLACK);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(4 * u);
            c.drawRect(left, top, left + 10 * bw, top + 220 * u, p);

            // Fine lines
            p.setStrokeWidth(2 * u);
            for (int i = 0; i < 40; i++) {
                float y = 1700 * u + i * 20 * u;
                c.drawLine(300 * u, y, target.getWidth() - 300 * u, y, p);
            }
            // Circles
            for (int i = 1; i <= 8; i++) {
                c.drawCircle(target.getWidth() / 2f, 2900 * u, i * 45 * u, p);
            }
        }

        @Override public void close() {}
    }

    // ---------------------------------------------------------------- helpers

    private void copyToFile(Uri uri, File dst) throws IOException {
        ContentResolver cr = ctx.getContentResolver();
        try (InputStream in = cr.openInputStream(uri); OutputStream out = new FileOutputStream(dst)) {
            if (in == null) throw new IOException("Couldn't open the file");
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private static boolean looksLikeImage(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png") || n.endsWith(".webp")
                || n.endsWith(".heic") || n.endsWith(".heif") || n.endsWith(".gif") || n.endsWith(".bmp");
    }

    private static String friendly(Throwable t) {
        String m = t.getMessage();
        if (t instanceof java.net.SocketTimeoutException) return "Printer didn't answer in time. Is it switched on and on the same Wi-Fi?";
        if (t instanceof java.net.ConnectException) return "Couldn't connect to the printer. Check it's on and on the same Wi-Fi.";
        if (t instanceof java.net.UnknownHostException) return "Couldn't find the printer's address.";
        return m != null ? m : t.getClass().getSimpleName();
    }
}
