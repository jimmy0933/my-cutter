package com.jimmy.cutter;

import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/** 剪輯核心的測試，在一般 JVM 上用替身類別執行：./test.sh */
public final class CoreTest {
    private static int failed;
    /** AAC 48kHz 一筆約 21.3ms，不能切開。 */
    private static final long AAC_US = 21_334;

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "ok    " : "FAIL  ") + what);
        if (!ok) failed++;
    }

    // ------------------------------------------------------------ 測試素材

    private static final int NO_B = 0, CLOSED_GOP = 1, OPEN_GOP = 2;

    /** 每格 d 個 tick；有 B-frame 時解碼順序為 I P B B P B B…。 */
    private static MediaExtractor.Track video(long timescale, long d, int frames, int gop, int kind) {
        List<long[]> l = new ArrayList<>();
        if (kind == NO_B) {
            for (int i = 0; i < frames; i++) l.add(new long[]{i, i % gop == 0 ? 1 : 0});
        } else {
            l.add(new long[]{0, 1});
            for (int i = 3; i < frames; i += 3) {
                long[] ref = {i, i % gop == 0 ? 1 : 0}, b1 = {i - 2, 0}, b2 = {i - 1, 0};
                boolean refLast = ref[1] == 1 && kind == CLOSED_GOP;
                l.addAll(refLast ? Arrays.asList(b1, b2, ref) : Arrays.asList(ref, b1, b2));
            }
        }
        return track("video/avc", timescale, d, l);
    }

    private static MediaExtractor.Track audio(int samples) {
        List<long[]> l = new ArrayList<>();
        for (int i = 0; i < samples; i++) l.add(new long[]{i, 1});
        return track("audio/mp4a-latm", 48000, 1024, l);
    }

    private static MediaExtractor.Track track(String mime, long timescale, long d, List<long[]> l) {
        MediaExtractor.Track t = new MediaExtractor.Track();
        t.format = new MediaFormat(mime);
        t.timescale = timescale;
        t.cts = new long[l.size()];
        t.sync = new boolean[l.size()];
        for (int i = 0; i < l.size(); i++) {
            t.cts[i] = l.get(i)[0] * d;
            t.sync[i] = l.get(i)[1] == 1;
        }
        return t;
    }

    // ------------------------------------------------------------ 關鍵幀掃描

    private static void scan(String name, MediaExtractor.Track v, boolean brokenSeek, boolean expectFast) {
        MediaExtractor ex = new MediaExtractor();
        ex.tracks.add(v);
        ex.selectTrack(0);
        ex.brokenSeek = brokenSeek;
        VideoInfo info = new VideoInfo();
        info.containerMime = "video/mp4";
        info.scanKeyframes(ex);

        List<Long> want = new ArrayList<>(), got = new ArrayList<>();
        long last = 0;
        for (int i = 0; i < v.cts.length; i++) {
            if (v.sync[i]) want.add(v.us(i));
            last = Math.max(last, v.us(i));
        }
        for (long k : info.keyframes) got.add(k);
        check(got.equals(want), "掃描 " + name + "：關鍵幀 " + got.size() + "/" + want.size());
        check(info.lastFrameUs == last, "掃描 " + name + "：最後一幀");
        if (expectFast) check(ex.reads < v.cts.length / 2, "掃描 " + name + "：沒有整條讀過 " + ex.reads);
    }

    // ------------------------------------------------------------ 剪輯

    private static void cut(String name, MediaExtractor.Track v, int audioSamples, long[]... segs) throws Exception {
        MediaExtractor ex = new MediaExtractor();
        ex.tracks.add(v);
        ex.tracks.add(audio(audioSamples));
        MediaMuxer mux = new MediaMuxer();
        long[] sorted = v.cts.clone();
        Arrays.sort(sorted);
        long frame = sorted[1] * 1_000_000 / v.timescale;
        Cutter.Session s = new Cutter.Session(ex, mux, new Cutter.Progress() {
            @Override public void onProgress(float f) { }
            @Override public boolean isCancelled() { return false; }
        }, frame);
        s.addTracks(new HashSet<>(Arrays.asList(1)));
        s.run(Arrays.asList(segs));

        Map<Long, Integer> have = new HashMap<>(), need = new HashMap<>();
        List<Long> vp = new ArrayList<>(), ap = new ArrayList<>();
        for (MediaMuxer.Written w : mux.out) {
            (w.track == 0 ? vp : ap).add(w.pts);
            if (w.track == 0) have.merge(w.id, 1, Integer::sum);
        }
        int wanted = 0;
        for (long[] g : segs) {
            for (int i = 0; i < v.cts.length; i++) {
                if (v.us(i) < g[0] || v.us(i) > g[1]) continue;
                need.merge(v.cts[i], 1, Integer::sum);
                wanted++;
            }
        }
        boolean complete = true;
        for (Map.Entry<Long, Integer> e : need.entrySet()) complete &= have.getOrDefault(e.getKey(), 0) >= e.getValue();
        check(complete, "剪輯 " + name + "：範圍內的幀都在");
        check(vp.size() - wanted <= 3 * segs.length, "剪輯 " + name + "：多出的幀 " + (vp.size() - wanted));

        // 影片是解碼順序，排序後檢查；聲音必須本來就遞增
        Set<Long> unique = new HashSet<>(vp);
        check(unique.size() == vp.size(), "剪輯 " + name + "：影片時間戳不重複");
        Collections.sort(vp);
        long[] vg = gaps(vp), ag = gaps(ap);
        check(vg[1] <= 2 * frame + AAC_US / 2, "剪輯 " + name + "：畫面最大間隔 " + vg[1]);
        check(ag[0] >= AAC_US - 2, "剪輯 " + name + "：聲音不重疊、不倒退 " + ag[0]);
        // 前段最多少半筆、後段最多晚一筆，加上本身一筆
        if (audioSamples > 1000) check(ag[1] <= AAC_US * 5 / 2, "剪輯 " + name + "：聲音最大間隔 " + ag[1]);
    }

    private static long[] gaps(List<Long> a) {
        long min = Long.MAX_VALUE, max = 0;
        for (int i = 1; i < a.size(); i++) {
            min = Math.min(min, a.get(i) - a.get(i - 1));
            max = Math.max(max, a.get(i) - a.get(i - 1));
        }
        return new long[]{min, max};
    }

    // ------------------------------------------------------------ 時間軸與日誌

    private static void timeWindow() {
        TimeWindow w = new TimeWindow();
        w.reset(3_600_000_000L);
        long at = w.timeAt(0.3);
        w.zoom(8, 0.3);
        check(Math.abs(w.timeAt(0.3) - at) < 5 && w.len == 450_000_000L, "縮放：焦點時間不動");
        w.zoom(1e9, 0.5);
        check(w.len == 1_000_000, "縮放：最細 1 秒");
        w.reveal(3_599_999_999L);
        check(w.fraction(3_599_999_999L) >= 0 && w.fraction(3_599_999_999L) <= 1, "縮放：移到片尾");
        check(!w.pan(5) && w.start + w.len == 3_600_000_000L, "縮放：平移不超出片尾");
        w.zoom(1e-9, 0.9);
        check(!w.zoomed() && w.start == 0, "縮放：縮到最小還原");
        w.reset(0);
        check(w.timeAt(1) == 1, "縮放：沒有長度也不會出錯");
        Random r = new Random(1);
        w.reset(5_400_000_000L);
        boolean ok = true;
        for (int i = 0; i < 100_000; i++) {
            if (r.nextBoolean()) w.zoom(0.5 + r.nextDouble() * 1.5, r.nextDouble());
            else w.pan(r.nextDouble() * 2 - 1);
            ok &= w.start >= 0 && w.start + w.len <= 5_400_000_000L && w.len >= 1_000_000;
        }
        check(ok, "縮放：隨機操作都在範圍內");
    }

    private static void log() {
        String a = "12-26 10:00:00.000 I/APP 啟動\nmy-cutter 1\n", b = "12-26 10:00:01.000 E/CUT 失敗\nboom\n\tat x\n\tat y\n";
        check(AppLog.newestFirst(a + b, 9999).equals(b + a), "日誌：新的在前，多行內容維持原順序");
        check(AppLog.newestFirst("\tat z\n" + b, 9999).equals(b + "\tat z\n"), "日誌：開頭是被截斷的內容");
        check(AppLog.newestFirst(a + b, 10).equals(b), "日誌：長度上限");
        check(AppLog.newestFirst("", 10).isEmpty(), "日誌：空白");
    }

    private static void draft() {
        Draft d = new Draft();
        d.uri = "content://media/external/video/media/12";
        d.name = "a-b, 測試\n1.mp4";
        d.sizeBytes = 5_000_000_000L;
        d.savedAt = 1_800_000_000_000L;
        d.offer = false;
        d.selStart = 1;
        d.selEnd = 2;
        d.position = 3;
        d.editing = 1;
        d.segments.add(new long[]{0, 1_000_000});
        d.segments.add(new long[]{7_200_000_000L, 7_300_000_000L});
        d.audio = new boolean[]{true, false};
        Draft r = Draft.decode(d.encode());
        check(r != null && r.uri.equals(d.uri) && r.name.equals("a-b, 測試 1.mp4") && r.sizeBytes == d.sizeBytes
                && r.savedAt == d.savedAt && !r.offer && r.selStart == 1 && r.selEnd == 2 && r.position == 3
                && r.editing == 1 && Arrays.deepEquals(r.segments.toArray(), d.segments.toArray())
                && Arrays.equals(r.audio, d.audio), "草稿：存取後內容相同");
        d.audio = new boolean[0];
        d.name = null;
        r = Draft.decode(d.encode());
        check(r != null && r.audio.length == 0 && r.name.isEmpty(), "草稿：沒有音軌或檔名");
        check(Draft.decode(null) == null && Draft.decode("") == null && Draft.decode("2\nx") == null
                && Draft.decode(d.encode().replace("0-1000000", "0-x")) == null
                && Draft.decode(d.encode().replace("0-1000000", "5-5")) == null, "草稿：內容損壞時忽略");
        d.segments.clear();
        check(Draft.decode(d.encode()) == null, "草稿：沒有片段時忽略");
    }

    public static void main(String[] args) throws Exception {
        scan("30fps", video(90000, 3000, 3000, 30, NO_B), false, true);
        scan("60fps timescale 600", video(600, 10, 6000, 60, NO_B), false, true);
        scan("timescale 30", video(30, 1, 3000, 250, NO_B), false, true);
        scan("B-frame closed GOP", video(30000, 1001, 3000, 30, CLOSED_GOP), false, true);
        scan("B-frame open GOP", video(30000, 1001, 3000, 30, OPEN_GOP), false, true);
        scan("240fps", video(90000, 375, 3000, 240, NO_B), false, true);
        scan("全關鍵幀", video(90000, 3000, 3000, 1, NO_B), false, false);
        scan("只有一個關鍵幀", video(90000, 3000, 3000, 9999, NO_B), false, false);
        scan("短片", video(90000, 3000, 100, 30, NO_B), false, false);
        scan("seek 不可靠時改完整掃描", video(90000, 3000, 3000, 30, NO_B), true, false);

        long f = 33_367;
        for (int e = 40; e <= 48; e++) {
            cut("終點在第 " + e + " 幀", video(30000, 1001, 3000, 30, CLOSED_GOP), 4700,
                    new long[]{0, e * 1001L * 1_000_000 / 30000});
        }
        cut("5 段（重複、倒序、到片尾）", video(30000, 1001, 3000, 30, CLOSED_GOP), 4700,
                new long[]{0, 40 * f}, new long[]{2_002_000, 75 * f}, new long[]{0, 40 * f},
                new long[]{10_010_000, 400 * f}, new long[]{3_003_000, 100_100_000});
        cut("聲音比影片短", video(90000, 3000, 3000, 30, NO_B), 20,
                new long[]{0, 2_000_000}, new long[]{3_000_000, 4_000_000});
        cut("60fps 3 段", video(90000, 1500, 6000, 60, NO_B), 4700,
                new long[]{0, 2_016_666}, new long[]{3_000_000, 4_516_666}, new long[]{10_000_000, 11_999_999});
        cut("240fps 3 段", video(90000, 375, 9000, 240, NO_B), 4700,
                new long[]{0, 2_004_166}, new long[]{3_000_000, 4_504_166}, new long[]{10_000_000, 11_999_999});
        timeWindow();
        log();
        draft();
        System.out.println(failed == 0 ? "全部通過" : failed + " 項失敗");
        if (failed > 0) System.exit(1);
    }
}
