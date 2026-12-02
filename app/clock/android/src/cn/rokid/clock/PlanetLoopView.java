package cn.rokid.clock;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.View;

/** Plays the transparent planet animation in the standby window. */
final class PlanetLoopView extends View {
    static final String SCENE = "king_planet";
    private static final int FRAME_COUNT = 360;
    private static final int FPS = 24;
    private final Runnable unavailable;
    private final RectF bounds = new RectF();
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private BlenderSnowFrames frames;
    private long startedAt;

    PlanetLoopView(Context context, Runnable unavailable) {
        super(context);
        this.unavailable = unavailable;
    }

    void setPlaying(boolean value) {
        if (value && frames == null) {
            frames = new BlenderSnowFrames(getContext().getAssets(),
                    "scenes/king_planet.frames", 0x4b504c31, FRAME_COUNT, 0);
            startedAt = 0;
            invalidate();
        } else if (!value && frames != null) {
            frames.close();
            frames = null;
        }
    }

    @Override protected void onDraw(Canvas canvas) {
        if (frames == null) return;
        if (frames.failed()) {
            setPlaying(false);
            unavailable.run();
            return;
        }
        long now = SystemClock.uptimeMillis();
        int index = startedAt == 0 ? 0 : (int) (((now - startedAt) * FPS / 1000) % FRAME_COUNT);
        frames.request(index);
        BlenderSnowFrames.Frame frame = frames.frame();
        if (frame != null) {
            if (startedAt == 0) startedAt = now;
            float scale = Math.min(getWidth() / 4f, getHeight() / 3f);
            float left = (getWidth() - 4 * scale) * .5f;
            float top = (getHeight() - 3 * scale) * .5f;
            bounds.set(left, top, getWidth() - left, getHeight() - top);
            canvas.drawBitmap(frame.bitmap, null, bounds, paint);
        }
        postInvalidateDelayed(20);
    }
}
