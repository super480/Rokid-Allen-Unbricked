package cn.rokid.clock;

import android.content.res.AssetFileDescriptor;
import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;

/** Decodes only the latest requested angle on a single worker. */
final class BlenderSnowFrames {
    private static final String ASSET = "scenes/blender_first_snow.frames";
    private static final int MAGIC = 0x534e5733;
    private static final int MAX_IMAGE_BYTES = 256 * 1024;

    private final AssetManager assets;
    private final HandlerThread thread = new HandlerThread("BlenderSnowFrames");
    private final Handler handler;
    private final long[] positions = new long[BlenderSnowFace.FRAME_COUNT + 1];
    private FileInputStream input;
    private ByteBuffer data;
    private final BitmapFactory.Options options = new BitmapFactory.Options();
    private int requested = -1;
    private boolean busy;
    private boolean closed;
    private volatile boolean failed;
    private final float[][] projection = new float[BlenderSnowFace.FRAME_COUNT][15];
    private volatile Frame frame;

    static final class Frame {
        final int angle;
        final Bitmap bitmap;
        final float[] projection;

        Frame(int angle, Bitmap bitmap, float[] projection) {
            this.angle = angle;
            this.bitmap = bitmap;
            this.projection = projection;
        }
    }

    BlenderSnowFrames(AssetManager assets) {
        this.assets = assets;
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    Frame frame() { return frame; }
    boolean failed() { return failed; }

    synchronized void request(int frame) {
        if (closed || failed || requested == frame) return;
        requested = frame;
        if (!busy) {
            busy = true;
            handler.post(decode);
        }
    }

    private final Runnable decode = new Runnable() {
        @Override public void run() {
            final int target;
            synchronized (BlenderSnowFrames.this) {
                if (closed) return;
                target = requested;
            }
            try {
                if (input == null) open();
                int length = (int) (positions[target + 1] - positions[target]);
                data.clear();
                data.limit(length);
                long offset = positions[target];
                while (data.hasRemaining()) {
                    int count = input.getChannel().read(data, offset + data.position());
                    if (count <= 0) throw new IOException("Incomplete snow frame");
                }
                Bitmap next = BitmapFactory.decodeByteArray(data.array(), 0, length, options);
                if (next == null) throw new IOException("Invalid snow frame");
                synchronized (BlenderSnowFrames.this) {
                    if (closed) return;
                    frame = new Frame(target, next, projection[target]);
                    if (target == requested) {
                        busy = false;
                    } else {
                        handler.post(this);
                    }
                }
            } catch (IOException | RuntimeException error) {
                Log.w("BlenderSnowFrames", "Unable to decode standby scene", error);
                failed = true;
                closeInput();
            }
        }
    };

    private void open() throws IOException {
        AssetFileDescriptor asset = assets.openFd(ASSET);
        try {
            input = asset.createInputStream();
        } catch (IOException error) {
            asset.close();
            throw error;
        }
        DataInputStream index = new DataInputStream(new BufferedInputStream(input));
        int frameCount = BlenderSnowFace.FRAME_COUNT;
        if (index.readInt() != MAGIC || index.readInt() != frameCount) {
            throw new IOException("Invalid snow frame index");
        }
        positions[0] = asset.getStartOffset() + 8L + frameCount * (4 + 15 * 4);
        int maxImageBytes = 0;
        for (int i = 0; i < frameCount; i++) {
            int length = index.readInt();
            if (length <= 0 || length > MAX_IMAGE_BYTES) throw new IOException("Invalid snow frame size");
            positions[i + 1] = positions[i] + length;
            maxImageBytes = Math.max(maxImageBytes, length);
        }
        for (float[] matrix : projection) {
            for (int i = 0; i < matrix.length; i++) matrix[i] = index.readFloat();
        }
        if (positions[frameCount] - asset.getStartOffset() != asset.getLength()) {
            throw new IOException("Incomplete snow frame archive");
        }
        data = ByteBuffer.allocate(maxImageBytes);
    }

    private void closeInput() {
        if (input != null) {
            try { input.close(); } catch (IOException ignored) { }
            input = null;
        }
    }

    synchronized void close() {
        closed = true;
        frame = null;
        handler.removeCallbacksAndMessages(null);
        handler.post(new Runnable() {
            @Override public void run() {
                closeInput();
                thread.quitSafely();
            }
        });
    }
}
