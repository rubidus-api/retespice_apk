package android.media;

import java.nio.ByteBuffer;

public final class MediaCodec {
    public static class BufferInfo { public int size, offset, flags; }
    public static int releases, submitted, stalls, capacity = 8, returned;
    public static byte[] output;
    public static MediaFormat format;
    private int state;
    public static MediaCodec createDecoderByType(String mime) { return new MediaCodec(); }
    public void configure(MediaFormat fmt, android.view.Surface s, MediaCrypto c, int flags) {}
    public void start() {}
    public void stop() {}
    public String getName() { return "test"; }
    public void release() { releases++; }
    public int dequeueInputBuffer(long timeout) { return stalls-- > 0 ? -1 : 0; }
    public ByteBuffer[] getInputBuffers() { return new ByteBuffer[] { ByteBuffer.allocate(capacity) }; }
    public void queueInputBuffer(int index, int offset, int size, long pts, int flags) { submitted++; }
    public int dequeueOutputBuffer(BufferInfo info, long timeout) {
        if (output == null) return -1;
        if (state++ == 0) return -2;
        info.size = output.length;
        return state == 2 ? 0 : -1;
    }
    public void releaseOutputBuffer(int index, boolean render) { returned++; }
    public MediaFormat getOutputFormat() { return format; }
    public ByteBuffer[] getOutputBuffers() { return new ByteBuffer[] { ByteBuffer.wrap(output) }; }
}
