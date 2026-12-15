package id.airis.nada;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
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

    private static final int[] FRAMES = {
            R.drawable.airis_frame1, R.drawable.airis_frame2, R.drawable.airis_frame3};
    private static final String[] STATUS_PLAYING = {
            "♪ Sedang diputar ♪", "♫ Sedang diputar ♫", "♪ Sedang diputar ♫"};

    private String title = "Nada♪";
    private String artist = "Bersama Airis-chan";
    private boolean playing = false;
    private int frame = 0;
    private Bitmap[] frameBitmaps;
    private MediaSession session;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private final Runnable animator = new Runnable() {
        @Override public void run() {
            if (!playing) return;
            frame = (frame + 1) % FRAMES.length;
            notifyNow();
            NadaWidget.updateAll(PlaybackService.this, title, artist, playing, FRAMES[frame]);
            handler.postDelayed(this, 900);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        frameBitmaps = new Bitmap[FRAMES.length];
        for (int i = 0; i < FRAMES.length; i++) {
            frameBitmaps[i] = BitmapFactory.decodeResource(getResources(), FRAMES[i]);
        }
        session = new MediaSession(this, "NadaSession");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { if (!playing) MainActivity.control("toggle"); }
            @Override public void onPause() { if (playing) MainActivity.control("toggle"); }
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
            if (artist == null) artist = "Bersama Airis-chan";
            boolean wasPlaying = playing;
            playing = intent.getBooleanExtra("playing", false);
            updateSession();
            getSharedPreferences("nada", MODE_PRIVATE).edit()
                    .putString("widget_title", title)
                    .putString("widget_artist", artist)
                    .putBoolean("widget_playing", playing)
                    .apply();
            NadaWidget.updateAll(this, title, artist, playing, FRAMES[frame]);
            handler.removeCallbacks(animator);
            if (playing) {
                if (!wasPlaying) frame = 0;
                handler.postDelayed(animator, 900);
            }
        }
        startForeground(NOTIFICATION_ID, buildNotification());
        return START_STICKY;
    }

    private void stopEverything() {
        handler.removeCallbacks(animator);
        if (session != null) {
            session.setActive(false);
            session.release();
        }
        stopForeground(true);
        stopSelf();
        Process.killProcess(Process.myPid());
    }

    private void updateSession() {
        if (session == null) return;
        session.setMetadata(new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, "Nada♪")
                .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, frameBitmaps[0])
                .build());
        session.setPlaybackState(new PlaybackState.Builder()
                .setState(playing ? PlaybackState.STATE_PLAYING
                        : PlaybackState.STATE_PAUSED, 0, playing ? 1f : 0f)
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_SKIP_TO_NEXT
                        | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                        | PlaybackState.ACTION_STOP)
                .build());
    }

    private void notifyNow() {
        NotificationManager manager =
                (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) manager.notify(NOTIFICATION_ID, buildNotification());
    }

    private RemoteViews buildRemoteViews() {
        RemoteViews views = new RemoteViews(getPackageName(),
                R.layout.notification_playback);
        views.setImageViewResource(R.id.notif_airis, FRAMES[frame]);
        views.setTextViewText(R.id.notif_title, title);
        views.setTextViewText(R.id.notif_artist, artist);
        views.setTextViewText(R.id.notif_status,
                playing ? STATUS_PLAYING[frame] : "⏸ Jeda — tap untuk membuka");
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
            channel.setDescription("Animasi Airis-chan dan kendali musik");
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
        return builder
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setLargeIcon(frameBitmaps[frame])
                .setContentTitle(title)
                .setContentText(artist)
                .setSubText(playing ? STATUS_PLAYING[frame] : "⏸ Jeda")
                .setCustomContentView(buildRemoteViews())
                .setCustomBigContentView(buildRemoteViews())
                .setStyle(new Notification.DecoratedCustomViewStyle())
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
    public IBinder onBind(Intent intent) {
        return null;
    }
}
