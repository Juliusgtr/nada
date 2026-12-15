package id.airis.nada;

import android.Manifest;
import android.app.Activity;
import android.content.ContentUris;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.PowerManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class MainActivity extends Activity {

    private static final int FILE_CHOOSER_REQUEST = 1001;
    private static final int FOLDER_REQUEST = 1002;
    private static final int PERMISSION_REQUEST = 2001;
    private static MainActivity instance;

    private WebView webView;
    private MediaPlayer player;
    private boolean pendingAutoplay = false;
    private int playGeneration = 0;
    private String currentUri = null;
    private ParcelFileDescriptor openFd = null;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private ValueCallback<Uri[]> fileCallback;
    private boolean pageReady = false;

    // Cover lagu saat ini (tema Cover Vibes) untuk notifikasi/widget.
    private static volatile Bitmap currentCoverBitmap = null;
    private static volatile String currentCoverUri = null;
    // Cache cover per URI: data URL kecil untuk WebView ("" = tidak ada).
    private static final LinkedHashMap<String, String> coverCache =
            new LinkedHashMap<String, String>(32, 0.75f, true) {
                @Override protected boolean removeEldestEntry(
                        Map.Entry<String, String> eldest) {
                    return size() > 24;
                }
            };
    private static final LinkedHashMap<String, Bitmap> coverBitmapCache =
            new LinkedHashMap<String, Bitmap>(16, 0.75f, true) {
                @Override protected boolean removeEldestEntry(
                        Map.Entry<String, Bitmap> eldest) {
                    return size() > 12;
                }
            };

    public static Bitmap coverBitmap() {
        return currentCoverBitmap;
    }

    /** Dipanggil dari notifikasi / tombol headset untuk mengendalikan pemutar. */
    public static void control(final String action) {
        final MainActivity activity = instance;
        if (activity == null || activity.webView == null) return;
        activity.runOnUiThread(new Runnable() {
            @Override public void run() {
                String fn = "toggle".equals(action) ? "__nadaToggle"
                        : "next".equals(action) ? "__nadaNext" : "__nadaPrev";
                activity.webView.evaluateJavascript(
                        "window." + fn + " && window." + fn + "()", null);
            }
        });
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        instance = this;

        // Status bar mengikuti tema tersimpan sejak awal (tanpa kedip pink).
        applyStatusBar(prefs().getString("skin", "airis"));

        requestNeededPermissions();
        startPlaybackService();

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor(
                "devil".equals(prefs().getString("skin", "airis"))
                        ? "#050505" : "#FFF0F6")); // cover: pastel netral
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setLoadsImagesAutomatically(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        settings.setTextZoom(100);
        // Anti-zoom: tampilan tidak boleh membesar sendiri / dicubit.
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);

        webView.addJavascriptInterface(new Bridge(), "AndroidBridge");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(
                    WebView view, WebResourceRequest request) {
                String url = request.getUrl().toString();
                if (url.startsWith("file:") || url.startsWith("data:")
                        || url.startsWith("blob:") || url.startsWith("about:")
                        || url.startsWith("https://nada.local/")) {
                    return false;
                }
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                } catch (Exception ignored) {
                }
                return true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(
                    WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if ("nada.local".equals(uri.getHost())) {
                    return serveAudio(uri, request);
                }
                return null;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                pageReady = true;
                // Permanen: hanya folder musik pilihan pengguna yang dimuat.
                loadSavedFolder();
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view,
                    ValueCallback<Uri[]> callback,
                    FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("audio/*");
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try {
                    startActivityForResult(
                            Intent.createChooser(intent, "Pilih lagu"),
                            FILE_CHOOSER_REQUEST);
                } catch (Exception e) {
                    fileCallback = null;
                    return false;
                }
                return true;
            }
        });

        webView.setInitialScale(100);
        setContentView(webView);
        // Selalu muat segar: state lama bisa membawa skala zoom yang salah.
        // Playlist otomatis terisi hanya dari folder musik pilihan pengguna.
        webView.loadUrl("file:///android_asset/index.html");
    }

    // Status bar: Black Devil transparan gelap ikon terang (hujan darah
    // WebView terlihat di belakang jam), Airis Kawaii pink ikon gelap.
    // Konten digambar di belakang status bar; halaman memberi padding atas
    // sebesar tinggi status bar agar header tidak tertutup.
    private void applyStatusBar(String skin) {
        boolean devil = "devil".equals(skin);
        boolean cover = "cover".equals(skin);
        getWindow().addFlags(
                android.view.WindowManager.LayoutParams
                        .FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        // Cover Vibes: transparan, warna/ikon menyusul dari palet cover
        // lewat setCoverStatusBar setelah warna dominan dihitung.
        getWindow().setStatusBarColor(devil || cover
                ? Color.TRANSPARENT : Color.parseColor("#FFD6E8"));
        getWindow().setNavigationBarColor(Color.parseColor(
                devil ? "#050505" : "#FFF0F6"));
        int flags = View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE;
        if (!devil) flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        getWindow().getDecorView().setSystemUiVisibility(flags);
        if (webView != null) {
            webView.setBackgroundColor(Color.parseColor(
                    devil ? "#050505" : "#FFF0F6"));
        }
    }

    private int statusBarHeightDp() {
        int id = getResources().getIdentifier(
                "status_bar_height", "dimen", "android");
        if (id <= 0) return 24;
        int px = getResources().getDimensionPixelSize(id);
        float density = getResources().getDisplayMetrics().density;
        return Math.round(px / density);
    }

    // ---------- izin ----------
    // Nada tidak meminta izin penyimpanan sama sekali. Musik hanya dibaca
    // dari folder spesifik yang dipilih pengguna (izin folder Android).
    private void requestNeededPermissions() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(
                Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    PERMISSION_REQUEST);
        }
    }

    // ---------- jembatan JavaScript ----------
    public class Bridge {
        @JavascriptInterface
        public void updatePlayback(String title, String artist, boolean playing) {
            Intent service = new Intent(MainActivity.this, PlaybackService.class);
            service.setAction(PlaybackService.ACTION_UPDATE);
            service.putExtra("title", title);
            service.putExtra("artist", artist);
            service.putExtra("playing", playing);
            try {
                if (Build.VERSION.SDK_INT >= 26) {
                    startForegroundService(service);
                } else {
                    startService(service);
                }
            } catch (Exception ignored) {
            }
        }

        @JavascriptInterface
        public void setSkin(final String skin) {
            // Tema dari WebView disimpan native agar notifikasi/widget ikut berubah.
            final String value = "devil".equals(skin) ? "devil"
                    : "cover".equals(skin) ? "cover" : "airis";
            prefs().edit().putString("skin", value).apply();
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    applyStatusBar(value);
                    android.content.SharedPreferences p = prefs();
                    NadaWidget.updateAll(MainActivity.this,
                            p.getString("widget_title", "Nada♪"),
                            p.getString("widget_artist",
                                    "devil".equals(value)
                                            ? "Bersama Black Devil"
                                            : "cover".equals(value)
                                                    ? "Bersama Cover Vibes"
                                                    : "Bersama Airis-chan"),
                            p.getBoolean("widget_playing", false),
                            "devil".equals(value)
                                    ? R.drawable.devil_frame1
                                    : R.drawable.airis_frame1);
                }
            });
        }

        @JavascriptInterface
        public void setCoverStatusBar(final String hexColor,
                final boolean darkBackground) {
            // Status bar mengikuti warna cover: transparan di atas
            // gradasi latar, ikon terang di latar gelap dan sebaliknya.
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        getWindow().setStatusBarColor(Color.TRANSPARENT);
                        getWindow().setNavigationBarColor(
                                Color.parseColor(hexColor));
                        int flags = View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE;
                        if (!darkBackground) {
                            flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                        }
                        getWindow().getDecorView()
                                .setSystemUiVisibility(flags);
                        if (webView != null) {
                            webView.setBackgroundColor(
                                    Color.parseColor(hexColor));
                        }
                    } catch (Throwable ignored) {}
                }
            });
        }

        @JavascriptInterface
        public void requestCover(final String uri, final String key) {
            // Baca cover tertanam di latar belakang, kirim gambar kecil
            // (JPEG maks 320px, base64) ke WebView; hasil di-cache.
            if (uri == null) return;
            synchronized (coverCache) {
                if (coverCache.containsKey(uri)) {
                    String cached = coverCache.get(uri);
                    Bitmap bitmap = coverBitmapCache.get(uri);
                    if (uri.equals(currentUri)) {
                        currentCoverBitmap = bitmap;
                        currentCoverUri = bitmap != null ? uri : null;
                    }
                    evalJs("window.__nadaCover && window.__nadaCover("
                            + JSONObject.quote(key == null ? "" : key) + ","
                            + JSONObject.quote(uri) + ","
                            + JSONObject.quote(cached == null ? "" : cached)
                            + ")");
                    return;
                }
            }
            new Thread(new Runnable() {
                @Override public void run() {
                    Bitmap bitmap = CoverExtractor.extract(
                            MainActivity.this, uri);
                    String dataUrl = "";
                    if (bitmap != null) {
                        try {
                            ByteArrayOutputStream out =
                                    new ByteArrayOutputStream();
                            bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out);
                            dataUrl = "data:image/jpeg;base64,"
                                    + Base64.encodeToString(
                                            out.toByteArray(), Base64.NO_WRAP);
                        } catch (Throwable ignored) {
                            dataUrl = "";
                        }
                    }
                    synchronized (coverCache) {
                        coverCache.put(uri, dataUrl);
                        if (bitmap != null) coverBitmapCache.put(uri, bitmap);
                    }
                    if (uri.equals(currentUri)) {
                        currentCoverBitmap = bitmap;
                        currentCoverUri = bitmap != null ? uri : null;
                        // Segarkan notifikasi/widget dengan album art
                        // (atau bersihkan cover lagu sebelumnya).
                        runOnUiThread(new Runnable() {
                            @Override public void run() {
                                if (webView != null) {
                                    webView.evaluateJavascript(
                                            "window.__nadaRefreshNative"
                                                    + " && window.__nadaRefreshNative()",
                                            null);
                                }
                            }
                        });
                    }
                    evalJs("window.__nadaCover && window.__nadaCover("
                            + JSONObject.quote(key == null ? "" : key) + ","
                            + JSONObject.quote(uri) + ","
                            + JSONObject.quote(dataUrl) + ")");
                }
            }).start();
        }

        @JavascriptInterface
        public int getStatusBarHeight() {
            return statusBarHeightDp();
        }

        @JavascriptInterface
        public void playUri(final String uri, final boolean autoplay) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    playGeneration++;
                    currentUri = uri;
                    if (!uri.equals(currentCoverUri)) {
                        currentCoverBitmap = null;
                        currentCoverUri = null;
                    }
                    pendingAutoplay = autoplay;
                    startPlayback(playGeneration, uri, autoplay, 0);
                }
            });
        }

        @JavascriptInterface
        public void pauseNative() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try { if (player != null && player.isPlaying()) player.pause(); }
                    catch (Exception ignored) {}
                }
            });
        }

        @JavascriptInterface
        public void resumeNative() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try { if (player != null) player.start(); }
                    catch (Exception ignored) {}
                }
            });
        }

        @JavascriptInterface
        public void seekNative(final int positionMs) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try { if (player != null) player.seekTo(positionMs); }
                    catch (Exception ignored) {}
                }
            });
        }

        @JavascriptInterface
        public void stopNative() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        playGeneration++;
                        if (player != null) { player.stop(); player.reset(); }
                    } catch (Exception ignored) {}
                }
            });
        }

        @JavascriptInterface
        public void setNativeVolume(final float volume) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try { if (player != null) player.setVolume(volume, volume); }
                    catch (Exception ignored) {}
                }
            });
        }

        @JavascriptInterface
        public int getNativePosition() {
            try { return player != null ? player.getCurrentPosition() : 0; }
            catch (Exception e) { return 0; }
        }

        @JavascriptInterface
        public void pickFolder() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    // Android 7.1 ke bawah: pemilih folder sistemnya sendiri
                    // yang FC (layar "Terkini" kosong lalu tertutup), jadi
                    // langsung pakai pemilih file lagu yang aman.
                    if (Build.VERSION.SDK_INT < 26) {
                        openSongFilePicker();
                        return;
                    }
                    try {
                        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                        startActivityForResult(intent, FOLDER_REQUEST);
                    } catch (Throwable e) {
                        // HP lama (Android 7.1) kadang tidak punya pemilih folder:
                        // cadangan pilih file lagu langsung, jangan sampai FC.
                        openSongFilePicker();
                    }
                }
            });
        }

        @JavascriptInterface
        public boolean hasFolder() {
            return prefs().getString("folder_uri", null) != null;
        }
    }


    // Pemilih file lagu: buka langsung tanpa layar pilihan aplikasi
    // (createChooser membingungkan pengguna HP lama). Chooser hanya
    // cadangan bila pemilih sistem tidak bisa dibuka langsung.
    private void openSongFilePicker() {
        Intent fileIntent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        fileIntent.addCategory(Intent.CATEGORY_OPENABLE);
        fileIntent.setType("audio/*");
        fileIntent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        fileIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(fileIntent, FILE_CHOOSER_REQUEST);
            Toast.makeText(this,
                    "Pilih lagu-lagumu, bisa banyak sekaligus ya",
                    Toast.LENGTH_LONG).show();
            return;
        } catch (Throwable directFailed) {
            // lanjut ke cadangan di bawah
        }
        try {
            startActivityForResult(Intent.createChooser(
                    fileIntent, "Pilih lagu"), FILE_CHOOSER_REQUEST);
            Toast.makeText(this,
                    "Pilih lagu-lagumu, bisa banyak sekaligus ya",
                    Toast.LENGTH_LONG).show();
        } catch (Throwable ignored) {
            Toast.makeText(this,
                    "Pemilih file tidak tersedia di HP ini",
                    Toast.LENGTH_SHORT).show();
        }
    }

    // ---------- pemutar native (MediaPlayer) ----------
    private void closeFd() {
        try { if (openFd != null) openFd.close(); } catch (Throwable ignored) {}
        openFd = null;
    }

    private void startPlayback(final int generation, final String uri,
            final boolean autoplay, final int attempt) {
        try {
            // Player baru tiap lagu: callback error/siap dari lagu lama
            // tidak bisa mengganggu lagu yang sedang diminta.
            if (player != null) {
                try { player.release(); } catch (Throwable ignored) {}
                player = null;
            }
            closeFd();
            final MediaPlayer mp = new MediaPlayer();
            player = mp;
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build());
            mp.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK);
            mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override public void onPrepared(MediaPlayer p) {
                    if (generation != playGeneration || p != player) return;
                    closeFd();
                    if (autoplay) p.start();
                    evalJs("window.__nadaNativePrepared && window.__nadaNativePrepared("
                            + p.getDuration() + "," + p.isPlaying() + ")");
                }
            });
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override public void onCompletion(MediaPlayer p) {
                    if (generation != playGeneration || p != player) return;
                    evalJs("window.__nadaNativeEnded && window.__nadaNativeEnded()");
                }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override public boolean onError(MediaPlayer p, int what, int extra) {
                    if (generation != playGeneration || p != player) return true;
                    handlePlaybackError(generation, uri, autoplay, attempt);
                    return true;
                }
            });
            // Jalur utama lewat file descriptor SAF, cadangan setDataSource(uri).
            boolean opened = false;
            try {
                openFd = getContentResolver().openFileDescriptor(Uri.parse(uri), "r");
                if (openFd != null) {
                    mp.setDataSource(openFd.getFileDescriptor());
                    opened = true;
                }
            } catch (Throwable ignored) {
                closeFd();
            }
            if (!opened) mp.setDataSource(this, Uri.parse(uri));
            mp.prepareAsync();
        } catch (Throwable e) {
            handlePlaybackError(generation, uri, autoplay, attempt);
        }
    }

    private void handlePlaybackError(final int generation, final String uri,
            final boolean autoplay, final int attempt) {
        closeFd();
        if (generation != playGeneration) return;
        if (attempt == 0) {
            // Coba ulang sekali lagu yang sama: error sesaat MediaPlayer/SAF
            // tidak langsung membuat lagu dilewati.
            mainHandler.postDelayed(new Runnable() {
                @Override public void run() {
                    if (generation != playGeneration) return;
                    if (uri == null || !uri.equals(currentUri)) return;
                    startPlayback(generation, uri, autoplay, 1);
                }
            }, 600);
        } else {
            evalJs("window.__nadaNativeError && window.__nadaNativeError()");
        }
    }

    private void evalJs(final String script) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (webView != null) webView.evaluateJavascript(script, null);
            }
        });
    }

    private SharedPreferences prefs() {
        return getSharedPreferences("nada", MODE_PRIVATE);
    }

    private void loadSavedFolder() {
        String saved = prefs().getString("folder_uri", null);
        if (saved != null) scanFolder(Uri.parse(saved));
    }

    private void scanFolder(final Uri treeUri) {
        new Thread(new Runnable() {
            @Override public void run() {
                JSONArray array = new JSONArray();
                try {
                    String rootId = DocumentsContract.getTreeDocumentId(treeUri);
                    collectSongs(treeUri, rootId, array, 0, null);
                } catch (Throwable ignored) {
                }
                final String json = array.toString();
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (webView != null) {
                            webView.evaluateJavascript(
                                    "window.__nadaNativeSongs && window.__nadaNativeSongs("
                                            + JSONObject.quote(json) + ",'folder')", null);
                        }
                    }
                });
            }
        }).start();
    }

    private void collectSongs(Uri treeUri, String documentId,
            JSONArray array, int depth, String albumName) throws Exception {
        if (depth > 6 || array.length() >= 2000) return;
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri, documentId);
        String[] projection = {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
        };
        try (Cursor cursor = getContentResolver().query(
                childrenUri, projection, null, null, null)) {
            if (cursor == null) return;
            while (cursor.moveToNext()) {
                String childId = cursor.getString(0);
                String name = cursor.getString(1);
                String mime = cursor.getString(2);
                if (childId == null) continue;
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    collectSongs(treeUri, childId, array, depth + 1, name);
                } else if (name != null && isAudio(name, mime)) {
                    Uri docUri = DocumentsContract.buildDocumentUriUsingTree(
                            treeUri, childId);
                    JSONObject song = new JSONObject();
                    song.put("key", "doc:" + docUri.toString());
                    song.put("name", name);
                    if (albumName != null) song.put("album", albumName);
                    song.put("nativeUri", docUri.toString());
                    array.put(song);
                }
            }
        }
    }

    private boolean isAudio(String name, String mime) {
        // Terima semua audio yang dikenali Android; format langka yang gagal
        // putar ditangani coba-ulang + pesan, bukan dikeluarkan dari playlist
        // (daftar putih ekstensi membuat lagu hilang di sebagian HP).
        if (mime != null && mime.startsWith("audio/")) return true;
        String lower = name.toLowerCase();
        return lower.endsWith(".mp3") || lower.endsWith(".m4a")
                || lower.endsWith(".ogg") || lower.endsWith(".oga")
                || lower.endsWith(".wav") || lower.endsWith(".flac")
                || lower.endsWith(".aac") || lower.endsWith(".amr")
                || lower.endsWith(".3gp") || lower.endsWith(".mid")
                || lower.endsWith(".midi") || lower.endsWith(".opus");
    }


    // ---------- streaming audio lokal ke WebView (dengan Range/seek) ----------
    private WebResourceResponse serveAudio(Uri uri, WebResourceRequest request) {
        try {
            List<String> segments = uri.getPathSegments();
            Uri contentUri;
            if (segments.size() >= 2 && "song".equals(segments.get(0))) {
                contentUri = ContentUris.withAppendedId(
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                        Long.parseLong(segments.get(1)));
            } else if (segments.size() >= 2 && "doc".equals(segments.get(0))) {
                contentUri = Uri.parse(Uri.decode(segments.get(1)));
            } else {
                return null;
            }

            android.content.res.AssetFileDescriptor afd =
                    getContentResolver().openAssetFileDescriptor(contentUri, "r");
            if (afd == null) return null;
            long length = afd.getLength();
            InputStream input = afd.createInputStream();

            String mime = getContentResolver().getType(contentUri);
            if (mime == null || "application/octet-stream".equals(mime)) {
                mime = guessMime(contentUri.toString());
            }

            Map<String, String> headers = new HashMap<>();
            headers.put("Accept-Ranges", "bytes");
            String range = request.getRequestHeaders().get("Range");
            if (range != null && range.startsWith("bytes=")) {
                String spec = range.substring(6).split(",")[0].trim();
                String[] parts = spec.split("-", -1);
                long start = parts[0].isEmpty() ? 0 : Long.parseLong(parts[0]);
                long end = (parts.length > 1 && !parts[1].isEmpty())
                        ? Long.parseLong(parts[1])
                        : (length > 0 ? length - 1 : start + 1024 * 1024 - 1);
                if (length > 0 && end >= length) end = length - 1;
                skipFully(input, start);
                long count = Math.max(0, end - start + 1);
                headers.put("Content-Range", "bytes " + start + "-" + end + "/"
                        + (length > 0 ? String.valueOf(length) : "*"));
                headers.put("Content-Length", String.valueOf(count));
                return new WebResourceResponse(mime, null, 206,
                        "Partial Content", headers,
                        new LimitedInputStream(input, count));
            }
            if (length > 0) headers.put("Content-Length", String.valueOf(length));
            return new WebResourceResponse(mime, null, 200, "OK", headers, input);
        } catch (Exception e) {
            return null;
        }
    }

    private String guessMime(String name) {
        String lower = name.toLowerCase();
        if (lower.contains(".m4a") || lower.contains(".aac")) return "audio/mp4";
        if (lower.contains(".ogg")) return "audio/ogg";
        if (lower.contains(".wav")) return "audio/wav";
        if (lower.contains(".flac")) return "audio/flac";
        return "audio/mpeg";
    }

    private void skipFully(InputStream input, long bytes) throws IOException {
        long remaining = bytes;
        while (remaining > 0) {
            long skipped = input.skip(remaining);
            if (skipped <= 0) {
                if (input.read() == -1) break;
                skipped = 1;
            }
            remaining -= skipped;
        }
    }

    private static class LimitedInputStream extends FilterInputStream {
        private long remaining;
        LimitedInputStream(InputStream in, long limit) {
            super(in);
            this.remaining = limit;
        }
        @Override public int read() throws IOException {
            if (remaining <= 0) return -1;
            int value = super.read();
            if (value != -1) remaining--;
            return value;
        }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) return -1;
            int read = super.read(b, off, (int) Math.min(len, remaining));
            if (read > 0) remaining -= read;
            return read;
        }
    }

    // ---------- lain-lain ----------
    private void startPlaybackService() {
        Intent service = new Intent(this, PlaybackService.class);
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(service);
        } else {
            startService(service);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == FOLDER_REQUEST) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
              try {
                Uri treeUri = data.getData();
                try {
                    getContentResolver().takePersistableUriPermission(treeUri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Exception ignored) {
                }
                // Simpan permanen: folder ini dimuat otomatis setiap aplikasi dibuka.
                prefs().edit().putString("folder_uri", treeUri.toString()).apply();
                Toast.makeText(this,
                        "Folder musik disimpan permanen ♪", Toast.LENGTH_SHORT).show();
                scanFolder(treeUri);
              } catch (Throwable e) {
                Toast.makeText(this,
                        "Folder tidak bisa dibaca di HP ini, coba folder lain ya",
                        Toast.LENGTH_LONG).show();
              }
            }
            return;
        }
        if (requestCode != FILE_CHOOSER_REQUEST || fileCallback == null) return;
        Uri[] results = null;
        if (resultCode == RESULT_OK && data != null) {
            List<Uri> uris = new ArrayList<>();
            if (data.getClipData() != null) {
                for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                    uris.add(data.getClipData().getItemAt(i).getUri());
                }
            } else if (data.getData() != null) {
                uris.add(data.getData());
            }
            if (!uris.isEmpty()) results = uris.toArray(new Uri[0]);
        }
        fileCallback.onReceiveValue(results);
        fileCallback = null;
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (webView != null) webView.saveState(outState);
    }

    @Override
    protected void onDestroy() {
        if (player != null) { player.release(); player = null; }
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        // Tombol kembali meminimalkan aplikasi supaya musik tetap berjalan.
        moveTaskToBack(true);
    }
}
