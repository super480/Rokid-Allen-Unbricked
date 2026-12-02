package cn.rokid.bridge;

import java.util.HashSet;
import java.util.Set;

/**
 * Pure-Java device-side lifecycle & confirmation coordinator for the gesture
 * record-shelf browser.
 *
 * Isolates all stateful edge cases from Android framework classes so they can
 * be exhaustively verified on a desktop JVM:
 * - Exclusive gesture routing (never leaks to background crystal ball scene)
 * - Continuous center-offset velocity drive (aligned with CrystalTreeFace) + immediate stop-to-snap settling
 * - Closed_Fist short-hold confirmation & voice "就这首" sharing one idempotent pipeline
 * - Square-to-circle morph transition lifecycle (begin -> complete/crossfade or revert on error)
 * - Preserving browser session & focused track even when ordinary voice temporarily pauses camera
 * - Releasing browser-owned camera on exit vs restoring pre-existing "看我" session
 * - Enforcing "别看了" hard stop (never restores prior "看我" session)
 * - Dropping late/stale commands, frames, or HTTP responses by sessionId & generation
 */
public final class VinylSessionCoordinator {

    public static final class FocusedTrack {
        public final int index;
        public final String trackKey;
        public final String name;

        public FocusedTrack(int index, String trackKey, String name) {
            this.index = index;
            this.trackKey = trackKey == null ? "" : trackKey;
            this.name = name == null ? "" : name;
        }
    }

    public static final class ConfirmOutcome {
        public final boolean ok;
        public final boolean duplicate;
        public final boolean stale;
        public final boolean closeBrowser;
        public final String title;
        public final String hint;

        public ConfirmOutcome(boolean ok, boolean duplicate, boolean stale,
                              boolean closeBrowser, String title, String hint) {
            this.ok = ok;
            this.duplicate = duplicate;
            this.stale = stale;
            this.closeBrowser = closeBrowser;
            this.title = title == null ? "" : title;
            this.hint = hint == null ? "" : hint;
        }
    }

    public interface HostAdapter {
        /** Display or update the VinylBrowserView overlay. */
        void showBrowserOverlay(String sessionId, long generation);
        /** Hide and release the VinylBrowserView overlay immediately. */
        void hideBrowserOverlay();
        /** Continuous velocity drive (+ next, - prev, 0 stop & snap) aligned with CrystalTreeFace. */
        boolean setBrowserDriveVelocity(float tracksPerSec);
        /** Continuous palm-follow scrub (+ next, - prev). */
        boolean scrubBrowser(float deltaTracks);
        /** Immediately stop palm-follow and gently snap to nearest integer track. */
        boolean snapBrowserToNearest();
        /** Trigger a discrete relative flip (+1 next / -1 prev) on the overlay. */
        boolean stepBrowser(int delta);
        /** Update the cancellable Closed_Fist confirmation ring progress [0..1]. */
        void setHoldProgress(float progress);
        /** Show a transient status/error banner on the overlay (empty clears). */
        void setStatusBanner(String message);
        /** Whether the carousel animation/follow is currently running. */
        boolean isBrowserAnimating();
        /** Register a one-shot callback invoked when the shelf settles (or null to cancel). */
        void registerSettledCallback(Runnable callback);
        /** Return the currently focused track in the overlay, or null if empty. */
        FocusedTrack getFocusedTrack();

        /** Begin square -> circle morph transition for the confirmed track. */
        void beginConfirmMorph(FocusedTrack focused);
        /** Revert morph back to square shelf on playback failure or host timeout. */
        void cancelConfirmMorph();
        /** Finish morph & crossfade seamlessly into NowPlayingView, then remove overlay. */
        void completeConfirmMorphAndHide(FocusedTrack focused);

        /** Whether the gesture camera is currently active. */
        boolean isCameraActive();
        /** Whether an external "看我" background scene currently owns the active camera. */
        boolean hasExternalBackgroundScene();
        /** Attach foreground consumer to an already-active camera (pauses background scene). */
        void attachToActiveCamera();
        /** Start camera exclusively for the foreground browser. Returns false if camera busy/unavailable. */
        boolean startCameraForForeground();
        /** Detach foreground consumer; if resumeBackgroundScene is true, resume "看我" scene without stopping camera. */
        void detachCamera(boolean resumeBackgroundScene);
        /** Hard-stop and release the camera hardware. */
        void stopCamera();

        /** Sync browser open state to SpeechGate so factory TTS stays suppressed. */
        void setSpeechGateBrowserOpen(boolean open);
        /** Report current browser state/position to host (best-effort async). */
        void reportBrowserState(boolean active, String sessionId, long generation, int index, String trackKey);
        /**
         * Submit idempotent confirmation request to Host POST /api/music/browser/confirm.
         * Adapter invokes {@link VinylSessionCoordinator#onConfirmResult} when finished.
         */
        void submitConfirm(String sessionId, long generation, String trackKey,
                           String confirmId, String source);
    }

    private final VinylSwipeDetector detector;
    private final HostAdapter adapter;

    private boolean open = false;
    private String sessionId = "";
    private long generation = 0L;
    private boolean browserOwnedCamera = false;
    private boolean restoreExternalSceneOnExit = false;

    private boolean pendingSettleConfirm = false;
    private boolean confirmInFlight = false;
    private String activeConfirmId = "";
    private FocusedTrack confirmingTrack = null;
    private int fistConfirmCounter = 0;
    private int lastReportedIndex = -1;
    private final Set<String> handledConfirmIds = new HashSet<String>();

    public VinylSessionCoordinator(VinylSwipeDetector detector, HostAdapter adapter) {
        this.detector = detector;
        this.adapter = adapter;
    }

    public boolean isOpen() {
        return open;
    }

    public String getSessionId() {
        return sessionId;
    }

    public long getGeneration() {
        return generation;
    }

    public boolean isConfirmInFlight() {
        return confirmInFlight;
    }

    public boolean isPendingSettleConfirm() {
        return pendingSettleConfirm;
    }

    public boolean isBrowserOwnedCamera() {
        return browserOwnedCamera;
    }

    public boolean willRestoreExternalSceneOnExit() {
        return restoreExternalSceneOnExit;
    }

    /**
     * Open (or idempotently reuse) the foreground record-shelf browser.
     */
    public boolean onOpen(String nextSessionId, long nextGeneration, boolean startGesture) {
        String safeSid = nextSessionId == null ? "" : nextSessionId;
        if (safeSid.isEmpty()) return false;

        if (nextGeneration > 0L && nextGeneration < this.generation) {
            return false;
        }

        if (open && safeSid.equals(this.sessionId)) {
            if (nextGeneration > this.generation) {
                this.generation = nextGeneration;
            }
            if (startGesture && !adapter.isCameraActive()) {
                engageCameraForBrowser();
            }
            return false;
        }

        boolean wasOpen = this.open;
        this.open = true;
        this.sessionId = safeSid;
        this.generation = nextGeneration > 0L ? nextGeneration : (this.generation + 1L);
        this.pendingSettleConfirm = false;
        this.confirmInFlight = false;
        this.activeConfirmId = "";
        this.confirmingTrack = null;
        this.lastReportedIndex = -1;
        this.handledConfirmIds.clear();
        adapter.registerSettledCallback(null);

        detector.onSessionChanged(this.sessionId);
        adapter.showBrowserOverlay(this.sessionId, this.generation);
        adapter.setHoldProgress(0f);
        adapter.setStatusBanner("");
        adapter.setSpeechGateBrowserOpen(true);

        if (startGesture && !wasOpen) {
            engageCameraForBrowser();
        } else if (startGesture && !adapter.isCameraActive()) {
            engageCameraForBrowser();
        }

        FocusedTrack focused = adapter.getFocusedTrack();
        lastReportedIndex = focused != null ? focused.index : -1;
        adapter.reportBrowserState(true, this.sessionId, this.generation,
                lastReportedIndex,
                focused != null ? focused.trackKey : "");
        return true;
    }

    private void engageCameraForBrowser() {
        if (adapter.isCameraActive()) {
            if (!browserOwnedCamera && adapter.hasExternalBackgroundScene()) {
                restoreExternalSceneOnExit = true;
                browserOwnedCamera = false;
            }
            adapter.attachToActiveCamera();
            return;
        }
        restoreExternalSceneOnExit = false;
        boolean started = adapter.startCameraForForeground();
        browserOwnedCamera = started;
        if (!started) {
            adapter.setStatusBanner("摄像头暂不可用，可说「就这首」或「退出选歌」");
        }
    }

    /**
     * Handle one recognized gesture frame from GestureCamera.
     * Returns true when consumed exclusively by the active foreground browser.
     */
    public boolean onGestureFrame(String gesture, float palmX, float palmY, long nowMs) {
        if (!open) return false;

        if (confirmInFlight) {
            adapter.setHoldProgress(0f);
            return true;
        }

        VinylSwipeDetector.Result result = detector.onFrame(gesture, palmX, palmY, nowMs);

        if (result.driving) {
            if (pendingSettleConfirm) {
                pendingSettleConfirm = false;
                adapter.registerSettledCallback(null);
            }
            adapter.setHoldProgress(0f);
            adapter.setStatusBanner("");
            adapter.setBrowserDriveVelocity(result.targetVelocity);
            reportFocusIfChanged();
            return true;
        }

        if (result.snapNow) {
            adapter.snapBrowserToNearest();
            reportFocusIfChanged();
        }

        if (pendingSettleConfirm) {
            adapter.setHoldProgress(0f);
            return true;
        }

        adapter.setHoldProgress(result.holdProgress);
        if (result.holdConfirmed) {
            fistConfirmCounter++;
            String cid = "fist_" + sessionId + "_" + fistConfirmCounter;
            requestConfirm(sessionId, generation, cid, "fist_hold");
        }
        return true;
    }

    private void reportFocusIfChanged() {
        FocusedTrack focused = adapter.getFocusedTrack();
        if (focused == null) return;
        if (focused.index != lastReportedIndex) {
            lastReportedIndex = focused.index;
            adapter.reportBrowserState(true, sessionId, generation,
                    focused.index, focused.trackKey);
        }
    }

    /**
     * Camera stopped unexpectedly (camera busy, host offline/timeout, or ordinary voice
     * temporarily pausing gesture recognition).
     */
    public void onCameraStopped(String reason) {
        if (!open) return;
        boolean wasDriving = detector.isDriving();
        detector.reset();
        if (wasDriving) {
            adapter.snapBrowserToNearest();
        }
        adapter.setHoldProgress(0f);
        browserOwnedCamera = false;
        if ("camera_unavailable".equals(reason)) {
            adapter.setStatusBanner("摄像头暂不可用，可说「就这首」或「退出选歌」");
        } else if ("timeout".equals(reason)) {
            adapter.setStatusBanner("手势识别已暂停，可说「就这首」或「退出选歌」");
        } else if (reason != null && !reason.isEmpty()) {
            adapter.setStatusBanner("手势暂不可用，可说「就这首」或「退出选歌」");
        }
    }

    /**
     * Voice ("就这首") or Closed_Fist confirmation entry point.
     * Waits for any in-flight snap/flip animation to settle, starts the square -> circle
     * morph transition immediately, and submits an idempotent confirm request to Host.
     */
    public boolean requestConfirm(String targetSessionId, long targetGeneration,
                                  String confirmId, final String source) {
        if (!open) return false;
        if (!matchesActive(targetSessionId, targetGeneration)) return false;

        final String cid = (confirmId == null || confirmId.isEmpty())
                ? (source + "_" + sessionId + "_" + (++fistConfirmCounter))
                : confirmId;

        if (handledConfirmIds.contains(cid) || confirmInFlight || pendingSettleConfirm) {
            return false;
        }

        // If the hand was still driving continuous scroll when voice arrived, stop and snap now.
        if (detector.isDriving()) {
            detector.reset();
            adapter.snapBrowserToNearest();
        }

        final String snapSession = this.sessionId;
        final long snapGen = this.generation;
        final Runnable dispatch = new Runnable() {
            @Override
            public void run() {
                pendingSettleConfirm = false;
                if (!open || !snapSession.equals(sessionId) || snapGen != generation) {
                    return;
                }
                if (confirmInFlight || handledConfirmIds.contains(cid)) {
                    return;
                }
                FocusedTrack focused = adapter.getFocusedTrack();
                if (focused == null || focused.trackKey.isEmpty()) {
                    adapter.setStatusBanner("暂无可播放曲目");
                    adapter.setHoldProgress(0f);
                    return;
                }
                confirmInFlight = true;
                activeConfirmId = cid;
                confirmingTrack = focused;
                handledConfirmIds.add(cid);
                adapter.setHoldProgress(0f);
                adapter.setStatusBanner("");
                adapter.beginConfirmMorph(focused);
                adapter.submitConfirm(snapSession, snapGen, focused.trackKey, cid, source);
            }
        };

        if (adapter.isBrowserAnimating()) {
            pendingSettleConfirm = true;
            adapter.setStatusBanner("等待封面落稳…");
            adapter.registerSettledCallback(dispatch);
        } else {
            dispatch.run();
        }
        return true;
    }

    /**
     * Handle asynchronous Host response from POST /api/music/browser/confirm.
     * Drops late responses belonging to closed or older sessions.
     */
    public void onConfirmResult(String respSessionId, long respGeneration,
                                String confirmId, ConfirmOutcome outcome) {
        if (!open || !matchesActive(respSessionId, respGeneration)) {
            return;
        }
        if (confirmId != null && !confirmId.isEmpty()
                && !activeConfirmId.isEmpty()
                && !confirmId.equals(activeConfirmId)) {
            return;
        }

        FocusedTrack confirmed = confirmingTrack != null
                ? confirmingTrack
                : adapter.getFocusedTrack();
        confirmInFlight = false;
        activeConfirmId = "";
        confirmingTrack = null;

        if (outcome == null) {
            handledConfirmIds.remove(confirmId);
            detector.reset();
            adapter.cancelConfirmMorph();
            adapter.setHoldProgress(0f);
            adapter.setStatusBanner("主机连接超时，已保留当前位置");
            return;
        }
        if (outcome.stale) {
            adapter.cancelConfirmMorph();
            return;
        }
        if (outcome.ok && outcome.closeBrowser) {
            // Once a track is confirmed and playback starts, ALWAYS stop and release
            // the camera regardless of whether the user entered via "打开手势选歌" or "看我".
            closeInternal(false, "confirmed", false, true, confirmed);
            return;
        }
        if (!outcome.ok) {
            handledConfirmIds.remove(confirmId);
            detector.reset();
            adapter.cancelConfirmMorph();
            adapter.setHoldProgress(0f);
            String msg = !outcome.hint.isEmpty() ? outcome.hint : "播放失败，换一首试试";
            adapter.setStatusBanner(msg);
        }
    }

    /**
     * Close the browser normally (voice "退出选歌", API close, or confirmed playback).
     */
    public boolean onClose(String targetSessionId, long targetGeneration, boolean restoreScene) {
        if (!open) return false;
        if (!matchesActive(targetSessionId, targetGeneration)) return false;
        closeInternal(restoreScene, "close", true, false, null);
        return true;
    }

    /**
     * "别看了" / "停止看我": closes the browser if open and ALWAYS hard-stops camera.
     */
    public void onGestureStopCommand() {
        restoreExternalSceneOnExit = false;
        if (open) {
            closeInternal(false, "gesture_stop", true, false, null);
        } else {
            adapter.detachCamera(false);
            if (adapter.isCameraActive()) {
                adapter.stopCamera();
            }
        }
    }

    /** Screen off / backgrounded / service teardown: exit cleanly and release owned camera. */
    public void onBackgrounded() {
        if (!open) return;
        closeInternal(true, "background", true, false, null);
    }

    private void closeInternal(boolean allowRestoreScene, String reason,
                               boolean reportState, boolean finishWithMorph,
                               FocusedTrack confirmedTrack) {
        String closingSid = this.sessionId;
        long closingGen = this.generation;
        boolean shouldStopCamera = this.browserOwnedCamera || !allowRestoreScene;
        boolean shouldRestoreExternal = allowRestoreScene && this.restoreExternalSceneOnExit;

        this.open = false;
        this.pendingSettleConfirm = false;
        this.confirmInFlight = false;
        this.activeConfirmId = "";
        this.confirmingTrack = null;
        this.browserOwnedCamera = false;
        this.restoreExternalSceneOnExit = false;

        adapter.registerSettledCallback(null);
        detector.reset();
        adapter.setHoldProgress(0f);
        adapter.setSpeechGateBrowserOpen(false);

        if (finishWithMorph) {
            adapter.completeConfirmMorphAndHide(confirmedTrack);
        } else {
            adapter.hideBrowserOverlay();
        }

        if (shouldStopCamera) {
            adapter.detachCamera(false);
            if (adapter.isCameraActive()) {
                adapter.stopCamera();
            }
        } else if (shouldRestoreExternal) {
            adapter.detachCamera(true);
        } else {
            adapter.detachCamera(false);
        }

        if (reportState) {
            adapter.reportBrowserState(false, closingSid, closingGen, -1, "");
        }
    }

    private boolean matchesActive(String targetSessionId, long targetGeneration) {
        if (targetSessionId != null && !targetSessionId.isEmpty()
                && !targetSessionId.equals(this.sessionId)) {
            return false;
        }
        if (targetGeneration > 0L && this.generation > 0L
                && targetGeneration != this.generation) {
            return false;
        }
        return true;
    }
}
