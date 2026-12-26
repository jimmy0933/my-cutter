package android.media;

public class MediaFormat {
    public static final String KEY_MIME = "mime", KEY_MAX_INPUT_SIZE = "max-input-size", KEY_WIDTH = "width",
            KEY_HEIGHT = "height", KEY_SAMPLE_RATE = "sample-rate", KEY_CHANNEL_COUNT = "channel-count",
            KEY_LANGUAGE = "language", KEY_DURATION = "durationUs";
    private final String mime;

    public MediaFormat(String mime) { this.mime = mime; }
    public String getString(String key) { return mime; }
    public boolean containsKey(String key) { return false; }
    public int getInteger(String key) { return 0; }
    public long getLong(String key) { return 0; }
}
