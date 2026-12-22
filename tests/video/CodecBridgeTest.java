import android.media.MediaCodec;
import android.media.MediaFormat;
import org.retespice.apk.MediaCodecModern;

public final class CodecBridgeTest {
    static int decode(Object ctx, int[] dst) {
        return MediaCodecModern.decodeFrame(ctx, 1, 3, new byte[4], 0, 4, 2, 2, dst);
    }
    static void check(boolean pass, String name) {
        if (!pass) throw new AssertionError(name);
    }
    public static void main(String[] args) {
        int[] dst = new int[4];
        Object ctx = MediaCodecModern.createContext();
        MediaCodec.capacity = 1;
        check(decode(ctx, dst) == -1 && MediaCodec.releases == 1, "reclaim input on short buffer");
        MediaCodec.capacity = 8;
        MediaCodec.stalls = 2;
        check(decode(ctx, dst) == 1 && MediaCodec.submitted == 1, "retry same input");
        MediaCodec.stalls = 100;
        check(decode(ctx, dst) == -1 && MediaCodec.releases == 2, "bounded input timeout resets");
        MediaCodec.stalls = 0;
        MediaCodec.format = MediaFormat.createVideoFormat("video/avc", 4, 2);
        MediaCodec.format.setInteger("crop-left", 2);
        MediaCodec.format.setInteger("crop-right", 3);
        MediaCodec.output = new byte[]{16,16,-21,-21,16,16,-21,-21,-128,-128,-128,-128};
        check(decode(ctx, dst) == 0 && dst[0] == -1 && dst[3] == -1, "crop and stride");
        MediaCodecModern.destroyAll(ctx);
        MediaCodec.output = new byte[9];
        check(decode(ctx, dst) == -1, "truncated chroma rejected");
        MediaCodecModern.destroyAll(ctx);
        MediaCodec.format.setInteger("stride", Integer.MAX_VALUE);
        check(decode(ctx, dst) == -1, "invalid plane layout");
        MediaCodecModern.destroyAll(ctx);
        check(MediaCodec.returned == 3, "all outputs returned");
        MediaCodec.format.setInteger("stride", 4);
        MediaCodec.output = new byte[]{16,16,-21,-21,16,16,-21,-21,-128,-128,-128,-128};
        MediaCodec.stalls = 1;
        check(decode(ctx, dst) == 0 && MediaCodec.returned == 4, "preserve output from input retry");
        MediaCodecModern.destroyAll(ctx);
        MediaCodec.output = null;
        for (int i = 0; i < 119; i++) check(decode(ctx, dst) == 1, "normal decoder startup");
        check(decode(ctx, dst) == -1, "no indefinite output starvation");
        MediaCodecModern.destroyAll(ctx);
        System.out.println("CodecBridgeTest PASS");
    }
}
