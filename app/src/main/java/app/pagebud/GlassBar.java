package app.pagebud;

import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.view.*;
import android.widget.LinearLayout;

/** Localized display-list blur over a separate content view, with a tonal fallback. */
final class GlassBar extends LinearLayout {
        private final MainActivity host;
        private final java.util.function.Supplier<View> source;
        private int dp(float value) { return host.dp(value); }
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int verticalInset;
        private final boolean dark;
        private Backdrop backdrop;
        GlassBar(MainActivity host,int insetDp,java.util.function.Supplier<View> source) {
            super(host);
            this.host=host; this.source=source;
            dark=Color.luminance(host.paper())<.5f;
            verticalInset = dp(insetDp);
            setGravity(Gravity.CENTER);
            setShowDividers(SHOW_DIVIDER_MIDDLE);
            GradientDrawable spacer = new GradientDrawable();
            spacer.setColor(Color.TRANSPARENT);
            spacer.setSize(dp(8),1);
            setDividerDrawable(spacer);
            setOutlineProvider(new ViewOutlineProvider() {
                @Override public void getOutline(View view,Outline outline) {
                    outline.setRoundRect(0,verticalInset,getWidth(),getHeight()-verticalInset,radius());
                    outline.setAlpha(.45f);
                }
            });
            setClipToOutline(true);
            setElevation(dp(3));
            setWillNotDraw(false);
        }
        private float radius() { return (getHeight()-2*verticalInset)/2f; }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            boolean blur = Build.VERSION.SDK_INT >= 31 && canvas.isHardwareAccelerated() && source.get()!=null
                    && host.getWindowManager().isCrossWindowBlurEnabled();
            if (blur) {
                if (backdrop == null) backdrop = new Backdrop(dp(PageUi.BLUR));
                backdrop.draw(canvas,this);
            }
            int alpha = blur ? (dark ? 231 : 226) : 255;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor((host.surface() & 0xffffff) | (alpha << 24));
            canvas.drawRoundRect(0,verticalInset,getWidth(),getHeight()-verticalInset,radius(),radius(),paint);
            float stroke = host.getResources().getDisplayMetrics().density;
            float half = stroke/2;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(stroke);
            paint.setColor(dark ? 0x55ffffff : 0x30182c24);
            canvas.drawRoundRect(half,verticalInset+half,getWidth()-half,getHeight()-verticalInset-half,
                    radius()-half,radius()-half,paint);
        }

    @android.annotation.TargetApi(31)
    private final class Backdrop {
        private final android.graphics.RenderNode node = new android.graphics.RenderNode("Reader glass");
        private final int[] capsule = new int[2], page = new int[2];
        private final int bleed;
        Backdrop(int radius) {
            bleed = radius * 2;
            node.setRenderEffect(android.graphics.RenderEffect.createBlurEffect(radius,radius,
                    android.graphics.Shader.TileMode.CLAMP));
        }
        void draw(Canvas canvas,View surface) {
            int w=surface.getWidth(), h=surface.getHeight();
            surface.getLocationInWindow(capsule);
            node.setPosition(-bleed,-bleed,w+bleed,h+bleed);
            Canvas recording = node.beginRecording(w+2*bleed,h+2*bleed);
            try {
                recording.drawColor(host.surface());
                recording.translate(bleed,bleed);
                View underlay = source.get();
                underlay.getLocationInWindow(page);
                recording.translate(page[0]-capsule[0],page[1]-capsule[1]);
                // Only record the separate content view. The toolbar is a sibling,
                // so its glyphs and highlights never feed back into the blur.
                recording.clipRect(0,0,underlay.getWidth(),underlay.getHeight());
                underlay.draw(recording);
            } finally { node.endRecording(); }
            canvas.drawRenderNode(node);
        }
    }

}
