package cn.rokid.clock;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.os.Handler;
import android.view.View;
import android.view.Window;
import android.widget.FrameLayout;
import android.view.WindowManager;

/**
 * The idle activity the RK idle service starts. Contract:
 *   in  - action = package name, extras nlp / idle.app.intent
 *   out - finish() on com.rokid.service.idle.FINISH_IDLE_ACTIVITY
 */
public class ClockActivity extends Activity {

    public static final String ACTION_IDLE =
            "com.rokid.app.r5ef240ab9f64416fa0c9c69efd8e347e";
    public static final String ACTION_FINISH =
            "com.rokid.service.idle.FINISH_IDLE_ACTIVITY";

    private final Handler handler = new Handler();
    private ClockView view;
    private PlanetVideoView planet;
    private FrameLayout content;
    private boolean resumed;
    private BroadcastReceiver exitReceiver;
    private Runnable ticker;
    private long configStamp = -1L;
    private String routedFace = "";
    private Runnable factoryLaunch;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);

        FaceRegistry.init(this);
        view = new ClockView(this);
        planet = new PlanetVideoView(this, new Runnable() {
            @Override public void run() {
                content.setBackgroundColor(android.graphics.Color.TRANSPARENT);
                planet.setVisibility(View.GONE);
                view.setVisibility(View.VISIBLE);
            }
        });
        planet.setVisibility(View.GONE);
        content = new FrameLayout(this);
        content.addView(view, new FrameLayout.LayoutParams(-1, -1));
        content.addView(planet, new FrameLayout.LayoutParams(-1, -1));
        setContentView(content);

        exitReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (!FaceRegistry.supportsGestures(routedFace) || !CrystalInteractionReceiver.active()) finish();
            }
        };
        registerReceiver(exitReceiver, new IntentFilter(ACTION_FINISH));

        ticker = new Runnable() {
            private int frame = 0;

            @Override
            public void run() {
                if (frame++ % 30 == 0) {
                    long stamp = FaceRegistry.configStamp();
                    if (stamp != configStamp) {
                        configStamp = stamp;
                        FaceRegistry.rescan();
                        routeFace();
                    }
                }
                if (resumed && view.getVisibility() == View.VISIBLE) view.invalidate();
                long interval = 33;
                if (FirstSnowFace.NAME.equals(routedFace)) interval = 24;
                if (BlenderSnowFace.NAME.equals(routedFace) || StarIslandFace.NAME.equals(routedFace)) interval = 20;
                handler.postDelayed(this, interval);
            }
        };
        routeFace();
        handler.post(ticker);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        // The system has entered idle again and brought this task to front.
        if (!routedFace.isEmpty() && routedFace.equals(FaceRegistry.readCurrentFace())
                && FactoryIdle.handles(routedFace)) {
            FactoryIdle.close(this);
            scheduleFactory(routedFace, 220L);
        } else {
            routeFace();
        }
    }

    private void routeFace() {
        String face = FaceRegistry.readCurrentFace();
        if (face.equals(routedFace)) return;
        boolean closing = FactoryIdle.handles(routedFace);
        if (closing) FactoryIdle.close(this);
        routedFace = face;
        view.setFace(face);
        boolean showsPlanet = PlanetVideoView.SCENE.equals(face);
        content.setBackgroundColor(showsPlanet ? android.graphics.Color.BLACK : android.graphics.Color.TRANSPARENT);
        view.setVisibility(showsPlanet ? View.GONE : View.VISIBLE);
        planet.setVisibility(showsPlanet ? View.VISIBLE : View.GONE);
        planet.setPlaying(showsPlanet && resumed);
        FaceRegistry.setVisible(face, resumed);
        if (factoryLaunch != null) handler.removeCallbacks(factoryLaunch);
        if (FactoryIdle.handles(face) && FactoryIdle.available(this)) {
            scheduleFactory(face, closing ? 220L : 0L);
        }
    }

    private void scheduleFactory(final String face, long delay) {
        if (factoryLaunch != null) handler.removeCallbacks(factoryLaunch);
        factoryLaunch = new Runnable() {
            @Override public void run() {
                if (isFinishing() || !face.equals(FaceRegistry.readCurrentFace())) return;
                try {
                    FactoryIdle.show(ClockActivity.this, face);
                } catch (Exception error) {
                    android.util.Log.w("ClockFace", "factory idle launch failed", error);
                }
            }
        };
        handler.postDelayed(factoryLaunch, delay);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (planet.getVisibility() == View.VISIBLE) planet.setPlaying(true);
        FaceRegistry.setVisible(routedFace, true);
    }

    @Override
    protected void onPause() {
        resumed = false;
        planet.setPlaying(false);
        FaceRegistry.setVisible(routedFace, false);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(ticker);
        if (factoryLaunch != null) handler.removeCallbacks(factoryLaunch);
        if (exitReceiver != null) {
            unregisterReceiver(exitReceiver);
            exitReceiver = null;
        }
        super.onDestroy();
    }
}
