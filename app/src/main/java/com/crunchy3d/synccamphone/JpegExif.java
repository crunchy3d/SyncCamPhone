package com.crunchy3d.synccamphone;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * V0.210 dev06 (#68h): puts an EXIF block (APP1) into a JPEG in memory - the JPEG is written once (before: file,
 * ExifInterface re-read + rewrote it, then it was read again and copied). Same tags as before; layout as
 * android.media.ExifInterface writes it: SOI, APP1 "Exif", then the encoder's segments (old APP1 Exif dropped).
 * Plain Java (PC test: tools/bench).
 */
final class JpegExif {
    private JpegExif() {
    }

    static final class Tags {
        int orientation = 1;
        String make, model, software, dateTime, description;
        long exposureNs = -1;       // < 0: none
        int iso = -1;
        float fNumber = -1, focal = -1;
    }

    private static final class E {
        final int tag, type, count;
        final byte[] data;          // value bytes (big endian)

        E(int tag, int type, int count, byte[] data) {
            this.tag = tag;
            this.type = type;
            this.count = count;
            this.data = data;
        }
    }

    private static E ascii(int tag, String s) {
        byte[] b = (s + "\0").getBytes(StandardCharsets.US_ASCII);
        return new E(tag, 2, b.length, b);
    }

    private static E shrt(int tag, int v) {
        return new E(tag, 3, 1, new byte[]{(byte) (v >> 8), (byte) v});
    }

    private static E lng(int tag, long v) {
        return new E(tag, 4, 1, ByteBuffer.allocate(4).putInt((int) v).array());
    }

    private static E rat(int tag, long num, long den) {
        return new E(tag, 5, 1, ByteBuffer.allocate(8).putInt((int) num).putInt((int) den).array());
    }

    /** TIFF IFD at offset `at` (from the TIFF header); next = offset of the next IFD (0: none). */
    private static byte[] ifd(List<E> es, int at, int next) {
        int n = es.size(), dataAt = at + 2 + 12 * n + 4;
        ByteBuffer b = ByteBuffer.allocate(2 + 12 * n + 4 + 64 + es.stream().mapToInt(e -> e.data.length + 1).sum())
                .order(ByteOrder.BIG_ENDIAN);
        ByteArrayOutputStream extra = new ByteArrayOutputStream();
        b.putShort((short) n);
        for (E e : es) {
            b.putShort((short) e.tag).putShort((short) e.type).putInt(e.count);
            if (e.data.length <= 4) {
                byte[] v = new byte[4];
                System.arraycopy(e.data, 0, v, 0, e.data.length);
                b.put(v);
            } else {
                b.putInt(dataAt + extra.size());
                extra.write(e.data, 0, e.data.length);
                if ((extra.size() & 1) != 0) extra.write(0);     // word alignment
            }
        }
        b.putInt(next);
        b.put(extra.toByteArray());
        byte[] out = new byte[b.position()];
        b.flip();
        b.get(out);
        return out;
    }

    static byte[] app1(Tags t) {
        List<E> i0 = new ArrayList<>(), ex = new ArrayList<>();
        if (t.description != null) i0.add(ascii(0x010E, t.description));
        if (t.make != null) i0.add(ascii(0x010F, t.make));
        if (t.model != null) i0.add(ascii(0x0110, t.model));
        i0.add(shrt(0x0112, t.orientation));
        if (t.software != null) i0.add(ascii(0x0131, t.software));
        if (t.dateTime != null) i0.add(ascii(0x0132, t.dateTime));
        if (t.exposureNs >= 0) {                     // in us (as ExifInterface wrote "%.6f" s)
            ex.add(rat(0x829A, Math.round(t.exposureNs / 1000.0), 1000000));
        }
        if (t.fNumber > 0) ex.add(rat(0x829D, Math.round(t.fNumber * 100), 100));
        if (t.iso >= 0) ex.add(shrt(0x8827, Math.min(65535, t.iso)));
        ex.add(new E(0x9000, 7, 4, "0230".getBytes(StandardCharsets.US_ASCII)));
        if (t.dateTime != null) ex.add(ascii(0x9003, t.dateTime));
        if (t.focal > 0) ex.add(rat(0x920A, Math.round(t.focal * 1000), 1000));
        i0.add(lng(0x8769, 0));                      // Exif IFD pointer: set below
        // tags in ascending order (TIFF rule)
        i0.sort((a, b) -> Integer.compare(a.tag, b.tag));
        ex.sort((a, b) -> Integer.compare(a.tag, b.tag));
        byte[] first = ifd(i0, 8, 0);
        int exAt = 8 + first.length;
        for (int k = 0; k < i0.size(); k++) {
            if (i0.get(k).tag == 0x8769) {
                i0.set(k, lng(0x8769, exAt));
                break;
            }
        }
        first = ifd(i0, 8, 0);
        byte[] second = ifd(ex, exAt, 0);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int len = 2 + 6 + 8 + first.length + second.length;
        o.write(0xFF);
        o.write(0xE1);
        o.write(len >> 8);
        o.write(len);
        o.write("Exif\0\0".getBytes(StandardCharsets.US_ASCII), 0, 6);
        o.write(new byte[]{'M', 'M', 0, 42, 0, 0, 0, 8}, 0, 8);
        o.write(first, 0, first.length);
        o.write(second, 0, second.length);
        if (len > 0xFFFF) throw new IllegalArgumentException("EXIF block too long");
        return o.toByteArray();
    }

    /** The JPEG with the EXIF block right after SOI (any old APP1 Exif segment dropped). */
    static byte[] insert(byte[] jpg, Tags t) {
        if (jpg.length < 4 || (jpg[0] & 0xFF) != 0xFF || (jpg[1] & 0xFF) != 0xD8) throw new IllegalArgumentException("not a JPEG");
        byte[] a = app1(t);
        ByteArrayOutputStream o = new ByteArrayOutputStream(jpg.length + a.length);
        o.write(jpg, 0, 2);
        o.write(a, 0, a.length);
        int p = 2;
        // drop an old Exif APP1 among the leading marker segments (Bitmap.compress writes none: JFIF APP0 only)
        while (p + 4 <= jpg.length && (jpg[p] & 0xFF) == 0xFF) {
            int mk = jpg[p + 1] & 0xFF;
            if (mk == 0xDA || mk < 0xE0 || mk > 0xEF) break;           // only APPn segments are looked at
            int sl = ((jpg[p + 2] & 0xFF) << 8) | (jpg[p + 3] & 0xFF);
            boolean exif = mk == 0xE1 && sl >= 8 && jpg[p + 4] == 'E' && jpg[p + 5] == 'x' && jpg[p + 6] == 'i' && jpg[p + 7] == 'f';
            if (!exif) o.write(jpg, p, 2 + sl);
            p += 2 + sl;
        }
        o.write(jpg, p, jpg.length - p);
        return o.toByteArray();
    }
}
