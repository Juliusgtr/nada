package id.airis.nada;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.UriPermission;
import android.content.ContentUris;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.media.audiofx.Equalizer;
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

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.Iterator;

public class MainActivity extends Activity {

    private static final int FILE_CHOOSER_REQUEST = 1001;
    private static final int FOLDER_REQUEST = 1002;
    private static final int BACKUP_EXPORT_REQUEST = 1003;
    private static final int BACKUP_IMPORT_REQUEST = 1004;
    private static final int SONG_PICKER_REQUEST = 1005;
    private static final int PERMISSION_REQUEST = 2001;
    private static final int SCAN_PERMISSION_REQUEST = 2002;
    private static MainActivity instance;

    private WebView webView;
    private MediaPlayer player;
    private boolean pendingAutoplay = false;
    private int pendingSeekMs = 0;
    private int playGeneration = 0;
    private String currentUri = null;
    private ParcelFileDescriptor openFd = null;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private ValueCallback<Uri[]> fileCallback;
    private boolean pageReady = false;
    // Equalizer: level 5 band (dB) dari WebView, ditempel ke sesi
    // MediaPlayer tiap lagu. Kegagalan apa pun hanya mematikan EQ,
    // tidak pernah mengganggu putar lagu.
    private Equalizer equalizer = null;
    private int equalizerSession = -1;
    private final int[] eqLevelsDb = {0, 0, 0, 0, 0};
    private String pendingExportJson = null;
    private String pendingExportCallback = "__nadaBackupExported";
    private volatile float playbackSpeed = 1f;
    private volatile float replayGainVolume = 1f;
    private volatile String lastPlaybackFailure = null;

    // Audio focus (v1.49): jeda saat panggilan, kecilkan saat audio lain,
    // lanjut hanya bila dijeda oleh fokus. API 26+ AudioFocusRequest,
    // Android 7 memakai requestAudioFocus lama.
    private AudioManager audioManager = null;
    private Object focusRequest = null; // AudioFocusRequest (API 26+)
    private boolean focusHeld = false;
    private boolean focusPaused = false;
    private boolean focusLostTransient = false;
    private float duckFactor = 1f;
    private final AudioManager.OnAudioFocusChangeListener focusListener =
            new AudioManager.OnAudioFocusChangeListener() {
        @Override public void onAudioFocusChange(int change) {
            runOnUiThread(new Runnable() {
                @Override public void run() { handleFocusChange(change); }
            });
        }
    };
    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (!AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(
                    intent.getAction())) return;
            // Headset/Bluetooth lepas: jeda, jangan lanjut sendiri.
            if (player != null) {
                try {
                    if (player.isPlaying()) {
                        player.pause();
                        evalJs("window.__nadaAudioFocus && "
                                + "window.__nadaAudioFocus('noisy')");
                    }
                } catch (Throwable ignored) {}
            }
            focusPaused = false;
            abandonAudioFocus();
        }
    };

    private AudioManager audioManager() {
        if (audioManager == null) {
            audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        }
        return audioManager;
    }

    private boolean requestAudioFocus() {
        if (focusHeld && !focusLostTransient) return true;
        AudioManager am = audioManager();
        if (am == null) return true;
        int result;
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                if (focusRequest == null) {
                    focusRequest = new AudioFocusRequest.Builder(
                            AudioManager.AUDIOFOCUS_GAIN)
                            .setAudioAttributes(new AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(
                                            AudioAttributes.CONTENT_TYPE_MUSIC)
                                    .build())
                            .setWillPauseWhenDucked(false)
                            .setOnAudioFocusChangeListener(focusListener,
                                    mainHandler)
                            .build();
                }
                result = am.requestAudioFocus(
                        (AudioFocusRequest) focusRequest);
            } else {
                result = am.requestAudioFocus(focusListener,
                        AudioManager.STREAM_MUSIC,
                        AudioManager.AUDIOFOCUS_GAIN);
            }
        } catch (Throwable e) {
            return true; // OEM aneh: jangan blokir musik karenanya
        }
        focusHeld = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        if (focusHeld) focusLostTransient = false;
        return focusHeld;
    }

    private void abandonAudioFocus() {
        if (!focusHeld && focusRequest == null) return;
        AudioManager am = audioManager();
        try {
            if (am != null) {
                if (Build.VERSION.SDK_INT >= 26 && focusRequest != null) {
                    am.abandonAudioFocusRequest(
                            (AudioFocusRequest) focusRequest);
                } else {
                    am.abandonAudioFocus(focusListener);
                }
            }
        } catch (Throwable ignored) {}
        focusHeld = false;
        focusLostTransient = false;
        duckFactor = 1f;
    }

    private void applyPlayerVolume() {
        try {
            if (player != null) {
                float v = replayGainVolume * duckFactor;
                player.setVolume(v, v);
            }
        } catch (Throwable ignored) {}
    }

    private void handleFocusChange(int change) {
        if (change == AudioManager.AUDIOFOCUS_LOSS) {
            focusLostTransient = false;
            boolean wasPlaying = false;
            try { wasPlaying = player != null && player.isPlaying(); }
            catch (Throwable ignored) {}
            if (wasPlaying) {
                try { player.pause(); } catch (Throwable ignored) {}
                evalJs("window.__nadaAudioFocus && "
                        + "window.__nadaAudioFocus('loss')");
            }
            focusPaused = false;
            abandonAudioFocus();
        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            focusLostTransient = true;
            try {
                if (player != null && player.isPlaying()) {
                    player.pause();
                    focusPaused = true;
                    evalJs("window.__nadaAudioFocus && "
                            + "window.__nadaAudioFocus('transient')");
                }
            } catch (Throwable ignored) {}
        } else if (change
                == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            duckFactor = 0.2f;
            applyPlayerVolume();
        } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
            focusLostTransient = false;
            focusHeld = true;
            duckFactor = 1f;
            applyPlayerVolume();
            if (focusPaused) {
                focusPaused = false;
                try {
                    if (player != null) {
                        player.start();
                        evalJs("window.__nadaAudioFocus && "
                                + "window.__nadaAudioFocus('gain')");
                    }
                } catch (Throwable ignored) {}
            }
        }
    }

    /** Simpan posisi terakhir sinkron sebelum proses dimatikan (Tutup). */
    public static void savePositionBeforeStop() {
        MainActivity activity = instance;
        if (activity == null) return;
        try {
            if (activity.player == null || activity.currentUri == null) return;
            int posMs = activity.player.getCurrentPosition();
            if (posMs < 0) return;
            SharedPreferences prefs = activity.prefs();
            JSONObject root = new JSONObject(
                    prefs.getString("critical_state", "{}"));
            JSONObject last = root.optJSONObject("lastPlayback");
            if (last == null) return;
            String uri = last.optString("nativeUri", "");
            if (!uri.isEmpty() && !uri.equals(activity.currentUri)) return;
            last.put("positionSec", posMs / 1000.0);
            last.put("updatedAt", System.currentTimeMillis());
            root.put("lastPlayback", last);
            prefs.edit().putString("critical_state", root.toString()).commit();
        } catch (Throwable ignored) {}
    }

    // Tag judul/artis/album: dibaca latar belakang bertahap setelah
    // playlist tampil dari nama file, hasil di-cache persisten per
    // uri+ukuran+mtime agar buka berikutnya langsung benar & cepat.
    private static final class TagJob {
        final int generation;
        final String key;
        final String uri;
        final String cacheKey;
        TagJob(int generation, String key, String uri, String cacheKey) {
            this.generation = generation;
            this.key = key;
            this.uri = uri;
            this.cacheKey = cacheKey;
        }
    }
    private final Object tagLock = new Object();
    private final ArrayList<TagJob> tagQueue = new ArrayList<>();
    private JSONArray tagPending = new JSONArray();
    private volatile int tagGeneration = 0;
    private volatile String tagPriorityUri = null;
    private boolean tagWorkersRunning = false;
    private long tagPendingSince = 0;
    private long tagCacheSavedAt = 0;
    private LinkedHashMap<String, JSONObject> tagCache = null; // lazy, di tagLock
    private final Object tagSaveLock = new Object();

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
    // Cover: maksimal 2 pekerja + dedupe URI yang sedang dibaca (v1.49).
    private static final ExecutorService coverExecutor =
            Executors.newFixedThreadPool(2);
    private static final HashMap<String, ArrayList<String>> coverWaiters =
            new HashMap<>();
    private static final LinkedHashMap<String, Bitmap> coverBitmapCache =
            new LinkedHashMap<String, Bitmap>(16, 0.75f, true) {
                @Override protected boolean removeEldestEntry(
                        Map.Entry<String, Bitmap> eldest) {
                    return size() > 12;
                }
            };

    // Cache lirik per lagu (kunci: uri lagu + uri file pendamping),
    // agar membuka panel lirik berikutnya langsung tampil.
    private static final LinkedHashMap<String, String> lyricsCache =
            new LinkedHashMap<String, String>(32, 0.75f, true) {
                @Override protected boolean removeEldestEntry(
                        Map.Entry<String, String> eldest) {
                    return size() > 32;
                }
            };

    public static Bitmap coverBitmap() {
        return currentCoverBitmap;
    }

    /** Seek dari MediaSession (layar kunci / panel media Android). */
    public static void controlSeek(final long positionMs) {
        final MainActivity activity = instance;
        if (activity == null || activity.webView == null) return;
        activity.runOnUiThread(new Runnable() {
            @Override public void run() {
                activity.webView.evaluateJavascript(
                        "window.__nadaSeekMs && window.__nadaSeekMs("
                                + Math.max(0L, positionMs) + ")", null);
            }
        });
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
        try {
            registerReceiver(noisyReceiver, new IntentFilter(
                    AudioManager.ACTION_AUDIO_BECOMING_NOISY));
        } catch (Throwable ignored) {}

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
                intent.setType("*/*");
                intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                        "audio/*", "application/octet-stream",
                        "application/ogg", "text/plain"});
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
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
    // Bawaan Nada tidak meminta izin penyimpanan: musik dibaca dari
    // folder spesifik pilihan pengguna (SAF). Satu-satunya pengecualian
    // Pindai Semua Lagu, pilihan bawaan mati, izin saat toggle diketuk.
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
        public void updatePlayback(String title, String artist, boolean playing,
                String album, int durationMs, int positionMs, double speed) {
            Intent service = new Intent(MainActivity.this, PlaybackService.class);
            service.setAction(PlaybackService.ACTION_UPDATE);
            service.putExtra("title", title);
            service.putExtra("artist", artist);
            service.putExtra("playing", playing);
            service.putExtra("album", album);
            service.putExtra("durationMs", Math.max(0, durationMs));
            service.putExtra("positionMs", Math.max(0, positionMs));
            service.putExtra("speed", speed);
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
                ArrayList<String> waiters = coverWaiters.get(uri);
                if (waiters != null) {
                    waiters.add(key == null ? "" : key);
                    return;
                }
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
            synchronized (coverCache) {
                ArrayList<String> waiters = new ArrayList<>();
                waiters.add(key == null ? "" : key);
                coverWaiters.put(uri, waiters);
            }
            coverExecutor.execute(new Runnable() {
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
                    ArrayList<String> waiters;
                    synchronized (coverCache) {
                        waiters = coverWaiters.remove(uri);
                    }
                    if (waiters == null || waiters.isEmpty()) {
                        waiters = new ArrayList<>();
                        waiters.add(key == null ? "" : key);
                    }
                    for (String waiterKey : waiters) {
                        evalJs("window.__nadaCover && window.__nadaCover("
                                + JSONObject.quote(waiterKey) + ","
                                + JSONObject.quote(uri) + ","
                                + JSONObject.quote(dataUrl) + ")");
                    }
                }
            });
        }

        @JavascriptInterface
        public void prioritizeTag(final String uri) {
            // Lagu yang sedang diputar didahulukan membaca tag-nya.
            if (uri != null) tagPriorityUri = uri;
        }

        @JavascriptInterface
        public void requestLyrics(final String key, final String songUri,
                final String lyricUri, final String lyricExt,
                final double lyricSize) {
            // Lirik lagu aktif dibaca di latar belakang: file pendamping
            // .lrc/.txt senama dulu, lalu lirik tertanam di tag.
            final String cacheKey = (songUri == null ? "" : songUri)
                    + "|" + (lyricUri == null ? "" : lyricUri);
            synchronized (lyricsCache) {
                String cached = lyricsCache.get(cacheKey);
                if (cached != null) {
                    evalJs("window.__nadaLyrics && window.__nadaLyrics("
                            + JSONObject.quote(cached) + ")");
                    return;
                }
            }
            new Thread(new Runnable() {
                @Override public void run() {
                    LyricsExtractor.Result result = LyricsExtractor.extract(
                            MainActivity.this, songUri, lyricUri, lyricExt,
                            (long) lyricSize);
                    JSONObject out = new JSONObject();
                    try {
                        out.put("key", key == null ? "" : key);
                        out.put("source", result.source);
                        out.put("text", result.text == null
                                ? "" : result.text);
                        out.put("error", result.error == null
                                ? "" : result.error);
                    } catch (Throwable ignored) {
                    }
                    String json = out.toString();
                    synchronized (lyricsCache) {
                        lyricsCache.put(cacheKey, json);
                    }
                    evalJs("window.__nadaLyrics && window.__nadaLyrics("
                            + JSONObject.quote(json) + ")");
                }
            }).start();
        }


        @JavascriptInterface
        public void saveLyricsFile(final String songUri,
                final String fileName, final String text) {
            // Simpan lirik online sebagai .lrc di folder lagu yang sama.
            // Hanya atas ketukan pengguna, hanya bila izin tulis folder
            // pilihan pengguna tersedia; file lagu/tag tidak pernah diubah.
            new Thread(new Runnable() {
                @Override public void run() {
                    JSONObject out = new JSONObject();
                    String safeName = fileName == null ? "lagu.lrc"
                            : fileName.replaceAll("[/\\\\]", "_");
                    if (!safeName.toLowerCase(java.util.Locale.ROOT)
                            .endsWith(".lrc")) safeName += ".lrc";
                    try {
                        if (text == null || text.trim().isEmpty()) {
                            throw new IOException(
                                    "Liriknya kosong, tidak ada yang disimpan");
                        }
                        String saved = prefs().getString("folder_uri", null);
                        if (saved == null || songUri == null) {
                            out.put("code", "no-folder");
                            throw new IOException("Folder musik belum "
                                    + "dipilih. Pilih folder musikmu "
                                    + "lewat tombol Ganti Folder, lalu "
                                    + "ketuk Simpan .lrc lagi");
                        }
                        Uri treeUri = Uri.parse(saved);
                        if (!hasPersistedWrite(treeUri)) {
                            out.put("code", "permission");
                            throw new IOException("Izin tulis folder belum "
                                    + "ada. Pilih ulang folder musikmu "
                                    + "lewat tombol Ganti Folder, lalu coba "
                                    + "simpan lagi");
                        }
                        // Lagu folder spesifik: simpan di folder lagu itu.
                        // Lagu Pindai Semua (MediaStore, bukan dokumen):
                        // simpan di akar folder musik pilihan pengguna.
                        Uri parsedSong = Uri.parse(songUri);
                        boolean fromScan = !DocumentsContract
                                .isDocumentUri(MainActivity.this,
                                        parsedSong);
                        String parentId;
                        if (fromScan) {
                            parentId = DocumentsContract
                                    .getTreeDocumentId(treeUri);
                        } else {
                            String songId = DocumentsContract
                                    .getDocumentId(parsedSong);
                            int slash = songId.lastIndexOf('/');
                            parentId = slash > 0
                                    ? songId.substring(0, slash)
                                    : DocumentsContract
                                            .getTreeDocumentId(treeUri);
                        }
                        Uri parentUri = DocumentsContract
                                .buildDocumentUriUsingTree(treeUri, parentId);
                        Uri target = null;
                        Uri childrenUri = DocumentsContract
                                .buildChildDocumentsUriUsingTree(
                                        treeUri, parentId);
                        Cursor cursor = null;
                        try {
                            cursor = getContentResolver().query(childrenUri,
                                    new String[]{
                                        DocumentsContract.Document
                                                .COLUMN_DOCUMENT_ID,
                                        DocumentsContract.Document
                                                .COLUMN_DISPLAY_NAME},
                                    null, null, null);
                            while (cursor != null && cursor.moveToNext()) {
                                if (safeName.equalsIgnoreCase(
                                        cursor.getString(1))) {
                                    target = DocumentsContract
                                            .buildDocumentUriUsingTree(
                                                    treeUri,
                                                    cursor.getString(0));
                                    break;
                                }
                            }
                        } finally {
                            if (cursor != null) cursor.close();
                        }
                        if (target == null) {
                            target = DocumentsContract.createDocument(
                                    getContentResolver(), parentUri,
                                    "application/octet-stream", safeName);
                        }
                        if (target == null) {
                            throw new IOException(
                                    "File .lrc tidak bisa dibuat di folder ini");
                        }
                        OutputStream os = getContentResolver()
                                .openOutputStream(target, "wt");
                        if (os == null) {
                            throw new IOException(
                                    "File .lrc tidak bisa ditulis");
                        }
                        try {
                            os.write((text == null ? "" : text)
                                    .getBytes("UTF-8"));
                            os.flush();
                        } finally {
                            os.close();
                        }
                        out.put("ok", true);
                        out.put("uri", target.toString());
                        out.put("name", safeName);
                        out.put("message", "File " + safeName
                                + (fromScan
                                    ? " tersimpan di folder musik "
                                            + "pilihanmu ♪"
                                    : " tersimpan ♪"));
                    } catch (Throwable e) {
                        try {
                            out.put("ok", false);
                            out.put("name", safeName);
                            if (e instanceof SecurityException
                                    && !out.has("code")) {
                                out.put("code", "permission");
                            }
                            String msg = e.getMessage();
                            if (e instanceof SecurityException) {
                                msg = "Izin tulis folder belum ada. "
                                        + "Pilih ulang folder musikmu "
                                        + "lewat tombol Ganti Folder, "
                                        + "lalu coba simpan lagi";
                            } else if (e instanceof
                                    IllegalArgumentException) {
                                // Jangan tampilkan alamat mentah
                                // (mis. Invalid URI content://...).
                                out.put("code", "no-folder");
                                msg = "Folder tujuan belum bisa "
                                        + "dipakai. Pilih folder "
                                        + "musikmu lewat tombol Ganti "
                                        + "Folder, lalu ketuk Simpan "
                                        + ".lrc lagi";
                            }
                            out.put("message", msg == null || msg.isEmpty()
                                    ? "File " + safeName
                                            + " gagal disimpan"
                                    : msg);
                        } catch (Throwable ignored) {
                        }
                    }
                    evalJs("window.__nadaLyricsSaved && "
                            + "window.__nadaLyricsSaved("
                            + JSONObject.quote(out.toString()) + ")");
                }
            }).start();
        }

        @JavascriptInterface
        public String getVersionName() {
            // Untuk cek update: versi terpasang dibanding rilis GitHub.
            try {
                return getPackageManager()
                        .getPackageInfo(getPackageName(), 0).versionName;
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public void openUrl(final String url) {
            // Hanya halaman/aset rilis Nada di GitHub dan profil Facebook
            // pencipta (kartu credit) yang boleh dibuka.
            final boolean facebookProfile = url != null && url.equals(
                    "https://www.facebook.com/profile.php?id=61593763722261");
            if (!facebookProfile && (url == null || !url.startsWith(
                    "https://github.com/Juliusgtr/nada/"))) return;
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    if (facebookProfile) {
                        // Aplikasi Facebook dulu bila terpasang.
                        try {
                            Intent fb = new Intent(Intent.ACTION_VIEW,
                                    Uri.parse(url));
                            fb.setPackage("com.facebook.katana");
                            startActivity(fb);
                            return;
                        } catch (Exception ignored) {
                        }
                    }
                    // Cadangan: browser / aplikasi lain yang bisa membuka.
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW,
                                Uri.parse(url)));
                    } catch (Exception ignored) {
                    }
                }
            });
        }

        @JavascriptInterface
        public int getSdkInt() {
            // Untuk Mode Ringan otomatis di Android < 8 (API < 26).
            return Build.VERSION.SDK_INT;
        }

        @JavascriptInterface
        public String getDeviceProfile() {
            JSONObject o = new JSONObject();
            try {
                ActivityManager am = (ActivityManager)
                        getSystemService(Context.ACTIVITY_SERVICE);
                ActivityManager.MemoryInfo mi =
                        new ActivityManager.MemoryInfo();
                if (am != null) am.getMemoryInfo(mi);
                o.put("sdk", Build.VERSION.SDK_INT);
                o.put("totalRamMb", mi.totalMem / (1024L * 1024L));
                o.put("lowRam", am != null && am.isLowRamDevice());
            } catch (Throwable ignored) {
            }
            return o.toString();
        }

        @JavascriptInterface
        public String getDeviceReport(final int songCount,
                final String theme) {
            String version = "";
            try {
                version = getPackageManager()
                        .getPackageInfo(getPackageName(), 0).versionName;
            } catch (Throwable ignored) {
            }
            String webView = "tidak diketahui";
            try {
                if (Build.VERSION.SDK_INT >= 26) {
                    PackageInfo pi = WebView.getCurrentWebViewPackage();
                    if (pi != null) {
                        webView = pi.packageName + " " + pi.versionName;
                    }
                }
            } catch (Throwable ignored) {
            }
            long ramMb = 0;
            boolean lowRam = false;
            try {
                ActivityManager am = (ActivityManager)
                        getSystemService(Context.ACTIVITY_SERVICE);
                ActivityManager.MemoryInfo mi =
                        new ActivityManager.MemoryInfo();
                if (am != null) {
                    am.getMemoryInfo(mi);
                    ramMb = mi.totalMem / (1024L * 1024L);
                    lowRam = am.isLowRamDevice();
                }
            } catch (Throwable ignored) {
            }
            String brand = Build.BRAND == null ? "" : Build.BRAND.trim();
            String model = Build.MODEL == null ? "" : Build.MODEL.trim();
            String device = (brand + " " + model).trim();
            if (device.isEmpty()) device = "tidak diketahui";
            return "Laporan Nada\n"
                    + "Versi aplikasi: v" + version + "\n"
                    + "HP: " + device + "\n"
                    + "Android: " + Build.VERSION.RELEASE
                    + " (API " + Build.VERSION.SDK_INT + ")\n"
                    + "WebView: " + webView + "\n"
                    + "RAM: " + (ramMb > 0
                            ? String.format(java.util.Locale.US,
                                    "%.1f GB", ramMb / 1024.0)
                            : "tidak diketahui")
                    + (lowRam ? " (perangkat RAM rendah)" : "") + "\n"
                    + "Jumlah lagu: " + Math.max(0, songCount) + "\n"
                    + "Tema aktif: " + (theme == null || theme.isEmpty()
                            ? "tidak diketahui" : theme)
                    + lastPickReportLine();
        }

        @JavascriptInterface
        public boolean copyText(final String text) {
            try {
                ClipboardManager cm = (ClipboardManager)
                        getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm == null) return false;
                cm.setPrimaryClip(ClipData.newPlainText(
                        "Laporan Nada", text == null ? "" : text));
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }

        @JavascriptInterface
        public void refreshFolder() {
            final String saved = prefs().getString("folder_uri", null);
            if (saved == null) {
                if (loadPickedSongs(true)) return;
                evalJs("window.__nadaFolderError && "
                        + "window.__nadaFolderError("
                        + JSONObject.quote("Belum ada folder musik. "
                                + "Pilih folder musikmu dulu ya.") + ")");
                return;
            }
            scanFolder(Uri.parse(saved), true);
        }

        @JavascriptInterface
        public int getStatusBarHeight() {
            return statusBarHeightDp();
        }

        /** State kritis (filter/scan/ReplayGain/resume) ditulis commit
         *  sinkron: force-stop tidak boleh mengembalikan pengaturan. */
        @JavascriptInterface
        public void saveCriticalState(String json) {
            try {
                prefs().edit().putString("critical_state",
                        json == null ? "{}" : json).commit();
            } catch (Throwable ignored) {}
        }

        @JavascriptInterface
        public String loadCriticalState() {
            try {
                String v = prefs().getString("critical_state", "{}");
                return v == null ? "{}" : v;
            } catch (Throwable ignored) {
                return "{}";
            }
        }

        @JavascriptInterface
        public void playUri(final String uri, final boolean autoplay) {
            playUriAt(uri, autoplay, 0);
        }

        @JavascriptInterface
        public void playUriAt(final String uri, final boolean autoplay,
                final int positionMs) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    playGeneration++;
                    lastPlaybackFailure = null;
                    currentUri = uri;
                    if (!uri.equals(currentCoverUri)) {
                        currentCoverBitmap = null;
                        currentCoverUri = null;
                    }
                    pendingAutoplay = autoplay;
                    if (autoplay) requestAudioFocus();
                    pendingSeekMs = Math.max(0, positionMs);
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
                    // Jeda oleh pengguna: lepas fokus, jangan lanjut sendiri.
                    focusPaused = false;
                    abandonAudioFocus();
                }
            });
        }

        @JavascriptInterface
        public void resumeNative() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    focusPaused = false;
                    if (!requestAudioFocus()) {
                        evalJs("window.__nadaAudioFocus && "
                                + "window.__nadaAudioFocus('denied')");
                        return;
                    }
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
                        focusPaused = false;
                        abandonAudioFocus();
                        if (player != null) { player.stop(); player.reset(); }
                    } catch (Exception ignored) {}
                }
            });
        }

        @JavascriptInterface
        public void setNativeVolume(final float volume) {
            setReplayGainVolume(volume);
        }

        /** Volume ReplayGain (0..1): disimpan agar lagu berikutnya
         *  memakai gain yang sama, diterapkan ke pemutar sekarang. */
        @JavascriptInterface
        public void setReplayGainVolume(final float volume) {
            float v = volume;
            if (!(v >= 0f && v <= 1f)) v = 1f;
            replayGainVolume = v;
            runOnUiThread(new Runnable() {
                @Override public void run() { applyPlayerVolume(); }
            });
        }

        /** Baca metadata satu lagu sekarang (durasi/bitrate/ReplayGain),
         *  mis. lagu hasil Pindai Semua yang belum pernah dibaca tag-nya. */
        @JavascriptInterface
        public void requestTag(final String key, final String uri) {
            if (key == null || uri == null) return;
            try {
                tagPriorityUri = uri;
                ArrayList<TagJob> jobs = new ArrayList<>();
                jobs.add(new TagJob(tagGeneration, key, uri,
                        uri + "|meta142"));
                enqueueTagJobs(tagGeneration, jobs);
            } catch (Throwable ignored) {
                // Gagal baca metadata tidak boleh mengganggu putar lagu.
            }
        }

        @JavascriptInterface
        public int getNativePosition() {
            try { return player != null ? player.getCurrentPosition() : 0; }
            catch (Exception e) { return 0; }
        }

        @JavascriptInterface
        public boolean setEqualizer(final String csvDb) {
            // Level 5 band dalam dB, mis. "5,3,0,0,0". Disimpan dan
            // ditempel ke pemutar sekarang + lagu berikutnya.
            try {
                String[] parts = String.valueOf(csvDb).split(",");
                synchronized (eqLevelsDb) {
                    for (int i = 0; i < 5; i++) {
                        int v = 0;
                        if (i < parts.length) {
                            try { v = Integer.parseInt(parts[i].trim()); }
                            catch (Exception ignored) { v = 0; }
                        }
                        eqLevelsDb[i] = Math.max(-10, Math.min(10, v));
                    }
                }
            } catch (Throwable ignored) {
            }
            final MediaPlayer mp = player;
            if (mp == null) return true; // diterapkan saat lagu siap
            return applyEqualizer(mp);
        }

        @JavascriptInterface
        public void exportBackup(final String json, final String filename) {
            // Simpan satu file JSON lewat pemilih simpan Android (SAF):
            // tanpa izin penyimpanan, user memilih sendiri lokasinya.
            pendingExportJson = json == null ? "" : json;
            pendingExportCallback = "__nadaBackupExported";
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                        intent.addCategory(Intent.CATEGORY_OPENABLE);
                        intent.setType("application/json");
                        intent.putExtra(Intent.EXTRA_TITLE,
                                filename == null || filename.isEmpty()
                                        ? "Nada-backup.json" : filename);
                        startActivityForResult(intent, BACKUP_EXPORT_REQUEST);
                    } catch (Throwable e) {
                        pendingExportJson = null;
                        evalJs("window.__nadaBackupExported && "
                                + "window.__nadaBackupExported(false)");
                    }
                }
            });
        }

        @JavascriptInterface
        public void exportM3u(final String text, final String filename) {
            // Simpan playlist .m3u8 lewat pemilih simpan Android (SAF):
            // tanpa izin penyimpanan, user memilih sendiri lokasinya.
            pendingExportJson = text == null ? "" : text;
            pendingExportCallback = "__nadaM3uExported";
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                        intent.addCategory(Intent.CATEGORY_OPENABLE);
                        intent.setType("audio/x-mpegurl");
                        intent.putExtra(Intent.EXTRA_TITLE,
                                filename == null || filename.isEmpty()
                                        ? "Playlist-Nada.m3u8" : filename);
                        startActivityForResult(intent, BACKUP_EXPORT_REQUEST);
                    } catch (Throwable e) {
                        pendingExportJson = null;
                        evalJs("window.__nadaM3uExported && "
                                + "window.__nadaM3uExported(false)");
                    }
                }
            });
        }

        @JavascriptInterface
        public void setPlaybackSpeed(final float speed) {
            // Kecepatan 0,5-2x; disimpan dan ditempel ke pemutar
            // sekarang + lagu berikutnya. Gagal = tetap 1x, lagu jalan.
            float v = speed;
            if (!(v >= 0.5f && v <= 2f)) v = 1f;
            playbackSpeed = v;
            final MediaPlayer mp = player;
            if (mp != null) applyPlaybackSpeed(mp);
        }

        @JavascriptInterface
        public void importBackup() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        intent.addCategory(Intent.CATEGORY_OPENABLE);
                        intent.setType("*/*");
                        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                                "application/json", "text/plain",
                                "application/octet-stream"});
                        startActivityForResult(intent, BACKUP_IMPORT_REQUEST);
                    } catch (Throwable e) {
                        evalJs("window.__nadaBackupImportError && "
                                + "window.__nadaBackupImportError("
                                + JSONObject.quote(
                                        "Pemilih file tidak tersedia di HP ini")
                                + ")");
                    }
                }
            });
        }


        /** Pindai Semua Lagu di HP (pilihan, bawaan mati). Izin hanya
         *  diminta bila fromTap; saat buka aplikasi tanpa izin yang
         *  sudah diberikan, tidak ada pop-up dan tidak ada pindaian. */
        @JavascriptInterface
        public void requestScanAll(final boolean fromTap) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    String perm = Build.VERSION.SDK_INT >= 33
                            ? Manifest.permission.READ_MEDIA_AUDIO
                            : Manifest.permission.READ_EXTERNAL_STORAGE;
                    if (checkSelfPermission(perm)
                            == PackageManager.PERMISSION_GRANTED) {
                        prefs().edit().putBoolean("scan_all", true).apply();
                        scanAllSongs();
                    } else if (fromTap) {
                        requestPermissions(new String[]{perm},
                                SCAN_PERMISSION_REQUEST);
                    } else {
                        prefs().edit().putBoolean("scan_all", false).apply();
                        evalJs("window.__nadaScanDenied && "
                                + "window.__nadaScanDenied("
                                + JSONObject.quote("Izin pindai semua sudah "
                                        + "dicabut, jadi mati lagi. Folder "
                                        + "musik pilihanmu tetap jalan ♪")
                                + ")");
                    }
                }
            });
        }

        @JavascriptInterface
        public void setScanAll(boolean on) {
            prefs().edit().putBoolean("scan_all", on).apply();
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
                                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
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
            return prefs().getString("folder_uri", null) != null
                    || !pickedSongUris().isEmpty();
        }
    }


    // Pemilih file lagu: buka langsung tanpa layar pilihan aplikasi
    // (createChooser membingungkan pengguna HP lama). Chooser hanya
    // cadangan bila pemilih sistem tidak bisa dibuka langsung.
    private void openSongFilePicker() {
        Intent fileIntent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        fileIntent.addCategory(Intent.CATEGORY_OPENABLE);
        // Longgar: HP lama sering melaporkan lagu (opus dll) sebagai
        // octet-stream/tanpa MIME; saringan audio/* saja menyembunyikan
        // atau menolaknya. Penyaringan akhir di handlePickedSongs().
        fileIntent.setType("*/*");
        fileIntent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "audio/*", "application/octet-stream",
                "application/ogg"});
        fileIntent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        fileIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(fileIntent, SONG_PICKER_REQUEST);
            Toast.makeText(this,
                    "Pilih lagu-lagumu, bisa banyak sekaligus ya",
                    Toast.LENGTH_LONG).show();
            return;
        } catch (Throwable directFailed) {
            // lanjut ke cadangan di bawah
        }
        try {
            startActivityForResult(Intent.createChooser(
                    fileIntent, "Pilih lagu"), SONG_PICKER_REQUEST);
            Toast.makeText(this,
                    "Pilih lagu-lagumu, bisa banyak sekaligus ya",
                    Toast.LENGTH_LONG).show();
        } catch (Throwable ignored) {
            Toast.makeText(this,
                    "Pemilih file tidak tersedia di HP ini",
                    Toast.LENGTH_SHORT).show();
        }
    }

    // ---------- equalizer (efek audio Android, sesi pemutar Nada) ----------
    private void releaseEqualizer() {
        try { if (equalizer != null) equalizer.release(); }
        catch (Throwable ignored) {}
        equalizer = null;
        equalizerSession = -1;
    }

    private boolean eqIsFlat() {
        synchronized (eqLevelsDb) {
            for (int v : eqLevelsDb) if (v != 0) return false;
        }
        return true;
    }

    // Tempelkan EQ ke sesi MediaPlayer ini. Semua kegagalan ditelan:
    // lagu tetap diputar apa adanya, WebView diberi tahu untuk kembali
    // ke preset Datar. Volume HP tidak disentuh sama sekali.
    private boolean applyEqualizer(MediaPlayer mp) {
        try {
            if (mp == null || eqIsFlat()) {
                releaseEqualizer();
                return true;
            }
            int session = mp.getAudioSessionId();
            if (session == 0) return false; // jangan sentuh sesi global
            if (equalizer == null || session != equalizerSession) {
                releaseEqualizer();
                equalizer = new Equalizer(0, session);
                equalizerSession = session;
            }
            short bands = equalizer.getNumberOfBands();
            if (bands <= 0) { releaseEqualizer(); return false; }
            short[] range = equalizer.getBandLevelRange();
            int minMb = range != null && range.length > 0 ? range[0] : -1500;
            int maxMb = range != null && range.length > 1 ? range[1] : 1500;
            int[] levels = new int[5];
            synchronized (eqLevelsDb) {
                System.arraycopy(eqLevelsDb, 0, levels, 0, 5);
            }
            for (short i = 0; i < bands; i++) {
                // Petakan 5 band logis ke jumlah band HP ini (interpolasi).
                double db;
                if (bands == 1) {
                    double sum = 0;
                    for (int v : levels) sum += v;
                    db = sum / 5.0;
                } else {
                    double pos = i * 4.0 / (bands - 1);
                    int lo = (int) Math.floor(pos);
                    int hi = Math.min(4, lo + 1);
                    db = levels[lo] + (levels[hi] - levels[lo]) * (pos - lo);
                }
                int mb = (int) Math.round(db * 100.0);
                mb = Math.max(minMb, Math.min(maxMb, mb));
                equalizer.setBandLevel(i, (short) mb);
            }
            equalizer.setEnabled(true);
            return true;
        } catch (Throwable e) {
            releaseEqualizer();
            return false;
        }
    }

    // ---------- pemutar native (MediaPlayer) ----------
    private void closeFd() {
        try { if (openFd != null) openFd.close(); } catch (Throwable ignored) {}
        openFd = null;
    }

    private void applyPlaybackSpeed(MediaPlayer mp) {
        try {
            if (mp == null) return;
            PlaybackParams params = new PlaybackParams();
            params.setSpeed(playbackSpeed);
            mp.setPlaybackParams(params);
        } catch (Throwable ignored) {
            // HP lama/format tertentu menolak: putar normal 1x.
        }
    }

    private void startPlayback(final int generation, final String uri,
            final boolean autoplay, final int attempt) {
        try {
            // Player baru tiap lagu: callback error/siap dari lagu lama
            // tidak bisa mengganggu lagu yang sedang diminta.
            releaseEqualizer(); // sesi lama mati bersama pemutar lama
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
                    // EQ ditempel sebelum bunyi pertama; gagal = tetap putar.
                    applyPlaybackSpeed(p);
                    applyPlayerVolume();
                    if (!applyEqualizer(p)) {
                        evalJs("window.__nadaEqFailed && window.__nadaEqFailed()");
                    }
                    if (pendingSeekMs > 0) {
                        try { p.seekTo(Math.min(pendingSeekMs,
                                Math.max(0, p.getDuration() - 1000))); }
                        catch (Throwable ignored) {}
                        pendingSeekMs = 0;
                    }
                    if (autoplay) {
                        if (focusLostTransient || !requestAudioFocus()) {
                            // Panggilan/audio lain sedang memakai fokus:
                            // tunggu GAIN, jangan bunyi menabrak.
                            focusPaused = true;
                            evalJs("window.__nadaAudioFocus && "
                                    + "window.__nadaAudioFocus('transient')");
                        } else {
                            p.start();
                        }
                    }
                    evalJs("window.__nadaNativePrepared && window.__nadaNativePrepared("
                            + p.getDuration() + "," + p.isPlaying() + ")");
                }
            });
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override public void onCompletion(MediaPlayer p) {
                    if (generation != playGeneration || p != player) return;
                    focusPaused = false;
                    abandonAudioFocus();
                    evalJs("window.__nadaNativeEnded && window.__nadaNativeEnded()");
                }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override public boolean onError(MediaPlayer p, int what, int extra) {
                    if (generation != playGeneration || p != player) return true;
                    if (extra == MediaPlayer.MEDIA_ERROR_IO) {
                        lastPlaybackFailure = "file tidak bisa dibaca "
                                + "(mungkin hilang atau izin folder dicabut)";
                    } else if (extra == MediaPlayer.MEDIA_ERROR_UNSUPPORTED
                            || extra == MediaPlayer.MEDIA_ERROR_MALFORMED) {
                        lastPlaybackFailure = "format file rusak/tidak didukung";
                    } else if (extra == MediaPlayer.MEDIA_ERROR_TIMED_OUT) {
                        lastPlaybackFailure = "penyimpanan lambat/tidak merespons";
                    }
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
            } catch (Throwable e) {
                closeFd();
                if (e instanceof SecurityException) {
                    lastPlaybackFailure = "izin folder dicabut";
                } else if (e instanceof java.io.FileNotFoundException) {
                    lastPlaybackFailure = "file tidak ditemukan "
                            + "(mungkin terhapus atau SD dilepas)";
                }
            }
            if (!opened) mp.setDataSource(this, Uri.parse(uri));
            mp.prepareAsync();
        } catch (Throwable e) {
            if (e instanceof SecurityException) {
                lastPlaybackFailure = "izin folder dicabut";
            } else if (e instanceof java.io.FileNotFoundException) {
                lastPlaybackFailure = "file tidak ditemukan "
                        + "(mungkin terhapus atau SD dilepas)";
            } else if (lastPlaybackFailure == null) {
                lastPlaybackFailure = "file rusak/tidak bisa diputar";
            }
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
            focusPaused = false;
            abandonAudioFocus();
            String reason = lastPlaybackFailure == null
                    ? "file rusak/tidak bisa diputar" : lastPlaybackFailure;
            lastPlaybackFailure = null;
            evalJs("window.__nadaNativeError && window.__nadaNativeError("
                    + JSONObject.quote(reason) + ")");
        }
    }


    @Override
    public void onRequestPermissionsResult(int requestCode,
            String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions,
                grantResults);
        if (requestCode != SCAN_PERMISSION_REQUEST) return;
        boolean granted = grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (granted) {
            prefs().edit().putBoolean("scan_all", true).apply();
            scanAllSongs();
        } else {
            prefs().edit().putBoolean("scan_all", false).apply();
            evalJs("window.__nadaScanDenied && window.__nadaScanDenied("
                    + JSONObject.quote("Izin ditolak, tidak apa-apa. "
                            + "Folder musik pilihanmu tetap jalan ♪")
                    + ")");
        }
    }

    /** Baca semua audio dari MediaStore (judul/artis/album/durasi/uri)
     *  di latar belakang; hasil digabung+didedupe di sisi JS. */
    private void scanAllSongs() {
        new Thread(new Runnable() {
            @Override public void run() {
                JSONArray array = new JSONArray();
                try {
                    boolean hasRel = Build.VERSION.SDK_INT >= 29;
                    String[] projection = hasRel
                            ? new String[]{
                                    MediaStore.Audio.Media._ID,
                                    MediaStore.Audio.Media.TITLE,
                                    MediaStore.Audio.Media.ARTIST,
                                    MediaStore.Audio.Media.ALBUM,
                                    MediaStore.Audio.Media.DURATION,
                                    MediaStore.Audio.Media.DISPLAY_NAME,
                                    MediaStore.Audio.Media.DATE_MODIFIED,
                                    MediaStore.Audio.Media.RELATIVE_PATH}
                            : new String[]{
                                    MediaStore.Audio.Media._ID,
                                    MediaStore.Audio.Media.TITLE,
                                    MediaStore.Audio.Media.ARTIST,
                                    MediaStore.Audio.Media.ALBUM,
                                    MediaStore.Audio.Media.DURATION,
                                    MediaStore.Audio.Media.DISPLAY_NAME,
                                    MediaStore.Audio.Media.DATE_MODIFIED};
                    Cursor c = getContentResolver().query(
                            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                            projection,
                            MediaStore.Audio.Media.MIME_TYPE + " LIKE ? AND "
                                    + MediaStore.Audio.Media.DURATION + " > 0",
                            new String[]{"audio/%"},
                            MediaStore.Audio.Media.TITLE + " ASC");
                    if (c != null) {
                        try {
                            int iId = c.getColumnIndexOrThrow(
                                    MediaStore.Audio.Media._ID);
                            int iTitle = c.getColumnIndex(
                                    MediaStore.Audio.Media.TITLE);
                            int iArtist = c.getColumnIndex(
                                    MediaStore.Audio.Media.ARTIST);
                            int iAlbum = c.getColumnIndex(
                                    MediaStore.Audio.Media.ALBUM);
                            int iDur = c.getColumnIndex(
                                    MediaStore.Audio.Media.DURATION);
                            int iName = c.getColumnIndex(
                                    MediaStore.Audio.Media.DISPLAY_NAME);
                            int iMtime = c.getColumnIndex(
                                    MediaStore.Audio.Media.DATE_MODIFIED);
                            int iRel = hasRel ? c.getColumnIndex(
                                    MediaStore.Audio.Media.RELATIVE_PATH) : -1;
                            while (c.moveToNext() && array.length() < 20000) {
                                long id = c.getLong(iId);
                                Uri uri = ContentUris.withAppendedId(
                                        MediaStore.Audio.Media
                                                .EXTERNAL_CONTENT_URI, id);
                                JSONObject song = new JSONObject();
                                song.put("key", "scan:" + id);
                                song.put("name", iName >= 0
                                        ? c.getString(iName) : "");
                                if (iTitle >= 0 && c.getString(iTitle) != null)
                                    song.put("title", c.getString(iTitle));
                                if (iArtist >= 0 && c.getString(iArtist) != null)
                                    song.put("artist", c.getString(iArtist));
                                if (iAlbum >= 0 && c.getString(iAlbum) != null)
                                    song.put("albumTag", c.getString(iAlbum));
                                song.put("nativeUri", uri.toString());
                                song.put("durationMs",
                                        iDur >= 0 ? c.getLong(iDur) : 0);
                                song.put("mtime", iMtime >= 0
                                        ? c.getLong(iMtime) * 1000L : 0);
                                if (iRel >= 0 && c.getString(iRel) != null)
                                    song.put("relPath", c.getString(iRel));
                                song.put("source", "scan");
                                song.put("tagDone", true);
                                array.put(song);
                            }
                        } finally {
                            c.close();
                        }
                    }
                } catch (Throwable e) {
                    evalJs("window.__nadaScanDenied && "
                            + "window.__nadaScanDenied("
                            + JSONObject.quote("Pindai semua gagal dibaca. "
                                    + "Folder musik pilihanmu tetap jalan ♪")
                            + ")");
                    return;
                }
                evalJs("window.__nadaScanSongs && window.__nadaScanSongs("
                        + JSONObject.quote(array.toString()) + ")");
            }
        }).start();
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

    private boolean hasPersistedRead(Uri treeUri) {
        try {
            for (UriPermission p
                    : getContentResolver().getPersistedUriPermissions()) {
                if (p.isReadPermission()
                        && treeUri.equals(p.getUri())) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private boolean hasPersistedWrite(Uri treeUri) {
        try {
            for (UriPermission p
                    : getContentResolver().getPersistedUriPermissions()) {
                if (p.isWritePermission()
                        && treeUri.equals(p.getUri())) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private JSONObject readPlaylistCache(String folderUri) {
        BufferedReader reader = null;
        try {
            File file = new File(getFilesDir(), "playlist-cache.json");
            if (!file.exists()) return null;
            reader = new BufferedReader(new InputStreamReader(
                    new FileInputStream(file), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[8192];
            int n;
            while ((n = reader.read(buf)) != -1) sb.append(buf, 0, n);
            JSONObject root = new JSONObject(sb.toString());
            if (!folderUri.equals(root.optString("folder", ""))) return null;
            if (root.optJSONArray("songs") == null) return null;
            return root;
        } catch (Throwable ignored) {
            return null;
        } finally {
            try { if (reader != null) reader.close(); }
            catch (Throwable ignored) {}
        }
    }

    private void savePlaylistCache(String folderUri, JSONArray songs,
            String signature) {
        File tmp = null;
        try {
            JSONObject root = new JSONObject();
            root.put("folder", folderUri);
            root.put("signature", signature);
            root.put("savedAt", System.currentTimeMillis());
            root.put("songs", songs);
            tmp = new File(getFilesDir(), "playlist-cache.json.tmp");
            BufferedWriter writer = new BufferedWriter(
                    new OutputStreamWriter(new FileOutputStream(tmp), "UTF-8"));
            writer.write(root.toString());
            writer.flush();
            writer.close();
            File dest = new File(getFilesDir(), "playlist-cache.json");
            if (!tmp.renameTo(dest)) {
                dest.delete();
                tmp.renameTo(dest);
            }
        } catch (Throwable ignored) {
        } finally {
            // Penyimpanan penuh/gagal rename: jangan tinggalkan sampah .tmp.
            try { if (tmp != null && tmp.exists()) tmp.delete(); }
            catch (Throwable ignored) {}
        }
    }

    /** Tanda isi folder: identitas file + lirik pendamping.
     *  Tag sengaja tidak ikut: tag punya cache sendiri dan
     *  pembaruannya tidak boleh memicu gambar ulang playlist. */
    private String playlistSignature(JSONArray songs) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < songs.length(); i++) {
            JSONObject s = songs.optJSONObject(i);
            if (s == null) continue;
            sb.append(s.optString("key")).append('|')
                    .append(s.optLong("mtime")).append('|')
                    .append(s.optString("name")).append('|')
                    .append(s.optString("album")).append('|')
                    .append(s.optString("relPath")).append('|')
                    .append(s.optString("lyricUri")).append('|')
                    .append(s.optString("lyricSize")).append('\n');
        }
        return Integer.toHexString(sb.toString().hashCode())
                + ":" + songs.length();
    }

    private void sendSongs(JSONArray songs, String source, boolean replace) {
        final String json = songs.toString();
        evalJs("window.__nadaNativeSongs && window.__nadaNativeSongs("
                + JSONObject.quote(json) + "," + JSONObject.quote(source)
                + "," + replace + ")");
    }

    private void sendFolderError(String message) {
        evalJs("window.__nadaFolderError && window.__nadaFolderError("
                + JSONObject.quote(message) + ")");
    }

    private void loadSavedFolder() {
        // Lagu pilihan pemilih file (Android <8) dimuat lagi persisten,
        // ada atau tidak ada folder SAF.
        loadPickedSongs(false);
        String saved = prefs().getString("folder_uri", null);
        if (saved == null) return;
        Uri treeUri = Uri.parse(saved);
        // Playlist cache tampil seketika; pindai ulang jalan di latar
        // belakang dan hanya mengganti daftar bila isinya berubah.
        JSONObject cache = readPlaylistCache(saved);
        if (cache != null) {
            sendSongs(cache.optJSONArray("songs"), "cache", false);
        }
        if (!hasPersistedRead(treeUri)) {
            sendFolderError("Izin folder musik sudah dicabut. "
                    + "Playlist terakhir tetap ditampilkan, tapi lagu "
                    + "mungkin tidak bisa diputar. Pilih folder lagi ya.");
            return;
        }
        scanFolder(treeUri, false);
    }

    private void scanFolder(final Uri treeUri) {
        scanFolder(treeUri, false);
    }

    private void scanFolder(final Uri treeUri, final boolean manual) {
        final int generation = ++tagGeneration;
        new Thread(new Runnable() {
            @Override public void run() {
                JSONArray array = new JSONArray();
                ArrayList<TagJob> jobs = new ArrayList<>();
                final boolean[] limitHit = {false};
                Throwable failure = null;
                try {
                    if (!hasPersistedRead(treeUri)) {
                        throw new SecurityException("izin folder dicabut");
                    }
                    String rootId = DocumentsContract.getTreeDocumentId(treeUri);
                    collectSongs(treeUri, rootId, array, 0, null, "",
                            generation, jobs, limitHit);
                } catch (Throwable e) {
                    failure = e;
                }
                if (failure != null) {
                    // Jangan timpa cache/playlist dengan daftar kosong:
                    // folder tak terbaca bukan berarti lagunya hilang.
                    String msg = failure instanceof SecurityException
                            ? "Izin folder musik sudah dicabut. "
                                    + "Pilih folder lagi ya."
                            : "Folder musik tidak bisa dibaca "
                                    + "(mungkin SD dilepas atau folder "
                                    + "terhapus). Playlist terakhir tetap "
                                    + "ditampilkan; pilih folder lagi bila "
                                    + "sudah tersambung.";
                    sendFolderError(msg);
                    return;
                }
                String signature = playlistSignature(array);
                JSONObject cache = readPlaylistCache(treeUri.toString());
                boolean unchanged = cache != null && signature.equals(
                        cache.optString("signature", ""));
                if (unchanged) {
                    evalJs("window.__nadaFolderOk && window.__nadaFolderOk()");
                    if (manual) {
                        evalJs("window.__nadaScanStatus && "
                                + "window.__nadaScanStatus("
                                + JSONObject.quote("Playlist sudah terbaru ♪")
                                + ")");
                    }
                } else {
                    savePlaylistCache(treeUri.toString(), array, signature);
                    sendSongs(array, "folder", cache != null || manual);
                    if (manual && array.length() == 0) {
                        sendFolderError("Folder ini tidak berisi lagu yang "
                                + "dikenali. Coba pilih folder lain ya.");
                    }
                }
                if (limitHit[0]) {
                    evalJs("window.__nadaFolderLimit && "
                            + "window.__nadaFolderLimit(2000)");
                }
                // Playlist sudah tampil; tag sisanya dibaca bertahap.
                enqueueTagJobs(generation, jobs);
            }
        }).start();
    }

    // ---------- tag judul/artis/album (latar belakang + cache) ----------

    private LinkedHashMap<String, JSONObject> tagCacheLocked() {
        if (tagCache != null) return tagCache;
        tagCache = new LinkedHashMap<>();
        BufferedReader reader = null;
        try {
            File file = new File(getFilesDir(), "tag-cache.json");
            if (file.exists()) {
                reader = new BufferedReader(new InputStreamReader(
                        new FileInputStream(file), "UTF-8"));
                StringBuilder sb = new StringBuilder();
                char[] buf = new char[8192];
                int n;
                while ((n = reader.read(buf)) != -1) sb.append(buf, 0, n);
                JSONObject root = new JSONObject(sb.toString());
                Iterator<String> keys = root.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    JSONObject v = root.optJSONObject(k);
                    if (v != null) tagCache.put(k, v);
                }
            }
        } catch (Throwable ignored) {
            tagCache.clear();
        } finally {
            try { if (reader != null) reader.close(); }
            catch (Throwable ignored) {}
        }
        return tagCache;
    }

    /** Simpan cache; dipanggil sambil memegang tagLock, dibatasi frekuensinya. */
    private void saveTagCacheLocked(boolean force) {
        // v1.43 crash startup: pekerja kedua bisa sampai sini sebelum
        // tagCache pernah dimuat (requestTag satu lagu saat buka).
        // Inisialisasi dulu, jangan pernah NPE di thread pekerja.
        tagCacheLocked();
        long now = System.currentTimeMillis();
        if (!force && now - tagCacheSavedAt < 5000) return;
        tagCacheSavedAt = now;
        // Batasi 5000 entri: buang yang paling lama masuk.
        while (tagCache.size() > 5000) {
            Iterator<String> it = tagCache.keySet().iterator();
            if (!it.hasNext()) break;
            it.next();
            it.remove();
        }
        final JSONObject root = new JSONObject();
        try {
            for (Map.Entry<String, JSONObject> e : tagCache.entrySet()) {
                root.put(e.getKey(), e.getValue());
            }
        } catch (Throwable ignored) {
            return;
        }
        final String json = root.toString();
        new Thread(new Runnable() {
            @Override public void run() {
              synchronized (tagSaveLock) {
                BufferedWriter writer = null;
                File tmp = null;
                try {
                    tmp = new File(getFilesDir(), "tag-cache.json.tmp");
                    writer = new BufferedWriter(new OutputStreamWriter(
                            new FileOutputStream(tmp), "UTF-8"));
                    writer.write(json);
                    writer.flush();
                    writer.close();
                    writer = null;
                    File dest = new File(getFilesDir(), "tag-cache.json");
                    if (!tmp.renameTo(dest)) {
                        // Sebagian filesystem menolak menimpa: hapus dulu.
                        dest.delete();
                        tmp.renameTo(dest);
                    }
                } catch (Throwable ignored) {
                } finally {
                    try { if (writer != null) writer.close(); }
                    catch (Throwable ignored) {}
                    try { if (tmp != null && tmp.exists()) tmp.delete(); }
                    catch (Throwable ignored) {}
                }
              }
            }
        }).start();
    }

    private void enqueueTagJobs(int generation, ArrayList<TagJob> jobs) {
        if (jobs.isEmpty()) return;
        synchronized (tagLock) {
            if (generation != tagGeneration) return;
            // Jangan hapus antrean: requestTag satu lagu tidak boleh
            // membatalkan pembacaan tag folder yang sedang berjalan.
            // Pekerjaan generasi lama dibuang takeTagJob sendiri.
            tagQueue.addAll(jobs);
            if (tagWorkersRunning) {
                tagLock.notifyAll();
                return;
            }
            tagWorkersRunning = true;
        }
        // Maksimal 2 pembaca bersamaan: cukup cepat, tidak membebani HP.
        for (int i = 0; i < 2; i++) {
            new Thread(new Runnable() {
                @Override public void run() { tagWorkerLoop(); }
            }).start();
        }
    }

    private TagJob takeTagJob() {
        synchronized (tagLock) {
            while (true) {
                // Buang pekerjaan dari pemindaian lama.
                for (int i = tagQueue.size() - 1; i >= 0; i--) {
                    if (tagQueue.get(i).generation != tagGeneration) {
                        tagQueue.remove(i);
                    }
                }
                if (!tagQueue.isEmpty()) {
                    int pick = 0;
                    String priority = tagPriorityUri;
                    if (priority != null) {
                        for (int i = 0; i < tagQueue.size(); i++) {
                            if (priority.equals(tagQueue.get(i).uri)) {
                                pick = i;
                                break;
                            }
                        }
                    }
                    return tagQueue.remove(pick);
                }
                flushTagPendingLocked(true);
                tagWorkersRunning = false;
                return null;
            }
        }
    }

    private void tagWorkerLoop() {
        while (true) {
          try {
            TagJob job = takeTagJob();
            if (job == null) return;
            TagExtractor.Tags tags;
            try {
                tags = TagExtractor.extract(this, Uri.parse(job.uri));
            } catch (Throwable ignored) {
                tags = new TagExtractor.Tags();
            }
            JSONObject cached = new JSONObject();
            JSONObject update = new JSONObject();
            try {
                update.put("key", job.key);
                if (tags.title != null) {
                    cached.put("t", tags.title);
                    update.put("title", tags.title);
                }
                if (tags.artist != null) {
                    cached.put("a", tags.artist);
                    update.put("artist", tags.artist);
                }
                if (tags.album != null) {
                    cached.put("al", tags.album);
                    update.put("album", tags.album);
                }
                cached.put("v", 2);
                update.put("rgChecked", true);
                if (tags.replayGainDb != null) {
                    cached.put("rg", tags.replayGainDb.doubleValue());
                    update.put("replayGainDb", tags.replayGainDb.doubleValue());
                }
                if (tags.durationMs > 0) {
                    cached.put("dur", tags.durationMs);
                    update.put("durationMs", tags.durationMs);
                }
                if (tags.bitrateKbps > 0) {
                    cached.put("br", tags.bitrateKbps);
                    update.put("bitrateKbps", tags.bitrateKbps);
                }
            } catch (Throwable ignored) {
            }
            synchronized (tagLock) {
                tagCacheLocked().put(job.cacheKey, cached);
                if (job.generation == tagGeneration) {
                    if (tagPending.length() == 0) {
                        tagPendingSince = System.currentTimeMillis();
                    }
                    tagPending.put(update);
                    boolean queueEmpty = tagQueue.isEmpty();
                    if (tagPending.length() >= 25 || queueEmpty
                            || System.currentTimeMillis()
                                    - tagPendingSince >= 700) {
                        flushTagPendingLocked(queueEmpty);
                    } else {
                        saveTagCacheLocked(false);
                    }
                }
            }
          } catch (Throwable ignored) {
            // Metadata gagal tidak boleh membunuh aplikasi.
            synchronized (tagLock) {
                if (tagQueue.isEmpty()) {
                    tagWorkersRunning = false;
                    return;
                }
            }
          }
        }
    }

    /** Kirim batch tag ke WebView; dipanggil sambil memegang tagLock. */
    private void flushTagPendingLocked(boolean forceSave) {
        try { saveTagCacheLocked(forceSave); }
        catch (Throwable ignored) {}
        if (tagPending.length() == 0) return;
        final String json = tagPending.toString();
        tagPending = new JSONArray();
        tagPendingSince = 0;
        evalJs("window.__nadaTagUpdates && window.__nadaTagUpdates("
                + JSONObject.quote(json) + ")");
    }

    private static final class DirEntry {
        final String id;
        final String name;
        final String mime;
        final long size;
        final long mtime;
        DirEntry(String id, String name, String mime, long size, long mtime) {
            this.id = id;
            this.name = name;
            this.mime = mime;
            this.size = size;
            this.mtime = mtime;
        }
    }

    /** Durasi/bitrate/ReplayGain dari cache tag ke JSON lagu. */
    private void putCachedMeta(JSONObject song, JSONObject cached)
            throws Exception {
        if (cached.optInt("v", 0) >= 2) song.put("rgChecked", true);
        if (cached.has("rg")) {
            double rg = cached.optDouble("rg", Double.NaN);
            if (!Double.isNaN(rg) && !Double.isInfinite(rg)) {
                song.put("replayGainDb", rg);
            }
        }
        long dur = cached.optLong("dur", 0);
        if (dur > 0) song.put("durationMs", dur);
        int br = cached.optInt("br", 0);
        if (br > 0) song.put("bitrateKbps", br);
    }

    private void collectSongs(Uri treeUri, String documentId,
            JSONArray array, int depth, String albumName, String relDir,
            int generation, ArrayList<TagJob> jobs,
            boolean[] limitHit) throws Exception {
        if (depth > 6) return;
        if (array.length() >= 2000) { limitHit[0] = true; return; }
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri, documentId);
        String[] projection = {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
        };
        Cursor rawCursor;
        try {
            rawCursor = getContentResolver().query(
                    childrenUri, projection, null, null, null);
        } catch (Throwable e) {
            // Provider lama mungkin tidak kenal kolom ukuran/waktu:
            // ulangi tanpa keduanya, scan tidak boleh gagal karenanya.
            rawCursor = getContentResolver().query(childrenUri,
                    new String[]{projection[0], projection[1], projection[2]},
                    null, null, null);
        }
        if (rawCursor == null && depth == 0) {
            throw new IOException("folder tidak bisa dibaca");
        }
        // Tahap 1: kumpulkan isi folder ini dulu, supaya file lirik
        // pendamping (.lrc/.txt senama) bisa dipasangkan ke lagunya
        // tanpa ikut masuk playlist.
        ArrayList<DirEntry> entries = new ArrayList<>();
        try (Cursor cursor = rawCursor) {
            if (cursor == null) return;
            while (cursor.moveToNext()) {
                String childId = cursor.getString(0);
                if (childId == null) continue;
                long size = cursor.getColumnCount() > 3
                        && !cursor.isNull(3) ? cursor.getLong(3) : -1;
                long mtime = cursor.getColumnCount() > 4
                        && !cursor.isNull(4) ? cursor.getLong(4) : 0;
                entries.add(new DirEntry(childId, cursor.getString(1),
                        cursor.getString(2), size, mtime));
            }
        }
        ArrayList<DirEntry> lyricFiles = new ArrayList<>();
        for (DirEntry entry : entries) {
            if (!DocumentsContract.Document.MIME_TYPE_DIR.equals(entry.mime)
                    && LyricsExtractor.isLyricFile(entry.name)) {
                lyricFiles.add(entry);
            }
        }
        // Tahap 2: subfolder ditelusuri, lagu dicatat + pendamping liriknya.
        for (DirEntry entry : entries) {
            if (array.length() >= 2000) {
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(entry.mime)
                        || (entry.name != null
                                && isAudio(entry.name, entry.mime))) {
                    limitHit[0] = true;
                }
                return;
            }
            if (DocumentsContract.Document.MIME_TYPE_DIR.equals(entry.mime)) {
                try {
                    collectSongs(treeUri, entry.id, array, depth + 1,
                            entry.name,
                            relDir + (entry.name == null ? "" : entry.name)
                                    + "/",
                            generation, jobs, limitHit);
                } catch (Throwable ignored) {
                    // Subfolder rusak/tak terbaca dilewati, lagu lain lanjut.
                }
            } else if (entry.name != null && isAudio(entry.name, entry.mime)) {
                Uri docUri = DocumentsContract.buildDocumentUriUsingTree(
                        treeUri, entry.id);
                String key = "doc:" + docUri.toString();
                String cacheKey = docUri.toString()
                        + "|" + entry.size + "|" + entry.mtime;
                JSONObject song = new JSONObject();
                song.put("key", key);
                song.put("name", entry.name);
                if (albumName != null) song.put("album", albumName);
                // v1.52: jalur folder relatif dari akar pilihan, supaya
                // tab Folder menampilkan subfolder (A7x/Anime Musik/...),
                // bukan semua lagu jadi satu di akar.
                song.put("relPath", relDir);
                song.put("nativeUri", docUri.toString());
                song.put("mtime", entry.mtime);
                // File lirik pendamping terbaik di folder yang sama:
                // .lrc senama menang atas .txt senama.
                DirEntry bestLyric = null;
                int bestScore = 0;
                for (DirEntry lyric : lyricFiles) {
                    int score = LyricsExtractor.matchPriority(
                            entry.name, lyric.name);
                    if (score > bestScore) {
                        bestScore = score;
                        bestLyric = lyric;
                    }
                }
                if (bestLyric != null) {
                    Uri lyricUri = DocumentsContract
                            .buildDocumentUriUsingTree(treeUri, bestLyric.id);
                    song.put("lyricUri", lyricUri.toString());
                    song.put("lyricName", bestLyric.name);
                    song.put("lyricExt",
                            LyricsExtractor.lyricExt(bestLyric.name));
                    song.put("lyricSize", bestLyric.size);
                }
                // Tag dari cache langsung dikirim; yang belum ada
                // dibaca latar belakang setelah playlist tampil.
                JSONObject cached;
                synchronized (tagLock) {
                    cached = tagCacheLocked().get(cacheKey);
                }
                if (cached != null) {
                    String t = cached.optString("t", null);
                    String a = cached.optString("a", null);
                    String al = cached.optString("al", null);
                    if (t != null && !t.isEmpty()) song.put("title", t);
                    if (a != null && !a.isEmpty()) song.put("artist", a);
                    if (al != null && !al.isEmpty()) {
                        song.put("albumTag", al);
                    }
                    putCachedMeta(song, cached);
                    if (cached.optInt("v", 0) < 2) {
                        // v1.43: jangan baca ulang SEMUA cache lama saat
                        // startup. Metadata lagu yang pernah diputar ada
                        // di cache meta; sisanya dibaca malas saat diputar
                        // lewat requestTag.
                        JSONObject meta;
                        synchronized (tagLock) {
                            meta = tagCacheLocked().get(
                                    docUri.toString() + "|meta142");
                        }
                        if (meta != null) putCachedMeta(song, meta);
                    }
                    song.put("tagDone", true);
                } else {
                    jobs.add(new TagJob(generation, key,
                            docUri.toString(), cacheKey));
                }
                array.put(song);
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
                || lower.endsWith(".mid")
                || lower.endsWith(".midi") || lower.endsWith(".opus")
                || lower.endsWith(".oga") || lower.endsWith(".m4b")
                || lower.endsWith(".wma") || lower.endsWith(".aif")
                || lower.endsWith(".aiff") || lower.endsWith(".caf")
                || lower.endsWith(".dsf") || lower.endsWith(".dff");
    }

    // ---------- pemilih lagu Android <8 (file, bukan folder) ----------
    // Akar bug Fuyutsuki (v1.34): pemilih native dibuka dari tombol
    // Pilih Folder, tetapi hasilnya hanya diteruskan ke callback
    // WebView yang kosong pada jalur itu, jadi pilihan dibuang diam-
    // diam dan playlist tetap 0. Jalur ini sekarang menangani hasil
    // sendiri: terima semua bentuk intent lama, saring longgar,
    // simpan persisten, dan selalu beri kabar jumlahnya.

    private String lastPickReportLine() {
        String r = prefs().getString("last_pick_report", null);
        return r == null || r.isEmpty() ? "" : "\nPemilih terakhir: " + r;
    }

    private ArrayList<String> pickedSongUris() {
        ArrayList<String> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(
                    prefs().getString("picked_songs", "[]"));
            for (int i = 0; i < a.length(); i++) {
                String u = a.optString(i, "");
                if (!u.isEmpty() && !out.contains(u)) out.add(u);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private void savePickedSongUris(ArrayList<String> uris) {
        JSONArray a = new JSONArray();
        for (String u : uris) a.put(u);
        prefs().edit().putString("picked_songs", a.toString()).apply();
    }

    /** Semua URI dari hasil pemilih, bentuk lama apa pun. */
    private ArrayList<Uri> extractPickedUris(Intent data,
            StringBuilder kind) {
        ArrayList<Uri> uris = new ArrayList<>();
        if (data == null) { kind.append("tanpa-data"); return uris; }
        try {
            ClipData clip = data.getClipData();
            if (clip != null) {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    ClipData.Item item = clip.getItemAt(i);
                    if (item == null) continue;
                    if (item.getUri() != null) addUri(uris, item.getUri());
                    Intent inner = item.getIntent();
                    if (inner != null && inner.getData() != null) {
                        addUri(uris, inner.getData());
                    }
                }
                if (!uris.isEmpty()) kind.append("clipdata");
            }
        } catch (Throwable ignored) {
        }
        if (data.getData() != null) {
            addUri(uris, data.getData());
            if (kind.length() == 0) kind.append("data-tunggal");
        }
        try {
            Bundle extras = data.getExtras();
            if (extras != null) {
                for (String key : extras.keySet()) {
                    Object v = extras.get(key);
                    int before = uris.size();
                    collectUris(v, uris);
                    if (uris.size() > before && kind.length() == 0) {
                        kind.append("extras:").append(key);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        if (kind.length() == 0) kind.append("kosong");
        return uris;
    }

    private void addUri(ArrayList<Uri> uris, Uri uri) {
        if (uri != null && !uris.contains(uri)) uris.add(uri);
    }

    private void collectUris(Object v, ArrayList<Uri> uris) {
        if (v instanceof Uri) {
            addUri(uris, (Uri) v);
        } else if (v instanceof Uri[]) {
            for (Uri u : (Uri[]) v) addUri(uris, u);
        } else if (v instanceof Iterable) {
            for (Object o : (Iterable<?>) v) collectUris(o, uris);
        } else if (v instanceof Intent
                && ((Intent) v).getData() != null) {
            addUri(uris, ((Intent) v).getData());
        }
    }

    /** Nama/MIME/ukuran/waktu satu dokumen; semua boleh gagal. */
    private DirEntry describePicked(Uri uri) {
        String name = null;
        long size = -1, mtime = 0;
        String mime = null;
        try { mime = getContentResolver().getType(uri); }
        catch (Throwable ignored) {}
        Cursor cursor = null;
        try {
            cursor = getContentResolver().query(uri, null, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int ni = cursor.getColumnIndex(
                        android.provider.OpenableColumns.DISPLAY_NAME);
                if (ni >= 0 && !cursor.isNull(ni)) name = cursor.getString(ni);
                int si = cursor.getColumnIndex(
                        android.provider.OpenableColumns.SIZE);
                if (si >= 0 && !cursor.isNull(si)) size = cursor.getLong(si);
                int mi = cursor.getColumnIndex(
                        DocumentsContract.Document.COLUMN_LAST_MODIFIED);
                if (mi >= 0 && !cursor.isNull(mi)) mtime = cursor.getLong(mi);
                int ti = cursor.getColumnIndex(
                        DocumentsContract.Document.COLUMN_MIME_TYPE);
                if (mime == null && ti >= 0 && !cursor.isNull(ti)) {
                    mime = cursor.getString(ti);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            try { if (cursor != null) cursor.close(); }
            catch (Throwable ignored) {}
        }
        if (name == null || name.isEmpty()) {
            String seg = uri.getLastPathSegment();
            name = seg == null || seg.isEmpty() ? "Lagu" : seg;
            int slash = name.lastIndexOf('/');
            if (slash >= 0 && slash + 1 < name.length()) {
                name = name.substring(slash + 1);
            }
        }
        return new DirEntry(uri.toString(), name, mime, size, mtime);
    }

    /** null = diterima; selain itu alasan penolakan singkat. */
    private String pickedRejectReason(String name, String mime) {
        String lower = name == null ? "" : name.toLowerCase();
        if (lower.endsWith(".lrc") || lower.endsWith(".txt")) {
            return "file lirik";
        }
        if (isAudio(name == null ? "" : name, mime)) return null;
        String m = mime == null ? "" : mime.toLowerCase();
        // MIME tak dikenal/kosong + ekstensi tak dikenal: coba terima,
        // gagal putar ditangani pesan saat diputar, bukan hilang diam.
        boolean vagueMime = m.isEmpty()
                || m.equals("application/octet-stream")
                || m.equals("*/*");
        int dot = lower.lastIndexOf('.');
        String ext = dot >= 0 ? lower.substring(dot + 1) : "";
        boolean knownNonAudio = ext.matches(
                "jpg|jpeg|png|gif|webp|bmp|mp4|mkv|webm|avi|mov|pdf"
                + "|doc|docx|xls|xlsx|ppt|pptx|zip|rar|7z|apk|html|htm");
        if (vagueMime && !knownNonAudio) return null;
        if (m.startsWith("image/") || m.startsWith("video/")
                || m.startsWith("text/")) return "bukan audio (" + m + ")";
        return "format tak dikenal"
                + (ext.isEmpty() ? "" : " ." + ext);
    }

    private JSONObject pickedSongJson(Uri uri, DirEntry d,
            ArrayList<TagJob> jobs) throws Exception {
        String key = "pick:" + uri.toString();
        JSONObject song = new JSONObject();
        song.put("key", key);
        song.put("name", d.name);
        song.put("nativeUri", uri.toString());
        song.put("mtime", d.mtime);
        String cacheKey = uri.toString() + "|" + d.size + "|" + d.mtime;
        JSONObject cached;
        synchronized (tagLock) {
            cached = tagCacheLocked().get(cacheKey);
        }
        if (cached != null) {
            String t = cached.optString("t", null);
            String a = cached.optString("a", null);
            String al = cached.optString("al", null);
            if (t != null && !t.isEmpty()) song.put("title", t);
            if (a != null && !a.isEmpty()) song.put("artist", a);
            if (al != null && !al.isEmpty()) song.put("albumTag", al);
            putCachedMeta(song, cached);
            if (cached.optInt("v", 0) < 2) {
                JSONObject meta;
                synchronized (tagLock) {
                    meta = tagCacheLocked().get(
                            uri.toString() + "|meta142");
                }
                if (meta != null) putCachedMeta(song, meta);
            }
            song.put("tagDone", true);
        } else if (jobs != null) {
            jobs.add(new TagJob(tagGeneration, key,
                    uri.toString(), cacheKey));
        }
        return song;
    }

    /** Muat ulang lagu pilihan tersimpan; true bila ada. */
    private boolean loadPickedSongs(boolean announce) {
        ArrayList<String> saved = pickedSongUris();
        if (saved.isEmpty()) return false;
        final ArrayList<String> uris = saved;
        new Thread(new Runnable() {
            @Override public void run() {
                JSONArray array = new JSONArray();
                ArrayList<TagJob> jobs = new ArrayList<>();
                int unreadable = 0;
                for (String u : uris) {
                    try {
                        Uri uri = Uri.parse(u);
                        array.put(pickedSongJson(uri,
                                describePicked(uri), jobs));
                    } catch (Throwable e) {
                        unreadable++;
                    }
                }
                if (array.length() > 0) {
                    sendSongs(array, announce ? "picked" : "cache", false);
                    enqueueTagJobs(tagGeneration, jobs);
                }
                if (announce) {
                    String msg = array.length() + " lagu pilihan dimuat ♪"
                            + (unreadable > 0 ? ", " + unreadable
                                    + " tidak terbaca" : "");
                    evalJs("window.__nadaScanStatus && "
                            + "window.__nadaScanStatus("
                            + JSONObject.quote(msg) + ")");
                }
            }
        }).start();
        return true;
    }

    private void handlePickedSongs(int resultCode, Intent data) {
        if (resultCode != RESULT_OK) {
            prefs().edit().putString("last_pick_report",
                    "API " + Build.VERSION.SDK_INT
                    + ", dibatalkan pengguna").apply();
            return;
        }
        StringBuilder kind = new StringBuilder();
        final ArrayList<Uri> picked = extractPickedUris(data, kind);
        final String intentKind = kind.toString();
        new Thread(new Runnable() {
            @Override public void run() {
                JSONArray array = new JSONArray();
                ArrayList<TagJob> jobs = new ArrayList<>();
                ArrayList<String> saved = pickedSongUris();
                int accepted = 0, grantOk = 0, grantFail = 0;
                LinkedHashMap<String, Integer> rejected =
                        new LinkedHashMap<>();
                for (Uri uri : picked) {
                    DirEntry d = describePicked(uri);
                    String reason = pickedRejectReason(d.name, d.mime);
                    if (reason != null) {
                        Integer n = rejected.get(reason);
                        rejected.put(reason, n == null ? 1 : n + 1);
                        continue;
                    }
                    try {
                        getContentResolver().takePersistableUriPermission(
                                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        grantOk++;
                    } catch (Throwable e) {
                        // Sebagian pemilih lama tidak memberi izin
                        // persisten: lagu tetap masuk sesi ini, dan
                        // kegagalannya dilaporkan, bukan diam.
                        grantFail++;
                    }
                    try {
                        array.put(pickedSongJson(uri, d, jobs));
                        accepted++;
                        if (!saved.contains(uri.toString())) {
                            saved.add(uri.toString());
                        }
                    } catch (Throwable e) {
                        Integer n = rejected.get("tidak terbaca");
                        rejected.put("tidak terbaca",
                                n == null ? 1 : n + 1);
                    }
                }
                int rejectedTotal = 0;
                StringBuilder reasons = new StringBuilder();
                for (Map.Entry<String, Integer> e : rejected.entrySet()) {
                    rejectedTotal += e.getValue();
                    if (reasons.length() > 0) reasons.append(", ");
                    reasons.append(e.getValue()).append(" ")
                            .append(e.getKey());
                }
                if (accepted > 0) {
                    savePickedSongUris(saved);
                    sendSongs(array, "picked", false);
                    enqueueTagJobs(tagGeneration, jobs);
                }
                String report = "API " + Build.VERSION.SDK_INT
                        + ", jenis " + intentKind
                        + ", dipilih " + picked.size()
                        + ", diterima " + accepted
                        + ", ditolak " + rejectedTotal
                        + (reasons.length() > 0
                                ? " (" + reasons + ")" : "")
                        + ", izin permanen " + grantOk + "/"
                        + (grantOk + grantFail);
                prefs().edit().putString("last_pick_report", report)
                        .apply();
                final String msg;
                if (accepted > 0) {
                    msg = accepted + " lagu ditambahkan ♪"
                            + (rejectedTotal > 0 ? ", " + rejectedTotal
                                    + " dilewati (" + reasons + ")" : "")
                            + (grantFail > 0 ? ". Sebagian izin tidak "
                                    + "permanen, pilih lagi bila hilang "
                                    + "setelah aplikasi ditutup" : "");
                } else if (picked.isEmpty()) {
                    msg = "Tidak ada lagu yang terbaca dari pemilih. "
                            + "Coba lagi dan pilih file lagu di folder "
                            + "Musik ya";
                } else {
                    msg = "0 lagu terbaca dari " + picked.size()
                            + " pilihan (" + reasons + "). Coba pilih "
                            + "file lagu di folder Musik ya";
                }
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        Toast.makeText(MainActivity.this, msg,
                                Toast.LENGTH_LONG).show();
                    }
                });
                evalJs("window.__nadaScanStatus && "
                        + "window.__nadaScanStatus("
                        + JSONObject.quote(msg) + ")");
                if (accepted == 0) {
                    sendFolderError(msg);
                }
            }
        }).start();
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
        if (requestCode == BACKUP_EXPORT_REQUEST) {
            String json = pendingExportJson;
            pendingExportJson = null;
            final String cb = pendingExportCallback == null
                    ? "__nadaBackupExported" : pendingExportCallback;
            if (resultCode != RESULT_OK || data == null
                    || data.getData() == null || json == null) {
                if (resultCode == RESULT_OK) {
                    evalJs("window." + cb + " && window." + cb + "(false)");
                }
                return; // user batal memilih: diam saja
            }
            final Uri uri = data.getData();
            final String payload = json;
            new Thread(new Runnable() {
                @Override public void run() {
                    boolean ok = false;
                    OutputStream out = null;
                    try {
                        out = getContentResolver().openOutputStream(uri, "wt");
                        if (out != null) {
                            out.write(payload.getBytes("UTF-8"));
                            out.flush();
                            ok = true;
                        }
                    } catch (Throwable ignored) {
                        ok = false;
                    } finally {
                        try { if (out != null) out.close(); }
                        catch (Throwable ignored) {}
                    }
                    evalJs("window." + cb + " && window." + cb
                            + "(" + ok + ")");
                }
            }).start();
            return;
        }
        if (requestCode == BACKUP_IMPORT_REQUEST) {
            if (resultCode != RESULT_OK || data == null
                    || data.getData() == null) {
                return; // user batal memilih: diam saja
            }
            final Uri uri = data.getData();
            new Thread(new Runnable() {
                @Override public void run() {
                    String text = null;
                    String error = null;
                    InputStream in = null;
                    try {
                        in = getContentResolver().openInputStream(uri);
                        if (in == null) throw new IOException("no stream");
                        ByteArrayOutputStream buf = new ByteArrayOutputStream();
                        byte[] chunk = new byte[8192];
                        int n;
                        while ((n = in.read(chunk)) != -1) {
                            buf.write(chunk, 0, n);
                            if (buf.size() > 2 * 1024 * 1024) {
                                error = "File terlalu besar, itu bukan "
                                        + "file backup Nada";
                                break;
                            }
                        }
                        if (error == null) text = buf.toString("UTF-8");
                    } catch (Throwable e) {
                        error = "File tidak bisa dibaca, coba file lain ya";
                    } finally {
                        try { if (in != null) in.close(); }
                        catch (Throwable ignored) {}
                    }
                    if (error != null) {
                        evalJs("window.__nadaBackupImportError && "
                                + "window.__nadaBackupImportError("
                                + JSONObject.quote(error) + ")");
                    } else {
                        evalJs("window.__nadaBackupImported && "
                                + "window.__nadaBackupImported("
                                + JSONObject.quote(text == null ? "" : text)
                                + ")");
                    }
                }
            }).start();
            return;
        }
        if (requestCode == FOLDER_REQUEST) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
              try {
                Uri treeUri = data.getData();
                try {
                    // Tulis hanya untuk menyimpan file .lrc atas ketukan
                    // pengguna; bila provider menolak, baca saja cukup.
                    try {
                        getContentResolver().takePersistableUriPermission(
                                treeUri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION
                                        | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                    } catch (Exception writeDenied) {
                        getContentResolver().takePersistableUriPermission(
                                treeUri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    }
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
        if (requestCode == SONG_PICKER_REQUEST) {
            handlePickedSongs(resultCode, data);
            return;
        }
        if (requestCode != FILE_CHOOSER_REQUEST || fileCallback == null) return;
        Uri[] results = null;
        if (resultCode == RESULT_OK && data != null) {
            StringBuilder kind = new StringBuilder();
            List<Uri> uris = extractPickedUris(data, kind);
            for (Uri uri : uris) {
                try {
                    getContentResolver().takePersistableUriPermission(
                            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Throwable ignored) {
                }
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
        try { unregisterReceiver(noisyReceiver); } catch (Throwable ignored) {}
        focusPaused = false;
        abandonAudioFocus();
        tagGeneration++;
        synchronized (tagLock) { tagQueue.clear(); }
        releaseEqualizer();
        if (player != null) { player.release(); player = null; }
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        // v1.48: kembali menutup panel yang terbuka dulu; bila tidak ada
        // panel, minimalkan aplikasi supaya musik tetap berjalan.
        if (webView == null) { moveTaskToBack(true); return; }
        try {
            webView.evaluateJavascript(
                "window.__nadaBack?window.__nadaBack():false",
                new android.webkit.ValueCallback<String>() {
                    @Override public void onReceiveValue(String value) {
                        if (!"true".equals(value)) moveTaskToBack(true);
                    }
                });
        } catch (Throwable t) { moveTaskToBack(true); }
    }
}
