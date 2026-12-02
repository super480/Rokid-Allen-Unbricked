package cn.rokid.clock;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.util.Log;
import android.view.Surface;
import android.view.TextureView;
import java.io.IOException;

/** Plays the baked planet orbit with the hardware decoder while the scene is visible. */
final class PlanetVideoView extends TextureView implements TextureView.SurfaceTextureListener {
    static final String SCENE = "king_planet";

    private final Runnable unavailable;
    private Surface surface;
    private MediaPlayer player;
    private boolean playing;

    PlanetVideoView(Context context, Runnable unavailable) {
        super(context);
        this.unavailable = unavailable;
        setSurfaceTextureListener(this);
    }

    void setPlaying(boolean value) {
        playing = value;
        if (playing) start();
        else releasePlayer();
    }

    private void start() {
        if (!playing || surface == null || player != null) return;
        MediaPlayer next = new MediaPlayer();
        player = next;
        try (AssetFileDescriptor clip = getContext().getAssets().openFd("scenes/king_planet.mp4")) {
            next.setDataSource(clip.getFileDescriptor(), clip.getStartOffset(), clip.getLength());
            next.setSurface(surface);
            next.setLooping(true);
            next.setVolume(0f, 0f);
            next.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override public void onPrepared(MediaPlayer media) {
                    if (media == player) {
                        media.start();
                        Log.i("PlanetVideo", "Looping standby clip");
                    }
                }
            });
            next.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override public boolean onError(MediaPlayer media, int what, int extra) {
                    if (media == player) fail("MediaPlayer " + what + "/" + extra);
                    return true;
                }
            });
            next.prepareAsync();
        } catch (IOException | RuntimeException error) {
            fail(error.toString());
        }
    }

    private void fail(String reason) {
        Log.w("PlanetVideo", reason);
        setPlaying(false);
        unavailable.run();
    }

    private void releasePlayer() {
        MediaPlayer old = player;
        player = null;
        if (old != null) old.release();
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture target, int width, int height) {
        surface = new Surface(target);
        start();
    }

    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture target, int width, int height) { }

    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture target) {
        releasePlayer();
        if (surface != null) {
            surface.release();
            surface = null;
        }
        return true;
    }

    @Override public void onSurfaceTextureUpdated(SurfaceTexture target) { }
}
