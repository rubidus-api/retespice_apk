package android.media;

import java.util.HashMap;

public final class MediaFormat {
    private final HashMap<String,Integer> values = new HashMap<String,Integer>();
    public static MediaFormat createVideoFormat(String mime, int w, int h) {
        MediaFormat f = new MediaFormat();
        f.setInteger("width", w);
        f.setInteger("height", h);
        return f;
    }
    public boolean containsKey(String k) { return values.containsKey(k); }
    public int getInteger(String k) { return values.get(k); }
    public void setInteger(String k, int v) { values.put(k, v); }
}
