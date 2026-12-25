package com.jingting.sound;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class MainActivity extends Activity {
    private WebView web;
    private static final int REQ_FILE = 2001;
    private static final int REQ_IMAGE = 2002;
    private static final int REQ_NOTIFY = 1001;
    private static final String COVER_PREF = "sound_covers"; // 旧版封面存储，仅用于迁移
    private static final String UI_PREF = "sound_ui";
    private static final long MAX_AUDIO_BYTES = 60L * 1024 * 1024;
    private static final Object LOCK = new Object();
    private String pendingCoverFor = null;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(0xFF000000);
        getWindow().setNavigationBarColor(0xFF000000);
        if (Build.VERSION.SDK_INT >= 29) getWindow().setNavigationBarDividerColor(0xFF000000);
        applyBars("#000000");

        web = new WebView(this);
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        web.setBackgroundColor(0xFF000000);
        web.addJavascriptInterface(new Bridge(), "Native");
        // 页面加载完后再取一次播放状态：避免 onCreate 里的状态推送早于页面脚本执行而丢失
        web.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView view, String url) {
                sendService(PlayService.ACTION_STATE);
            }
        });
        web.loadUrl("file:///android_asset/app.html");

        PlayService.setCallback(json -> runOnUiThread(() -> {
            if (web != null) web.evaluateJavascript("window.onState && window.onState(" + json + ");", null);
        }));

        if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFY);
        }

        sendService(PlayService.ACTION_STATE);

        final String pid = playIdFromIntent(getIntent());
        if (pid != null) {
            web.postDelayed(() -> startPlayId(pid), 300);
        }
    }

    private String playIdFromIntent(Intent intent) {
        if (intent == null) return null;
        String play = null;
        if (intent.hasExtra("play")) play = intent.getStringExtra("play");
        Uri d = intent.getData();
        if (play == null && d != null && d.getQueryParameter("play") != null) {
            play = d.getQueryParameter("play");
        }
        return play;
    }

    private void startPlayId(String pid) {
        Intent i = new Intent(this, PlayService.class);
        i.setAction(PlayService.ACTION_PLAY);
        i.putExtra(PlayService.EXTRA_ID, pid);
        i.putExtra(PlayService.EXTRA_ADD, true);
        startSafely(i);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String pid = playIdFromIntent(intent);
        if (pid != null) startPlayId(pid);
    }

    @Override
    public void onBackPressed() {
        if (web == null) { super.onBackPressed(); return; }
        web.evaluateJavascript("window.__backPressed ? window.__backPressed() : false", value -> {
            if (!"true".equals(value)) {
                if (!isFinishing()) finish();
            }
        });
    }

    private void startSafely(Intent i) {
        try {
            if (Build.VERSION.SDK_INT >= 26 && PlayService.ACTION_PLAY.equals(i.getAction()))
                startForegroundService(i);
            else startService(i);
        } catch (Exception e) {
            try { startService(i); } catch (Exception ignored) {}
        }
    }

    private void sendService(String action) {
        try { startService(new Intent(this, PlayService.class).setAction(action)); } catch (Exception ignored) {}
    }

    /** 让状态栏与底部导航条/小白条背景色自动跟随页面背景色 */
    private void applyBars(String hex) {
        try {
            int color = Color.parseColor(hex);
            getWindow().setStatusBarColor(color);
            getWindow().setNavigationBarColor(color);
            if (Build.VERSION.SDK_INT >= 29) getWindow().setNavigationBarDividerColor(color);
            if (Build.VERSION.SDK_INT >= 23) {
                double r = Color.red(color) / 255d, g = Color.green(color) / 255d, b = Color.blue(color) / 255d;
                double lum = 0.2126 * r + 0.7152 * g + 0.0722 * b;
                View decor = getWindow().getDecorView();
                int flags = decor.getSystemUiVisibility();
                if (lum > 0.5) flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                else flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                if (Build.VERSION.SDK_INT >= 26) {
                    if (lum > 0.5) flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                    else flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                }
                decor.setSystemUiVisibility(flags);
            }
        } catch (Exception ignored) {}
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null) {
            // 取消选图时清掉待写入的卡片 id，避免影响下一次更换封面
            if (req == REQ_IMAGE) {
                pendingCoverFor = null;
                getSharedPreferences(UI_PREF, MODE_PRIVATE).edit().remove("pending_cover_id").apply();
            }
            return;
        }

        if (req == REQ_FILE) {
            List<Uri> uris = new ArrayList<>();
            try {
                if (data.getClipData() != null) {
                    int n = data.getClipData().getItemCount();
                    for (int i = 0; i < n; i++) {
                        Uri u = data.getClipData().getItemAt(i).getUri();
                        if (u != null) uris.add(u);
                    }
                } else if (data.getData() != null) {
                    uris.add(data.getData());
                }
            } catch (Exception ignored) {}
            for (Uri uri : uris) {
                try {
                    getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Exception ignored) {}
                final String u = uri.toString();
                final String n = queryName(uri);
                web.evaluateJavascript("window.onPicked && window.onPicked(" + JSONObject.quote(u) + "," + JSONObject.quote(n) + ");", null);
            }
        } else if (req == REQ_IMAGE) {
            String cid = pendingCoverFor;
            pendingCoverFor = null;
            SharedPreferences up = getSharedPreferences(UI_PREF, MODE_PRIVATE);
            if (cid == null) cid = up.getString("pending_cover_id", null);
            up.edit().remove("pending_cover_id").apply();

            Uri picked = data.getData();
            if (picked == null && data.getClipData() != null && data.getClipData().getItemCount() > 0) {
                picked = data.getClipData().getItemAt(0).getUri();
            }
            String dataUrl = null;
            if (picked != null) {
                Bitmap src = null;
                try {
                    // 先只读尺寸算出采样率，避免 4000×3000 级照片整张解码 OOM
                    BitmapFactory.Options bo = new BitmapFactory.Options();
                    bo.inJustDecodeBounds = true;
                    try (InputStream in = getContentResolver().openInputStream(picked)) {
                        BitmapFactory.decodeStream(in, null, bo);
                    }
                    int ss = 1;
                    int longSide = Math.max(bo.outWidth, bo.outHeight);
                    while (longSide / ss > 1280) ss *= 2;
                    BitmapFactory.Options o = new BitmapFactory.Options();
                    o.inSampleSize = ss;
                    try (InputStream in2 = getContentResolver().openInputStream(picked)) {
                        src = BitmapFactory.decodeStream(in2, null, o);
                    }
                    if (src != null) {
                        int max = 640;
                        float scale = Math.min(1f, (float) max / Math.max(src.getWidth(), src.getHeight()));
                        Bitmap bmp = scale < 1f ? Bitmap.createScaledBitmap(src,
                                Math.round(src.getWidth() * scale), Math.round(src.getHeight() * scale), true) : src;
                        ByteArrayOutputStream bos = new ByteArrayOutputStream();
                        bmp.compress(Bitmap.CompressFormat.JPEG, 80, bos);
                        dataUrl = "data:image/jpeg;base64," + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
                        if (bmp != src) bmp.recycle();
                        src.recycle();
                    }
                } catch (Exception ignored) {}
            }
            final String img = dataUrl;
            final String coverId = cid;
            web.evaluateJavascript("window.onImagePicked && window.onImagePicked("
                    + JSONObject.quote(img == null ? "" : img) + ","
                    + (coverId == null ? "null" : JSONObject.quote(coverId)) + ");", null);
        }
    }

    private boolean pkgExists(String pkg) {
        try {
            getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (Exception e) { return false; }
    }

    /**
     * 优先直接调起 MIUI 原生相册 / 文件管理；取不到就回退到 ACTION_GET_CONTENT 系统选择器。
     */
    private void openPicker(boolean image) {
        int req = image ? REQ_IMAGE : REQ_FILE;
        try {
            Intent direct = null;
            if (image) {
                if (pkgExists("com.miui.gallery")) {
                    Intent g = new Intent(Intent.ACTION_PICK, android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI);
                    g.setType("image/*");
                    g.setPackage("com.miui.gallery");
                    g.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    if (g.resolveActivity(getPackageManager()) != null) direct = g;
                }
            } else {
                if (pkgExists("com.android.fileexplorer")) {
                    Intent f = new Intent(Intent.ACTION_GET_CONTENT);
                    f.addCategory(Intent.CATEGORY_OPENABLE);
                    f.setType("audio/*");
                    f.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    f.setPackage("com.android.fileexplorer");
                    f.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    if (f.resolveActivity(getPackageManager()) != null) direct = f;
                }
            }
            if (direct != null) {
                startActivityForResult(direct, req);
                return;
            }
        } catch (Exception ignored) {}
        try {
            Intent g = new Intent(Intent.ACTION_GET_CONTENT);
            g.addCategory(Intent.CATEGORY_OPENABLE);
            g.setType(image ? "image/*" : "audio/*");
            if (!image) g.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            g.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivityForResult(Intent.createChooser(g, image ? "选择封面图片" : "选择音频文件"), req);
        } catch (Exception e) {
            Toast.makeText(MainActivity.this, image ? "无法打开图片选择器" : "无法打开文件选择器", Toast.LENGTH_SHORT).show();
        }
    }

    private String queryName(Uri uri) {
        String name = null;
        try (android.database.Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) name = c.getString(idx);
            }
        } catch (Exception ignored) {}
        return name == null ? "我的音频.mp3" : name;
    }

    /* ---------- 封面文件存储（替代旧的 SharedPreferences 大字符串） ---------- */

    public static File coverFile(Context c, String id) {
        File dir = new File(c.getFilesDir(), "covers");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, id + ".jpg");
    }

    private void writeCoverBytes(String id, String dataUrl) {
        if (id == null || dataUrl == null) return;
        try {
            int p = dataUrl.indexOf(',');
            String b64 = p >= 0 ? dataUrl.substring(p + 1) : dataUrl;
            byte[] bytes = Base64.decode(b64, Base64.DEFAULT);
            File f = coverFile(this, id);
            try (FileOutputStream out = new FileOutputStream(f)) { out.write(bytes); }
        } catch (Exception ignored) {}
    }

    private byte[] readFileBytes(File f) {
        try (FileInputStream in = new FileInputStream(f); ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int r;
            while ((r = in.read(buf)) > 0) bos.write(buf, 0, r);
            return bos.toByteArray();
        } catch (Exception e) { return null; }
    }

    /** 旧版把封面 data URL 全存在 SharedPreferences 里：迁移到 files/covers/*.jpg */
    private void migrateCovers() {
        try {
            SharedPreferences spc = getSharedPreferences(COVER_PREF, MODE_PRIVATE);
            Map<String, ?> all = spc.getAll();
            if (all == null || all.isEmpty()) return;
            SharedPreferences.Editor ed = spc.edit();
            for (Map.Entry<String, ?> e : all.entrySet()) {
                try {
                    String v = String.valueOf(e.getValue());
                    if (v.startsWith("data:")) writeCoverBytes(e.getKey(), v);
                } catch (Exception ignored) {}
                ed.remove(e.getKey());
            }
            ed.apply();
        } catch (Exception ignored) {}
    }

    /* ---------- 导入音频（后台线程 + 校验 + 内嵌封面） ---------- */

    private static String errJson(String code) {
        try { return new JSONObject().put("error", code).toString(); } catch (Exception e) { return "{\"error\":\"io\"}"; }
    }

    private String doImport(String uriStr, String displayName) {
        File dest = null;
        try {
            Uri uri = Uri.parse(uriStr);
            File dir = new File(getFilesDir(), "custom");
            dir.mkdirs();
            String dn = displayName == null ? "" : displayName;
            int dot = dn.lastIndexOf('.');
            String base = dot > 0 ? dn.substring(0, dot) : dn;
            String ext = dot > 0 ? dn.substring(dot).toLowerCase() : "";
            if (!ext.matches("\\.[a-z0-9]{1,5}")) ext = ".mp3";
            String fileName = UUID.randomUUID().toString().replace("-", "").substring(0, 10) + ext;
            dest = new File(dir, fileName);

            InputStream in = getContentResolver().openInputStream(uri);
            if (in == null) return errJson("io");
            long total = 0;
            try (InputStream ins = in; FileOutputStream out = new FileOutputStream(dest)) {
                byte[] buf = new byte[16384];
                int r;
                while ((r = ins.read(buf)) > 0) {
                    total += r;
                    if (total > MAX_AUDIO_BYTES) { out.close(); dest.delete(); return errJson("size"); }
                    out.write(buf, 0, r);
                }
            }
            if (dest.length() < 600) { dest.delete(); return errJson("empty"); }

            // 用 MediaMetadataRetriever 校验可播 + 读时长 + 内嵌封面
            long dur = 0;
            byte[] pic = null;
            MediaMetadataRetriever mmr = new MediaMetadataRetriever();
            try {
                mmr.setDataSource(dest.getAbsolutePath());
                String ds = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                try { dur = Long.parseLong(ds == null ? "0" : ds); } catch (Exception ignored) {}
                try { pic = mmr.getEmbeddedPicture(); } catch (Exception ignored) {}
            } finally {
                try { mmr.release(); } catch (Exception ignored) {}
            }
            if (dur <= 0) { dest.delete(); return errJson("format"); }

            String cover = null;
            if (pic != null) {
                try {
                    BitmapFactory.Options bo = new BitmapFactory.Options();
                    bo.inJustDecodeBounds = true;
                    BitmapFactory.decodeByteArray(pic, 0, pic.length, bo);
                    int ss = 1;
                    int m = Math.max(bo.outWidth, bo.outHeight);
                    while (m / ss > 640) ss *= 2;
                    BitmapFactory.Options o = new BitmapFactory.Options();
                    o.inSampleSize = ss;
                    Bitmap b = BitmapFactory.decodeByteArray(pic, 0, pic.length, o);
                    if (b != null) {
                        ByteArrayOutputStream bos = new ByteArrayOutputStream();
                        b.compress(Bitmap.CompressFormat.JPEG, 82, bos);
                        b.recycle();
                        cover = "data:image/jpeg;base64," + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
                    }
                } catch (Exception ignored) {}
            }

            if (base.trim().isEmpty()) base = "我的音频";
            if (base.codePointCount(0, base.length()) > 12) {
                base = base.substring(0, base.offsetByCodePoints(0, 12));
            }
            JSONObject item = new JSONObject();
            item.put("id", "custom:" + fileName);
            item.put("name", base);
            if (cover != null) item.put("cover", cover);
            synchronized (LOCK) {
                JSONArray arr = readCustoms();
                arr.put(item);
                saveCustoms(arr);
            }
            return item.toString();
        } catch (Exception e) {
            if (dest != null && dest.exists()) { try { dest.delete(); } catch (Exception ignored) {} }
            return errJson("io");
        }
    }

    public class Bridge {
        @JavascriptInterface public void play(String id, float vol, boolean add) {
            Intent i = new Intent(MainActivity.this, PlayService.class);
            i.setAction(PlayService.ACTION_PLAY);
            i.putExtra(PlayService.EXTRA_ID, id);
            if (vol >= 0) i.putExtra(PlayService.EXTRA_VOLUME, vol);
            i.putExtra(PlayService.EXTRA_ADD, add);
            startSafely(i);
        }
        @JavascriptInterface public void stop(String id) {
            Intent i = new Intent(MainActivity.this, PlayService.class);
            i.setAction(PlayService.ACTION_STOP);
            if (id != null && !id.isEmpty()) i.putExtra(PlayService.EXTRA_ID, id);
            startSafely(i);
        }
        @JavascriptInterface public void volume(String id, float vol) {
            Intent i = new Intent(MainActivity.this, PlayService.class);
            i.setAction(PlayService.ACTION_VOLUME);
            i.putExtra(PlayService.EXTRA_ID, id);
            i.putExtra(PlayService.EXTRA_VOLUME, vol);
            startSafely(i);
        }
        @JavascriptInterface public void pause() {
            startSafely(new Intent(MainActivity.this, PlayService.class).setAction(PlayService.ACTION_PAUSE));
        }
        @JavascriptInterface public void timer(int minutes) {
            Intent i = new Intent(MainActivity.this, PlayService.class);
            i.setAction(PlayService.ACTION_TIMER);
            i.putExtra(PlayService.EXTRA_MINUTES, minutes);
            startSafely(i);
        }
        @JavascriptInterface public String getCustoms() { return readCustoms().toString(); }
        @JavascriptInterface public String getVolumes() {
            SharedPreferences sp = getSharedPreferences(PlayService.PREF, MODE_PRIVATE);
            JSONObject o = new JSONObject();
            for (String k : sp.getAll().keySet()) if (k.startsWith("v_")) {
                try { o.put(k.substring(2), sp.getFloat(k, 0.7f)); } catch (Exception ignored) {}
            }
            return o.toString();
        }
        @JavascriptInterface public int getTimerMinutes() {
            return getSharedPreferences(PlayService.PREF, MODE_PRIVATE).getInt("timer", 30);
        }
        @JavascriptInterface public void pickAudio() {
            runOnUiThread(() -> openPicker(false));
        }
        /** 异步导入自定义音频：后台线程拷贝/校验/读封面，完成后回调 window.onImported(json) */
        @JavascriptInterface public void importAudioAsync(final String uriStr, final String displayName) {
            new Thread(new Runnable() {
                @Override public void run() {
                    final String res = doImport(uriStr, displayName);
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (web != null) web.evaluateJavascript(
                                    "window.onImported && window.onImported(" + JSONObject.quote(res) + ");", null);
                        }
                    });
                }
            }).start();
        }
        @JavascriptInterface public String getMeta() {
            return getSharedPreferences(PlayService.PREF, MODE_PRIVATE).getString("meta", "{}");
        }
        @JavascriptInterface public void saveMeta(String json) {
            getSharedPreferences(PlayService.PREF, MODE_PRIVATE).edit().putString("meta", json == null ? "{}" : json).commit();
        }
        @JavascriptInterface public String getCovers() {
            migrateCovers();
            JSONObject o = new JSONObject();
            try {
                File dir = new File(getFilesDir(), "covers");
                File[] fs = dir.listFiles();
                if (fs != null) {
                    for (File f : fs) {
                        String n = f.getName();
                        if (!n.endsWith(".jpg")) continue;
                        byte[] b = readFileBytes(f);
                        if (b != null && b.length > 0) {
                            try {
                                o.put(n.substring(0, n.length() - 4), "data:image/jpeg;base64," + Base64.encodeToString(b, Base64.NO_WRAP));
                            } catch (Exception ignored) {}
                        }
                    }
                }
            } catch (Exception ignored) {}
            return o.toString();
        }
        @JavascriptInterface public void setCover(String id, String dataUrl) {
            synchronized (LOCK) { writeCoverBytes(id, dataUrl); }
            sendService(PlayService.ACTION_META);
        }
        @JavascriptInterface public void clearCover(String id) {
            synchronized (LOCK) {
                if (id != null) {
                    File f = coverFile(MainActivity.this, id);
                    if (f.exists()) f.delete();
                }
            }
            sendService(PlayService.ACTION_META);
        }
        @JavascriptInterface public void refreshMeta() { sendService(PlayService.ACTION_META); }
        @JavascriptInterface public void setBarsColor(String hex) {
            runOnUiThread(() -> applyBars(hex));
        }
        @JavascriptInterface public void pickImageFor(String id) {
            pendingCoverFor = id;
            if (id != null) getSharedPreferences(UI_PREF, MODE_PRIVATE).edit().putString("pending_cover_id", id).apply();
            runOnUiThread(() -> openPicker(true));
        }
        @JavascriptInterface public void pickImage() { pickImageFor(null); }
        /** 接收前端下载好的 APK（base64），校验后调起系统安装器覆盖安装 */
        @JavascriptInterface public void saveAndInstallApk(final String b64) {
            new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        byte[] data = Base64.decode(b64 == null ? "" : b64, Base64.DEFAULT);
                        final File f = new File(getCacheDir(), "update.apk");
                        try (FileOutputStream fos = new FileOutputStream(f)) { fos.write(data); }
                        if (!isApkValid(f)) {
                            f.delete();
                            throw new java.io.IOException("安装包校验失败");
                        }
                        runOnUiThread(new Runnable() {
                            @Override public void run() { installApk(f); }
                        });
                    } catch (final Exception e) {
                        runOnUiThread(new Runnable() {
                            @Override public void run() {
                                Toast.makeText(MainActivity.this, "安装失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
                            }
                        });
                    }
                }
            }).start();
        }
        @JavascriptInterface public void deleteCustom(String id) {
            Intent stop = new Intent(MainActivity.this, PlayService.class);
            stop.setAction(PlayService.ACTION_STOP);
            stop.putExtra(PlayService.EXTRA_ID, id);
            startSafely(stop);
            synchronized (LOCK) {
                if (id != null) {
                    File cf = coverFile(MainActivity.this, id);
                    if (cf.exists()) cf.delete();
                }
                getSharedPreferences(COVER_PREF, MODE_PRIVATE).edit().remove(id).apply();
                JSONArray arr = readCustoms();
                JSONArray keep = new JSONArray();
                for (int k = 0; k < arr.length(); k++) {
                    try {
                        JSONObject o = arr.getJSONObject(k);
                        if (!o.getString("id").equals(id)) keep.put(o);
                        else if (id != null && id.startsWith("custom:")) {
                            new File(new File(getFilesDir(), "custom"), id.substring(7)).delete();
                        }
                    } catch (Exception ignored) {}
                }
                saveCustoms(keep);
            }
        }
    }

    private boolean isApkValid(File f) {
        if (f == null || f.length() < 1024) return false;
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] h = new byte[4];
            int r = fis.read(h);
            return r == 4 && h[0] == 0x50 && h[1] == 0x4B && h[2] == 0x03 && h[3] == 0x04;
        } catch (Exception e) { return false; }
    }

    private void installApk(File apk) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(FileProviderLite.uriFor(apk), "application/vnd.android.package-archive");
            i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(i);
        } catch (Exception e) {
            Toast.makeText(this, "安装失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private JSONArray readCustoms() {
        try { return new JSONArray(getSharedPreferences(PlayService.PREF, MODE_PRIVATE).getString("customs", "[]")); }
        catch (Exception e) { return new JSONArray(); }
    }
    private void saveCustoms(JSONArray arr) {
        getSharedPreferences(PlayService.PREF, MODE_PRIVATE).edit().putString("customs", arr.toString()).commit();
    }

    @Override protected void onDestroy() {
        PlayService.setCallback(null);
        super.onDestroy();
    }
}
