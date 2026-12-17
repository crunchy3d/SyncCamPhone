package com.crunchy3d.synccamphone;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * V0.209 dev01 (#69): lossless compression of a finished DNG. The raw image (16-bit CFA, written
 * uncompressed by DngCreator) is re-stored as lossless JPEG tiles (ITU T.81 process 14, predictor 1,
 * 16-bit, DNG Compression = 7), the standard DNG compression all raw editors read. Every other tag,
 * value, SubIFD (preview) and EXIF IFD is copied unchanged; the file is rebuilt (header, raw tiles,
 * other image data, IFDs). Each tile is decoded again and compared with the original pixels before
 * the file is replaced: any difference or error leaves the uncompressed DNG as it was.
 * Android-free (also used by the PC bench).
 */
final class DngCompress {
    private DngCompress() {}

    /** SYSTEM "DNG compression": true = Lossless (default), false = Off. Set per phone from the CONTROL. */
    static volatile boolean enabled = true;
    static final String[] NAMES = {"off", "lossless"};

    static final int TILE = 256;
    private static final int T_NEWSUB = 254, T_W = 256, T_H = 257, T_BPS = 258, T_COMP = 259,
            T_PHOTO = 262, T_STRIPOFF = 273, T_SPP = 277, T_RPS = 278, T_STRIPCNT = 279,
            T_TILEW = 322, T_TILEL = 323, T_TILEOFF = 324, T_TILECNT = 325, T_SUBIFDS = 330,
            T_JPEGOFF = 513, T_JPEGLEN = 514, T_EXIF = 34665, T_GPS = 34853, T_INTEROP = 40965;

    /** One IFD as read from the file (values kept as raw bytes in the file's byte order). */
    private static final class Ifd {
        final long at;
        final List<int[]> tags = new ArrayList<>();      // {tag, type}
        final List<Long> counts = new ArrayList<>();
        final List<byte[]> vals = new ArrayList<>();
        long next;
        long newAt;
        Ifd(long at) { this.at = at; }

        int find(int tag) {
            for (int i = 0; i < tags.size(); i++) if (tags.get(i)[0] == tag) return i;
            return -1;
        }
    }

    private static final class Ctx {
        RandomAccessFile in, out;
        boolean le;
        final HashMap<Long, Ifd> ifds = new HashMap<>();
        Ifd raw;
        long pos;
    }

    /**
     * Compresses the DNG at path in place (via a temporary file in the same folder).
     * Returns a short note for the info file; throws if anything fails (the file is then unchanged).
     */
    static String compress(String path) throws Exception {
        long t0 = System.nanoTime();
        File src = new File(path);
        File tmp = new File(path + ".lj92tmp");
        long before = src.length();
        int threads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors()));
        Ctx c = new Ctx();
        boolean ok = false;
        try (RandomAccessFile in = new RandomAccessFile(src, "r");
             RandomAccessFile out = new RandomAccessFile(tmp, "rw")) {
            out.setLength(0);
            c.in = in;
            c.out = out;
            byte[] h = new byte[8];
            in.readFully(h);
            if (h[0] == 'I' && h[1] == 'I') c.le = true;
            else if (h[0] == 'M' && h[1] == 'M') c.le = false;
            else throw new IOException("not a TIFF/DNG");
            if (u16(h, 2, c.le) != 42) throw new IOException("not a classic TIFF");
            long ifd0 = u32(h, 4, c.le);
            readTree(c, ifd0);
            if (c.raw == null) throw new IOException("no uncompressed 16-bit raw image found");
            // header (IFD0 offset patched at the end)
            out.write(h, 0, 4);
            out.write(new byte[4]);
            c.pos = 8;
            long[][] tiles = writeTiles(c, threads);
            // other image data (previews, thumbnails), then all IFDs
            HashMap<Ifd, long[]> blobs = new HashMap<>();
            for (Ifd d : c.ifds.values()) if (d != c.raw) blobs.put(d, copyBlobs(c, d));
            long newIfd0 = writeIfd(c, c.ifds.get(ifd0), tiles, blobs);
            byte[] p = new byte[4];
            put32(p, 0, newIfd0, c.le);
            out.seek(4);
            out.write(p);
            ok = true;
        } finally {
            if (!ok) tmp.delete();
        }
        long after = tmp.length();
        if (!src.delete() || !tmp.renameTo(src)) {
            tmp.delete();
            throw new IOException("could not replace the DNG");
        }
        return String.format(Locale.US, "lossless JPEG %.1f -> %.1f MB (%.0f %%), %d ms, %d threads",
                before / 1e6, after / 1e6, 100.0 * after / before, (System.nanoTime() - t0) / 1000000, threads);
    }

    /**
     * For the save paths: compresses when the setting is on. Returns the note for the info file,
     * null when off; never throws (a failure keeps the uncompressed DNG and says so).
     */
    static String maybe(String path) {
        if (!enabled) return null;
        try {
            return compress(path);
        } catch (Throwable e) {
            new File(path + ".lj92tmp").delete();
            return "compression FAILED (" + e.getMessage() + "), saved uncompressed";
        }
    }

    // ------------------------------------------------------------------ reading the IFD tree

    private static void readTree(Ctx c, long at) throws IOException {
        while (at != 0 && !c.ifds.containsKey(at)) {
            if (at < 8 || at + 2 > c.in.length()) throw new IOException("bad IFD offset " + at);
            Ifd d = new Ifd(at);
            c.ifds.put(at, d);
            byte[] nb = read(c.in, at, 2);
            int n = u16(nb, 0, c.le);
            byte[] e = read(c.in, at + 2, 12 * n + 4);
            for (int i = 0; i < n; i++) {
                int o = 12 * i;
                int tag = u16(e, o, c.le), type = u16(e, o + 2, c.le);
                long count = u32(e, o + 4, c.le);
                int sz = typeSize(type);
                if (sz == 0) throw new IOException("tag " + tag + ": unknown type " + type);
                long len = sz * count;
                if (len > 64L << 20) throw new IOException("tag " + tag + " too large");
                byte[] v;
                if (len <= 4) {
                    v = new byte[(int) len];
                    System.arraycopy(e, o + 8, v, 0, (int) len);
                } else {
                    v = read(c.in, u32(e, o + 8, c.le), (int) len);
                }
                d.tags.add(new int[]{tag, type});
                d.counts.add(count);
                d.vals.add(v);
            }
            d.next = u32(e, 12 * n, c.le);
            for (int t : new int[]{T_SUBIFDS, T_EXIF, T_GPS, T_INTEROP}) {
                int i = d.find(t);
                if (i < 0) continue;
                for (long child : nums(c, d, i)) readTree(c, child);
            }
            if (isRaw(c, d)) {
                if (c.raw != null) throw new IOException("two raw images");
                c.raw = d;
            }
            at = d.next;
        }
    }

    private static boolean isRaw(Ctx c, Ifd d) throws IOException {
        int iSub = d.find(T_NEWSUB), iPh = d.find(T_PHOTO);
        long sub = iSub < 0 ? 0 : nums(c, d, iSub)[0];
        if (sub != 0 || iPh < 0 || nums(c, d, iPh)[0] != 32803) return false;
        int iComp = d.find(T_COMP), iBps = d.find(T_BPS), iSpp = d.find(T_SPP);
        if (iComp < 0 || nums(c, d, iComp)[0] != 1) throw new IOException("raw image already compressed");
        if (d.find(T_STRIPOFF) < 0) throw new IOException("raw image has no strips");
        if (iBps < 0 || nums(c, d, iBps)[0] != 16) throw new IOException("raw image is not 16-bit");
        if (iSpp >= 0 && nums(c, d, iSpp)[0] != 1) throw new IOException("raw image has several samples");
        return true;
    }

    // ------------------------------------------------------------------ raw tiles

    /** Encodes the raw image in TILE x TILE tiles; returns {offsets, byte counts}. */
    private static long[][] writeTiles(Ctx c, int threads) throws Exception {
        Ifd d = c.raw;
        int w = (int) nums(c, d, d.find(T_W))[0], h = (int) nums(c, d, d.find(T_H))[0];
        if (w < 2 || h < 2) throw new IOException("raw image too small");
        long[] so = nums(c, d, d.find(T_STRIPOFF)), sc = nums(c, d, d.find(T_STRIPCNT));
        int iRps = d.find(T_RPS);
        long rps = iRps < 0 ? h : Math.min(h, nums(c, d, iRps)[0]);
        if (rps <= 0) rps = h;
        long rowBytes = 2L * w;
        int tx = (w + TILE - 1) / TILE, ty = (h + TILE - 1) / TILE;
        long[] offs = new long[tx * ty], cnts = new long[tx * ty];
        ExecutorService ex = Executors.newFixedThreadPool(threads);
        try {
            byte[] rb = new byte[(int) rowBytes];
            for (int by = 0; by < ty; by++) {
                int y0 = by * TILE, rows = Math.min(TILE, h - y0);
                final int[][] band = new int[rows][];
                for (int r = 0; r < rows; r++) {
                    int y = y0 + r;
                    int s = (int) (y / rps);
                    long inStrip = (y % rps) * rowBytes;
                    if (s >= so.length || inStrip + rowBytes > sc[s]) throw new IOException("strip table too short");
                    c.in.seek(so[s] + inStrip);
                    c.in.readFully(rb);
                    int[] row = new int[w];
                    for (int x = 0; x < w; x++) row[x] = u16(rb, 2 * x, c.le);
                    band[r] = row;
                }
                List<Future<byte[]>> fs = new ArrayList<>();
                for (int bx = 0; bx < tx; bx++) {
                    final int x0 = bx * TILE;
                    fs.add(ex.submit(() -> {
                        int[] t = tile(band, x0, w);
                        byte[] enc = encode(t, TILE, TILE);
                        int[] back = decode(enc, TILE, TILE);
                        for (int i = 0; i < t.length; i++) {
                            if (back[i] != t[i]) throw new IOException("verification failed at tile pixel " + i);
                        }
                        return enc;
                    }));
                }
                for (int bx = 0; bx < tx; bx++) {
                    byte[] enc = fs.get(bx).get();
                    int k = by * tx + bx;
                    offs[k] = c.pos;
                    cnts[k] = enc.length;
                    c.out.write(enc);
                    c.pos += enc.length;
                    if ((c.pos & 1) != 0) {
                        c.out.write(0);
                        c.pos++;
                    }
                }
            }
        } finally {
            ex.shutdown();
        }
        return new long[][]{offs, cnts};
    }

    /** One TILE x TILE tile; outside the image the nearest pixel of the same CFA colour is repeated. */
    private static int[] tile(int[][] band, int x0, int w) {
        int[] t = new int[TILE * TILE];
        int rows = band.length;
        for (int r = 0; r < TILE; r++) {
            int sr = r;
            while (sr >= rows) sr -= 2;
            if (sr < 0) sr = rows - 1;
            int[] row = band[sr];
            for (int x = 0; x < TILE; x++) {
                int sx = x0 + x;
                while (sx >= w) sx -= 2;
                t[r * TILE + x] = row[Math.max(0, sx)];
            }
        }
        return t;
    }

    // ------------------------------------------------------------------ lossless JPEG (2 components)

    /**
     * Lossless JPEG of a CFA tile: 16-bit, predictor 1, 2 interleaved components (even / odd
     * columns, as DNG readers expect), one optimal Huffman table.
     */
    static byte[] encode(int[] px, int tw, int th) {
        int xw = tw / 2;
        int n = tw * th;
        int[] diff = new int[n];
        int[] freq = new int[17];
        for (int r = 0; r < th; r++) {
            int b = r * tw;
            for (int x = 0; x < tw; x++) {
                int pred;
                if (x >= 2) pred = px[b + x - 2];
                else if (r > 0) pred = px[b - tw + x];
                else pred = 32768;
                int d = (short) (px[b + x] - pred);           // modulo 2^16
                diff[b + x] = d;
                freq[ssss(d)]++;
            }
        }
        int[] bits = new int[17];
        int[] vals = huffman(freq, bits);
        int[] code = new int[17], size = new int[17];
        int k = 0, cd = 0;
        for (int l = 1; l <= 16; l++) {
            for (int i = 0; i < bits[l]; i++) {
                code[vals[k]] = cd++;
                size[vals[k]] = l;
                k++;
            }
            cd <<= 1;
        }
        BitOut o = new BitOut(n * 2 + 256);
        o.raw(0xFF); o.raw(0xD8);                                 // SOI
        o.raw(0xFF); o.raw(0xC4);                                 // DHT
        int lh = 2 + 1 + 16 + vals.length;
        o.raw(lh >> 8); o.raw(lh & 255);
        o.raw(0x00);
        for (int l = 1; l <= 16; l++) o.raw(bits[l]);
        for (int v : vals) o.raw(v);
        o.raw(0xFF); o.raw(0xC3);                                 // SOF3 lossless
        o.raw(0); o.raw(14);
        o.raw(16);
        o.raw(th >> 8); o.raw(th & 255);
        o.raw(xw >> 8); o.raw(xw & 255);
        o.raw(2);
        o.raw(0); o.raw(0x11); o.raw(0);
        o.raw(1); o.raw(0x11); o.raw(0);
        o.raw(0xFF); o.raw(0xDA);                                 // SOS
        o.raw(0); o.raw(10);
        o.raw(2);
        o.raw(0); o.raw(0x00);
        o.raw(1); o.raw(0x00);
        o.raw(1); o.raw(0); o.raw(0);                             // predictor 1, Se 0, Ah/Al 0
        for (int i = 0; i < n; i++) {
            int d = diff[i];
            int s = ssss(d);
            o.bits(code[s], size[s]);
            if (s > 0 && s < 16) o.bits((d < 0 ? d - 1 : d) & ((1 << s) - 1), s);
        }
        o.flush();
        o.raw(0xFF); o.raw(0xD9);                                 // EOI
        return o.bytes();
    }

    private static int ssss(int d) {
        if (d == 0) return 0;
        return 32 - Integer.numberOfLeadingZeros(Math.abs(d));    // -32768 -> 16
    }

    /** JPEG Annex K.2 / K.3: code lengths (max 16) -> BITS (bits[1..16]) and HUFFVAL. */
    static int[] huffman(int[] f0, int[] bits) {
        int ns = f0.length;
        long[] freq = new long[ns + 1];
        for (int i = 0; i < ns; i++) freq[i] = f0[i];
        freq[ns] = 1;                                             // reserved: no all-ones code
        int[] csize = new int[ns + 1], others = new int[ns + 1];
        java.util.Arrays.fill(others, -1);
        while (true) {
            int v1 = -1, v2 = -1;
            for (int i = 0; i <= ns; i++) {
                if (freq[i] > 0 && (v1 < 0 || freq[i] <= freq[v1])) v1 = i;
            }
            for (int i = 0; i <= ns; i++) {
                if (i != v1 && freq[i] > 0 && (v2 < 0 || freq[i] <= freq[v2])) v2 = i;
            }
            if (v2 < 0) break;
            freq[v1] += freq[v2];
            freq[v2] = 0;
            csize[v1]++;
            while (others[v1] >= 0) {
                v1 = others[v1];
                csize[v1]++;
            }
            others[v1] = v2;
            csize[v2]++;
            while (others[v2] >= 0) {
                v2 = others[v2];
                csize[v2]++;
            }
        }
        int[] b = new int[40];
        for (int i = 0; i <= ns; i++) if (csize[i] > 0) b[csize[i]]++;
        for (int i = 39; i > 16; i--) {                           // K.3: limit to 16 bits
            while (b[i] > 0) {
                int j = i - 2;
                while (b[j] == 0) j--;
                b[i] -= 2;
                b[i - 1]++;
                b[j + 1] += 2;
                b[j]--;
            }
        }
        int i = 16;
        while (b[i] == 0) i--;
        b[i]--;                                                   // drop the reserved code
        System.arraycopy(b, 0, bits, 0, 17);
        bits[0] = 0;
        List<Integer> v = new ArrayList<>();
        for (int l = 1; l < 40; l++) {
            for (int s = 0; s < ns; s++) if (csize[s] == l) v.add(s);
        }
        // K.3 may shorten codes: HUFFVAL order by original length then value stays valid
        int total = 0;
        for (int l = 1; l <= 16; l++) total += bits[l];
        int[] out = new int[total];
        for (int k = 0; k < total; k++) out[k] = v.get(k);
        return out;
    }

    /** Decoder of the encoder's own format (verification; Annex F lossless, 2 components). */
    static int[] decode(byte[] j, int tw, int th) throws IOException {
        int p = 2;
        int[] bits = null, vals = null;
        int start = -1;
        while (p + 4 <= j.length) {
            if ((j[p] & 0xFF) != 0xFF) throw new IOException("marker expected");
            int m = j[p + 1] & 0xFF;
            int len = (j[p + 2] & 0xFF) << 8 | (j[p + 3] & 0xFF);
            if (m == 0xC4) {
                bits = new int[17];
                int q = p + 5, tot = 0;
                for (int l = 1; l <= 16; l++) {
                    bits[l] = j[q++] & 0xFF;
                    tot += bits[l];
                }
                vals = new int[tot];
                for (int k = 0; k < tot; k++) vals[k] = j[q++] & 0xFF;
            } else if (m == 0xDA) {
                start = p + 2 + len;
                break;
            }
            p += 2 + len;
        }
        if (bits == null || start < 0) throw new IOException("bad lossless JPEG");
        int[] maxcode = new int[18], valptr = new int[17], mincode = new int[17];
        int code = 0, k = 0;
        for (int l = 1; l <= 16; l++) {
            valptr[l] = k;
            mincode[l] = code;
            code += bits[l];
            k += bits[l];
            maxcode[l] = bits[l] > 0 ? code - 1 : -1;
            code <<= 1;
        }
        BitIn in = new BitIn(j, start);
        int[] px = new int[tw * th];
        for (int r = 0; r < th; r++) {
            int b = r * tw;
            for (int x = 0; x < tw; x++) {
                int c = 0, l = 0;
                do {
                    c = c << 1 | in.bit();
                    l++;
                    if (l > 16) throw new IOException("bad Huffman code");
                } while (c > maxcode[l]);
                int s = vals[valptr[l] + c - mincode[l]];
                int d;
                if (s == 0) d = 0;
                else if (s == 16) d = -32768;
                else {
                    int v = in.bits(s);
                    d = v < (1 << (s - 1)) ? v - (1 << s) + 1 : v;
                }
                int pred;
                if (x >= 2) pred = px[b + x - 2];
                else if (r > 0) pred = px[b - tw + x];
                else pred = 32768;
                px[b + x] = (pred + d) & 0xFFFF;
            }
        }
        return px;
    }

    private static final class BitOut {
        byte[] b;
        int n;
        long acc;
        int cnt;
        BitOut(int cap) { b = new byte[cap]; }

        void raw(int v) {
            if (n == b.length) b = java.util.Arrays.copyOf(b, b.length * 2);
            b[n++] = (byte) v;
        }

        void bits(int v, int len) {
            acc = acc << len | (v & ((1L << len) - 1));
            cnt += len;
            while (cnt >= 8) {
                cnt -= 8;
                int x = (int) (acc >> cnt) & 0xFF;
                raw(x);
                if (x == 0xFF) raw(0);
            }
        }

        void flush() {
            if (cnt > 0) bits((1 << (8 - cnt)) - 1, 8 - cnt);
        }

        byte[] bytes() { return java.util.Arrays.copyOf(b, n); }
    }

    private static final class BitIn {
        final byte[] b;
        int p, cur, left;
        BitIn(byte[] b, int p) { this.b = b; this.p = p; }

        int bit() throws IOException {
            if (left == 0) {
                if (p >= b.length) throw new IOException("data ended");
                cur = b[p++] & 0xFF;
                if (cur == 0xFF) {
                    if (p < b.length && b[p] == 0) p++;
                    else throw new IOException("marker inside data");
                }
                left = 8;
            }
            left--;
            return cur >> left & 1;
        }

        int bits(int n) throws IOException {
            int v = 0;
            for (int i = 0; i < n; i++) v = v << 1 | bit();
            return v;
        }
    }

    // ------------------------------------------------------------------ writing

    /** Copies the image data of a non-raw IFD (strips, tiles, JPEG thumbnail); returns the new offsets. */
    private static long[] copyBlobs(Ctx c, Ifd d) throws IOException {
        int iOff = d.find(T_STRIPOFF), iCnt = d.find(T_STRIPCNT);
        if (iOff < 0) {
            iOff = d.find(T_TILEOFF);
            iCnt = d.find(T_TILECNT);
        }
        if (iOff < 0) {
            iOff = d.find(T_JPEGOFF);
            iCnt = d.find(T_JPEGLEN);
        }
        if (iOff < 0) return null;
        if (iCnt < 0) throw new IOException("image data without byte counts");
        long[] off = nums(c, d, iOff), cnt = nums(c, d, iCnt);
        if (off.length != cnt.length) throw new IOException("offset / count mismatch");
        long[] nw = new long[off.length];
        byte[] buf = new byte[1 << 16];
        for (int i = 0; i < off.length; i++) {
            nw[i] = c.pos;
            c.in.seek(off[i]);
            long left = cnt[i];
            while (left > 0) {
                int r = (int) Math.min(buf.length, left);
                c.in.readFully(buf, 0, r);
                c.out.write(buf, 0, r);
                left -= r;
            }
            c.pos += cnt[i];
            if ((c.pos & 1) != 0) {
                c.out.write(0);
                c.pos++;
            }
        }
        return nw;
    }

    /** Writes an IFD (children and the next IFD first); returns its new offset. */
    private static long writeIfd(Ctx c, Ifd d, long[][] tiles, HashMap<Ifd, long[]> blobs) throws IOException {
        if (d.newAt != 0) return d.newAt;
        long next = d.next == 0 ? 0 : writeIfd(c, c.ifds.get(d.next), tiles, blobs);
        List<int[]> tags = new ArrayList<>();
        List<Long> counts = new ArrayList<>();
        List<byte[]> vals = new ArrayList<>();
        long[] blob = blobs.get(d);
        for (int i = 0; i < d.tags.size(); i++) {
            int tag = d.tags.get(i)[0], type = d.tags.get(i)[1];
            byte[] v = d.vals.get(i);
            long count = d.counts.get(i);
            if (d == c.raw && (tag == T_STRIPOFF || tag == T_STRIPCNT || tag == T_RPS)) continue;
            if (d == c.raw && tag == T_COMP) {
                v = new byte[2];
                put16(v, 0, 7, c.le);
                type = 3;
                count = 1;
            } else if (tag == T_SUBIFDS || tag == T_EXIF || tag == T_GPS || tag == T_INTEROP) {
                long[] ch = nums(c, d, i);
                v = new byte[4 * ch.length];
                for (int k = 0; k < ch.length; k++) put32(v, 4 * k, writeIfd(c, c.ifds.get(ch[k]), tiles, blobs), c.le);
                type = type == 13 ? 13 : 4;
            } else if (blob != null && (tag == T_STRIPOFF || tag == T_TILEOFF || tag == T_JPEGOFF)) {
                v = new byte[4 * blob.length];
                for (int k = 0; k < blob.length; k++) put32(v, 4 * k, blob[k], c.le);
                type = 4;
            }
            tags.add(new int[]{tag, type});
            counts.add(count);
            vals.add(v);
        }
        if (d == c.raw) {
            int w = (int) nums(c, d, d.find(T_W))[0];
            int h = (int) nums(c, d, d.find(T_H))[0];
            if (w < 0 || h < 0) throw new IOException("size");
            addTag(tags, counts, vals, T_TILEW, 4, 1, longs(c, TILE));
            addTag(tags, counts, vals, T_TILEL, 4, 1, longs(c, TILE));
            addTag(tags, counts, vals, T_TILEOFF, 4, tiles[0].length, longs(c, tiles[0]));
            addTag(tags, counts, vals, T_TILECNT, 4, tiles[1].length, longs(c, tiles[1]));
        }
        // tags in ascending order (TIFF rule)
        Integer[] idx = new Integer[tags.size()];
        for (int i = 0; i < idx.length; i++) idx[i] = i;
        java.util.Arrays.sort(idx, (a, b) -> Integer.compare(tags.get(a)[0], tags.get(b)[0]));
        int n = idx.length;
        long at = c.pos;
        long valAt = at + 2 + 12L * n + 4;
        byte[] e = new byte[2 + 12 * n + 4];
        put16(e, 0, n, c.le);
        java.io.ByteArrayOutputStream extra = new java.io.ByteArrayOutputStream();
        for (int k = 0; k < n; k++) {
            int i = idx[k];
            int o = 2 + 12 * k;
            byte[] v = vals.get(i);
            put16(e, o, tags.get(i)[0], c.le);
            put16(e, o + 2, tags.get(i)[1], c.le);
            put32(e, o + 4, counts.get(i), c.le);
            if (v.length <= 4) {
                System.arraycopy(v, 0, e, o + 8, v.length);
            } else {
                put32(e, o + 8, valAt + extra.size(), c.le);
                extra.write(v, 0, v.length);
                if ((extra.size() & 1) != 0) extra.write(0);
            }
        }
        put32(e, 2 + 12 * n, next, c.le);
        c.out.seek(at);
        c.out.write(e);
        byte[] x = extra.toByteArray();
        c.out.write(x);
        c.pos = at + e.length + x.length;
        d.newAt = at;
        return at;
    }

    private static void addTag(List<int[]> tags, List<Long> counts, List<byte[]> vals, int tag, int type,
                               long count, byte[] v) {
        tags.add(new int[]{tag, type});
        counts.add(count);
        vals.add(v);
    }

    private static byte[] longs(Ctx c, long... x) {
        byte[] v = new byte[4 * x.length];
        for (int k = 0; k < x.length; k++) put32(v, 4 * k, x[k], c.le);
        return v;
    }

    // ------------------------------------------------------------------ helpers

    private static long[] nums(Ctx c, Ifd d, int i) throws IOException {
        int type = d.tags.get(i)[1];
        byte[] v = d.vals.get(i);
        int n = (int) (long) d.counts.get(i);
        long[] r = new long[n];
        for (int k = 0; k < n; k++) {
            if (type == 3 || type == 8) r[k] = u16(v, 2 * k, c.le);
            else if (type == 4 || type == 9 || type == 13) r[k] = u32(v, 4 * k, c.le);
            else if (type == 1 || type == 6 || type == 7) r[k] = v[k] & 0xFF;
            else throw new IOException("tag " + d.tags.get(i)[0] + ": not an integer");
        }
        return r;
    }

    private static int typeSize(int type) {
        switch (type) {
            case 1: case 2: case 6: case 7: return 1;
            case 3: case 8: return 2;
            case 4: case 9: case 11: case 13: return 4;
            case 5: case 10: case 12: return 8;
            default: return 0;
        }
    }

    private static byte[] read(RandomAccessFile f, long at, int len) throws IOException {
        if (at < 0 || at + len > f.length()) throw new IOException("value outside the file");
        byte[] v = new byte[len];
        f.seek(at);
        f.readFully(v);
        return v;
    }

    private static int u16(byte[] b, int o, boolean le) {
        int a = b[o] & 0xFF, c = b[o + 1] & 0xFF;
        return le ? a | c << 8 : a << 8 | c;
    }

    private static long u32(byte[] b, int o, boolean le) {
        long a = b[o] & 0xFF, c = b[o + 1] & 0xFF, d = b[o + 2] & 0xFF, g = b[o + 3] & 0xFF;
        return le ? a | c << 8 | d << 16 | g << 24 : a << 24 | c << 16 | d << 8 | g;
    }

    private static void put16(byte[] b, int o, int x, boolean le) {
        b[o + (le ? 0 : 1)] = (byte) x;
        b[o + (le ? 1 : 0)] = (byte) (x >> 8);
    }

    private static void put32(byte[] b, int o, long x, boolean le) {
        for (int k = 0; k < 4; k++) b[o + (le ? k : 3 - k)] = (byte) (x >> (8 * k));
    }

    /** PC bench: java DngCompress in.dng ... (compresses copies: in.dng -> in_lj.dng). */
    public static void main(String[] a) throws Exception {
        for (String f : a) {
            File src = new File(f);
            File dst = new File(f.replaceAll("(?i)\\.dng$", "") + "_lj.dng");
            java.nio.file.Files.copy(src.toPath(), dst.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            System.out.println(src.getName() + ": " + compress(dst.getPath()));
        }
    }
}
