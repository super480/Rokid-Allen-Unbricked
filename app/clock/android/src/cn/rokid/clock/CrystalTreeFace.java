package cn.rokid.clock;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.SystemClock;

import java.util.Calendar;
import java.util.Random;

/** A particle tree that morphs between a fir, a cloud, and two digits. */
final class CrystalTreeFace implements ClockFace {
    static final String NAME = "crystal_tree";
    static final String CLOCK_NAME = "crystal_clock";
    private static final int PARTICLE_COUNT = 440;
    private static final int[] PALETTE = {0xff5fe9ba, 0xff73dec5, 0xffdca942, 0xffffecad, 0xfffa727b};
    private final Particle[] particles = new Particle[PARTICLE_COUNT];
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path star = new Path();
    private final Shader atmosphere = new RadialGradient(0f, -18f, 225f,
            new int[]{0xff102e34, 0xff0a1524, 0xff050810}, null, Shader.TileMode.CLAMP);
    private enum Shape { BASE, CLOUD, ONE, TWO }

    private final boolean clock;
    private static final int CELL_POINTS = PARTICLE_COUNT / 4;
    private static final long MORPH_MS = 840;
    private final float[][] clockGlyphs;
    private final float[] clockFrom;
    private final float[] clockTo;
    private final int[] displayedDigits = {-1, -1, -1, -1};
    private final long[] changedAt = new long[4];
    private final Calendar time;
    private long clockMinute = Long.MIN_VALUE;

    private final float[] digitOne = new float[PARTICLE_COUNT * 2];
    private final float[] digitTwo = new float[PARTICLE_COUNT * 2];
    private Shape target = Shape.BASE;
    private float spread;
    private float amountOne;
    private float amountTwo;
    private long previousFrame;
    private boolean handPresent;
    private float turnSpeed;
    private float wantedSpeed;
    private float angle;
    private float pitch;
    private float pitchSpeed;
    private float wantedPitchSpeed;

    CrystalTreeFace(boolean clock) {
        this.clock = clock;
        clockGlyphs = clock ? makeClockGlyphs() : null;
        clockFrom = clock ? new float[PARTICLE_COUNT * 2] : null;
        clockTo = clock ? new float[PARTICLE_COUNT * 2] : null;
        time = clock ? Calendar.getInstance() : null;
        Random random = new Random(1925);
        for (int i = 0; i < particles.length; i++) {
            float height = random.nextFloat();
            float angle = random.nextFloat() * (float) (Math.PI * 2);
            float tier = (height * 5f) % 1f;
            float radius = (8f + 111f * height) * (0.66f + 0.34f * tier);
            radius *= 0.6f + random.nextFloat() * 0.4f;
            float cloudRadius = 65f + random.nextFloat() * 111f;
            particles[i] = new Particle(
                    (float) Math.cos(angle), (float) Math.sin(angle), radius,
                    -137f + height * 255f, cloudRadius,
                    (random.nextFloat() - 0.5f) * 265f,
                    1f + random.nextFloat() * 1.8f, PALETTE[random.nextInt(PALETTE.length)]);
        }
        for (int i = 0; i < 10; i++) {
            double angle = i * Math.PI / 5 - Math.PI / 2;
            float radius = i % 2 == 0 ? 16f : 6.5f;
            float x = radius * (float) Math.cos(angle);
            float y = -158f + radius * (float) Math.sin(angle);
            if (i == 0) star.moveTo(x, y);
            else star.lineTo(x, y);
        }
        star.close();
        Path one = new Path();
        one.moveTo(-52f, -87f);
        one.lineTo(0f, -132f);
        one.lineTo(0f, 114f);
        one.moveTo(-54f, 114f);
        one.lineTo(54f, 114f);
        fillDigit(digitOne, one, new Random(421L), 27f);

        Path two = new Path();
        two.moveTo(-68f, -79f);
        two.cubicTo(-66f, -144f, 68f, -156f, 68f, -78f);
        two.cubicTo(68f, -26f, 16f, 0f, -53f, 79f);
        two.quadTo(-68f, 98f, -68f, 114f);
        two.lineTo(72f, 114f);
        fillDigit(digitTwo, two, new Random(842L), 27f);
    }

    private static void fillDigit(float[] coordinates, Path path, Random random, float width) {
        PathMeasure measure = new PathMeasure(path, false);
        float total = measure.getLength();
        while (measure.nextContour()) total += measure.getLength();
        measure.setPath(path, false);
        float contourStart = 0f;
        float[] position = new float[2];
        float[] tangent = new float[2];
        // Distribute points along the stroke length, then give the glyph a soft width.
        for (int i = 0; i < coordinates.length / 2; i++) {
            float distance = total * (i + random.nextFloat()) / (coordinates.length / 2);
            while (distance > contourStart + measure.getLength()) {
                contourStart += measure.getLength();
                if (!measure.nextContour()) break;
            }
            measure.getPosTan(distance - contourStart, position, tangent);
            float across = (random.nextFloat() - .5f) * width;
            coordinates[2 * i] = position[0] - tangent[1] * across;
            coordinates[2 * i + 1] = position[1] + tangent[0] * across;
        }
    }

    private static float[][] makeClockGlyphs() {
        final int width = 96;
        final int height = 144;
        float[][] glyphs = new float[10][CELL_POINTS * 2];
        Bitmap mask = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas raster = new Canvas(mask);
        Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        ink.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD));
        Rect bounds = new Rect();
        int[] pixels = new int[width * height];
        for (int digit = 0; digit < glyphs.length; digit++) {
            String text = String.valueOf(digit);
            ink.setTextSize(160);
            ink.getTextBounds(text, 0, 1, bounds);
            float scale = Math.min(83f / bounds.width(), 131f / bounds.height());
            mask.eraseColor(0);
            raster.save();
            raster.translate(width / 2f, height / 2f);
            raster.scale(scale, scale);
            raster.drawText(text, -bounds.exactCenterX(), -bounds.exactCenterY(), ink);
            raster.restore();
            mask.getPixels(pixels, 0, width, 0, 0, width, height);
            sampleGlyph(pixels, width, height, glyphs[digit]);
        }
        mask.recycle();
        return glyphs;
    }

    private static void sampleGlyph(int[] pixels, int width, int height, float[] points) {
        int[] candidates = new int[pixels.length / 9];
        int count = 0;
        for (int y = 1; y < height; y += 3) {
            for (int x = 1; x < width; x += 3) {
                int index = y * width + x;
                if ((pixels[index] >>> 24) > 160) candidates[count++] = index;
            }
        }
        boolean[] chosen = new boolean[count];
        int[] distance = new int[count];
        java.util.Arrays.fill(distance, Integer.MAX_VALUE);
        // Cover the entire glyph before adding nearby points, keeping counters open.
        int next = count / 2;
        int needed = Math.min(count, points.length / 2);
        for (int point = 0; point < needed; point++) {
            chosen[next] = true;
            int selected = candidates[next];
            int bestDistance = -1;
            for (int i = 0; i < count; i++) {
                if (chosen[i]) continue;
                int dx = candidates[i] % width - selected % width;
                int dy = candidates[i] / width - selected / width;
                distance[i] = Math.min(distance[i], dx * dx + dy * dy);
                if (distance[i] > bestDistance) {
                    next = i;
                    bestDistance = distance[i];
                }
            }
        }
        int offset = 0;
        for (int i = 0; i < count; i++) {
            if (!chosen[i]) continue;
            points[offset++] = candidates[i] % width - width / 2f;
            points[offset++] = candidates[i] / width - height / 2f;
        }
        for (int i = offset; i < points.length && offset > 0; i++) points[i] = points[i % offset];
    }

    private static float transition(long at, long now) {
        float t = Math.max(0f, Math.min(1f, (now - at) / (float) MORPH_MS));
        return t * t * (3 - 2 * t);
    }

    private void updateTime(long nowMillis, long now) {
        long minute = nowMillis / 60000L;
        if (minute == clockMinute) return;
        clockMinute = minute;
        time.setTimeInMillis(nowMillis);
        int hour = time.get(Calendar.HOUR_OF_DAY);
        int minutes = time.get(Calendar.MINUTE);
        int[] digits = {hour / 10, hour % 10, minutes / 10, minutes % 10};
        for (int slot = 0; slot < digits.length; slot++) {
            int digit = digits[slot];
            if (digit == displayedDigits[slot]) continue;
            float[] glyph = clockGlyphs[digit];
            float blend = transition(changedAt[slot], now);
            int offset = slot * CELL_POINTS * 2;
            for (int i = 0; i < glyph.length; i++) {
                int index = offset + i;
                clockFrom[index] = displayedDigits[slot] < 0 ? glyph[i]
                        : clockFrom[index] + (clockTo[index] - clockFrom[index]) * blend;
                clockTo[index] = glyph[i];
            }
            displayedDigits[slot] = digit;
            changedAt[slot] = now;
        }
    }

    @Override public String name() { return clock ? CLOCK_NAME : NAME; }

    void resetClock() {
        if (!clock) return;
        target = Shape.BASE;
        spread = amountOne = amountTwo = angle = pitch = turnSpeed = pitchSpeed = 0f;
        releaseHand();
    }

    void setSpread(boolean open) {
        target = open ? Shape.CLOUD : Shape.BASE;
    }

    void showNumber(int number) {
        target = number == 1 ? Shape.ONE : Shape.TWO;
    }

    void moveHand(float x, float y) {
        if (!validPosition(x) && !validPosition(y)) return;
        handPresent = true;
        wantedSpeed = axisSpeed(x);
        wantedPitchSpeed = axisSpeed(y);
    }

    private static boolean validPosition(float position) {
        return position >= 0f && position <= 1f;
    }

    private static float axisSpeed(float position) {
        if (!validPosition(position)) return 0f;
        float offset = .5f - position;
        float distance = Math.max(0f, Math.abs(offset) - .07f);
        return Math.copySign(5f * distance, offset);
    }

    void releaseHand() {
        handPresent = false;
        wantedSpeed = wantedPitchSpeed = 0f;
    }

    @Override public void draw(Canvas canvas, int width, int height, long nowMillis) {
        long now = SystemClock.uptimeMillis();
        float dt = Math.min(80, Math.max(0, now - previousFrame));
        previousFrame = now;
        float easing = 1f - (float) Math.exp(-dt / 210f);
        spread += ((target == Shape.CLOUD ? 1f : 0f) - spread) * easing;
        amountOne += ((target == Shape.ONE ? 1f : 0f) - amountOne) * easing;
        amountTwo += ((target == Shape.TWO ? 1f : 0f) - amountTwo) * easing;
        float sceneWeight = Math.max(0f, 1f - amountOne - amountTwo);
        if (!CrystalInteractionReceiver.active()) releaseHand();
        if (clock) updateTime(nowMillis, now);
        float targetSpeed = handPresent ? wantedSpeed : (!clock && target == Shape.BASE ? .20f : 0f);
        float movement = 1f - (float) Math.exp(-dt / 85f);
        turnSpeed += (targetSpeed - turnSpeed) * movement;
        pitchSpeed += (wantedPitchSpeed - pitchSpeed) * movement;
        angle = (float) Math.IEEEremainder(angle + turnSpeed * dt / 1000f, 2 * Math.PI);
        pitch = Math.max(-.68f, Math.min(.68f, pitch + pitchSpeed * dt / 1000f));
        if (!handPresent && clock && target == Shape.BASE) {
            angle *= 1f - easing;
            pitch *= 1f - easing;
        }
        float sin = (float) Math.sin(angle);
        float cos = (float) Math.cos(angle);
        float sinPitch = (float) Math.sin(pitch);
        float cosPitch = (float) Math.cos(pitch);
        canvas.drawColor(0xff050810);
        canvas.save();
        canvas.translate(width * 0.5f, height * (clock ? .5f : .53f));
        float zoom = Math.min(width, height) / 480f;
        canvas.scale(zoom, zoom);
        paint.setShader(atmosphere);
        canvas.drawCircle(0f, -18f, 225f, paint);
        paint.setShader(null);
        for (int i = 0; i < particles.length; i++) {
            Particle point = particles[i];
            int coordinate = 2 * i;
            float cloudX = point.cos * point.cloudRadius;
            float cloudZ = point.sin * point.cloudRadius;
            float baseX = point.cos * point.radius;
            float baseY = point.y;
            float baseZ = point.sin * point.radius;
            float slotX = 0f;
            float slotY = 0f;
            if (clock) {
                int slot = i / CELL_POINTS;
                float mix = transition(changedAt[slot], now);
                baseZ = -14f + (i % 5) * 7f;
                baseX = clockFrom[coordinate] + (clockTo[coordinate] - clockFrom[coordinate]) * mix;
                baseY = clockFrom[coordinate + 1] + (clockTo[coordinate + 1] - clockFrom[coordinate + 1]) * mix;
                // A slight depth offset reveals the sides even with the clock facing forward.
                baseX += baseZ * .18f;
                baseY -= baseZ * .12f;
                slotX = width * (slot % 2 == 0 ? -.08f : .08f) / zoom;
                slotY = height * (slot < 2 ? -.175f : .175f) / zoom;
                slotX *= 1f - spread;
                slotY *= 1f - spread;
            }
            float sourceX = baseX + (cloudX - baseX) * spread;
            float sourceY = baseY + (point.cloudY - baseY) * spread;
            float sourceZ = baseZ + (cloudZ - baseZ) * spread;
            float yawDepth = sourceZ * cos + sourceX * sin;
            float depth = yawDepth * cosPitch + sourceY * sinPitch;
            float perspective = 1f + depth / 670f;
            float x = slotX + (sourceX * cos - sourceZ * sin) * perspective;
            float y = slotY + (sourceY * cosPitch - yawDepth * sinPitch + depth * .12f) * perspective;
            x = sceneWeight * x + amountOne * digitOne[coordinate] + amountTwo * digitTwo[coordinate];
            y = sceneWeight * y + amountOne * digitOne[coordinate + 1] + amountTwo * digitTwo[coordinate + 1];
            float size = point.size * (1f + (perspective - 1f) * sceneWeight);
            float clockWeight = clock ? (1f - spread) * sceneWeight : 0f;
            boolean front = baseZ >= 0;
            size += (2.75f - size) * clockWeight;
            paint.setColor(point.color);
            paint.setAlpha((int) (38 - 21 * clockWeight));
            canvas.drawCircle(x, y, size * 2.35f, paint);
            paint.setAlpha((int) (160 + 78 * perspective / 1.3f - (front ? 0f : 31f * clockWeight)));
            canvas.drawCircle(x, y, size, paint);
        }
        if (!clock) {
            paint.setColor(0xffffd978);
            paint.setAlpha((int) (52 * (1f - spread) * sceneWeight));
            canvas.drawCircle(0f, -158f, 26f, paint);
            paint.setAlpha((int) (255 * (1f - spread) * sceneWeight));
            canvas.drawPath(star, paint);
        }
        canvas.restore();
    }

    private static final class Particle {
        final float cos, sin, radius, y, cloudRadius, cloudY, size;
        final int color;

        Particle(float cos, float sin, float radius, float y, float cloudRadius, float cloudY,
                 float size, int color) {
            this.cos = cos;
            this.sin = sin;
            this.radius = radius;
            this.y = y;
            this.cloudRadius = cloudRadius;
            this.cloudY = cloudY;
            this.size = size;
            this.color = color;
        }
    }
}
