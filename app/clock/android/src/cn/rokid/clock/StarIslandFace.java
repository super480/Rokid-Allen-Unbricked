package cn.rokid.clock;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import java.util.Arrays;
import java.util.Random;

/** A rotating island, with a luminous tree and orbiting lights, drawn entirely on-device. */
final class StarIslandFace implements ClockFace {
    static final String NAME = "star_island";
    private static final int SIDES = 12;
    private static final float TAU = (float) (2 * Math.PI);
    private static final int[] LEAF = {0xff7045be, 0xff9b62e3, 0xffbc7afa, 0xffe7adff};
    private static final int[] ROCK = {0xff171a42, 0xff212050, 0xff2e265d, 0xff332760};
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint present = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final RectF viewport = new RectF();
    private Bitmap buffer;
    private Canvas drawing;
    private final Path path = new Path();
    private final Shader sky = new RadialGradient(335, 193, 395,
            new int[]{0xff1c1640, 0xff0b122c, 0xff040612}, null, Shader.TileMode.CLAMP);
    private final Shader treeGlow = new RadialGradient(0, 0, 135,
            new int[]{0x60b15cff, 0x28ac4bff, 0x00a347fa}, null, Shader.TileMode.CLAMP);
    private final Shader rootGlow = new RadialGradient(0, 0, 64,
            new int[]{0xb9d478ff, 0x38a24cfa, 0x00a24cfa}, null, Shader.TileMode.CLAMP);
    private static final int LEAF_COUNT = 900;
    private final float[][] canopy = new float[8][LEAF_COUNT * 2];
    private final int[] lengths = new int[8];
    private final float[][] leaves = new float[LEAF_COUNT][4];
    private final float[][] grass = new float[210][3];
    private final float[] stars = new float[260];
    private final float[][] rim = new float[SIDES][3];
    private final float[][] edge = new float[SIDES][3];
    private final float[][][] branches = new float[13][4][3];
    private final float[] projectedRim = new float[SIDES * 2];
    private final float[] projectedEdge = new float[SIDES * 2];
    private final float[] groundGrass = new float[grass.length * 2];
    private float cosine = 1;
    private float sine;
    private float cameraPitch = .44f;
    private float pitchSine;
    private float pitchCosine;

    private float turn = .36f;
    private float angularVelocity = .13f;
    private float wantedTurn;
    private float wantedPitch;
    private float x;
    private float y;
    private float depth;
    private long lastFrame;
    private long lastHand;

    StarIslandFace() {
        Random random = new Random(483219L);
        for (int i = 0; i < stars.length; i += 2) {
            stars[i] = random.nextFloat() * 640;
            stars[i + 1] = random.nextFloat() * 480;
        }
        for (int side = 0; side < SIDES; side++) {
            double a = side * TAU / SIDES;
            float rx = (float) Math.cos(a);
            float rz = (float) Math.sin(a);
            float radius = 123 + random.nextFloat() * 27;
            rim[side] = new float[]{rx * radius, random.nextFloat() * 8 - 4, rz * radius};
            edge[side] = new float[]{rx * radius * .75f, 28 + random.nextFloat() * 27, rz * radius * .75f};
        }

        for (int i = 0; i < grass.length; i++) {
            float a = random.nextFloat() * TAU;
            float radius = 121 * (float) Math.sqrt(random.nextFloat());
            grass[i][0] = (float) Math.cos(a) * radius;
            grass[i][1] = 2 + random.nextFloat() * 8;
            grass[i][2] = (float) Math.sin(a) * radius;
        }

        for (int i = 0; i < branches.length; i++) {
            float a = i * 2.39996f;
            float rx = (float) Math.cos(a);
            float rz = (float) Math.sin(a);
            float radius = i == 0 ? 16 : 48 + random.nextFloat() * 48;
            float top = i == 0 ? 169 : 100 + random.nextFloat() * 64;
            branches[i][0] = new float[]{-8, i == 0 ? 0 : -47 - i * 1.8f, 0};
            branches[i][1] = new float[]{rx * radius * .32f - 11, -top * .64f, rz * radius * .32f};
            branches[i][2] = new float[]{rx * radius * .65f - 6, -top * .87f, rz * radius * .65f};
            branches[i][3] = new float[]{rx * radius, -top, rz * radius};
        }
        for (int i = 0; i < leaves.length; i++) {
            float[] twig = branches[i % branches.length][3];
            double angle = random.nextFloat() * TAU;
            float radius = 13 + 29 * (float) Math.sqrt(random.nextFloat());
            leaves[i][0] = twig[0] + (float) Math.cos(angle) * radius;
            leaves[i][1] = twig[1] - 10 + (random.nextFloat() - .5f) * 56;
            leaves[i][2] = twig[2] + (float) Math.sin(angle) * radius;
            leaves[i][3] = random.nextInt(4);
        }
    }

    @Override public String name() { return NAME; }

    void gesture(String gesture, float palmX, float palmY) {
        if (!Float.isNaN(palmX) && !Float.isNaN(palmY)) {
            wantedTurn = axis(palmX);
            wantedPitch = axis(palmY);
            lastHand = SystemClock.uptimeMillis();
        } else {
            lastHand = 0;
        }
    }

    private static float axis(float v) {
        float centered = .5f - v;
        return Math.copySign(Math.max(0f, Math.abs(centered) - .07f) * 2f, centered);
    }

    @Override public void draw(Canvas canvas, int width, int height, long nowMillis) {
        long now = SystemClock.uptimeMillis();
        float dt = Math.min(.065f, (now - lastFrame) * .001f);
        lastFrame = now;
        boolean hand = lastHand > 0 && now - lastHand < 650 && CrystalInteractionReceiver.active();
        angularVelocity += ((hand ? wantedTurn : .14f) - angularVelocity) * Math.min(1, dt * 7);
        turn = (turn + angularVelocity * dt) % TAU;
        cameraPitch = Math.max(.17f, Math.min(.76f, cameraPitch + (hand ? wantedPitch * dt : 0)));
        cosine = (float) Math.cos(turn);
        sine = (float) Math.sin(turn);
        pitchSine = (float) Math.sin(cameraPitch);
        pitchCosine = (float) Math.cos(cameraPitch);
        if (buffer == null) {
            buffer = Bitmap.createBitmap(480, 360, Bitmap.Config.ARGB_8888);
            drawing = new Canvas(buffer);
        }
        drawing.save();
        drawing.scale(.75f, .75f);
        render(drawing, now);
        drawing.restore();
        float zoom = Math.min(width / 640f, height / 480f);
        float left = (width - 640 * zoom) / 2;
        float top = (height - 480 * zoom) / 2;
        viewport.set(left, top, width - left, height - top);
        canvas.drawColor(0xff040612);
        canvas.drawBitmap(buffer, null, viewport, present);
    }

    private void render(Canvas canvas, long now) {
        canvas.save();
        paint.setAlpha(255);
        paint.setShader(sky);
        canvas.drawRect(0, 0, 640, 480, paint);
        paint.setShader(null);
        paint.setColor(0xff7d88c5);
        paint.setAlpha(105);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeWidth(1.5f);
        canvas.drawPoints(stars, paint);
        float time = (now % 628000L) * .001f;
        canvas.translate(320, 285 + (float) Math.sin(time * .7f) * 5);
        glow(canvas, 0, 106, 64, rootGlow);
        island(canvas);
        project(0, -131, 0);
        glow(canvas, x, y, 135, treeGlow);
        drawLeaves(canvas, false);
        drawBranches(canvas);
        drawLeaves(canvas, true);
        drawFireflies(canvas, time);
        canvas.restore();
    }

    private void project(float px, float py, float pz) {
        float side = px * cosine - pz * sine;
        float front = px * sine + pz * cosine;
        depth = front * pitchCosine + py * pitchSine;
        float perspective = 1 + depth * .00093f;
        x = side * perspective;
        y = (py * pitchCosine + front * pitchSine) * perspective;
    }

    private void project(float[] v) {
        project(v[0], v[1], v[2]);
    }

    private void glow(Canvas canvas, float x, float y, float radius, Shader shader) {
        canvas.save();
        canvas.translate(x, y);
        paint.setAlpha(255);
        paint.setShader(shader);
        canvas.drawCircle(0, 0, radius, paint);
        paint.setShader(null);
        canvas.restore();
    }

    private void island(Canvas canvas) {
        for (int i = 0; i < SIDES; i++) {
            project(rim[i]);
            projectedRim[2 * i] = x;
            projectedRim[2 * i + 1] = y;
            project(edge[i]);
            projectedEdge[2 * i] = x;
            projectedEdge[2 * i + 1] = y;
        }
        for (int i = 0; i < SIDES; i++) {
            int next = (i + 1) % SIDES;
            project((rim[i][0] + rim[next][0]) * .5f, 0, (rim[i][2] + rim[next][2]) * .5f);
            if (depth < 0) continue;
            facet(canvas, i, next);
        }
        path.reset();
        for (int i = 0; i < SIDES; i++) {
            if (i == 0) path.moveTo(projectedRim[0], projectedRim[1]);
            else path.lineTo(projectedRim[2 * i], projectedRim[2 * i + 1]);
        }
        path.close();
        paint.setColor(0xff183c65);
        canvas.drawPath(path, paint);
        for (int i = 0; i < grass.length; i++) {
            project(grass[i][0], -grass[i][1], grass[i][2]);
            groundGrass[2 * i] = x;
            groundGrass[2 * i + 1] = y;
        }
        paint.setColor(0xff4d81ad);
        paint.setStrokeWidth(2f);
        canvas.drawPoints(groundGrass, paint);
        paint.setColor(0xffa8dfff);
        paint.setStrokeWidth(4f);
        canvas.drawPoints(groundGrass, 0, 30, paint);
    }

    private void facet(Canvas canvas, int i, int next) {
        path.reset();
        path.moveTo(projectedRim[2 * i], projectedRim[2 * i + 1]);
        path.lineTo(projectedRim[2 * next], projectedRim[2 * next + 1]);
        path.lineTo(projectedEdge[2 * next], projectedEdge[2 * next + 1]);
        path.lineTo(projectedEdge[2 * i], projectedEdge[2 * i + 1]);
        path.close();
        paint.setColor(ROCK[i % ROCK.length]);
        canvas.drawPath(path, paint);
        path.reset();
        path.moveTo(projectedEdge[2 * i], projectedEdge[2 * i + 1]);
        path.lineTo(projectedEdge[2 * next], projectedEdge[2 * next + 1]);
        project(-14, 108, 7);
        path.lineTo(x, y);
        path.close();
        paint.setColor(ROCK[(i + 1) % ROCK.length]);
        canvas.drawPath(path, paint);
        if (i % 3 == 0) {
            paint.setColor(0xffad6df7);
            canvas.drawCircle(x * .72f + projectedEdge[2 * i] * .28f,
                    y * .72f + projectedEdge[2 * i + 1] * .28f, 3.6f, paint);
        }
    }

    private void drawBranches(Canvas canvas) {
        for (int i = 0; i < branches.length; i++) {
            float[][] branch = branches[i];
            project(branch[0]);
            path.reset();
            path.moveTo(x, y);
            project(branch[1]);
            float cx = x, cy = y;
            project(branch[2]);
            float dx = x, dy = y;
            project(branch[3]);
            path.cubicTo(cx, cy, dx, dy, x, y);
            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(i == 0 ? 0xff322553 : 0xff554181);
            paint.setStrokeWidth(i == 0 ? 13f : 4.8f);
            canvas.drawPath(path, paint);
            paint.setColor(0xffad72d9);
            paint.setStrokeWidth(i == 0 ? 2.5f : 1.4f);
            canvas.drawPath(path, paint);
            paint.setStyle(Paint.Style.FILL);
        }
    }

    private void drawLeaves(Canvas canvas, boolean front) {
        Arrays.fill(lengths, 0);
        for (int i = 0; i < leaves.length; i++) {
            float[] leaf = leaves[i];
            project(leaf);
            float localDepth = leaf[0] * sine + leaf[2] * cosine;
            if ((localDepth >= 0) != front) continue;
            int band = (int) leaf[3] + (i % 3 == 0 ? 4 : 0);
            canopy[band][lengths[band]++] = x;
            canopy[band][lengths[band]++] = y;
        }
        for (int band = 0; band < lengths.length; band++) {
            paint.setColor(LEAF[band % 4]);
            paint.setAlpha(front ? 215 : 141);
            paint.setStrokeWidth(band < 4 ? 5.6f : 8.5f);
            canvas.drawPoints(canopy[band], 0, lengths[band], paint);
        }
    }

    private void drawFireflies(Canvas canvas, float time) {
        Arrays.fill(lengths, 0);
        for (int i = 0; i < 37; i++) {
            float phase = i * 2.39996f + time * (.11f + (i % 4) * .045f);
            float radius = 83 + i % 7 * 10;
            project((float) Math.cos(phase) * radius,
                    -18 - (float) Math.sin(phase + i) * 34 - i % 5 * 30,
                    (float) Math.sin(phase) * radius);
            float pulse = .5f + .49f * (float) Math.sin(time * 1.45f + i);
            int band = (i % 3 == 0 ? 4 : 0) + Math.min(3, (int) (pulse * 4));
            canopy[band][lengths[band]++] = x;
            canopy[band][lengths[band]++] = y;
        }
        for (int band = 0; band < lengths.length; band++) {
            if (lengths[band] == 0) continue;
            paint.setColor(band >= 4 ? 0xffb4edff : 0xffffbbfb);
            int strength = band % 4;
            paint.setAlpha(10 + 13 * strength);
            paint.setStrokeWidth(9.5f);
            canvas.drawPoints(canopy[band], 0, lengths[band], paint);
            paint.setAlpha(35 + 65 * strength);
            paint.setStrokeWidth(3.3f + .6f * strength);
            canvas.drawPoints(canopy[band], 0, lengths[band], paint);
        }
    }
}
