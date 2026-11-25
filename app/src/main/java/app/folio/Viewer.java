package app.folio;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.text.InputType;
import android.text.TextUtils;
import android.util.SparseArray;
import android.util.TypedValue;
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
    private LinearLayout layout, header, toolbar;
    private TextView counter;
    private Icon leaveFull;
    private PageList pages;
    private int total, systemFlags;
    private boolean full, disposed;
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
        if (viewer.full) viewer.fullscreen(false);
        else viewer.exit();
        return true;
    }
    public static void dispose(Activity host) {
        Viewer viewer = instances.remove(host);
        if (viewer == null || viewer.disposed) return;
        viewer.disposed = true;
        if (viewer.dialog != null) viewer.dialog.dismiss();
        if (viewer.full) viewer.fullscreen(false);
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
        TypedValue value = new TypedValue();
        if (host.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, value, true))
            target.setBackgroundResource(value.resourceId);
    }
    private Icon action(LinearLayout row, String symbol, String description, Runnable run) {
        Icon icon = new Icon(symbol, description, run);
        row.addView(icon, dp(48), dp(48));
        return icon;
    }

    private void open() {
        frame = new FrameLayout(host);
        frame.setBackgroundColor(host.paper());
        layout = new LinearLayout(host);
        layout.setOrientation(LinearLayout.VERTICAL);
        frame.addView(layout, -1, -1);
        header = new LinearLayout(host);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(4), 0, dp(4), 0);
        layout.addView(header, -1, dp(56));
        action(header, "back", "Back", this::exit);
        TextView title = label(name, 18, host.ink());
        title.setSingleLine(); title.setEllipsize(TextUtils.TruncateAt.END);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setPadding(dp(4),0,dp(8),0);
        header.addView(title, new LinearLayout.LayoutParams(0, -1, 1));
        action(header, "share", "Share PDF", () -> host.sharePdf(file, name));
        action(header, "expand", "Full screen", () -> fullscreen(true));

        FrameLayout content = new FrameLayout(host);
        content.setBackgroundColor(host.surface());
        layout.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
        ProgressBar spinner = new ProgressBar(host);
        content.addView(spinner, new FrameLayout.LayoutParams(dp(36), dp(36), Gravity.CENTER));
        toolbar = new LinearLayout(host);
        toolbar.setGravity(Gravity.CENTER);
        layout.addView(toolbar, -1, dp(56));
        action(toolbar, "grid", "Browse page thumbnails", this::thumbnails);
        action(toolbar, "previous", "Previous page", () -> go(current() - 1));
        counter = label("Opening…", 15, host.ink());
        counter.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        counter.setGravity(Gravity.CENTER);
        counter.setContentDescription("Go to page"); ripple(counter);
        counter.setOnClickListener(v -> jump());
        toolbar.addView(counter, new LinearLayout.LayoutParams(0, dp(48), 1));
        action(toolbar, "next", "Next page", () -> go(current() + 1));
        action(toolbar, "zoom", "Change zoom", () -> {
            if (pages != null) resize(zoom > 1.01f ? 1 : 2, pages.getWidth()/2f, pages.getHeight()/2f, true);
        });
        leaveFull = new Icon("collapse", "Exit full screen", () -> fullscreen(false));
        leaveFull.setBackgroundColor(host.paper());
        FrameLayout.LayoutParams overlay = new FrameLayout.LayoutParams(dp(48),dp(48),Gravity.RIGHT|Gravity.TOP);
        overlay.setMargins(dp(8),dp(8),dp(8),dp(8));
        frame.addView(leaveFull, overlay);
        leaveFull.setVisibility(View.GONE);
        host.screen(frame);

        previews.count(file, (count, error) -> {
            if (disposed) return;
            content.removeAllViews();
            if (count <= 0) {
                toolbar.setVisibility(View.GONE);
                TextView message = label(error != null ? error : "This PDF has no pages.", 16, host.ink());
                message.setGravity(Gravity.CENTER); message.setPadding(dp(32),0,dp(32),0);
                content.addView(message,-1,-1); return;
            }
            total = count;
            pages = new PageList();
            pages.setDivider(null); pages.setCacheColorHint(0); pages.setPadding(dp(8),dp(6),dp(8),dp(6));
            pages.setAdapter(new PageAdapter());
            pages.setOnScrollListener(new AbsListView.OnScrollListener() {
                @Override public void onScrollStateChanged(AbsListView view, int state) {}
                @Override public void onScroll(AbsListView view, int first, int shown, int all) {
                    counter.setText((first+1) + " / " + total);
                    counter.setContentDescription("Page " + (first+1) + " of " + total + ". Go to page");
                }
            });
            content.addView(pages,-1,-1);
        });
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
            pages.animate().alpha(1f).translationX(0f).setDuration(160)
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

    @SuppressWarnings("deprecation")
    private void fullscreen(boolean enable) {
        if (full == enable) return;
        full = enable;
        View decor = host.getWindow().getDecorView();
        if (enable) {
            systemFlags = decor.getSystemUiVisibility();
            decor.setSystemUiVisibility(systemFlags | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        } else decor.setSystemUiVisibility(systemFlags);
        header.setVisibility(enable ? View.GONE : View.VISIBLE);
        toolbar.setVisibility(enable || (total == 0 && pages != null) ? View.GONE : View.VISIBLE);
        leaveFull.setVisibility(enable ? View.VISIBLE : View.GONE);
    }

    private void thumbnails() {
        if (total <= 0) return;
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
                cell.setContentDescription("Page " + (p+1));
                previews.load(file,p,dp(110),thumb);
                return cell;
            }
        });
        dialog = new AlertDialog.Builder(host).setTitle("Pages").setView(grid)
                .setNegativeButton("Close",null).create();
        grid.setOnItemClickListener((parent,v,pos,id) -> { go(pos); dialog.dismiss(); });
        dialog.show(); grid.setSelection(current());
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
        @Override public boolean onTouchEvent(MotionEvent e) {
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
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
            int rowHeight = height + dp(8);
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
                ratios.put(p, h/(float)w);
                size();
            });
        }
    }
    private final class Icon extends View {
        final String symbol;
        final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
        Icon(String symbol, String description, Runnable action) {
            super(host); this.symbol=symbol;
            setContentDescription(description); setTooltipText(description); setFocusable(true); ripple(this);
            setOnClickListener(v -> action.run());
            pen.setColor(host.ink()); pen.setStrokeWidth(1.7f); pen.setStrokeCap(Paint.Cap.ROUND);
            pen.setStrokeJoin(Paint.Join.ROUND); pen.setStyle(Paint.Style.STROKE);
        }
        @Override public CharSequence getAccessibilityClassName() { return android.widget.Button.class.getName(); }
        void lines(Canvas c, float... xy) {
            Path path=new Path(); path.moveTo(xy[0],xy[1]);
            for(int i=2;i<xy.length;i+=2) path.lineTo(xy[i],xy[i+1]);
            c.drawPath(path,pen);
        }
        @Override protected void onDraw(Canvas c) {
            super.onDraw(c);
            c.save(); c.translate((getWidth()-dp(24))/2f,(getHeight()-dp(24))/2f);
            c.scale(dp(24)/24f,dp(24)/24f);
            switch(symbol) {
                case "back": lines(c,19,12,5,12,12,5); lines(c,5,12,12,19); break;
                case "share":
                    lines(c,7,11,16,6); lines(c,7,13,16,18);
                    c.drawCircle(5,12,2.3f,pen); c.drawCircle(18,5,2.3f,pen); c.drawCircle(18,19,2.3f,pen);
                    break;
                case "previous": lines(c,14,6,8,12,14,18); break;
                case "next": lines(c,10,6,16,12,10,18); break;
                case "grid":
                    for (int x:new int[]{4,14}) for(int y:new int[]{4,14})
                        c.drawRoundRect(x,y,x+6,y+6,1,1,pen); break;
                case "zoom": c.drawCircle(10,10,6,pen); lines(c,15,15,20,20); lines(c,7.5f,10,12.5f,10);
                    lines(c,10,7.5f,10,12.5f); break;
                case "expand": lines(c,4,9,4,4,9,4); lines(c,15,4,20,4,20,9);
                    lines(c,20,15,20,20,15,20); lines(c,9,20,4,20,4,15); break;
                case "collapse": lines(c,4,9,9,9,9,4); lines(c,15,4,15,9,20,9);
                    lines(c,20,15,15,15,15,20); lines(c,9,20,9,15,4,15); break;
            }
            c.restore();
        }
    }
}
