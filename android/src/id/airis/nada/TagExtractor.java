package id.airis.nada;

import android.content.Context;
import android.media.MediaMetadataRetriever;
import android.net.Uri;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.util.Arrays;

/**
 * Membaca tag judul/artis/album dari file lagu.
 * Jalur utama MediaMetadataRetriever (MP3/FLAC/M4A/OGG/Opus/WAV/AAC);
 * cadangan parser manual Vorbis comment untuk Ogg Opus/Vorbis dan FLAC
 * (retriever Android sering kosong untuk .opus), plus ID3v2 untuk MP3
 * bila retriever gagal. Semua kegagalan menghasilkan tag kosong,
 * tidak pernah menghentikan pemindaian.
 */
final class TagExtractor {

    static final class Tags {
        String title;
        String artist;
        String album;
        String lyrics;
        Double replayGainDb;   // REPLAYGAIN_TRACK_GAIN, null bila tak ada
        long durationMs;
        int bitrateKbps;

        boolean complete() {
            return title != null && artist != null && album != null;
        }

        /** Isi field yang masih kosong dari sumber lain. */
        void fillFrom(Tags other) {
            if (other == null) return;
            if (title == null) title = other.title;
            if (artist == null) artist = other.artist;
            if (album == null) album = other.album;
            if (lyrics == null) lyrics = other.lyrics;
            if (replayGainDb == null) replayGainDb = other.replayGainDb;
            if (durationMs <= 0) durationMs = other.durationMs;
            if (bitrateKbps <= 0) bitrateKbps = other.bitrateKbps;
        }
    }

    private static final int MAX_COMMENT_BYTES = 2 * 1024 * 1024; // v1.43: cover raksasa di komentar tidak boleh menghabiskan memori
    static final int MAX_LYRICS_BYTES = 512 * 1024;
    private static final int MAX_SCAN_BYTES = 24 * 1024 * 1024;

    private TagExtractor() {}

    /** Bersihkan nilai tag; null bila kosong/tidak diketahui. */
    static String clean(String value) {
        if (value == null) return null;
        String v = value.replace('\0', ' ').trim()
                .replaceAll("\\s+", " ");
        if (v.isEmpty()) return null;
        String lower = v.toLowerCase();
        if (lower.equals("<unknown>") || lower.equals("unknown")
                || lower.equals("(unknown)") || lower.equals("null")
                || lower.equals("unknown artist")
                || lower.equals("unknown album")) {
            return null;
        }
        return v;
    }

    /** Bersihkan lirik: baris dipertahankan, hanya ujung/CR yang dirapikan. */
    static String cleanLyrics(String value) {
        if (value == null) return null;
        String v = value.replace("\uFEFF", "").replace('\0', ' ')
                .replace("\r\n", "\n").replace('\r', '\n').trim();
        if (v.isEmpty()) return null;
        String lower = v.toLowerCase();
        if (lower.equals("<unknown>") || lower.equals("unknown")
                || lower.equals("null")) {
            return null;
        }
        if (v.length() > MAX_LYRICS_BYTES) {
            v = v.substring(0, MAX_LYRICS_BYTES);
        }
        return v;
    }

    /** "-6.23 dB" / "+3,5" -> dB terbatas -30..+15, null bila rusak. */
    static Double parseReplayGain(String value) {
        if (value == null) return null;
        try {
            String v = value.trim().toLowerCase()
                    .replace("db", "").trim().replace(',', '.');
            double db = Double.parseDouble(v);
            if (Double.isNaN(db) || Double.isInfinite(db)) return null;
            return Math.max(-30.0, Math.min(15.0, db));
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Lirik tertanam saja (USLT / Vorbis LYRICS), untuk panel lirik. */
    static String extractLyrics(Context context, Uri uri) {
        Tags tags = extractManual(context, uri, true);
        return tags == null ? null : tags.lyrics;
    }

    static Tags extract(Context context, Uri uri) {
        Tags tags = new Tags();
        MediaMetadataRetriever retriever = null;
        try {
            retriever = new MediaMetadataRetriever();
            retriever.setDataSource(context, uri);
            tags.title = clean(retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_TITLE));
            tags.artist = clean(retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_ARTIST));
            if (tags.artist == null) {
                tags.artist = clean(retriever.extractMetadata(
                        MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST));
            }
            tags.album = clean(retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_ALBUM));
            try {
                String dur = retriever.extractMetadata(
                        MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (dur != null) tags.durationMs = Long.parseLong(dur.trim());
            } catch (Throwable ignored) {}
            try {
                String br = retriever.extractMetadata(
                        MediaMetadataRetriever.METADATA_KEY_BITRATE);
                if (br != null) {
                    long bps = Long.parseLong(br.trim());
                    if (bps > 0) tags.bitrateKbps = (int) Math.round(bps / 1000.0);
                }
            } catch (Throwable ignored) {}
        } catch (Throwable ignored) {
            // Lanjut ke parser manual di bawah.
        } finally {
            if (retriever != null) {
                try { retriever.release(); } catch (Throwable ignored) {}
            }
        }
        // Parser manual selalu dicoba untuk ReplayGain (retriever tidak
        // mengekspos tag kustom); kegagalan hanya berarti tanpa gain.
        try {
            tags.fillFrom(extractManual(context, uri, false));
        } catch (Throwable ignored) {
            // ReplayGain gagal dibaca = tanpa gain, bukan crash.
        }
        return tags;
    }

    // ---------- parser manual ----------

    private static Tags extractManual(Context context, Uri uri,
            boolean wantLyrics) {
        InputStream in = null;
        try {
            in = context.getContentResolver().openInputStream(uri);
            if (in == null) return null;
            byte[] head = readUpTo(in, 16);
            if (head.length < 4) return null;
            if (startsWith(head, "OggS")) return parseOgg(in, head);
            if (startsWith(head, "fLaC")) return parseFlac(in, head);
            if (startsWith(head, "ID3")) return parseId3(in, head, wantLyrics);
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

    // Ogg: paket ke-2 adalah komentar (OpusTags / vorbis comment).
    private static Tags parseOgg(InputStream in, byte[] head) throws Exception {
        InputStream stream = new PrefixedInputStream(head, in);
        ByteArrayOutputStream packet = new ByteArrayOutputStream();
        int packetIndex = 0;
        long scanned = 0;
        while (scanned < MAX_SCAN_BYTES) {
            byte[] header = readExact(stream, 27);
            if (header == null || !startsWith(header, "OggS")) return null;
            int segments = header[26] & 0xFF;
            byte[] table = readExact(stream, segments);
            if (table == null) return null;
            scanned += 27 + segments;
            for (int i = 0; i < segments; i++) {
                int size = table[i] & 0xFF;
                byte[] data = readExact(stream, size);
                if (data == null) return null;
                scanned += size;
                packet.write(data);
                if (packet.size() > MAX_COMMENT_BYTES) return null;
                if (size < 255) {
                    byte[] complete = packet.toByteArray();
                    packet.reset();
                    packetIndex++;
                    Tags tags = tagsFromOggPacket(complete);
                    if (tags != null) return tags;
                    if (packetIndex >= 2) return null;
                }
            }
        }
        return null;
    }

    /** Paket OpusTags/vorbis comment -> Tags, atau null bila bukan komentar. */
    static Tags tagsFromOggPacket(byte[] packet) {
        int offset;
        if (startsWith(packet, "OpusTags")) {
            offset = 8;
        } else if (packet.length > 7 && packet[0] == 3
                && startsWith(Arrays.copyOfRange(packet, 1, 7), "vorbis")) {
            offset = 7;
        } else {
            return null;
        }
        return parseVorbisComment(packet, offset);
    }

    /**
     * Isi Vorbis comment mulai dari vendor string:
     * vendorLength, vendor, count, lalu entri "KEY=value" UTF-8.
     * Dipakai Ogg Opus/Vorbis dan blok komentar FLAC.
     */
    static Tags parseVorbisComment(byte[] data, int offset) {
        try {
            if (offset + 4 > data.length) return null;
            int vendorLength = le32(data, offset);
            offset += 4;
            if (vendorLength < 0 || offset + vendorLength > data.length) {
                return null;
            }
            offset += vendorLength;
            if (offset + 4 > data.length) return null;
            int count = le32(data, offset);
            offset += 4;
            if (count < 0 || count > 10000) return null;
            Tags tags = new Tags();
            String albumArtist = null;
            for (int i = 0; i < count; i++) {
                if (offset + 4 > data.length) return null;
                int length = le32(data, offset);
                offset += 4;
                if (length < 0 || offset + length > data.length) return null;
                int eq = -1;
                for (int j = 0; j < length; j++) {
                    if (data[offset + j] == '=') { eq = j; break; }
                }
                if (eq > 0) {
                    String key = new String(data, offset, eq,
                            Charset.forName("UTF-8")).trim().toUpperCase();
                    boolean lyricKey = key.equals("LYRICS")
                            || key.equals("UNSYNCEDLYRICS")
                            || key.equals("UNSYNCED LYRICS");
                    if (lyricKey && tags.lyrics == null
                            && length - eq - 1 <= MAX_LYRICS_BYTES) {
                        tags.lyrics = cleanLyrics(new String(data,
                                offset + eq + 1, length - eq - 1,
                                Charset.forName("UTF-8")));
                    }
                    // Lewati nilai raksasa (mis. METADATA_BLOCK_PICTURE)
                    // tanpa membuat string-nya.
                    if (length - eq - 1 <= 4096) {
                        String value = clean(new String(data,
                                offset + eq + 1, length - eq - 1,
                                Charset.forName("UTF-8")));
                        if (value != null) {
                            if ((key.equals("REPLAYGAIN_TRACK_GAIN")
                                    || key.equals("REPLAYGAIN TRACK GAIN"))
                                    && tags.replayGainDb == null) {
                                tags.replayGainDb = parseReplayGain(value);
                            } else if (key.equals("TITLE") && tags.title == null) {
                                tags.title = value;
                            } else if (key.equals("ARTIST")
                                    && tags.artist == null) {
                                tags.artist = value;
                            } else if ((key.equals("ALBUMARTIST")
                                    || key.equals("ALBUM ARTIST"))
                                    && albumArtist == null) {
                                albumArtist = value;
                            } else if (key.equals("ALBUM")
                                    && tags.album == null) {
                                tags.album = value;
                            }
                        }
                    }
                }
                offset += length;
            }
            if (tags.artist == null) tags.artist = albumArtist;
            return tags;
        } catch (Throwable ignored) {
            return null;
        }
    }

    // FLAC: blok metadata tipe 4 = Vorbis comment.
    private static Tags parseFlac(InputStream in, byte[] head) throws Exception {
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
            if (type == 4) {
                if (length > MAX_COMMENT_BYTES) return null;
                byte[] block = readExact(stream, length);
                return block == null ? null : parseVorbisComment(block, 0);
            }
            if (!skipFully(stream, length) || last) return null;
        }
        return null;
    }

    // MP3 ID3v2: frame teks TIT2/TPE1/TPE2/TALB.
    private static Tags parseId3(InputStream in, byte[] head,
            boolean wantLyrics) throws Exception {
        if (head.length < 10) return null;
        int major = head[3] & 0xFF;
        int tagSize = ((head[6] & 0x7F) << 21) | ((head[7] & 0x7F) << 14)
                | ((head[8] & 0x7F) << 7) | (head[9] & 0x7F);
        if (tagSize <= 0 || tagSize > MAX_SCAN_BYTES) return null;
        InputStream stream = new PrefixedInputStream(
                Arrays.copyOfRange(head, 10, head.length), in);
        Tags tags = new Tags();
        String albumArtist = null;
        int remaining = tagSize;
        while (remaining >= 10 && !(tags.complete()
                && tags.replayGainDb != null
                && (!wantLyrics || tags.lyrics != null))) {
            byte[] frameHeader = readExact(stream, 10);
            if (frameHeader == null) break;
            remaining -= 10;
            String id = new String(frameHeader, 0, 4,
                    Charset.forName("ISO-8859-1"));
            if (id.charAt(0) == 0) break; // padding
            int size;
            if (major >= 4) {
                size = ((frameHeader[4] & 0x7F) << 21)
                        | ((frameHeader[5] & 0x7F) << 14)
                        | ((frameHeader[6] & 0x7F) << 7)
                        | (frameHeader[7] & 0x7F);
            } else {
                size = be32(frameHeader, 4);
            }
            if (size < 0 || size > remaining) break;
            remaining -= size;
            boolean lyricFrame = wantLyrics && id.equals("USLT");
            boolean wanted = id.equals("TIT2") || id.equals("TPE1")
                    || id.equals("TPE2") || id.equals("TALB")
                    || id.equals("TXXX") || lyricFrame;
            if (!wanted || size > (lyricFrame
                    ? MAX_LYRICS_BYTES + 1024 : 65536)) {
                if (!skipFully(stream, size)) break;
                continue;
            }
            byte[] frame = readExact(stream, size);
            if (frame == null) break;
            if (lyricFrame) {
                if (tags.lyrics == null) {
                    tags.lyrics = cleanLyrics(decodeUslt(frame));
                }
                continue;
            }
            if (id.equals("TXXX")) {
                // Deskripsi\0nilai; cari replaygain_track_gain.
                String raw = decodeId3TextRaw(frame);
                if (raw != null) {
                    int nul = raw.indexOf('\0');
                    if (nul > 0 && raw.substring(0, nul).trim()
                            .equalsIgnoreCase("replaygain_track_gain")
                            && tags.replayGainDb == null) {
                        tags.replayGainDb = parseReplayGain(
                                raw.substring(nul + 1));
                    }
                }
                continue;
            }
            String value = clean(decodeId3Text(frame));
            if (value == null) continue;
            if (id.equals("TIT2") && tags.title == null) tags.title = value;
            else if (id.equals("TPE1") && tags.artist == null) {
                tags.artist = value;
            } else if (id.equals("TPE2") && albumArtist == null) {
                albumArtist = value;
            } else if (id.equals("TALB") && tags.album == null) {
                tags.album = value;
            }
        }
        if (tags.artist == null) tags.artist = albumArtist;
        return tags;
    }

    static String decodeId3TextRaw(byte[] frame) {
        try {
            if (frame.length < 2) return null;
            int encoding = frame[0] & 0xFF;
            String charset;
            if (encoding == 1) charset = "UTF-16";       // BOM menentukan
            else if (encoding == 2) charset = "UTF-16BE";
            else if (encoding == 3) charset = "UTF-8";
            else charset = "ISO-8859-1";
            return new String(frame, 1, frame.length - 1,
                    Charset.forName(charset));
        } catch (Throwable ignored) {
            return null;
        }
    }

    static String decodeId3Text(byte[] frame) {
        try {
            String text = decodeId3TextRaw(frame);
            if (text == null) return null;
            // Nilai ganda dipisah null (ID3v2.4) / garis miring lama:
            // ambil yang pertama saja agar artis tidak jadi daftar panjang.
            int nul = text.indexOf('\0');
            if (nul >= 0) text = text.substring(0, nul);
            return text;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Frame USLT: byte encoding, 3 byte bahasa, deskripsi berujung null
     * (1 byte, atau 2 byte untuk UTF-16), lalu teks liriknya.
     */
    static String decodeUslt(byte[] frame) {
        try {
            if (frame.length < 5) return null;
            int encoding = frame[0] & 0xFF;
            String charset;
            if (encoding == 1) charset = "UTF-16";
            else if (encoding == 2) charset = "UTF-16BE";
            else if (encoding == 3) charset = "UTF-8";
            else charset = "ISO-8859-1";
            int start = 4;
            if (encoding == 1 || encoding == 2) {
                // Deskripsi UTF-16 diakhiri pasangan 00 00 sejajar 2 byte.
                while (start + 1 < frame.length
                        && !(frame[start] == 0 && frame[start + 1] == 0)) {
                    start += 2;
                }
                start += 2;
            } else {
                while (start < frame.length && frame[start] != 0) start++;
                start += 1;
            }
            if (start >= frame.length) return null;
            return new String(frame, start, frame.length - start,
                    Charset.forName(charset));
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
