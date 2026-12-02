package cn.rokid.bridge;

/**
 * Pure-Java continuous center-offset velocity drive + deadzone/exit stop-to-snap +
 * Closed_Fist hold-to-confirm detector for the gesture record-shelf browser.
 *
 * Strictly aligned with the validated Cyber Crystal Ball Christmas Tree
 * ({@code cn.rokid.clock.CrystalTreeFace} & {@code cn.rokid.clock.SnowMotion})
 * interaction model ("user facing the screen"):
 * - Front-facing camera mirror: {@code offset = 0.5f - palmX} (toggleable via {@code mirrorX}).
 * - Hand in center deadzone ({@code |offset| <= 0.07f}): speed = 0, stops immediately
 *   and snaps gently to the nearest integer track.
 * - Hand pulled LEFT (screen left, {@code palmX > 0.57}): emits continuous positive
 *   velocity (+tracks/sec -> covers keep scrolling left, next tracks enter center).
 * - Hand pulled RIGHT (screen right, {@code palmX < 0.43}): emits continuous negative
 *   velocity (-tracks/sec -> covers keep scrolling right, prev tracks enter center).
 * - Further from center = smoothly faster scroll (fine slow control near center,
 *   brisk multi-track browsing near edges); hand does not get stuck at frame borders.
 * - Any non-fist recognized hand frame with valid {@code palmX} drives continuously
 *   (just like {@code FaceRegistry.handleGesture} for CrystalTreeFace), preventing
 *   mid-scroll dropouts when a tilted palm near frame edges classifies as "unknown".
 * - Hand leaves frame ({@code no_hand}) or frame gap exceeds timeout -> immediate stop & snap.
 * - {@code Closed_Fist} freezes scrolling immediately, snaps centered, and fills a
 *   cancellable confirmation ring (~0.6s) to trigger playback; opening fist or moving cancels.
 *
 * Zero Android dependencies so recorded palm trajectories can be executed directly
 * on a desktop JVM for deterministic tuning and regression testing.
 */
public final class VinylSwipeDetector {

    /** Centralized tunable parameters for on-device calibration. */
    public static final boolean DEFAULT_MIRROR_X = true;
    // Aligned with SnowMotion (600ms) / StarIslandFace (650ms) hand-stale timeout.
    public static final long DEFAULT_MAX_FRAME_GAP_MS = 620L;

    // Continuous center-offset velocity drive (aligned with CrystalTreeFace.axisSpeed)
    public static final float DEFAULT_CENTER_DEADZONE = 0.07f;
    // Reaches full browse speed at |offset| = 0.07 + 0.35 = 0.42 (aligned with SnowMotion 0.08 + 0.33 = 0.41).
    public static final float DEFAULT_FULL_DEFLECTION = 0.35f;
    // Peak speed in tracks/sec: slow micro-tune (~0.5/s) near center, brisk (~4.2/s) at edges.
    public static final float DEFAULT_MAX_TRACKS_PER_SEC = 4.2f;
    // Mix of linear (0.55) + quadratic (0.45) deflection curve: fine center control + snappy edge browse.
    public static final float DEFAULT_LINEAR_BLEND = 0.55f;
    // Light low-pass filter on palm_x while driving (instant zero-tail reset upon returning to deadzone).
    public static final float DEFAULT_PALM_SMOOTH_ALPHA = 0.60f;

    // Closed_Fist confirmation ring parameters
    public static final String DEFAULT_HOLD_GESTURE = "Closed_Fist";
    public static final long DEFAULT_HOLD_STABLE_DELAY_MS = 120L;
    public static final long DEFAULT_HOLD_DURATION_MS = 480L;
    public static final float DEFAULT_HOLD_MAX_DRIFT = 0.075f;
    public static final float DEFAULT_HOLD_MAX_STEP = 0.045f;
    public static final long DEFAULT_POST_DRIVE_HOLD_COOLDOWN_MS = 220L;

    public static final class Config {
        /**
         * True when the camera preview is unmirrored from the user's perspective
         * (physical left side has palm_x > 0.5, matching CrystalTreeFace's {@code 0.5f - palmX}).
         * Toggle false if the camera feed is already mirrored.
         */
        public boolean mirrorX = DEFAULT_MIRROR_X;
        public long maxFrameGapMs = DEFAULT_MAX_FRAME_GAP_MS;

        public float centerDeadzone = DEFAULT_CENTER_DEADZONE;
        public float fullDeflection = DEFAULT_FULL_DEFLECTION;
        public float maxTracksPerSec = DEFAULT_MAX_TRACKS_PER_SEC;
        public float linearBlend = DEFAULT_LINEAR_BLEND;
        public float palmSmoothAlpha = DEFAULT_PALM_SMOOTH_ALPHA;

        public String holdGesture = DEFAULT_HOLD_GESTURE;
        public long holdStableDelayMs = DEFAULT_HOLD_STABLE_DELAY_MS;
        public long holdDurationMs = DEFAULT_HOLD_DURATION_MS;
        public float holdMaxDrift = DEFAULT_HOLD_MAX_DRIFT;
        public float holdMaxStep = DEFAULT_HOLD_MAX_STEP;
        public long postDriveHoldCooldownMs = DEFAULT_POST_DRIVE_HOLD_COOLDOWN_MS;

        public Config copy() {
            Config c = new Config();
            c.mirrorX = this.mirrorX;
            c.maxFrameGapMs = this.maxFrameGapMs;
            c.centerDeadzone = this.centerDeadzone;
            c.fullDeflection = this.fullDeflection;
            c.maxTracksPerSec = this.maxTracksPerSec;
            c.linearBlend = this.linearBlend;
            c.palmSmoothAlpha = this.palmSmoothAlpha;
            c.holdGesture = this.holdGesture;
            c.holdStableDelayMs = this.holdStableDelayMs;
            c.holdDurationMs = this.holdDurationMs;
            c.holdMaxDrift = this.holdMaxDrift;
            c.holdMaxStep = this.holdMaxStep;
            c.postDriveHoldCooldownMs = this.postDriveHoldCooldownMs;
            return c;
        }
    }

    public static final class Result {
        /** Continuous target velocity in tracks/sec (+ next, - prev, 0 stopped). */
        public final float targetVelocity;
        /** Edge-triggered true when hand returns to deadzone, exits frame, or clenches fist -> stop & snap now. */
        public final boolean snapNow;
        /** True while the hand is actively driving continuous scrolling. */
        public final boolean driving;
        /** Normalized [0..1] progress of the cancellable Closed_Fist confirmation ring. */
        public final float holdProgress;
        /** Edge-triggered true on the single frame when holdProgress reaches 1.0. */
        public final boolean holdConfirmed;
        /** Whether a valid hand position was present on this frame. */
        public final boolean handPresent;

        Result(float targetVelocity, boolean snapNow, boolean driving,
               float holdProgress, boolean holdConfirmed, boolean handPresent) {
            this.targetVelocity = targetVelocity;
            this.snapNow = snapNow;
            this.driving = driving;
            this.holdProgress = holdProgress;
            this.holdConfirmed = holdConfirmed;
            this.handPresent = handPresent;
        }
    }

    private final Config config;

    private String sessionId = "";
    private long lastFrameTs = -1L;

    // Continuous velocity drive state
    private float filteredPalmX = Float.NaN;
    private boolean driving = false;
    private long lastDriveEndAtMs = -1L;

    // Closed_Fist hold-to-confirm state
    private boolean holdActive = false;
    private boolean holdConfirmedLatched = false;
    private long holdStartMs = -1L;
    private float holdAnchorX = Float.NaN;
    private float holdAnchorY = Float.NaN;
    private float holdLastX = Float.NaN;
    private float holdLastY = Float.NaN;
    private float currentHoldProgress = 0f;

    public VinylSwipeDetector() {
        this(new Config());
    }

    public VinylSwipeDetector(Config config) {
        this.config = config == null ? new Config() : config.copy();
    }

    public Config getConfig() {
        return config.copy();
    }

    public boolean isMirrorX() {
        return config.mirrorX;
    }

    public void setMirrorX(boolean mirrorX) {
        if (this.config.mirrorX != mirrorX) {
            this.config.mirrorX = mirrorX;
            reset();
        }
    }

    public boolean isDriving() {
        return driving;
    }

    public float getHoldProgress() {
        return currentHoldProgress;
    }

    /**
     * Pure center-offset velocity curve aligned with {@code CrystalTreeFace.axisSpeed(x)}:
     * {@code offset = mirrorX ? (0.5f - palmX) : (palmX - 0.5f)}.
     * Hand pulled left ({@code offset < 0}) drives +velocity (next tracks);
     * hand pulled right ({@code offset > 0}) drives -velocity (previous tracks);
     * hand within {@code centerDeadzone} returns 0.
     */
    public float computeTargetVelocity(float palmX) {
        if (Float.isNaN(palmX) || palmX < 0f || palmX > 1f) {
            return 0f;
        }
        float offset = config.mirrorX ? (0.5f - palmX) : (palmX - 0.5f);
        float absOff = Math.abs(offset);
        float excess = absOff - Math.max(0f, config.centerDeadzone);
        if (excess <= 0f) {
            return 0f;
        }
        float span = Math.max(0.05f, config.fullDeflection);
        float norm = clampf(excess / span, 0f, 1f);
        float linear = clampf(config.linearBlend, 0f, 1f);
        float curve = linear * norm + (1f - linear) * norm * norm;
        float speed = curve * Math.max(0f, config.maxTracksPerSec);
        return offset < 0f ? speed : -speed;
    }

    /** Reset tracking, velocity drive, and fist-confirm state whenever session changes. */
    public void onSessionChanged(String nextSessionId) {
        String safe = nextSessionId == null ? "" : nextSessionId;
        if (!safe.equals(this.sessionId)) {
            this.sessionId = safe;
            reset();
        }
    }

    /** Clear all tracking, velocity drive, and fist-confirm state immediately. */
    public void reset() {
        lastFrameTs = -1L;
        filteredPalmX = Float.NaN;
        driving = false;
        lastDriveEndAtMs = -1L;
        resetHold(true);
    }

    /**
     * Feed one gesture recognition frame into the detector.
     *
     * @param gesture     Gesture category string from host (e.g. "Open_Palm", "Closed_Fist", "no_hand").
     * @param palmX       Normalized palm x in [0, 1], or NaN when no hand is detected.
     * @param palmY       Normalized palm y in [0, 1], or NaN when no hand is detected.
     * @param timestampMs Monotonic timestamp in milliseconds.
     */
    public Result onFrame(String gesture, float palmX, float palmY, long timestampMs) {
        boolean noHand = gesture == null
                || "no_hand".equals(gesture)
                || "start".equals(gesture)
                || "stop".equals(gesture)
                || Float.isNaN(palmX);

        if (noHand) {
            boolean snapNow = driving;
            if (driving) {
                lastDriveEndAtMs = timestampMs;
            }
            driving = false;
            filteredPalmX = Float.NaN;
            lastFrameTs = timestampMs;
            resetHold(true);
            return new Result(0f, snapNow, false, 0f, false, false);
        }

        float clampedX = clamp01(palmX);
        float clampedY = Float.isNaN(palmY) ? 0.5f : clamp01(palmY);
        float userX = config.mirrorX ? (1.0f - clampedX) : clampedX;

        boolean gapReset = lastFrameTs >= 0L
                && (timestampMs < lastFrameTs
                || (timestampMs - lastFrameTs) > config.maxFrameGapMs);

        boolean snapNow = false;
        if (gapReset) {
            if (driving) {
                snapNow = true;
                lastDriveEndAtMs = timestampMs;
            }
            driving = false;
            filteredPalmX = Float.NaN;
            resetHold(true);
        }

        lastFrameTs = timestampMs;
        boolean isFist = config.holdGesture.equals(gesture);

        // Closed_Fist freezes continuous scroll immediately so confirming never drifts away.
        if (isFist) {
            if (driving) {
                driving = false;
                snapNow = true;
                lastDriveEndAtMs = timestampMs;
            }
            filteredPalmX = clampedX;
            boolean confirmed = updateHold(gesture, userX, clampedY, timestampMs);
            return new Result(0f, snapNow, false, currentHoldProgress, confirmed, true);
        }

        // Not Closed_Fist -> immediately cancel any fist confirmation progress.
        resetHold(true);

        float rawVelocity = computeTargetVelocity(clampedX);
        if (rawVelocity == 0f) {
            // Raw palm is inside center deadzone -> zero-tail immediate stop & snap.
            filteredPalmX = clampedX;
            if (driving) {
                driving = false;
                snapNow = true;
                lastDriveEndAtMs = timestampMs;
            }
            return new Result(0f, snapNow, false, 0f, false, true);
        }

        // Hand is outside center deadzone -> smooth palm_x lightly and drive continuously.
        if (Float.isNaN(filteredPalmX)) {
            filteredPalmX = clampedX;
        } else {
            float alpha = clampf(config.palmSmoothAlpha, 0.1f, 1.0f);
            filteredPalmX = filteredPalmX + alpha * (clampedX - filteredPalmX);
        }

        float velocity = computeTargetVelocity(filteredPalmX);
        if (velocity == 0f || (velocity * rawVelocity < 0f)) {
            // Immediate response when crossing out of deadzone or reversing sides.
            filteredPalmX = clampedX;
            velocity = rawVelocity;
        }

        driving = true;
        return new Result(velocity, false, true, 0f, false, true);
    }

    private boolean updateHold(String gesture, float userX, float userY, long nowMs) {
        if (!config.holdGesture.equals(gesture)) {
            resetHold(true);
            return false;
        }

        // Short post-drive cooldown allows the shelf to settle before filling the confirm ring.
        if (lastDriveEndAtMs >= 0L
                && (nowMs - lastDriveEndAtMs) < config.postDriveHoldCooldownMs) {
            resetHold(false);
            return false;
        }

        if (holdConfirmedLatched) {
            currentHoldProgress = 1.0f;
            return false;
        }

        if (!holdActive) {
            holdActive = true;
            holdStartMs = nowMs;
            holdAnchorX = userX;
            holdAnchorY = userY;
            holdLastX = userX;
            holdLastY = userY;
            currentHoldProgress = 0f;
            return false;
        }

        float step = hypot(userX - holdLastX, userY - holdLastY);
        float drift = hypot(userX - holdAnchorX, userY - holdAnchorY);
        if (step > config.holdMaxStep || drift > config.holdMaxDrift) {
            // Fist moved too far -> cancel progress immediately and re-anchor.
            holdStartMs = nowMs;
            holdAnchorX = userX;
            holdAnchorY = userY;
            holdLastX = userX;
            holdLastY = userY;
            currentHoldProgress = 0f;
            return false;
        }

        holdLastX = userX;
        holdLastY = userY;
        long elapsed = nowMs - holdStartMs;
        if (elapsed < config.holdStableDelayMs) {
            currentHoldProgress = 0f;
            return false;
        }
        long holdElapsed = elapsed - config.holdStableDelayMs;
        if (config.holdDurationMs <= 0L || holdElapsed >= config.holdDurationMs) {
            currentHoldProgress = 1.0f;
            holdConfirmedLatched = true;
            return true;
        }
        currentHoldProgress = clampf(holdElapsed / (float) config.holdDurationMs, 0f, 1f);
        return false;
    }

    private void resetHold(boolean clearLatch) {
        holdActive = false;
        holdStartMs = -1L;
        holdAnchorX = Float.NaN;
        holdAnchorY = Float.NaN;
        holdLastX = Float.NaN;
        holdLastY = Float.NaN;
        currentHoldProgress = 0f;
        if (clearLatch) {
            holdConfirmedLatched = false;
        }
    }

    private static float clamp01(float v) {
        if (v < 0f) return 0f;
        if (v > 1f) return 1f;
        return v;
    }

    private static float clampf(float v, float min, float max) {
        return v < min ? min : (v > max ? max : v);
    }

    private static float hypot(float dx, float dy) {
        return (float) Math.sqrt(dx * dx + dy * dy);
    }
}
