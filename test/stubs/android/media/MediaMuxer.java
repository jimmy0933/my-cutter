package android.media;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/** 只把寫入的 sample 記下來。內容的前 8 bytes 是來源 sample 的識別碼（見 MediaExtractor 替身）。 */
public class MediaMuxer {
    public static class OutputFormat {
        public static final int MUXER_OUTPUT_MPEG_4 = 0, MUXER_OUTPUT_WEBM = 1;
    }

    public static class Written {
        public int track, flags;
        public long pts, id;
    }

    public final List<Written> out = new ArrayList<>();
    private int tracks;

    public MediaMuxer() { }
    public MediaMuxer(String path, int format) { }
    public int addTrack(MediaFormat f) { return tracks++; }
    public void setOrientationHint(int degrees) { }
    public void start() { }
    public void stop() { }
    public void release() { }

    public void writeSampleData(int track, ByteBuffer b, MediaCodec.BufferInfo info) {
        Written w = new Written();
        w.track = track;
        w.flags = info.flags;
        w.pts = info.presentationTimeUs;
        w.id = ByteBuffer.wrap(b.array(), 0, 8).getLong();
        out.add(w);
    }
}
