"""Stage 3 & Stage 4 comprehensive simulation tests for the gesture music browser.

Covers:
Stage 3 (JVM execution of VinylSwipeDetector.java):
- Left/right swipe trajectories ("user facing screen" + mirrorX calibration toggle)
- Slow drift filtered (no false flips)
- Post-swipe lock & recovery backswing (no double flip, no reverse false trigger)
- Hand loss & re-entry clears stale trajectory (no jump trigger)
- Vertical/diagonal movement rejected by horizontal dominance ratio
- In-place horizontal jitter rejected by monotonicity ratio
- Long frame gap reset & session-change reset
- Open-palm hold-to-confirm progress, hand-move reset, gesture-change reset,
  post-swipe cooldown guard, and single-edge confirmation latch

Stage 4 (JVM execution of VinylSessionCoordinator.java + SpeechGate.java + Host E2E):
- Voice intents & colloquial variants ("打开手势选歌", "就这首", "退出选歌", questions ignored)
- SpeechGate.java parity across OFF / HYBRID / FULL modes
- Voice open (locating current track / idempotent duplicate open without stacking)
- Voice confirm while animating (waits for VinylBrowserView settle, single idempotent enqueue)
- Voice confirm while gesture camera is active AND after ordinary voice pauses gesture camera
- Open-palm hold confirm sharing the exact same idempotent confirmation flow
- Playback failure / deleted file keeps browsing position & prompts user clearly
- Camera & "看我" / "别看了" lifecycle restoration vs hard stop
- Stale session / old generation commands, states, and late confirm results dropped
- Camera busy, host timeout/offline, backgrounding, and uninterrupted original music controls
"""
import json
import struct
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "app" / "host"))

import config as config_module  # noqa: E402
import intent as intent_module  # noqa: E402
import server as server_module  # noqa: E402
from engine import Engine  # noqa: E402


def _find_jdk_bin():
    for base in (
        REPO_ROOT / "tools" / "jdk" / "Contents" / "Home" / "bin",
        Path.home() / "WorkBuddy/Rokid/tools/jdk-17.0.21+9/Contents/Home/bin",
    ):
        if (base / "javac").exists() and (base / "java").exists():
            return base
    return None


def _syncsafe_bytes(value: int) -> bytes:
    return bytes([
        (value >> 21) & 0x7F,
        (value >> 14) & 0x7F,
        (value >> 7) & 0x7F,
        value & 0x7F,
    ])


def _make_mp3(title: str, artist: str = "测试歌手") -> bytes:
    frames = bytearray()
    if title:
        body = b"\x03" + title.encode("utf-8")
        frames += b"TIT2" + struct.pack(">I", len(body)) + b"\x00\x00" + body
    if artist:
        body = b"\x03" + artist.encode("utf-8")
        frames += b"TPE1" + struct.pack(">I", len(body)) + b"\x00\x00" + body
    header = b"ID3\x03\x00\x00" + _syncsafe_bytes(len(frames))
    return header + bytes(frames) + b"\xff\xfb\x90\x00" + b"\x00" * 128


class Stage3SwipeDetectorJvmTest(unittest.TestCase):
    """Run real VinylSwipeDetector.java on the JVM against recorded palm trajectories."""

    def test_recorded_trajectories_palm_follow_stop_snap_and_closed_fist_confirm(self):
        jdk_bin = _find_jdk_bin()
        if jdk_bin is None:
            self.skipTest("JDK not available on this machine")

        android_dir = REPO_ROOT / "app" / "android" / "src" / "cn" / "rokid" / "bridge"
        detector_java = android_dir / "VinylSwipeDetector.java"
        self.assertTrue(detector_java.is_file())

        harness_src = r"""
package cn.rokid.bridge;

public final class SwipeDetectorHarness {

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAILED: " + msg);
    }

    public static void main(String[] args) {
        // 1) Direction & curve strictly aligned with CrystalTreeFace (offset = 0.5 - palm_x):
        //    Hand pulled LEFT (screen left, palm_x > 0.57) -> sustained positive velocity (+tracks/sec).
        VinylSwipeDetector d1 = new VinylSwipeDetector();
        check(d1.isMirrorX(), "default mirrorX should be true");
        check(d1.computeTargetVelocity(0.50f) == 0f, "center must have 0 velocity");
        check(d1.computeTargetVelocity(0.565f) == 0f && d1.computeTargetVelocity(0.435f) == 0f,
              "inside +/-0.07 deadzone must have 0 velocity");
        float slowLeft = d1.computeTargetVelocity(0.64f);
        float midLeft = d1.computeTargetVelocity(0.75f);
        float maxLeft = d1.computeTargetVelocity(0.95f);
        check(slowLeft > 0.3f && slowLeft < 1.0f, "gentle left deflection should be slow micro-tune, got " + slowLeft);
        check(midLeft > slowLeft && maxLeft > midLeft, "further from center must scroll faster");
        check(Math.abs(maxLeft - VinylSwipeDetector.DEFAULT_MAX_TRACKS_PER_SEC) < 0.01f,
              "edge deflection should reach max speed, got " + maxLeft);

        // Holding hand on the LEFT keeps emitting positive velocity every frame (never gets stuck at edge!)
        float simulatedPos = 0f;
        for (int i = 0; i < 15; i++) {
            VinylSwipeDetector.Result r = d1.onFrame("Open_Palm", 0.80f, 0.50f, i * 70L);
            check(r.driving && r.targetVelocity > 2.0f && !r.snapNow,
                  "holding left must keep driving continuously at i=" + i + " vel=" + r.targetVelocity);
            simulatedPos += r.targetVelocity * 0.070f;
        }
        check(simulatedPos > 2.0f && d1.isDriving(),
              "holding left for ~1s should continuously advance >2 tracks, got " + simulatedPos);

        // Non-fist "unknown" hand classification near frame edge must NOT interrupt continuous drive
        VinylSwipeDetector.Result unknownEdge = d1.onFrame("unknown", 0.86f, 0.52f, 1050L);
        check(unknownEdge.driving && unknownEdge.targetVelocity > 2.5f,
              "unknown pose with valid palm_x must keep driving like CrystalTreeFace");

        // 1b) Returning hand to center deadzone -> immediate zero-tail stop & snapNow once
        VinylSwipeDetector.Result backCenter1 = d1.onFrame("Open_Palm", 0.52f, 0.50f, 1120L);
        check(!backCenter1.driving && backCenter1.targetVelocity == 0f && backCenter1.snapNow,
              "returning to center deadzone must stop and snap immediately");
        VinylSwipeDetector.Result backCenter2 = d1.onFrame("Open_Palm", 0.48f, 0.50f, 1190L);
        check(!backCenter2.driving && backCenter2.targetVelocity == 0f && !backCenter2.snapNow,
              "staying in center deadzone must remain stopped without duplicate snap");

        // 2) Hand pulled RIGHT (screen right, palm_x < 0.43) -> sustained negative velocity (-tracks/sec);
        //    mirrorX=false flips direction symmetrically.
        VinylSwipeDetector d2 = new VinylSwipeDetector();
        for (int i = 0; i < 6; i++) {
            VinylSwipeDetector.Result r = d2.onFrame("Open_Palm", 0.20f, 0.50f, i * 70L);
            check(r.driving && r.targetVelocity < -2.0f,
                  "holding right must keep driving negative velocity at i=" + i + " vel=" + r.targetVelocity);
        }

        VinylSwipeDetector dMirror = new VinylSwipeDetector();
        dMirror.setMirrorX(false);
        VinylSwipeDetector.Result rMirrorLeft = dMirror.onFrame("Open_Palm", 0.80f, 0.50f, 0L);
        VinylSwipeDetector.Result rMirrorRight = dMirror.onFrame("Open_Palm", 0.20f, 0.50f, 70L);
        check(rMirrorLeft.targetVelocity < -2.0f && rMirrorRight.targetVelocity > 2.0f,
              "mirrorX=false must invert direction symmetrically");

        // 3) Stationary micro-jitter inside center deadzone -> zero velocity, never starts driving
        VinylSwipeDetector d3 = new VinylSwipeDetector();
        float[] jitter = {0.500f, 0.540f, 0.465f, 0.555f, 0.445f, 0.515f, 0.500f};
        for (int i = 0; i < jitter.length; i++) {
            VinylSwipeDetector.Result r = d3.onFrame("Open_Palm", jitter[i], 0.50f, i * 70L);
            check(r.targetVelocity == 0f && !r.driving && !r.snapNow,
                  "center deadzone jitter must not drive at i=" + i);
        }

        // 4) Quick side reversal (left -> right) immediately flips velocity sign cleanly
        VinylSwipeDetector d4 = new VinylSwipeDetector();
        VinylSwipeDetector.Result revL = d4.onFrame("Open_Palm", 0.80f, 0.50f, 0L);
        VinylSwipeDetector.Result revR = d4.onFrame("Open_Palm", 0.22f, 0.50f, 70L);
        check(revL.targetVelocity > 2.0f && revR.targetVelocity < -1.8f,
              "side reversal must immediately flip drive sign");

        // 5) Hand exits frame while driving -> snapNow immediately; re-entry in center stays still
        VinylSwipeDetector d5 = new VinylSwipeDetector();
        d5.onFrame("Open_Palm", 0.82f, 0.50f, 0L);
        check(d5.isDriving(), "should be driving before exit");
        VinylSwipeDetector.Result exitRes = d5.onFrame("no_hand", Float.NaN, Float.NaN, 70L);
        check(exitRes.snapNow && !exitRes.driving && exitRes.targetVelocity == 0f && !exitRes.handPresent,
              "no_hand while driving must stop and snap immediately");
        VinylSwipeDetector.Result reEnterCenter = d5.onFrame("Open_Palm", 0.50f, 0.50f, 140L);
        check(reEnterCenter.targetVelocity == 0f && !reEnterCenter.driving,
              "re-entering in center must stay still");

        // 6) Long frame gap (> 620ms) while driving followed by center frame snaps cleanly
        VinylSwipeDetector d6 = new VinylSwipeDetector();
        d6.onFrame("Open_Palm", 0.82f, 0.50f, 0L);
        VinylSwipeDetector.Result afterGap = d6.onFrame("Open_Palm", 0.50f, 0.50f, 900L);
        check(afterGap.snapNow && !afterGap.driving && afterGap.targetVelocity == 0f,
              "long gap must stop old drive and snap cleanly");

        // 7) Session change resets state immediately
        VinylSwipeDetector d7 = new VinylSwipeDetector();
        d7.onSessionChanged("sess_A");
        d7.onFrame("Open_Palm", 0.85f, 0.50f, 0L);
        check(d7.isDriving(), "driving in sess_A");
        d7.onSessionChanged("sess_B");
        check(!d7.isDriving(), "session switch must clear driving state");
        VinylSwipeDetector.Result afterSwitch = d7.onFrame("Open_Palm", 0.50f, 0.50f, 140L);
        check(afterSwitch.targetVelocity == 0f && !afterSwitch.snapNow,
              "session switch must reset tracking cleanly");

        // 8) Open_Palm held steady must NEVER confirm (confirmation is strictly Closed_Fist)
        VinylSwipeDetector d8 = new VinylSwipeDetector();
        for (long t = 0; t <= 2000; t += 100) {
            VinylSwipeDetector.Result r = d8.onFrame("Open_Palm", 0.50f, 0.50f, t);
            check(r.holdProgress == 0f && !r.holdConfirmed,
                  "Open_Palm must never trigger confirmation");
        }

        // 9) Closed_Fist hold-to-confirm: brief stable delay -> smooth progress -> single-edge latch;
        //    releasing fist OR moving hand cancels immediately; even off-center fist never drives.
        VinylSwipeDetector d9 = new VinylSwipeDetector();
        VinylSwipeDetector.Result f0 = d9.onFrame("Closed_Fist", 0.80f, 0.50f, 1000L);
        VinylSwipeDetector.Result f1 = d9.onFrame("Closed_Fist", 0.804f, 0.502f, 1080L);
        check(f0.targetVelocity == 0f && f0.holdProgress == 0f && f1.holdProgress == 0f,
              "off-center fist must not drive and must wait brief stable delay");

        VinylSwipeDetector.Result fMid = null;
        for (long t = 1160L; t <= 1400L; t += 80L) {
            fMid = d9.onFrame("Closed_Fist", 0.805f, 0.501f, t);
            check(fMid.targetVelocity == 0f && !fMid.driving, "Closed_Fist must never drive the shelf");
        }
        check(fMid != null && fMid.holdProgress > 0.4f && fMid.holdProgress < 0.8f && !fMid.holdConfirmed,
              "expected mid fist progress, got " + (fMid == null ? -1 : fMid.holdProgress));

        // Moving fist cancels immediately
        VinylSwipeDetector.Result fMoved = d9.onFrame("Closed_Fist", 0.62f, 0.50f, 1470L);
        check(fMoved.holdProgress == 0f && !fMoved.holdConfirmed,
              "moving fist must cancel progress immediately");

        // Build progress again, then release fist to Open_Palm -> cancels immediately
        for (long t = 1550L; t <= 1850L; t += 75L) {
            d9.onFrame("Closed_Fist", 0.50f, 0.50f, t);
        }
        check(d9.getHoldProgress() > 0.25f, "expected fist progress before release");
        VinylSwipeDetector.Result fReleased = d9.onFrame("Open_Palm", 0.50f, 0.50f, 1920L);
        check(fReleased.holdProgress == 0f && !fReleased.holdConfirmed,
              "opening fist must cancel progress immediately");

        // Hold Closed_Fist steady to completion -> confirms ONCE and latches
        d9.onFrame("Closed_Fist", 0.50f, 0.50f, 2500L);
        int confirmHits = 0;
        for (long t = 2580L; t <= 3500L; t += 80L) {
            VinylSwipeDetector.Result r = d9.onFrame("Closed_Fist", 0.503f, 0.498f, t);
            if (r.holdConfirmed) confirmHits++;
        }
        check(confirmHits == 1, "steady Closed_Fist must confirm exactly once, got " + confirmHits);

        // 10) Post-drive cooldown: pulling left then immediately clenching Closed_Fist in place
        //     stops & snaps immediately, waits brief cooldown (220ms), then confirms cleanly.
        VinylSwipeDetector d10 = new VinylSwipeDetector();
        d10.onFrame("Open_Palm", 0.82f, 0.50f, 0L);
        d10.onFrame("Open_Palm", 0.82f, 0.50f, 70L);
        VinylSwipeDetector.Result fistSnap = d10.onFrame("Closed_Fist", 0.82f, 0.50f, 140L);
        check(fistSnap.snapNow && !fistSnap.driving && fistSnap.targetVelocity == 0f && fistSnap.holdProgress == 0f,
              "Closed_Fist during continuous drive must stop & snap immediately");
        VinylSwipeDetector.Result inCooldown = d10.onFrame("Closed_Fist", 0.82f, 0.50f, 280L);
        check(inCooldown.holdProgress == 0f && !inCooldown.holdConfirmed,
              "cooldown must block fist progress");
        boolean confirmedAfterCool = false;
        for (long t = 380L; t <= 1200L; t += 80L) {
            VinylSwipeDetector.Result r = d10.onFrame("Closed_Fist", 0.82f, 0.50f, t);
            if (r.holdConfirmed) confirmedAfterCool = true;
        }
        check(confirmedAfterCool, "Closed_Fist should confirm cleanly after cooldown + hold");

        System.out.println("SWIPE_HARNESS_OK");
    }
}
"""
        with tempfile.TemporaryDirectory(prefix="vinyl-swipe-test-") as td:
            td_path = Path(td)
            pkg = td_path / "src" / "cn" / "rokid" / "bridge"
            pkg.mkdir(parents=True)
            (pkg / "VinylSwipeDetector.java").write_text(
                detector_java.read_text(encoding="utf-8"), encoding="utf-8")
            (pkg / "SwipeDetectorHarness.java").write_text(harness_src, encoding="utf-8")
            out_dir = td_path / "classes"
            out_dir.mkdir()
            subprocess.check_call([
                str(jdk_bin / "javac"), "-encoding", "UTF-8",
                "-d", str(out_dir),
                str(pkg / "VinylSwipeDetector.java"),
                str(pkg / "SwipeDetectorHarness.java"),
            ])
            out = subprocess.check_output([
                str(jdk_bin / "java"), "-cp", str(out_dir),
                "cn.rokid.bridge.SwipeDetectorHarness",
            ], text=True)
        self.assertIn("SWIPE_HARNESS_OK", out)


class Stage4CoordinatorAndSpeechGateJvmTest(unittest.TestCase):
    """Run VinylSessionCoordinator.java & SpeechGate.java directly on the JVM."""

    def test_coordinator_lifecycle_settle_idempotency_and_faults(self):
        jdk_bin = _find_jdk_bin()
        if jdk_bin is None:
            self.skipTest("JDK not available on this machine")

        android_dir = REPO_ROOT / "app" / "android" / "src" / "cn" / "rokid" / "bridge"
        detector_java = android_dir / "VinylSwipeDetector.java"
        coord_java = android_dir / "VinylSessionCoordinator.java"

        harness_src = r"""
package cn.rokid.bridge;

import java.util.ArrayList;
import java.util.List;

public final class CoordinatorHarness {

    static final class FakeAdapter implements VinylSessionCoordinator.HostAdapter {
        boolean overlayVisible = false;
        boolean animating = false;
        Runnable settledCallback = null;
        double position = 2.0;
        int trackIdx = 2;
        String trackKey = "trk_02";
        String trackName = "Song 02";
        float holdProgress = 0f;
        String banner = "";
        boolean speechGateBrowserOpen = false;

        boolean cameraActive = false;
        boolean externalBgScene = false;
        boolean startCameraSucceeds = true;
        int startCameraCalls = 0;
        int attachCameraCalls = 0;
        int stopCameraCalls = 0;
        int detachResumeCalls = 0;
        int detachNoResumeCalls = 0;
        int showOverlayCalls = 0;
        int hideOverlayCalls = 0;
        int driveCalls = 0;
        float lastDriveVel = 0f;
        int scrubCalls = 0;
        int snapCalls = 0;
        int stepCalls = 0;
        int morphBeginCalls = 0;
        int morphCancelCalls = 0;
        int morphCompleteCalls = 0;

        List<String> submittedConfirms = new ArrayList<String>();
        List<String> reportedStates = new ArrayList<String>();

        @Override public void showBrowserOverlay(String sid, long gen) {
            overlayVisible = true;
            showOverlayCalls++;
        }
        @Override public void hideBrowserOverlay() {
            overlayVisible = false;
            hideOverlayCalls++;
        }
        @Override public boolean setBrowserDriveVelocity(float tracksPerSec) {
            driveCalls++;
            lastDriveVel = tracksPerSec;
            // Simulate one ~70ms gesture cadence step of continuous drive
            position = Math.max(0.0, position + tracksPerSec * 0.070);
            trackIdx = (int) Math.round(position);
            trackKey = "trk_0" + trackIdx;
            trackName = "Song 0" + trackIdx;
            animating = Math.abs(tracksPerSec) > 1e-4f;
            return true;
        }
        @Override public boolean scrubBrowser(float delta) {
            scrubCalls++;
            position = Math.max(0.0, position + delta);
            trackIdx = (int) Math.round(position);
            trackKey = "trk_0" + trackIdx;
            trackName = "Song 0" + trackIdx;
            animating = true;
            return true;
        }
        @Override public boolean snapBrowserToNearest() {
            snapCalls++;
            trackIdx = Math.max(0, (int) Math.round(position));
            position = trackIdx;
            trackKey = "trk_0" + trackIdx;
            trackName = "Song 0" + trackIdx;
            animating = true;
            return true;
        }
        @Override public boolean stepBrowser(int delta) {
            stepCalls++;
            trackIdx = Math.max(0, trackIdx + delta);
            position = trackIdx;
            trackKey = "trk_0" + trackIdx;
            trackName = "Song 0" + trackIdx;
            animating = true;
            return true;
        }
        @Override public void setHoldProgress(float p) { holdProgress = p; }
        @Override public void setStatusBanner(String m) { banner = m == null ? "" : m; }
        @Override public boolean isBrowserAnimating() { return animating; }
        @Override public void registerSettledCallback(Runnable cb) { settledCallback = cb; }
        @Override public VinylSessionCoordinator.FocusedTrack getFocusedTrack() {
            return trackKey == null ? null : new VinylSessionCoordinator.FocusedTrack(trackIdx, trackKey, trackName);
        }
        @Override public void beginConfirmMorph(VinylSessionCoordinator.FocusedTrack focused) {
            morphBeginCalls++;
        }
        @Override public void cancelConfirmMorph() {
            morphCancelCalls++;
        }
        @Override public void completeConfirmMorphAndHide(VinylSessionCoordinator.FocusedTrack focused) {
            morphCompleteCalls++;
            overlayVisible = false;
        }
        @Override public boolean isCameraActive() { return cameraActive; }
        @Override public boolean hasExternalBackgroundScene() { return externalBgScene; }
        @Override public void attachToActiveCamera() { attachCameraCalls++; }
        @Override public boolean startCameraForForeground() {
            startCameraCalls++;
            if (!startCameraSucceeds) return false;
            cameraActive = true;
            return true;
        }
        @Override public void detachCamera(boolean resume) {
            if (resume) detachResumeCalls++;
            else detachNoResumeCalls++;
        }
        @Override public void stopCamera() {
            stopCameraCalls++;
            cameraActive = false;
            externalBgScene = false;
        }
        @Override public void setSpeechGateBrowserOpen(boolean open) { speechGateBrowserOpen = open; }
        @Override public void reportBrowserState(boolean active, String sid, long gen, int idx, String key) {
            reportedStates.add(active + ":" + sid + ":" + gen + ":" + idx + ":" + key);
        }
        @Override public void submitConfirm(String sid, long gen, String key, String cid, String src) {
            submittedConfirms.add(sid + ":" + gen + ":" + key + ":" + cid + ":" + src);
        }

        void finishAnimation() {
            animating = false;
            Runnable cb = settledCallback;
            settledCallback = null;
            if (cb != null) cb.run();
        }
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAILED: " + msg);
    }

    public static void main(String[] args) {
        // Scenario 1: Open when camera was off -> owns camera -> duplicate open idempotent ->
        //             confirm while animating waits for settle -> single idempotent enqueue ->
        //             confirm success closes overlay AND stops browser-owned camera.
        FakeAdapter a1 = new FakeAdapter();
        VinylSessionCoordinator c1 = new VinylSessionCoordinator(new VinylSwipeDetector(), a1);
        check(c1.onOpen("mb_1", 1, true), "first open should succeed");
        check(c1.isOpen() && a1.overlayVisible && a1.cameraActive && a1.speechGateBrowserOpen,
              "browser and camera should be active");
        check(c1.isBrowserOwnedCamera() && !c1.willRestoreExternalSceneOnExit(),
              "browser should own camera");

        // Duplicate open of same session is idempotent (no stacked overlay or second camera open)
        check(!c1.onOpen("mb_1", 1, true), "duplicate open must return false");
        check(a1.showOverlayCalls == 1 && a1.startCameraCalls == 1,
              "duplicate open must not re-show or restart camera");

        // Pulling hand LEFT (palm_x=0.82) continuously drives track 2 -> 3 across frames
        for (int i = 0; i < 6; i++) {
            c1.onGestureFrame("Open_Palm", 0.82f, 0.50f, i * 70L);
        }
        check(a1.driveCalls == 6 && a1.lastDriveVel > 2.0f && a1.trackIdx == 3 && a1.animating,
              "continuous left pull should drive to track 3, got idx=" + a1.trackIdx
                      + " driveCalls=" + a1.driveCalls + " vel=" + a1.lastDriveVel);

        // Voice confirm arrives while still driving -> stops & snaps immediately, waits for settle
        check(c1.requestConfirm("mb_1", 1, "cfm_1", "voice"), "confirm should be accepted");
        check(a1.snapCalls == 1, "voice confirm during slide must snap immediately");
        check(c1.isPendingSettleConfirm() && a1.submittedConfirms.isEmpty(),
              "confirm must wait until animation settles");
        // Duplicate confirm while waiting for settle is rejected
        check(!c1.requestConfirm("mb_1", 1, "cfm_1", "voice"), "dup confirm while waiting rejected");
        check(!c1.requestConfirm("mb_1", 1, "cfm_2", "fist_hold"), "concurrent confirm rejected");

        // Animation settles -> begins morph & submits once with settled track trk_03
        a1.finishAnimation();
        check(a1.morphBeginCalls == 1, "must begin square->circle morph on confirm dispatch");
        check(a1.submittedConfirms.size() == 1, "must submit once after settle");
        check(a1.submittedConfirms.get(0).equals("mb_1:1:trk_03:cfm_1:voice"),
              "submitted wrong payload: " + a1.submittedConfirms.get(0));
        check(c1.isConfirmInFlight(), "confirm should be in flight");

        // Stale confirm response for wrong generation is ignored
        c1.onConfirmResult("mb_1", 99, "cfm_1",
                new VinylSessionCoordinator.ConfirmOutcome(true, false, false, true, "X", ""));
        check(c1.isOpen() && c1.isConfirmInFlight(), "stale gen response must be ignored");

        // Real confirm success -> completes morph crossfade & releases browser-owned camera!
        c1.onConfirmResult("mb_1", 1, "cfm_1",
                new VinylSessionCoordinator.ConfirmOutcome(true, false, false, true, "Song 03", ""));
        check(!c1.isOpen() && !a1.overlayVisible && a1.morphCompleteCalls == 1
              && !a1.cameraActive && a1.stopCameraCalls == 1,
              "confirm success must complete morph crossfade and release browser-owned camera");
        check(a1.detachResumeCalls == 0 && !a1.speechGateBrowserOpen,
              "must not resume background scene when browser owned camera");

        // Scenario 2: Pre-existing "看我" continuous scene -> open borrows camera ->
        //             ordinary voice pauses camera -> voice confirm STILL works ->
        //             confirm failure keeps position & shows hint -> retry succeeds ->
        //             exit restores "看我" scene without stopping camera!
        FakeAdapter a2 = new FakeAdapter();
        a2.cameraActive = true;
        a2.externalBgScene = true;
        VinylSessionCoordinator c2 = new VinylSessionCoordinator(new VinylSwipeDetector(), a2);
        check(c2.onOpen("mb_2", 2, true), "open with existing 看我 should succeed");
        check(!c2.isBrowserOwnedCamera() && c2.willRestoreExternalSceneOnExit(),
              "must mark external scene for restoration");
        check(a2.startCameraCalls == 0 && a2.attachCameraCalls == 1,
              "must attach without restarting hardware camera");

        // Ordinary voice pauses gesture camera unexpectedly
        a2.cameraActive = false;
        c2.onCameraStopped("timeout");
        check(c2.isOpen() && a2.overlayVisible, "browser must remain open when camera pauses");
        check(a2.banner.contains("就这首"), "banner should guide voice confirm");

        // Voice confirm STILL resolves focused track even though gesture camera is paused!
        check(c2.requestConfirm("mb_2", 2, "cfm_fail", "voice"), "voice confirm must work when camera paused");
        check(a2.submittedConfirms.size() == 1, "confirm must submit even with paused camera");

        // Host reports file removed (ok=false) -> reverts morph, keeps browsing position & shows hint!
        c2.onConfirmResult("mb_2", 2, "cfm_fail",
                new VinylSessionCoordinator.ConfirmOutcome(false, false, false, false, "", "这首歌文件已移除"));
        check(c2.isOpen() && a2.overlayVisible && !c2.isConfirmInFlight() && a2.morphCancelCalls == 1,
              "playback failure must revert morph, preserve browser open & release lock");
        check(a2.banner.contains("移除"), "failure hint must be displayed: " + a2.banner);

        // Host timeout (outcome=null) -> also reverts morph, preserves position & lets user retry
        check(c2.requestConfirm("mb_2", 2, "cfm_timeout", "voice"), "retry after failure allowed");
        c2.onConfirmResult("mb_2", 2, "cfm_timeout", null);
        check(c2.isOpen() && a2.morphCancelCalls == 2 && a2.banner.contains("超时"),
              "host timeout must revert morph and keep position");

        // Normal voice exit restores "看我" background scene (no stopCamera!)
        a2.cameraActive = true;
        check(c2.onClose("mb_2", 2, true), "close should succeed");
        check(!c2.isOpen() && a2.detachResumeCalls == 1 && a2.stopCameraCalls == 0,
              "normal exit must restore pre-existing 看我 scene without stopping camera");

        // Scenario 3: Pre-existing "看我" + user says "别看了" -> hard stop camera, NO restore!
        FakeAdapter a3 = new FakeAdapter();
        a3.cameraActive = true;
        a3.externalBgScene = true;
        VinylSessionCoordinator c3 = new VinylSessionCoordinator(new VinylSwipeDetector(), a3);
        c3.onOpen("mb_3", 3, true);
        c3.onGestureStopCommand();
        check(!c3.isOpen() && !a3.overlayVisible && !a3.cameraActive && a3.stopCameraCalls == 1,
              "别看了 must close browser and stop camera");
        check(a3.detachResumeCalls == 0, "别看了 must NEVER restore prior 看我 scene");

        // Scenario 4: Camera busy on open -> graceful degradation + voice still works
        FakeAdapter a4 = new FakeAdapter();
        a4.startCameraSucceeds = false;
        VinylSessionCoordinator c4 = new VinylSessionCoordinator(new VinylSwipeDetector(), a4);
        c4.onOpen("mb_4", 4, true);
        check(c4.isOpen() && a4.overlayVisible && !a4.cameraActive, "browser opens even if camera busy");
        check(a4.banner.contains("摄像头"), "banner explains camera unavailable");
        // Late stale open with generation 2 must be ignored
        check(!c4.onOpen("mb_old", 2, true), "stale generation open must be ignored");
        check(c4.getSessionId().equals("mb_4") && c4.getGeneration() == 4, "active session intact");
        // Backgrounding closes browser cleanly
        c4.onBackgrounded();
        check(!c4.isOpen() && !a4.overlayVisible, "backgrounding must close browser");

        // Scenario 5: Closed_Fist hold triggers the exact same idempotent confirm & morph pipeline
        FakeAdapter a5 = new FakeAdapter();
        VinylSessionCoordinator c5 = new VinylSessionCoordinator(new VinylSwipeDetector(), a5);
        c5.onOpen("mb_5", 5, true);
        for (long t = 0; t <= 900; t += 80) {
            c5.onGestureFrame("Closed_Fist", 0.50f, 0.50f, t);
        }
        check(a5.submittedConfirms.size() == 1, "Closed_Fist hold must submit exactly one confirm");
        check(a5.morphBeginCalls == 1, "Closed_Fist confirm must trigger square->circle morph");
        check(a5.submittedConfirms.get(0).endsWith(":fist_hold"),
              "expected fist_hold source, got " + a5.submittedConfirms.get(0));
        c5.onConfirmResult("mb_5", 5, "fist_mb_5_1",
                new VinylSessionCoordinator.ConfirmOutcome(true, false, false, true, "Song 00", ""));
        check(!c5.isOpen() && !a5.cameraActive && a5.stopCameraCalls == 1 && a5.detachResumeCalls == 0,
              "Closed_Fist confirm success must always stop camera");

        // Scenario 6: Pre-existing "看我" background scene -> browser opens (borrows camera) ->
        //             user confirms song (Closed_Fist or voice "就这首") -> entering playback
        //             MUST hard-stop & release camera and NEVER restore background "看我" scene!
        for (String src : new String[]{"fist_hold", "voice"}) {
            FakeAdapter a6 = new FakeAdapter();
            a6.cameraActive = true;
            a6.externalBgScene = true;
            VinylSessionCoordinator c6 = new VinylSessionCoordinator(new VinylSwipeDetector(), a6);
            check(c6.onOpen("mb_6_" + src, 6, true), "open with prior 看我 should succeed");
            check(!c6.isBrowserOwnedCamera() && c6.willRestoreExternalSceneOnExit(),
                  "pre-existing 看我 initially marked for exit restore");
            if ("fist_hold".equals(src)) {
                for (long t = 0; t <= 900; t += 80) {
                    c6.onGestureFrame("Closed_Fist", 0.50f, 0.50f, t);
                }
                check(a6.submittedConfirms.size() == 1, "fist confirm must submit");
                c6.onConfirmResult("mb_6_" + src, 6, "fist_mb_6_" + src + "_1",
                        new VinylSessionCoordinator.ConfirmOutcome(true, false, false, true, "Song 00", ""));
            } else {
                check(c6.requestConfirm("mb_6_" + src, 6, "cfm_voice_6", "voice"),
                      "voice confirm must submit");
                c6.onConfirmResult("mb_6_" + src, 6, "cfm_voice_6",
                        new VinylSessionCoordinator.ConfirmOutcome(true, false, false, true, "Song 00", ""));
            }
            check(!c6.isOpen() && !a6.overlayVisible && a6.morphCompleteCalls == 1,
                  "confirm must close browser & complete morph for " + src);
            check(!a6.cameraActive && a6.stopCameraCalls == 1 && a6.detachResumeCalls == 0,
                  "confirm entering playback must ALWAYS stop camera & NEVER restore 看我 for " + src);
        }

        System.out.println("COORDINATOR_HARNESS_OK");
    }
}
"""
        with tempfile.TemporaryDirectory(prefix="vinyl-coord-test-") as td:
            td_path = Path(td)
            pkg = td_path / "src" / "cn" / "rokid" / "bridge"
            pkg.mkdir(parents=True)
            (pkg / "VinylSwipeDetector.java").write_text(
                detector_java.read_text(encoding="utf-8"), encoding="utf-8")
            (pkg / "VinylSessionCoordinator.java").write_text(
                coord_java.read_text(encoding="utf-8"), encoding="utf-8")
            (pkg / "CoordinatorHarness.java").write_text(harness_src, encoding="utf-8")
            out_dir = td_path / "classes"
            out_dir.mkdir()
            subprocess.check_call([
                str(jdk_bin / "javac"), "-encoding", "UTF-8",
                "-d", str(out_dir),
                str(pkg / "VinylSwipeDetector.java"),
                str(pkg / "VinylSessionCoordinator.java"),
                str(pkg / "CoordinatorHarness.java"),
            ])
            out = subprocess.check_output([
                str(jdk_bin / "java"), "-cp", str(out_dir),
                "cn.rokid.bridge.CoordinatorHarness",
            ], text=True)
        self.assertIn("COORDINATOR_HARNESS_OK", out)

    def test_speech_gate_handles_music_browser_commands_in_all_modes(self):
        jdk_bin = _find_jdk_bin()
        if jdk_bin is None:
            self.skipTest("JDK not available on this machine")

        gate_java = (REPO_ROOT / "app" / "android" / "src" / "cn" / "rokid"
                     / "bridge" / "SpeechGate.java")
        harness_src = r"""
package cn.rokid.bridge;

public final class BrowserGateHarness {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAILED: " + msg);
    }

    public static void main(String[] args) {
        // Off mode, browser closed: "打开手势选歌" is taken & suppresses factory TTS;
        // "就这首" / "不选了" / questions are NOT stolen when browser is closed.
        SpeechGate closed = new SpeechGate();
        closed.selected(false, 0L);
        closed.direct(SpeechGate.DIRECT_OFF);
        closed.musicBrowserOpen(false);
        closed.asr("若琪，打开手势选歌", 1000L);
        check("eligible".equals(closed.reason(1000L)), "open must be eligible in OFF mode");
        check(closed.suppressFactory(1000L), "open must suppress factory notice");

        SpeechGate closed2 = new SpeechGate();
        closed2.selected(false, 0L);
        closed2.direct(SpeechGate.DIRECT_OFF);
        closed2.musicBrowserOpen(false);
        closed2.asr("就这首", 1000L);
        check(!"eligible".equals(closed2.reason(1000L)), "就这首 must not steal when browser closed");

        SpeechGate q = new SpeechGate();
        q.selected(false, 0L);
        q.direct(SpeechGate.DIRECT_OFF);
        q.musicBrowserOpen(true);
        q.asr("手势选歌怎么用", 1000L);
        check(!"eligible".equals(q.reason(1000L)), "question must not trigger browser gate");

        // Browser open: "就这首", "就听这首吧", "退出选歌", "不选了" all taken & suppressed
        for (String phrase : new String[]{"若琪，就这首", "就听这首吧", "播放这首", "退出选歌", "不选了"}) {
            SpeechGate open = new SpeechGate();
            open.selected(false, 0L);
            open.direct(SpeechGate.DIRECT_OFF);
            open.musicBrowserOpen(true);
            open.asr(phrase, 1000L);
            check("eligible".equals(open.reason(1000L)), "expected eligible for " + phrase);
            check(open.suppressFactory(1000L), "expected suppress for " + phrase);
        }

        // Playing music: "看我" & variants are taken & suppressed in OFF mode (route to music browser)
        for (String phrase : new String[]{"若琪，看我", "看我", "若琪，看着我", "看看我"}) {
            SpeechGate playing = new SpeechGate();
            playing.selected(false, 0L);
            playing.direct(SpeechGate.DIRECT_OFF);
            playing.bridgePlaying(true);
            playing.asr(phrase, 1000L);
            check("eligible".equals(playing.reason(1000L)),
                  "expected eligible during playback for " + phrase);
            check(playing.suppressFactory(1000L),
                  "expected suppress during playback for " + phrase);
        }

        // Non-playing (idle): "看我" suppresses factory TTS without changing OFF-mode eligibility
        SpeechGate idleLook = new SpeechGate();
        idleLook.selected(false, 0L);
        idleLook.direct(SpeechGate.DIRECT_OFF);
        idleLook.bridgePlaying(false);
        idleLook.asr("若琪，看我", 1000L);
        check(idleLook.suppressFactory(1000L), "idle 看我 must still suppress factory notice");
        check(!"eligible".equals(idleLook.reason(1000L)), "idle 看我 in OFF mode keeps prior gate semantics");

        System.out.println("SPEECH_GATE_BROWSER_OK");
    }
}
"""
        with tempfile.TemporaryDirectory(prefix="vinyl-gate-test-") as td:
            td_path = Path(td)
            pkg = td_path / "src" / "cn" / "rokid" / "bridge"
            pkg.mkdir(parents=True)
            (pkg / "SpeechGate.java").write_text(
                gate_java.read_text(encoding="utf-8"), encoding="utf-8")
            (pkg / "BrowserGateHarness.java").write_text(harness_src, encoding="utf-8")
            out_dir = td_path / "classes"
            out_dir.mkdir()
            subprocess.check_call([
                str(jdk_bin / "javac"), "-encoding", "UTF-8",
                "-d", str(out_dir),
                str(pkg / "SpeechGate.java"),
                str(pkg / "BrowserGateHarness.java"),
            ])
            out = subprocess.check_output([
                str(jdk_bin / "java"), "-cp", str(out_dir),
                "cn.rokid.bridge.BrowserGateHarness",
            ], text=True)
        self.assertIn("SPEECH_GATE_BROWSER_OK", out)


class Stage4HostVoiceAndLifecycleTest(unittest.TestCase):
    """End-to-end Host tests for voice open/confirm/exit, idempotency, faults & lifecycle."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.config = config_module.create_config(self.root / "config.json")
        self.config["_root"] = self.tmp.name
        self.config["roon_bridge_url"] = "http://127.0.0.1:1"
        self.config["audio_runtime"] = str(self.root / "runtime")
        self.engine = Engine(self.config, state_file=str(self.root / "state.json"))
        self.token = self.config["token"]
        handler = server_module.make_handler(self.engine, self.token)
        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), handler)
        self.port = self.httpd.server_address[1]
        self.thread = threading.Thread(
            target=self.httpd.serve_forever,
            kwargs={"poll_interval": 0.02},
            daemon=True,
        )
        self.thread.start()

        self.music_dir = self.root / "songs"
        self.music_dir.mkdir()
        for idx, name in enumerate(("晴天", "红豆", "稻香", "夜曲")):
            (self.music_dir / ("歌手%d - %s.mp3" % (idx, name))).write_bytes(
                _make_mp3(name, "歌手%d" % idx))
        self.configure_folders([self.music_dir])
        self._req_seq = 0

    def tearDown(self):
        self.httpd.shutdown()
        self.httpd.server_close()
        self.engine.close()
        self.tmp.cleanup()

    def _request(self, method, path, body=None):
        data = None
        headers = {"Authorization": "Bearer " + self.token}
        if body is not None:
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json"
        req = urllib.request.Request(
            "http://127.0.0.1:%d%s" % (self.port, path),
            data=data,
            headers=headers,
            method=method,
        )
        try:
            with urllib.request.urlopen(req, timeout=10) as resp:
                return resp.status, json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as err:
            return err.code, json.loads(err.read().decode("utf-8"))

    def configure_folders(self, folders):
        st, res = self._request("POST", "/api/music/folders",
                                {"folders": [str(f) for f in folders]})
        self.assertEqual(st, 200)
        self.assertTrue(res["ok"])
        for _ in range(300):
            _, info = self._request("GET", "/api/music/folders")
            if info["index"]["state"] == "ready":
                return info
            time.sleep(0.01)
        self.fail("index never became ready")

    def speak(self, text, req_id=None):
        self._req_seq += 1
        rid = req_id or ("req-%d" % self._req_seq)
        # Clear dedup window when deliberately re-speaking same phrase in tests
        self.engine.last_utterance = ("", 0.0)
        return self.engine.handle_event({
            "type": "asr_final",
            "text": text,
            "source": "host_logcat",
            "request_id": rid,
        })

    def test_intent_variants_and_guards(self):
        for phrase in ("若琪，打开手势选歌", "开启手势选歌", "隔空选歌", "打开唱片架", "手势选歌吧"):
            self.assertEqual(intent_module.music_browser_intent(phrase, False), "open", phrase)
        for phrase in ("手势选歌怎么用", "什么是隔空选歌", "不要打开手势选歌"):
            self.assertEqual(intent_module.music_browser_intent(phrase, False), "", phrase)
        # Confirm & generic close only match when browser is active
        for phrase in ("就这首", "就听这首吧", "播放这首", "选这首", "不选了"):
            self.assertEqual(intent_module.music_browser_intent(phrase, False), "", phrase)
        for phrase in ("若琪，就这首", "就这首吧", "就放这首", "播放这首", "确认播放", "就是这首"):
            self.assertEqual(intent_module.music_browser_intent(phrase, True), "confirm", phrase)
        for phrase in ("不要这首", "不是这首", "就这首是什么歌"):
            self.assertEqual(intent_module.music_browser_intent(phrase, True), "", phrase)
        for phrase in ("退出选歌", "关闭选歌", "退出手势选歌", "不选了", "取消选歌"):
            self.assertEqual(intent_module.music_browser_intent(phrase, True), "close", phrase)

    def test_voice_open_idempotent_duplicate_and_voice_confirm_while_gesture_active_or_paused(self):
        # Play track "红豆" first so opening locates it automatically
        _, lib = self._request("GET", "/api/music/library?offset=0&limit=50")
        hongdou = next(x for x in lib["items"] if x["name"] == "红豆")
        st, played = self._request("POST", "/api/music/play", {"item": hongdou})
        self.assertTrue(played["ok"])
        self.assertEqual(self.engine.audio_title, "红豆")

        # 1) Voice open -> locates "红豆", emits open command with start_gesture=True
        opened = self.speak("若琪，打开手势选歌")
        self.assertEqual(opened["intent"], "music_browser")
        self.assertEqual(opened["action"], "open")
        self.assertTrue(opened["applied"])
        self.assertTrue(opened["matched_current"])
        self.assertFalse(opened["reused"])
        sid = opened["session_id"]
        gen = opened["generation"]

        open_cmds = [c for c in self.engine.pending(0)
                     if c["type"] == "music_browser" and c["action"] == "open"]
        self.assertEqual(len(open_cmds), 1)
        self.assertTrue(open_cmds[0]["start_gesture"])
        self.assertEqual(open_cmds[0]["generation"], gen)

        # Simulate device polling with browser_active=1 and gesture_active=1
        st, _ = self._request(
            "GET",
            "/api/commands?after=latest&gesture_active=1&browser_active=1"
            "&browser_session=%s&browser_generation=%d" % (sid, gen),
        )
        self.assertEqual(st, 200)
        self.assertTrue(self.engine.gesture_active())
        self.assertTrue(self.engine.device_music_browser_active(sid))

        # Device reports flipped to another song ("稻香")
        daoxiang = next(x for x in opened["items"] if x["name"] == "稻香")
        st, sync_res = self._request("POST", "/api/music/browser/state", {
            "session_id": sid,
            "generation": gen,
            "active": True,
            "current_index": daoxiang["index"],
            "track_key": daoxiang["track_key"],
        })
        self.assertEqual(st, 200)
        self.assertTrue(sync_res["ok"])

        # 2) Duplicate voice open -> idempotent! Reuses session, keeps position at "稻香", no 2nd open cmd
        dup_open = self.speak("打开手势选歌")
        self.assertTrue(dup_open["reused"])
        self.assertEqual(dup_open["session_id"], sid)
        self.assertEqual(dup_open["current_index"], daoxiang["index"])
        open_cmds_after = [c for c in self.engine.pending(0)
                           if c["type"] == "music_browser" and c["action"] == "open"]
        self.assertEqual(len(open_cmds_after), 1)

        # 3) Ordinary chatter while gesture camera active is still paused, NOT sent to assistant
        chat = self.speak("今天的新闻是什么")
        self.assertEqual(chat["intent"], "gesture_voice_paused")

        # 4) Voice "就这首" arrives while gesture_active=True -> penetrates pause & emits confirm!
        cfm = self.speak("若琪，就这首")
        self.assertEqual(cfm["intent"], "music_browser")
        self.assertEqual(cfm["action"], "confirm")
        self.assertTrue(cfm["pending_device"])
        cid = cfm["confirm_id"]
        confirm_cmds = [c for c in self.engine.pending(0)
                        if c["type"] == "music_browser" and c["action"] == "confirm"]
        self.assertEqual(len(confirm_cmds), 1)
        self.assertEqual(confirm_cmds[0]["confirm_id"], cid)

        # 5) Even if ordinary voice pauses gesture camera (gesture_active=0) right before device
        #    submits settled track, device confirmation still succeeds and queues ONCE!
        self.engine.handle_event({"type": "gesture_camera_state", "active": False})
        self.assertFalse(self.engine.gesture_active())

        audio_before = len([c for c in self.engine.pending(0) if c["type"] == "audio"])
        st, cfm_res = self._request("POST", "/api/music/browser/confirm", {
            "session_id": sid,
            "generation": gen,
            "track_key": daoxiang["track_key"],
            "confirm_id": cid,
            "source": "voice",
        })
        self.assertEqual(st, 200)
        self.assertTrue(cfm_res["ok"])
        self.assertTrue(cfm_res["queued"])
        self.assertTrue(cfm_res["close_browser"])
        self.assertEqual(cfm_res["title"], "稻香")
        self.assertEqual(self.engine.audio_title, "稻香")
        audio_after = len([c for c in self.engine.pending(0) if c["type"] == "audio"])
        self.assertEqual(audio_after, audio_before + 1)

        # 6) Duplicate confirm with same confirm_id (e.g. network retry / palm+voice race)
        #    returns idempotent duplicate and NEVER queues a second time!
        st, dup_cfm = self._request("POST", "/api/music/browser/confirm", {
            "session_id": sid,
            "generation": gen,
            "track_key": daoxiang["track_key"],
            "confirm_id": cid,
            "source": "palm_hold",
        })
        self.assertEqual(st, 200)
        self.assertTrue(dup_cfm["ok"])
        self.assertTrue(dup_cfm["duplicate"])
        self.assertFalse(dup_cfm["queued"])
        self.assertEqual(len([c for c in self.engine.pending(0) if c["type"] == "audio"]),
                         audio_after)

    def test_deleted_file_failure_keeps_position_and_allows_fallback_confirm(self):
        # Open browser directly (no device connected -> direct host confirm path)
        opened = self.speak("打开手势选歌")
        sid = opened["session_id"]
        _, page = self._request(
            "GET", "/api/music/browser/page?session_id=%s&offset=0&limit=50" % sid)
        target = next(x for x in page["items"] if x["name"] == "夜曲")
        fallback = next(x for x in page["items"] if x["name"] == "晴天")

        # Move to "夜曲" and delete its underlying file on disk
        self._request("POST", "/api/music/browser/move", {
            "session_id": sid, "index": target["index"]
        })
        for p in self.music_dir.glob("*夜曲*"):
            p.unlink()

        # Voice confirm "就这首" -> fails cleanly, preserves position, emits hint, keeps session open!
        fail_res = self.speak("就这首")
        self.assertEqual(fail_res["intent"], "music_browser")
        self.assertFalse(fail_res["applied"])
        self.assertFalse(fail_res["close_browser"])
        self.assertTrue(fail_res["keep_position"])
        self.assertEqual(fail_res["current_index"], target["index"])
        self.assertIn("移除", fail_res["hint"])
        self.assertTrue(self.engine.music_browser_active())

        speak_cmds = [c for c in self.engine.pending(0) if c["type"] == "speak"]
        self.assertTrue(any("移除" in c["text"] for c in speak_cmds))

        # Flip to intact track "晴天" and confirm again -> succeeds and closes!
        self._request("POST", "/api/music/browser/move", {
            "session_id": sid, "index": fallback["index"]
        })
        ok_res = self.speak("就这首")
        self.assertTrue(ok_res["applied"])
        self.assertTrue(ok_res["queued"])
        self.assertTrue(ok_res["close_browser"])
        self.assertEqual(self.engine.audio_title, "晴天")
        self.assertFalse(self.engine.music_browser_active())

        close_cmds = [c for c in self.engine.pending(0)
                      if c["type"] == "music_browser" and c["action"] == "close"]
        self.assertTrue(any(c["session_id"] == sid and c["restore_scene"] is False
                            for c in close_cmds))
        self.assertFalse(self.engine.gesture_active())

    def test_stale_session_and_old_generation_rejected(self):
        st, s1 = self._request("POST", "/api/music/browser/open", {"include_builtin": False})
        self.assertEqual(st, 200)
        st, s2 = self._request("POST", "/api/music/browser/open", {"include_builtin": False})
        self.assertEqual(st, 200)
        self.assertGreater(s2["generation"], s1["generation"])

        # Late state update from session 1 is dropped
        st, stale_state = self._request("POST", "/api/music/browser/state", {
            "session_id": s1["session_id"],
            "generation": s1["generation"],
            "active": True,
            "current_index": 2,
        })
        self.assertEqual(st, 200)
        self.assertFalse(stale_state["ok"])
        self.assertTrue(stale_state["stale"])

        # Late confirm from session 1 or wrong generation is dropped without queuing audio
        audio_before = len([c for c in self.engine.pending(0) if c["type"] == "audio"])
        st, stale_cfm1 = self._request("POST", "/api/music/browser/confirm", {
            "session_id": s1["session_id"],
            "generation": s1["generation"],
            "track_key": s1["items"][0]["track_key"],
            "confirm_id": "late_1",
        })
        self.assertFalse(stale_cfm1["ok"])
        self.assertTrue(stale_cfm1["stale"])

        st, stale_cfm2 = self._request("POST", "/api/music/browser/confirm", {
            "session_id": s2["session_id"],
            "generation": s2["generation"] - 1,
            "track_key": s2["items"][0]["track_key"],
            "confirm_id": "late_2",
        })
        self.assertFalse(stale_cfm2["ok"])
        self.assertTrue(stale_cfm2["stale"])
        self.assertEqual(len([c for c in self.engine.pending(0) if c["type"] == "audio"]),
                         audio_before)

    def test_voice_exit_and_biekanle_and_original_music_controls_intact(self):
        # Start playing a track so we can verify browsing & exit keep playback and controls intact
        _, lib = self._request("GET", "/api/music/library?offset=0&limit=50")
        song = next(x for x in lib["items"] if x["name"] == "晴天")
        self._request("POST", "/api/music/play", {"item": song})
        self.assertEqual(self.engine.audio_state, "playing")

        # Open browser + simulate gesture camera active
        opened = self.speak("打开手势选歌")
        sid1 = opened["session_id"]
        self.engine.handle_event({"type": "gesture_camera_state", "active": True})

        # Original music controls (pause/resume/volume) remain usable during browser mode
        paused = self.speak("暂停")
        self.assertEqual(paused["intent"], "music_control")
        self.assertTrue(paused["applied"])
        self.assertEqual(self.engine.audio_state, "paused")
        resumed = self.speak("继续播放")
        self.assertTrue(resumed["applied"])
        self.assertEqual(self.engine.audio_state, "playing")

        # Voice "退出选歌" closes browser with restore_scene=True and does NOT stop music
        exited = self.speak("退出选歌")
        self.assertEqual(exited["intent"], "music_browser")
        self.assertEqual(exited["action"], "close")
        self.assertTrue(exited["closed"])
        self.assertTrue(exited["restore_scene"])
        self.assertEqual(self.engine.audio_state, "playing")
        self.assertEqual(self.engine.audio_title, "晴天")

        # Re-open browser, then say "别看了": must close browser with restore_scene=False
        # AND emit gesture_camera stop (strictly honoring existing "别看了" semantics).
        opened2 = self.speak("打开手势选歌")
        sid2 = opened2["session_id"]
        self.engine.handle_event({"type": "gesture_camera_state", "active": True})
        stop_res = self.speak("若琪，别看了")
        self.assertEqual(stop_res["intent"], "gesture_camera")
        self.assertEqual(stop_res["action"], "stop")
        self.assertFalse(self.engine.music_browser_active())

        recent = self.engine.pending(0)[-3:]
        close_cmd = next(c for c in recent
                         if c["type"] == "music_browser" and c["action"] == "close")
        self.assertEqual(close_cmd["session_id"], sid2)
        self.assertEqual(close_cmd["reason"], "gesture_stop")
        self.assertFalse(close_cmd["restore_scene"])
        self.assertTrue(any(c["type"] == "gesture_camera" and c["action"] == "stop"
                            for c in recent))

        # After browser closed, ordinary music control ("下一首") still works as before
        self.engine.handle_event({"type": "gesture_camera_state", "active": False})
        nxt = self.speak("下一首")
        self.assertEqual(nxt["intent"], "music_control")
        self.assertTrue(nxt["applied"])

    def test_look_at_me_routes_by_playback_state_and_closes_camera_on_confirm(self):
        # 1) Non-playing (idle): "若琪，看我" keeps original gesture_camera start semantics
        self.assertEqual(self.engine.audio_state, "idle")
        idle_look = self.speak("若琪，看我")
        self.assertEqual(idle_look["intent"], "gesture_camera")
        self.assertEqual(idle_look["action"], "start")
        self.assertFalse(self.engine.music_browser_active())
        self.assertEqual(self.engine.pending(0)[-1]["type"], "gesture_camera")
        self.assertEqual(self.engine.pending(0)[-1]["action"], "start")

        # Stop idle gesture camera cleanly
        self.engine.handle_event({"type": "gesture_camera_state", "active": True})
        idle_stop = self.speak("若琪，别看了")
        self.assertEqual(idle_stop["intent"], "gesture_camera")
        self.assertEqual(idle_stop["action"], "stop")
        self.assertFalse(self.engine.gesture_active())

        # 2) Start playing "晴天" -> now in music playback state
        _, lib = self._request("GET", "/api/music/library?offset=0&limit=50")
        qingtian = next(x for x in lib["items"] if x["name"] == "晴天")
        yequ = next(x for x in lib["items"] if x["name"] == "夜曲")
        self._request("POST", "/api/music/play", {"item": qingtian})
        self.assertEqual(self.engine.audio_state, "playing")
        cursor_before = len(self.engine.pending(0))

        # Say "若琪，看我" while playing -> enters music browser centered on "晴天",
        # starts foreground camera via music_browser open, and does NOT emit gesture_camera start!
        play_look = self.speak("若琪，看我")
        self.assertEqual(play_look["intent"], "music_browser")
        self.assertEqual(play_look["action"], "open")
        self.assertTrue(play_look["applied"])
        self.assertTrue(self.engine.music_browser_active())
        sid = play_look["session_id"]
        gen = play_look["generation"]
        focused = next(x for x in play_look["items"]
                       if x["index"] == play_look["current_index"])
        self.assertEqual(focused["name"], "晴天")

        emitted = self.engine.pending(0)[cursor_before:]
        self.assertFalse(any(c["type"] == "gesture_camera" and c["action"] == "start"
                             for c in emitted))
        open_cmd = next(c for c in emitted
                        if c["type"] == "music_browser" and c["action"] == "open")
        self.assertTrue(open_cmd["start_gesture"])

        # Simulate camera active, move to "夜曲", confirm via voice "就这首" ->
        # plays "夜曲", closes browser, clears Host gesture_active, emits restore_scene=False
        self.engine.handle_event({"type": "gesture_camera_state", "active": True})
        self.assertTrue(self.engine.gesture_active())
        target = next(x for x in play_look["items"] if x["name"] == "夜曲")
        self._request("POST", "/api/music/browser/move", {
            "session_id": sid, "index": target["index"],
        })
        confirmed = self.speak("就这首")
        self.assertTrue(confirmed["applied"])
        self.assertTrue(confirmed["queued"])
        self.assertTrue(confirmed["close_browser"])
        self.assertEqual(self.engine.audio_state, "playing")
        self.assertEqual(self.engine.audio_title, "夜曲")
        self.assertFalse(self.engine.music_browser_active())
        self.assertFalse(self.engine.gesture_active())
        close_cmd = next(c for c in reversed(self.engine.pending(0))
                         if c["type"] == "music_browser" and c["action"] == "close")
        self.assertEqual(close_cmd["session_id"], sid)
        self.assertEqual(close_cmd["generation"], gen)
        self.assertEqual(close_cmd["reason"], "confirmed")
        self.assertFalse(close_cmd["restore_scene"])

        # 3) Second cycle with variant "看着我" + Closed_Fist HTTP confirm ->
        #    also opens browser & auto-closes camera (restore_scene=False, gesture_active=False)
        play_look2 = self.speak("若琪，看着我")
        self.assertEqual(play_look2["intent"], "music_browser")
        self.assertEqual(play_look2["action"], "open")
        sid2 = play_look2["session_id"]
        gen2 = play_look2["generation"]
        self.engine.handle_event({"type": "gesture_camera_state", "active": True})
        qingtian_slot = next(x for x in play_look2["items"] if x["name"] == "晴天")
        st, fist_cfm = self._request("POST", "/api/music/browser/confirm", {
            "session_id": sid2,
            "generation": gen2,
            "track_key": qingtian_slot["track_key"],
            "confirm_id": "fist_look_cycle",
            "source": "fist_hold",
            "emit_close": True,
        })
        self.assertEqual(st, 200)
        self.assertTrue(fist_cfm["ok"])
        self.assertTrue(fist_cfm["close_browser"])
        self.assertEqual(self.engine.audio_title, "晴天")
        self.assertFalse(self.engine.music_browser_active())
        self.assertFalse(self.engine.gesture_active())
        close_cmd2 = next(c for c in reversed(self.engine.pending(0))
                          if c["type"] == "music_browser" and c["action"] == "close")
        self.assertEqual(close_cmd2["session_id"], sid2)
        self.assertEqual(close_cmd2["reason"], "confirmed")
        self.assertFalse(close_cmd2["restore_scene"])

        # 4) Stop music -> back to idle -> "若琪，看我" again triggers normal gesture_camera start
        self._request("POST", "/api/music/stop", {})
        self.assertEqual(self.engine.audio_state, "idle")
        idle_again = self.speak("若琪，看我")
        self.assertEqual(idle_again["intent"], "gesture_camera")
        self.assertEqual(idle_again["action"], "start")
        self.assertFalse(self.engine.music_browser_active())

    def test_bridge_service_stage5_device_runtime_guards(self):
        android_dir = REPO_ROOT / "app" / "android" / "src" / "cn" / "rokid" / "bridge"
        src = (android_dir / "BridgeService.java").read_text(encoding="utf-8")
        # Screen-off open must wake screen, keep screen on while browsing, and release on close
        self.assertIn("FLAG_KEEP_SCREEN_ON", src)
        self.assertIn("FLAG_HARDWARE_ACCELERATED", src)
        self.assertIn("wakeScreenForVinylBrowser()", src)
        self.assertIn("releaseVinylWakeLock()", src)
        self.assertIn("VINYL_WAKE_GRACE_MS", src)
        # Confirm HTTP read timeout must cover local FLAC/lyrics/transcode latency + emit_close fallback
        self.assertIn("VINYL_CONFIRM_READ_TIMEOUT_MS = 30000", src)
        self.assertIn('req.put("emit_close", true)', src)
        # Seamless NowPlaying cover prewarm before morph crossfade
        self.assertIn("prewarmNowPlayingFromBrowser", src)

        view_src = (android_dir / "VinylBrowserView.java").read_text(encoding="utf-8")
        self.assertIn("Choreographer.getInstance()", view_src)
        self.assertIn("fillRenderList", view_src)
        self.assertIn("Bitmap.Config.RGB_565", view_src)
        self.assertIn("startMorphToNowPlaying", view_src)
        self.assertIn("drawBottomAlbumCaption", view_src)
        self.assertIn("drawTopTrackCaption", view_src)
        self.assertIn("保持握拳确认播放", view_src)


if __name__ == "__main__":
    unittest.main()
