package cn.rokid.clock;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

/** A turning miniature park. The park turns independently of the falling snow. */
final class FirstSnowFace implements ClockFace {
    static final String NAME = "first_snow";
    private static final int SNOW_MS = 20000;
    private static final int LIGHT_BANDS = 12;
    private static final float TAU = (float) (2 * Math.PI);
    private static final float LAMP_X = 80f;
    private static final float LAMP_Z = -33f;
    private static final float LAMP_HEIGHT = 193f;
    private static final float EDGE = 124f;
    private static final float[] OUTLINE = {-EDGE,-EDGE, EDGE,-EDGE, EDGE,EDGE, -EDGE,EDGE};
    private static final int BASE_FLAKES = 380;
    private static final Comparator<Face> BACK_TO_FRONT = new Comparator<Face>() {
        @Override public int compare(Face a, Face b) {
            return Float.compare(a.depth, b.depth);
        }
    };

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint present = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final RectF frameBounds = new RectF();
    private Bitmap frame;
    private Canvas frameCanvas;
    private final Path path = new Path();
    private final Path floorClip = new Path();
    private final RectF shadow = new RectF(143, 276, 497, 437);
    private final Shader background = new RadialGradient(320, 325, 299,
            new int[]{0xff263445, 0xff111b28, 0xff030509}, new float[]{0f,.49f,1f},
            Shader.TileMode.CLAMP);
    private final Shader contactShadow = new RadialGradient(323, 364, 171,
            new int[]{0xe0000000,0x72000000,0x00000000}, null, Shader.TileMode.CLAMP);
    private final Shader groundGlow = new RadialGradient(0, 0, 142,
            new int[]{0x86ffdca0,0x38d6a261,0x00d6a261}, null, Shader.TileMode.CLAMP);
    private final Shader lampGlow = new RadialGradient(0, 0, 115,
            new int[]{0x74ffe4a5,0x28ffc67c,0x00ffc67c}, new float[]{0f,.32f,1f},
            Shader.TileMode.CLAMP);
    private final Shader lampCore = new RadialGradient(0, 0, 41,
            new int[]{0x9cfff0c5,0x25ffe0a8,0x00ffe0a8}, null, Shader.TileMode.CLAMP);

    final SnowMotion motion;
    private final Face[] base;
    private final GroundPatch[] ground;
    private final Face[] furnishings;
    private final Flake[] snow = new Flake[620];
    private final float[][] snowPoints = new float[LIGHT_BANDS][snow.length * 2];
    private final int[] snowLengths = new int[LIGHT_BANDS];
    private final Face floor;
    private float sine;
    private float cosine;
    private float projectedX;
    private float projectedY;
    private float projectedDepth;

    FirstSnowFace() {
        this(new SnowMotion(1f / 40, true));
    }

    FirstSnowFace(SnowMotion motion) {
        this.motion = motion;
        Random random = new Random(2477L);
        List<Face> platform = new ArrayList<Face>();
        for (int i = 0; i < OUTLINE.length; i += 2) {
            int next = (i + 2) % OUTLINE.length;
            float x = OUTLINE[i], z = OUTLINE[i + 1];
            float nx = OUTLINE[next], nz = OUTLINE[next + 1];
            platform.add(new Face(i % 4 == 0 ? 0xff1c2731 : 0xff111b24,
                    x,-15,z, nx,-15,nz, nx,0,nz, x,0,z));
        }
        base = platform.toArray(new Face[platform.size()]);
        floor = plane(0xff8d9eaa, 0f, OUTLINE);

        List<Face> paving = new ArrayList<Face>();
        for (int z = -120; z < 120; z += 30) {
            for (int x = -120; x < 120; x += 30) {
                int shade = 151 + 4 * random.nextInt(8);
                int tile = 0xff000000 | (shade << 16) | ((shade + 8) << 8) | (shade + 15);
                paving.add(plane(tile, .3f, x+1,z+1, x+29,z+1, x+29,z+29, x+1,z+29));
            }
        }
        // Thin uneven drifts leave darker tiles showing around the edges.
        paving.add(plane(0xffc2ced3,.6f,
                -118,86, -124,61, -99,42, -75,45, -58,65, -22,63, 12,83, 20,95, -112,95));
        paving.add(plane(0xffd0d8db,.6f,
                -115,-89, -75,-91, -49,-72, -18,-68, -9,-46, -53,-48, -76,-57, -123,-60));
        paving.add(plane(0xffc5cfd2,.6f,
                40,84, 39,55, 56,37, 83,41, 97,22, 124,17, 125,85, 113,95, 73,95));
        paving.add(plane(0xffbbc7ce,.6f,
                59,-93, 116,-92, 125,-80, 123,-55, 98,-44, 72,-60, 42,-72));

        paving.add(plane(0xffc7d1d6,.6f,
                -107,30, -85,8, -45,1, -17,13, -7,28, -27,44, -74,48, -98,42));
        paving.add(plane(0xffccd5d8,.6f,
                24,-29, 49,-32, 78,-20, 84,1, 52,12, 23,3, 11,-12));
        paving.add(plane(0x28202b31,.7f, -105,-5, 36,-5, 49,20, -99,20));
        for (int i = 0; i < 124; i++) {
            float x = random.nextFloat() * 236f - 118f;
            float z = random.nextFloat() * 176f - 88f;
            float r = 1.1f + random.nextFloat() * 2.8f;
            int leaf = new int[]{0xffa27d38,0xffb99548,0xff826239,0xffc7aa62}[random.nextInt(4)];
            paving.add(plane(leaf,.9f,x-r,z,x+r*.45f,z-r*.8f,x+r,z+r*.7f,x,z+r));
        }
        Map<Integer, List<Face>> groundsByColor = new LinkedHashMap<Integer, List<Face>>();
        for (Face tile : paving) {
            List<Face> tiles = groundsByColor.get(tile.color);
            if (tiles == null) {
                tiles = new ArrayList<Face>();
                groundsByColor.put(tile.color, tiles);
            }
            tiles.add(tile);
        }
        ground = new GroundPatch[groundsByColor.size()];
        int batch = 0;
        for (Map.Entry<Integer, List<Face>> entry : groundsByColor.entrySet()) {
            ground[batch++] = new GroundPatch(entry.getKey(), entry.getValue());
        }

        List<Face> objects = new ArrayList<Face>();
        int iron = 0xff2f3c46;
        int wood = 0xff986344;
        List<Face> bench = new ArrayList<Face>();
        for (int x : new int[]{-77,28}) {
            box(bench,x-3,0,-1,x+3,43,7,iron);
            box(bench,x-3,0,28,x+3,42,35,iron);
            box(bench,x-3,50,-4,x+3,55,33,iron);
            box(bench,x-2,39,27,x+2,54,32,iron);
        }
        for (int z = 0; z < 36; z += 8) box(bench,-88,33,z,39,37,z+6,wood);
        for (int y = 48; y <= 76; y += 9) box(bench,-90,y,-7,41,y+6,-1,wood);
        int frost = 0xffe4e9e9;
        bench.add(plane(frost,37.4f,-86,0, -38,0, -23,2, -31,5, -66,6, -85,4));
        bench.add(plane(frost,37.4f,-12,17, 26,16, 36,18, 33,21, 2,22, -18,20));
        bench.add(plane(frost,37.4f,-75,26, -45,24, -24,25, -26,28, -63,30, -79,28));
        bench.add(plane(frost,81.4f,-84,-7, -43,-7, -30,-5, -38,-2, -79,-2));
        for (Face face : bench) {
            for (int i = 2; i < face.xyz.length; i += 3) face.xyz[i] -= 32f;
        }
        objects.addAll(bench);
        box(objects,LAMP_X-9,0,LAMP_Z-9,LAMP_X+9,6,LAMP_Z+9,iron);
        box(objects,LAMP_X-4,6,LAMP_Z-4,LAMP_X+4,22,LAMP_Z+4,iron);
        box(objects,LAMP_X-2,22,LAMP_Z-2,LAMP_X+2,LAMP_HEIGHT-14,LAMP_Z+2,iron);
        box(objects,LAMP_X-8,LAMP_HEIGHT-16,LAMP_Z-8,LAMP_X+8,LAMP_HEIGHT-12,LAMP_Z+8,0xff353638);
        box(objects,LAMP_X-7,LAMP_HEIGHT-12,LAMP_Z-7,LAMP_X+7,LAMP_HEIGHT+4,LAMP_Z+7,0xffffe6ab);
        box(objects,LAMP_X-10,LAMP_HEIGHT+4,LAMP_Z-10,LAMP_X+10,LAMP_HEIGHT+7,LAMP_Z+10,iron);
        float cap = LAMP_HEIGHT+7;
        for (int i=0; i<4; i++) {
            int[] corners = {-10,-10, 10,-10, 10,10, -10,10};
            int next = (i+1)%4;
            objects.add(new Face(i%2==0 ? 0xff34404b : 0xff202a35,
                    LAMP_X+corners[2*i],cap,LAMP_Z+corners[2*i+1],
                    LAMP_X+corners[2*next],cap,LAMP_Z+corners[2*next+1],
                    LAMP_X,cap+8,LAMP_Z));
        }
        furnishings = objects.toArray(new Face[objects.size()]);

        for (int i = 0; i < snow.length; i++) {
            // Scatter every block of 100 flakes across the full square, including all four corners.
            float x = ((i % 10 + random.nextFloat()) / 10f * 2 - 1) * EDGE;
            float z = ((i / 10 % 10 + random.nextFloat()) / 10f * 2 - 1) * EDGE;
            snow[i] = new Flake(x, z, random.nextFloat(), random.nextFloat()*TAU,
                    .55f+random.nextFloat()*1.35f, 1+random.nextInt(3));
        }
    }

    @Override public String name() { return NAME; }

    @Override public void draw(Canvas canvas, int width, int height, long nowMillis) {
        if (frame == null) {
            frame = Bitmap.createBitmap(512, 384, Bitmap.Config.ARGB_8888);
            frameCanvas = new Canvas(frame);
        }
        frameCanvas.save();
        frameCanvas.scale(.8f, .8f);
        render(frameCanvas);
        frameCanvas.restore();
        float scale = Math.min(width / 640f, height / 480f);
        float left = (width - 640 * scale) / 2f;
        float top = (height - 480 * scale) / 2f;
        frameBounds.set(left, top, width - left, height - top);
        canvas.drawColor(0xff030509);
        canvas.drawBitmap(frame, null, frameBounds, present);
    }

    private void render(Canvas canvas) {
        long now = SystemClock.uptimeMillis();
        float rotation = motion.advance(now);
        float loop = (now % SNOW_MS) / (float) SNOW_MS;
        sine = (float) Math.sin(TAU * rotation + .5f);
        cosine = (float) Math.cos(TAU * rotation + .5f);
        canvas.drawColor(0xff030509);
        paint.setAlpha(255);
        paint.setShader(background);
        canvas.drawRect(0, 0, 640, 480, paint);
        paint.setShader(contactShadow);
        canvas.drawOval(shadow, paint);
        paint.setShader(null);
        drawSorted(canvas, base);
        floor.project(this);
        writePath(floor, floorClip);
        paint.setColor(floor.color);
        canvas.drawPath(floorClip, paint);
        canvas.save();
        canvas.clipPath(floorClip);
        for (GroundPatch patch : ground) {
            path.reset();
            for (Face tile : patch.tiles) {
                tile.project(this);
                addContour(tile, path);
            }
            paint.setColor(patch.color);
            canvas.drawPath(path, paint);
        }
        project(LAMP_X, 1, LAMP_Z);
        glow(canvas, projectedX, projectedY, 142, groundGlow);
        canvas.restore();

        project(LAMP_X, LAMP_HEIGHT, LAMP_Z);
        float lampScreenX = projectedX;
        float lampScreenY = projectedY;
        glow(canvas, lampScreenX, lampScreenY + 34, 115, lampGlow);
        drawSnow(canvas, loop, false);
        drawSorted(canvas, furnishings);
        glow(canvas, lampScreenX, lampScreenY, 41, lampCore);
        drawSnow(canvas, loop, true);
    }

    private void project(float x, float y, float z) {
        float turnX = x * cosine - z * sine;
        float turnZ = x * sine + z * cosine;
        projectedDepth = turnZ * .86f + y * .49f;
        float perspective = 1f / (1f - .0008f * projectedDepth);
        projectedX = 320f + turnX * perspective;
        projectedY = 333f + (turnZ * .49f - y * .87f) * perspective;
    }

    private void drawSorted(Canvas canvas, Face[] faces) {
        for (Face face : faces) face.project(this);
        Arrays.sort(faces, BACK_TO_FRONT);
        for (Face face : faces) drawFace(canvas, face);
    }

    private void drawFace(Canvas canvas, Face face) {
        writePath(face, path);
        paint.setColor(face.color);
        canvas.drawPath(path, paint);
    }

    private static void writePath(Face face, Path target) {
        target.reset();
        addContour(face, target);
    }

    private static void addContour(Face face, Path target) {
        target.moveTo(face.xy[0], face.xy[1]);
        for (int i = 2; i < face.xy.length; i += 2) target.lineTo(face.xy[i], face.xy[i+1]);
        target.close();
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

    private void drawSnow(Canvas canvas, float loop, boolean front) {
        Arrays.fill(snowLengths, 0);
        float density = motion.snowfall();
        int count = BASE_FLAKES + Math.round((snow.length - BASE_FLAKES) * density);
        for (int i = 0; i < count; i++) {
            Flake flake = snow[i];
            float phase = flake.phase + flake.cycles * loop;
            phase -= (float) Math.floor(phase);
            float y = 3f + (1f-phase) * 227f;
            float x = Math.max(-EDGE, Math.min(EDGE, flake.x + 5f * (float) Math.sin(loop * TAU * flake.cycles + flake.sway)));
            float z = flake.z;
            float viewZ = x * sine + z * cosine;
            if ((viewZ >= 0) != front) continue;
            float dx = x-LAMP_X, dz = z-LAMP_Z;
            float reach = 64f + Math.max(0,LAMP_HEIGHT-y)*.53f;
            float light = Math.max(0f,1f-(dx*dx+dz*dz)/(reach*reach));
            if (y > LAMP_HEIGHT) light *= Math.max(0,1-(y-LAMP_HEIGHT)/29);
            float fade = Math.min(1f,Math.min(phase,1f-phase)*18f);
            if (fade < .06f) continue;
            int alpha = Math.min(2, (int)(((44 + 204*light) * fade) / 86f));
            int band = alpha + (flake.radius >= 1.3f ? 3 : 0) + (light > .27f ? 6 : 0);
            project(x,y,z);
            int offset = snowLengths[band];
            snowPoints[band][offset] = projectedX;
            snowPoints[band][offset + 1] = projectedY;
            snowLengths[band] += 2;
        }
        paint.setStrokeCap(Paint.Cap.ROUND);
        for (int band = 0; band < LIGHT_BANDS; band++) {
            if (snowLengths[band] == 0) continue;
            paint.setColor(band >= 6 ? 0xffffecd1 : 0xffacc3df);
            paint.setAlpha(44 + (band % 3) * 79);
            paint.setStrokeWidth(((band % 6) >= 3 ? 1.75f : 1.05f) + density * 1.35f);
            canvas.drawPoints(snowPoints[band], 0, snowLengths[band], paint);
        }
    }

    private static Face plane(int color, float y, float... xz) {
        float[] xyz = new float[xz.length/2*3];
        for (int i=0,j=0;i<xz.length;i+=2,j+=3) {
            xyz[j]=xz[i];
            xyz[j+1]=y;
            xyz[j+2]=xz[i+1];
        }
        return new Face(color,xyz);
    }

    private static void box(List<Face> faces, float x, float y, float z,
                            float r, float t, float b, int color) {
        faces.add(new Face(tint(color,.77f), x,y,z, r,y,z, r,t,z, x,t,z));
        faces.add(new Face(tint(color,.89f), r,y,b, x,y,b, x,t,b, r,t,b));
        faces.add(new Face(tint(color,.62f), x,y,b, x,y,z, x,t,z, x,t,b));
        faces.add(new Face(tint(color,.96f), r,y,z, r,y,b, r,t,b, r,t,z));
        faces.add(plane(tint(color,1.15f),t,x,z,r,z,r,b,x,b));
    }

    private static int tint(int color, float shade) {
        int red = Math.min(255,(int)((color>>16&255)*shade));
        int green = Math.min(255,(int)((color>>8&255)*shade));
        int blue = Math.min(255,(int)((color&255)*shade));
        return 0xff000000 | red<<16 | green<<8 | blue;
    }

    private static final class GroundPatch {
        final int color;
        final Face[] tiles;

        GroundPatch(int color, List<Face> tiles) {
            this.color = color;
            this.tiles = tiles.toArray(new Face[tiles.size()]);
        }
    }

    private static final class Face {
        final int color;
        final float[] xyz, xy;
        float depth;

        Face(int color, float... xyz) {
            this.color=color;
            this.xyz=xyz;
            xy=new float[xyz.length/3*2];
        }

        void project(FirstSnowFace surface) {
            depth=0;
            for (int i=0,j=0;i<xyz.length;i+=3,j+=2) {
                surface.project(xyz[i],xyz[i+1],xyz[i+2]);
                xy[j]=surface.projectedX;
                xy[j+1]=surface.projectedY;
                depth+=surface.projectedDepth;
            }
            depth /= xyz.length/3;
        }
    }

    private static final class Flake {
        final float x, z, phase, sway, radius;
        final int cycles;

        Flake(float x, float z, float phase, float sway, float radius, int cycles) {
            this.x=x;
            this.z=z;
            this.phase=phase;
            this.sway=sway;
            this.radius=radius;
            this.cycles=cycles;
        }
    }
}
