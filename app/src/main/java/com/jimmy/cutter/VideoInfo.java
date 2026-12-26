package com.jimmy.cutter;

import android.content.Context;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 影片分析結果：軌道資訊、關鍵幀時間表、檔案大小。 */
public class VideoInfo {
    public long sizeBytes;
    public long durationUs;
    public int rotation;
    public String containerMime = "";
    public String description = "";
    /** 原始檔名（含副檔名），查不到時為 null。 */
    public String displayName;
    /** 音軌的 extractor 索引與顯示說明（同序）。 */
    public List<Integer> audioTracks = new ArrayList<>();
    public List<String> audioDesc = new ArrayList<>();
    /** 與 audioTracks 同序：這台手機的 muxer 能不能寫入該音軌。 */
    public List<Boolean> audioSupported = new ArrayList<>();
    /** 影片編碼能否無損寫入 MP4 或 WebM。 */
    public boolean videoSupported = true;
    /** 輸出容器：true = WebM，false = MP4。 */
    public boolean outWebm;
    /** 一幀的大約長度，用於逐幀移動與「終點含目前這一幀」。 */
    public long frameUs = 33_333L;
    /** 影片軌最後一幀的時間；再往後定位播放器就沒有畫面可顯示。 */
    public long lastFrameUs;
    /** 影片軌的關鍵幀（sync sample）時間，單位微秒，遞增。 */
    public long[] keyframes = new long[0];

    public static VideoInfo analyze(Context ctx, Uri uri) throws Exception {
        VideoInfo info = new VideoInfo();
        try (android.database.Cursor c = ctx.getContentResolver().query(uri,
                new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) info.displayName = c.getString(0);
        } catch (Exception ignored) { }
        if (info.displayName == null) info.displayName = uri.getLastPathSegment();
        try (ParcelFileDescriptor pfd = ctx.getContentResolver().openFileDescriptor(uri, "r")) {
            if (pfd == null) throw new IllegalStateException("無法開啟檔案");
            info.sizeBytes = pfd.getStatSize();

            MediaMetadataRetriever mmr = new MediaMetadataRetriever();
            try {
                mmr.setDataSource(pfd.getFileDescriptor());
                String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                String r = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
                String m = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE);
                if (d != null) info.durationUs = Long.parseLong(d) * 1000L;
                if (r != null) info.rotation = Integer.parseInt(r);
                if (m != null) info.containerMime = m;
            } finally {
                mmr.release();
            }

            MediaExtractor ex = new MediaExtractor();
            try {
                ex.setDataSource(pfd.getFileDescriptor());
                StringBuilder sb = new StringBuilder();
                int video = -1;
                for (int i = 0; i < ex.getTrackCount(); i++) {
                    MediaFormat f = ex.getTrackFormat(i);
                    String mime = f.getString(MediaFormat.KEY_MIME);
                    sb.append("軌道").append(i).append(": ").append(mime);
                    if (mime.startsWith("video/")) {
                        if (video < 0) video = i;
                        sb.append(String.format(Locale.US, " %dx%d",
                                f.getInteger(MediaFormat.KEY_WIDTH), f.getInteger(MediaFormat.KEY_HEIGHT)));
                    } else if (mime.startsWith("audio/")) {
                        StringBuilder ad = new StringBuilder(mime.substring(6));
                        if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            ad.append(' ').append(f.getInteger(MediaFormat.KEY_SAMPLE_RATE)).append("Hz");
                            sb.append(" ").append(f.getInteger(MediaFormat.KEY_SAMPLE_RATE)).append("Hz");
                        }
                        if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            ad.append(' ').append(f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)).append("ch");
                        }
                        if (f.containsKey(MediaFormat.KEY_LANGUAGE)) {
                            ad.append(' ').append(f.getString(MediaFormat.KEY_LANGUAGE));
                        }
                        info.audioTracks.add(i);
                        info.audioDesc.add(ad.toString());
                    }
                    sb.append('\n');
                }
                info.description = sb.toString().trim();
                if (video < 0) throw new IllegalStateException("找不到影片軌");
                info.checkOutput(ctx, ex, video);

                ex.selectTrack(video);
                info.scanKeyframes(ex);
                if (info.durationUs <= 0) { // metadata 沒有長度，改用軌道資訊或最後一幀
                    for (int i = 0; i < ex.getTrackCount(); i++) {
                        MediaFormat f = ex.getTrackFormat(i);
                        if (f.containsKey(MediaFormat.KEY_DURATION)) {
                            info.durationUs = Math.max(info.durationUs, f.getLong(MediaFormat.KEY_DURATION));
                        }
                    }
                    info.durationUs = Math.max(info.durationUs, info.lastFrameUs + info.frameUs);
                    AppLog.i("LOAD", "metadata 沒有影片長度，改用 " + info.durationUs + "us");
                }
            } finally {
                ex.release();
            }
        }
        return info;
    }

    // ------------------------------------------------------------ 輸出相容性

    /** 實際問這台手機的 MediaMuxer 收不收每一條軌道，匯出前就能標示出來。 */
    private void checkOutput(Context ctx, MediaExtractor ex, int video) {
        MediaFormat vf = ex.getTrackFormat(video);
        outWebm = containerMime.contains("webm");
        if (!canMux(ctx, vf, outWebm)) {
            if (canMux(ctx, vf, !outWebm)) outWebm = !outWebm;
            else videoSupported = false;
        }
        for (int i : audioTracks) audioSupported.add(canMux(ctx, ex.getTrackFormat(i), outWebm));
        AppLog.i("LOAD", "輸出容器=" + (outWebm ? "webm" : "mp4") + " 影片可寫入=" + videoSupported
                + " 音軌可寫入=" + audioSupported);
    }

    private static boolean canMux(Context ctx, MediaFormat f, boolean webm) {
        java.io.File tmp = new java.io.File(ctx.getCacheDir(), "probe_" + System.nanoTime());
        MediaMuxer mux;
        try {
            mux = new MediaMuxer(tmp.getPath(), webm ? MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
                    : MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        } catch (Exception e) {
            return true; // 測試本身失敗，不下結論，留給匯出時處理
        }
        try {
            mux.addTrack(f);
            return true;
        } catch (RuntimeException e) {
            return false;
        } finally {
            try { mux.release(); } catch (RuntimeException ignored) { }
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    // ------------------------------------------------------------ 關鍵幀

    private static final int PROBE_SAMPLES = 600;

    /** 呼叫前必須已選取影片軌，且停在第一個 sample。 */
    void scanKeyframes(MediaExtractor ex) {
        long t0 = System.currentTimeMillis();
        List<Long> head = new ArrayList<>();
        List<Long> times = new ArrayList<>();
        boolean more = true;
        while (more && times.size() < PROBE_SAMPLES) {
            long t = ex.getSampleTime();
            if (t < 0) { more = false; break; }
            times.add(t);
            lastFrameUs = Math.max(lastFrameUs, t);
            if (isSync(ex)) head.add(t);
            more = ex.advance();
        }
        frameUs = medianGap(times);

        String how = "完整掃描";
        List<Long> kf = null;
        if (!more) {
            kf = head; // 短片，開頭那段就已經讀完
        } else if (containerMime.contains("mp4") || containerMime.contains("quicktime")
                || containerMime.contains("3gpp")) {
            kf = jumpScan(ex, head);
            if (kf != null) how = "跳躍掃描";
        }
        if (kf == null) {
            kf = new ArrayList<>();
            ex.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            do {
                long t = ex.getSampleTime();
                lastFrameUs = Math.max(lastFrameUs, t);
                if (isSync(ex)) kf.add(t);
            } while (ex.advance());
        }
        keyframes = new long[kf.size()];
        for (int i = 0; i < keyframes.length; i++) keyframes[i] = kf.get(i);
        java.util.Arrays.sort(keyframes);
        AppLog.i("LOAD", how + " 關鍵幀=" + keyframes.length + " 一幀=" + frameUs + "us 耗時="
                + (System.currentTimeMillis() - t0) + "ms");
    }

    private static boolean isSync(MediaExtractor ex) {
        return (ex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0;
    }

    /**
     * 用 seek 一路跳到下一個關鍵幀，不必讀完整條影片軌。
     * 會用逐筆讀過的開頭（head）與最後一段核對；只要對不上就回傳 null，由呼叫端改用完整掃描。
     */
    private List<Long> jumpScan(MediaExtractor ex, List<Long> head) {
        // 關鍵幀很密（例如全 I-frame）時跳躍沒有好處
        if (head.isEmpty() || head.size() > PROBE_SAMPLES / 4) return null;
        List<Long> kf = new ArrayList<>();
        long t = head.get(0);
        kf.add(t);
        while (true) {
            long next = -1;
            // 時間會被換算成檔案的 timescale，差距太小會跳回同一幀，所以逐步加大
            for (long step = 2000; step <= 2_000_000L; step *= 2) {
                ex.seekTo(t + step, MediaExtractor.SEEK_TO_NEXT_SYNC);
                next = ex.getSampleTime();
                if (next < 0 || next > t) break;
            }
            if (next < 0) break;
            if (next <= t) break;
            if (!isSync(ex)) return null;
            kf.add(next);
            t = next;
        }
        if (kf.size() < head.size() || !kf.subList(0, head.size()).equals(head)) return null;
        // 從最後一個關鍵幀讀到檔尾，確認後面真的沒有了
        ex.seekTo(t, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        if (ex.getSampleTime() != t) return null;
        lastFrameUs = Math.max(lastFrameUs, t);
        while (ex.advance()) {
            if (isSync(ex)) return null;
            lastFrameUs = Math.max(lastFrameUs, ex.getSampleTime());
        }
        return kf;
    }

    private static long medianGap(List<Long> times) {
        if (times.size() < 2) return 33_333L;
        List<Long> a = new ArrayList<>(times);
        java.util.Collections.sort(a);
        long[] gaps = new long[a.size() - 1];
        for (int i = 0; i < gaps.length; i++) gaps[i] = a.get(i + 1) - a.get(i);
        java.util.Arrays.sort(gaps);
        return Math.max(1000L, Math.min(1_000_000L, gaps[gaps.length / 2]));
    }

    /** 回傳 <= timeUs 的最近關鍵幀；若沒有則回傳第一個關鍵幀。 */
    public long snapBack(long timeUs) {
        if (keyframes.length == 0) return 0;
        long best = keyframes[0];
        for (long k : keyframes) {
            if (k <= timeUs) best = k; else break;
        }
        return best;
    }

    /** 回傳 > timeUs 的下一個關鍵幀；沒有則 -1。 */
    public long nextKeyframe(long timeUs) {
        for (long k : keyframes) if (k > timeUs) return k;
        return -1;
    }

    /** 回傳 < timeUs 的上一個關鍵幀；沒有則 -1。 */
    public long prevKeyframe(long timeUs) {
        long best = -1;
        for (long k : keyframes) {
            if (k < timeUs) best = k; else break;
        }
        return best;
    }
}
