package cn.rokid.bridge;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Handler;
import android.os.Process;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Bounded thumbnail cache and asynchronous cover loader for Android 4.4.
 *
 * Keeps only covers inside the active visible window plus immediate neighbors
 * (hard cap MAX_CACHED_COVERS = 9, 256x256 pre-rounded bitmaps -> ~2.3 MB max)
 * so rapid flipping through a large library cannot OOM the speaker.
 *
 * Every asynchronous result is verified against both sessionId and the current
 * window's trackKey set on the main thread before insertion, preventing stale
 * covers from landing in the wrong slot after fast flips.
 */
final class VinylCoverCache {

    private static final String TAG = "VinylCoverCache";
    static final int THUMB_PIXELS = 256;
    static final int MAX_CACHED_COVERS = 11;
    private static final int MAX_NO_COVER_KEYS = 64;
    private static final int MAX_THUMB_BYTES = 1024 * 1024;

    interface Callback {
        void onCoverUpdated(String sessionId, String trackKey);
    }

    private final Handler main;
    private final Callback callback;
    private final ExecutorService loader = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(final Runnable r) {
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
                    } catch (Throwable ignored) {
                    }
                    r.run();
                }
            }, "VinylCoverLoader");
            t.setDaemon(true);
            return t;
        }
    });
    // Main-thread owned state: every Bitmap read/put/recycle happens on main.
    private final LinkedHashMap<String, Bitmap> bitmaps =
            new LinkedHashMap<String, Bitmap>(16, 0.75f, true);
    private final LinkedHashMap<String, Boolean> missingKeys =
            new LinkedHashMap<String, Boolean>(32, 0.75f, true);
    private final Set<String> inFlight = new HashSet<String>();
    private final Set<String> activeWindowKeys = new HashSet<String>();

    private String activeSessionId = "";
    private volatile String hostBase = "";
    private volatile String hostToken = "";
    private volatile boolean released = false;

    VinylCoverCache(Handler mainHandler, Callback callback) {
        this.main = mainHandler;
        this.callback = callback;
    }

    void configureHost(String base, String token) {
        this.hostBase = base == null ? "" : base.replaceAll("/+$", "");
        this.hostToken = token == null ? "" : token;
    }

    /** Switch browsing session; recycles all bitmaps from any previous session. */
    void setSession(String sessionId) {
        String next = sessionId == null ? "" : sessionId;
        if (next.equals(activeSessionId)) return;
        activeSessionId = next;
        clearBitmaps();
        missingKeys.clear();
        inFlight.clear();
        activeWindowKeys.clear();
    }

    /**
     * Restrict the cache to track keys in or adjacent to the visible window.
     * Bitmaps outside keepKeys are recycled immediately on the main thread.
     */
    void setActiveWindow(String sessionId, Set<String> keepKeys) {
        if (sessionId == null || !sessionId.equals(activeSessionId)) return;
        activeWindowKeys.clear();
        if (keepKeys != null) {
            activeWindowKeys.addAll(keepKeys);
        }
        Iterator<Map.Entry<String, Bitmap>> it = bitmaps.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Bitmap> entry = it.next();
            if (!activeWindowKeys.contains(entry.getKey())) {
                recycleQuietly(entry.getValue());
                it.remove();
            }
        }
        trimToLimit();
    }

    /** Main-thread lookup; returns null if not yet loaded or confirmed missing. */
    Bitmap get(String trackKey) {
        if (trackKey == null || trackKey.isEmpty()) return null;
        Bitmap bmp = bitmaps.get(trackKey);
        if (bmp != null && bmp.isRecycled()) {
            bitmaps.remove(trackKey);
            return null;
        }
        return bmp;
    }

    boolean isConfirmedMissing(String trackKey) {
        return trackKey != null && missingKeys.containsKey(trackKey);
    }

    int cachedCount() {
        return bitmaps.size();
    }

    /** Request an on-demand cover thumbnail if not cached, missing, or in-flight. */
    void request(final String sessionId, final String trackKey, final String coverPath) {
        if (released || sessionId == null || !sessionId.equals(activeSessionId)) return;
        if (trackKey == null || trackKey.isEmpty()) return;
        if (bitmaps.containsKey(trackKey) || missingKeys.containsKey(trackKey)) return;
        if (inFlight.contains(trackKey)) return;
        if (!isSafeCoverPath(coverPath)) {
            markMissing(trackKey);
            return;
        }
        final String base = hostBase;
        final String token = hostToken;
        if (base.isEmpty() || token.isEmpty()) return;

        inFlight.add(trackKey);
        loader.execute(new Runnable() {
            @Override
            public void run() {
                if (released) return;
                Bitmap prepared = null;
                boolean notFound = false;
                try {
                    String urlPath = coverPath + (coverPath.contains("?") ? "&" : "?")
                            + "size=" + THUMB_PIXELS;
                    byte[] raw = fetchBytes(base + urlPath, token);
                    if (raw == null) {
                        notFound = true;
                    } else {
                        Bitmap decoded = decodeBounded(raw, THUMB_PIXELS);
                        if (decoded != null) {
                            prepared = makeRoundedCover(decoded, THUMB_PIXELS);
                            if (prepared != decoded) {
                                recycleQuietly(decoded);
                            }
                        } else {
                            notFound = true;
                        }
                    }
                } catch (Exception error) {
                    Log.d(TAG, "cover load failed key=" + trackKey + ": " + error.getMessage());
                }

                final Bitmap result = prepared;
                final boolean confirmedMissing = notFound;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        inFlight.remove(trackKey);
                        if (released || !sessionId.equals(activeSessionId)) {
                            recycleQuietly(result);
                            return;
                        }
                        if (!activeWindowKeys.isEmpty() && !activeWindowKeys.contains(trackKey)) {
                            // User already flipped past this window; drop stale bitmap safely.
                            recycleQuietly(result);
                            return;
                        }
                        if (result != null) {
                            Bitmap old = bitmaps.put(trackKey, result);
                            if (old != null && old != result) {
                                recycleQuietly(old);
                            }
                            trimToLimit();
                            if (callback != null) {
                                callback.onCoverUpdated(sessionId, trackKey);
                            }
                        } else if (confirmedMissing) {
                            markMissing(trackKey);
                            if (callback != null) {
                                callback.onCoverUpdated(sessionId, trackKey);
                            }
                        }
                    }
                });
            }
        });
    }

    /** Inject a prebuilt bitmap directly (useful for local preview or tests). */
    void putLocal(String sessionId, String trackKey, Bitmap source) {
        if (released || sessionId == null || !sessionId.equals(activeSessionId)) return;
        if (trackKey == null || trackKey.isEmpty() || source == null || source.isRecycled()) return;
        Bitmap rounded = makeRoundedCover(source, THUMB_PIXELS);
        Bitmap old = bitmaps.put(trackKey, rounded != null ? rounded : source);
        if (old != null && old != rounded && old != source) {
            recycleQuietly(old);
        }
        missingKeys.remove(trackKey);
        trimToLimit();
    }

    void release() {
        released = true;
        activeSessionId = "";
        inFlight.clear();
        activeWindowKeys.clear();
        missingKeys.clear();
        clearBitmaps();
        loader.shutdownNow();
    }

    private void markMissing(String trackKey) {
        missingKeys.put(trackKey, Boolean.TRUE);
        while (missingKeys.size() > MAX_NO_COVER_KEYS) {
            Iterator<String> it = missingKeys.keySet().iterator();
            if (!it.hasNext()) break;
            it.next();
            it.remove();
        }
    }

    private void trimToLimit() {
        while (bitmaps.size() > MAX_CACHED_COVERS) {
            Iterator<Map.Entry<String, Bitmap>> it = bitmaps.entrySet().iterator();
            if (!it.hasNext()) break;
            Map.Entry<String, Bitmap> eldest = it.next();
            recycleQuietly(eldest.getValue());
            it.remove();
        }
    }

    private void clearBitmaps() {
        for (Bitmap bmp : bitmaps.values()) {
            recycleQuietly(bmp);
        }
        bitmaps.clear();
    }

    private static void recycleQuietly(Bitmap bmp) {
        if (bmp != null && !bmp.isRecycled()) {
            try {
                bmp.recycle();
            } catch (Exception ignored) {
            }
        }
    }

    private static boolean isSafeCoverPath(String path) {
        return path != null
                && path.startsWith("/api/music/browser/cover/")
                && !path.contains("..")
                && path.length() <= 160;
    }

    /** Returns null on HTTP 404 (no cover); throws on transient transport errors. */
    private static byte[] fetchBytes(String fullUrl, String token) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(fullUrl).openConnection();
        conn.setConnectTimeout(3500);
        conn.setReadTimeout(6000);
        conn.setRequestMethod("GET");
        conn.setRequestProperty("Authorization", "Bearer " + token);
        try {
            int code = conn.getResponseCode();
            if (code == 404) return null;
            if (code < 200 || code >= 300) {
                throw new java.io.IOException("HTTP " + code);
            }
            InputStream in = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try {
                byte[] buf = new byte[16 * 1024];
                int read;
                int total = 0;
                while ((read = in.read(buf)) > 0) {
                    total += read;
                    if (total > MAX_THUMB_BYTES) {
                        throw new java.io.IOException("thumbnail too large");
                    }
                    out.write(buf, 0, read);
                }
                return total > 0 ? out.toByteArray() : null;
            } finally {
                try {
                    in.close();
                } catch (Exception ignored) {
                }
            }
        } finally {
            conn.disconnect();
        }
    }

    private static Bitmap decodeBounded(byte[] raw, int targetSize) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(raw, 0, raw.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

        int sample = 1;
        while (bounds.outWidth / (sample * 2) >= targetSize
                && bounds.outHeight / (sample * 2) >= targetSize) {
            sample *= 2;
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = Math.max(1, sample);
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        return BitmapFactory.decodeByteArray(raw, 0, raw.length, opts);
    }

    /**
     * Pre-render a square cover with 14px-equivalent rounded corners and subtle
     * specular border so onDraw can project it in one Matrix.setPolyToPoly pass.
     */
    private static Bitmap makeRoundedCover(Bitmap src, int size) {
        int w = src.getWidth();
        int h = src.getHeight();
        if (w <= 0 || h <= 0) return null;
        Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(out);

        float scale = Math.max((float) size / w, (float) size / h);
        Matrix matrix = new Matrix();
        matrix.setScale(scale, scale);
        matrix.postTranslate((size - w * scale) * 0.5f, (size - h * scale) * 0.5f);

        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        BitmapShader shader = new BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        shader.setLocalMatrix(matrix);
        paint.setShader(shader);

        float radius = VinylCarouselModel.CORNER_RADIUS * (size / VinylCarouselModel.BASE_SIZE);
        RectF rect = new RectF(0f, 0f, size, size);
        canvas.drawRoundRect(rect, radius, radius, paint);

        // Subtle inner rim highlight matching Stage 1 cover framing
        Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
        rim.setStyle(Paint.Style.STROKE);
        rim.setStrokeWidth(1.5f);
        rim.setColor(0x38FFFFFF);
        RectF rimRect = new RectF(1f, 1f, size - 1f, size - 1f);
        canvas.drawRoundRect(rimRect, Math.max(2f, radius - 1f), Math.max(2f, radius - 1f), rim);

        return out;
    }

    static Set<String> unmodifiableCopy(Set<String> keys) {
        return keys == null ? Collections.<String>emptySet() : new HashSet<String>(keys);
    }
}
