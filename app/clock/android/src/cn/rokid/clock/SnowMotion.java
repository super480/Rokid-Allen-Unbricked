package cn.rokid.clock;

import android.os.SystemClock;

/** Shared controls for both views of the snow diorama. */
final class SnowMotion {
    private final float idleSpeed;
    private final boolean continuousRotation;
    private final String heavyGesture;
    private final float handSpeed;
    private float direction = 1f;
    private long lastFrame;
    private long lastHand;
    private long heavyUntil;
    private float turns;
    private float speed;
    private float palmX = Float.NaN;
    private float snowfall;
    private boolean session;

    SnowMotion(float idleSpeed) {
        this(idleSpeed, false);
    }

    SnowMotion(float idleSpeed, boolean continuousRotation) {
        this(idleSpeed, continuousRotation, "Salt_Sprinkle", .125f);
    }

    SnowMotion(float idleSpeed, boolean continuousRotation, String heavyGesture, float handSpeed) {
        this.idleSpeed = idleSpeed;
        this.heavyGesture = heavyGesture;
        this.handSpeed = handSpeed;
        this.continuousRotation = continuousRotation;
        speed = continuousRotation ? idleSpeed : 0f;
    }

    void gesture(String gesture, float x) {
        long now = SystemClock.uptimeMillis();
        if ("start".equals(gesture)) session = true;
        if ("stop".equals(gesture)) session = false;
        if (heavyGesture.equals(gesture)) heavyUntil = now + 8500;
        palmX = "Open_Palm".equals(gesture) ? x : Float.NaN;
        lastHand = now;
    }

    float advance(long now) {
        float dt = lastFrame == 0 ? 0 : Math.min(.08f, (now - lastFrame) * .001f);
        lastFrame = now;
        if (session && !CrystalInteractionReceiver.active()) {
            session = false;
            palmX = Float.NaN;
        }

        float target = session ? 0f : idleSpeed;
        if (session && now - lastHand < 600 && !Float.isNaN(palmX)) {
            // Mirror the front-facing camera, as in the particle scene.
            float offset = .5f - palmX;
            float magnitude = Math.max(0f, Math.min(1f, (Math.abs(offset) - .08f) / .33f));
            if (magnitude > 0f) direction = Math.signum(offset);
            target = Math.copySign(handSpeed * magnitude, offset);
        }
        if (continuousRotation) target = direction * Math.max(idleSpeed, Math.abs(target));
        speed += (target - speed) * Math.min(1f, dt * 12);
        turns += speed * dt;
        turns -= (float) Math.floor(turns);
        snowfall += ((now < heavyUntil ? 1f : 0f) - snowfall) * Math.min(1f, dt * 4);
        return turns;
    }

    float snowfall() {
        return snowfall;
    }
}
