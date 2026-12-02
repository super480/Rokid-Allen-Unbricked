package cn.rokid.bridge;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.util.SparseArray;
import android.view.Choreographer;
import android.view.View;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Android 4.4 (API 19) native 640x480 record-shelf browser view.
 *
 * Key architecture & performance characteristics:
 * - Center square cover (320, 224) aligns pixel-for-pixel with NowPlayingView's
 *   circular cover center (320, 224), radius 168px (diameter 336px).
 * - Song title + artist render cleanly above the cover; album name renders below
 *   (gracefully omitted when empty).
 * - Smooth square-to-circle morph transition on confirm using BitmapShader +
 *   drawRoundRect (anti-aliased, zero clipPath, zero per-frame allocations),
 *   seamlessly crossfading into NowPlayingView once Host confirms playback.
 * - VSync-aligned Choreographer ticker + zero per-frame heap allocations in onDraw
 *   (pooled MutableCardPose[], single unit shade LinearGradient + Matrix, pre-built
 *   placeholder gradients, cached fitted strings via Paint.breakText, RGB_565 static
 *   backdrop, axis-aligned fast path for centered cover, no expensive per-frame
 *   perspective reflection pass).
 */
public final class VinylBrowserView extends View {

    private static final String TAG = "VinylBrowserView";
    private static final int WINDOW_FETCH_RADIUS = 6;
    private static final int WINDOW_PREFETCH_MARGIN = 3;
    private static final int METADATA_KEEP_RADIUS = 24;
    private static final int COVER_KEEP_RADIUS = 4;

    // Layout anchors in 640x480 logical space (cover sits at y=118..330, center=(320,224)).
    private static final float HEADER_Y = 26f;
    private static final float TITLE_Y = 66f;
    private static final float ARTIST_Y = 92f;
    private static final float ALBUM_Y = 370f;
    private static final float INDICATOR_Y = 416f;
    private static final float FOOTER_Y = 452f;

    // Exact NowPlayingView heading coordinates for seamless morph handoff.
    private static final float NP_HEAD_SIZE = 21f;
    private static final float NP_ARTIST_Y = 21f;
    private static final float NP_TITLE_Y = 46f;
    private static final float NP_LYRIC_WIDTH = 580f;

    // Morph transition states and durations.
    private static final int MORPH_NONE = 0;
    private static final int MORPH_EXPANDING = 1;
    private static final int MORPH_HOLDING_CIRCLE = 2;
    private static final int MORPH_CROSSFADE = 3;
    private static final int MORPH_REVERTING = 4;

    private static final long MORPH_EXPAND_MS = 380L;
    private static final long MORPH_CROSSFADE_MS = 150L;
    private static final long MORPH_REVERT_MS = 220L;

    private static final float COVER_SRC = VinylCoverCache.THUMB_PIXELS;
    private static final float CARD_CORNER_IN_SRC =
            VinylCarouselModel.CORNER_RADIUS * (COVER_SRC / VinylCarouselModel.BASE_SIZE);

    private static final int[] PLACEHOLDER_TOP = {
            0xFF253252, 0xFF33264D, 0xFF1E3A46, 0xFF422A38, 0xFF2B352C, 0xFF3A3122
    };
    private static final int[] PLACEHOLDER_BOTTOM = {
            0xFF101626, 0xFF161126, 0xFF0D1B22, 0xFF1C1119, 0xFF121814, 0xFF1A150E
    };

    private static final int PERF_RING_CAP = 240;

    static final class TrackSlot {
        final int index;
        final String trackKey;
        final String kind;
        final String name;
        final String artist;
        final String album;
        final String coverUrl;

        // Pre-fitted strings cached off the draw hot path.
        final String fittedTitle;
        final String fittedArtist;
        final String fittedAlbum;
        final String fittedNpTitle;
        final String fittedNpArtist;
        final String phLine1;
        final String phLine2;
        final String phArtist;

        TrackSlot(int index, String trackKey, String kind,
                  String name, String artist, String album, String coverUrl,
                  String fittedTitle, String fittedArtist, String fittedAlbum,
                  String fittedNpTitle, String fittedNpArtist,
                  String phLine1, String phLine2, String phArtist) {
            this.index = index;
            this.trackKey = trackKey == null ? "" : trackKey;
            this.kind = kind == null ? "" : kind;
            this.name = name == null ? "" : name;
            this.artist = artist == null ? "" : artist;
            this.album = album == null ? "" : album;
            this.coverUrl = coverUrl == null ? "" : coverUrl;
            this.fittedTitle = fittedTitle;
            this.fittedArtist = fittedArtist;
            this.fittedAlbum = fittedAlbum;
            this.fittedNpTitle = fittedNpTitle;
            this.fittedNpArtist = fittedNpArtist;
            this.phLine1 = phLine1;
            this.phLine2 = phLine2;
            this.phArtist = phArtist;
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService windowExecutor = Executors.newSingleThreadExecutor(new ThreadFactory() {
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
            }, "VinylWindowFetch");
            t.setDaemon(true);
            return t;
        }
    });
    private final VinylCarouselModel.Animator animator = new VinylCarouselModel.Animator(0, 0);
    private final SparseArray<TrackSlot> slots = new SparseArray<TrackSlot>();
    private final Set<Integer> pendingWindowCenters = new HashSet<Integer>();
    private final Set<String> reusableKeepKeys = new HashSet<String>(16);
    private final VinylCoverCache coverCache;

    // Zero-allocation card pose pool for onDraw().
    private final VinylCarouselModel.MutableCardPose[] posePool =
            new VinylCarouselModel.MutableCardPose[VinylCarouselModel.MAX_VISIBLE_CARDS];

    // Preallocated paints, shaders, matrices and geometries (zero allocations in onDraw).
    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint backdropPaint = new Paint();
    private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shadePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final LinearGradient unitShadeGradient;
    private final Matrix shadeMatrix = new Matrix();
    private final LinearGradient[] placeholderGradients = new LinearGradient[PLACEHOLDER_TOP.length];
    private final Paint emptyCardFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final Paint titlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint artistPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint albumPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint npHeadPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint statusPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint cardFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint cardStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint cardTitlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint cardArtistPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint holdBackdropPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint holdTrackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint holdArcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bannerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    // Morph-to-NowPlaying paints & matrices.
    private final Paint morphBgPaint = new Paint();
    private final Paint morphHaloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint morphBitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint morphPlaceholderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint morphNotePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Matrix morphMatrix = new Matrix();
    private final RectF morphSrcRect = new RectF(2f, 2f, COVER_SRC - 2f, COVER_SRC - 2f);

    private final Matrix polyMatrix = new Matrix();
    private final Path quadPath = new Path();
    private final Rect fullSrcRect = new Rect(0, 0, VinylCoverCache.THUMB_PIXELS, VinylCoverCache.THUMB_PIXELS);
    private final RectF rectF = new RectF();
    private final float[] srcQuad = new float[]{
            0f, 0f, COVER_SRC, 0f, COVER_SRC, COVER_SRC, 0f, COVER_SRC
    };
    private final float[] dstQuad = new float[8];

    private Bitmap staticBackdrop = null;
    private String sessionId = "";
    private int totalCount = 0;
    private int lastSyncedCenter = -1;
    private int cachedCounterNearest = Integer.MIN_VALUE;
    private int cachedCounterTotal = Integer.MIN_VALUE;
    private String cachedCounterText = "00 / 00";

    private volatile String hostBase = "";
    private volatile String hostToken = "";
    private volatile boolean stopped = false;
    private boolean frameScheduled = false;
    private Runnable onSettledListener = null;
    private float holdProgress = 0f;
    private String statusBanner = "";
    private String fittedBanner = "";

    // Square -> Circle morph transition state.
    private int morphState = MORPH_NONE;
    private long morphStartMs = 0L;
    private float morphStartProgress = 0f;
    private float morphProgress = 0f;      // 0 = square shelf, 1 = circular NowPlaying cover
    private float morphCrossfade = 0f;     // 0 = opaque, 1 = faded out to reveal NowPlayingView
    private boolean morphPreviewFrozen = false;
    private int morphTrackIndex = -1;
    private String morphTrackKey = "";
    private String morphTrackName = "";
    private String morphTrackArtist = "";
    private Bitmap morphShaderSource = null;
    private BitmapShader morphBitmapShader = null;
    private boolean morphFinishPending = false;
    private Runnable onMorphFinishedCallback = null;

    // Lightweight frame timing telemetry for on-device smoothness verification.
    private long perfLastFrameNs = 0L;
    private final float[] perfFrameMs = new float[PERF_RING_CAP];
    private final float[] perfDrawMs = new float[PERF_RING_CAP];
    private int perfCount = 0;
    private int perfWriteIdx = 0;
    private int perfTotalFrames = 0;
    private float perfMaxFrameMs = 0f;
    private float perfMaxDrawMs = 0f;

    private final Runnable clearBannerTask = new Runnable() {
        @Override
        public void run() {
            if (!statusBanner.isEmpty()) {
                statusBanner = "";
                fittedBanner = "";
                invalidate();
            }
        }
    };

    private final Choreographer.FrameCallback vsyncCallback = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            frameScheduled = false;
            if (stopped) return;
            recordFrameInterval(frameTimeNanos);
            long now = SystemClock.uptimeMillis();
            boolean keepRunning = advanceFrame(now);
            invalidate();
            if (keepRunning) {
                scheduleNextFrame();
            }
        }
    };

    public VinylBrowserView(Context context) {
        super(context);
        for (int i = 0; i < posePool.length; i++) {
            posePool[i] = new VinylCarouselModel.MutableCardPose();
        }
        this.coverCache = new VinylCoverCache(main, new VinylCoverCache.Callback() {
            @Override
            public void onCoverUpdated(String sid, String trackKey) {
                if (!stopped && sid != null && sid.equals(sessionId)) {
                    if (morphState != MORPH_NONE && trackKey != null && trackKey.equals(morphTrackKey)) {
                        refreshMorphShader(trackKey);
                    }
                    invalidate();
                }
            }
        });

        bgPaint.setShader(new LinearGradient(
                0f, 0f, 0f, VinylCarouselModel.STAGE_HEIGHT,
                new int[]{0xFF090C15, 0xFF070910, 0xFF04050A},
                new float[]{0f, 0.58f, 1f},
                Shader.TileMode.CLAMP));

        glowPaint.setShader(new RadialGradient(
                VinylCarouselModel.CENTER_X, VinylCarouselModel.CENTER_Y - 8f, 290f,
                new int[]{0x424AC1FF, 0x164AC1FF, 0x00000000},
                new float[]{0f, 0.55f, 1f},
                Shader.TileMode.CLAMP));

        // Unit directional shade gradient (x: 0 -> 1, inner edge 100% -> outer edge 44%),
        // transformed per card via Matrix with zero per-frame allocations.
        unitShadeGradient = new LinearGradient(
                0f, 0f, 1f, 0f,
                0xFF04060C, 0x7004060C,
                Shader.TileMode.CLAMP);
        shadePaint.setStyle(Paint.Style.FILL);
        shadePaint.setShader(unitShadeGradient);

        for (int i = 0; i < PLACEHOLDER_TOP.length; i++) {
            placeholderGradients[i] = new LinearGradient(
                    0f, 0f, COVER_SRC, COVER_SRC,
                    PLACEHOLDER_TOP[i], PLACEHOLDER_BOTTOM[i],
                    Shader.TileMode.CLAMP);
        }

        float emptyHalf = VinylCarouselModel.BASE_SIZE * 0.5f;
        emptyCardFillPaint.setStyle(Paint.Style.FILL);
        emptyCardFillPaint.setShader(new LinearGradient(
                VinylCarouselModel.CENTER_X - emptyHalf,
                VinylCarouselModel.CENTER_Y - emptyHalf,
                VinylCarouselModel.CENTER_X + emptyHalf,
                VinylCarouselModel.CENTER_Y + emptyHalf,
                0xFF1A2236, 0xFF0E1320, Shader.TileMode.CLAMP));

        backdropPaint.setFilterBitmap(false);
        backdropPaint.setDither(false);

        shadowPaint.setStyle(Paint.Style.FILL);

        titlePaint.setColor(0xFFF8FAFC);
        titlePaint.setTextSize(22f);
        titlePaint.setTextAlign(Paint.Align.CENTER);
        titlePaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));

        artistPaint.setColor(0xFFA8B9D4);
        artistPaint.setTextSize(15f);
        artistPaint.setTextAlign(Paint.Align.CENTER);

        albumPaint.setColor(0xFFC4D2E8);
        albumPaint.setTextSize(15.5f);
        albumPaint.setTextAlign(Paint.Align.CENTER);

        npHeadPaint.setColor(0xFFF2F6FF);
        npHeadPaint.setTextSize(NP_HEAD_SIZE);
        npHeadPaint.setTextAlign(Paint.Align.CENTER);
        npHeadPaint.setFakeBoldText(true);

        statusPaint.setTextSize(13f);
        statusPaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));

        pillPaint.setStyle(Paint.Style.FILL);

        cardFillPaint.setStyle(Paint.Style.FILL);
        cardStrokePaint.setStyle(Paint.Style.STROKE);
        cardStrokePaint.setStrokeWidth(1.8f);

        cardTitlePaint.setColor(0xFFF5F8FF);
        cardTitlePaint.setTextSize(26f);
        cardTitlePaint.setTextAlign(Paint.Align.CENTER);
        cardTitlePaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));

        cardArtistPaint.setColor(0xB8C6D6F0);
        cardArtistPaint.setTextSize(16f);
        cardArtistPaint.setTextAlign(Paint.Align.CENTER);

        holdBackdropPaint.setStyle(Paint.Style.FILL);
        holdBackdropPaint.setColor(0xA8070C18);

        holdTrackPaint.setStyle(Paint.Style.STROKE);
        holdTrackPaint.setStrokeWidth(7f);
        holdTrackPaint.setColor(0x40E8F2FF);

        holdArcPaint.setStyle(Paint.Style.STROKE);
        holdArcPaint.setStrokeWidth(7f);
        holdArcPaint.setStrokeCap(Paint.Cap.ROUND);
        holdArcPaint.setColor(0xFF4AC1FF);

        bannerPaint.setTextSize(13f);
        bannerPaint.setTextAlign(Paint.Align.CENTER);
        bannerPaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));

        morphBgPaint.setStyle(Paint.Style.FILL);
        morphBgPaint.setColor(0xF20E1220);

        // Matches NowPlayingView's outer halo & placeholder disc pixel-for-pixel.
        morphHaloPaint.setShader(new RadialGradient(
                VinylCarouselModel.CENTER_X, VinylCarouselModel.CENTER_Y,
                VinylCarouselModel.NOW_PLAYING_COVER_RADIUS + 14f,
                new int[]{0x00000000, 0x00000000, 0x1F4AC1FF, 0x00000000},
                new float[]{0f, 0.86f, 0.95f, 1f},
                Shader.TileMode.CLAMP));

        morphPlaceholderPaint.setStyle(Paint.Style.FILL);
        morphPlaceholderPaint.setColor(0xFF1B2233);

        morphNotePaint.setColor(0xFF4AC1FF);
        morphNotePaint.setTextSize(110f);
        morphNotePaint.setTextAlign(Paint.Align.CENTER);
    }

    public void configureHost(String base, String token) {
        this.hostBase = base == null ? "" : base.replaceAll("/+$", "");
        this.hostToken = token == null ? "" : token;
        coverCache.configureHost(this.hostBase, this.hostToken);
    }

    /** Open a browsing session with an initial host window payload. */
    public void openSession(JSONObject payload) {
        if (payload == null) return;
        stopped = false;
        cancelFrameSchedule();
        main.removeCallbacks(clearBannerTask);
        onSettledListener = null;
        holdProgress = 0f;
        statusBanner = "";
        fittedBanner = "";
        resetMorphState();
        resetPerfStats();

        String nextSid = safeStr(payload, "session_id");
        int total = Math.max(0, payload.optInt("total", 0));
        int current = payload.optInt("current_index", total > 0 ? 0 : -1);

        sessionId = nextSid;
        totalCount = total;
        lastSyncedCenter = -1;
        slots.clear();
        pendingWindowCenters.clear();
        coverCache.setSession(sessionId);

        animator.reset(totalCount, current, SystemClock.uptimeMillis());
        mergeItems(payload.optJSONArray("items"));
        syncCenterResourcesIfChanged(animator.getTargetIndex(), true);
        invalidate();
    }

    /** Apply supplemental window items without disturbing active sliding/animation. */
    public void applyWindowUpdate(JSONObject payload) {
        if (stopped || payload == null) return;
        String sid = safeStr(payload, "session_id");
        if (!sid.isEmpty() && !sid.equals(sessionId)) return;
        mergeItems(payload.optJSONArray("items"));
        syncWindowCovers(animator.getActiveFocusIndex());
        invalidate();
    }

    /** Continuous velocity drive (+ next, - prev, 0 stop & snap) aligned with CrystalTreeFace. */
    public boolean setDriveVelocity(float tracksPerSec) {
        if (stopped || totalCount <= 0 || morphState != MORPH_NONE) return false;
        long now = SystemClock.uptimeMillis();
        boolean active = animator.setDriveVelocity(tracksPerSec, now);
        if (active) {
            scheduleNextFrame();
        } else if (onSettledListener != null && !animator.isAnimating()) {
            Runnable cb = onSettledListener;
            onSettledListener = null;
            cb.run();
        }
        syncCenterResourcesIfChanged(animator.getActiveFocusIndex(), false);
        invalidate();
        return active;
    }

    public boolean isDriving() {
        return animator.isDriving();
    }

    /** Continuous palm-follow scrub (+ next, - prev); immediately keeps up with hand. */
    public boolean scrubBy(float deltaTracks) {
        if (stopped || totalCount <= 0 || morphState != MORPH_NONE) return false;
        long now = SystemClock.uptimeMillis();
        boolean moved = animator.scrubBy(deltaTracks, now);
        if (moved) {
            scheduleNextFrame();
        }
        syncCenterResourcesIfChanged(animator.getActiveFocusIndex(), false);
        invalidate();
        return moved;
    }

    /** Immediately stop palm-follow and gently snap to the nearest integer track. */
    public boolean snapToNearest() {
        if (stopped || totalCount <= 0 || morphState != MORPH_NONE) return false;
        long now = SystemClock.uptimeMillis();
        boolean snapping = animator.snapToNearest(now);
        if (snapping) {
            scheduleNextFrame();
        } else if (onSettledListener != null && !animator.isAnimating()) {
            Runnable cb = onSettledListener;
            onSettledListener = null;
            cb.run();
        }
        syncCenterResourcesIfChanged(animator.getTargetIndex(), false);
        invalidate();
        return snapping;
    }

    /** Discrete relative flip (+1 next / -1 prev) for API/debug control. */
    public boolean step(int delta) {
        if (stopped || totalCount <= 0 || morphState != MORPH_NONE) return false;
        long now = SystemClock.uptimeMillis();
        boolean started = animator.step(delta, now);
        if (started) {
            scheduleNextFrame();
        }
        syncCenterResourcesIfChanged(animator.getTargetIndex(), false);
        invalidate();
        return started;
    }

    /** Flip directly to a target track index with smooth local interpolation. */
    public boolean flipTo(int targetIndex) {
        if (stopped || totalCount <= 0 || morphState != MORPH_NONE) return false;
        long now = SystemClock.uptimeMillis();
        boolean started = animator.flipTo(targetIndex, now);
        if (started) {
            scheduleNextFrame();
        }
        syncCenterResourcesIfChanged(animator.getTargetIndex(), false);
        invalidate();
        return started;
    }

    /** Begin the smooth square -> circle morph transition centered at (320, 224). */
    public void startMorphToNowPlaying(int index, String trackKey, String fallbackTitle) {
        if (stopped) return;
        morphPreviewFrozen = false;
        morphFinishPending = false;
        onMorphFinishedCallback = null;
        setAlpha(1f);

        int idx = index >= 0 ? index : animator.getNearestIndex();
        if (idx >= 0) {
            animator.jumpTo(idx, SystemClock.uptimeMillis());
        }
        TrackSlot slot = idx >= 0 ? slots.get(idx) : null;
        morphTrackIndex = idx;
        morphTrackKey = (trackKey != null && !trackKey.isEmpty())
                ? trackKey
                : (slot != null ? slot.trackKey : "");
        morphTrackName = slot != null && !slot.name.isEmpty()
                ? slot.name : (fallbackTitle == null ? "" : fallbackTitle);
        morphTrackArtist = slot != null ? slot.artist : "";

        refreshMorphShader(morphTrackKey);

        morphState = MORPH_EXPANDING;
        morphStartMs = SystemClock.uptimeMillis();
        morphStartProgress = morphProgress;
        morphCrossfade = 0f;
        holdProgress = 0f;
        scheduleNextFrame();
        invalidate();
    }

    /**
     * Complete the morph once Host has queued playback and NowPlayingView underneath
     * is ready. Ensures the expand animation finishes before crossfading out.
     */
    public void completeMorphAndCrossfade(Runnable onFinished) {
        if (stopped) {
            if (onFinished != null) onFinished.run();
            return;
        }
        onMorphFinishedCallback = onFinished;
        morphPreviewFrozen = false;
        if (morphState == MORPH_NONE) {
            TrackSlot cur = getCurrentTrack();
            startMorphToNowPlaying(
                    cur != null ? cur.index : animator.getNearestIndex(),
                    cur != null ? cur.trackKey : "",
                    cur != null ? cur.name : "");
            morphFinishPending = true;
            return;
        }
        if (morphState == MORPH_EXPANDING) {
            morphFinishPending = true;
            scheduleNextFrame();
            return;
        }
        if (morphState == MORPH_HOLDING_CIRCLE) {
            morphState = MORPH_CROSSFADE;
            morphStartMs = SystemClock.uptimeMillis();
            morphCrossfade = 0f;
            morphFinishPending = false;
            scheduleNextFrame();
            invalidate();
            return;
        }
        if (morphState == MORPH_CROSSFADE) {
            scheduleNextFrame();
            return;
        }
        if (onFinished != null) {
            onMorphFinishedCallback = null;
            onFinished.run();
        }
    }

    /** Smoothly revert morph back to square shelf when playback fails or times out. */
    public void cancelMorph() {
        if (stopped || morphState == MORPH_NONE) return;
        morphPreviewFrozen = false;
        morphFinishPending = false;
        onMorphFinishedCallback = null;
        setAlpha(1f);
        morphState = MORPH_REVERTING;
        morphStartMs = SystemClock.uptimeMillis();
        morphStartProgress = morphProgress;
        morphCrossfade = 0f;
        scheduleNextFrame();
        invalidate();
    }

    /** Debug helper for on-device verification snapshots of intermediate morph frames. */
    public void setMorphPreviewProgress(float progress) {
        if (stopped) return;
        float clamped = VinylCarouselModel.clampf(progress, 0f, 1f);
        if (clamped <= 0.001f) {
            resetMorphState();
            invalidate();
            return;
        }
        TrackSlot slot = getCurrentTrack();
        morphTrackIndex = slot != null ? slot.index : animator.getNearestIndex();
        morphTrackKey = slot != null ? slot.trackKey : "";
        morphTrackName = slot != null ? slot.name : "";
        morphTrackArtist = slot != null ? slot.artist : "";
        refreshMorphShader(morphTrackKey);
        morphPreviewFrozen = true;
        morphState = MORPH_HOLDING_CIRCLE;
        morphProgress = clamped;
        morphCrossfade = 0f;
        setAlpha(1f);
        invalidate();
    }

    public boolean isMorphActive() {
        return morphState != MORPH_NONE;
    }

    /** Return cached thumbnail bitmap for pre-warming NowPlayingView before crossfade. */
    public Bitmap getCachedCoverForTrack(String trackKey) {
        if (trackKey == null || trackKey.isEmpty()) return null;
        Bitmap bmp = coverCache.get(trackKey);
        return (bmp != null && !bmp.isRecycled()) ? bmp : null;
    }

    /** Register a one-shot callback invoked as soon as the current snap/flip settles. */
    public void setOnSettledListener(Runnable listener) {
        if (listener == null) {
            this.onSettledListener = null;
            return;
        }
        if (!animator.isAnimating()) {
            listener.run();
            return;
        }
        this.onSettledListener = listener;
    }

    /** Update cancellable Closed_Fist confirmation ring progress [0..1]. */
    public void setHoldProgress(float progress) {
        float clamped = VinylCarouselModel.clampf(progress, 0f, 1f);
        if (Math.abs(clamped - this.holdProgress) < 0.004f
                && ((clamped == 0f) == (this.holdProgress == 0f))) {
            return;
        }
        this.holdProgress = clamped;
        invalidate();
    }

    public float getHoldProgress() {
        return holdProgress;
    }

    /** Show a transient status/error banner at the bottom (empty clears). */
    public void setStatusBanner(String message) {
        String safe = message == null ? "" : message.trim();
        main.removeCallbacks(clearBannerTask);
        if (safe.equals(this.statusBanner)) return;
        this.statusBanner = safe;
        this.fittedBanner = safe.isEmpty() ? "" : fitText(bannerPaint, safe, 580f);
        if (!safe.isEmpty() && !safe.contains("等待") && !safe.contains("正在确认")) {
            main.postDelayed(clearBannerTask, 3800L);
        }
        invalidate();
    }

    public String getSessionId() {
        return sessionId;
    }

    public int getTotalCount() {
        return totalCount;
    }

    public boolean isAnimating() {
        return animator.isAnimating();
    }

    public int getTargetIndex() {
        return animator.getTargetIndex();
    }

    public int getNearestIndex() {
        return animator.getNearestIndex();
    }

    public TrackSlot getCurrentTrack() {
        int idx = animator.getActiveFocusIndex();
        return idx >= 0 ? slots.get(idx) : null;
    }

    public void resetPerfStats() {
        perfLastFrameNs = 0L;
        perfCount = 0;
        perfWriteIdx = 0;
        perfTotalFrames = 0;
        perfMaxFrameMs = 0f;
        perfMaxDrawMs = 0f;
    }

    /** Summarize collected VSync frame-interval & onDraw timing metrics as JSON. */
    public String getPerfStatsJson() {
        JSONObject out = new JSONObject();
        try {
            int n = perfCount;
            out.put("frames", perfTotalFrames);
            out.put("samples", n);
            out.put("hw_accelerated", isHardwareAccelerated());
            if (n > 0) {
                float[] frameCopy = new float[n];
                float[] drawCopy = new float[n];
                float sumFrame = 0f;
                float sumDraw = 0f;
                for (int i = 0; i < n; i++) {
                    frameCopy[i] = perfFrameMs[i];
                    drawCopy[i] = perfDrawMs[i];
                    sumFrame += frameCopy[i];
                    sumDraw += drawCopy[i];
                }
                Arrays.sort(frameCopy);
                Arrays.sort(drawCopy);
                float avgFrame = sumFrame / n;
                float avgDraw = sumDraw / n;
                int p95Idx = Math.min(n - 1, (int) Math.floor(n * 0.95));
                out.put("avg_frame_ms", round2(avgFrame));
                out.put("p50_frame_ms", round2(frameCopy[n / 2]));
                out.put("p95_frame_ms", round2(frameCopy[p95Idx]));
                out.put("max_frame_ms", round2(perfMaxFrameMs));
                out.put("avg_draw_ms", round2(avgDraw));
                out.put("p95_draw_ms", round2(drawCopy[p95Idx]));
                out.put("max_draw_ms", round2(perfMaxDrawMs));
                out.put("fps", avgFrame > 0.1f ? round2(1000f / avgFrame) : 0f);
            }
        } catch (Exception ignored) {
        }
        return out.toString();
    }

    private static double round2(float v) {
        return Math.round(v * 100.0) / 100.0;
    }

    /** Offscreen 640x480 render for verification (screencap omits overlay windows). */
    public Bitmap snapshot() {
        Bitmap bmp = Bitmap.createBitmap(
                (int) VinylCarouselModel.STAGE_WIDTH,
                (int) VinylCarouselModel.STAGE_HEIGHT,
                Bitmap.Config.ARGB_8888);
        drawStage(new Canvas(bmp));
        return bmp;
    }

    public void stop() {
        stopped = true;
        cancelFrameSchedule();
        onSettledListener = null;
        onMorphFinishedCallback = null;
        holdProgress = 0f;
        statusBanner = "";
        fittedBanner = "";
        resetMorphState();
        main.removeCallbacks(clearBannerTask);
        slots.clear();
        pendingWindowCenters.clear();
        coverCache.release();
        windowExecutor.shutdownNow();
        if (staticBackdrop != null && !staticBackdrop.isRecycled()) {
            staticBackdrop.recycle();
        }
        staticBackdrop = null;
    }

    private void resetMorphState() {
        morphState = MORPH_NONE;
        morphStartMs = 0L;
        morphStartProgress = 0f;
        morphProgress = 0f;
        morphCrossfade = 0f;
        morphPreviewFrozen = false;
        morphFinishPending = false;
        morphTrackIndex = -1;
        morphTrackKey = "";
        morphTrackName = "";
        morphTrackArtist = "";
        morphShaderSource = null;
        morphBitmapShader = null;
        morphBitmapPaint.setShader(null);
        setAlpha(1f);
    }

    private void refreshMorphShader(String trackKey) {
        Bitmap cover = (trackKey != null && !trackKey.isEmpty()) ? coverCache.get(trackKey) : null;
        if (cover != null && !cover.isRecycled()) {
            if (cover != morphShaderSource) {
                morphShaderSource = cover;
                morphBitmapShader = new BitmapShader(cover,
                        Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                morphBitmapPaint.setShader(morphBitmapShader);
            }
        } else {
            morphShaderSource = null;
            morphBitmapShader = null;
            morphBitmapPaint.setShader(null);
        }
    }

    private void scheduleNextFrame() {
        if (frameScheduled || stopped) return;
        frameScheduled = true;
        Choreographer.getInstance().postFrameCallback(vsyncCallback);
    }

    private void cancelFrameSchedule() {
        if (frameScheduled) {
            frameScheduled = false;
            Choreographer.getInstance().removeFrameCallback(vsyncCallback);
        }
        perfLastFrameNs = 0L;
    }

    private void recordFrameInterval(long frameTimeNanos) {
        if (perfLastFrameNs > 0L) {
            float dtMs = (frameTimeNanos - perfLastFrameNs) / 1_000_000f;
            if (dtMs > 1f && dtMs < 250f) {
                perfFrameMs[perfWriteIdx] = dtMs;
                if (dtMs > perfMaxFrameMs) perfMaxFrameMs = dtMs;
                perfTotalFrames++;
            }
        }
        perfLastFrameNs = frameTimeNanos;
    }

    private boolean advanceFrame(long now) {
        boolean needMore = false;

        if (animator.isAnimating()) {
            animator.tick(now);
            syncCenterResourcesIfChanged(animator.getActiveFocusIndex(), false);
            if (animator.isAnimating()) {
                needMore = true;
            } else if (onSettledListener != null) {
                Runnable callback = onSettledListener;
                onSettledListener = null;
                callback.run();
            }
        }

        if (morphState == MORPH_EXPANDING) {
            long elapsed = Math.max(0L, now - morphStartMs);
            float u = VinylCarouselModel.clampf(elapsed / (float) MORPH_EXPAND_MS, 0f, 1f);
            float eased = VinylCarouselModel.easeInOutCubic(u);
            morphProgress = VinylCarouselModel.lerpf(morphStartProgress, 1f, eased);
            if (u >= 1f) {
                morphProgress = 1f;
                if (morphFinishPending) {
                    morphState = MORPH_CROSSFADE;
                    morphStartMs = now;
                    morphCrossfade = 0f;
                    morphFinishPending = false;
                    needMore = true;
                } else {
                    morphState = MORPH_HOLDING_CIRCLE;
                    needMore = true; // Gentle halo pulse while waiting for Host prepare
                }
            } else {
                needMore = true;
            }
        } else if (morphState == MORPH_HOLDING_CIRCLE) {
            if (!morphPreviewFrozen) {
                needMore = true;
            }
        } else if (morphState == MORPH_CROSSFADE) {
            long elapsed = Math.max(0L, now - morphStartMs);
            float u = VinylCarouselModel.clampf(elapsed / (float) MORPH_CROSSFADE_MS, 0f, 1f);
            morphCrossfade = VinylCarouselModel.easeOutCubic(u);
            setAlpha(Math.max(0f, 1f - morphCrossfade));
            if (u >= 1f) {
                Runnable done = onMorphFinishedCallback;
                onMorphFinishedCallback = null;
                if (done != null) {
                    done.run();
                }
                return false;
            }
            needMore = true;
        } else if (morphState == MORPH_REVERTING) {
            long elapsed = Math.max(0L, now - morphStartMs);
            float u = VinylCarouselModel.clampf(elapsed / (float) MORPH_REVERT_MS, 0f, 1f);
            float eased = VinylCarouselModel.easeOutCubic(u);
            morphProgress = VinylCarouselModel.lerpf(morphStartProgress, 0f, eased);
            if (u >= 1f) {
                resetMorphState();
            } else {
                needMore = true;
            }
        }

        if (!needMore) {
            perfLastFrameNs = 0L;
        }
        return needMore;
    }

    private void syncCenterResourcesIfChanged(int center, boolean force) {
        if (center < 0 || totalCount <= 0) return;
        if (!force && center == lastSyncedCenter) return;
        lastSyncedCenter = center;
        pruneDistantMetadata(center);
        syncWindowCovers(center);
        ensureWindowMetadata(center);
    }

    private void mergeItems(JSONArray items) {
        if (items == null) return;
        float phMaxW = COVER_SRC - 36f;
        for (int i = 0; i < items.length(); i++) {
            JSONObject row = items.optJSONObject(i);
            if (row == null) continue;
            int idx = row.optInt("index", -1);
            if (idx < 0 || idx >= totalCount) continue;
            String key = safeStr(row, "track_key");
            if (key.isEmpty()) continue;

            String name = safeStr(row, "name");
            String artist = safeStr(row, "artist");
            String album = safeStr(row, "album");
            String displayName = name.isEmpty() ? "加载中…" : name;
            String displayArtist = artist.isEmpty() ? "本地音乐" : artist;

            String fTitle = fitText(titlePaint, displayName, 540f);
            String fArtist = fitText(artistPaint, displayArtist, 480f);
            String fAlbum = album.isEmpty() ? "" : fitText(albumPaint, album, 520f);
            String fNpTitle = fitText(npHeadPaint, name.isEmpty() ? "音乐播放中" : name, NP_LYRIC_WIDTH);
            String fNpArtist = artist.isEmpty() ? "" : fitText(npHeadPaint, artist, NP_LYRIC_WIDTH);

            String[] phLines = wrapTwoLines(cardTitlePaint, displayName, phMaxW);
            String ph1 = phLines[0];
            String ph2 = phLines.length > 1 ? phLines[1] : "";
            String phArt = artist.isEmpty() ? "" : fitText(cardArtistPaint, artist, phMaxW);

            slots.put(idx, new TrackSlot(
                    idx,
                    key,
                    safeStr(row, "kind"),
                    name,
                    artist,
                    album,
                    safeStr(row, "cover_url"),
                    fTitle,
                    fArtist,
                    fAlbum,
                    fNpTitle,
                    fNpArtist,
                    ph1,
                    ph2,
                    phArt
            ));
        }
    }

    private void pruneDistantMetadata(int center) {
        if (center < 0 || slots.size() <= METADATA_KEEP_RADIUS * 2 + 4) return;
        for (int i = slots.size() - 1; i >= 0; i--) {
            int idx = slots.keyAt(i);
            if (Math.abs(idx - center) > METADATA_KEEP_RADIUS) {
                slots.removeAt(i);
            }
        }
    }

    private void syncWindowCovers(int center) {
        if (totalCount <= 0 || center < 0 || sessionId.isEmpty()) {
            reusableKeepKeys.clear();
            coverCache.setActiveWindow(sessionId, reusableKeepKeys);
            return;
        }
        int start = Math.max(0, center - COVER_KEEP_RADIUS);
        int end = Math.min(totalCount - 1, center + COVER_KEEP_RADIUS);
        reusableKeepKeys.clear();
        for (int i = start; i <= end; i++) {
            TrackSlot slot = slots.get(i);
            if (slot != null && !slot.trackKey.isEmpty()) {
                reusableKeepKeys.add(slot.trackKey);
            }
        }
        coverCache.setActiveWindow(sessionId, reusableKeepKeys);

        requestSlotCover(center);
        for (int offset = 1; offset <= COVER_KEEP_RADIUS; offset++) {
            requestSlotCover(center + offset);
            requestSlotCover(center - offset);
        }
    }

    private void requestSlotCover(int idx) {
        if (idx < 0 || idx >= totalCount) return;
        TrackSlot slot = slots.get(idx);
        if (slot == null || slot.trackKey.isEmpty()) return;
        if ("builtin".equals(slot.kind)) return;
        coverCache.request(sessionId, slot.trackKey, slot.coverUrl);
    }

    private void ensureWindowMetadata(final int center) {
        if (stopped || totalCount <= 0 || center < 0) return;
        if (sessionId.isEmpty() || hostBase.isEmpty() || hostToken.isEmpty()) return;
        int checkStart = Math.max(0, center - WINDOW_FETCH_RADIUS);
        int checkEnd = Math.min(totalCount - 1, center + WINDOW_FETCH_RADIUS);
        boolean missing = false;
        for (int i = checkStart; i <= checkEnd; i++) {
            if (slots.get(i) == null) {
                missing = true;
                break;
            }
        }
        if (!missing) {
            // Prefetch ahead when approaching window edges during continuous multi-track sliding.
            int aheadRight = Math.min(totalCount - 1, center + WINDOW_FETCH_RADIUS + WINDOW_PREFETCH_MARGIN);
            int aheadLeft = Math.max(0, center - WINDOW_FETCH_RADIUS - WINDOW_PREFETCH_MARGIN);
            if (slots.get(aheadRight) != null && slots.get(aheadLeft) != null) {
                return;
            }
        }
        final int bucket = center;
        if (!pendingWindowCenters.add(bucket)) return;
        final String reqSession = sessionId;
        final String base = hostBase;
        final String token = hostToken;
        windowExecutor.execute(new Runnable() {
            @Override
            public void run() {
                if (stopped) return;
                JSONObject response = null;
                try {
                    String path = "/api/music/browser/window?session_id=" + reqSession
                            + "&center=" + bucket + "&radius=" + WINDOW_FETCH_RADIUS;
                    response = new JSONObject(fetchJson(base + path, token));
                } catch (Exception error) {
                    Log.d(TAG, "window fetch failed center=" + bucket + ": " + error.getMessage());
                }
                final JSONObject result = response;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        pendingWindowCenters.remove(bucket);
                        if (stopped || result == null || !reqSession.equals(sessionId)) return;
                        applyWindowUpdate(result);
                    }
                });
            }
        });
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        long t0 = System.nanoTime();
        canvas.save();
        canvas.scale(getWidth() / VinylCarouselModel.STAGE_WIDTH,
                getHeight() / VinylCarouselModel.STAGE_HEIGHT);
        drawStage(canvas);
        canvas.restore();
        float drawMs = (System.nanoTime() - t0) / 1_000_000f;
        if (animator.isAnimating() || morphState != MORPH_NONE) {
            perfDrawMs[perfWriteIdx] = drawMs;
            if (drawMs > perfMaxDrawMs) perfMaxDrawMs = drawMs;
            perfWriteIdx = (perfWriteIdx + 1) % PERF_RING_CAP;
            if (perfCount < PERF_RING_CAP) perfCount++;
        }
    }

    private void drawStage(Canvas canvas) {
        canvas.drawBitmap(backdrop(), 0f, 0f, backdropPaint);

        if (totalCount <= 0) {
            drawHeader(canvas, -1, 1f);
            drawEmptyState(canvas);
            drawFooterHint(canvas, "本地曲库为空 · 请先在控制台添加音乐文件夹", 1f);
            return;
        }

        double pos = animator.getPosition();
        int nearest = animator.getNearestIndex();

        // Compute fade envelopes during square -> circle morph.
        float m = morphState == MORPH_NONE ? 0f : morphProgress;
        float uiFade = m <= 0.001f ? 1f : VinylCarouselModel.clampf(1f - m / 0.36f, 0f, 1f);
        float sideFade = m <= 0.001f ? 1f : VinylCarouselModel.clampf(1f - m / 0.45f, 0f, 1f);

        // Smoothly blend background color toward NowPlayingView's 0xF20E1220.
        if (m > 0.05f) {
            float bgBlend = VinylCarouselModel.clampf((m - 0.05f) / 0.75f, 0f, 1f);
            morphBgPaint.setAlpha(Math.round(bgBlend * 242f));
            canvas.drawRect(0f, 0f, VinylCarouselModel.STAGE_WIDTH,
                    VinylCarouselModel.STAGE_HEIGHT, morphBgPaint);
        }

        if (uiFade > 0.01f) {
            drawHeader(canvas, nearest, uiFade);
            drawTopTrackCaption(canvas, pos, nearest, uiFade);
        }

        int count = VinylCarouselModel.fillRenderList(totalCount, pos, posePool);

        if (morphState == MORPH_NONE) {
            for (int i = 0; i < count; i++) {
                drawCard(canvas, posePool[i], 1f, 0f);
            }
            if (holdProgress > 0.005f) {
                drawHoldRing(canvas, holdProgress);
            }
        } else {
            // Draw side covers fading gently outward, skipping the morphing center cover.
            if (sideFade > 0.01f) {
                float outwardPush = m * 24f;
                for (int i = 0; i < count; i++) {
                    VinylCarouselModel.MutableCardPose pose = posePool[i];
                    if (pose.index == morphTrackIndex) continue;
                    float shift = pose.distance >= 0 ? outwardPush : -outwardPush;
                    drawCard(canvas, pose, sideFade, shift);
                }
            }
            drawMorphingCenterCover(canvas, m);
        }

        if (uiFade > 0.01f) {
            drawBottomAlbumCaption(canvas, pos, nearest, uiFade);
            drawIndicators(canvas, pos, uiFade);
            if (!fittedBanner.isEmpty()) {
                drawStatusBanner(canvas, fittedBanner, uiFade);
            } else if (holdProgress > 0.005f) {
                drawFooterHint(canvas, "保持握拳确认播放 · 松手可取消", uiFade);
            } else {
                drawFooterHint(canvas, "手偏左/右持续翻页 · 回中即停 · 握拳或说「就这首」确认", uiFade);
            }
        }
    }

    /**
     * Draw the centered square cover smoothly morphing into NowPlayingView's
     * circular cover at the exact same center (320, 224), size 212 -> 336,
     * corner radius 14 -> 168 (full circle), using anti-aliased BitmapShader +
     * drawRoundRect (zero clipPath, zero per-frame allocations).
     */
    private void drawMorphingCenterCover(Canvas canvas, float m) {
        float cx = VinylCarouselModel.CENTER_X;
        float cy = VinylCarouselModel.CENTER_Y;
        float size = VinylCarouselModel.lerpf(
                VinylCarouselModel.BASE_SIZE,
                VinylCarouselModel.NOW_PLAYING_COVER_DIAMETER,
                m);
        float half = size * 0.5f;
        float cornerRadius = VinylCarouselModel.lerpf(
                VinylCarouselModel.CORNER_RADIUS,
                half,
                m);

        // Soft blue halo matching NowPlayingView fades in as the cover turns circular.
        float haloFactor = VinylCarouselModel.clampf((m - 0.30f) / 0.70f, 0f, 1f);
        if (haloFactor > 0.01f) {
            float pulse = 1f;
            if (morphState == MORPH_HOLDING_CIRCLE && !morphPreviewFrozen) {
                double phase = (SystemClock.uptimeMillis() - morphStartMs) * 0.0055;
                pulse = 0.86f + 0.14f * (float) Math.sin(phase);
            }
            morphHaloPaint.setAlpha(Math.round(haloFactor * pulse * 255f));
            canvas.drawCircle(cx, cy, half + 14f, morphHaloPaint);
        }

        rectF.set(cx - half, cy - half, cx + half, cy + half);

        Bitmap cover = morphShaderSource;
        if (cover != null && !cover.isRecycled() && morphBitmapShader != null) {
            morphMatrix.setRectToRect(morphSrcRect, rectF, Matrix.ScaleToFit.FILL);
            morphBitmapShader.setLocalMatrix(morphMatrix);
            morphBitmapPaint.setAlpha(255);
            canvas.drawRoundRect(rectF, cornerRadius, cornerRadius, morphBitmapPaint);
        } else {
            // No-cover track morphs smoothly into NowPlayingView's dark-blue disc + ♪.
            morphPlaceholderPaint.setAlpha(255);
            canvas.drawRoundRect(rectF, cornerRadius, cornerRadius, morphPlaceholderPaint);
            float noteAlpha = VinylCarouselModel.clampf((m - 0.20f) / 0.60f, 0f, 1f);
            if (noteAlpha > 0.01f) {
                morphNotePaint.setAlpha(Math.round(noteAlpha * 255f));
                canvas.drawText("♪", cx, 262f, morphNotePaint);
            }
        }

        // Cross-fade NowPlayingView's top heading lines in place so the final handoff
        // has zero text flicker or position jump.
        float headFactor = VinylCarouselModel.clampf((m - 0.50f) / 0.50f, 0f, 1f);
        if (headFactor > 0.01f) {
            int headAlpha = Math.round(headFactor * 255f);
            npHeadPaint.setAlpha(headAlpha);
            TrackSlot slot = morphTrackIndex >= 0 ? slots.get(morphTrackIndex) : null;
            String npArtist = slot != null ? slot.fittedNpArtist : morphTrackArtist;
            String npTitle = slot != null ? slot.fittedNpTitle
                    : (morphTrackName.isEmpty() ? "音乐播放中" : morphTrackName);
            if (npArtist != null && !npArtist.isEmpty()) {
                canvas.drawText(npArtist, cx, NP_ARTIST_Y, npHeadPaint);
            }
            if (npTitle != null && !npTitle.isEmpty()) {
                canvas.drawText(npTitle, cx, NP_TITLE_Y, npHeadPaint);
            }
            npHeadPaint.setAlpha(255);
        }
    }

    private void drawHoldRing(Canvas canvas, float progress) {
        float cx = VinylCarouselModel.CENTER_X;
        float cy = VinylCarouselModel.CENTER_Y;
        float radius = 44f;

        canvas.drawCircle(cx, cy, radius + 9f, holdBackdropPaint);
        canvas.drawCircle(cx, cy, radius, holdTrackPaint);

        rectF.set(cx - radius, cy - radius, cx + radius, cy + radius);
        canvas.drawArc(rectF, -90f, 360f * progress, false, holdArcPaint);

        bannerPaint.setColor(0xFFF5FAFF);
        bannerPaint.setTextSize(15f);
        canvas.drawText(progress >= 0.99f ? "播放" : "确认", cx, cy + 5.5f, bannerPaint);
        bannerPaint.setTextSize(13f);
    }

    private void drawStatusBanner(Canvas canvas, String text, float alphaScale) {
        int a = Math.round(alphaScale * 255f);
        bannerPaint.setColor((a << 24) | 0xFFCF70);
        canvas.drawText(text, VinylCarouselModel.CENTER_X, FOOTER_Y, bannerPaint);
    }

    private Bitmap backdrop() {
        if (staticBackdrop == null || staticBackdrop.isRecycled()) {
            // RGB_565 cuts full-screen background memory & blit bandwidth in half on API 19.
            Bitmap layer = Bitmap.createBitmap(
                    (int) VinylCarouselModel.STAGE_WIDTH,
                    (int) VinylCarouselModel.STAGE_HEIGHT,
                    Bitmap.Config.RGB_565);
            Canvas c = new Canvas(layer);
            c.drawRect(0f, 0f, VinylCarouselModel.STAGE_WIDTH,
                    VinylCarouselModel.STAGE_HEIGHT, bgPaint);
            c.drawRect(0f, 0f, VinylCarouselModel.STAGE_WIDTH,
                    VinylCarouselModel.STAGE_HEIGHT, glowPaint);
            staticBackdrop = layer;
        }
        return staticBackdrop;
    }

    private void drawHeader(Canvas canvas, int nearest, float alphaScale) {
        int dotAlpha = Math.round(alphaScale * 230f);
        pillPaint.setColor((dotAlpha << 24) | 0x4AC1FF);
        canvas.drawCircle(18f, HEADER_Y - 4.5f, 3.2f, pillPaint);

        int labelAlpha = Math.round(alphaScale * 133f);
        statusPaint.setColor((labelAlpha << 24) | 0xE8F0FF);
        statusPaint.setTextAlign(Paint.Align.LEFT);
        canvas.drawText("手势选歌", 28f, HEADER_Y, statusPaint);

        int counterAlpha = Math.round(alphaScale * 115f);
        statusPaint.setColor((counterAlpha << 24) | 0xE8F0FF);
        statusPaint.setTextAlign(Paint.Align.RIGHT);
        if (nearest != cachedCounterNearest || totalCount != cachedCounterTotal) {
            cachedCounterNearest = nearest;
            cachedCounterTotal = totalCount;
            cachedCounterText = totalCount <= 0
                    ? "00 / 00"
                    : String.format(Locale.US, "%02d / %02d", nearest + 1, totalCount);
        }
        canvas.drawText(cachedCounterText, VinylCarouselModel.STAGE_WIDTH - 28f, HEADER_Y, statusPaint);
    }

    private void drawCard(Canvas canvas, VinylCarouselModel.MutableCardPose pose,
                          float extraAlpha, float shiftX) {
        float effectiveAlpha = pose.alpha * extraAlpha;
        int alphaInt = Math.max(0, Math.min(255, Math.round(effectiveAlpha * 255f)));
        if (alphaInt <= 2) return;

        float tlX = pose.tlX + shiftX;
        float trX = pose.trX + shiftX;
        float brX = pose.brX + shiftX;
        float blX = pose.blX + shiftX;

        // Lightweight separation shadow behind overlapping cards (no blur/offscreen layer).
        int shadowAlpha = Math.round(effectiveAlpha * 105f);
        if (shadowAlpha > 2) {
            quadPath.reset();
            quadPath.moveTo(tlX + 3f, pose.tlY + 10f);
            quadPath.lineTo(trX - 3f, pose.trY + 10f);
            quadPath.lineTo(brX - 3f, pose.brY + 10f);
            quadPath.lineTo(blX + 3f, pose.blY + 10f);
            quadPath.close();
            shadowPaint.setColor(shadowAlpha << 24);
            canvas.drawPath(quadPath, shadowPaint);
        }

        TrackSlot slot = slots.get(pose.index);
        Bitmap cover = slot != null ? coverCache.get(slot.trackKey) : null;

        // Fast axis-aligned path for centered card (skips 3x3 perspective poly matrix divide).
        boolean axisAligned = Math.abs(pose.yawDeg) < 0.35f;
        if (cover != null && !cover.isRecycled()) {
            bitmapPaint.setAlpha(alphaInt);
            if (axisAligned) {
                rectF.set(tlX, pose.tlY, brX, pose.brY);
                canvas.drawBitmap(cover, fullSrcRect, rectF, bitmapPaint);
            } else {
                dstQuad[0] = tlX;
                dstQuad[1] = pose.tlY;
                dstQuad[2] = trX;
                dstQuad[3] = pose.trY;
                dstQuad[4] = brX;
                dstQuad[5] = pose.brY;
                dstQuad[6] = blX;
                dstQuad[7] = pose.blY;
                polyMatrix.reset();
                if (polyMatrix.setPolyToPoly(srcQuad, 0, dstQuad, 0, 4)) {
                    canvas.drawBitmap(cover, polyMatrix, bitmapPaint);
                }
            }
            bitmapPaint.setAlpha(255);
        } else {
            dstQuad[0] = tlX;
            dstQuad[1] = pose.tlY;
            dstQuad[2] = trX;
            dstQuad[3] = pose.trY;
            dstQuad[4] = brX;
            dstQuad[5] = pose.brY;
            dstQuad[6] = blX;
            dstQuad[7] = pose.blY;
            polyMatrix.reset();
            if (polyMatrix.setPolyToPoly(srcQuad, 0, dstQuad, 0, 4)) {
                canvas.save();
                canvas.concat(polyMatrix);
                drawPlaceholderCard(canvas, slot, pose.index, alphaInt);
                canvas.restore();
            }
        }

        // Zero-allocation directional side-turn shading using preallocated unit LinearGradient + Matrix.
        if (pose.shade > 0.01f) {
            float width = trX - tlX;
            if (width > 2f) {
                int nearAlpha = Math.min(220, Math.round(effectiveAlpha * pose.shade * 1.22f * 255f));
                if (nearAlpha > 2) {
                    if (pose.distance >= 0) {
                        shadeMatrix.setScale(width, 1f);
                        shadeMatrix.postTranslate(tlX, 0f);
                    } else {
                        shadeMatrix.setScale(-width, 1f);
                        shadeMatrix.postTranslate(trX, 0f);
                    }
                    unitShadeGradient.setLocalMatrix(shadeMatrix);
                    shadePaint.setAlpha(nearAlpha);

                    quadPath.reset();
                    quadPath.moveTo(tlX + 1.5f, pose.tlY + 1.5f);
                    quadPath.lineTo(trX - 1.5f, pose.trY + 1.5f);
                    quadPath.lineTo(brX - 1.5f, pose.brY - 1.5f);
                    quadPath.lineTo(blX + 1.5f, pose.blY - 1.5f);
                    quadPath.close();
                    canvas.drawPath(quadPath, shadePaint);
                }
            }
        }
    }

    /** Draw a perspective-ready title placeholder card inside 256x256 local space (zero allocs). */
    private void drawPlaceholderCard(Canvas canvas, TrackSlot slot, int index, int alpha) {
        int paletteIdx = Math.abs(index) % placeholderGradients.length;
        cardFillPaint.setShader(placeholderGradients[paletteIdx]);
        cardFillPaint.setAlpha(alpha);
        rectF.set(0f, 0f, COVER_SRC, COVER_SRC);
        canvas.drawRoundRect(rectF, CARD_CORNER_IN_SRC, CARD_CORNER_IN_SRC, cardFillPaint);

        // Subtle vinyl grooves
        cardStrokePaint.setColor(applyAlpha(0x20FFFFFF, alpha));
        cardStrokePaint.setStrokeWidth(1.4f);
        canvas.drawCircle(COVER_SRC * 0.5f, COVER_SRC * 0.5f, COVER_SRC * 0.36f, cardStrokePaint);
        canvas.drawCircle(COVER_SRC * 0.5f, COVER_SRC * 0.5f, COVER_SRC * 0.25f, cardStrokePaint);

        // Card border highlight
        cardStrokePaint.setColor(applyAlpha(0x42FFFFFF, alpha));
        cardStrokePaint.setStrokeWidth(1.8f);
        rectF.set(1f, 1f, COVER_SRC - 1f, COVER_SRC - 1f);
        canvas.drawRoundRect(rectF, CARD_CORNER_IN_SRC - 1f, CARD_CORNER_IN_SRC - 1f,
                cardStrokePaint);

        String line1 = slot != null ? slot.phLine1 : "加载中…";
        String line2 = slot != null ? slot.phLine2 : "";
        String artist = slot != null ? slot.phArtist : "";

        cardTitlePaint.setColor(applyAlpha(0xFFF5F8FF, alpha));
        if (line2.isEmpty()) {
            canvas.drawText(line1, COVER_SRC * 0.5f, COVER_SRC * 0.50f, cardTitlePaint);
        } else {
            canvas.drawText(line1, COVER_SRC * 0.5f, COVER_SRC * 0.44f, cardTitlePaint);
            canvas.drawText(line2, COVER_SRC * 0.5f, COVER_SRC * 0.58f, cardTitlePaint);
        }

        if (!artist.isEmpty()) {
            cardArtistPaint.setColor(applyAlpha(0xB8C6D6F0, alpha));
            canvas.drawText(artist, COVER_SRC * 0.5f, COVER_SRC * 0.74f, cardArtistPaint);
        }
    }

    private void drawEmptyState(Canvas canvas) {
        float half = VinylCarouselModel.BASE_SIZE * 0.5f;
        float cx = VinylCarouselModel.CENTER_X;
        float cy = VinylCarouselModel.CENTER_Y;

        rectF.set(cx - half, cy - half, cx + half, cy + half);
        canvas.drawRoundRect(rectF, VinylCarouselModel.CORNER_RADIUS,
                VinylCarouselModel.CORNER_RADIUS, emptyCardFillPaint);

        cardStrokePaint.setColor(0x38FFFFFF);
        cardStrokePaint.setStrokeWidth(1.5f);
        canvas.drawRoundRect(rectF, VinylCarouselModel.CORNER_RADIUS,
                VinylCarouselModel.CORNER_RADIUS, cardStrokePaint);
        canvas.drawCircle(cx, cy, 62f, cardStrokePaint);

        titlePaint.setAlpha(255);
        canvas.drawText("暂无可浏览曲目", cx, TITLE_Y, titlePaint);
        artistPaint.setAlpha(220);
        canvas.drawText("请先添加本地音乐文件夹", cx, ARTIST_Y, artistPaint);
        artistPaint.setAlpha(255);
    }

    /** Song title + artist cleanly positioned ABOVE the centered album cover. */
    private void drawTopTrackCaption(Canvas canvas, double pos, int nearest, float alphaScale) {
        TrackSlot active = slots.get(nearest);
        String title = active != null ? active.fittedTitle : "加载中…";
        String artist = active != null ? active.fittedArtist : "本地音乐";

        float distToCenter = (float) Math.abs(pos - nearest);
        float textAlpha = VinylCarouselModel.clampf(1f - distToCenter * 1.45f, 0.25f, 1f) * alphaScale;
        float shiftY = distToCenter * 6f;
        int alphaInt = Math.round(textAlpha * 255f);

        titlePaint.setAlpha(alphaInt);
        canvas.drawText(title, VinylCarouselModel.CENTER_X, TITLE_Y - shiftY, titlePaint);
        titlePaint.setAlpha(255);

        artistPaint.setAlpha(alphaInt);
        canvas.drawText(artist, VinylCarouselModel.CENTER_X, ARTIST_Y - shiftY, artistPaint);
        artistPaint.setAlpha(255);
    }

    /** Album name positioned BELOW the cover; gracefully omitted when empty. */
    private void drawBottomAlbumCaption(Canvas canvas, double pos, int nearest, float alphaScale) {
        TrackSlot active = slots.get(nearest);
        if (active == null || active.fittedAlbum.isEmpty()) return;

        float distToCenter = (float) Math.abs(pos - nearest);
        float textAlpha = VinylCarouselModel.clampf(1f - distToCenter * 1.45f, 0.25f, 1f) * alphaScale;
        float shiftY = distToCenter * 6f;
        int alphaInt = Math.round(textAlpha * 255f);

        albumPaint.setAlpha(alphaInt);
        canvas.drawText(active.fittedAlbum, VinylCarouselModel.CENTER_X, ALBUM_Y + shiftY, albumPaint);
        albumPaint.setAlpha(255);
    }

    private void drawIndicators(Canvas canvas, double pos, float alphaScale) {
        if (totalCount <= 0) return;
        float dotY = INDICATOR_Y;
        if (totalCount <= 12) {
            float dotGap = 14f;
            float totalSpan = (totalCount - 1) * dotGap + 18f;
            float curX = VinylCarouselModel.CENTER_X - totalSpan * 0.5f;
            for (int i = 0; i < totalCount; i++) {
                float focus = VinylCarouselModel.clampf(
                        (float) (1.0 - Math.abs(i - pos)), 0f, 1f);
                float w = (float) VinylCarouselModel.lerp(5.0, 22.0, focus);
                float h = 5f;
                if (focus > 0.1f) {
                    int a = Math.round((float) VinylCarouselModel.lerp(0.32, 0.95, focus) * alphaScale * 255f);
                    pillPaint.setColor((a << 24) | 0x4AC1FF);
                } else {
                    int a = Math.round(51f * alphaScale);
                    pillPaint.setColor((a << 24) | 0xFFFFFF);
                }
                rectF.set(curX, dotY - h * 0.5f, curX + w, dotY + h * 0.5f);
                canvas.drawRoundRect(rectF, 2.5f, 2.5f, pillPaint);
                curX += w + (dotGap - 5f);
            }
            return;
        }
        float trackW = 196f;
        float trackH = 4f;
        float left = VinylCarouselModel.CENTER_X - trackW * 0.5f;
        pillPaint.setColor((Math.round(46f * alphaScale) << 24) | 0xFFFFFF);
        rectF.set(left, dotY - trackH * 0.5f, left + trackW, dotY + trackH * 0.5f);
        canvas.drawRoundRect(rectF, 2f, 2f, pillPaint);

        float ratio = totalCount > 1
                ? VinylCarouselModel.clampf((float) (pos / (totalCount - 1.0)), 0f, 1f)
                : 0f;
        float thumbW = 28f;
        float thumbLeft = left + (trackW - thumbW) * ratio;
        pillPaint.setColor((Math.round(235f * alphaScale) << 24) | 0x4AC1FF);
        rectF.set(thumbLeft, dotY - 2.5f, thumbLeft + thumbW, dotY + 2.5f);
        canvas.drawRoundRect(rectF, 2.5f, 2.5f, pillPaint);
    }

    private void drawFooterHint(Canvas canvas, String hint, float alphaScale) {
        int a = Math.round(92f * alphaScale);
        statusPaint.setColor((a << 24) | 0xBAC8E0);
        statusPaint.setTextSize(12f);
        statusPaint.setTextAlign(Paint.Align.CENTER);
        canvas.drawText(hint, VinylCarouselModel.CENTER_X, FOOTER_Y, statusPaint);
        statusPaint.setTextSize(13f);
    }

    private static int applyAlpha(int argb, int outerAlpha) {
        int a = ((argb >>> 24) * outerAlpha) / 255;
        return (a << 24) | (argb & 0x00FFFFFF);
    }

    private static String fitText(Paint paint, String text, float maxWidth) {
        if (text == null || text.isEmpty()) return "";
        if (paint.measureText(text) <= maxWidth) return text;
        float ellipsisW = paint.measureText("…");
        float avail = Math.max(0f, maxWidth - ellipsisW);
        int count = paint.breakText(text, true, avail, null);
        if (count <= 0) return "…";
        return text.substring(0, count).trim() + "…";
    }

    private static String[] wrapTwoLines(Paint paint, String text, float maxWidth) {
        if (text == null || text.isEmpty()) return new String[]{""};
        if (paint.measureText(text) <= maxWidth) return new String[]{text};
        int split = paint.breakText(text, true, maxWidth, null);
        if (split <= 0) split = 1;
        String first = text.substring(0, split).trim();
        String rest = text.substring(split).trim();
        if (rest.isEmpty()) return new String[]{first};
        return new String[]{first, fitText(paint, rest, maxWidth)};
    }

    private static String safeStr(JSONObject obj, String key) {
        if (obj == null) return "";
        String value = obj.optString(key, "");
        return "null".equals(value) ? "" : value;
    }

    private static String fetchJson(String fullUrl, String token) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(fullUrl).openConnection();
        conn.setConnectTimeout(3500);
        conn.setReadTimeout(5000);
        conn.setRequestMethod("GET");
        conn.setRequestProperty("Authorization", "Bearer " + token);
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) throw new IOException("HTTP " + code);
            InputStream in = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try {
                byte[] buf = new byte[8192];
                int read;
                int total = 0;
                while ((read = in.read(buf)) > 0) {
                    total += read;
                    if (total > 512 * 1024) throw new IOException("window response too large");
                    out.write(buf, 0, read);
                }
                return out.toString("UTF-8");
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
}
