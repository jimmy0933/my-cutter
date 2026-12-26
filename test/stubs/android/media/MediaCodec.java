package android.media;

public class MediaCodec {
    public static final int BUFFER_FLAG_KEY_FRAME = 1;

    public static class BufferInfo {
        public int offset, size, flags;
        public long presentationTimeUs;

        public void set(int offset, int size, long timeUs, int flags) {
            this.offset = offset;
            this.size = size;
            this.presentationTimeUs = timeUs;
            this.flags = flags;
        }
    }
}
