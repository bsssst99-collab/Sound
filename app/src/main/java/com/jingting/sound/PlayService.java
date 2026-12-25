package com.jingting.sound;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Sound · 音频内核
 * - 双 MediaPlayer 等功率交叉淡化（crossfade）：淡出与淡入同时进行，听不出接缝
 * - 每轨独立音量（未播放时也落盘）
 * - 默认 30 分钟定时，结束前 30 秒全局渐弱；暂停/继续只消耗实际播放过的时间
 * - MediaSession + MediaStyle 前台通知：系统状态栏/锁屏媒体卡片可见（与音乐 App 同一入口）
 * - AudioFocus：来电/其它媒体抢占时自动暂停，结束后恢复
 * - 支持 assets 内置音频与用户自定义导入音频
 */
public class PlayService extends Service {
    public static final String ACTION_PLAY = "com.jingting.sound.PLAY";
    public static final String ACTION_STOP = "com.jingting.sound.STOP";
    public static final String ACTION_VOLUME = "com.jingting.sound.VOLUME";
    public static final String ACTION_PAUSE = "com.jingting.sound.PAUSE";
    public static final String ACTION_TIMER = "com.jingting.sound.TIMER";
    public static final String ACTION_STATE = "com.jingting.sound.STATE";
    public static final String ACTION_META = "com.jingting.sound.META";

    public static final String EXTRA_ID = "id";
    public static final String EXTRA_VOLUME = "volume";
    public static final String EXTRA_MINUTES = "minutes";
    public static final String EXTRA_ADD = "add";

    public static final String PREF = "jingting_pref";
    private static final String CHANNEL = "jingting_play";
    private static final int NOTIFY_ID = 1001;
    private static final long FADE_MS = 30000L;
    private static final long TICK_MS = 50L;
    private static final long CROSS_MAX = 3800L;
    private static final long CROSS_MIN = 900L;
    /** 单击停止后短暂保留播放器：双击翻转时可在窗口内从原位置无缝恢复 */
    private static final long STOP_BUFFER_MS = 520L;

    private static final Map<String, String> DEFAULT_NAMES = new HashMap<>();
    static {
        DEFAULT_NAMES.put("wind", "风声");
        DEFAULT_NAMES.put("waves", "海浪");
        DEFAULT_NAMES.put("rain-window", "雨声");
        DEFAULT_NAMES.put("campfire", "篝火");
        DEFAULT_NAMES.put("thunder", "雷声");
        DEFAULT_NAMES.put("river", "溪流");
        DEFAULT_NAMES.put("waterfall", "瀑布");
        DEFAULT_NAMES.put("brown-noise", "布朗噪音");
        DEFAULT_NAMES.put("my_pink", "轻柔粉噪");
    }

    /** UI 状态回调（由 MainActivity 注册） */
    public interface StateCallback { void onState(String json); }
    private static StateCallback callback;
    public static void setCallback(StateCallback cb) { callback = cb; }

    private final Map<String, Track> tracks = new LinkedHashMap<>();
    private final Map<String, Recent> recentStopped = new LinkedHashMap<>();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wakeLock;
    private SharedPreferences sp;
    private MediaSession mediaSession;
    private AudioManager audioManager;
    private AudioFocusRequest afRequest;
    private boolean focusPaused = false;

    private boolean paused = false;
    private int timerMinutes = 30;
    private long timerEnd = 0;
    private long pausedRemainMs = 0;
    private float globalFade = 1f;
    private String lastError = null;
    private boolean ticking = false;

    class Track {
        String id;
        float volume = 0.7f;
        MediaPlayer main;
        MediaPlayer sub;
        long duration = 0;
        boolean crossing = false;
        long crossStart = 0;
        long crossDur = CROSS_MAX;
        long pausedAt = 0;
        boolean paused = false;
        int gen = 0;

        Track(String id, float volume) { this.id = id; this.volume = volume; }
    }

    class Recent {
        Track t;
        Runnable releaser;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sp = getSharedPreferences(PREF, MODE_PRIVATE);
        createChannel();
        timerMinutes = sp.getInt("timer", 30);
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jingting:play");
        wakeLock.setReferenceCounted(false);
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        setupMediaSession();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel c = new NotificationChannel(CHANNEL, "背景音播放", NotificationManager.IMPORTANCE_LOW);
            c.setDescription("白噪音后台播放");
            c.setShowBadge(false);
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).createNotificationChannel(c);
        }
    }

    private void setupMediaSession() {
        try {
            mediaSession = new MediaSession(this, "Sound");
            // 兼容 API 24/25：声明处理媒体键与播放控制；26+ 系统默认
            mediaSession.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
            mediaSession.setCallback(new MediaSession.Callback() {
                @Override public void onPlay() {
                    focusPaused = false;
                    if (!tracks.isEmpty() && paused) togglePause();
                }
                @Override public void onPause() {
                    focusPaused = false;
                    if (!tracks.isEmpty() && !paused) togglePause();
                }
                @Override public void onStop() { stopAll(); }
            });
        } catch (Exception ignored) {}
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            // 系统回收进程后按 START_STICKY 重建：尝试续播被中断的那条声音
            boolean ok = restoreAfterKill();
            if (!ok) { stopSelf(); return START_NOT_STICKY; }
            return START_STICKY;
        }
        String act = intent.getAction();
        if (act == null) { stopSelf(); return START_NOT_STICKY; }

        if (ACTION_PLAY.equals(act)) {
            String id = intent.getStringExtra(EXTRA_ID);
            float vol = intent.getFloatExtra(EXTRA_VOLUME, -1f);
            if (id == null || isDeleted(id)) {
                lastError = id;
                quickStop();
                notifyState(true);
                return START_NOT_STICKY;
            }
            paused = false;
            pausedRemainMs = 0;
            timerEnd = 0;          // 点新声音：重新计一轮默认定时
            globalFade = 1f;
            lastError = null;
            dropRecentExcept(id);  // 保留同 id 的短暂缓冲（双击回滚），其余释放
            stopAllPlayers();
            playTrack(id, vol);
            try { startForeground(NOTIFY_ID, buildNotification()); } catch (Exception ignored) {}
            updateNowPlaying();
        } else if (ACTION_STOP.equals(act)) {
            String id = intent.getStringExtra(EXTRA_ID);
            if (id != null && !id.isEmpty()) stopTrack(id); else stopAll();
        } else if (ACTION_VOLUME.equals(act)) {
            String id = intent.getStringExtra(EXTRA_ID);
            float vol = intent.getFloatExtra(EXTRA_VOLUME, -1f);
            if (id != null && vol >= 0) setTrackVolume(id, vol);
        } else if (ACTION_PAUSE.equals(act)) {
            focusPaused = false;   // 用户主动暂停/继续后，不再由焦点恢复自动续播
            togglePause();
        } else if (ACTION_TIMER.equals(act)) {
            timerMinutes = intent.getIntExtra(EXTRA_MINUTES, 30);
            sp.edit().putInt("timer", timerMinutes).apply();
            resetTimer();
            updateNotification();
        } else if (ACTION_META.equals(act)) {
            updateNowPlaying();
        } else if (ACTION_STATE.equals(act)) {
            if (tracks.isEmpty() && recentStopped.isEmpty()) clearSaved();
            notifyState(true);
            if (tracks.isEmpty() && recentStopped.isEmpty()) { stopSelf(); return START_NOT_STICKY; }
            return START_STICKY;
        }

        if (tracks.isEmpty() && recentStopped.isEmpty()) {
            stopForeground(true);
            stopSelf();
            notifyState(true);
            return START_NOT_STICKY;
        }
        notifyState(true);
        return START_STICKY;
    }

    /** 被 startForegroundService 拉起却立即失败时：先合规前台化再立刻退出，避免 ANR 与残留通知 */
    private void quickStop() {
        try { startForeground(NOTIFY_ID, buildNotification()); } catch (Exception ignored) {}
        stopForeground(true);
        stopSelf();
    }

    /* ---------- 进程被杀后的续播 ---------- */

    private boolean restoreAfterKill() {
        try {
            String id = sp.getString("last_id", null);
            if (id == null || isDeleted(id)) { clearSaved(); return false; }
            if (sp.getBoolean("last_paused", false)) { clearSaved(); return false; }
            long te = sp.getLong("last_timer_end", 0);
            long now = System.currentTimeMillis();
            if (te > 0 && te <= now) { clearSaved(); return false; }
            paused = false;
            pausedRemainMs = 0;
            timerEnd = te;
            globalFade = 1f;
            lastError = null;
            stopAllPlayers();
            playTrack(id, -1f);
            try { startForeground(NOTIFY_ID, buildNotification()); } catch (Exception ignored) {}
            updateNowPlaying();
            notifyState(true);
            return !tracks.isEmpty();
        } catch (Exception e) { return false; }
    }

    /* ---------- 交叉淡化核心 ---------- */

    private MediaPlayer createPlayer(Track t) throws Exception { return createPlayer(t, true); }

    private MediaPlayer createPlayer(Track t, boolean doPrepare) throws Exception {
        MediaPlayer mp = new MediaPlayer();
        String path = resolvePath(t.id);
        if (path.startsWith("asset:")) {
            android.content.res.AssetFileDescriptor afd = getAssets().openFd(path.substring(6));
            mp.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
            afd.close();
        } else {
            mp.setDataSource(path);
        }
        mp.setLooping(false);
        mp.setVolume(0f, 0f);
        if (doPrepare) mp.prepare();
        return mp;
    }

    private void playAsync(Track t, final int gen) {
        try {
            final MediaPlayer mp = createPlayer(t, false);
            mp.setOnPreparedListener(p -> {
                if (t.gen != gen || tracks.get(t.id) != t) { releaseQuiet(p); return; }
                try {
                    t.duration = p.getDuration();
                    t.crossDur = Math.max(CROSS_MIN, Math.min(CROSS_MAX, t.duration / 3));
                    p.setVolume(paused ? 0f : t.volume, paused ? 0f : t.volume);
                    p.start();
                    if (paused) { p.pause(); t.paused = true; }
                    t.main = p;
                    t.crossing = false;
                    if (timerEnd == 0 && timerMinutes > 0) resetTimer();
                    acquireLock();
                    requestFocus();
                    updateNowPlaying();
                    notifyState(true);
                } catch (Exception e) { releaseQuiet(p); failTrack(t); }
            });
            mp.prepareAsync();
        } catch (Exception e) { failTrack(t); }
    }

    /** 播放准备失败：清掉空壳轨道并通知前端（不再出现“显示播放中却没声音”） */
    private void failTrack(Track t) {
        if (t == null) return;
        if (tracks.get(t.id) == t) tracks.remove(t.id);
        releaseQuiet(t.main); releaseQuiet(t.sub);
        t.main = null; t.sub = null; t.crossing = false;
        lastError = t.id;
        notifyState(true);
        if (tracks.isEmpty() && recentStopped.isEmpty()) {
            paused = false; pausedRemainMs = 0; timerEnd = 0; globalFade = 1f;
            clearSaved();
            if (mediaSession != null) {
                try { setSessionState(); mediaSession.setActive(false); } catch (Exception ignored) {}
            }
            abandonFocus(); releaseLock();
            stopForeground(true);
            stopSelf();
        }
    }

    private boolean isDeleted(String id) {
        try {
            String meta = sp.getString("meta", "{}");
            JSONObject ov = new JSONObject(meta).optJSONObject(id);
            return ov != null && ov.optBoolean("deleted", false);
        } catch (Exception ignored) { return false; }
    }

    private String resolvePath(String id) {
        try {
            String meta = sp.getString("meta", "{}");
            JSONObject ov = new JSONObject(meta).optJSONObject(id);
            if (ov != null && ov.has("audio")) {
                String a = ov.getString("audio");
                if (a.startsWith("custom:")) {
                    File f = new File(getFilesDir(), "custom/" + a.substring(7));
                    if (f.exists()) return f.getAbsolutePath();
                } else if (a.startsWith("asset:")) {
                    return a;
                }
            }
        } catch (Exception ignored) {}
        if (id.startsWith("custom:")) {
            File f = new File(getFilesDir(), "custom/" + id.substring(7));
            return f.getAbsolutePath();
        }
        return "asset:audio/" + id + ".mp3";
    }

    private void playTrack(String id, float vol) {
        // 1) 刚被 stop 的同一首还在缓冲窗口内：从暂停处继续（双击翻转不拔音、不重头）
        Track rec = takeRecent(id);
        if (rec != null && rec.main != null && rec.sub == null) {
            try {
                Track t = rec;
                if (vol >= 0) t.volume = vol;
                else if (t.volume <= 0) t.volume = sp.getFloat("v_" + id, 0.7f);
                tracks.put(id, t);
                saveVolume(id, t.volume);
                t.paused = false;
                float g = Math.min(1f, Math.max(0f, t.volume)) * globalFade;
                t.main.setVolume(g, g);
                if (!t.main.isPlaying()) t.main.start();
                if (timerEnd == 0 && timerMinutes > 0) resetTimer();
                acquireLock();
                requestFocus();
                startTicking();
                notifyState(true);
                return;
            } catch (Exception e) { releaseQuiet(rec.main); }
        }
        if (rec != null) releaseQuiet(rec.main);

        Track t = tracks.get(id);
        if (t == null) {
            t = new Track(id, 0.7f);
        } else {
            releaseQuiet(t.main); releaseQuiet(t.sub);
            t.main = null; t.sub = null; t.crossing = false;
        }
        t.gen++;
        if (vol >= 0) t.volume = vol;
        else t.volume = sp.getFloat("v_" + id, 0.7f);
        tracks.put(id, t);
        saveVolume(id, t.volume);
        startTicking();
        playAsync(t, t.gen);
    }

    private void setTrackVolume(String id, float vol) {
        float v = Math.max(0f, Math.min(1f, vol));
        saveVolume(id, v);                 // 未播放也保存：重进不再回到 0.7
        Track t = tracks.get(id);
        if (t == null) return;
        if (Math.abs(t.volume - v) < 0.001f) return;
        t.volume = v;
        notifyState(true);
    }

    private void saveVolume(String id, float vol) {
        sp.edit().putFloat("v_" + id, vol).apply();
    }

    private void startTicking() {
        if (ticking) return;
        ticking = true;
        handler.removeCallbacks(tick);
        handler.post(tick);
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            ticking = true;
            long now = System.currentTimeMillis();
            if (timerEnd > 0 && !paused) {
                long left = timerEnd - now;
                if (left <= 0) { stopAll(); return; }
                globalFade = left <= FADE_MS ? Math.max(0f, left / (float) FADE_MS) : 1f;
            } else {
                globalFade = 1f;
            }

            for (Track t : new ArrayList<>(tracks.values())) {
                if (t.paused || t.main == null) continue;
                try {
                    if (t.crossing && t.sub != null) {
                        float p = Math.min(1f, (now - t.crossStart) / (float) t.crossDur);
                        // 等功率交叉淡化：cos² + sin² = 1
                        double angle = p * Math.PI / 2;
                        float gOut = (float) Math.cos(angle) * t.volume * globalFade;
                        float gIn  = (float) Math.sin(angle) * t.volume * globalFade;
                        t.main.setVolume(gOut, gOut);
                        t.sub.setVolume(gIn, gIn);
                        if (p >= 1f) {
                            releaseQuiet(t.main);
                            t.main = t.sub;
                            t.sub = null;
                            t.crossing = false;
                        }
                    } else {
                        float g = t.volume * globalFade;
                        t.main.setVolume(g, g);
                        if (t.duration > 0 && t.main.getCurrentPosition() >= t.duration - t.crossDur) {
                            MediaPlayer sub = createPlayer(t);
                            sub.setVolume(0f, 0f);
                            sub.start();
                            t.sub = sub;
                            t.crossStart = now;
                            t.crossing = true;
                        }
                    }
                } catch (Exception ignored) {}
            }
            if (!tracks.isEmpty() || !recentStopped.isEmpty()) {
                handler.postDelayed(this, TICK_MS);
            } else {
                ticking = false;
            }
        }
    };

    /* ---------- 停止 / 短暂缓冲（双击期间无缝恢复） ---------- */

    private void stopTrack(String id) {
        Track t = tracks.remove(id);
        if (t != null) bufferStop(t);
        if (tracks.isEmpty()) { paused = false; pausedRemainMs = 0; }
        if (tracks.isEmpty() && recentStopped.isEmpty()) finishIdle();
    }

    private void bufferStop(Track t) {
        if (t == null) return;
        if (t.crossing || t.sub != null || t.main == null) {
            releaseQuiet(t.main); releaseQuiet(t.sub);
            t.main = null; t.sub = null; t.crossing = false;
            return;
        }
        try { if (t.main.isPlaying()) t.main.pause(); } catch (Exception ignored) {}
        final String id = t.id;
        final Track tt = t;
        Recent old = recentStopped.remove(id);
        if (old != null) { handler.removeCallbacks(old.releaser); releaseQuiet(old.t.main); }
        Recent r = new Recent();
        r.t = t;
        r.releaser = new Runnable() {
            @Override public void run() {
                Recent cur = recentStopped.get(id);
                if (cur != null && cur.t == tt) { recentStopped.remove(id); releaseQuiet(tt.main); }
                if (tracks.isEmpty() && recentStopped.isEmpty()) finishIdle();
            }
        };
        recentStopped.put(id, r);
        handler.postDelayed(r.releaser, STOP_BUFFER_MS);
    }

    private Track takeRecent(String id) {
        Recent r = recentStopped.remove(id);
        if (r == null) return null;
        handler.removeCallbacks(r.releaser);
        return r.t;
    }

    private void dropRecentExcept(String id) {
        for (String k : new ArrayList<>(recentStopped.keySet())) {
            if (id != null && k.equals(id)) continue;
            Recent r = recentStopped.remove(k);
            if (r != null) { handler.removeCallbacks(r.releaser); releaseQuiet(r.t.main); }
        }
    }

    private void releaseAllRecent() {
        for (Recent r : recentStopped.values()) {
            handler.removeCallbacks(r.releaser);
            releaseQuiet(r.t.main);
        }
        recentStopped.clear();
    }

    private void stopAllPlayers() {
        for (Track t : tracks.values()) { releaseQuiet(t.main); releaseQuiet(t.sub); }
        tracks.clear();
        globalFade = 1f;
    }

    private void finishIdle() {
        if (!tracks.isEmpty() || !recentStopped.isEmpty()) return;
        paused = false; pausedRemainMs = 0; timerEnd = 0; globalFade = 1f;
        clearSaved();
        if (mediaSession != null) {
            try { setSessionState(); mediaSession.setActive(false); } catch (Exception ignored) {}
        }
        abandonFocus();
        releaseLock();
        stopForeground(true);
        stopSelf();
        notifyState(true);
    }

    private void stopAll() {
        stopAllPlayers();
        releaseAllRecent();
        paused = false; pausedRemainMs = 0; timerEnd = 0; globalFade = 1f; lastError = null;
        clearSaved();
        if (mediaSession != null) {
            try { setSessionState(); mediaSession.setActive(false); } catch (Exception ignored) {}
        }
        abandonFocus();
        releaseLock();
        stopForeground(true);
        stopSelf();
        notifyState(true);
    }

    private void togglePause() {
        if (tracks.isEmpty()) return;
        paused = !paused;
        long now = System.currentTimeMillis();
        for (Track t : tracks.values()) {
            t.paused = paused;
            if (paused) {
                if (t.crossing) t.pausedAt = now;
                if (t.main != null && t.main.isPlaying()) t.main.pause();
                if (t.sub != null && t.sub.isPlaying()) t.sub.pause();
            } else {
                // 暂停期间不推进交叉淡化进度，恢复后顺延
                if (t.crossing && t.pausedAt > 0) { t.crossStart += now - t.pausedAt; t.pausedAt = 0; }
                if (t.main != null && !t.main.isPlaying()) t.main.start();
                if (t.sub != null && !t.sub.isPlaying()) t.sub.start();
            }
        }
        if (paused) {
            // 记下剩余定时；恢复时只扣掉实际播放过的时间（B8）
            pausedRemainMs = timerEnd > 0 ? Math.max(0, timerEnd - now) : 0;
            timerEnd = 0;
        } else {
            if (timerMinutes > 0) {
                long add = pausedRemainMs > 0 ? pausedRemainMs : timerMinutes * 60000L;
                timerEnd = now + add;
            }
            pausedRemainMs = 0;
            globalFade = 1f;
            requestFocus();
        }
        setSessionState();
        updateNotification();
    }

    private void resetTimer() {
        pausedRemainMs = 0;
        if (!tracks.isEmpty() && !paused && timerMinutes > 0) {
            timerEnd = System.currentTimeMillis() + timerMinutes * 60000L;
        } else {
            timerEnd = 0;
        }
        globalFade = 1f;
        updateNotification();
        notifyState(true);
    }

    /* ---------- 音频焦点 ---------- */

    private final AudioManager.OnAudioFocusChangeListener afListener = focus -> {
        try {
            if (focus == AudioManager.AUDIOFOCUS_LOSS || focus == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                if (!tracks.isEmpty() && !paused) { focusPaused = true; togglePause(); }
            } else if (focus == AudioManager.AUDIOFOCUS_GAIN) {
                if (focusPaused && paused && !tracks.isEmpty()) { focusPaused = false; togglePause(); }
                focusPaused = false;
            }
        } catch (Exception ignored) {}
    };

    private void requestFocus() {
        try {
            if (audioManager == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                if (afRequest == null) {
                    afRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                            .setAudioAttributes(new AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                            .setOnAudioFocusChangeListener(afListener)
                            .build();
                }
                audioManager.requestAudioFocus(afRequest);
            } else {
                audioManager.requestAudioFocus(afListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
            }
        } catch (Exception ignored) {}
    }

    private void abandonFocus() {
        try {
            if (audioManager == null) return;
            if (Build.VERSION.SDK_INT >= 26 && afRequest != null) audioManager.abandonAudioFocusRequest(afRequest);
            else if (Build.VERSION.SDK_INT < 26) audioManager.abandonAudioFocus(afListener);
        } catch (Exception ignored) {}
        focusPaused = false;
    }

    private void releaseQuiet(MediaPlayer mp) {
        if (mp == null) return;
        try { mp.stop(); } catch (Exception ignored) {}
        try { mp.release(); } catch (Exception ignored) {}
    }

    private void acquireLock() {
        if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire();
    }
    private void releaseLock() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
    }

    /* ---------- MediaSession / 系统媒体卡片 ---------- */

    private void updateNowPlaying() {
        if (mediaSession == null) return;
        try {
            if (tracks.isEmpty()) { setSessionState(); return; }
            Track t = tracks.values().iterator().next();
            String name = displayName(t.id);
            MediaMetadata.Builder mb = new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, name)
                    .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, name)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, "Sound")
                    .putString(MediaMetadata.METADATA_KEY_ALBUM, "Sound");
            // 单曲循环白噪音：不提供 DURATION，系统媒体卡片不显示无意义的进度条
            Bitmap art = coverBitmap(t.id);
            if (art != null) {
                mb.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art);
                mb.putBitmap(MediaMetadata.METADATA_KEY_ART, art);   // 部分 ROM 的媒体卡片只读 ART
            }
            mediaSession.setMetadata(mb.build());
            try {
                Intent open = new Intent(this, MainActivity.class);
                mediaSession.setSessionActivity(PendingIntent.getActivity(this, 0, open,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
            } catch (Exception ignored) {}
            mediaSession.setActive(true);
            setSessionState();
            updateNotification();
        } catch (Exception ignored) {}
    }

    private void setSessionState() {
        if (mediaSession == null) return;
        try {
            int st = tracks.isEmpty() ? PlaybackState.STATE_NONE
                    : (paused ? PlaybackState.STATE_PAUSED : PlaybackState.STATE_PLAYING);
            PlaybackState ps = new PlaybackState.Builder()
                    .setState(st, PlaybackState.PLAYBACK_POSITION_UNKNOWN, paused ? 0f : 1f)
                    .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                            | PlaybackState.ACTION_STOP)
                    .build();
            mediaSession.setPlaybackState(ps);
        } catch (Exception ignored) {}
    }

    private String displayName(String id) {
        try {
            JSONObject meta = new JSONObject(sp.getString("meta", "{}"));
            JSONObject o = meta.optJSONObject(id);
            if (o != null && o.has("name") && !o.optString("name").isEmpty()) return o.optString("name");
        } catch (Exception ignored) {}
        if (id != null && id.startsWith("custom:")) {
            try {
                JSONArray arr = new JSONArray(sp.getString("customs", "[]"));
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject it = arr.getJSONObject(i);
                    if (id.equals(it.optString("id"))) return it.optString("name", "我的音频");
                }
            } catch (Exception ignored) {}
            return "我的音频";
        }
        String n = id == null ? null : DEFAULT_NAMES.get(id);
        return n != null ? n : "Sound";
    }

    private Bitmap coverBitmap(String id) {
        try {
            if (id != null) {
                File f = MainActivity.coverFile(this, id);
                if (f != null && f.exists()) {
                    BitmapFactory.Options o = new BitmapFactory.Options();
                    o.inSampleSize = 2;
                    Bitmap b = BitmapFactory.decodeFile(f.getAbsolutePath(), o);
                    if (b != null) return b;
                }
            }
        } catch (Exception ignored) {}
        try {
            InputStream in = getAssets().open("default_cover.jpg");
            Bitmap b = BitmapFactory.decodeStream(in);
            in.close();
            return b;
        } catch (Exception e) { return null; }
    }

    /* ---------- 前台通知（MediaStyle，状态栏/锁屏媒体卡片） ---------- */

    private void updateNotification() {
        if (tracks.isEmpty()) return;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.notify(NOTIFY_ID, buildNotification());
        } catch (Exception ignored) {}
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, PlayService.class).setAction(ACTION_STOP);
        PendingIntent spi = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent tog = new Intent(this, PlayService.class).setAction(ACTION_PAUSE);
        PendingIntent tpi = PendingIntent.getService(this, 2, tog,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Track first = tracks.isEmpty() ? null : tracks.values().iterator().next();
        String title = first != null ? displayName(first.id) : "Sound";
        String text = paused ? "已暂停" : (timerEnd > 0 ? "定时播放中 · 结束前渐弱" : "播放中");
        boolean playing = !paused;

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) b = new Notification.Builder(this, CHANNEL);
        else b = new Notification.Builder(this);
        b.setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(title)
                .setContentText(text)
                .setSubText("Sound")
                .setContentIntent(pi)
                .setOngoing(true)
                .setShowWhen(false)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setCategory(Notification.CATEGORY_TRANSPORT);
        if (first != null) {
            Bitmap art = coverBitmap(first.id);
            if (art != null) b.setLargeIcon(art);
        }
        Notification.Action toggle = new Notification.Action.Builder(
                Icon.createWithResource(this, playing ? R.drawable.ic_pause_stat : R.drawable.ic_play_stat),
                playing ? "暂停" : "继续", tpi).build();
        Notification.Action stopAction = new Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_stop_stat), "停止", spi).build();
        b.addAction(toggle).addAction(stopAction);
        if (mediaSession != null) {
            try {
                b.setStyle(new Notification.MediaStyle()
                        .setMediaSession(mediaSession.getSessionToken())
                        .setShowActionsInCompactView(0, 1));
            } catch (Exception ignored) {}
        }
        return b.build();
    }

    /* ---------- 状态推送 ---------- */

    private void notifyState(boolean force) {
        persistSession();
        if (callback == null) return;
        try {
            JSONObject o = new JSONObject();
            JSONArray arr = new JSONArray();
            JSONObject vols = new JSONObject();
            for (Track t : tracks.values()) {
                arr.put(t.id);
                vols.put(t.id, Math.round(t.volume * 100) / 100f);
            }
            o.put("playing", arr);
            o.put("volumes", vols);
            o.put("paused", paused);
            o.put("timerEnd", timerEnd);
            o.put("timerMinutes", timerMinutes);
            o.put("changed", force);
            if (lastError != null) o.put("error", lastError); else o.put("error", JSONObject.NULL);
            callback.onState(o.toString());
        } catch (Exception ignored) {}
    }

    /* 记录“如果此刻被杀，重启后要恢复什么” */
    private boolean pHas = false;
    private String pId = null;
    private long pEnd = -1;
    private boolean pPaused = false;

    private void persistSession() {
        try {
            String id = tracks.isEmpty() ? null : tracks.keySet().iterator().next();
            long te = tracks.isEmpty() ? 0 : timerEnd;
            boolean pp = !tracks.isEmpty() && paused;
            if (pHas && (id == null ? pId == null : id.equals(pId)) && te == pEnd && pp == pPaused) return;
            pHas = true; pId = id; pEnd = te; pPaused = pp;
            SharedPreferences.Editor e = sp.edit();
            if (id == null) e.remove("last_id").remove("last_timer_end").remove("last_paused");
            else e.putString("last_id", id).putLong("last_timer_end", te).putBoolean("last_paused", pp);
            e.apply();
        } catch (Exception ignored) {}
    }

    private void clearSaved() {
        pHas = true; pId = null; pEnd = 0; pPaused = false;
        try { sp.edit().remove("last_id").remove("last_timer_end").remove("last_paused").apply(); } catch (Exception ignored) {}
    }

    public static void play(Context c, String id) {
        Intent i = new Intent(c, PlayService.class);
        i.setAction(ACTION_PLAY);
        i.putExtra(EXTRA_ID, id);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
        else c.startService(i);
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        stopAllPlayers();
        releaseAllRecent();
        handler.removeCallbacks(tick);
        ticking = false;
        try { if (mediaSession != null) { mediaSession.setActive(false); mediaSession.release(); mediaSession = null; } } catch (Exception ignored) {}
        abandonFocus();
        releaseLock();
        super.onDestroy();
    }
}
