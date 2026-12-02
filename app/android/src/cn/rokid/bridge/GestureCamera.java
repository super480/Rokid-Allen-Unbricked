package cn.rokid.bridge;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.graphics.YuvImage;
import android.hardware.Camera;
import android.os.Handler;
import android.os.Process;
import android.os.SystemClock;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import org.json.JSONObject;

/** Short, explicitly requested camera sessions. Only one frame can be in flight. */
@SuppressWarnings("deprecation")
final class GestureCamera {
    interface Speaker {
        void speak(String text);
        void activeChanged(boolean active);
    }

    /**
     * Foreground consumer (e.g. gesture record-shelf browser) that intercepts
     * recognized hand frames BEFORE the background sceneAccepted broadcast.
     * Ensures one recognition result drives only the active foreground UI and
     * never leaks to the crystal ball / standby scene behind it.
     */
    interface ForegroundConsumer {
        boolean isConsuming();
        boolean onGestureFrame(int cameraSession, String gesture, float palmX, float palmY, long nowMs);
        void onCameraStopped(int cameraSession, String reason);
    }

    private static final int FOREGROUND_MAX_CONSECUTIVE_ERRORS = 3;

    private final Context context;
    private final Speaker speaker;
    private final Handler main;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(new ThreadFactory() {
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
            }, "GestureCameraWorker");
            t.setDaemon(true);
            return t;
        }
    });
    // Reused on the single worker thread to avoid 15 FPS Dalvik GC churn during JPEG encoding.
    private final ByteArrayOutputStream jpegBuffer = new ByteArrayOutputStream(48 * 1024);
    private final Rect jpegRect = new Rect();
    private final Runnable timeout = new Runnable() {
        @Override public void run() {
            int stoppedSession = session;
            ForegroundConsumer consumer = foregroundConsumer;
            boolean fg = consumer != null && consumer.isConsuming();
            stop();
            if (fg) {
                consumer.onCameraStopped(stoppedSession, "timeout");
            } else {
                show("手势识别已结束");
            }
        }
    };
    private Camera camera;
    private SurfaceTexture surface;
    private Toast toast;
    private int session;
    private long startedAt;
    private boolean promptedForHand;
    private boolean confirmedHand;
    private String lastLabel = "";
    private String lastSceneGesture = "";
    private boolean sceneSession;
    private boolean sceneAccepted;
    private boolean continuous;
    private long lastSceneUpdate;
    private int consecutiveFrameErrors;
    private volatile ForegroundConsumer foregroundConsumer;
    private volatile boolean active;

    boolean active() { return active; }
    boolean isContinuous() { return continuous; }
    int currentSession() { return session; }
    boolean hasBackgroundSceneSession() { return active && sceneSession; }

    GestureCamera(Context context, Handler main, Speaker speaker) {
        this.context = context;
        this.main = main;
        this.speaker = speaker;
    }

    /**
     * Attach a foreground consumer. If a background scene ("看我") was already
     * running on this camera, pause its broadcast cleanly without reopening
     * the hardware camera.
     */
    void attachForegroundConsumer(ForegroundConsumer consumer) {
        this.foregroundConsumer = consumer;
        if (consumer != null && consumer.isConsuming() && sceneSession) {
            // Pause crystal ball / background scene while foreground owns gestures.
            context.sendBroadcast(sceneGesture("stop", Float.NaN, Float.NaN));
            sceneAccepted = false;
            lastSceneGesture = "";
            lastSceneUpdate = 0;
        }
    }

    /**
     * Detach foreground consumer. When {@code resumeBackgroundScene} is true and
     * the camera is still active, re-engage the background scene ("看我").
     */
    void detachForegroundConsumer(boolean resumeBackgroundScene) {
        this.foregroundConsumer = null;
        if (resumeBackgroundScene && active && camera != null) {
            final int current = session;
            sceneSession = true;
            sceneAccepted = false;
            lastSceneGesture = "";
            lastSceneUpdate = 0;
            context.sendOrderedBroadcast(sceneGesture("start", Float.NaN, Float.NaN), null,
                    new BroadcastReceiver() {
                        @Override public void onReceive(Context unused, Intent event) {
                            if (current == session && !isForegroundConsuming()) {
                                sceneAccepted = getResultCode() == Activity.RESULT_OK;
                            }
                        }
                    }, main, Activity.RESULT_CANCELED, null, null);
        }
    }

    private boolean isForegroundConsuming() {
        ForegroundConsumer consumer = foregroundConsumer;
        return consumer != null && consumer.isConsuming();
    }

    void start(String base, String token, boolean continuous) {
        startInternal(base, token, continuous, true);
    }

    /**
     * Start camera exclusively for a foreground consumer (e.g. music browser):
     * continuous high-cadence sampling without broadcasting scene start or
     * speaking generic hand prompts over active music playback.
     */
    boolean startForForeground(String base, String token, ForegroundConsumer consumer) {
        this.foregroundConsumer = consumer;
        if (camera != null) {
            // Camera already running (e.g. "看我" was active): hand over exclusively.
            attachForegroundConsumer(consumer);
            return true;
        }
        return startInternal(base, token, true, false);
    }

    private boolean startInternal(String base, String token, boolean continuous, boolean forBackgroundScene) {
        if (camera != null) return true;
        final int current = ++session;
        this.continuous = continuous;
        this.consecutiveFrameErrors = 0;
        try {
            camera = Camera.open(0);
            Camera.Parameters parameters = camera.getParameters();
            Camera.Size size = null;
            for (Camera.Size candidate : parameters.getSupportedPreviewSizes()) {
                if (candidate.width > 640 || candidate.height > 640) continue;
                if (size == null || candidate.width * candidate.height > size.width * size.height)
                    size = candidate;
            }
            if (size == null) throw new IOException("No bounded camera preview size");
            parameters.setPreviewFormat(ImageFormat.NV21);
            parameters.setPreviewSize(size.width, size.height);
            camera.setParameters(parameters);
            surface = new SurfaceTexture(0);
            camera.setPreviewTexture(surface);
            camera.startPreview();
            active = true;
            speaker.activeChanged(true);
            if (forBackgroundScene && !isForegroundConsuming()) {
                sceneSession = true;
                context.sendOrderedBroadcast(sceneGesture("start", Float.NaN, Float.NaN), null,
                        new BroadcastReceiver() {
                            @Override public void onReceive(Context unused, Intent event) {
                                if (current == session && !isForegroundConsuming()) {
                                    sceneAccepted = getResultCode() == Activity.RESULT_OK;
                                }
                            }
                        }, main, Activity.RESULT_CANCELED, null, null);
                show("手势识别已开启，请把手放在镜头前");
            } else {
                sceneSession = false;
                sceneAccepted = false;
            }
            startedAt = SystemClock.uptimeMillis();
            promptedForHand = false;
            confirmedHand = false;
            // Also watches for a camera that opens but never yields another frame.
            main.postDelayed(timeout, continuous ? 10000L : 15000L);
            nextFrame(current, base, token, size.width, size.height);
            return true;
        } catch (Exception error) {
            ForegroundConsumer consumer = foregroundConsumer;
            boolean fg = !forBackgroundScene || (consumer != null && consumer.isConsuming());
            stop();
            if (fg && consumer != null) {
                consumer.onCameraStopped(current, "camera_unavailable");
            } else {
                show("无法开启手势摄像头");
            }
            return false;
        }
    }

    private void nextFrame(int current, String base, String token, int width, int height) {
        if (current != session || camera == null) return;
        camera.setOneShotPreviewCallback(new Camera.PreviewCallback() {
            @Override public void onPreviewFrame(final byte[] data, Camera source) {
                if (current != session) return;
                final long frameStartedAt = SystemClock.uptimeMillis();
                worker.execute(new Runnable() {
                    @Override public void run() {
                        JSONObject result;
                        try {
                            result = classify(base, token, data, width, height);
                        } catch (Exception error) {
                            result = new JSONObject();
                        }
                        final JSONObject response = result;
                        main.post(new Runnable() {
                            @Override public void run() {
                                if (current != session) return;
                                boolean fg = isForegroundConsuming();
                                if (!response.has("gesture")) {
                                    String errMsg = response.optString("error", "手势识别失败，请检查 Mac 主机");
                                    if (fg) {
                                        consecutiveFrameErrors++;
                                        if (consecutiveFrameErrors < FOREGROUND_MAX_CONSECUTIVE_ERRORS) {
                                            main.postDelayed(new Runnable() {
                                                @Override public void run() {
                                                    nextFrame(current, base, token, width, height);
                                                }
                                            }, 250L);
                                            return;
                                        }
                                        ForegroundConsumer consumer = foregroundConsumer;
                                        stop();
                                        if (consumer != null) {
                                            consumer.onCameraStopped(current, errMsg);
                                        }
                                        return;
                                    }
                                    stop();
                                    show(errMsg);
                                    return;
                                }
                                consecutiveFrameErrors = 0;
                                if (continuous) {
                                    main.removeCallbacks(timeout);
                                    main.postDelayed(timeout, 10000L);
                                }
                                handleResult(current, response);
                                long cadence = (sceneAccepted || isForegroundConsuming()) ? 67L : 100L;
                                main.postDelayed(new Runnable() {
                                    @Override public void run() {
                                        nextFrame(current, base, token, width, height);
                                    }
                                }, Math.max(0L, cadence
                                        - (SystemClock.uptimeMillis() - frameStartedAt)));
                            }
                        });
                    }
                });
            }
        });
    }

    private void handleResult(int current, JSONObject result) {
        String gesture = result.optString("gesture");
        float palmX = (float) result.optDouble("palm_x", Double.NaN);
        float palmY = (float) result.optDouble("palm_y", Double.NaN);
        long now = SystemClock.uptimeMillis();

        // Dispatch to active foreground consumer BEFORE sceneAccepted so a single
        // recognition never drives the crystal ball / background scene simultaneously.
        ForegroundConsumer consumer = foregroundConsumer;
        if (consumer != null && consumer.isConsuming()) {
            if (consumer.onGestureFrame(current, gesture, palmX, palmY, now)) {
                return;
            }
        }

        show(result.optString("label"));
        boolean keepalive = continuous && now - lastSceneUpdate >= 1000L;
        if (sceneAccepted && (keepalive || !gesture.equals(lastSceneGesture) || !Float.isNaN(palmX))) {
            lastSceneGesture = gesture;
            lastSceneUpdate = now;
            context.sendBroadcast(sceneGesture(gesture, palmX, palmY));
        }
        if ("no_hand".equals(gesture)) {
            if (!confirmedHand && !promptedForHand
                    && SystemClock.uptimeMillis() - startedAt >= 1500) {
                promptedForHand = true;
                speaker.speak("请让我看到你的手");
            }
        } else if (!confirmedHand) {
            confirmedHand = true;
            speaker.speak("我已经看到你的手");
        }
    }

    private JSONObject classify(String base, String token, byte[] frame, int width, int height)
            throws Exception {
        jpegBuffer.reset();
        jpegRect.set(0, 0, width, height);
        if (!new YuvImage(frame, ImageFormat.NV21, width, height, null)
                .compressToJpeg(jpegRect, 65, jpegBuffer)) {
            throw new IOException("JPEG encoding failed");
        }
        HttpURLConnection request = (HttpURLConnection)
                new URL(base + "/api/gesture/frame").openConnection();
        try {
            request.setConnectTimeout(1800);
            request.setReadTimeout(7500);
            request.setRequestMethod("POST");
            request.setRequestProperty("Authorization", "Bearer " + token);
            request.setRequestProperty("Content-Type", "image/jpeg");
            request.setDoOutput(true);
            request.setFixedLengthStreamingMode(jpegBuffer.size());
            try (OutputStream output = request.getOutputStream()) {
                jpegBuffer.writeTo(output);
            }
            return new JSONObject(BridgeService.readAll(request.getInputStream()));
        } finally {
            request.disconnect();
        }
    }

    private void show(String label) {
        if (label.isEmpty() || label.equals(lastLabel)) return;
        lastLabel = label;
        if (toast != null) toast.cancel();
        toast = Toast.makeText(context, label, Toast.LENGTH_SHORT);
        toast.show();
    }

    private Intent sceneGesture(String gesture, float palmX, float palmY) {
        Intent event = new Intent("cn.rokid.bridge.SCENE_GESTURE");
        event.setClassName("com.rokid.app.r5ef240ab9f64416fa0c9c69efd8e347e",
                "cn.rokid.clock.CrystalInteractionReceiver");
        event.putExtra("gesture", gesture);
        if ("start".equals(gesture)) event.putExtra("continuous", continuous);
        if (!Float.isNaN(palmX)) event.putExtra("palm_x", palmX);
        if (!Float.isNaN(palmY)) event.putExtra("palm_y", palmY);
        return event;
    }

    void stop() {
        if (active) {
            active = false;
            speaker.activeChanged(false);
        }
        if (sceneSession) {
            context.sendBroadcast(sceneGesture("stop", Float.NaN, Float.NaN));
            sceneSession = false;
            sceneAccepted = false;
            lastSceneGesture = "";
            lastSceneUpdate = 0;
        }
        ++session;
        consecutiveFrameErrors = 0;
        main.removeCallbacks(timeout);
        if (camera != null) {
            try {
                camera.setPreviewCallback(null);
                camera.stopPreview();
            } catch (RuntimeException ignored) {
            } finally {
                camera.release();
                camera = null;
            }
        }
        if (surface != null) {
            surface.release();
            surface = null;
        }
        if (toast != null) {
            toast.cancel();
            toast = null;
        }
        lastLabel = "";
    }

    void close() {
        stop();
        worker.shutdownNow();
    }
}
