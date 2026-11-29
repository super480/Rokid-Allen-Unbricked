package cn.rokid.clock;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import java.util.Arrays;
import java.util.Random;

/** The Blender background, falling flakes and lamplight share the same camera. */
final class BlenderSnowFace implements ClockFace {
    static final String NAME = "blender_first_snow";
    static final int FRAME_COUNT = 600;
    private static final int LIGHT_BANDS = 6;
    private static final int FLAKES = 640;
    private static final int BASE_FLAKES = 360;
    private static final float HALF_FLAKE_FIELD = 1.12f;
    private static final float CUBE_HEIGHT = 1.82f;
    private static final Shader HALO = new RadialGradient(0, 0, 100,
            new int[]{0x74ffdfa2, 0x39ffc37c, 0x12d69455, 0x00d69455},
            new float[]{0f, .32f, .65f, 1f}, Shader.TileMode.CLAMP);
    private static final int GRID = 4;

    private final SnowMotion motion;
    private final Context context;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final RectF bounds = new RectF(0, 0, 640, 480);
    private final float[] x = new float[FLAKES];
    private final float[] y = new float[FLAKES];
    private final float[] edgeOpacity = new float[FLAKES];
    private final float[] phase = new float[FLAKES];
    private final float[] fall = new float[FLAKES];
    private final float[][] points = new float[LIGHT_BANDS][FLAKES * 2];
    private final int[] lengths = new int[LIGHT_BANDS];
    private final float[] lamp = new float[2];
    private final Bitmap beam = createBeam();
    private final RectF beamBounds = new RectF(-204, 0, 204, 231);
    private int projectedAngle = -1;
    private BlenderSnowFrames frames;
    private FirstSnowFace fallback;

    BlenderSnowFace(Context context, SnowMotion motion) {
        this.context = context;
        this.motion = motion;
        Random random = new Random(8289L);
        for (int i = 0; i < FLAKES; i++) {
            // Every level distributes flakes across the full square, including corner cells.
            int column = i % GRID;
            int row = i / GRID % GRID;
            int level = i / (GRID * GRID);
            float withinX = random.nextFloat();
            float withinY = random.nextFloat();
            boolean corner = (column == 0 || column == GRID - 1) && (row == 0 || row == GRID - 1);
            if (corner && level % 2 == 0) {
                withinX = column == 0 ? withinX * .55f : .45f + withinX * .55f;
                withinY = row == 0 ? withinY * .55f : .45f + withinY * .55f;
            }
            x[i] = ((column + withinX) * 2 / GRID - 1) * HALF_FLAKE_FIELD;
            y[i] = ((row + withinY) * 2 / GRID - 1) * HALF_FLAKE_FIELD;
            float edge = Math.max(Math.abs(x[i]), Math.abs(y[i]));
            float fade = Math.max(0f, Math.min(1f, (HALF_FLAKE_FIELD - edge) / .29f));
            edgeOpacity[i] = fade * fade * (3 - 2 * fade);
            phase[i] = ((level % 12) + random.nextFloat()) / 12;
            fall[i] = 3 + (level / 12) % 3;
        }
    }

    private static Bitmap createBeam() {
        int size = 96;
        int[] pixels = new int[size * size];
        for (int y = 0; y < size; y++) {
            float distance = y / (float) (size - 1);
            float width = .10f + .90f * (float) Math.sqrt(distance);
            float fade = (1 - distance) * Math.min(1f, distance * 12);
            for (int x = 0; x < size; x++) {
                float sideways = Math.abs(2f * x / (size - 1) - 1);
                float softness = Math.max(0f, 1 - sideways / width);
                int alpha = (int) (121 * fade * softness * softness * (3 - 2 * softness));
                pixels[y * size + x] = (alpha << 24) | 0xffc680;
            }
        }
        return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888);
    }

    @Override public String name() { return NAME; }

    void setVisible(boolean visible) {
        if (visible && frames == null) frames = new BlenderSnowFrames(context.getAssets());
        if (!visible && frames != null) {
            frames.close();
            frames = null;
            projectedAngle = -1;
        }
    }

    @Override public void draw(Canvas canvas, int width, int height, long nowMillis) {
        if (frames != null && frames.failed()) {
            if (fallback == null) fallback = new FirstSnowFace(motion);
            fallback.draw(canvas, width, height, nowMillis);
            return;
        }
        long now = SystemClock.uptimeMillis();
        float turn = motion.advance(now);
        if (frames == null) return;
        frames.request(Math.round(turn * FRAME_COUNT) % FRAME_COUNT);
        BlenderSnowFrames.Frame frame = frames.frame();
        if (frame == null) return;

        float scale = Math.min(width / 640f, height / 480f);
        canvas.save();
        canvas.translate((width - 640 * scale) * .5f, (height - 480 * scale) * .5f + 18 * scale);
        canvas.scale(scale, scale);
        paint.setAlpha(255);
        canvas.drawBitmap(frame.bitmap, null, bounds, paint);
        if (projectedAngle != frame.angle) {
            project(frame.projection, frame.projection[12], frame.projection[13], frame.projection[14], lamp, 0);
            projectedAngle = frame.angle;
        }
        drawLight(canvas);
        drawSnow(canvas, now, frame.projection);
        canvas.restore();
    }

    private void drawLight(Canvas canvas) {
        canvas.save();
        canvas.translate(lamp[0], lamp[1] + 5);
        paint.setShader(HALO);
        canvas.drawCircle(0, 0, 100, paint);
        // Tilt the soft beam toward the center of the display as the lamp turns.
        canvas.rotate((lamp[0] - 320) * .38f);
        paint.setShader(null);
        canvas.drawBitmap(beam, null, beamBounds, paint);
        canvas.restore();
    }

    private static void project(float[] camera, float x, float y, float z, float[] out, int offset) {
        float w = camera[8] * x + camera[9] * y + camera[10] * z + camera[11];
        float u = (camera[0] * x + camera[1] * y + camera[2] * z + camera[3]) / w;
        float v = (camera[4] * x + camera[5] * y + camera[6] * z + camera[7]) / w;
        out[offset] = (1 + u) * 320;
        out[offset + 1] = (1 - v) * 240;
    }

    private void drawSnow(Canvas canvas, long now, float[] camera) {
        Arrays.fill(lengths, 0);
        float density = motion.snowfall();
        float time = (now % 20000L) / 20000f;
        int count = BASE_FLAKES + Math.round(density * (FLAKES - BASE_FLAKES));
        for (int i = 0; i < count; i++) {
            float next = phase[i] + time * fall[i];
            next -= (float) Math.floor(next);
            float z = .02f + (1 - next) * (CUBE_HEIGHT - .04f);
            float dx = x[i] - camera[12], dy = y[i] - camera[13], dz = z - camera[14];
            float light = Math.max(0f, 1 - (dx * dx + dy * dy + dz * dz * .55f) / 2.85f);
            float fade = Math.min(1f, Math.min(next, 1 - next) * 15);
            float alpha = (86 + light * 169) * fade * edgeOpacity[i];
            if (alpha < 25) continue;
            int band = (light > .28f ? 3 : 0) + Math.min(2, (int) (alpha / 68));
            project(camera, x[i], y[i], z, points[band], lengths[band]);
            lengths[band] += 2;
        }
        paint.setStrokeCap(Paint.Cap.ROUND);
        for (int band = 0; band < LIGHT_BANDS; band++) {
            if (lengths[band] == 0) continue;
            paint.setColor(band >= 3 ? 0xffffecd1 : 0xffd6e6fc);
            paint.setAlpha(49 + (band % 3) * 68);
            paint.setStrokeWidth(1.18f + (band % 3) * .24f + density * 1.20f);
            canvas.drawPoints(points[band], 0, lengths[band], paint);
        }
    }
}
