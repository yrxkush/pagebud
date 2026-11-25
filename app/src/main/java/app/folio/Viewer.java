package app.folio;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.InputType;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.WindowInsets;
import android.view.accessibility.AccessibilityManager;
import android.util.SparseArray;
import android.content.res.ColorStateList;
import android.graphics.Outline;
import android.graphics.drawable.RippleDrawable;
import android.view.ViewOutlineProvider;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewConfiguration;
import android.view.animation.DecelerateInterpolator;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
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
    private FrameLayout frame;
    private FrameLayout chrome;
    private LinearLayout rail, overview;
    private View exitFull, overviewButton;
    private Glass backGroup, shareGroup, toolGroup;
    private int displayedPage = -1, transition;
    private int samplePage, sampleTop, sampleOverscroll;
    private boolean hidden, dragging, touching, settlePending;
    private boolean full, disposed;
    private final Runnable settle = this::checkSettled;

    // Native flings and edge springs can stop without a final IDLE callback.
    private void scheduleSettle() {
        if (!hidden || full || disposed || dragging || touching || pages == null) return;
        if (settlePending && samplePage == current() && sampleTop == firstTop()
                && sampleOverscroll == pages.getScrollY()) return;
        frame.removeCallbacks(settle);
        settlePending = true;
        samplePage = current();
        sampleTop = firstTop();
        sampleOverscroll = pages.getScrollY();
        frame.postDelayed(settle,120);
    }

    private int firstTop() {
        View first = pages.getChildAt(0);
        return first == null ? 0 : first.getTop();
    }

    private void checkSettled() {
        settlePending = false;
        if (disposed || full || touching || dragging || overview != null) return;
        if (current() == samplePage && firstTop() == sampleTop && pages.getScrollY() == sampleOverscroll)
            showChrome(true);
        else scheduleSettle();
    }
    private TextView counter;
    private PageList pages;
    private int total, systemFlags;
    private float zoom = 1, pan;
    private AlertDialog dialog;

    public static void show(MainActivity host, File file, String name, Runnable back) {
        dispose(host);
        Viewer viewer = new Viewer(host, file, name, back);
        instances.put(host, viewer);
        viewer.open();
    }
    public static boolean handleBack(Activity activity) {
        Viewer viewer = instances.get(activity);
        if (viewer == null) return false;
        if (viewer.overview != null) viewer.closeOverview();
        else if (viewer.full) viewer.manualFull(false);
        else viewer.exit();
        return true;
    }
    public static void dispose(Activity host) {
        Viewer viewer = instances.remove(host);
        if (viewer == null || viewer.disposed) return;
        viewer.disposed = true;
        if (viewer.dialog != null) viewer.dialog.dismiss();
        viewer.frame.removeCallbacks(viewer.settle);
        viewer.host.getWindow().getDecorView().setSystemUiVisibility(viewer.systemFlags);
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
        row.addView(icon, dp(48), dp(48));
        return icon;
    }

    private FrameLayout.LayoutParams floating(int gravity) {
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(-2,-2,gravity);
        p.setMargins(dp(14),dp(14),dp(14),dp(14));
        return p;
    }

    private void open() {
        systemFlags = host.getWindow().getDecorView().getSystemUiVisibility();
        host.viewerEdgeToEdge(true);
        frame = new FrameLayout(host);
        frame.setBackgroundColor(host.surface());
        FrameLayout content = new FrameLayout(host);
        frame.addView(content,-1,-1);
        ProgressBar spinner = new ProgressBar(host);
        content.addView(spinner,new FrameLayout.LayoutParams(dp(36),dp(36),Gravity.CENTER));
        chrome = new FrameLayout(host);
        chrome.setClipToPadding(false);
        frame.addView(chrome,-1,-1);
        backGroup = new Glass();
        action(backGroup,"back","Back",this::exit);
        chrome.addView(backGroup,floating(Gravity.TOP | Gravity.LEFT));
        shareGroup = new Glass();
        action(shareGroup,"share","Share PDF",() -> host.sharePdf(file,name));
        overviewButton = action(shareGroup,"overview","Browse page thumbnails",this::thumbnails);
        chrome.addView(shareGroup,floating(Gravity.TOP | Gravity.RIGHT));

        toolGroup = new Glass(4);
        action(toolGroup,"previous","Previous page",() -> go(current()-1));
        action(toolGroup,"next","Next page",() -> go(current()+1));
        action(toolGroup,"zoom","Change zoom",() -> resize(zoom > 1.01f ? 1 : 2,
                pages.getWidth()/2f,pages.getHeight()/2f,true));
        action(toolGroup,"expand","Full screen",() -> manualFull(true));
        chrome.addView(toolGroup,floating(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));
        toolGroup.setVisibility(View.GONE);
        Glass escape = new Glass();
        action(escape,"collapse","Exit full screen",() -> manualFull(false));
        exitFull = escape;
        chrome.addView(escape,floating(Gravity.TOP | Gravity.LEFT));
        escape.setVisibility(View.GONE);

        rail = new Glass(8);
        counter = label("",12,host.ink());
        counter.setGravity(Gravity.CENTER);
        counter.setMinWidth(dp(48));
        counter.setPadding(dp(10),0,dp(10),0);
        counter.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
        GradientDrawable grip = new GradientDrawable();
        grip.setColor((host.ink() & 0xffffff) | 0x80000000);
        grip.setCornerRadius(dp(1));
        grip.setBounds(0,0,dp(2),dp(12));
        counter.setCompoundDrawablePadding(dp(8));
        counter.setCompoundDrawables(null,null,grip,null);
        rail.addView(counter,-2,dp(48));
        counter.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        rail.setFocusable(true);
        rail.setTooltipText("Drag to navigate or tap to go to page");
        rail.setOnClickListener(v -> jump());
        rail.setForeground(new RippleDrawable(ColorStateList.valueOf((host.ink() & 0xffffff) | 0x24000000),
                null, rounded(Color.WHITE,Color.TRANSPARENT,24)));
        rail.setOnTouchListener(new View.OnTouchListener() {
            float startY, startTop;
            boolean moved;
            @Override public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        startY = e.getRawY();
                        startTop = rail.getTranslationY();
                        frame.removeCallbacks(settle);
                        settlePending = false;
                        dragging = true;
                        v.setPressed(true);
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float delta = e.getRawY()-startY;
                        if (!moved && Math.abs(delta) < ViewConfiguration.get(host).getScaledTouchSlop()) return true;
                        moved = true;
                        float fraction = Math.max(0,Math.min(1,(startTop+delta)/Math.max(1,railTravel())));
                        int target = Math.round(fraction*(total-1));
                        rail.setTranslationY(fraction*railTravel());
                        pages.setSelectionFromTop(target,0);
                        updateCounter(target);
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        v.setPressed(false);
                        dragging = false;
                        scheduleSettle();
                        rail.post(Viewer.this::updateRail);
                        if (!moved && e.getActionMasked() == MotionEvent.ACTION_UP) v.performClick();
                        return true;
                    default: return true;
                }
            }
        });
        FrameLayout.LayoutParams rp = floating(Gravity.TOP | Gravity.RIGHT);
        rp.topMargin = dp(14)+dp(48)+dp(8);
        chrome.addView(rail,rp);
        rail.setVisibility(View.GONE);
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
            if (overview != null) overview.setPadding(l,t,r,b);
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
            pages.setDivider(null);
            pages.setVerticalScrollBarEnabled(false);
            pages.setCacheColorHint(0);
            pages.setAdapter(new PageAdapter());
            content.addView(pages,-1,-1);
            rail.setVisibility(View.VISIBLE);
            toolGroup.setVisibility(View.VISIBLE);
            pages.setOnScrollListener(new AbsListView.OnScrollListener() {
                public void onScrollStateChanged(AbsListView view,int state) {
                    if (state != SCROLL_STATE_IDLE && !dragging && overview == null) showChrome(false);
                    scheduleSettle();
                }
                public void onScroll(AbsListView view,int first,int shown,int all) {
                    updateRail();
                    scheduleSettle();
                }
            });
        });
    }

    private int railTravel() {
        // Both ends leave a full action row plus its margin and an 8dp gap.
        int endClearance = dp(14) + dp(48) + dp(8);
        return Math.max(0,chrome.getHeight()-chrome.getPaddingTop()-chrome.getPaddingBottom()
                -2*endClearance-dp(48));
    }

    private void updateCounter(int index) {
        if (index == displayedPage) return;
        displayedPage = index;
        counter.setText((index+1)+"/"+total);
        rail.setContentDescription("Page "+(index+1)+" of "+total+". Drag to navigate or tap to go to page");
    }

    private void updateRail() {
        if (pages == null || dragging) return;
        int first = current();
        updateCounter(first);
        refreshGlass();
        View row = pages.getChildAt(0);
        float partial = row == null ? 0 : Math.max(0,-row.getTop())/(float)Math.max(1,row.getHeight());
        rail.setTranslationY(railTravel()*Math.min(1,(first+partial)/Math.max(1,total-1)));
    }

    private int current() { return pages == null ? 0 : pages.getFirstVisiblePosition(); }
    private void go(int index) {
        if (pages == null || index < 0 || index >= total) return;
        int previous = current();
        pages.setSelectionFromTop(index, 0);
        if (previous != index && ValueAnimator.areAnimatorsEnabled()) {
            pages.animate().cancel();
            pages.setAlpha(0.88f);
            pages.setTranslationX(index > previous ? dp(10) : -dp(10));
            pages.animate().alpha(1f).translationX(0f).setDuration(200)
                    .setInterpolator(new DecelerateInterpolator()).start();
        }
    }
    private void jump() {
        if (total <= 0) return;
        EditText input = new EditText(host);
        input.setSingleLine(); input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setText(String.valueOf(current()+1)); input.selectAll();
        input.setContentDescription("Page number from 1 to " + total);
        FrameLayout holder = new FrameLayout(host); holder.setPadding(dp(24),dp(8),dp(24),0);
        holder.addView(input,-1,-2);
        dialog = new AlertDialog.Builder(host).setTitle("Go to page").setMessage("Page 1 to " + total)
                .setView(holder).setNegativeButton("Cancel",null).setPositiveButton("Go",null).create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            int number;
            try { number = Integer.parseInt(input.getText().toString()); }
            catch (NumberFormatException bad) { number=0; }
            if (number < 1 || number > total) { input.setError("Enter a page from 1 to " + total); return; }
            go(number-1); dialog.dismiss();
        });
    }

    private void manualFull(boolean enable) {
        full = enable;
        showChrome(!enable);
        exitFull.setVisibility(enable ? View.VISIBLE : View.GONE);
        (enable ? exitFull : toolGroup).requestFocus();
    }

    private void showChrome(boolean visible) {
        AccessibilityManager accessibility = host.getSystemService(AccessibilityManager.class);
        if (!visible && !full && accessibility != null && accessibility.isTouchExplorationEnabled()) return;
        if (hidden == !visible || overview != null) return;
        hidden = !visible;
        int generation = ++transition;
        host.getWindow().getDecorView().setSystemUiVisibility(visible ? systemFlags : systemFlags |
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        for (View group : new View[]{backGroup,shareGroup,toolGroup,rail}) {
            group.animate().cancel();
            group.setVisibility(View.VISIBLE);
            if (visible) group.invalidate();
            group.setImportantForAccessibility(visible ? View.IMPORTANT_FOR_ACCESSIBILITY_AUTO :
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            group.animate().alpha(visible ? 1 : 0).scaleX(visible ? 1 : .96f).scaleY(visible ? 1 : .96f)
                    .translationX(visible ? 0 : group == backGroup ? -dp(8) : dp(8))
                    .setDuration(200).withEndAction(() -> {
                        if (generation == transition && hidden && !disposed) group.setVisibility(View.INVISIBLE);
                    }).start();
        }
    }

    private void closeOverview() {
        pages.setVisibility(View.VISIBLE);
        LinearLayout panel = overview;
        if (panel == null) return;
        panel.animate().cancel();
        panel.animate().alpha(0).translationY(dp(12)).scaleX(.99f).scaleY(.99f).setDuration(180)
                .withEndAction(() -> {
                    frame.removeView(panel);
                    overview = null;
                    chrome.setVisibility(View.VISIBLE);
                    pages.setVisibility(View.VISIBLE);
                    overviewButton.requestFocus();
                }).start();
    }

    private void thumbnails() {
        if (total <= 0 || overview != null) return;
        int selected = current();
        overview = new LinearLayout(host);
        overview.setOrientation(LinearLayout.VERTICAL);
        overview.setBackgroundColor(host.paper());
        overview.setPadding(chrome.getPaddingLeft(),chrome.getPaddingTop(),chrome.getPaddingRight(),chrome.getPaddingBottom());
        overview.setClickable(true);
        LinearLayout heading = new LinearLayout(host);
        action(heading,"back","Close page overview",this::closeOverview);
        heading.addView(label("Pages",20,host.ink()),-2,dp(48));
        overview.addView(heading,-1,-2);
        GridView grid = new GridView(host);
        grid.setNumColumns(GridView.AUTO_FIT); grid.setColumnWidth(dp(92));
        grid.setPadding(dp(12),dp(8),dp(12),dp(8)); grid.setHorizontalSpacing(dp(8)); grid.setVerticalSpacing(dp(8));
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setAdapter(new BaseAdapter() {
            public int getCount() { return total; }
            public Object getItem(int p) { return p; }
            public long getItemId(int p) { return p; }
            public View getView(int p, View recycled, ViewGroup parent) {
                LinearLayout cell;
                if (recycled == null) {
                    cell = new LinearLayout(host);
                    cell.setOrientation(LinearLayout.VERTICAL);
                    ImageView thumb = new ImageView(host);
                    thumb.setScaleType(ImageView.ScaleType.FIT_CENTER);
                    cell.addView(thumb,-1,dp(112));
                    TextView number = label("",13,host.ink()); number.setGravity(Gravity.CENTER);
                    cell.addView(number,-1,dp(27));
                } else cell = (LinearLayout)recycled;
                ImageView thumb = (ImageView)cell.getChildAt(0);
                ((TextView)cell.getChildAt(1)).setText(String.valueOf(p+1));
                cell.setBackground(rounded(p == selected ? host.surface() : host.paper(),
                        p == selected ? host.accent() : Color.TRANSPARENT,12));
                cell.setSelected(p == selected);
                cell.setContentDescription("Page " + (p+1) + (p == selected ? ", current page" : ""));
                cell.setOnClickListener(v -> { go(p); closeOverview(); });
                previews.load(file,p,dp(110),thumb);
                return cell;
            }
        });
        grid.setOnItemClickListener((parent,v,pos,id) -> { go(pos); closeOverview(); });
        overview.addView(grid,-1,-1);
        chrome.setVisibility(View.INVISIBLE);
        pages.setVisibility(View.INVISIBLE);
        frame.addView(overview,-1,-1);
        overview.setAlpha(0);
        overview.setTranslationY(dp(12));
        overview.animate().alpha(1).translationY(0).setDuration(210).start();
        grid.setSelection(selected);
        grid.requestFocus();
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
        final ScaleGestureDetector scale;
        final int touchSlop;
        float lastX, downX, downY;
        boolean pinching, pageSwipe, verticalScroll;
        PageList() {
            super(host);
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
        @Override protected void onOverScrolled(int x,int y,boolean clampedX,boolean clampedY) {
            super.onOverScrolled(x,y,clampedX,clampedY);
            if (y != sampleOverscroll) scheduleSettle();
        }
        @Override public boolean onTouchEvent(MotionEvent e) {
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                touching = true;
                frame.removeCallbacks(settle);
                settlePending = false;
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
                showChrome(false);
            }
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
            Float ratio = ratios.get(page);
            int width = Math.max(1,Math.round(Viewer.this.width()*zoom));
            int height = (int)Math.max(dp(32),Math.min(16000,width*(ratio==null ? 1.414f : ratio)));
            LayoutParams ip = (LayoutParams)image.getLayoutParams();
            if (ip.width!=width || ip.height!=height) {
                ip.width=width; ip.height=height; image.setLayoutParams(ip);
            }
            position();
            ViewGroup.LayoutParams row = getLayoutParams();
            int rowHeight = height + dp(2);
            if (page == total - 1) {
                // Let the last page align at the top even when it is a short landscape sheet.
                rowHeight = Math.max(rowHeight, pages.getHeight()-pages.getPaddingTop()-pages.getPaddingBottom());
            }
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
                refreshGlass();
                ratios.put(p, h/(float)w);
                size();
            });
        }
    }
    private GradientDrawable rounded(int fill,int border,int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(dp(radius));
        shape.setStroke(dp(1),border);
        return shape;
    }

    private void refreshGlass() {
        if (chrome == null || hidden || overview != null) return;
        for (int i=0;i<chrome.getChildCount();i++) chrome.getChildAt(i).invalidate();
    }

    /** Sample only decoded page pixels beneath each capsule, on the hardware canvas. */
    private final class Glass extends LinearLayout {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int verticalInset;
        private final boolean dark = Color.luminance(host.paper()) < .5f;
        private Backdrop backdrop;
        Glass() { this(0); }
        Glass(int insetDp) {
            super(host);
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
            boolean blur = Build.VERSION.SDK_INT >= 31 && canvas.isHardwareAccelerated() && pages != null;
            if (blur) {
                if (backdrop == null) backdrop = new Backdrop(dp(10));
                backdrop.draw(canvas,this);
            }
            int alpha = dark ? (blur ? 153 : 171) : (blur ? 107 : 161);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor((host.paper() & 0xffffff) | (alpha << 24));
            canvas.drawRoundRect(0,verticalInset,getWidth(),getHeight()-verticalInset,radius(),radius(),paint);
            float stroke = host.getResources().getDisplayMetrics().density;
            float half = stroke/2;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(stroke);
            paint.setColor(dark ? 0x55ffffff : 0x30182c24);
            canvas.drawRoundRect(half,verticalInset+half,getWidth()-half,getHeight()-verticalInset-half,
                    radius()-half,radius()-half,paint);
        }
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
                for (int i=0;i<pages.getChildCount();i++) {
                    ImageView image = ((PageRow)pages.getChildAt(i)).image;
                    Drawable drawable = image.getDrawable();
                    if (!(drawable instanceof BitmapDrawable)) continue;
                    image.getLocationInWindow(page);
                    int x=page[0]-capsule[0], y=page[1]-capsule[1];
                    if (x>=w+bleed || y>=h+bleed || x+image.getWidth()<=-bleed || y+image.getHeight()<=-bleed) continue;
                    int save = recording.save();
                    recording.translate(x,y);
                    recording.concat(image.getImageMatrix());
                    drawable.draw(recording);
                    recording.restoreToCount(save);
                }
            } finally { node.endRecording(); }
            canvas.drawRenderNode(node);
        }
    }

    private final class Icon extends FrameLayout {
        Icon(String symbol,String description,Runnable action) {
            super(host);
            addView(new Mark(host,symbol,host.ink()),new LayoutParams(dp(20),dp(20),Gravity.CENTER));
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
