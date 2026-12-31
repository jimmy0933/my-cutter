package com.jimmy.cutter;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.media.MediaMuxer;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.StatFs;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileDescriptor;
import java.lang.reflect.InvocationTargetException;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 前景服務：匯出在背景執行，鎖屏或切換 app 都不會中斷。
 * 顯示常駐進度通知，並持有 PARTIAL_WAKE_LOCK 讓 CPU 保持運作。
 */
public class ExportService extends Service {
    public interface Listener {
        void onProgress(float fraction);
        void onDone(String message);
        void onError(String message);
        void onCancelled(String message);
    }

    public static final class Job {
        public Uri uri;
        public VideoInfo info;
        public List<long[]> segments;
        public Set<Integer> audio;
        /** 開始匯出時的草稿內容。 */
        public String draft;
    }

    private static final String CHANNEL = "export", CHANNEL_RESULT = "result";
    private static final int NOTIF_RUN = 1, NOTIF_DONE = 2;

    /** Activity 在前景時註冊；不在時為 null。 */
    public static volatile Listener listener;
    public static volatile boolean running;
    public static volatile float lastProgress;
    /** 匯出結束時若沒有 listener，保留結果等 Activity 回來顯示。 */
    public static volatile String lastMessage;

    /** 最近一次成功匯出的檔案，供播放／分享；沒有可用的 content Uri 時為 null。 */
    public static volatile Uri lastOutput;
    private static volatile String lastMime = "video/mp4";

    private static final String ACTION_CANCEL = "com.jimmy.cutter.CANCEL";
    private static final String PREFS = "export", KEY_PARTIAL = "partial";
    private static volatile boolean cancelRequested;

    private static Job pending;
    private final Handler main = new Handler(Looper.getMainLooper());

    /** @return false 表示已有匯出在進行。 */
    public static synchronized boolean start(Context c, Job job) {
        if (running) return false;
        running = true;
        cancelRequested = false;
        lastProgress = 0;
        lastMessage = null;
        lastOutput = null;
        pending = job;
        c.startService(new Intent(c, ExportService.class));
        return true;
    }

    public static void cancel() {
        if (running) cancelRequested = true;
    }

    public static boolean isCancelling() { return running && cancelRequested; }

    /** 影片儲存區的剩餘空間；查不到時為 -1。 */
    static long freeBytes() {
        try {
            return new StatFs(Environment.getExternalStorageDirectory().getPath()).getAvailableBytes();
        } catch (RuntimeException e) {
            return -1;
        }
    }

    /** 清掉上次匯出中途被系統中止時留下的半成品。只在沒有匯出進行時呼叫。 */
    static synchronized void cleanLeftovers(Context c) {
        if (running) return;
        File[] old = c.getCacheDir().listFiles();
        if (old != null) for (File f : old) {
            if (f.getName().startsWith("out_") || f.getName().startsWith("probe_")) {
                AppLog.i("EXPORT", "清除暫存檔 " + f.getName() + " " + f.length() + " 刪除=" + f.delete());
            }
        }
        String partial = c.getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_PARTIAL, null);
        if (partial != null) {
            AppLog.i("EXPORT", "清除上次未完成的輸出 " + partial);
            deleteOutput(c, Uri.parse(partial));
        }
    }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_CANCEL.equals(intent.getAction())) {
            if (running) cancel(); else stopSelf(startId);
            return START_NOT_STICKY;
        }
        final Job job;
        synchronized (ExportService.class) { job = pending; pending = null; }
        if (job == null) {
            running = false;
            stopSelf();
            return START_NOT_STICKY;
        }
        AppLog.init(this);
        createChannel();
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).cancel(NOTIF_DONE);
        startForeground(NOTIF_RUN, notification("匯出中", "準備中…", 0, true));
        new Thread(new Runnable() {
            @Override public void run() { work(job); }
        }, "export").start();
        return START_NOT_STICKY;
    }

    private void work(Job job) {
        PowerManager.WakeLock wl = ((PowerManager) getSystemService(Context.POWER_SERVICE))
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "my-cutter:export");
        wl.acquire(6 * 60 * 60 * 1000L);
        String msg;
        int result = FAILED;
        Uri out = null;
        try {
            long free = freeBytes(), need = estimate(job);
            AppLog.i("EXPORT", "服務開始 片段數=" + job.segments.size() + " 音軌=" + job.audio
                    + " 預估=" + need + " 剩餘空間=" + free);
            // 預估是依時長比例粗算，可能偏高，所以只在明顯不足時才擋；真的寫滿時會另外報錯
            if (free >= 0 && free < need / 2) {
                throw new IllegalStateException("空間不足，預估約需要 " + MainActivity.size(need)
                        + "，只剩 " + MainActivity.size(free));
            }
            boolean webm = job.info.outWebm;
            out = createOutput(webm, job.info.displayName);
            final int[] lastPct = {-1};
            Cutter.Progress progress = new Cutter.Progress() {
                @Override public boolean isCancelled() { return cancelRequested; }
                @Override public void onProgress(final float f) {
                    lastProgress = f;
                    int pct = (int) (f * 100);
                    if (pct == lastPct[0]) return;
                    lastPct[0] = pct;
                    postNotification(NOTIF_RUN, notification("匯出中", pct + "%", pct, true));
                    main.post(new Runnable() {
                        @Override public void run() {
                            Listener l = listener;
                            if (l != null) l.onProgress(f);
                        }
                    });
                }
            };
            long outBytes;
            // 直接寫進目的地，不經過暫存檔：省一半空間，也省一次複製
            if ("file".equals(out.getScheme())) {
                File f = new File(out.getPath());
                Cutter.cut(this, job.uri, job.info, job.segments, job.audio,
                        new MediaMuxer(f.getPath(), format(webm)), progress);
                outBytes = f.length();
            } else {
                try (ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(out, "rw")) {
                    if (pfd == null) throw new IllegalStateException("無法開啟輸出檔");
                    Cutter.cut(this, job.uri, job.info, job.segments, job.audio,
                            openMuxer(pfd.getFileDescriptor(), format(webm)), progress);
                    outBytes = pfd.getStatSize();
                }
            }
            String where = publish(out);
            lastMime = webm ? "video/webm" : "video/mp4";
            lastOutput = "file".equals(out.getScheme()) ? scanOldOutput(out) : out;
            msg = String.format(Locale.US, "完成：%s\n原檔 %s → 輸出 %s（約省 %d%%）",
                    where, MainActivity.size(job.info.sizeBytes), MainActivity.size(outBytes),
                    job.info.sizeBytes > 0 ? (int) (100 - outBytes * 100.0 / job.info.sizeBytes) : 0);
            AppLog.i("EXPORT", msg);
            result = DONE;
            Drafts.exported(this, job.uri, job.draft);
        } catch (Cutter.Cancelled e) {
            AppLog.i("EXPORT", "使用者取消匯出");
            msg = "已取消匯出";
            result = CANCELLED;
        } catch (Throwable e) {
            long left = freeBytes();
            AppLog.e("EXPORT", "匯出失敗 剩餘空間=" + left, e);
            msg = "匯出失敗：" + (out != null && left >= 0 && left < LOW_SPACE ? "儲存空間已滿。" : "")
                    + (e.getMessage() != null ? e.getMessage() : e.toString())
                    + "\n（到右上角「設定」可複製日誌）";
        } finally {
            if (result != DONE && out != null) deleteOutput(this, out);
            if (wl.isHeld()) wl.release();
        }
        finish(result, msg);
    }

    private static final long LOW_SPACE = 64L << 20;
    private static final int DONE = 0, FAILED = 1, CANCELLED = 2;

    private void finish(final int result, final String msg) {
        stopForeground(true);
        if (result != CANCELLED) {
            postNotification(NOTIF_DONE, notification(result == DONE ? "匯出完成" : "匯出失敗",
                    msg.split("\n")[0], 0, false));
        }
        main.post(new Runnable() {
            @Override public void run() {
                running = false;
                Listener l = listener;
                if (l == null) lastMessage = msg;
                else if (result == DONE) l.onDone(msg);
                else if (result == CANCELLED) l.onCancelled(msg);
                else l.onError(msg);
                stopSelf();
            }
        });
    }

    /** 依時長比例估計輸出大小（與畫面上的預估相同）。 */
    private static long estimate(Job job) {
        long sum = 0;
        for (long[] s : job.segments) sum += s[1] - s[0];
        return job.info.durationUs <= 0 ? 0 : (long) (job.info.sizeBytes * (sum / (double) job.info.durationUs));
    }

    // ------------------------------------------------------------ 播放／分享

    static Intent playIntent(Context c) {
        return chooser(c, new Intent(Intent.ACTION_VIEW).setDataAndType(lastOutput, lastMime), "播放成品");
    }

    static Intent shareIntent(Context c) {
        Intent i = new Intent(Intent.ACTION_SEND).setType(lastMime).putExtra(Intent.EXTRA_STREAM, lastOutput);
        i.setClipData(ClipData.newRawUri(null, lastOutput));
        return chooser(c, i, "分享成品");
    }

    /** 選單中排除自己（本 app 也能開啟影片）。 */
    private static Intent chooser(Context c, Intent target, String title) {
        target.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        return Intent.createChooser(target, title)
                .putExtra("android.intent.extra.EXCLUDE_COMPONENTS", // API 24
                        new ComponentName[]{new ComponentName(c, MainActivity.class)});
    }

    /** Android 9 以下輸出是一般檔案，交給媒體掃描取得可分享的 content Uri；拿不到就回傳 null。 */
    private Uri scanOldOutput(Uri file) {
        final Uri[] found = {null};
        final CountDownLatch latch = new CountDownLatch(1);
        MediaScannerConnection.scanFile(this, new String[]{file.getPath()}, new String[]{lastMime},
                new MediaScannerConnection.OnScanCompletedListener() {
                    @Override public void onScanCompleted(String path, Uri uri) {
                        found[0] = uri;
                        latch.countDown();
                    }
                });
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) { }
        return found[0];
    }

    // ------------------------------------------------------------ notification

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        try { // 編譯用的 android.jar 為 API 23，API 26 的類別以反射呼叫
            Class<?> cc = Class.forName("android.app.NotificationChannel");
            java.lang.reflect.Constructor<?> make = cc.getConstructor(String.class, CharSequence.class, int.class);
            Object nm = getSystemService(Context.NOTIFICATION_SERVICE);
            java.lang.reflect.Method add = nm.getClass().getMethod("createNotificationChannel", cc);
            add.invoke(nm, make.newInstance(CHANNEL, "匯出進度", 2 /* IMPORTANCE_LOW */));
            add.invoke(nm, make.newInstance(CHANNEL_RESULT, "匯出結果（有提示音）", 3 /* IMPORTANCE_DEFAULT */));
        } catch (Throwable t) {
            AppLog.e("EXPORT", "建立通知頻道失敗", t);
        }
    }

    private Notification notification(String title, String text, int pct, boolean ongoing) {
        // 使用者不在畫面前時，結果才發出提示音
        boolean sound = !ongoing && listener == null;
        Notification.Builder b = new Notification.Builder(this);
        if (Build.VERSION.SDK_INT >= 26) {
            try { Notification.Builder.class.getMethod("setChannelId", String.class).invoke(b, sound ? CHANNEL_RESULT : CHANNEL); }
            catch (Throwable ignored) { }
        } else if (sound) {
            b.setDefaults(Notification.DEFAULT_SOUND);
        }
        b.setSmallIcon(R.drawable.ic_stat_cut).setContentTitle(title).setContentText(text)
                .setOngoing(ongoing).setOnlyAlertOnce(ongoing).setAutoCancel(!ongoing);
        if (ongoing) {
            b.setProgress(100, pct, false);
            b.addAction(R.drawable.ic_stat_cut, "取消", PendingIntent.getService(this, 1,
                    new Intent(this, ExportService.class).setAction(ACTION_CANCEL),
                    PendingIntent.FLAG_UPDATE_CURRENT | 0x04000000 /* FLAG_IMMUTABLE */));
        }
        if (!ongoing && lastOutput != null) {
            int f = PendingIntent.FLAG_UPDATE_CURRENT | 0x04000000 /* FLAG_IMMUTABLE */;
            b.addAction(R.drawable.ic_stat_cut, "播放", PendingIntent.getActivity(this, 2, playIntent(this), f));
            b.addAction(R.drawable.ic_stat_cut, "分享", PendingIntent.getActivity(this, 3, shareIntent(this), f));
        }
        Intent open = new Intent(this, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        b.setContentIntent(PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | 0x04000000 /* FLAG_IMMUTABLE */));
        return b.build();
    }

    private void postNotification(int id, Notification n) {
        try {
            ((NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE)).notify(id, n);
        } catch (Throwable ignored) { }
    }

    // ------------------------------------------------------------ output

    /** 輸出檔名：cut_ + 原檔名（副檔名依實際輸出容器）。 */
    static String outputName(String original, boolean webm) {
        String base = original;
        if (base == null || base.trim().isEmpty()) {
            base = new java.text.SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new java.util.Date());
        }
        int dot = base.lastIndexOf('.');
        if (dot > 0) base = base.substring(0, dot);
        base = base.replaceAll("[\\\\/:*?\"<>|]", "_");
        return "cut_" + base + (webm ? ".webm" : ".mp4");
    }

    private static int format(boolean webm) {
        return webm ? MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM : MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4;
    }

    /** MediaMuxer(FileDescriptor, int) 是 API 26 才有，編譯用的 android.jar 沒有，改用反射。 */
    private static MediaMuxer openMuxer(FileDescriptor fd, int format) throws Exception {
        try {
            return MediaMuxer.class.getConstructor(FileDescriptor.class, int.class).newInstance(fd, format);
        } catch (InvocationTargetException e) {
            throw e.getCause() instanceof Exception ? (Exception) e.getCause() : e;
        }
    }

    /**
     * 建立輸出檔並記下位置，萬一 app 中途被關掉，下次啟動可以清除。
     * Android 10+ 為 Movies/MyCutter（MediaStore，寫完前不公開）；較舊版本為 app 專屬資料夾。
     */
    private Uri createOutput(boolean webm, String originalName) {
        String name = outputName(originalName, webm);
        Uri out;
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            cv.put(MediaStore.MediaColumns.MIME_TYPE, webm ? "video/webm" : "video/mp4");
            cv.put("relative_path", Environment.DIRECTORY_MOVIES + "/MyCutter");
            cv.put("is_pending", 1);
            out = getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
            if (out == null) throw new IllegalStateException("無法建立輸出檔");
        } else {
            File dir = getExternalFilesDir(Environment.DIRECTORY_MOVIES);
            if (dir == null) throw new IllegalStateException("無可用儲存空間");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            File dst = new File(dir, name);
            int dot = name.lastIndexOf('.');
            for (int n = 1; dst.exists(); n++) {
                dst = new File(dir, name.substring(0, dot) + "_" + n + name.substring(dot));
            }
            out = Uri.fromFile(dst);
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_PARTIAL, out.toString()).commit();
        return out;
    }

    /** 公開寫好的檔案，回傳實際位置（同名時系統會自動改名，所以要查回來）。 */
    private String publish(Uri out) {
        // 先移除「半成品」紀錄再公開：就算剛好在這時被中止，下次啟動也不會誤刪已完成的檔案
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().remove(KEY_PARTIAL).commit();
        String where = out.getPath();
        if (!"file".equals(out.getScheme())) {
            ContentValues done = new ContentValues();
            done.put("is_pending", 0);
            if (getContentResolver().update(out, done, null, null) < 1) {
                throw new IllegalStateException("無法公開輸出檔");
            }
            where = "Movies/MyCutter";
            try (Cursor c = getContentResolver().query(out,
                    new String[]{MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) where += "/" + c.getString(0);
            } catch (RuntimeException ignored) { }
        }
        return where;
    }

    /** 刪除未完成的輸出；刪除失敗時保留紀錄，下次啟動再試。 */
    private static void deleteOutput(Context c, Uri out) {
        try {
            if ("file".equals(out.getScheme())) {
                File f = new File(out.getPath());
                if (f.exists() && !f.delete()) throw new IllegalStateException("無法刪除 " + f);
            } else {
                c.getContentResolver().delete(out, null, null);
            }
            c.getSharedPreferences(PREFS, MODE_PRIVATE).edit().remove(KEY_PARTIAL).commit();
        } catch (RuntimeException e) {
            AppLog.e("EXPORT", "清除未完成的輸出失敗 " + out, e);
        }
    }
}
