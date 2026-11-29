package cn.rokid.clock;

import android.content.Context;
import android.graphics.Canvas;
import android.view.View;

/** Full-window view that paints whichever face the registry points at. */
public class ClockView extends View {

    private ClockFace face;

    public ClockView(Context context) {
        super(context);
    }

    void setFace(String name) {
        face = FaceRegistry.get(name);
        if (CrystalTreeFace.CLOCK_NAME.equals(name)) ((CrystalTreeFace) face).resetClock();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (face != null) face.draw(canvas, getWidth(), getHeight(), System.currentTimeMillis());
    }
}
