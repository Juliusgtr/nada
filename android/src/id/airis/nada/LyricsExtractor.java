package id.airis.nada;

import android.content.Context;
import android.net.Uri;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.util.Locale;

/**
 * Lirik lagu aktif, tahap 1 offline saja:
 * prioritas file pendamping senama (.lrc lalu .txt) di folder yang sama,
 * lalu lirik tertanam di tag (ID3 USLT / Vorbis LYRICS).
 * Tidak pernah menulis/mengubah file asli pengguna.
 */
final class LyricsExtractor {

    static final int MAX_BYTES = 512 * 1024;

    static final class Result {
        String source = "none"; // lrc | txt | embedded | none
        String text;
        String error;
    }

    private LyricsExtractor() {}

    /**
     * Kecocokan file lirik pendamping dengan nama lagu.
     * 2 = .lrc senama, 1 = .txt senama, 0 = bukan pendamping.
     * Senama berarti nama dasar sama ("lagu.mp3" ~ "lagu.lrc")
     * atau nama penuh sama ("lagu.mp3" ~ "lagu.mp3.lrc"),
     * tidak peka huruf besar/kecil.
     */
    static int matchPriority(String songName, String lyricName) {
        if (songName == null || lyricName == null) return 0;
        String lyric = lyricName.toLowerCase(Locale.ROOT);
        int score;
        String lyricBase;
        if (lyric.endsWith(".lrc")) {
            score = 2;
            lyricBase = lyric.substring(0, lyric.length() - 4);
        } else if (lyric.endsWith(".txt")) {
            score = 1;
            lyricBase = lyric.substring(0, lyric.length() - 4);
        } else {
            return 0;
        }
        String song = songName.toLowerCase(Locale.ROOT);
        if (lyricBase.equals(song)) return score;
        int dot = song.lastIndexOf('.');
        String songBase = dot > 0 ? song.substring(0, dot) : song;
        return lyricBase.equals(songBase) ? score : 0;
    }

    static boolean isLyricFile(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".lrc") || lower.endsWith(".txt");
    }

    static String lyricExt(String name) {
        if (name == null) return null;
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".lrc")) return "lrc";
        if (lower.endsWith(".txt")) return "txt";
        return null;
    }

    static Result extract(Context context, String songUri,
            String lyricUri, String lyricExt, long lyricSize) {
        Result result = new Result();
        if (lyricUri != null && lyricExt != null) {
            Result sidecar = readSidecar(context, lyricUri, lyricSize);
            if (sidecar.text != null) {
                sidecar.source = lyricExt;
                return sidecar;
            }
            // File pendamping kosong/rusak/terlalu besar: catat pesannya,
            // tapi lirik tertanam tetap dicoba sebagai cadangan.
            result.error = sidecar.error;
        }
        if (songUri != null) {
            try {
                String embedded = TagExtractor.extractLyrics(
                        context, Uri.parse(songUri));
                if (embedded != null) {
                    result.source = "embedded";
                    result.text = embedded;
                    result.error = null;
                    return result;
                }
            } catch (Throwable ignored) {
            }
        }
        return result;
    }

    private static Result readSidecar(Context context, String uri,
            long knownSize) {
        Result result = new Result();
        if (knownSize > MAX_BYTES) {
            result.error = "File lirik terlalu besar (maks 512 KB), "
                    + "jadi tidak dibaca ya";
            return result;
        }
        InputStream in = null;
        try {
            in = context.getContentResolver().openInputStream(Uri.parse(uri));
            if (in == null) {
                result.error = "File lirik tidak bisa dibuka";
                return result;
            }
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int n;
            while ((n = in.read(chunk)) != -1) {
                buf.write(chunk, 0, n);
                if (buf.size() > MAX_BYTES) {
                    result.error = "File lirik terlalu besar (maks 512 KB), "
                            + "jadi tidak dibaca ya";
                    return result;
                }
            }
            result.text = TagExtractor.cleanLyrics(decodeText(buf.toByteArray()));
            if (result.text == null) {
                result.error = "File liriknya kosong";
            }
            return result;
        } catch (Throwable ignored) {
            result.error = "File lirik tidak bisa dibaca";
            return result;
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) {}
        }
    }

    /** UTF-8/UTF-16 (BOM) dulu; bila bukan UTF-8 valid, Windows-1252. */
    static String decodeText(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return null;
        try {
            if (bytes.length >= 3
                    && (bytes[0] & 0xFF) == 0xEF
                    && (bytes[1] & 0xFF) == 0xBB
                    && (bytes[2] & 0xFF) == 0xBF) {
                return new String(bytes, 3, bytes.length - 3,
                        Charset.forName("UTF-8"));
            }
            if (bytes.length >= 2
                    && (bytes[0] & 0xFF) == 0xFF
                    && (bytes[1] & 0xFF) == 0xFE) {
                return new String(bytes, 2, bytes.length - 2,
                        Charset.forName("UTF-16LE"));
            }
            if (bytes.length >= 2
                    && (bytes[0] & 0xFF) == 0xFE
                    && (bytes[1] & 0xFF) == 0xFF) {
                return new String(bytes, 2, bytes.length - 2,
                        Charset.forName("UTF-16BE"));
            }
            CharsetDecoder decoder = Charset.forName("UTF-8").newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            return decoder.decode(ByteBuffer.wrap(bytes)).toString();
        } catch (Throwable ignored) {
            try {
                return new String(bytes, Charset.forName("windows-1252"));
            } catch (Throwable ignored2) {
                return new String(bytes, Charset.forName("ISO-8859-1"));
            }
        }
    }
}
