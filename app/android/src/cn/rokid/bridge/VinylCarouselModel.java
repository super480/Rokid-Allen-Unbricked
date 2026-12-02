package cn.rokid.bridge;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 1:1 Java port of design/gesture-music-browser/carousel-model.js.
 *
 * Pure math with zero Android UI dependencies so the exact geometry, draw order,
 * continuous palm-follow scrubbing, stop-and-snap settling, and interruptible
 * Hermite animation can all be unit-tested on the host JVM.
 */
final class VinylCarouselModel {

    // 640x480 logical viewport parameters.
    // Center (320, 224) aligns pixel-for-pixel with NowPlayingView circular cover center.
    static final float STAGE_WIDTH = 640f;
    static final float STAGE_HEIGHT = 480f;

    static final float CENTER_X = 320f;
    static final float CENTER_Y = 224f;
    static final float BASE_SIZE = 212f;
    static final float CORNER_RADIUS = 14f;

    // Exact NowPlayingView circular cover geometry for seamless square -> circle morph.
    static final float NOW_PLAYING_COVER_RADIUS = 168f;
    static final float NOW_PLAYING_COVER_DIAMETER = NOW_PLAYING_COVER_RADIUS * 2f;

    static final float STEP1_X = 144f;
    static final float STEP2_X = 84f;
    static final float BEYOND_STEP_X = 62f;

    static final float SCALE_AT_1 = 0.80f;
    static final float SCALE_AT_2 = 0.65f;
    static final float MIN_SCALE = 0.52f;

    static final float MAX_YAW_DEG = 62f;
    static final float YAW_CURVE_K = 1.45f;
    static final float FOCAL_LENGTH = 540f;
    static final float DEPTH_PUSH = 58f;

    static final float VISIBLE_RADIUS = 2.65f;
    static final float FADE_START = 2.05f;
    static final float MAX_SHADE = 0.56f;

    static final long STEP_DURATION_MS = 300L;
    static final long MAX_MULTI_STEP_MS = 420L;
    static final double INTERRUPT_VELOCITY_SCALE = 0.55;

    // Continuous palm-follow, velocity-drive (CrystalTreeFace style) & stop-to-snap constants.
    static final double FOLLOW_TAU_MS = 42.0;
    static final double FOLLOW_SETTLE_EPS = 0.0025;
    static final double DRIVE_SPEED_TAU_MS = 85.0; // Exact match to CrystalTreeFace (1 - exp(-dt / 85ms))
    static final long DRIVE_STALE_TIMEOUT_MS = 620L; // Aligned with SnowMotion (600ms) / StarIslandFace (650ms)
    static final long SNAP_MIN_DURATION_MS = 85L;
    static final long SNAP_MAX_DURATION_MS = 165L;

    static final int MAX_VISIBLE_CARDS = 8;

    private VinylCarouselModel() {
    }

    static double clamp(double v, double min, double max) {
        return v < min ? min : (v > max ? max : v);
    }

    static float clampf(float v, float min, float max) {
        return v < min ? min : (v > max ? max : v);
    }

    static double lerp(double a, double b, double t) {
        return a + (b - a) * t;
    }

    static float lerpf(float a, float b, float t) {
        return a + (b - a) * t;
    }

    static double smoothstep(double edge0, double edge1, double x) {
        double t = clamp((x - edge0) / (edge1 - edge0), 0.0, 1.0);
        return t * t * (3.0 - 2.0 * t);
    }

    static float easeOutCubic(float u) {
        float t = clampf(u, 0f, 1f);
        float inv = 1f - t;
        return 1f - inv * inv * inv;
    }

    static float easeInOutCubic(float u) {
        float t = clampf(u, 0f, 1f);
        if (t < 0.5f) {
            return 4f * t * t * t;
        }
        float f = -2f * t + 2f;
        return 1f - (f * f * f) * 0.5f;
    }

    /** Continuous distance d = itemIndex - position -> horizontal center offset (px). */
    static double computeOffsetX(double d) {
        double sign = d < 0 ? -1.0 : 1.0;
        double ad = Math.abs(d);
        if (ad <= 1.0) {
            double curved = ad * (1.0 + 0.14 * (1.0 - ad));
            return sign * STEP1_X * curved;
        }
        if (ad <= 2.0) {
            double t = ad - 1.0;
            return sign * (STEP1_X + STEP2_X * t);
        }
        return sign * (STEP1_X + STEP2_X + BEYOND_STEP_X * (ad - 2.0));
    }

    /** Continuous distance -> scale ratio. */
    static double computeScale(double d) {
        double ad = Math.abs(d);
        if (ad <= 1.0) {
            double t = smoothstep(0.0, 1.0, ad);
            return lerp(1.0, SCALE_AT_1, t);
        }
        if (ad <= 2.0) {
            double t = ad - 1.0;
            return lerp(SCALE_AT_1, SCALE_AT_2, t);
        }
        double extra = ad - 2.0;
        return Math.max(MIN_SCALE, SCALE_AT_2 - 0.12 * extra);
    }

    /** Continuous distance -> Y-axis yaw angle in degrees. */
    static double computeYawDeg(double d) {
        double sign = d < 0 ? -1.0 : 1.0;
        double ad = Math.abs(d);
        if (ad < 1e-6) return 0.0;
        double ratio = 1.0 - Math.exp(-YAW_CURVE_K * ad);
        return sign * MAX_YAW_DEG * ratio;
    }

    /** Immutable projected perspective pose for tests and external callers. */
    static final class CardPose {
        final int index;
        final double distance;
        final double absDistance;
        final boolean visible;
        final float alpha;
        final float scale;
        final float yawDeg;
        final float centerX;
        final float centerY;
        final float projectedWidth;
        final float leftHeight;
        final float rightHeight;
        final float shade;
        final float tlX, tlY;
        final float trX, trY;
        final float brX, brY;
        final float blX, blY;

        CardPose(int index, double distance, double absDistance, boolean visible,
                 float alpha, float scale, float yawDeg, float centerX, float centerY,
                 float projectedWidth, float leftHeight, float rightHeight, float shade,
                 float tlX, float tlY, float trX, float trY,
                 float brX, float brY, float blX, float blY) {
            this.index = index;
            this.distance = distance;
            this.absDistance = absDistance;
            this.visible = visible;
            this.alpha = alpha;
            this.scale = scale;
            this.yawDeg = yawDeg;
            this.centerX = centerX;
            this.centerY = centerY;
            this.projectedWidth = projectedWidth;
            this.leftHeight = leftHeight;
            this.rightHeight = rightHeight;
            this.shade = shade;
            this.tlX = tlX;
            this.tlY = tlY;
            this.trX = trX;
            this.trY = trY;
            this.brX = brX;
            this.brY = brY;
            this.blX = blX;
            this.blY = blY;
        }
    }

    /** Reusable pose struct for zero-allocation onDraw rendering on Android 4.4. */
    static final class MutableCardPose {
        int index;
        double distance;
        double absDistance;
        boolean visible;
        float alpha;
        float scale;
        float yawDeg;
        float centerX;
        float centerY;
        float projectedWidth;
        float leftHeight;
        float rightHeight;
        float shade;
        float tlX, tlY;
        float trX, trY;
        float brX, brY;
        float blX, blY;

        void copyFrom(MutableCardPose other) {
            this.index = other.index;
            this.distance = other.distance;
            this.absDistance = other.absDistance;
            this.visible = other.visible;
            this.alpha = other.alpha;
            this.scale = other.scale;
            this.yawDeg = other.yawDeg;
            this.centerX = other.centerX;
            this.centerY = other.centerY;
            this.projectedWidth = other.projectedWidth;
            this.leftHeight = other.leftHeight;
            this.rightHeight = other.rightHeight;
            this.shade = other.shade;
            this.tlX = other.tlX;
            this.tlY = other.tlY;
            this.trX = other.trX;
            this.trY = other.trY;
            this.brX = other.brX;
            this.brY = other.brY;
            this.blX = other.blX;
            this.blY = other.blY;
        }
    }

    /** Populate a preallocated MutableCardPose without any heap allocation. */
    static boolean fillCardPose(int itemIndex, double position, MutableCardPose out) {
        double d = itemIndex - position;
        double ad = Math.abs(d);

        boolean inRange = ad <= VISIBLE_RADIUS;
        double alpha = ad <= FADE_START
                ? 1.0
                : clamp(1.0 - (ad - FADE_START) / Math.max(0.001, VISIBLE_RADIUS - FADE_START),
                        0.0, 1.0);
        if (!inRange || alpha <= 0.005) {
            out.visible = false;
            return false;
        }

        double offsetX = computeOffsetX(d);
        double scale = computeScale(d);
        double yawDeg = computeYawDeg(d);
        double yawRad = (yawDeg * Math.PI) / 180.0;

        double zOffset = DEPTH_PUSH * (1.0 - Math.exp(-1.1 * ad));

        double cx = CENTER_X + offsetX;
        double cy = CENTER_Y + 4.0 * Math.min(ad, 2.0);

        double halfW = (BASE_SIZE * scale) * 0.5;
        double halfH = (BASE_SIZE * scale) * 0.5;

        double cosY = Math.cos(yawRad);
        double sinY = Math.sin(yawRad);

        double xLeft3D = -halfW * cosY;
        double zLeft3D = zOffset + halfW * sinY;

        double xRight3D = halfW * cosY;
        double zRight3D = zOffset - halfW * sinY;

        double f = Math.max(200.0, FOCAL_LENGTH);
        double perspLeft = f / Math.max(80.0, f + zLeft3D);
        double perspRight = f / Math.max(80.0, f + zRight3D);

        double leftX = cx + xLeft3D * perspLeft;
        double rightX = cx + xRight3D * perspRight;

        double leftHalfH = halfH * perspLeft;
        double rightHalfH = halfH * perspRight;

        double shade = clamp(MAX_SHADE * (1.0 - Math.exp(-0.95 * ad)), 0.0, 0.85);

        out.index = itemIndex;
        out.distance = d;
        out.absDistance = ad;
        out.visible = true;
        out.alpha = (float) alpha;
        out.scale = (float) scale;
        out.yawDeg = (float) yawDeg;
        out.centerX = (float) cx;
        out.centerY = (float) cy;
        out.projectedWidth = (float) Math.max(0.0, rightX - leftX);
        out.leftHeight = (float) (leftHalfH * 2.0);
        out.rightHeight = (float) (rightHalfH * 2.0);
        out.shade = (float) shade;
        out.tlX = (float) leftX;
        out.tlY = (float) (cy - leftHalfH);
        out.trX = (float) rightX;
        out.trY = (float) (cy - rightHalfH);
        out.brX = (float) rightX;
        out.brY = (float) (cy + rightHalfH);
        out.blX = (float) leftX;
        out.blY = (float) (cy + leftHalfH);
        return true;
    }

    /**
     * Zero-allocation render list builder for onDraw(): fills {@code pool[0..count-1]}
     * strictly far-to-near via in-place insertion sort so the centered cover draws last.
     */
    static int fillRenderList(int itemCount, double position, MutableCardPose[] pool) {
        if (itemCount <= 0 || pool == null || pool.length == 0) return 0;

        int minIdx = Math.max(0, (int) Math.floor(position - VISIBLE_RADIUS - 1.0));
        int maxIdx = Math.min(itemCount - 1, (int) Math.ceil(position + VISIBLE_RADIUS + 1.0));

        int count = 0;
        for (int i = minIdx; i <= maxIdx && count < pool.length; i++) {
            if (fillCardPose(i, position, pool[count])) {
                count++;
            }
        }

        // In-place insertion sort far-to-near (at most 6-7 visible cards, zero allocations).
        for (int i = 1; i < count; i++) {
            MutableCardPose key = pool[i];
            int j = i - 1;
            while (j >= 0 && compareFarToNear(pool[j], key) > 0) {
                pool[j + 1] = pool[j];
                j--;
            }
            pool[j + 1] = key;
        }
        return count;
    }

    private static int compareFarToNear(MutableCardPose a, MutableCardPose b) {
        double diff = b.absDistance - a.absDistance;
        if (Math.abs(diff) > 1e-6) {
            return diff > 0 ? 1 : -1;
        }
        return a.index - b.index;
    }

    /** Compute full perspective quad for itemIndex at continuous carousel position. */
    static CardPose computeCardPose(int itemIndex, double position) {
        MutableCardPose tmp = new MutableCardPose();
        double d = itemIndex - position;
        double ad = Math.abs(d);
        boolean inRange = ad <= VISIBLE_RADIUS;
        double alpha = ad <= FADE_START
                ? 1.0
                : clamp(1.0 - (ad - FADE_START) / Math.max(0.001, VISIBLE_RADIUS - FADE_START),
                        0.0, 1.0);
        if (fillCardPose(itemIndex, position, tmp)) {
            return new CardPose(
                    tmp.index, tmp.distance, tmp.absDistance, tmp.visible,
                    tmp.alpha, tmp.scale, tmp.yawDeg, tmp.centerX, tmp.centerY,
                    tmp.projectedWidth, tmp.leftHeight, tmp.rightHeight, tmp.shade,
                    tmp.tlX, tmp.tlY, tmp.trX, tmp.trY,
                    tmp.brX, tmp.brY, tmp.blX, tmp.blY
            );
        }
        return new CardPose(
                itemIndex, d, ad, inRange && alpha > 0.005,
                (float) alpha, (float) computeScale(d), (float) computeYawDeg(d),
                (float) (CENTER_X + computeOffsetX(d)),
                (float) (CENTER_Y + 4.0 * Math.min(ad, 2.0)),
                0f, 0f, 0f,
                (float) clamp(MAX_SHADE * (1.0 - Math.exp(-0.95 * ad)), 0.0, 0.85),
                0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f
        );
    }

    private static final Comparator<CardPose> FAR_TO_NEAR = new Comparator<CardPose>() {
        @Override
        public int compare(CardPose a, CardPose b) {
            double diff = b.absDistance - a.absDistance;
            if (Math.abs(diff) > 1e-6) {
                return diff > 0 ? 1 : -1;
            }
            return a.index - b.index;
        }
    };

    /** Visible covers ordered strictly far-to-near so the centered cover is drawn last. */
    static List<CardPose> computeRenderList(int itemCount, double position) {
        List<CardPose> list = new ArrayList<CardPose>(8);
        if (itemCount <= 0) return list;

        int minIdx = Math.max(0, (int) Math.floor(position - VISIBLE_RADIUS - 1.0));
        int maxIdx = Math.min(itemCount - 1, (int) Math.ceil(position + VISIBLE_RADIUS + 1.0));

        for (int i = minIdx; i <= maxIdx; i++) {
            CardPose pose = computeCardPose(i, position);
            if (pose.visible) {
                list.add(pose);
            }
        }
        Collections.sort(list, FAR_TO_NEAR);
        return list;
    }

    /**
     * Carousel motion controller supporting:
     * 1) Continuous palm-follow scrubbing (critically damped exponential follow -> 60 FPS,
     *    zero overshoot) + immediate stop-and-snap to nearest integer track.
     * 2) Discrete 300ms easeOutCubic / C1-continuous cubic Hermite flips for API/debug calls.
     */
    static final class Animator {
        private int itemCount;
        private double position;
        private int targetIndex;
        private double velocity; // tracks per second

        private boolean animating;
        private boolean following;
        private boolean driving;
        private double followTarget;
        private double driveTargetVelocity; // tracks per second
        private long lastDriveUpdateMs;

        private long startTimeMs;
        private long durationMs = STEP_DURATION_MS;
        private double startPos;
        private double startVel;
        private double endPos;
        private long lastNowMs;
        private int interruptedCount;
        private int lastDirection;

        Animator(int itemCount, int initialIndex) {
            reset(itemCount, initialIndex, 0L);
        }

        void reset(int count, int initialIndex, long nowMs) {
            this.itemCount = Math.max(0, count);
            if (this.itemCount == 0) {
                this.position = 0.0;
                this.targetIndex = -1;
                this.followTarget = 0.0;
            } else {
                int start = (int) clamp(initialIndex, 0, this.itemCount - 1);
                this.position = start;
                this.targetIndex = start;
                this.followTarget = start;
            }
            this.velocity = 0.0;
            this.animating = false;
            this.following = false;
            this.driving = false;
            this.driveTargetVelocity = 0.0;
            this.lastDriveUpdateMs = nowMs;
            this.startTimeMs = nowMs;
            this.durationMs = STEP_DURATION_MS;
            this.startPos = this.position;
            this.endPos = this.position;
            this.startVel = 0.0;
            this.lastNowMs = nowMs;
            this.interruptedCount = 0;
            this.lastDirection = 0;
        }

        int getItemCount() {
            return itemCount;
        }

        double getPosition() {
            return position;
        }

        int getTargetIndex() {
            return targetIndex;
        }

        double getVelocity() {
            return velocity;
        }

        boolean isAnimating() {
            return animating || following || driving;
        }

        boolean isFollowing() {
            return following;
        }

        boolean isDriving() {
            return driving;
        }

        double getDriveTargetVelocity() {
            return driveTargetVelocity;
        }

        double getFollowTarget() {
            return followTarget;
        }

        long getDurationMs() {
            return durationMs;
        }

        int getInterruptedCount() {
            return interruptedCount;
        }

        int getNearestIndex() {
            if (itemCount <= 0) return -1;
            return (int) clamp(Math.round(position), 0, itemCount - 1);
        }

        int getActiveFocusIndex() {
            if (itemCount <= 0) return -1;
            if (following || driving) {
                return (int) clamp(Math.round(position), 0, itemCount - 1);
            }
            return animating ? targetIndex : getNearestIndex();
        }

        void jumpTo(double pos, long nowMs) {
            if (itemCount <= 0) {
                position = 0.0;
                targetIndex = -1;
                followTarget = 0.0;
                velocity = 0.0;
                animating = false;
                following = false;
                driving = false;
                driveTargetVelocity = 0.0;
                lastNowMs = nowMs;
                return;
            }
            double clamped = clamp(pos, 0.0, itemCount - 1);
            position = clamped;
            targetIndex = (int) clamp(Math.round(clamped), 0, itemCount - 1);
            followTarget = clamped;
            velocity = 0.0;
            animating = false;
            following = false;
            driving = false;
            driveTargetVelocity = 0.0;
            startPos = clamped;
            endPos = clamped;
            startVel = 0.0;
            lastNowMs = nowMs;
        }

        /**
         * Continuous velocity drive aligned with CrystalTreeFace:
         * - Non-zero {@code tracksPerSec}: smoothly tracks velocity with tau=85ms and
         *   integrates position continuously every VSync frame across track boundaries.
         * - Zero {@code tracksPerSec}: stops immediately and gently snaps to nearest track.
         */
        boolean setDriveVelocity(double tracksPerSec, long nowMs) {
            if (itemCount <= 0) return false;
            if (animating || following || driving) {
                tick(nowMs);
            } else {
                lastNowMs = nowMs;
            }
            if (Math.abs(tracksPerSec) < 1e-4) {
                if (driving) {
                    return snapToNearest(nowMs);
                }
                return false;
            }
            animating = false;
            following = false;
            driving = true;
            driveTargetVelocity = tracksPerSec;
            lastDriveUpdateMs = nowMs;
            targetIndex = getNearestIndex();
            followTarget = position;
            return true;
        }

        /**
         * Continuous palm-follow scrub: shifts the follow target by {@code deltaTracks}
         * immediately without discrete stepping or inertial multi-flip.
         */
        boolean scrubBy(double deltaTracks, long nowMs) {
            if (itemCount <= 0) return false;
            if (animating || following || driving) {
                tick(nowMs);
            } else {
                lastNowMs = nowMs;
            }
            if (Math.abs(deltaTracks) < 1e-6) return false;
            double base = following ? followTarget : position;
            double next = clamp(base + deltaTracks, 0.0, itemCount - 1);
            animating = false;
            driving = false;
            driveTargetVelocity = 0.0;
            following = true;
            followTarget = next;
            targetIndex = (int) clamp(Math.round(next), 0, itemCount - 1);
            return Math.abs(next - position) > 1e-5;
        }

        /**
         * Stop immediately wherever the palm stopped and gently snap to the nearest
         * integer track with zero inertial overshoot.
         */
        boolean snapToNearest(long nowMs) {
            if (itemCount <= 0) return false;
            if (animating || following || driving) {
                tick(nowMs);
            } else {
                lastNowMs = nowMs;
            }
            following = false;
            driving = false;
            driveTargetVelocity = 0.0;
            followTarget = position;
            velocity = 0.0;

            int nearest = getNearestIndex();
            if (nearest < 0) return false;
            double dist = Math.abs(nearest - position);
            if (dist < 1e-4) {
                position = nearest;
                targetIndex = nearest;
                followTarget = nearest;
                animating = false;
                return false;
            }
            startPos = position;
            endPos = nearest;
            targetIndex = nearest;
            followTarget = nearest;
            startTimeMs = nowMs;
            startVel = 0.0; // Strictly zero initial velocity -> never overshoots past nearest!
            durationMs = Math.round(lerp(SNAP_MIN_DURATION_MS, SNAP_MAX_DURATION_MS,
                    clamp(dist * 2.0, 0.0, 1.0)));
            animating = true;
            return true;
        }

        boolean flipTo(int nextTarget, long nowMs) {
            if (itemCount <= 0) return false;
            if (animating || following || driving) {
                tick(nowMs);
            } else {
                lastNowMs = nowMs;
            }
            following = false;
            driving = false;
            driveTargetVelocity = 0.0;

            int clampedTarget = (int) clamp(nextTarget, 0, itemCount - 1);
            int prevTarget = targetIndex;
            double dist = Math.abs(clampedTarget - position);

            if (dist < 1e-4 && !animating) {
                position = clampedTarget;
                targetIndex = clampedTarget;
                followTarget = clampedTarget;
                velocity = 0.0;
                return false;
            }

            int newDir = clampedTarget > position ? 1 : (clampedTarget < position ? -1 : 0);
            if (animating && newDir != 0 && lastDirection != 0 && newDir != lastDirection) {
                interruptedCount += 1;
            }
            if (newDir != 0) {
                lastDirection = newDir;
            }

            startPos = position;
            endPos = clampedTarget;
            targetIndex = clampedTarget;
            followTarget = clampedTarget;
            startTimeMs = nowMs;

            double baseMs = STEP_DURATION_MS;
            double scaledMs = dist <= 1.0
                    ? Math.max(120.0, baseMs * (0.45 + 0.55 * dist))
                    : Math.min(MAX_MULTI_STEP_MS, baseMs * (1.0 + 0.28 * (dist - 1.0)));
            durationMs = Math.max(80L, Math.round(scaledMs));

            double T = durationMs / 1000.0;
            double delta = endPos - startPos;
            double v0 = velocity * INTERRUPT_VELOCITY_SCALE;
            double maxInitialV = (Math.max(0.25, Math.abs(delta)) * 1.35) / Math.max(0.08, T);
            v0 = clamp(v0, -maxInitialV, maxInitialV);
            startVel = v0;

            animating = true;
            return clampedTarget != prevTarget || animating;
        }

        /** delta = +1 (swipe left -> next track), delta = -1 (swipe right -> prev track). */
        boolean step(int delta, long nowMs) {
            if (itemCount <= 0) return false;
            return flipTo(targetIndex + delta, nowMs);
        }

        double tick(long nowMs) {
            long prevMs = lastNowMs;
            lastNowMs = nowMs;
            if (itemCount <= 0) {
                return position;
            }

            if (driving) {
                // Built-in stale-hand watchdog (aligned with SnowMotion / StarIslandFace):
                // if no hand update arrives for >620ms, brake safely and snap centered.
                if (lastDriveUpdateMs > 0L && (nowMs - lastDriveUpdateMs) > DRIVE_STALE_TIMEOUT_MS) {
                    driving = false;
                    driveTargetVelocity = 0.0;
                    velocity = 0.0;
                    snapToNearest(nowMs);
                    return position;
                }
                double dt = Math.max(0.0, Math.min(80.0, (double) (nowMs - prevMs)));
                if (dt > 0.0) {
                    double blend = 1.0 - Math.exp(-dt / DRIVE_SPEED_TAU_MS);
                    velocity += (driveTargetVelocity - velocity) * blend;
                    double nextPos = position + velocity * (dt / 1000.0);
                    double maxPos = itemCount - 1;
                    if (nextPos <= 0.0) {
                        nextPos = 0.0;
                        if (velocity < 0.0) velocity = 0.0;
                    } else if (nextPos >= maxPos) {
                        nextPos = maxPos;
                        if (velocity > 0.0) velocity = 0.0;
                    }
                    position = nextPos;
                }
                targetIndex = getNearestIndex();
                followTarget = position;
                return position;
            }

            if (following) {
                double dt = Math.max(0.0, Math.min(80.0, (double) (nowMs - prevMs)));
                double diff = followTarget - position;
                if (Math.abs(diff) <= FOLLOW_SETTLE_EPS) {
                    position = followTarget;
                    velocity = 0.0;
                    following = false;
                } else if (dt > 0.0) {
                    double prevPos = position;
                    double alpha = 1.0 - Math.exp(-dt / FOLLOW_TAU_MS);
                    position = clamp(position + diff * alpha, 0.0, itemCount - 1);
                    velocity = (position - prevPos) / (dt / 1000.0);
                    if (Math.abs(followTarget - position) <= FOLLOW_SETTLE_EPS) {
                        position = followTarget;
                        velocity = 0.0;
                        following = false;
                    }
                }
                targetIndex = getNearestIndex();
                return position;
            }

            if (!animating) {
                return position;
            }

            long elapsed = nowMs - startTimeMs;
            if (elapsed <= 0L) {
                return position;
            }

            if (elapsed >= durationMs) {
                position = endPos;
                followTarget = endPos;
                velocity = 0.0;
                animating = false;
                return position;
            }

            double u = elapsed / (double) durationMs;
            double T = durationMs / 1000.0;
            double p0 = startPos;
            double p1 = endPos;
            double delta = p1 - p0;

            if (Math.abs(startVel) < 1e-4) {
                double inv = 1.0 - u;
                double ease = 1.0 - inv * inv * inv;
                double dEaseDu = 3.0 * inv * inv;
                position = p0 + delta * ease;
                velocity = (delta * dEaseDu) / T;
            } else {
                double u2 = u * u;
                double u3 = u2 * u;
                double m0 = startVel * T;

                double h00 = 2.0 * u3 - 3.0 * u2 + 1.0;
                double h10 = u3 - 2.0 * u2 + u;
                double h01 = -2.0 * u3 + 3.0 * u2;

                double dh00 = 6.0 * u2 - 6.0 * u;
                double dh10 = 3.0 * u2 - 4.0 * u + 1.0;
                double dh01 = -6.0 * u2 + 6.0 * u;

                position = h00 * p0 + h10 * m0 + h01 * p1;
                velocity = (dh00 * p0 + dh10 * m0 + dh01 * p1) / T;
            }

            position = clamp(position, -0.15, (itemCount - 1) + 0.15);
            return position;
        }
    }
}
