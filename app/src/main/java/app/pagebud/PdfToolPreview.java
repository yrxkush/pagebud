package app.pagebud;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.widget.ImageView;

import java.util.function.Consumer;

/** Draws the final numbering layout or a draggable crop on the isolated page preview. */
final class PdfToolPreview extends ImageView {
    private final MainActivity host;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG | Paint.LINEAR_TEXT_FLAG);
    private final RectF pageRect = new RectF();
    private PdfToolEngine.Geometry geometry;
    private PdfToolEngine.Numbers numbers;
    private String number;
    private PdfToolEngine.Bounds crop, dragStart;
    private Consumer<PdfToolEngine.Bounds> onCrop;
    private Typeface font;
    private int horizontal, vertical, pointer = -1;
    private float touchX, touchY;

    PdfToolPreview(MainActivity host) {
        super(host);
        this.host = host;
        setScaleType(ScaleType.FIT_CENTER);
        setBackground(host.ui.shape(host.surface(), 12, 0));
        paint.setFontFeatureSettings("'kern' 0");
    }

    void page(PdfToolEngine.Geometry geometry) {
        this.geometry = geometry;
        invalidate();
    }

    boolean number(PdfToolEngine.Numbers style, String value) {
        numbers = style;
        number = value;
        if (value != null && font == null)
            font = Typeface.createFromAsset(host.getAssets(), PdfToolEngine.NUMBER_FONT);
        invalidate();
        return value == null || style.fits(geometry, advance());
    }

    void crop(PdfToolEngine.Bounds bounds, Consumer<PdfToolEngine.Bounds> change) {
        crop = bounds;
        onCrop = change;
        invalidate();
    }

    private float advance() {
        paint.setTypeface(font);
        paint.setTextSize(1000);
        return paint.measureText(number) * numbers.size / 1000;
    }

    private boolean pageRect() {
        if (getDrawable() == null) return false;
        pageRect.set(0, 0, getDrawable().getIntrinsicWidth(), getDrawable().getIntrinsicHeight());
        getImageMatrix().mapRect(pageRect);
        return !pageRect.isEmpty();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (!pageRect() || geometry == null) return;
        if (crop != null) drawCrop(canvas);
        if (number != null) {
            float width = advance();
            if (!numbers.fits(geometry, width)) return;
            canvas.save();
            canvas.clipRect(pageRect);
            canvas.translate(pageRect.left, pageRect.top);
            canvas.scale(pageRect.width() / geometry.width(), pageRect.height() / geometry.height());
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(numbers.color);
            paint.setTextSize(numbers.size);
            canvas.drawText(number, numbers.left(geometry, width), numbers.baseline(geometry), paint);
            canvas.restore();
        }
    }

    private void drawCrop(Canvas canvas) {
        float left = x(crop.left), right = x(crop.right), top = y(crop.top), bottom = y(crop.bottom);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0x80000000);
        canvas.drawRect(pageRect.left, pageRect.top, pageRect.right, top, paint);
        canvas.drawRect(pageRect.left, bottom, pageRect.right, pageRect.bottom, paint);
        canvas.drawRect(pageRect.left, top, left, bottom, paint);
        canvas.drawRect(right, top, pageRect.right, bottom, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setColor(Color.BLACK);
        paint.setStrokeWidth(host.dp(3));
        canvas.drawRect(left, top, right, bottom, paint);
        paint.setColor(Color.WHITE);
        paint.setStrokeWidth(host.dp(1));
        canvas.drawRect(left, top, right, bottom, paint);
        if (onCrop == null) return;
        for (int col = 0; col < 3; col++) {
            for (int row = 0; row < 3; row++) {
                if (col == 1 && row == 1) continue;
                float px = left + (right - left) * col / 2, py = top + (bottom - top) * row / 2;
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(host.accent());
                canvas.drawCircle(px, py, host.dp(6), paint);
                paint.setStyle(Paint.Style.STROKE);
                paint.setColor(host.paper());
                paint.setStrokeWidth(host.dp(2));
                canvas.drawCircle(px, py, host.dp(6), paint);
            }
        }
    }

    private float x(float proportion) { return pageRect.left + pageRect.width() * proportion; }
    private float y(float proportion) { return pageRect.top + pageRect.height() * proportion; }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (crop == null || onCrop == null || !pageRect()) return super.onTouchEvent(event);
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                float px = event.getX(), py = event.getY();
                float nearest = host.dp(26) * host.dp(26);
                horizontal = vertical = 0;
                for (int col = -1; col <= 1; col++) {
                    for (int row = -1; row <= 1; row++) {
                        if (col == 0 && row == 0) continue;
                        float dx = px - x(crop.left + (crop.right - crop.left) * (col + 1) / 2);
                        float dy = py - y(crop.top + (crop.bottom - crop.top) * (row + 1) / 2);
                        float distance = dx * dx + dy * dy;
                        if (distance < nearest) {
                            nearest = distance;
                            horizontal = col;
                            vertical = row;
                        }
                    }
                }
                if (horizontal == 0 && vertical == 0) return false;
                pointer = event.getPointerId(0);
                dragStart = crop;
                touchX = px;
                touchY = py;
                getParent().requestDisallowInterceptTouchEvent(true);
                return true;
            case MotionEvent.ACTION_MOVE:
                int index = event.findPointerIndex(pointer);
                if (index < 0 || dragStart == null) return false;
                move(event.getX(index), event.getY(index));
                return true;
            case MotionEvent.ACTION_POINTER_UP:
                if (event.getPointerId(event.getActionIndex()) != pointer) return dragStart != null;
                return finishDrag(true);
            case MotionEvent.ACTION_UP:
                return finishDrag(true);
            case MotionEvent.ACTION_CANCEL:
                return finishDrag(false);
            default:
                return dragStart != null;
        }
    }

    private void move(float x, float y) {
        float dx = (x - touchX) / pageRect.width(), dy = (y - touchY) / pageRect.height();
        float minX = Math.min(4 / geometry.width(), (dragStart.right - dragStart.left) / 2);
        float minY = Math.min(4 / geometry.height(), (dragStart.bottom - dragStart.top) / 2);
        crop = new PdfToolEngine.Bounds(
                horizontal < 0 ? clamp(dragStart.left + dx, 0, dragStart.right - minX) : dragStart.left,
                vertical < 0 ? clamp(dragStart.top + dy, 0, dragStart.bottom - minY) : dragStart.top,
                horizontal > 0 ? clamp(dragStart.right + dx, dragStart.left + minX, 1) : dragStart.right,
                vertical > 0 ? clamp(dragStart.bottom + dy, dragStart.top + minY, 1) : dragStart.bottom);
        invalidate();
    }

    private boolean finishDrag(boolean commit) {
        if (dragStart == null) return false;
        PdfToolEngine.Bounds before = dragStart;
        dragStart = null;
        pointer = -1;
        getParent().requestDisallowInterceptTouchEvent(false);
        if (commit && !crop.same(before)) onCrop.accept(crop);
        if (!commit) {
            crop = before;
            invalidate();
        }
        return true;
    }

    private static float clamp(float value, float minimum, float maximum) {
        return Math.max(minimum, Math.min(value, maximum));
    }
}
