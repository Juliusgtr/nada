package id.airis.nada;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.widget.RemoteViews;

/** Widget layar utama: Airis-chan animasi + kendali musik. */
public class NadaWidget extends AppWidgetProvider {

    public static final String ACTION_WIDGET_TOGGLE = "id.airis.nada.WIDGET_TOGGLE";
    public static final String ACTION_WIDGET_NEXT = "id.airis.nada.WIDGET_NEXT";
    public static final String ACTION_WIDGET_PREV = "id.airis.nada.WIDGET_PREV";

    @Override
    public void onUpdate(Context context, AppWidgetManager manager, int[] ids) {
        SharedPreferences prefs =
                context.getSharedPreferences("nada", Context.MODE_PRIVATE);
        updateAll(context,
                prefs.getString("widget_title", "Nada♪"),
                prefs.getString("widget_artist", "Bersama Airis-chan"),
                prefs.getBoolean("widget_playing", false),
                R.drawable.airis_frame1);
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        super.onReceive(context, intent);
        String action = intent.getAction();
        if (ACTION_WIDGET_TOGGLE.equals(action)) {
            MainActivity.control("toggle");
        } else if (ACTION_WIDGET_NEXT.equals(action)) {
            MainActivity.control("next");
        } else if (ACTION_WIDGET_PREV.equals(action)) {
            MainActivity.control("prev");
        }
    }

    public static void updateAll(Context context, String title, String artist,
            boolean playing, int frameRes) {
        AppWidgetManager manager = AppWidgetManager.getInstance(context);
        int[] ids = manager.getAppWidgetIds(
                new ComponentName(context, NadaWidget.class));
        if (ids.length == 0) return;

        RemoteViews views = new RemoteViews(context.getPackageName(),
                R.layout.widget_airis);
        views.setImageViewResource(R.id.widget_airis, frameRes);
        views.setTextViewText(R.id.widget_title, title);
        views.setTextViewText(R.id.widget_artist, artist);
        views.setImageViewResource(R.id.widget_play, playing
                ? android.R.drawable.ic_media_pause
                : android.R.drawable.ic_media_play);

        Intent open = new Intent(context, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        views.setOnClickPendingIntent(R.id.widget_root,
                PendingIntent.getActivity(context, 10, open,
                        PendingIntent.FLAG_UPDATE_CURRENT
                                | PendingIntent.FLAG_IMMUTABLE));
        views.setOnClickPendingIntent(R.id.widget_prev,
                broadcast(context, ACTION_WIDGET_PREV, 11));
        views.setOnClickPendingIntent(R.id.widget_play,
                broadcast(context, ACTION_WIDGET_TOGGLE, 12));
        views.setOnClickPendingIntent(R.id.widget_next,
                broadcast(context, ACTION_WIDGET_NEXT, 13));

        manager.updateAppWidget(ids, views);
    }

    private static PendingIntent broadcast(Context context, String action, int code) {
        Intent intent = new Intent(context, NadaWidget.class);
        intent.setAction(action);
        return PendingIntent.getBroadcast(context, code, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
}
