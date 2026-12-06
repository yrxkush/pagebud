package app.pagebud;

import android.graphics.*;
import android.view.MotionEvent;
import android.view.View;

/** Fits the crop image and handles into the very same content rectangle. */
final class ScanOverlay extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Path path = new Path();
    private final RectF bounds = new RectF();
    private final int handle;
    private Bitmap image;
    private float[] quad;
    private int drag = -1;
    private final boolean editable;

    ScanOverlay(ScannerActivity host, boolean editable) {
        super(host);
        this.editable = editable;
        handle = host.dp(8);
        setContentDescription(
                editable ? "Drag the four corners to crop the page" : "Live document outline");
    }

    void display(Bitmap bitmap, float[] corners) {
        image = bitmap;
        quad = corners;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        bounds.set(0, 0, getWidth(), getHeight());
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(-1);
        if (image != null) {
            float scale =
                    Math.min(
                            (float) getWidth() / image.getWidth(),
                            (float) getHeight() / image.getHeight());
            bounds.inset(
                    (getWidth() - image.getWidth() * scale) / 2,
                    (getHeight() - image.getHeight() * scale) / 2);
            canvas.drawBitmap(image, null, bounds, paint);
        }
        if (quad == null) return;
        path.rewind();
        for (int i = 0; i < 4; i++) {
            float x = x(i), y = y(i);
            if (i == 0) path.moveTo(x, y);
            else path.lineTo(x, y);
        }
        path.close();
        paint.setColor(0x244bffbd);
        canvas.drawPath(path, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(handle * .45f);
        paint.setColor(0xff132b23);
        canvas.drawPath(path, paint);
        paint.setColor(0xff91ffcb);
        paint.setStrokeWidth(handle * .24f);
        canvas.drawPath(path, paint);
        if (editable)
            for (int i = 0; i < 4; i++) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(-1);
                canvas.drawCircle(x(i), y(i), handle, paint);
                paint.setStyle(Paint.Style.STROKE);
                paint.setColor(0xff285e48);
                canvas.drawCircle(x(i), y(i), handle, paint);
            }
    }

    private float x(int i) {
        return bounds.left + quad[2 * i] * bounds.width();
    }

    private float y(int i) {
        return bounds.top + quad[2 * i + 1] * bounds.height();
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (!editable || quad == null || bounds.isEmpty()) return false;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                double best = handle * 4;
                for (int i = 0; i < 4; i++) {
                    double distance = Math.hypot(x(i) - e.getX(), y(i) - e.getY());
                    if (distance < best) {
                        drag = i;
                        best = distance;
                    }
                }
                return drag >= 0;
            case MotionEvent.ACTION_MOVE:
                if (drag < 0) return false;
                int j = 2 * drag;
                float oldX = quad[j], oldY = quad[j + 1];
                quad[j] = Math.max(0, Math.min(1, (e.getX() - bounds.left) / bounds.width()));
                quad[j + 1] = Math.max(0, Math.min(1, (e.getY() - bounds.top) / bounds.height()));
                for (int i = 0; i < 4; i++) {
                    int a = 2 * i, b = (a + 2) % 8, c = (a + 4) % 8;
                    if ((quad[b] - quad[a]) * (quad[c + 1] - quad[b + 1])
                                    - (quad[b + 1] - quad[a + 1]) * (quad[c] - quad[b])
                            < .003) {
                        quad[j] = oldX;
                        quad[j + 1] = oldY;
                        break;
                    }
                }
                invalidate();
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                drag = -1;
                return true;
            default:
                return false;
        }
    }
}
