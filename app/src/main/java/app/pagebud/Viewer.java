package app.pagebud;

import android.app.Activity;

import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.view.WindowInsets;
import android.util.SparseArray;
import android.content.res.ColorStateList;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.GestureDetector;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewConfiguration;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.PopupWindow;
import android.widget.TextView;
import java.io.File;
import java.util.WeakHashMap;

/** Continuous, recycled page list backed by the isolated system PDF renderer. */
public final class Viewer {
    private static final WeakHashMap<Activity,Viewer> instances = new WeakHashMap<>();
    private final MainActivity host;
    private final File file;
    private final Runnable back;
    private final PreviewLoader previews;
    private final String name;
    private final SparseArray<Float> ratios = new SparseArray<>();
    private FrameLayout frame, chrome;
    private LinearLayout toolbar, rail;
    private TextView counter;
    private PopupWindow menu;
    private PageList pages;
    private int total, systemFlags, displayedPage=-1;
    private boolean hidden, dragging, touching, moving, disposed;
    private float zoom = 1, pan;
    private long[] offsets;
    private int measuredPages, measuredWidth;
    private int lastPage=-1,lastTop,lastOverscroll;
    private final Runnable settle = this::finishMovement;

    private void movement() {
        if (disposed) return;
        moving = true;
        frame.removeCallbacks(settle);
        showChrome(false);
        rail.setVisibility(View.VISIBLE);
        updateRail();
        scheduleSettle();
    }

    private void scheduleSettle() {
        frame.removeCallbacks(settle);
        if (moving && !touching && !dragging)
            frame.postDelayed(settle, 420);
    }

    private void finishMovement() {
        if (disposed || !moving) return;
        moving = false;
        rail.setVisibility(View.INVISIBLE);
        if (pages != null && current()==0 && !pages.canScrollList(-1) && pages.getScrollY() == 0) showChrome(true);
    }

    public static void show(MainActivity host, File file, String name, Runnable back) {
        dispose(host);
        Viewer viewer = new Viewer(host, file, name, back);
        instances.put(host, viewer);
        viewer.open();
    }
    public static boolean handleBack(Activity activity) {
        Viewer viewer = instances.get(activity);
        if (viewer == null) return false;
        viewer.exit();
        return true;
    }
    public static void dispose(Activity host) {
        Viewer viewer = instances.remove(host);
        if (viewer == null || viewer.disposed) return;
        viewer.disposed = true;
        if (viewer.menu != null) viewer.menu.dismiss();
        viewer.toolbar.animate().cancel();
        viewer.frame.removeCallbacks(viewer.settle);
        viewer.host.getWindow().getDecorView().setSystemUiVisibility(viewer.systemFlags);
        viewer.host.getWindow().setStatusBarColor(Color.TRANSPARENT);
        viewer.host.viewerEdgeToEdge(false);
        viewer.previews.close();
    }
    private Viewer(MainActivity host, File file, String name, Runnable back) {
        this.host = host; this.file = file; this.name = name; this.back = back;
        this.previews = new PreviewLoader(host);
    }
    private int dp(float n) { return host.dp(n); }
    private void exit() { dispose(host); back.run(); }

    private TextView label(String s, int size, int color) {
        TextView text = new TextView(host);
        text.setText(s); text.setTextSize(size); text.setTextColor(color);
        text.setGravity(Gravity.CENTER_VERTICAL);
        return text;
    }
    private void ripple(View target) {
        GradientDrawable mask = new GradientDrawable();
        mask.setShape(GradientDrawable.OVAL);
        mask.setColor(Color.WHITE);
        target.setBackground(new RippleDrawable(ColorStateList.valueOf((host.ink() & 0xffffff) | 0x24000000),
                null, mask));
    }
    private Icon action(LinearLayout row, String symbol, String description, Runnable run) {
        Icon icon = new Icon(symbol, description, run);
        row.addView(icon, dp(PageUi.TOUCH), dp(PageUi.TOUCH));
        return icon;
    }

    private void open() {
        systemFlags = host.getWindow().getDecorView().getSystemUiVisibility();
        host.viewerEdgeToEdge(true);
        frame = new FrameLayout(host);
        frame.setBackgroundColor(host.paper());
        FrameLayout content = new FrameLayout(host);
        frame.addView(content,-1,-1);
        ProgressBar spinner = new ProgressBar(host);
        content.addView(spinner,new FrameLayout.LayoutParams(dp(36),dp(36),Gravity.CENTER));
        chrome = new FrameLayout(host);
        frame.addView(chrome,-1,-1);
        toolbar = new LinearLayout(host);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.setClickable(true);
        toolbar.setBackgroundColor(host.paper());
        action(toolbar,"back","Back",this::exit);
        TextView title = label(name,18,host.ink());
        title.setSingleLine();
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setPadding(dp(8),0,dp(8),0);
        toolbar.addView(title,new LinearLayout.LayoutParams(0,-1,1));
        action(toolbar,"share","Share PDF",() -> host.sharePdf(file,name));
        action(toolbar,"menu","PDF menu",this::openMenu);
        chrome.addView(toolbar,new FrameLayout.LayoutParams(-1,dp(56),Gravity.TOP));

        rail = new LinearLayout(host);
        rail.setGravity(Gravity.CENTER_VERTICAL);
        counter = label("",13,host.ink());
        counter.setGravity(Gravity.CENTER);
        counter.setPadding(dp(10),0,dp(10),0);
        counter.setMinimumHeight(dp(28));
        counter.setBackground(host.ui.shape(host.surface(),-1,0));
        rail.addView(counter);
        FrameLayout handle = new FrameLayout(host);
        handle.setBackground(host.ui.shape(host.surface(),-1,0));
        handle.addView(new Mark(host,"grip",host.ink()),new FrameLayout.LayoutParams(dp(20),dp(20),Gravity.CENTER));
        LinearLayout.LayoutParams grip = new LinearLayout.LayoutParams(dp(36),dp(44));
        grip.leftMargin=dp(4);
        rail.addView(handle,grip);
        rail.setVisibility(View.INVISIBLE);
        chrome.addView(rail,new FrameLayout.LayoutParams(-2,dp(48),Gravity.TOP | Gravity.RIGHT));
        rail.setOnTouchListener(new View.OnTouchListener() {
            float originY, originTop;
            @Override public boolean onTouch(View v, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        dragging = true;
                        pages.smoothScrollBy(0,0);
                        originY = event.getRawY();
                        originTop = rail.getTranslationY();
                        movement();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float progress = Math.max(0, Math.min(1,
                                (originTop + event.getRawY()-originY)/Math.max(1,railTravel())));
                        seek(progress);
                        rail.setTranslationY(progress*railTravel());
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                    case MotionEvent.ACTION_UP:
                        dragging = false;
                        updateRail();
                        scheduleSettle();
                        return true;
                    default: return false;
                }
            }
        });
        frame.setOnApplyWindowInsetsListener((v,i) -> {
            int l=i.getStableInsetLeft(), t=i.getStableInsetTop(), r=i.getStableInsetRight(), b=i.getStableInsetBottom();
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets safe = i.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                l=safe.left; t=safe.top; r=safe.right; b=safe.bottom;
            } else if (Build.VERSION.SDK_INT >= 28 && i.getDisplayCutout()!=null) {
                android.view.DisplayCutout cut = i.getDisplayCutout();
                l=Math.max(l,cut.getSafeInsetLeft()); t=Math.max(t,cut.getSafeInsetTop());
                r=Math.max(r,cut.getSafeInsetRight()); b=Math.max(b,cut.getSafeInsetBottom());
            }
            chrome.setPadding(l,t,r,b);
            content.setPadding(l,0,r,b);
            if (pages != null) pages.setPadding(0,t+dp(56),0,0);
            host.getWindow().setStatusBarColor(host.paper());
            updateRail();
            return i;
        });
        chrome.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> updateRail());
        host.screen(frame);
        frame.requestApplyInsets();

        previews.count(file,(count,error) -> {
            if (disposed) return;
            content.removeAllViews();
            if (count <= 0) {
                TextView message = label(error != null ? error : "This PDF has no pages.",16,host.ink());
                message.setGravity(Gravity.CENTER);
                content.addView(message,-1,-1);
                return;
            }
            total = count;
            pages = new PageList();
            pages.setContentDescription(name);
            pages.setPadding(0,chrome.getPaddingTop()+dp(56),0,0);
            pages.setClipToPadding(false);
            pages.setDivider(null);
            offsets = new long[count+1];
            pages.setVerticalScrollBarEnabled(false);
            pages.setCacheColorHint(0);
            pages.setAdapter(new PageAdapter());
            content.addView(pages,-1,-1);
            pages.setOnScrollListener(new AbsListView.OnScrollListener() {
                public void onScrollStateChanged(AbsListView view,int state) {
                    if (state != SCROLL_STATE_IDLE) movement();
                    else scheduleSettle();
                }
                public void onScroll(AbsListView view,int first,int shown,int all) {
                    updateRail();
                    View row=view.getChildAt(0);
                    if (row!=null && (first!=lastPage || row.getTop()!=lastTop || view.getScrollY()!=lastOverscroll)) {
                        lastPage=first;
                        lastTop=row.getTop();
                        lastOverscroll=view.getScrollY();
                        if (moving) scheduleSettle();
                    }
                }
            });
        });
    }

    private void openMenu() {
        LinearLayout items = new LinearLayout(host);
        items.setOrientation(LinearLayout.VERTICAL);
        items.setPadding(dp(4),dp(4),dp(4),dp(4));
        menu = new PopupWindow(items,dp(192),-2,true);
        menu.setBackgroundDrawable(host.ui.shape(host.surface(),16,host.ui.alpha(host.ink(),32)));
        menu.setOutsideTouchable(true);
        menu.setElevation(dp(4));
        for (String option : new String[]{"Download PDF","Open PDF"}) {
            android.widget.Button item = host.ui.button(option,false,() -> {
                menu.dismiss();
                if (option.equals("Open PDF")) host.pickViewer();
                else {
                    String base=name.replaceFirst("(?i)\\.pdf$","");
                    host.save(file,base.substring(0,Math.min(base.length(),156))+".pdf",null);
                }
            });
            item.setBackground(host.ui.surface(Color.TRANSPARENT,12,false));
            item.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            items.addView(item,-1,-2);
        }
        menu.showAsDropDown(toolbar,-dp(8),0,Gravity.RIGHT);
    }

    private int railTravel() {
        return Math.max(0,chrome.getHeight()-chrome.getPaddingTop()-chrome.getPaddingBottom()-dp(48));
    }

    private int scaledWidth() { return Math.max(1,Math.round(width()*zoom)); }
    private int imageHeight(int page,int width) {
        return (int)Math.max(dp(32),Math.min(16000,width*ratios.get(page,1.414f)));
    }
    // Unrendered pages use the adapter's estimated height. Measured ratios refine the same index.
    private long scrollRange() {
        int width = scaledWidth();
        if (width != measuredWidth) { measuredWidth=width; measuredPages=0; }
        while (measuredPages < total) {
            int p = measuredPages++;
            offsets[p+1] = offsets[p]+imageHeight(p,width)+dp(2);
        }
        return Math.max(0,offsets[total]-pages.getHeight()+pages.getPaddingTop());
    }

    private void seek(float fraction) {
        long offset = Math.round(fraction*(double)scrollRange());
        int index = java.util.Arrays.binarySearch(offsets,offset);
        if (index < 0) index = -index-2;
        index = Math.min(total-1,Math.max(0,index));
        pages.setSelectionFromTop(index,(int)(offsets[index]-offset));
    }

    private void updateRail() {
        if (pages == null || pages.getChildCount()==0 || total==0) return;
        int first = current();
        long range = scrollRange();
        long offset = offsets[first]+pages.getPaddingTop()-pages.getChildAt(0).getTop();
        int reading = first;
        for (int i=0; i<pages.getChildCount(); i++) {
            if (pages.getChildAt(i).getBottom()>pages.getHeight()/2) { reading=first+i; break; }
        }
        if (offset >= range && range>0) reading=total-1;
        if (reading!=displayedPage) {
            displayedPage=reading;
            counter.setText((reading+1)+"/"+total);
            rail.setContentDescription("Page "+(reading+1)+" of "+total);
        }
        if (!dragging) rail.setTranslationY(railTravel()*Math.max(0,Math.min(1,offset/(float)Math.max(1,range))));
    }

    private int current() { return pages == null ? 0 : pages.getFirstVisiblePosition(); }
    private void go(int index) {
        if (index>=0 && index<total) pages.setSelectionFromTop(index,0);
    }
    private void toggleToolbar() {
        frame.removeCallbacks(settle);
        moving = false;
        rail.setVisibility(View.INVISIBLE);
        showChrome(hidden);
    }
    private void showChrome(boolean visible) {
        if (hidden == !visible || disposed) return;
        hidden = !visible;
        toolbar.animate().cancel();
        toolbar.setVisibility(View.VISIBLE);
        toolbar.setImportantForAccessibility(visible ? View.IMPORTANT_FOR_ACCESSIBILITY_AUTO :
                View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        host.getWindow().getDecorView().setSystemUiVisibility(visible ? systemFlags : systemFlags |
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        toolbar.animate().alpha(visible ? 1 : 0).translationY(visible ? 0 : -dp(24))
                .setDuration(160).withEndAction(() -> {
                    if (hidden && !disposed) toolbar.setVisibility(View.INVISIBLE);
                }).start();
    }

    private int width() {
        int available = pages.getWidth();
        if (available == 0) available = frame.getWidth();
        if (available == 0) available = host.getResources().getDisplayMetrics().widthPixels;
        return Math.max(1, available-pages.getPaddingLeft()-pages.getPaddingRight());
    }
    private void resize(float proposed, float focusX, float focusY, boolean refresh) {
        if (pages == null) return;
        float old = zoom;
        float next = Math.min(4,Math.max(1,proposed));
        int pos = pages.pointToPosition((int)Math.min(width()-1,Math.max(0,focusX)), (int)focusY);
        if (pos < 0) pos = current();
        View anchor = pages.getChildAt(pos-current());
        int top = anchor == null ? 0 : anchor.getTop();
        zoom = next;
        pan = Math.max(0,Math.min(width()*(zoom-1), (pan+focusX)*zoom/old-focusX));
        for (int i=0; i<pages.getChildCount(); i++) ((PageRow)pages.getChildAt(i)).size();
        pages.setSelectionFromTop(pos,(int)(focusY-(focusY-top)*zoom/old)-pages.getPaddingTop());
        if (refresh) for (int i=0; i<pages.getChildCount(); i++) ((PageRow)pages.getChildAt(i)).load();
    }

    private final class PageList extends ListView {
        final GestureDetector taps;
        final ScaleGestureDetector scale;
        final int touchSlop;
        float lastX, downX, downY;
        boolean pinching, pageSwipe, verticalScroll;
        PageList() {
            super(host);
            taps = new GestureDetector(host,new GestureDetector.SimpleOnGestureListener() {
                @Override public boolean onDown(MotionEvent e) { return true; }
                @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                    if (!disposed && !pinching && !pageSwipe && !verticalScroll) {
                        performClick();
                    }
                    return true;
                }
                @Override public boolean onDoubleTap(MotionEvent e) {
                    if (!disposed) resize(zoom > 1.01f ? 1 : 2,e.getX(),e.getY(),true);
                    return true;
                }
            });
            setClickable(true);
            touchSlop = ViewConfiguration.get(host).getScaledTouchSlop();
            scale = new ScaleGestureDetector(host, new ScaleGestureDetector.SimpleOnScaleGestureListener(){
                @Override public boolean onScaleBegin(ScaleGestureDetector d) { return true; }
                @Override public boolean onScale(ScaleGestureDetector d) {
                    resize(zoom*d.getScaleFactor(),d.getFocusX(),d.getFocusY(),false); return true;
                }
                @Override public void onScaleEnd(ScaleGestureDetector d) {
                    resize(zoom,d.getFocusX(),d.getFocusY(),true);
                }
            });
            scale.setQuickScaleEnabled(false);
        }
        @Override public boolean performClick() {
            if (disposed) return false;
            super.performClick();
            toggleToolbar();
            return true;
        }
        @Override public boolean onGenericMotionEvent(MotionEvent event) {
            boolean handled=super.onGenericMotionEvent(event);
            if (handled && event.getActionMasked()==MotionEvent.ACTION_SCROLL) movement();
            return handled;
        }
        @Override public boolean onKeyDown(int key,KeyEvent event) {
            boolean handled=super.onKeyDown(key,event);
            if (handled && (key==KeyEvent.KEYCODE_DPAD_UP || key==KeyEvent.KEYCODE_DPAD_DOWN ||
                    key==KeyEvent.KEYCODE_PAGE_UP || key==KeyEvent.KEYCODE_PAGE_DOWN)) movement();
            return handled;
        }
        @Override public boolean onKeyUp(int key,KeyEvent event) {
            if (key==KeyEvent.KEYCODE_ENTER || key==KeyEvent.KEYCODE_DPAD_CENTER)
                return performClick();
            return super.onKeyUp(key,event);
        }
        @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
            super.onSizeChanged(width,height,oldWidth,oldHeight);
            if (width == oldWidth && height == oldHeight || width <= 0) return;
            post(() -> {
                if (disposed) return;
                pan = Math.min(pan, Viewer.this.width()*(zoom-1));
                for (int i=0; i<getChildCount(); i++) {
                    PageRow row = (PageRow)getChildAt(i);
                    row.size();
                    int wanted = Math.min(RenderService.MAX_WIDTH, Math.round(Viewer.this.width()*zoom));
                    if (row.requestedWidth != wanted) row.load();
                }
            });
        }
        private void cancelListTouch(MotionEvent event) {
            MotionEvent cancel = MotionEvent.obtain(event);
            cancel.setAction(MotionEvent.ACTION_CANCEL);
            super.onTouchEvent(cancel);
            cancel.recycle();
        }
        @Override public boolean onTouchEvent(MotionEvent e) {
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                touching = true;
                frame.removeCallbacks(settle);

                pinching = false;
                pageSwipe = false;
                verticalScroll = false;
                lastX = downX = e.getX();
                downY = e.getY();
            }
            if (action == MotionEvent.ACTION_POINTER_DOWN && !pinching) {
                pinching=true;
                if (!pageSwipe) cancelListTouch(e);
                pageSwipe = false;
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                touching = false;
                scheduleSettle();
            } else if (action == MotionEvent.ACTION_MOVE &&
                    (Math.abs(e.getX()-downX)>touchSlop || Math.abs(e.getY()-downY)>touchSlop || pinching)) {
                movement();
            }
            taps.onTouchEvent(e);
            scale.onTouchEvent(e);
            if (pinching) return true;
            float dx = e.getX() - downX, dy = e.getY() - downY;
            if (action == MotionEvent.ACTION_MOVE && zoom == 1f && !pageSwipe && !verticalScroll) {
                if (Math.abs(dx) > touchSlop && Math.abs(dx) > 1.5f * Math.abs(dy)) {
                    pageSwipe = true;
                    cancelListTouch(e);
                } else if (Math.abs(dy) > touchSlop) {
                    verticalScroll = true;
                }
            }
            if (pageSwipe) {
                if (action == MotionEvent.ACTION_UP &&
                        Math.abs(dx) >= Math.max(dp(48), Math.min(dp(96), getWidth() * 0.16f))) {
                    go(current() + (dx < 0 ? 1 : -1));
                }
                return true;
            }
            if (zoom>1 && action == MotionEvent.ACTION_MOVE) {
                pan = Math.max(0,Math.min(width()*(zoom-1),pan+lastX-e.getX()));
                for (int i=0;i<getChildCount();i++) ((PageRow)getChildAt(i)).position();
            }
            lastX=e.getX();
            return super.onTouchEvent(e);
        }
    }

    private final class PageAdapter extends BaseAdapter {
        public int getCount() { return total; }
        public Object getItem(int p) { return p; }
        public long getItemId(int p) { return p; }
        @Override public View getView(int p, View recycled, ViewGroup parent) {
            PageRow row = recycled == null ? new PageRow() : (PageRow)recycled;
            row.page = p;
            row.setContentDescription("Page " + (p+1));
            row.error.setVisibility(View.GONE); row.size(); row.load();
            return row;
        }
    }
    private final class PageRow extends FrameLayout {
        final ImageView image;
        final TextView error;
        int page, requestedWidth;
        PageRow() {
            super(host);
            image = new ImageView(host); image.setBackgroundColor(0xffffffff);
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
            addView(image, new LayoutParams(1,1));
            error = label("",14,host.ink()); error.setBackgroundColor(host.paper());
            error.setGravity(Gravity.CENTER); addView(error,-1,-1);
        }
        void position() { image.setTranslationX(-pan); }
        void size() {
            int width = scaledWidth();
            int height = imageHeight(page,width);
            LayoutParams ip = (LayoutParams)image.getLayoutParams();
            if (ip.width!=width || ip.height!=height) {
                ip.width=width; ip.height=height; image.setLayoutParams(ip);
            }
            position();
            ViewGroup.LayoutParams row = getLayoutParams();
            int rowHeight = height + dp(2);
            if (row == null || row.height != rowHeight)
                setLayoutParams(new AbsListView.LayoutParams(-1, rowHeight));
        }
        void load() {
            int p=page;
            requestedWidth = Math.max(1,Math.min(RenderService.MAX_WIDTH,Math.round(Viewer.this.width()*zoom)));
            previews.load(file, p, requestedWidth, image, (w,h,failure) -> {
                if (p != page || disposed) return;
                if (failure != null) { error.setText(failure); error.setVisibility(View.VISIBLE); return; }
                error.setVisibility(View.GONE);
                float ratio=h/(float)w;
                if (ratios.get(p,1.414f)!=ratio) {
                    ratios.put(p,ratio);
                    measuredPages=Math.min(measuredPages,p);
                }
                size();
            });
        }
    }
    private final class Icon extends FrameLayout {
        Icon(String symbol,String description,Runnable action) {
            super(host);
            addView(new Mark(host,symbol,host.ink()),new LayoutParams(dp(PageUi.ICON),dp(PageUi.ICON),Gravity.CENTER));
            setContentDescription(description);
            setTooltipText(description);
            setFocusable(true);
            ripple(this);
            setOnClickListener(v -> action.run());
        }
        @Override public CharSequence getAccessibilityClassName() {
            return android.widget.Button.class.getName();
        }
    }
}
