package app.pagebud;

import android.app.Dialog;
import android.content.DialogInterface;
import android.os.Build;
import android.view.*;
import android.widget.*;

/** A scrollable, keyboard-accessible bottom sheet. Native window blur samples the activity behind it. */
final class PageSheet extends Dialog {
    private final MainActivity h;
    private final LinearLayout content;
    private final Button[] buttons = new Button[2];
    private final LinearLayout footer;
    private final ScrollView scroll;
    private final java.util.function.Consumer<Boolean> blurListener = this::styleWindow;

    PageSheet(MainActivity host) {
        super(host, R.style.PagebudSheet);
        h = host;
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        content = new LinearLayout(h);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(h.dp(20),h.dp(20),h.dp(20),h.dp(16));
        footer = new LinearLayout(h) {
            @Override protected void onMeasure(int widthSpec,int heightSpec) {
                int required = 0;
                for (int i=0;i<getChildCount();i++) {
                    View button = getChildAt(i);
                    button.measure(MeasureSpec.UNSPECIFIED,MeasureSpec.UNSPECIFIED);
                    required += button.getMeasuredWidth();
                }
                setOrientation(required + h.dp(PageUi.GAP) <= MeasureSpec.getSize(widthSpec)
                        ? HORIZONTAL : VERTICAL);
                super.onMeasure(widthSpec,heightSpec);
            }
        };
        footer.setGravity(Gravity.END);
        footer.setShowDividers(LinearLayout.SHOW_DIVIDER_MIDDLE);
        android.graphics.drawable.GradientDrawable gap = new android.graphics.drawable.GradientDrawable();
        gap.setColor(android.graphics.Color.TRANSPARENT);
        gap.setSize(h.dp(PageUi.GAP),h.dp(PageUi.GAP));
        footer.setDividerDrawable(gap);
        scroll = new ScrollView(h);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(content);
        setContentView(scroll);
        setCanceledOnTouchOutside(true);
        getWindow().setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
    }

    private void add(View v,int gap) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1,-2);
        p.bottomMargin = h.dp(gap); content.addView(v,p);
    }

    PageSheet title(String value) {
        TextView heading = h.ui.text(value,22,h.ink(),true);
        if (Build.VERSION.SDK_INT>=28) heading.setAccessibilityHeading(true);
        add(heading,12); super.setTitle(value); return this;
    }
    PageSheet onCancel(DialogInterface.OnCancelListener listener) { setOnCancelListener(listener); return this; }
    PageSheet message(String value) { add(h.ui.text(value,16,h.muted(),false),16); return this; }
    PageSheet view(View v) { add(v,12); return this; }

    PageSheet choices(String[] items,int selected,DialogInterface.OnClickListener click) {
        for (int i=0;i<items.length;i++) {
            int index=i;
            Button b=h.ui.button(items[i],false,()->{ dismiss(); click.onClick(this,index); });
            b.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
            b.setTextColor(h.ink());
            b.setBackground(h.ui.surface(h.surface(),12,false));
            if (i==selected) {
                b.setSelected(true);
                b.setTextColor(h.paper()); b.setBackground(h.ui.surface(h.accent(),12,false));
            }
            add(b,i+1 < items.length ? PageUi.GAP : 0);
        }
        return this;
    }
    PageSheet positive(String label,DialogInterface.OnClickListener click) { return action(0,label,click); }
    PageSheet negative(String label,DialogInterface.OnClickListener click) { return action(1,label,click); }
    private PageSheet action(int i,String label,DialogInterface.OnClickListener click) {
        buttons[i]=h.ui.button(label,i==0,()->{
            dismiss();
            if(click!=null) click.onClick(this,i==0?BUTTON_POSITIVE:BUTTON_NEGATIVE);
        });
        return this;
    }
    Button getButton(int which) { return buttons[which==BUTTON_POSITIVE?0:1]; }

    @Override protected void onStart() {
        super.onStart();
        if (footer.getParent()==null) {
            for (int i=buttons.length-1;i>=0;i--) {
                if (buttons[i]!=null) footer.addView(buttons[i],-2,-2);
            }
            if (footer.getChildCount()>0) {
                footer.setPadding(0,h.dp(PageUi.GAP),0,0);
                content.addView(footer,-1,-2);
            }
        }
        Window window=getWindow();
        int width=h.getWindow().getDecorView().getWidth();
        if(width<=0) width=h.getResources().getDisplayMetrics().widthPixels;
        window.setLayout(Math.min(h.dp(520),width-h.dp(24)),WindowManager.LayoutParams.WRAP_CONTENT);
        WindowManager.LayoutParams attrs=window.getAttributes();
        attrs.y=h.dp(12); attrs.dimAmount=.45f; window.setAttributes(attrs);
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        styleWindow(false);
        if (Build.VERSION.SDK_INT>=31) h.getWindowManager().addCrossWindowBlurEnabledListener(blurListener);

    }
    private void styleWindow(boolean blur) {
        getWindow().setBackgroundDrawable(h.ui.shape(blur ? h.ui.alpha(h.paper(),246) : h.paper(),
                28,h.ui.alpha(h.ink(),40)));
        if (Build.VERSION.SDK_INT>=31) getWindow().setBackgroundBlurRadius(blur?h.dp(PageUi.BLUR):0);
    }
    @Override protected void onStop() {
        if (Build.VERSION.SDK_INT>=31) h.getWindowManager().removeCrossWindowBlurEnabledListener(blurListener);
        super.onStop();
    }
}
