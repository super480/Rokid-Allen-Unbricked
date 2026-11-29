package cn.rokid.clock;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;

/** Receives only gesture events from the bridge signed with this app's key. */
public final class CrystalInteractionReceiver extends BroadcastReceiver {
    private static long activeUntil;
    private static boolean continuous;
    private static String activeScene;

    static boolean active() {
        return SystemClock.uptimeMillis() < activeUntil;
    }

    @Override public void onReceive(Context context, Intent intent) {
        String gesture = intent.getStringExtra("gesture");
        if ("stop".equals(gesture)) {
            activeUntil = 0;
            FaceRegistry.handleGesture(activeScene, gesture, Float.NaN, Float.NaN);
            return;
        }
        if ("start".equals(gesture)) {
            String scene = FaceRegistry.readCurrentFace();
            if (!FaceRegistry.supportsGestures(scene)) return;
            activeScene = scene;
            continuous = intent.getBooleanExtra("continuous", false);
            activeUntil = SystemClock.uptimeMillis() + (continuous ? 11000L : 15000L);
            FaceRegistry.handleGesture(activeScene, gesture, Float.NaN, Float.NaN);
            if (isOrderedBroadcast()) setResultCode(Activity.RESULT_OK);
            Intent show = new Intent(context, ClockActivity.class);
            show.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(show);
            return;
        }
        if (active() && FaceRegistry.readCurrentFace().equals(activeScene)) {
            if (continuous) activeUntil = SystemClock.uptimeMillis() + 11000L;
            FaceRegistry.handleGesture(activeScene, gesture,
                    intent.getFloatExtra("palm_x", Float.NaN),
                    intent.getFloatExtra("palm_y", Float.NaN));
        }
    }
}
