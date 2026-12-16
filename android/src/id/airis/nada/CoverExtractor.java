package id.airis.nada;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.util.Arrays;

/**
 * Mengambil gambar cover tertanam dari file lagu.
 * Jalur utama MediaMetadataRetriever; cadangan parser manual untuk
 * Ogg Opus/Vorbis (METADATA_BLOCK_PICTURE), FLAC (blok PICTURE),
 * dan MP3 (ID3v2 APIC) karena retriever Android sering melewatkan
 * cover di file .opus/.ogg.
 */
final class CoverExtractor {

    private static final int MAX_IMAGE_BYTES = 10 * 1024 * 1024;
    private static final int MAX_SCAN_BYTES = 24 * 1024 * 1024;

    private CoverExtractor() {}

    /** Bitmap cover diperkecil (maks ~320px) atau null bila tidak ada. */
    static Bitmap extract(Context context, String uriString) {
        byte[] image = null;
        try {
            MediaMetadataRetriever retriever = new MediaMetadataRetriever();
            try {
                retriever.setDataSource(context, Uri.parse(uriString));
                image = retriever.getEmbeddedPicture();
            } finally {
                try { retriever.release(); } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {
            image = null;
        }
        if (image == null || image.length == 0) {
            image = extractManual(context, uriString);
        }
        if (image == null || image.length == 0
                || image.length > MAX_IMAGE_BYTES) {
            return null;
        }
        return decodeScaled(image, 320);
    }

    private static Bitmap decodeScaled(byte[] image, int maxSide) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(image, 0, image.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int sample = 1;
            while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2)
                    >= maxSide) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            Bitmap bitmap = BitmapFactory.decodeByteArray(
                    image, 0, image.length, opts);
            if (bitmap == null) return null;
            int w = bitmap.getWidth();
            int h = bitmap.getHeight();
            int longest = Math.max(w, h);
            if (longest > maxSide) {
                float scale = (float) maxSide / longest;
                Bitmap scaled = Bitmap.createScaledBitmap(bitmap,
                        Math.max(1, Math.round(w * scale)),
                        Math.max(1, Math.round(h * scale)), true);
                if (scaled != bitmap) bitmap.recycle();
                bitmap = scaled;
            }
            return bitmap;
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ---------- parser manual ----------

    private static byte[] extractManual(Context context, String uriString) {
        InputStream in = null;
        try {
            in = context.getContentResolver().openInputStream(
                    Uri.parse(uriString));
            if (in == null) return null;
            byte[] head = readUpTo(in, 16);
            if (head.length < 4) return null;
            if (startsWith(head, "OggS")) return parseOgg(in, head);
            if (startsWith(head, "fLaC")) return parseFlac(in, head);
            if (startsWith(head, "ID3")) return parseId3(in, head);
            return null;
        } catch (Throwable ignored) {
            return null;
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) {}
        }
    }

    private static boolean startsWith(byte[] data, String magic) {
        if (data.length < magic.length()) return false;
        for (int i = 0; i < magic.length(); i++) {
            if (data[i] != (byte) magic.charAt(i)) return false;
        }
        return true;
    }

    private static byte[] readUpTo(InputStream in, int count) throws Exception {
        byte[] buffer = new byte[count];
        int read = 0;
        while (read < count) {
            int n = in.read(buffer, read, count - read);
            if (n < 0) break;
            read += n;
        }
        return read == count ? buffer : Arrays.copyOf(buffer, read);
    }

    private static byte[] readExact(InputStream in, int count) throws Exception {
        if (count < 0 || count > MAX_SCAN_BYTES) return null;
        byte[] buffer = new byte[count];
        int read = 0;
        while (read < count) {
            int n = in.read(buffer, read, count - read);
            if (n < 0) return null;
            read += n;
        }
        return buffer;
    }

    private static boolean skipFully(InputStream in, long count) throws Exception {
        long remaining = count;
        while (remaining > 0) {
            long skipped = in.skip(remaining);
            if (skipped <= 0) {
                if (in.read() < 0) return false;
                skipped = 1;
            }
            remaining -= skipped;
        }
        return true;
    }

    // Ogg: kumpulkan paket sampai paket komentar (OpusTags / vorbis comment).
    private static byte[] parseOgg(InputStream in, byte[] head) throws Exception {
        // head = 16 byte pertama halaman pertama; lanjutkan dari sana.
        return parseOggStream(new PrefixedInputStream(head, in));
    }

    private static byte[] parseOggStream(InputStream in) throws Exception {
        ByteArrayOutputStream packet = new ByteArrayOutputStream();
        int packetIndex = 0;
        long scanned = 0;
        while (scanned < MAX_SCAN_BYTES) {
            byte[] header = readExact(in, 27);
            if (header == null || !startsWith(header, "OggS")) return null;
            int segments = header[26] & 0xFF;
            byte[] table = readExact(in, segments);
            if (table == null) return null;
            scanned += 27 + segments;
            for (int i = 0; i < segments; i++) {
                int size = table[i] & 0xFF;
                byte[] data = readExact(in, size);
                if (data == null) return null;
                scanned += size;
                packet.write(data);
                if (packet.size() > MAX_SCAN_BYTES) return null;
                if (size < 255) {
                    byte[] complete = packet.toByteArray();
                    packet.reset();
                    packetIndex++;
                    byte[] image = imageFromOggPacket(complete);
                    if (image != null) return image;
                    // Komentar selalu paket ke-2; lewat itu berhenti.
                    if (packetIndex >= 2) return null;
                }
            }
        }
        return null;
    }

    private static byte[] imageFromOggPacket(byte[] packet) {
        int offset;
        if (startsWith(packet, "OpusTags")) {
            offset = 8;
        } else if (packet.length > 7 && packet[0] == 3
                && startsWith(Arrays.copyOfRange(packet, 1, 7), "vorbis")) {
            offset = 7;
        } else {
            return null;
        }
        try {
            if (offset + 4 > packet.length) return null;
            int vendorLength = le32(packet, offset);
            offset += 4 + vendorLength;
            if (vendorLength < 0 || offset + 4 > packet.length) return null;
            int count = le32(packet, offset);
            offset += 4;
            if (count < 0 || count > 10000) return null;
            String prefix = "METADATA_BLOCK_PICTURE=";
            for (int i = 0; i < count; i++) {
                if (offset + 4 > packet.length) return null;
                int length = le32(packet, offset);
                offset += 4;
                if (length < 0 || offset + length > packet.length) return null;
                String comment = new String(packet, offset, length,
                        Charset.forName("UTF-8"));
                offset += length;
                if (comment.length() > prefix.length()
                        && comment.substring(0, prefix.length())
                                .equalsIgnoreCase(prefix)) {
                    byte[] block = Base64.decode(
                            comment.substring(prefix.length()), Base64.DEFAULT);
                    return imageFromFlacPictureBlock(block);
                }
            }
        } catch (Throwable ignored) {
            return null;
        }
        return null;
    }

    // Struktur blok PICTURE FLAC (juga isi METADATA_BLOCK_PICTURE).
    private static byte[] imageFromFlacPictureBlock(byte[] block) {
        try {
            int offset = 4; // tipe gambar
            if (offset + 4 > block.length) return null;
            int mimeLength = be32(block, offset);
            offset += 4 + mimeLength;
            if (mimeLength < 0 || offset + 4 > block.length) return null;
            int descLength = be32(block, offset);
            offset += 4 + descLength;
            if (descLength < 0 || offset + 20 > block.length) return null;
            offset += 16; // lebar, tinggi, kedalaman warna, warna terindeks
            int dataLength = be32(block, offset);
            offset += 4;
            if (dataLength <= 0 || dataLength > MAX_IMAGE_BYTES
                    || offset + dataLength > block.length) return null;
            return Arrays.copyOfRange(block, offset, offset + dataLength);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static byte[] parseFlac(InputStream in, byte[] head) throws Exception {
        // head sudah membaca 16 byte; 4 magic + 12 byte berikutnya adalah
        // awal blok metadata pertama. Pakai aliran berawalan agar rapi.
        InputStream stream = new PrefixedInputStream(
                Arrays.copyOfRange(head, 4, head.length), in);
        long scanned = 0;
        while (scanned < MAX_SCAN_BYTES) {
            byte[] blockHeader = readExact(stream, 4);
            if (blockHeader == null) return null;
            boolean last = (blockHeader[0] & 0x80) != 0;
            int type = blockHeader[0] & 0x7F;
            int length = ((blockHeader[1] & 0xFF) << 16)
                    | ((blockHeader[2] & 0xFF) << 8)
                    | (blockHeader[3] & 0xFF);
            scanned += 4 + length;
            if (type == 6) {
                byte[] block = readExact(stream, length);
                return block == null ? null
                        : imageFromFlacPictureBlock(block);
            }
            if (!skipFully(stream, length) || last) return null;
        }
        return null;
    }

    private static byte[] parseId3(InputStream in, byte[] head) throws Exception {
        if (head.length < 10) return null;
        int major = head[3] & 0xFF;
        int tagSize = ((head[6] & 0x7F) << 21) | ((head[7] & 0x7F) << 14)
                | ((head[8] & 0x7F) << 7) | (head[9] & 0x7F);
        if (tagSize <= 0 || tagSize > MAX_SCAN_BYTES) return null;
        InputStream stream = new PrefixedInputStream(
                Arrays.copyOfRange(head, 10, head.length), in);
        int remaining = tagSize;
        while (remaining >= 10) {
            byte[] frameHeader = readExact(stream, 10);
            if (frameHeader == null) return null;
            remaining -= 10;
            String id = new String(frameHeader, 0, 4,
                    Charset.forName("ISO-8859-1"));
            if (id.charAt(0) == 0) return null; // padding
            int size;
            if (major >= 4) {
                size = ((frameHeader[4] & 0x7F) << 21)
                        | ((frameHeader[5] & 0x7F) << 14)
                        | ((frameHeader[6] & 0x7F) << 7)
                        | (frameHeader[7] & 0x7F);
            } else {
                size = be32(frameHeader, 4);
            }
            if (size < 0 || size > remaining) return null;
            remaining -= size;
            if ("APIC".equals(id)) {
                byte[] frame = readExact(stream, size);
                return frame == null ? null : imageFromApic(frame);
            }
            if (!skipFully(stream, size)) return null;
        }
        return null;
    }

    private static byte[] imageFromApic(byte[] frame) {
        try {
            if (frame.length < 4) return null;
            int encoding = frame[0] & 0xFF;
            int offset = 1;
            while (offset < frame.length && frame[offset] != 0) offset++;
            offset++; // null mime
            if (offset >= frame.length) return null;
            offset++; // tipe gambar
            if (encoding == 1 || encoding == 2) {
                while (offset + 1 < frame.length
                        && !(frame[offset] == 0 && frame[offset + 1] == 0)) {
                    offset += 2;
                }
                offset += 2;
            } else {
                while (offset < frame.length && frame[offset] != 0) offset++;
                offset++;
            }
            if (offset >= frame.length) return null;
            int length = frame.length - offset;
            if (length > MAX_IMAGE_BYTES) return null;
            return Arrays.copyOfRange(frame, offset, frame.length);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int le32(byte[] data, int offset) {
        return (data[offset] & 0xFF)
                | ((data[offset + 1] & 0xFF) << 8)
                | ((data[offset + 2] & 0xFF) << 16)
                | ((data[offset + 3] & 0xFF) << 24);
    }

    private static int be32(byte[] data, int offset) {
        return ((data[offset] & 0xFF) << 24)
                | ((data[offset + 1] & 0xFF) << 16)
                | ((data[offset + 2] & 0xFF) << 8)
                | (data[offset + 3] & 0xFF);
    }

    /** Aliran yang membaca byte awalan yang sudah terlanjur dibaca dulu. */
    private static class PrefixedInputStream extends InputStream {
        private final byte[] prefix;
        private final InputStream rest;
        private int pos = 0;

        PrefixedInputStream(byte[] prefix, InputStream rest) {
            this.prefix = prefix;
            this.rest = rest;
        }

        @Override public int read() throws java.io.IOException {
            if (pos < prefix.length) return prefix[pos++] & 0xFF;
            return rest.read();
        }

        @Override public int read(byte[] b, int off, int len)
                throws java.io.IOException {
            if (pos < prefix.length) {
                int n = Math.min(len, prefix.length - pos);
                System.arraycopy(prefix, pos, b, off, n);
                pos += n;
                return n;
            }
            return rest.read(b, off, len);
        }

        @Override public long skip(long n) throws java.io.IOException {
            long skipped = 0;
            if (pos < prefix.length) {
                int take = (int) Math.min(n, prefix.length - pos);
                pos += take;
                skipped += take;
                n -= take;
            }
            if (n > 0) skipped += rest.skip(n);
            return skipped;
        }
    }
}
