package com.dangeo.brotherprint;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A tiny IPP/2.0 client: builds requests, sends them over HTTP and parses replies.
 * This is the same protocol AirPrint and Mopria use, so it works with the printer's
 * built-in network service without any Brother driver.
 */
public final class Ipp {
    private Ipp() {}

    // Operations
    public static final int OP_PRINT_JOB = 0x0002;
    public static final int OP_GET_JOB_ATTRIBUTES = 0x0009;
    public static final int OP_GET_PRINTER_ATTRIBUTES = 0x000B;

    // Delimiter tags
    public static final int TAG_OPERATION = 0x01;
    public static final int TAG_JOB = 0x02;
    public static final int TAG_END = 0x03;

    // Value tags
    public static final int T_INTEGER = 0x21;
    public static final int T_BOOLEAN = 0x22;
    public static final int T_ENUM = 0x23;
    public static final int T_DATETIME = 0x31;
    public static final int T_RESOLUTION = 0x32;
    public static final int T_RANGE = 0x33;
    public static final int T_BEGIN_COLLECTION = 0x34;
    public static final int T_END_COLLECTION = 0x37;
    public static final int T_TEXT = 0x41;
    public static final int T_NAME = 0x42;
    public static final int T_KEYWORD = 0x44;
    public static final int T_URI = 0x45;
    public static final int T_CHARSET = 0x47;
    public static final int T_LANGUAGE = 0x48;
    public static final int T_MIME = 0x49;

    private static final AtomicInteger REQUEST_ID = new AtomicInteger(1);

    public interface UploadProgress {
        void onProgress(long sent, long total);
    }

    /** Builds an IPP request body. */
    public static final class Request {
        private final ByteArrayOutputStream b = new ByteArrayOutputStream();

        public Request(int operation, Printer printer) {
            b.write(2); // version 2.0
            b.write(0);
            u16(operation);
            u32(REQUEST_ID.getAndIncrement());
            b.write(TAG_OPERATION);
            str(T_CHARSET, "attributes-charset", "utf-8");
            str(T_LANGUAGE, "attributes-natural-language", "en");
            str(T_URI, "printer-uri", printer.ippUri());
            str(T_NAME, "requesting-user-name", "Android");
        }

        public Request group(int tag) {
            b.write(tag);
            return this;
        }

        public Request str(int tag, String name, String value) {
            raw(tag, name, value.getBytes(StandardCharsets.UTF_8));
            return this;
        }

        /** A 1setOf value: first value carries the name, the rest have an empty name. */
        public Request strs(int tag, String name, String... values) {
            for (int i = 0; i < values.length; i++) {
                raw(tag, i == 0 ? name : "", values[i].getBytes(StandardCharsets.UTF_8));
            }
            return this;
        }

        public Request integer(int tag, String name, int v) {
            raw(tag, name, new byte[]{(byte) (v >>> 24), (byte) (v >>> 16), (byte) (v >>> 8), (byte) v});
            return this;
        }

        private void raw(int tag, String name, byte[] value) {
            byte[] n = name.getBytes(StandardCharsets.UTF_8);
            b.write(tag);
            u16(n.length);
            b.write(n, 0, n.length);
            u16(value.length);
            b.write(value, 0, value.length);
        }

        private void u16(int v) {
            b.write((v >>> 8) & 0xFF);
            b.write(v & 0xFF);
        }

        private void u32(int v) {
            u16(v >>> 16);
            u16(v);
        }

        public byte[] end() {
            b.write(TAG_END);
            return b.toByteArray();
        }
    }

    /** A parsed IPP response. All groups are merged into one attribute map. */
    public static final class Response {
        public int status;
        public final Map<String, List<Object>> attrs = new LinkedHashMap<>();

        public boolean ok() {
            return status < 0x0100;
        }

        public List<Object> values(String name) {
            List<Object> v = attrs.get(name);
            return v == null ? Collections.emptyList() : v;
        }

        public String str(String name) {
            List<Object> v = values(name);
            return v.isEmpty() ? null : String.valueOf(v.get(0));
        }

        public List<String> strs(String name) {
            List<String> out = new ArrayList<>();
            for (Object o : values(name)) out.add(String.valueOf(o));
            return out;
        }

        public int integer(String name, int def) {
            List<Object> v = values(name);
            if (!v.isEmpty() && v.get(0) instanceof Integer) return (Integer) v.get(0);
            return def;
        }

        public List<int[]> intArrays(String name) {
            List<int[]> out = new ArrayList<>();
            for (Object o : values(name)) if (o instanceof int[]) out.add((int[]) o);
            return out;
        }

        public boolean has(String name, String value) {
            for (Object o : values(name)) if (value.equals(String.valueOf(o))) return true;
            return false;
        }
    }

    /** Parses an IPP response. Collections (e.g. media-col-database) are skipped. */
    public static Response parse(byte[] d) throws IOException {
        if (d.length < 9) throw new IOException("Printer sent an empty reply");
        Response r = new Response();
        r.status = ((d[2] & 0xFF) << 8) | (d[3] & 0xFF);
        int pos = 8;
        String last = null;
        int depth = 0;
        while (pos < d.length) {
            int tag = d[pos++] & 0xFF;
            if (tag == TAG_END) break;
            if (tag < 0x10) { // new group
                last = null;
                continue;
            }
            if (pos + 2 > d.length) break;
            int nameLen = ((d[pos] & 0xFF) << 8) | (d[pos + 1] & 0xFF);
            pos += 2;
            String name = new String(d, pos, nameLen, StandardCharsets.UTF_8);
            pos += nameLen;
            if (pos + 2 > d.length) break;
            int valLen = ((d[pos] & 0xFF) << 8) | (d[pos + 1] & 0xFF);
            pos += 2;
            if (pos + valLen > d.length) break;
            int vstart = pos;
            pos += valLen;

            if (tag == T_BEGIN_COLLECTION) {
                if (depth == 0) {
                    if (nameLen > 0) last = name;
                    if (last != null) add(r, last, "(collection)");
                }
                depth++;
                continue;
            }
            if (tag == T_END_COLLECTION) {
                if (depth > 0) depth--;
                continue;
            }
            if (depth > 0) continue;
            if (nameLen > 0) last = name;
            if (last == null) continue;
            add(r, last, decode(tag, d, vstart, valLen));
        }
        return r;
    }

    private static void add(Response r, String name, Object value) {
        List<Object> list = r.attrs.get(name);
        if (list == null) {
            list = new ArrayList<>();
            r.attrs.put(name, list);
        }
        list.add(value);
    }

    private static int i32(byte[] d, int p) {
        return ((d[p] & 0xFF) << 24) | ((d[p + 1] & 0xFF) << 16) | ((d[p + 2] & 0xFF) << 8) | (d[p + 3] & 0xFF);
    }

    private static Object decode(int tag, byte[] d, int p, int len) {
        switch (tag) {
            case T_INTEGER:
            case T_ENUM:
                return len == 4 ? i32(d, p) : 0;
            case T_BOOLEAN:
                return len >= 1 && d[p] != 0;
            case T_RANGE:
                return len == 8 ? new int[]{i32(d, p), i32(d, p + 4)} : new int[]{0, 0};
            case T_RESOLUTION:
                return len == 9 ? new int[]{i32(d, p), i32(d, p + 4), d[p + 8]} : new int[]{0, 0, 0};
            case T_DATETIME:
                return "(date)";
            default:
                if (tag >= 0x40 && tag <= 0x5F) return new String(d, p, len, StandardCharsets.UTF_8);
                return "(tag 0x" + Integer.toHexString(tag) + ")";
        }
    }

    /** Sends an IPP request (optionally followed by document data) and returns the parsed reply. */
    public static Response send(Printer printer, byte[] request, File document, UploadProgress progress)
            throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(printer.httpUrl()).openConnection();
        try {
            c.setConnectTimeout(6000);
            c.setReadTimeout(document == null ? 15000 : 300000);
            c.setDoOutput(true);
            c.setUseCaches(false);
            c.setRequestMethod("POST");
            c.setRequestProperty("Content-Type", "application/ipp");
            c.setRequestProperty("Accept-Encoding", "identity");
            long docLen = document == null ? 0 : document.length();
            long total = request.length + docLen;
            c.setFixedLengthStreamingMode(total);

            try (OutputStream os = new BufferedOutputStream(c.getOutputStream(), 64 * 1024)) {
                os.write(request);
                if (document != null) {
                    byte[] buf = new byte[64 * 1024];
                    long sent = 0;
                    try (InputStream in = new FileInputStream(document)) {
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            os.write(buf, 0, n);
                            sent += n;
                            if (progress != null) progress.onProgress(sent, docLen);
                        }
                    }
                }
            }

            int code = c.getResponseCode();
            if (code != 200) throw new IOException("Printer replied HTTP " + code);
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                return parse(bo.toByteArray());
            }
        } finally {
            c.disconnect();
        }
    }

    public static Response getPrinterAttributes(Printer p) throws IOException {
        byte[] req = new Request(OP_GET_PRINTER_ATTRIBUTES, p)
                .strs(T_KEYWORD, "requested-attributes",
                        "printer-make-and-model", "printer-name", "printer-info",
                        "printer-state", "printer-state-reasons", "printer-state-message",
                        "printer-is-accepting-jobs",
                        "document-format-supported",
                        "pwg-raster-document-resolution-supported",
                        "pwg-raster-document-type-supported",
                        "pwg-raster-document-sheet-back",
                        "urf-supported",
                        "sides-supported", "media-supported", "media-default",
                        "copies-supported", "print-quality-supported",
                        "marker-names", "marker-levels", "marker-colors")
                .end();
        return send(p, req, null, null);
    }

    public static String statusName(int s) {
        switch (s) {
            case 0x0000: return "successful-ok";
            case 0x0001: return "ok (some options ignored)";
            case 0x0002: return "ok (conflicting options fixed)";
            case 0x0400: return "bad request";
            case 0x0401: return "forbidden";
            case 0x0402: return "not authenticated";
            case 0x0403: return "not authorized";
            case 0x0404: return "not possible";
            case 0x0405: return "timeout";
            case 0x0406: return "not found";
            case 0x0408: return "request too large";
            case 0x040A: return "document format not supported";
            case 0x040B: return "option not supported";
            case 0x0500: return "printer internal error";
            case 0x0501: return "operation not supported";
            case 0x0502: return "service unavailable";
            case 0x0506: return "printer not accepting jobs";
            case 0x0507: return "printer busy";
            default: return "status 0x" + Integer.toHexString(s);
        }
    }
}
