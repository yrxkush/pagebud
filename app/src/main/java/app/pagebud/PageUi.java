package app.pagebud;

import android.animation.ValueAnimator;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.*;

/** Shared shapes, type and controls; dimensions are in dp unless noted. */
final class PageUi {
    static final int TOUCH = 48, PRIMARY = 54, ICON = 22, GAP = 8;
    static final int GUTTER = 18, SECTION = 16, BLUR = 26, MOTION = 200;
    final MainActivity h;
    PageUi(MainActivity host) { h = host; }

    int alpha(int color,int alpha) { return (color & 0xffffff) | (alpha << 24); }

    GradientDrawable shape(int fill,int radius,int stroke) {
        GradientDrawable d = radius >= 0 ? new GradientDrawable() : new GradientDrawable() {
            @Override protected void onBoundsChange(Rect bounds) {
                super.onBoundsChange(bounds);
                setCornerRadius(Math.min(bounds.width(),bounds.height()) / 2f);
            }
        };
        d.setColor(fill);
        if (radius >= 0) d.setCornerRadius(h.dp(radius));
        if (stroke != 0) d.setStroke(h.dp(1),stroke);
        return d;
    }

    RippleDrawable surface(int fill,int radius,boolean border) {
        return new RippleDrawable(ColorStateList.valueOf(alpha(h.accent(),45)),
                shape(fill,radius,border ? alpha(h.ink(),36) : 0),shape(Color.WHITE,radius,0));
    }

    LinearLayout column(int maxWidthDp, boolean home) {
        LinearLayout column = new LinearLayout(h) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int width = Math.min(MeasureSpec.getSize(widthSpec), h.dp(maxWidthDp));
                int gutter = home ? (width < h.dp(360) ? 16 : 24) : GUTTER;
                setPadding(h.dp(gutter),h.dp(home ? SECTION : GAP),h.dp(gutter),h.dp(home ? 24 : 12));
                super.onMeasure(MeasureSpec.makeMeasureSpec(width,MeasureSpec.EXACTLY),heightSpec);
            }
        };
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    TextView text(String value,float sp,int color,boolean medium) {
        TextView t = new TextView(h);
        t.setText(value); t.setTextSize(sp); t.setTextColor(color);
        t.setTypeface(Typeface.create(medium ? "sans-serif-medium" : "sans-serif",Typeface.NORMAL));
        return t;
    }

    Button button(String label,boolean primary,Runnable action) {
        Button b = new Button(h,null,android.R.attr.borderlessButtonStyle);
        b.setAllCaps(false); b.setText(label); b.setTextSize(15);
        b.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
        b.setTextColor(primary ? h.paper() : h.accent());
        b.setMinWidth(h.dp(TOUCH)); b.setMinimumWidth(h.dp(TOUCH));
        int minHeight = h.dp(primary ? PRIMARY : TOUCH);
        b.setMinHeight(minHeight);
        b.setMinimumHeight(minHeight);
        b.setPadding(h.dp(16),h.dp(8),h.dp(16),h.dp(8));
        b.setStateListAnimator(null);
        b.setBackground(surface(primary ? h.accent() : h.surface(),-1,!primary));
        b.setOnClickListener(v -> action.run());
        return b;
    }

    LinearLayout action(String glyph,String label,boolean caption,Runnable run) {
        LinearLayout v = new LinearLayout(h) {
            @Override public CharSequence getAccessibilityClassName() { return Button.class.getName(); }
        };
        v.setOrientation(LinearLayout.VERTICAL); v.setGravity(Gravity.CENTER);
        v.setMinimumHeight(h.dp(TOUCH)); v.setMinimumWidth(h.dp(TOUCH));
        if (caption) v.setBackground(surface(Color.TRANSPARENT,-1,false));
        else v.setBackground(new android.graphics.drawable.InsetDrawable(surface(h.surface(),-1,true),h.dp(4)));
        v.addView(new Mark(h,glyph,h.accent()),h.dp(ICON),h.dp(ICON));
        if (caption) {
            TextView t = text(label,12,h.ink(),true);
            t.setGravity(Gravity.CENTER); t.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            t.setSingleLine(true);
            v.addView(t,-2,-2);
        }
        v.setFocusable(true); v.setContentDescription(label); v.setTooltipText(label);
        v.setOnClickListener(w -> run.run());
        return v;
    }

    void enter(View v) {
        if (!ValueAnimator.areAnimatorsEnabled()) return;
        v.setAlpha(.84f); v.setTranslationY(h.dp(6));
        v.animate().alpha(1).translationY(0).setDuration(MOTION)
                .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
    }
}
