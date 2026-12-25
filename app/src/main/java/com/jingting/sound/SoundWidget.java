package com.jingting.sound;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.widget.RemoteViews;

import org.json.JSONObject;

/** 桌面小组件：4 个常用声音一键直达 + 停止，无需打开 App；已删除/改名的声音会同步反映。 */
public class SoundWidget extends AppWidgetProvider {
    private static final String[] IDS = {"campfire", "rain-window", "river", "waves"};
    private static final String[] NAMES = {"篝火", "雨声", "溪流", "海浪"};

    @Override
    public void onUpdate(Context context, AppWidgetManager mgr, int[] appWidgetIds) {
        SharedPreferences sp = context.getSharedPreferences(PlayService.PREF, Context.MODE_PRIVATE);
        JSONObject meta = new JSONObject();
        try { meta = new JSONObject(sp.getString("meta", "{}")); } catch (Exception ignored) {}
        for (int widgetId : appWidgetIds) {
            RemoteViews rv = new RemoteViews(context.getPackageName(), R.layout.widget_layout);
            int[] btnIds = {R.id.w1, R.id.w2, R.id.w3, R.id.w4};
            for (int k = 0; k < IDS.length; k++) {
                JSONObject ov = meta.optJSONObject(IDS[k]);
                boolean deleted = ov != null && ov.optBoolean("deleted", false);
                String label = NAMES[k];
                if (ov != null && ov.has("name") && !ov.optString("name").isEmpty()) label = ov.optString("name");
                if (label.length() > 4) label = label.substring(0, 4);
                rv.setTextViewText(btnIds[k], deleted ? "已删除" : label);
                if (deleted) {
                    rv.setOnClickPendingIntent(btnIds[k], null);
                } else {
                    Intent i = new Intent(context, PlayService.class);
                    i.setAction(PlayService.ACTION_PLAY);
                    i.putExtra(PlayService.EXTRA_ID, IDS[k]);
                    int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
                    PendingIntent pi = android.os.Build.VERSION.SDK_INT >= 26
                            ? PendingIntent.getForegroundService(context, k + 10, i, flags)
                            : PendingIntent.getService(context, k + 10, i, flags);
                    rv.setOnClickPendingIntent(btnIds[k], pi);
                }
            }
            Intent stop = new Intent(context, PlayService.class);
            stop.setAction(PlayService.ACTION_STOP);
            PendingIntent spi = PendingIntent.getService(context, 99, stop,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            rv.setOnClickPendingIntent(R.id.wstop, spi);
            mgr.updateAppWidget(widgetId, rv);
        }
        super.onUpdate(context, mgr, appWidgetIds);
    }
}
