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
import android.os.SystemClock;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

/** Short, explicitly requested camera sessions. Only one frame can be in flight. */
@SuppressWarnings("deprecation")
final class GestureCamera {
    interface Speaker {
        void speak(String text);
        void activeChanged(boolean active);
    }

    private final Context context;
    private final Speaker speaker;
    private final Handler main;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Runnable timeout = new Runnable() {
        @Override public void run() {
            stop();
            show("手势识别已结束");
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
    private volatile boolean active;

    boolean active() { return active; }

    GestureCamera(Context context, Handler main, Speaker speaker) {
        this.context = context;
        this.main = main;
        this.speaker = speaker;
    }

    void start(String base, String token, boolean continuous) {
        if (camera != null) return;
        final int current = ++session;
        this.continuous = continuous;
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
            sceneSession = true;
            context.sendOrderedBroadcast(sceneGesture("start", Float.NaN, Float.NaN), null,
                    new BroadcastReceiver() {
                        @Override public void onReceive(Context unused, Intent event) {
                            if (current == session) sceneAccepted = getResultCode() == Activity.RESULT_OK;
                        }
                    }, main, Activity.RESULT_CANCELED, null, null);
            startedAt = SystemClock.uptimeMillis();
            promptedForHand = false;
            confirmedHand = false;
            show("手势识别已开启，请把手放在镜头前");
            // Also watches for a camera that opens but never yields another frame.
            main.postDelayed(timeout, continuous ? 10000L : 15000L);
            nextFrame(current, base, token, size.width, size.height);
        } catch (Exception error) {
            stop();
            show("无法开启手势摄像头");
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
                                if (!response.has("gesture")) {
                                    stop();
                                    show(response.optString("error", "手势识别失败，请检查 Mac 主机"));
                                    return;
                                }
                                if (continuous) {
                                    main.removeCallbacks(timeout);
                                    main.postDelayed(timeout, 10000L);
                                }
                                handleResult(response);
                                main.postDelayed(new Runnable() {
                                    @Override public void run() {
                                        nextFrame(current, base, token, width, height);
                                    }
                                }, Math.max(0L, (sceneAccepted ? 67L : 100L)
                                        - (SystemClock.uptimeMillis() - frameStartedAt)));
                            }
                        });
                    }
                });
            }
        });
    }

    private void handleResult(JSONObject result) {
        show(result.optString("label"));
        String gesture = result.optString("gesture");
        float palmX = (float) result.optDouble("palm_x", Double.NaN);
        float palmY = (float) result.optDouble("palm_y", Double.NaN);
        long now = SystemClock.uptimeMillis();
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

    private static JSONObject classify(String base, String token, byte[] frame, int width, int height)
            throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        if (!new YuvImage(frame, ImageFormat.NV21, width, height, null)
                .compressToJpeg(new Rect(0, 0, width, height), 65, bytes)) {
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
            request.setFixedLengthStreamingMode(bytes.size());
            try (OutputStream output = request.getOutputStream()) {
                bytes.writeTo(output);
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
