package com.jimmy.cutter;

/** 時間軸目前顯示的範圍（縮放與平移），單位微秒。 */
final class TimeWindow {
    private static final long MIN_LEN_US = 1_000_000L;

    private long duration = 1;
    long start, len = 1;

    void reset(long durationUs) {
        duration = Math.max(1, durationUs);
        start = 0;
        len = duration;
    }

    boolean zoomed() { return len < duration; }

    double startRatio() { return start / (double) duration; }

    double lenRatio() { return len / (double) duration; }

    double fraction(long us) { return (us - start) / (double) len; }

    long timeAt(double fraction) { return clamp(start + (long) (fraction * len), 0, duration); }

    /** 以畫面上 focus（0~1）的位置為中心縮放，factor > 1 為放大；該位置的時間保持不動。 */
    void zoom(double factor, double focus) {
        double anchor = start + focus * len;
        len = clamp((long) (len / factor), Math.min(MIN_LEN_US, duration), duration);
        start = clamp((long) (anchor - focus * len), 0, duration - len);
    }

    /** 平移，fraction 為目前寬度的比例；回傳是否真的有移動。 */
    boolean pan(double fraction) {
        long old = start;
        start = clamp(start + (long) (fraction * len), 0, duration - len);
        return start != old;
    }

    /** 若該時間不在畫面內，移動範圍讓它出現在靠左處。 */
    void reveal(long us) {
        // 位置以毫秒取整，邊緣差 1ms 不算離開
        if (us < start - 1000 || us > start + len + 1000) start = clamp(us - len / 10, 0, duration - len);
    }

    private static long clamp(long v, long lo, long hi) { return Math.max(lo, Math.min(hi, v)); }
}
