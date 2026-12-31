package com.solarized.firedown.utils;
import android.content.Context;
import java.util.Collections;
import java.util.ArrayList;
import java.util.List;
/** Records what the engine asked to publish. */
public final class GalleryPublisher {
    public static final List<String> PUBLISHED = Collections.synchronizedList(new ArrayList<>());
    private GalleryPublisher() {}
    public static void publishIfEnabled(Context context, String filePath, String mimeType) { PUBLISHED.add(filePath); }
}
