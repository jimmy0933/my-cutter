package android.media;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/** 記憶體版的 extractor：sample 依解碼順序存放，seek 模仿 MP4 會先換算成 timescale 再捨去的行為。 */
public class MediaExtractor {
    public static final int SAMPLE_FLAG_SYNC = 1, SEEK_TO_PREVIOUS_SYNC = 0, SEEK_TO_NEXT_SYNC = 1;

    public static class Track {
        public MediaFormat format;
        public long timescale;
        /** 顯示時間（timescale 單位），依解碼順序。 */
        public long[] cts;
        public boolean[] sync;
        private boolean selected;
        private int pos;

        public long us(int i) { return cts[i] * 1_000_000 / timescale; }
    }

    public final List<Track> tracks = new ArrayList<>();
    /** 讀取與定位次數，用來確認沒有整條掃過。 */
    public long reads;
    /** 模擬 SEEK_TO_NEXT_SYNC 不可靠的檔案。 */
    public boolean brokenSeek;

    private int current() {
        int best = -1;
        for (int i = 0; i < tracks.size(); i++) {
            Track t = tracks.get(i);
            if (!t.selected || t.pos >= t.cts.length) continue;
            if (best < 0 || t.us(t.pos) < tracks.get(best).us(tracks.get(best).pos)) best = i;
        }
        return best;
    }

    public void setDataSource(java.io.FileDescriptor fd) { }
    public void release() { }
    public int getTrackCount() { return tracks.size(); }
    public MediaFormat getTrackFormat(int i) { return tracks.get(i).format; }
    public void unselectTrack(int i) { tracks.get(i).selected = false; }
    public int getSampleTrackIndex() { return current(); }

    public void selectTrack(int i) {
        Track t = tracks.get(i);
        if (t.selected) return;
        t.selected = true;
        t.pos = 0;
    }

    public long getSampleTime() {
        int c = current();
        return c < 0 ? -1 : tracks.get(c).us(tracks.get(c).pos);
    }

    public int getSampleFlags() {
        int c = current();
        return c < 0 ? -1 : tracks.get(c).sync[tracks.get(c).pos] ? SAMPLE_FLAG_SYNC : 0;
    }

    public boolean advance() {
        int c = current();
        if (c < 0) return false;
        tracks.get(c).pos++;
        reads++;
        return current() >= 0;
    }

    public int readSampleData(ByteBuffer b, int offset) {
        int c = current();
        if (c < 0) return -1;
        ByteBuffer.wrap(b.array()).putLong(tracks.get(c).cts[tracks.get(c).pos]);
        return 8;
    }

    public void seekTo(long us, int mode) {
        reads++;
        for (Track t : tracks) if (t.selected) t.pos = mode == SEEK_TO_NEXT_SYNC ? next(t, us) : previous(t, us);
    }

    private int next(Track t, long us) {
        long ticks = us * t.timescale / 1_000_000;
        int best = -1;
        for (int i = 0; i < t.cts.length; i++) {
            if (t.cts[i] >= ticks && (best < 0 || t.cts[i] < t.cts[best])) best = i;
        }
        if (best < 0 || brokenSeek) return t.cts.length;
        while (best < t.cts.length && !t.sync[best]) best++;
        return best;
    }

    private int previous(Track t, long us) {
        int best = 0;
        for (int i = 0; i < t.cts.length; i++) if (t.us(i) <= us && t.cts[i] > t.cts[best]) best = i;
        while (best > 0 && !t.sync[best]) best--;
        return best;
    }
}
