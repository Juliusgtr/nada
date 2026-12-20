package id.airis.nada;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.os.PowerManager;
import android.os.Process;
import android.widget.RemoteViews;

/**
 * Notifikasi pemutaran dengan animasi Airis-chan (3 frame bergantian saat
 * musik diputar), judul lagu, dan tombol kendali. Sekaligus menjaga musik
 * tetap berjalan di latar belakang.
 */
public class PlaybackService extends Service {

    private static final String CHANNEL_ID = "nada_playback";
    private static final int NOTIFICATION_ID = 42;
    public static final String ACTION_STOP = "id.airis.nada.STOP";
    public static final String ACTION_UPDATE = "id.airis.nada.UPDATE";
    public static final String ACTION_TOGGLE = "id.airis.nada.TOGGLE";
    public static final String ACTION_NEXT = "id.airis.nada.NEXT";
    public static final String ACTION_PREV = "id.airis.nada.PREV";

    private static final int[] FRAMES_AIRIS = {
            R.drawable.airis_frame1, R.drawable.airis_frame2, R.drawable.airis_frame3};
    private static final int[] FRAMES_DEVIL = {
            R.drawable.devil_frame1, R.drawable.devil_frame2, R.drawable.devil_frame3};
    private static final String[] STATUS_PLAYING = {
            "♪ Sedang diputar ♪", "♫ Sedang diputar ♫", "♪ Sedang diputar ♫"};

    private String title = "Nada♪";
    private String artist = "Bersama Airis-chan";
    private String album = "Nada♪";
    private boolean playing = false;
    private long durationMs = 0;
    private long positionMs = 0;
    private long positionUpdatedAt = 0;
    private float playbackSpeed = 1f;
    private int frame = 0;
    private Bitmap[] airisBitmaps;
    private Bitmap[] devilBitmaps;
    private MediaSession session;
    private final Handler handler = new Handler(Looper.getMainLooper());

    // v1.49 hemat: animator hanya mengganti frame notifikasi/widget.
    // updateSession (metadata+bitmap) hanya saat status berubah lewat
    // ACTION_UPDATE/seek, dan animasi berhenti total saat layar mati.
    private final Runnable animator = new Runnable() {
        @Override public void run() {
            if (!playing || !screenOn()) return;
            frame = (frame + 1) % frames().length;
            notifyNow();
            NadaWidget.updateAll(PlaybackService.this, title, artist, playing, frames()[frame]);
            handler.postDelayed(this, 900);
        }
    };

    private boolean screenOn() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            return pm == null || pm.isInteractive();
        } catch (Throwable e) {
            return true;
        }
    }

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                handler.removeCallbacks(animator);
            } else if (Intent.ACTION_SCREEN_ON.equals(intent.getAction())) {
                if (playing) {
                    notifyNow();
                    NadaWidget.updateAll(PlaybackService.this, title, artist,
                            playing, frames()[frame]);
                    handler.removeCallbacks(animator);
                    handler.postDelayed(animator, 900);
                }
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        // Decode frame tema aktif saja (3 bitmap, bukan 6).
        bitmaps();
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            registerReceiver(screenReceiver, filter);
        } catch (Throwable ignored) {}
        session = new MediaSession(this, "NadaSession");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { if (!playing) MainActivity.control("toggle"); }
            @Override public void onPause() { if (playing) MainActivity.control("toggle"); }
            @Override public void onSeekTo(long pos) {
                positionMs = Math.max(0, pos);
                positionUpdatedAt = SystemClock.elapsedRealtime();
                updateSession();
                MainActivity.controlSeek(pos);
            }
            @Override public void onSkipToNext() { MainActivity.control("next"); }
            @Override public void onSkipToPrevious() { MainActivity.control("prev"); }
            @Override public void onStop() { stopEverything(); }
        });
        session.setActive(true);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP.equals(action)) {
            stopEverything();
            return START_NOT_STICKY;
        }
        if (ACTION_TOGGLE.equals(action)) {
            MainActivity.control("toggle");
        } else if (ACTION_NEXT.equals(action)) {
            MainActivity.control("next");
        } else if (ACTION_PREV.equals(action)) {
            MainActivity.control("prev");
        } else if (ACTION_UPDATE.equals(action)) {
            title = intent.getStringExtra("title");
            artist = intent.getStringExtra("artist");
            if (title == null) title = "Nada♪";
            if (artist == null) artist = isDevil() ? "Bersama Black Devil"
                    : isCover() ? "Bersama Cover Vibes" : "Bersama Airis-chan";
            boolean wasPlaying = playing;
            playing = intent.getBooleanExtra("playing", false);
            album = intent.getStringExtra("album");
            if (album == null || album.trim().isEmpty()) album = "Nada♪";
            durationMs = Math.max(0, intent.getIntExtra("durationMs", 0));
            positionMs = Math.max(0, intent.getIntExtra("positionMs", 0));
            if (durationMs > 0) positionMs = Math.min(positionMs, durationMs);
            positionUpdatedAt = SystemClock.elapsedRealtime();
            double speed = intent.getDoubleExtra("speed", 1.0);
            playbackSpeed = (speed >= 0.5 && speed <= 2.0) ? (float) speed : 1f;
            if (session != null) session.setActive(true);
            updateSession();
            getSharedPreferences("nada", MODE_PRIVATE).edit()
                    .putString("widget_title", title)
                    .putString("widget_artist", artist)
                    .putBoolean("widget_playing", playing)
                    .apply();
            NadaWidget.updateAll(this, title, artist, playing, frames()[frame]);
            handler.removeCallbacks(animator);
            if (playing && screenOn()) {
                if (!wasPlaying) frame = 0;
                handler.postDelayed(animator, 900);
            }
        }
        startForeground(NOTIFICATION_ID, buildNotification());
        return START_STICKY;
    }

    private void stopEverything() {
        // Posisi terakhir tersimpan sinkron sebelum proses dimatikan.
        MainActivity.savePositionBeforeStop();
        handler.removeCallbacks(animator);
        if (session != null) {
            session.setActive(false);
            session.release();
        }
        stopForeground(true);
        stopSelf();
        Process.killProcess(Process.myPid());
    }

    private long currentPositionMs() {
        long pos = positionMs;
        if (playing && positionUpdatedAt > 0) {
            long elapsed = SystemClock.elapsedRealtime() - positionUpdatedAt;
            if (elapsed > 0) pos += Math.round(elapsed * playbackSpeed);
        }
        if (durationMs > 0) pos = Math.min(pos, durationMs);
        return Math.max(0, pos);
    }

    private void updateSession() {
        if (session == null) return;
        Bitmap art = coverArt() != null ? coverArt() : bitmaps()[0];
        session.setMetadata(new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, album)
                .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, artist)
                .putString(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION, album)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs)
                .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art)
                .putBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON, art)
                .build());
        session.setPlaybackState(new PlaybackState.Builder()
                .setState(playing ? PlaybackState.STATE_PLAYING
                        : PlaybackState.STATE_PAUSED,
                        currentPositionMs(), playing ? playbackSpeed : 0f,
                        SystemClock.elapsedRealtime())
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE
                        | PlaybackState.ACTION_SKIP_TO_NEXT
                        | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                        | PlaybackState.ACTION_SEEK_TO
                        | PlaybackState.ACTION_STOP)
                .build());
    }

    private void notifyNow() {
        NotificationManager manager =
                (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) manager.notify(NOTIFICATION_ID, buildNotification());
    }

    private boolean isDevil() {
        return "devil".equals(getSharedPreferences("nada", MODE_PRIVATE)
                .getString("skin", "airis"));
    }

    private boolean isCover() {
        return "cover".equals(getSharedPreferences("nada", MODE_PRIVATE)
                .getString("skin", "airis"));
    }

    // Album art cover lagu (tema Cover Vibes), null bila tidak ada.
    private Bitmap coverArt() {
        return isCover() ? MainActivity.coverBitmap() : null;
    }

    private int[] frames() {
        return isDevil() ? FRAMES_DEVIL : FRAMES_AIRIS;
    }

    private Bitmap[] bitmaps() {
        // Lazy per tema: tema lain baru didecode bila pengguna berganti.
        if (isDevil()) {
            if (devilBitmaps == null) {
                devilBitmaps = new Bitmap[FRAMES_DEVIL.length];
                for (int i = 0; i < FRAMES_DEVIL.length; i++) {
                    devilBitmaps[i] = BitmapFactory.decodeResource(
                            getResources(), FRAMES_DEVIL[i]);
                }
            }
            return devilBitmaps;
        }
        if (airisBitmaps == null) {
            airisBitmaps = new Bitmap[FRAMES_AIRIS.length];
            for (int i = 0; i < FRAMES_AIRIS.length; i++) {
                airisBitmaps[i] = BitmapFactory.decodeResource(
                        getResources(), FRAMES_AIRIS[i]);
            }
        }
        return airisBitmaps;
    }

    private RemoteViews buildRemoteViews() {
        RemoteViews views = new RemoteViews(getPackageName(),
                R.layout.notification_playback);
        boolean devil = isDevil();
        views.setInt(R.id.notif_root, "setBackgroundResource",
                devil ? R.drawable.notification_bg_devil
                        : R.drawable.notification_bg);
        views.setTextColor(R.id.notif_title, devil ? 0xFFF5F0F0 : 0xFF3D2C3A);
        views.setTextColor(R.id.notif_artist, devil ? 0xFFB8A6AB : 0xFFA07D94);
        views.setTextColor(R.id.notif_status, devil ? 0xFFF87171 : 0xFFFF5FA2);
        if (coverArt() != null) {
            views.setImageViewBitmap(R.id.notif_airis, coverArt());
        } else {
            views.setImageViewResource(R.id.notif_airis, frames()[frame]);
        }
        views.setTextViewText(R.id.notif_title, title);
        views.setTextViewText(R.id.notif_artist, artist);
        views.setTextViewText(R.id.notif_status, playing
                ? (devil ? "🦇 Sedang diputar 🦇"
                        : isCover() ? "💿 Sedang diputar 💿"
                        : STATUS_PLAYING[frame])
                : "⏸ Jeda — tap untuk membuka");
        return views;
    }

    private PendingIntent serviceIntent(String action, int requestCode) {
        Intent intent = new Intent(this, PlaybackService.class);
        intent.setAction(action);
        return PendingIntent.getService(this, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification buildNotification() {
        NotificationManager manager =
                (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && manager != null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "Pemutaran musik",
                    NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("Animasi maskot dan kendali musik");
            manager.createNotificationChannel(channel);
        }

        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPending = PendingIntent.getActivity(
                this, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        // Tanpa setLargeIcon: logo kanan dobel hilang; maskot/cover kiri
        // tetap dari RemoteViews bertema. DecoratedMediaCustomViewStyle
        // adalah gaya media resmi Android untuk custom view + actions:
        // compact view menampilkan Sebelumnya/Jeda/Berikutnya, dan token
        // MediaSession menghubungkan layar kunci/panel media sistem.
        Notification.DecoratedMediaCustomViewStyle mediaStyle =
                new Notification.DecoratedMediaCustomViewStyle();
        mediaStyle.setShowActionsInCompactView(0, 1, 2);
        if (session != null) mediaStyle.setMediaSession(session.getSessionToken());
        return builder
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(title)
                .setContentText(artist)
                .setSubText(playing ? STATUS_PLAYING[frame] : "⏸ Jeda")
                .setCustomContentView(buildRemoteViews())
                .setCustomBigContentView(buildRemoteViews())
                .setStyle(mediaStyle)
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setColor(isDevil() ? 0xFFDC2626 : 0xFFFF5FA2)
                .setContentIntent(openPending)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(android.R.drawable.ic_media_previous, "Sebelumnya",
                        serviceIntent(ACTION_PREV, 1))
                .addAction(playing ? android.R.drawable.ic_media_pause
                                : android.R.drawable.ic_media_play,
                        playing ? "Jeda" : "Putar",
                        serviceIntent(ACTION_TOGGLE, 2))
                .addAction(android.R.drawable.ic_media_next, "Berikutnya",
                        serviceIntent(ACTION_NEXT, 3))
                .addAction(android.R.drawable.ic_menu_close_clear_cancel,
                        "Tutup", serviceIntent(ACTION_STOP, 4))
                .build();
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(animator);
        try { unregisterReceiver(screenReceiver); } catch (Throwable ignored) {}
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
