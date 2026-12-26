package com.jimmy.cutter;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 無損剪輯：只做 stream copy（MediaExtractor -> MediaMuxer），不解碼、不重新編碼。
 * 起點必須是關鍵幀，片段會依序接在一起，輸出為同編碼（MP4 / WebM）。
 * 只保留第一條影片軌與使用者勾選的音軌，其餘軌道與 metadata 一律丟棄以瘦身。
 */
public final class Cutter {
    public interface Progress {
        void onProgress(float fraction);
        /** 回傳 true 會中止匯出並丟出 {@link Cancelled}。 */
        boolean isCancelled();
    }

    public static final class Cancelled extends Exception {
        Cancelled() { super("已取消"); }
    }

    /** 音訊一筆的長度，取得兩筆以上後會改用實際間隔。 */
    private static final long DEFAULT_AUDIO_US = 23_000L;
    /** 等待影片確定結尾時，音訊最多往後暫存多久。 */
    private static final long MAX_AUDIO_TAIL_US = 2_000_000L;
    /** 終點之後最多往後找幾幀，看有沒有顯示時間仍在終點之前的 B-frame。 */
    private static final int MAX_TAIL = 16;

    private Cutter() {}

    /** 終點附近先暫存、還沒決定要不要寫入的 sample。 */
    private static final class Held {
        ByteBuffer data;
        int track, size, flags;
        long time;
    }

    /**
     * @param segments 每個元素 {startUs, endUs}，startUs 應為關鍵幀時間；endUs 含該時間點
     * @param mux      尚未 start 的 muxer；無論成功或失敗，本方法都會 release
     */
    public static void cut(Context ctx, Uri src, VideoInfo info, List<long[]> segments,
                           Set<Integer> audioKeep, MediaMuxer mux, Progress cb) throws Exception {
        long t0 = System.currentTimeMillis();
        AppLog.i("CUT", "開始匯出 segments=" + segments.size() + " audioKeep=" + audioKeep
                + " container=" + info.containerMime + " rotation=" + info.rotation
                + " 輸入大小=" + info.sizeBytes);
        for (int k = 0; k < segments.size(); k++) {
            long[] sg = segments.get(k);
            AppLog.i("CUT", "  片段" + (k + 1) + " " + sg[0] + "us -> " + sg[1] + "us");
        }

        MediaExtractor ex = new MediaExtractor();
        boolean started = false, ok = false;
        try (ParcelFileDescriptor pfd = ctx.getContentResolver().openFileDescriptor(src, "r")) {
            if (pfd == null) throw new IllegalStateException("無法開啟檔案");
            ex.setDataSource(pfd.getFileDescriptor());
            Session s = new Session(ex, mux, cb, info.frameUs);
            s.addTracks(audioKeep);
            if (info.rotation != 0) mux.setOrientationHint(info.rotation);
            mux.start();
            started = true;
            s.run(segments);
            ok = true;
        } finally {
            ex.release();
            try {
                // stop() 會寫入影片索引；失敗代表輸出檔是壞的，必須回報，不能當成完成
                if (started) mux.stop();
            } catch (RuntimeException e) {
                if (ok) {
                    AppLog.e("CUT", "mux.stop 失敗", e);
                    throw new IllegalStateException("寫入影片索引失敗，輸出檔不完整", e);
                }
            } finally {
                try { mux.release(); } catch (RuntimeException ignored) { }
            }
        }
        AppLog.i("CUT", "寫入完成 耗時=" + (System.currentTimeMillis() - t0) + "ms");
    }

    /** 一次匯出的狀態（非 private 以便測試）。 */
    static final class Session {
        final MediaExtractor ex;
        final MediaMuxer mux;
        final Progress cb;
        final int n;
        final int[] map;
        final long[] lastOut;
        /** 每軌一筆 sample 的長度。 */
        final long[] sampleUs;
        final long frameUs;
        final MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        int videoTrack = -1, bufSize = 8 << 20;
        long written;

        // 目前片段的狀態
        int segNo;
        long segStart, offset;
        int[] cnt;
        long[] lastRel;

        Session(MediaExtractor ex, MediaMuxer mux, Progress cb, long frameUs) {
            this.ex = ex;
            this.mux = mux;
            this.cb = cb;
            this.frameUs = frameUs;
            n = ex.getTrackCount();
            map = new int[n];
            Arrays.fill(map, -1);
            lastOut = new long[n];
            Arrays.fill(lastOut, Long.MIN_VALUE);
            sampleUs = new long[n];
            Arrays.fill(sampleUs, DEFAULT_AUDIO_US);
        }

        void addTracks(Set<Integer> audioKeep) {
            for (int i = 0; i < n; i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = String.valueOf(f.getString(MediaFormat.KEY_MIME));
                boolean take = false;
                if (mime.startsWith("video/") && videoTrack < 0) { videoTrack = i; take = true; }
                else if (mime.startsWith("audio/") && audioKeep.contains(i)) { take = true; }
                if (!take) continue;
                map[i] = mux.addTrack(f);
                if (i == videoTrack) {
                    sampleUs[i] = frameUs;
                } else if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                    sampleUs[i] = 1024 * 1_000_000L / Math.max(1, f.getInteger(MediaFormat.KEY_SAMPLE_RATE));
                }
                AppLog.i("CUT", "  加入軌道 src=" + i + " -> mux=" + map[i] + " " + f);
                if (f.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                    bufSize = Math.max(bufSize, f.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE));
                }
            }
            if (videoTrack < 0) throw new IllegalStateException("找不到影片軌");
        }

        void run(List<long[]> segments) throws Cancelled {
            long total = 0, doneUs = 0;
            for (long[] s : segments) total += Math.max(1, s[1] - s[0]);
            ByteBuffer buf = ByteBuffer.allocate(bufSize);
            for (long[] seg : segments) {
                segNo++;
                segStart = seg[0];
                cnt = new int[n];
                lastRel = new long[n];
                copySegment(seg[1], buf, doneUs, total);

                // 下一段接在本段最晚結束的那一軌之後：不重疊，也不多留空白
                long segLen = 0;
                StringBuilder sb = new StringBuilder();
                for (int k = 0; k < n; k++) {
                    if (map[k] < 0) continue;
                    if (cnt[k] > 0) segLen = Math.max(segLen, lastRel[k] + sampleUs[k]);
                    sb.append(" 軌").append(k).append(":").append(cnt[k]).append("筆/last=").append(lastRel[k]);
                }
                AppLog.i("CUT", "  片段" + segNo + "完成" + sb + " offset=" + offset);
                offset += segLen;
                doneUs += Math.max(1, seg[1] - seg[0]);
            }
        }

        private void copySegment(long end, ByteBuffer buf, long doneUs, long total) throws Cancelled {
            int remaining = 0;
            for (int i = 0; i < n; i++) if (map[i] >= 0) { ex.selectTrack(i); remaining++; }
            ex.seekTo(segStart, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            List<Held> held = new ArrayList<>(), heldAudio = new ArrayList<>();
            boolean videoDone = false;
            long audioLimit = end + 1; // 影片確定結尾後，會延長到最後一幀結束
            long[] prev = new long[n];
            Arrays.fill(prev, -1);
            while (remaining > 0) {
                if (cb.isCancelled()) throw new Cancelled();
                int ti = ex.getSampleTrackIndex();
                if (ti < 0) break;
                long t = ex.getSampleTime();
                boolean sync = (ex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0;
                if (t < segStart) { ex.advance(); continue; }

                if (ti != videoTrack) {
                    long gap = t - prev[ti];
                    if (prev[ti] >= 0 && gap > 0 && gap < 200_000L) sampleUs[ti] = gap;
                    prev[ti] = t;
                    if (!fits(ti, t, audioLimit)) {
                        // 影片可能因 B-frame 比終點多幾幀，先留著聲音，等影片結尾確定後補齊
                        if (!videoDone && t <= end + MAX_AUDIO_TAIL_US) {
                            heldAudio.add(hold(ti, t, buf));
                            ex.advance();
                        } else {
                            remaining--;
                            ex.unselectTrack(ti); // 已結束的軌不必再讀
                        }
                        continue;
                    }
                } else if (t > end) {
                    // 影片是解碼順序：終點之後的參考幀後面，可能還有要顯示在終點之前的 B-frame，
                    // 所以先留著，等確認有人需要它才寫入。遇到下一個關鍵幀就不再往後找。
                    if (!sync && held.size() < MAX_TAIL) {
                        held.add(hold(ti, t, buf));
                        ex.advance();
                    } else {
                        remaining--;
                        ex.unselectTrack(ti);
                        videoDone = true;
                        audioLimit = Math.max(audioLimit, segStart + lastRel[ti] + frameUs);
                        flushAudio(heldAudio, audioLimit);
                    }
                    continue;
                } else if (!held.isEmpty()) {
                    for (Held h : held) write(ti, h.data, h.size, h.time, h.flags);
                    held.clear();
                }
                int size = ex.readSampleData(buf, 0);
                if (size < 0) break;
                write(ti, buf, size, t, sync ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                if (ti == videoTrack) cb.onProgress(Math.min(1f, (doneUs + (t - segStart)) / (float) total));
                ex.advance();
            }
            if (!videoDone) { // 讀到檔尾
                flushAudio(heldAudio, Math.max(audioLimit, segStart + lastRel[videoTrack] + frameUs));
            }
        }

        /** 這筆聲音是否有一半以上落在 limit 之前。 */
        private boolean fits(int ti, long t, long limit) { return t + sampleUs[ti] / 2 <= limit; }

        private void flushAudio(List<Held> list, long limit) {
            for (Held h : list) if (fits(h.track, h.time, limit)) write(h.track, h.data, h.size, h.time, h.flags);
            list.clear();
        }

        private Held hold(int ti, long t, ByteBuffer buf) {
            Held h = new Held();
            h.track = ti;
            h.flags = ti == videoTrack ? 0 : MediaCodec.BUFFER_FLAG_KEY_FRAME;
            h.size = Math.max(0, ex.readSampleData(buf, 0));
            h.data = ByteBuffer.wrap(Arrays.copyOf(buf.array(), h.size));
            h.time = t;
            return h;
        }

        private void write(int ti, ByteBuffer data, int size, long t, int flags) {
            long outPts = t - segStart + offset;
            // 音訊等非影片軌必須嚴格遞增（影片有 B-frame，不在此限）
            if (ti != videoTrack && lastOut[ti] != Long.MIN_VALUE && outPts <= lastOut[ti]) outPts = lastOut[ti] + 1;
            lastOut[ti] = Math.max(lastOut[ti], outPts);
            bi.set(0, size, outPts, flags);
            try {
                mux.writeSampleData(map[ti], data, bi);
            } catch (RuntimeException we) {
                AppLog.e("CUT", String.format(Locale.US,
                        "writeSampleData 失敗 seg=%d track=%d(mux %d) srcT=%d outPts=%d size=%d flags=%d offset=%d "
                                + "cnt=%d lastRel=%d 已寫入=%d 剩餘空間=%d", segNo, ti, map[ti], t, outPts, size,
                        flags, offset, cnt[ti], lastRel[ti], written, ExportService.freeBytes()), we);
                throw we;
            }
            written += size;
            cnt[ti]++;
            lastRel[ti] = Math.max(lastRel[ti], t - segStart);
        }
    }
}
