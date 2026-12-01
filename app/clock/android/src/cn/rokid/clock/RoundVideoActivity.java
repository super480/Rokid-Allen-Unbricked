package cn.rokid.clock;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.SurfaceTexture;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Environment;
import android.util.Log;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.Toast;
import java.io.File;

/** Plays the locally supplied clip in a centered circular viewport. */
public final class RoundVideoActivity extends Activity implements TextureView.SurfaceTextureListener {
    private static final String TAG = "RokidVideo";
    private TextureView texture;
    private MediaPlayer player;
    private Surface surface;
    private boolean resumed;
    private int videoWidth;
    private int videoHeight;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if (getIntent().getBooleanExtra("stop", false)) {
            finish();
            return;
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN
                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        FrameLayout viewport = new FrameLayout(this);
        viewport.setBackgroundColor(Color.BLACK);
        texture = new TextureView(this);
        texture.setSurfaceTextureListener(this);
        viewport.addView(texture, new FrameLayout.LayoutParams(-1, -1));
        viewport.addView(new CircleMask(this), new FrameLayout.LayoutParams(-1, -1));
        setContentView(viewport);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent.getBooleanExtra("stop", false)) {
            finish();
            return;
        }
        releasePlayer();
        play();
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        play();
    }

    @Override protected void onPause() {
        resumed = false;
        releasePlayer();
        super.onPause();
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture target, int width, int height) {
        surface = new Surface(target);
        play();
    }

    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture target, int width, int height) {
        crop();
    }

    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture target) {
        releasePlayer();
        if (surface != null) {
            surface.release();
            surface = null;
        }
        return true;
    }

    @Override public void onSurfaceTextureUpdated(SurfaceTexture target) { }

    private void play() {
        if (!resumed || surface == null || player != null || isFinishing()) return;
        File clip = new File(Environment.getExternalStorageDirectory(), "RokidClock/videos/pigeonpop.mp4");
        try {
            MediaPlayer next = new MediaPlayer();
            player = next;
            next.setAudioStreamType(AudioManager.STREAM_MUSIC);
            next.setDataSource(clip.getAbsolutePath());
            next.setSurface(surface);
            if (getIntent().getBooleanExtra("muted", false)) next.setVolume(0f, 0f);
            next.setOnVideoSizeChangedListener(new MediaPlayer.OnVideoSizeChangedListener() {
                @Override public void onVideoSizeChanged(MediaPlayer media, int w, int h) {
                    if (player != media) return;
                    videoWidth = w;
                    videoHeight = h;
                    crop();
                }
            });
            next.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override public void onPrepared(MediaPlayer media) {
                    if (player != media) return;
                    videoWidth = media.getVideoWidth();
                    videoHeight = media.getVideoHeight();
                    crop();
                    media.start();
                    Log.i(TAG, "Playing " + videoWidth + "x" + videoHeight + ", " + media.getDuration() + " ms");
                }
            });
            next.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override public void onCompletion(MediaPlayer media) {
                    if (player == media) finish();
                }
            });
            next.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override public boolean onError(MediaPlayer media, int what, int extra) {
                    if (player == media) fail("Decoder error " + what + "/" + extra);
                    return true;
                }
            });
            next.prepareAsync();
        } catch (Exception error) {
            fail(error.toString());
        }
    }

    private void crop() {
        int width = texture.getWidth();
        int height = texture.getHeight();
        if (width <= 0 || height <= 0 || videoWidth <= 0 || videoHeight <= 0) return;
        float diameter = Math.min(width, height) * .92f;
        float fit = Math.max(diameter / videoWidth, diameter / videoHeight);
        Matrix matrix = new Matrix();
        matrix.setScale(fit * videoWidth / width, fit * videoHeight / height, width / 2f, height / 2f);
        texture.setTransform(matrix);
    }

    private void fail(String detail) {
        Log.w(TAG, detail);
        Toast.makeText(this, "若琪无法播放这个视频", Toast.LENGTH_SHORT).show();
        finish();
    }

    private void releasePlayer() {
        MediaPlayer old = player;
        player = null;
        if (old != null) old.release();
    }

    private static final class CircleMask extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path mask = new Path();

        CircleMask(Context context) {
            super(context);
            paint.setColor(Color.BLACK);
        }

        @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
            mask.reset();
            mask.setFillType(Path.FillType.EVEN_ODD);
            mask.addRect(0, 0, width, height, Path.Direction.CW);
            mask.addCircle(width / 2f, height / 2f, Math.min(width, height) * .46f, Path.Direction.CW);
        }

        @Override protected void onDraw(Canvas canvas) {
            canvas.drawPath(mask, paint);
        }
    }
}
