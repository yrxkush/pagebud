package app.pagebud;


import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.util.LruCache;
import android.view.*;
import android.widget.*;

import java.io.*;
import java.util.*;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Document-editing session. All mutations of the lightweight page plan happen on the UI thread. */
final class Editor {
    private static final int LIMIT = 10000;
    private static final class Item {
        final File file;
        final String name;
        final int page, count, rotation;
        Item(File file, String name, int page, int count, int rotation) {
            this.file = file;
            this.name = name;
            this.page = page;
            this.count = count;
            this.rotation = rotation;
        }
        Item rotated(int by) { return new Item(file, name, page, count, (rotation + by) % 360); }
        PdfEngine.Page pageRef(int index) { return new PdfEngine.Page(file, index, rotation); }
    }
    private final MainActivity h;
    private final String mode;
    private final List<Item> items = new ArrayList<>();
    private final Set<Item> selected = new HashSet<>();
    private final Deque<List<Item>> undos = new ArrayDeque<>(), redos = new ArrayDeque<>();
    private final PreviewLoader previews;
    private final PdfToolEditor pdfTool;
    private final ThreadPoolExecutor images = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new LinkedBlockingQueue<Runnable>());
    private final LruCache<File, Bitmap> imageCache = new LruCache<File, Bitmap>(4 * 1024 * 1024) {
        @Override protected int sizeOf(File k, Bitmap b) { return b.getByteCount(); }
    };
    private final Map<ImageView, Runnable> imageRequests = new WeakHashMap<>();
    private String compression = "Medium";
    private String size = "Original", orientation = "Auto", quality = "Original";
    private int margin, position, top;
    private ListView list;
    private LinearLayout body;
    private boolean closed, dirty, selectionBarVisible;
    private List<SplitPlan> groups;
    private String ranges = "1";

    Editor(MainActivity h, String mode) {
        this.h = h;
        this.mode = mode;
        previews = new PreviewLoader(h);
        PdfToolEditor.Tool tool = PdfToolEditor.Tool.from(mode);
        pdfTool = tool == null ? null : new PdfToolEditor(h, tool, previews);
    }

    private boolean is(String tool) { return tool.equals(mode); }
    private boolean multi() { return is("merge") || is("organize") || is("image"); }
    private int dp(float n) { return h.dp(n); }
    private String title() {
        switch (mode) {
            case "merge": return "Merge PDF";
            case "image": return "Image to PDF";
            case "organize": return "Organize pages";
            case "split": return "Split PDF";
            case "viewer": return "PDF viewer";
            default: return "Compress PDF";
        }
    }
    private LinearLayout stack(boolean vertical) {
        LinearLayout view = new LinearLayout(h);
        view.setOrientation(vertical ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        if (!vertical) view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }
    private TextView text(String s, float sp, int color, boolean medium) {
        return h.ui.text(s,sp,color,medium);
    }
    private Button button(String name, boolean primary, Runnable action) {
        return h.ui.button(name,primary,action);
    }
    private View icon(String glyph,String name,Runnable action) {
        return h.ui.action(glyph,name,false,action);
    }
    private void addIcon(LinearLayout row,View icon) {
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(dp(PageUi.TOUCH),dp(PageUi.TOUCH));
        if (row.getChildCount() > 0) p.setMarginStart(dp(PageUi.GAP));
        row.addView(icon,p);
    }
    private void weighted(LinearLayout row, View v) {
        row.addView(v, new LinearLayout.LayoutParams(0, -2, 1));
    }
    private void label(LinearLayout column, String s, int sp, int color, boolean medium) {
        column.addView(text(s, sp, color, medium));
    }
    private void rememberScroll() {
        if (list != null && list.getChildCount() > 0) {
            position = list.getFirstVisiblePosition();
            top = list.getChildAt(0).getTop();
        }
    }
    void show() {
        if (closed) return;
        if (pdfTool != null) { pdfTool.show(); return; }
        rememberScroll();
        body = h.ui.column(720,false);
        body.setBackgroundColor(h.paper());
        LinearLayout nav = stack(false);
        addIcon(nav,icon("back","Back",this::exit));
        TextView heading=text(groups==null ? title() : "Review split",28,h.ink(),true);
        heading.setPadding(dp(12),dp(4),dp(4),dp(4));
        if (android.os.Build.VERSION.SDK_INT>=28) heading.setAccessibilityHeading(true);
        LinearLayout titles = stack(true);
        titles.addView(heading);
        if (is("organize") && !items.isEmpty()) {
            TextView count = text(selected.isEmpty() ? pages(items.size()) : selected.size()+" selected",14,h.muted(),false);
            count.setPadding(dp(12),0,0,0);
            titles.addView(count);
        }
        weighted(nav,titles);
        body.addView(nav,-1,-2);
        if (is("organize") && items.isEmpty() && (!undos.isEmpty() || !redos.isEmpty())) {
            LinearLayout history = stack(false);
            addHistory(history);
            body.addView(history);
        }
        list = null;
        if (items.isEmpty()) empty();
        else if (groups != null) review();
        else documentList();
        selectionBarVisible = is("organize") && !selected.isEmpty();
        FrameLayout stage=new FrameLayout(h);
        stage.addView(body,new FrameLayout.LayoutParams(-1,-1,Gravity.CENTER_HORIZONTAL));
        h.screen(stage);
    }
    private static void enabled(View v, boolean yes) { v.setEnabled(yes); v.setAlpha(yes ? 1f : .4f); }
    private void empty() {
        String message;
        if (is("image")) message = "Choose images in the order you want them to appear in your PDF.";
        else if (is("merge")) message = "Choose the PDFs you want to combine. You can change their order before saving.";
        else if (is("split")) message = "Choose a document to extract a page range or save each page separately.";
        else if (is("organize")) message = "Choose a document to move, rotate, duplicate or extract its pages.";
        else if (is("viewer")) message = "Choose a PDF to read.";
        else message = "Choose a PDF to compress. Image compression may reduce detail.";
        LinearLayout center = stack(true);
        center.setGravity(Gravity.CENTER);
        center.setPadding(0,dp(12),0,dp(PageUi.SECTION));
        label(center, is("image") ? "Start with your images" : "Start with a document", 20, h.ink(), true);
        TextView detail = text(message, 16, h.muted(), false);
        detail.setGravity(Gravity.CENTER);
        detail.setPadding(0, dp(8), 0, 0);
        center.addView(detail);
        FrameLayout tile=new FrameLayout(h);
        tile.setBackground(h.ui.shape(h.ui.alpha(h.accent(),28),24,0));
        tile.addView(new Mark(h,mode,h.accent()),new FrameLayout.LayoutParams(dp(26),dp(26),Gravity.CENTER));
        LinearLayout.LayoutParams tp=new LinearLayout.LayoutParams(dp(56),dp(56));
        tp.bottomMargin=dp(16); center.addView(tile,0,tp);
        ScrollView intro = new ScrollView(h);
        intro.setFillViewport(true);
        intro.addView(center);
        body.addView(intro, new LinearLayout.LayoutParams(-1, 0, 1));
        body.addView(button(is("image") ? "Choose Images" : (is("merge") ? "Choose PDFs" : "Choose PDF"),
                true, is("viewer") ? h::pickViewer : () -> pick(is("image"))));
    }
    private void addHistory(LinearLayout row) {
        View undo = icon("undo","Undo",() -> restore(undos,redos));
        View redo = icon("redo","Redo",() -> restore(redos,undos));
        enabled(undo,!undos.isEmpty());
        enabled(redo,!redos.isEmpty());
        addIcon(row,undo);
        addIcon(row,redo);
    }

    private void documentList() {
        LinearLayout tools = stack(false);
        tools.setPadding(0,dp(PageUi.GAP),0,dp(PageUi.GAP));
        String summary;
        if (is("image")) summary = items.size() + (items.size() == 1 ? " image" : " images");
        else summary = items.size() + (items.size() == 1 ? " document" : " documents");
        if (is("organize")) {
            addHistory(tools);
            weighted(tools,new Space(h));
        } else weighted(tools,text(summary,14,h.muted(),true));
        if (is("organize")) {
            addIcon(tools,icon("select","Select all",()->{selected.addAll(items); show();}));
            View clear=icon("clear","Clear selection",()->{selected.clear(); show();});
            enabled(clear,!selected.isEmpty()); addIcon(tools,clear);
        }
        if (multi()) addIcon(tools,icon("add","Add", () -> {
            if (is("organize")) choice("Insert after selection", new String[]{"Pages from PDF", "Images"}, i -> pick(i == 1));
            else pick(is("image"));
        }));
        else tools.addView(button("Replace", false, () -> pick(false)));
        body.addView(tools);
        if (multi() && !is("organize") && items.size() > 1 && h.getResources().getConfiguration().screenHeightDp >= 520) {
            TextView hint = text("Drag a handle to reorder. Tap it for options.", 13, h.muted(), false);
            hint.setPadding(0, 0, dp(6), dp(8));
            body.addView(hint);
        }
        list = multi() ? new ReorderList() : new ListView(h);
        list.setDivider(new ColorDrawable(h.paper()));
        list.setDividerHeight(dp(PageUi.GAP));
        list.setAdapter(new ItemAdapter());
        ListView documents=list;
        FrameLayout workspace=new FrameLayout(h);
        workspace.addView(documents,-1,-1);
        body.addView(workspace,new LinearLayout.LayoutParams(-1,0,1));
        if (is("organize") && !selected.isEmpty()) selectionToolbar(workspace,documents);
        list.setSelectionFromTop(Math.min(position, items.size() - 1), top);
        if (is("image")) {
            Button settings = button(size + "  ·  " + orientation + "  ·  " + quality, false, this::imageSettings);
            settings.setContentDescription("Page and quality settings. " + settings.getText());
            body.addView(settings);
        }
        if (is("compress")) {
            LinearLayout levels=stack(false);
            levels.setPadding(dp(4),dp(4),dp(4),dp(4));
            levels.setBackground(h.ui.shape(h.surface(),-1,0));
            for (String level:new String[]{"Low","Medium","High"}) {
                boolean active=level.equals(compression);
                Button segment=button(level,false,()->{ compression=level; dirty=true; show(); });
                segment.setSelected(active);
                segment.setBackground(h.ui.surface(active?h.accent():0,-1,false));
                segment.setTextColor(active?h.paper():h.ink());
                segment.setContentDescription(level+" compression");
                weighted(levels,segment);
            }
            body.addView(levels,-1,-2);
            TextView warning = text("Images may lose detail. Your original stays unchanged.",14,h.muted(),false);
            warning.setPadding(0,dp(PageUi.GAP),0,0);
            body.addView(warning);
        }
        String action = is("merge") ? "Merge PDFs" : is("image") ? "Save PDF" :
                is("split") ? "Choose pages" : is("compress") ? "Compress PDF" : "Save PDF";
        Button submit = button(action, true, this::submit);
        enabled(submit, !is("merge") || items.size() >= 2);
        LinearLayout.LayoutParams save=new LinearLayout.LayoutParams(-1,-2);
        save.topMargin=dp(8); body.addView(submit,save);
    }

    private void selectionToolbar(FrameLayout workspace,ListView documents) {
        GlassBar bar=new GlassBar(h,0,()->documents);
        bar.setPadding(dp(8),dp(4),dp(8),dp(4));
        HorizontalScrollView scroller = new HorizontalScrollView(h);
        scroller.setFillViewport(true);
        scroller.setHorizontalScrollBarEnabled(false);
        LinearLayout actions = stack(false);
        scroller.addView(actions,-2,-2);
        bar.addView(scroller,-1,-2);
        String[] labels={"Rotate","Duplicate","Delete","Export"};
        String[] glyphs={"rotate","duplicate","delete","export"};
        for (int i=0;i<labels.length;i++) {
            int op=i;
            View action = h.ui.action(glyphs[i],labels[i],true,()->applySelection(op));
            action.measure(View.MeasureSpec.UNSPECIFIED,View.MeasureSpec.UNSPECIFIED);
            LinearLayout.LayoutParams slot = new LinearLayout.LayoutParams(action.getMeasuredWidth(),-2,1f);
            if (i > 0) slot.setMarginStart(dp(PageUi.GAP));
            actions.addView(action,slot);
        }
        FrameLayout.LayoutParams p=new FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM);
        p.setMargins(dp(4),0,dp(4),dp(8)); workspace.addView(bar,p);
        documents.setClipToPadding(false);
        bar.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
            int space=b-t+dp(16);
            if(documents.getPaddingBottom()!=space) documents.setPadding(0,0,0,space);
        });
        documents.setOnScrollListener(new AbsListView.OnScrollListener() {
            public void onScrollStateChanged(AbsListView view,int state) {}
            public void onScroll(AbsListView view,int first,int visible,int total) { bar.invalidate(); }
        });
        if (!selectionBarVisible) h.ui.enter(bar);
    }

    private static String pages(int n) { return n + (n == 1 ? " page" : " pages"); }
    private static String bytes(long n) {
        if (n < 1024) return n + " B";
        if (n < 1048576) return String.format(Locale.getDefault(), "%.1f KB", n / 1024d);
        return String.format(Locale.getDefault(), "%.2f MB", n / 1048576d);
    }
    private class ItemAdapter extends BaseAdapter {
        @Override public int getCount() { return items.size(); }
        @Override public Item getItem(int i) { return items.get(i); }
        @Override public long getItemId(int i) { return i; }
        @Override public View getView(int i, View convert, ViewGroup parent) {
            Item item = getItem(i);
            Holder v = convert == null ? new Holder() : (Holder)convert.getTag();
            boolean active = selected.contains(item);
            v.row.setBackground(h.ui.surface(active ? h.ui.alpha(h.accent(),54) : h.surface(),20,active));
            v.thumb.setImageDrawable(null);
            v.thumb.setRotation(item.rotation);
            v.thumb.setTag(item.file);
            if (is("image")) imageThumb(item.file, v.thumb);
            else previews.load(item.file, item.page, Math.min(dp(100), 256), v.thumb);
            String main = is("organize") ? "Page " + (i + 1) : item.name;
            v.title.setText(main);
            v.detail.setText(is("organize") ? item.name + "  ·  p. " + (item.page + 1) :
                    (is("image") ? bytes(item.file.length()) : pages(item.count) + "  ·  " + bytes(item.file.length())));
            v.row.setOnClickListener(w -> {
                if (is("organize")) {
                    if (!selected.remove(item)) selected.add(item);
                    show();
                } else preview(item);
            });
            v.thumb.setContentDescription("Preview " + main);
            v.thumb.setOnClickListener(w -> preview(item));
            v.row.setSelected(active);
            v.title.setTextColor(active ? h.accent() : h.ink());
            v.handle.setVisibility(multi() ? View.VISIBLE : View.GONE);

            v.handle.setContentDescription("Reorder or edit " + main);
            v.handle.setTooltipText("Drag to reorder · Tap for options");
            v.handle.setOnClickListener(w -> itemMenu(item));
            if (multi()) ((ReorderList)parent).bind(item, i, v);
            return v.row;
        }
    }
    private class Holder {
        final LinearLayout row = stack(false);
        final ImageView thumb = new ImageView(h);
        final TextView title = text("", 16, h.ink(), true), detail = text("", 13, h.muted(), false);
        final View handle = icon("handle","Reorder",()->{});
        Holder() {
            row.setTag(this);
            row.setPadding(dp(12), dp(8), dp(8), dp(8));
            thumb.setScaleType(ImageView.ScaleType.FIT_CENTER);
            thumb.setBackground(h.ui.shape(h.paper(),8,0));
            thumb.setClipToOutline(true);
            row.addView(thumb, dp(48), dp(64));
            LinearLayout names = stack(true);
            names.setPadding(dp(12), 0, dp(4), 0);
            title.setMaxLines(2); title.setEllipsize(TextUtils.TruncateAt.END);
            detail.setSingleLine(); detail.setEllipsize(TextUtils.TruncateAt.END);
            detail.setPadding(0, dp(3), 0, 0);
            names.addView(title); names.addView(detail); weighted(row, names);
            addIcon(row,handle);
        }
    }
    /** Local system drag keeps receiving events even when the starting row scrolls off screen. */
    private final class ReorderList extends ListView {
        private int from = -1, destination = -1, pointerY, edgeSpeed;
        private int rowHeight;
        private final Runnable scroll = new Runnable() {
            @Override public void run() {
                if (edgeSpeed == 0 || from < 0 || !canScrollList(Integer.signum(edgeSpeed))) return;
                scrollListBy(edgeSpeed);
                track(pointerY, false);
                postOnAnimation(this);
            }
        };

        ReorderList() {
            super(h);
            setOnDragListener((v, event) -> {
                Object local = event.getLocalState();
                if (!(local instanceof Item)) return false;
                switch (event.getAction()) {
                    case DragEvent.ACTION_DRAG_STARTED:
                        from = items.indexOf(local);
                        destination = from;
                        redrawRows(false);
                        return from >= 0;
                    case DragEvent.ACTION_DRAG_LOCATION:
                        track(Math.round(event.getY()), true);
                        return true;
                    case DragEvent.ACTION_DROP:
                        track(Math.round(event.getY()), false);
                        int to = destination;
                        finishGesture();
                        post(() -> { if (!closed && list == this) move((Item)local, to); });
                        return true;
                    case DragEvent.ACTION_DRAG_EXITED:
                        stopScroll();
                        destination = from;
                        redrawRows(true);
                        return true;
                    case DragEvent.ACTION_DRAG_ENDED:
                        finishGesture();
                        return true;
                    default: return true;
                }
            });
        }

        void bind(Item item, int index, Holder holder) {
            holder.row.animate().cancel();
            holder.row.setAlpha(from == index ? .18f : 1f);
            holder.row.setTranslationY(offset(index));
            holder.handle.setOnTouchListener(new View.OnTouchListener() {
                private float downX, downY;
                private boolean dragging;
                @Override public boolean onTouch(View grip, MotionEvent e) {
                    switch (e.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            downX = e.getRawX(); downY = e.getRawY(); dragging = false;
                            grip.setPressed(true);
                            requestDisallowInterceptTouchEvent(true);
                            return true;
                        case MotionEvent.ACTION_MOVE:
                            if (!dragging && items.size() > 1 && Math.abs(e.getRawY() - downY) >
                                    ViewConfiguration.get(h).getScaledTouchSlop()) {
                                int[] origin = new int[2];
                                holder.row.getLocationOnScreen(origin);
                                int anchorX = (int)(downX - origin[0]), anchorY = (int)(downY - origin[1]);
                                View.DragShadowBuilder shadow = new View.DragShadowBuilder(holder.row) {
                                    @Override public void onProvideShadowMetrics(android.graphics.Point size, android.graphics.Point touch) {
                                        super.onProvideShadowMetrics(size, touch);
                                        touch.set(Math.max(0,Math.min(size.x,anchorX)),Math.max(0,Math.min(size.y,anchorY)));
                                    }
                                };
                                rowHeight = holder.row.getHeight() + getDividerHeight();
                                grip.setPressed(false);
                                dragging = grip.startDragAndDrop(null, shadow, item, 0);
                                if (dragging) grip.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                            }
                            return true;
                        case MotionEvent.ACTION_UP:
                        case MotionEvent.ACTION_CANCEL:
                            grip.setPressed(false);
                            requestDisallowInterceptTouchEvent(false);
                            if (!dragging && e.getActionMasked() == MotionEvent.ACTION_UP) grip.performClick();
                            return true;
                        default: return true;
                    }
                }
            });
        }

        private float offset(int index) {
            if (from >= 0 && from < index && index <= destination) return -rowHeight;
            if (from >= 0 && destination <= index && index < from) return rowHeight;
            return 0;
        }
        private void redrawRows(boolean animate) {
            for (int i = 0; i < getChildCount(); i++) {
                View row = getChildAt(i);
                int index = getFirstVisiblePosition() + i;
                row.setAlpha(index == from ? .18f : 1f);
                float y = offset(index);
                if (animate) row.animate().translationY(y).setDuration(190).start();
                else { row.animate().cancel(); row.setTranslationY(y); }
            }
        }
        private void track(int y, boolean scheduleScroll) {
            if (from < 0 || getChildCount() == 0) return;
            pointerY = y;
            int child = 0;
            // Use layout boundaries; visually shifted neighbors retain their original layout slots.
            while (child + 1 < getChildCount() && y >= getChildAt(child).getBottom()) child++;
            int next = getFirstVisiblePosition() + child;
            if (next != destination) { destination = next; redrawRows(true); }
            if (scheduleScroll) {
                int edge = Math.min(dp(52), getHeight() / 4);
                int speed = y < edge ? -dp(6) : y > getHeight() - edge ? dp(6) : 0;
                if (speed != edgeSpeed) {
                    stopScroll(); edgeSpeed = speed;
                    if (speed != 0) postOnAnimation(scroll);
                }
            }
        }
        private void stopScroll() { removeCallbacks(scroll); edgeSpeed = 0; }
        private void finishGesture() { stopScroll(); from = destination = -1; redrawRows(false); }
        @Override protected void onDetachedFromWindow() { stopScroll(); super.onDetachedFromWindow(); }
    }
    private void imageThumb(File file, ImageView target) {
        Runnable previous = imageRequests.remove(target);
        if (previous != null) images.remove(previous);
        Bitmap cached = imageCache.get(file);
        if (cached != null) { target.setImageBitmap(cached); return; }
        final int width = Math.min(dp(100), 256);
        Runnable request = new Runnable() {
            @Override public void run() {
                Bitmap result = null;
                try { result = ImageEngine.thumbnail(file, width); }
                catch (IOException | RuntimeException | OutOfMemoryError failed) {
                    // Full preview reports a decoding failure if this thumbnail cannot be produced.
                }
                final Bitmap ready = result;
                h.runOnUiThread(() -> {
                    if (closed || imageRequests.get(target) != this) return;
                    imageRequests.remove(target);
                    if (ready != null) { imageCache.put(file, ready); target.setImageBitmap(ready); }
                });
            }
        };
        imageRequests.put(target, request);
        images.execute(request);
    }

    private void choice(String title, String[] options, Consumer<Integer> chosen) {
        new PageSheet(h).title(title).choices(options, -1, (d, i) -> chosen.accept(i))
                .negative("Cancel", null).show();
    }
    private void itemMenu(Item item) {
        choice(is("organize") ? "Page " + (items.indexOf(item) + 1) : item.name,
                new String[]{"Preview", "Move to position…", "Remove"}, i -> {
            if (i == 0) preview(item);
            else if (i == 1) {
                EditText number = new EditText(h);
                number.setSingleLine();
                number.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
                number.setText(String.valueOf(items.indexOf(item) + 1)); number.selectAll();
                input("Move to position (1–" + items.size() + ")", number, () -> {
                    int n;
                    try { n = Integer.parseInt(number.getText().toString()) - 1; }
                    catch (NumberFormatException ex) { throw new IllegalArgumentException("Enter a position."); }
                    if (n < 0 || n >= items.size()) throw new IllegalArgumentException("Choose a position in this list.");
                    move(item, n);
                });
            } else { change(); items.remove(item); selected.remove(item); show(); }
        });
    }
    private void input(String title, EditText edit, Runnable apply) {
        PageSheet d = new PageSheet(h).title(title).view(edit)
                .positive("Continue", null).negative("Cancel", null);
        d.show();
        d.getButton(PageSheet.BUTTON_POSITIVE).setOnClickListener(v -> {
            try { apply.run(); d.dismiss(); }
            catch (IllegalArgumentException ex) { edit.setError(ex.getMessage()); }
        });
    }
    private void move(Item item, int to) {
        int from = items.indexOf(item);
        if (from < 0 || from == to || to < 0 || to >= items.size()) return;
        change(); items.remove(from); items.add(to, item); show();
    }
    private void change() {
        dirty = true;
        if (is("organize")) { checkpoint(undos); redos.clear(); }
    }
    private void checkpoint(Deque<List<Item>> target) {
        if (target.size() == 30) target.removeFirst();
        target.addLast(new ArrayList<>(items));
    }
    private void restore(Deque<List<Item>> from, Deque<List<Item>> to) {
        if (from.isEmpty()) return;
        checkpoint(to); items.clear(); items.addAll(from.removeLast()); selected.clear(); dirty = true; show();
    }
    private void applySelection(int i) {
            if (selected.isEmpty()) return;
            if (i == 3) { exportPages(true); return; }
            if (i == 1 && items.size() + selected.size() > LIMIT) { h.error("Organize up to 10,000 pages at a time."); return; }
            change();
            List<Item> updated = new ArrayList<>();
            Set<Item> nextSelection = new HashSet<>();
            for (Item item : items) {
                if (!selected.contains(item)) { updated.add(item); continue; }
                if (i == 0) {
                    Item newItem = item.rotated(90); updated.add(newItem); nextSelection.add(newItem);
                } else if (i == 1) {
                    Item copy = item.rotated(0); updated.add(item); updated.add(copy); nextSelection.add(copy);
                }
            }
            items.clear(); items.addAll(updated); selected.clear(); selected.addAll(nextSelection); show();
    }

    private void pick(boolean wantImages) {
        h.pick(wantImages, multi(), inputs -> {
            if (inputs.isEmpty()) return;
            int remaining = (is("image") ? 1000 : LIMIT) - (multi() ? items.size() : 0);
            if (is("image") && inputs.size() > remaining) { h.error("Choose up to 1,000 images per PDF."); return; }
            h.work(wantImages ? "Reading images" : "Reading documents", () -> {
                List<Item> incoming = new ArrayList<>();
                for (int i = 0; i < inputs.size(); i++) {
                    h.progress(i, inputs.size());
                    MainActivity.Input in = inputs.get(i);
                    File file = in.file;
                    if (wantImages && is("organize")) {
                        File page = h.temp(".pdf");
                        ImageEngine.create(Collections.singletonList(file), page, "Original", "Auto", 0, "Original",
                                (done, total) -> h.progress(0, 0));
                        file = page;
                    }
                    int count = wantImages ? 1 : PdfEngine.count(file, is("merge") ? in.name : null);
                    int rows = is("organize") ? count : 1;
                    if (count < 1 || count > LIMIT || rows > remaining - incoming.size())
                        throw new IOException("Choose a smaller batch. The editor supports up to 10,000 pages per document and 10,000 list entries.");
                    for (int j = 0; j < rows; j++) incoming.add(new Item(file, in.name, j, count, 0));
                }
                return incoming;
            }, incoming -> {
                if (!items.isEmpty()) change();
                if (!multi()) items.clear();
                int at = items.size();
                if (is("organize") && !selected.isEmpty()) {
                    while (at > 0 && !selected.contains(items.get(at - 1))) at--;
                }
                items.addAll(at, incoming); selected.clear(); groups = null; show();
            });
        });
    }
    private void imageSettings() {
        choice("Page settings", new String[]{"Page size  ·  " + size, "Orientation  ·  " + orientation,
                "Margins  ·  " + margin + " pt", "Image quality  ·  " + quality}, i -> {
            if (i == 0) setting("Page size", new String[]{"Original", "A4", "A3", "Letter"}, size, x -> size = x);
            if (i == 1) setting("Orientation", new String[]{"Auto", "Portrait", "Landscape"}, orientation, x -> orientation = x);
            if (i == 2) setting("Margins (points)", new String[]{"0", "12", "24", "36", "54"}, String.valueOf(margin), x -> margin = Integer.parseInt(x));
            if (i == 3) setting("Image quality", new String[]{"Original", "High", "Medium", "Low"}, quality, x -> quality = x);
        });
    }
    private void setting(String label, String[] options, String current, Consumer<String> update) {
        new PageSheet(h).title(label).choices(options, Arrays.asList(options).indexOf(current), (d,i) -> {
            d.dismiss(); update.accept(options[i]); dirty = true; show();
        }).negative("Cancel", null).show();
    }
    private void preview(Item item) {
        if (is("image")) {
            h.work("Opening image", () -> ImageEngine.thumbnail(item.file, 1500), bitmap -> {
                ImageView iv = new ImageView(h); iv.setImageBitmap(bitmap); iv.setAdjustViewBounds(true);
                iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                new PageSheet(h).title(item.name).view(iv).positive("Close", null).show();
            });
        } else if (is("organize")) {
            List<PdfEngine.Page> one = Collections.singletonList(item.pageRef(item.page));
            h.work("Opening page", () -> assemble(one),
                    file -> viewTemporary(file, "Page " + (items.indexOf(item) + 1)));
        } else Viewer.show(h, item.file, item.name, this::show);
    }
    private void viewTemporary(File file, String title) {
        Viewer.show(h, file, title, () -> { file.delete(); show(); });
    }
    private File assemble(List<PdfEngine.Page> plan) throws IOException {
        File output = h.temp(".pdf");
        boolean completed = false;
        try {
            PdfEngine.assemble(plan, output, h::progress);
            completed = true; return output;
        } finally { if (!completed) output.delete(); }
    }
    private void submit() {
        if (is("organize") || is("merge")) { exportPages(false); return; }
        Item source = items.get(0);
        if (is("image")) {
            List<File> files = new ArrayList<>();
            for (Item item : items) files.add(item.file);
            h.work("Creating PDF", () -> {
                File out = h.temp(".pdf");
                ImageEngine.create(files, out, size, orientation, margin, quality, h::progress);
                return out;
            }, out -> save(out, "Images.pdf", true));
        } else if (is("compress")) {
            h.work("Checking compression", () -> {
                File out = h.temp(".pdf");
                return PdfEngine.writeCandidate(source.file, out, PdfEngine.Level.valueOf(compression.toUpperCase(Locale.ROOT)),
                        h::progress, previews::renderJpeg);
            }, out -> compressionResult(source, out));
        } else splitOptions();
    }
    private static String base(String name) {
        return name.toLowerCase(Locale.ROOT).endsWith(".pdf") ? name.substring(0, name.length() - 4) : name;
    }
    private void compressionResult(Item source, PdfEngine.CompressionResult result) {
        File output = result.output;
        long before = source.file.length(), after = output.length();
        String sizes = String.format(Locale.getDefault(), "Original  %,d bytes\nCompressed  %,d bytes", before, after);
        if (after >= before) {
            output.delete();
            new PageSheet(h).title("Already optimized, nothing to save")
                    .message(sizes + "\nOriginal kept · 0% saved\n" + result.diagnostics())
                    .positive("Done", null).show();
            return;
        }
        double percent = 100d * (before - after) / before;
        String savings = percent < 0.1 ? "<0.1% saved" : String.format(Locale.getDefault(), "%.1f%% saved", percent);
        new PageSheet(h).title("Save " + bytes(before - after))
                .message(sizes + "\n" + savings + "\n" + result.diagnostics())
                .positive("Save PDF", (d,w) -> save(output, base(source.name) + "-compact.pdf", true))
                .negative("Cancel", (d,w) -> output.delete()).onCancel(d -> output.delete()).show();
    }
    private void exportPages(boolean onlySelected) {
        List<PdfEngine.Page> plan = new ArrayList<>();
        for (Item item : items) {
            if (onlySelected && !selected.contains(item)) continue;
            int n = is("organize") ? 1 : item.count;
            if (n > LIMIT - plan.size()) { h.error("Export up to 10,000 pages at a time."); return; }
            for (int i = 0; i < n; i++) plan.add(is("merge") ? new PdfEngine.Page(item.file, i, item.rotation, item.name) : item.pageRef(item.page));
        }
        h.work("Writing " + pages(plan.size()), () -> assemble(plan),
                out -> {
                    if (is("merge")) h.save(out, "Merged.pdf", h::home);
                    else save(out, onlySelected ? "Extracted.pdf" : "Organized.pdf", !onlySelected);
                });
    }
    private void save(File file, String name, boolean clearsDirty) {
        h.save(file, name, () -> { if (clearsDirty) dirty = false; });
    }
    private void splitOptions() {
        Item source = items.get(0);
        choice("Split " + pages(source.count), new String[]{"Page ranges or individual pages", "Every page separately"}, i -> {
            if (i == 1) {
                groups = new ArrayList<>();
                for (int n = 0; n < source.count; n++) groups.add(new SplitPlan(n,n));
                show(); return;
            }
            EditText spec = new EditText(h); spec.setSingleLine(); spec.setText(ranges); spec.selectAll();
            spec.setHint("1–3, 5, 7–9");
            input("One PDF per range", spec, () -> {
                String value = spec.getText().toString();
                groups = SplitPlan.parse(value, source.count);
                ranges = value; show();
            });
        });
    }
    private void review() {
        Item source = items.get(0);
        TextView detail = text(groups.size() == 1 ? "1 PDF  ·  Tap to preview" :
                groups.size() + " PDFs in a ZIP  ·  Tap a range to preview", 14, h.muted(), false);
        detail.setGravity(Gravity.CENTER);
        detail.setPadding(0, dp(8), 0, dp(12)); body.addView(detail);
        ListView outputs = new ListView(h);
        outputs.setDivider(new ColorDrawable(h.paper()));
        outputs.setDividerHeight(dp(PageUi.GAP));
        outputs.setAdapter(new BaseAdapter() {
            public int getCount() { return groups.size(); }
            public Object getItem(int i) { return groups.get(i); }
            public long getItemId(int i) { return i; }
            public View getView(int i, View convert, ViewGroup parent) {
                Holder v = convert == null ? new Holder() : (Holder)convert.getTag();
                v.row.setBackground(h.ui.surface(h.surface(),20,false));
                SplitPlan group = groups.get(i);
                v.handle.setVisibility(View.GONE); v.title.setText(group.label());
                v.detail.setText(groupName(i)); v.thumb.setImageDrawable(null);
                previews.load(source.file, group.first, Math.min(dp(100),256), v.thumb);
                v.row.setOnClickListener(w -> h.work("Preparing preview", () -> assemble(range(source, group)),
                        f -> viewTemporary(f, group.label())));
                return v.row;
            }
        });
        body.addView(outputs, new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout.LayoutParams save = new LinearLayout.LayoutParams(-1,-2);
        save.topMargin = dp(PageUi.GAP);
        body.addView(button(groups.size() == 1 ? "Save PDF" : "Save ZIP", true, () -> exportSplit(source)),save);
    }
    private static String groupName(int i) { return String.format(Locale.ROOT, "Part-%04d.pdf", i + 1); }
    private List<PdfEngine.Page> range(Item source, SplitPlan group) {
        List<PdfEngine.Page> plan = new ArrayList<>(group.last - group.first + 1);
        for (int n = group.first; n <= group.last; n++) plan.add(source.pageRef(n));
        return plan;
    }
    private void exportSplit(Item source) {
        final List<SplitPlan> parts = new ArrayList<>(groups);
        if (parts.size() == 1) {
            h.work("Extracting pages", () -> assemble(range(source, parts.get(0))),
                    out -> save(out, base(source.name) + "-extract.pdf", true)); return;
        }
        h.work("Creating " + parts.size() + " PDFs", () -> {
            File zip = h.temp(".zip");
            boolean complete = false;
            try {
                try (PdfEngine.SplitSession session = new PdfEngine.SplitSession(source.file);
                     ZipOutputStream stream = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(zip)))) {
                    stream.setLevel(1);
                    byte[] buffer = new byte[65536];
                    for (int i = 0; i < parts.size(); i++) {
                        final int done = i;
                        h.progress(i, parts.size());
                        File pdf = h.temp(".pdf");
                        try {
                            session.extract(range(source, parts.get(i)), pdf, (n,count) -> h.progress(done, parts.size()));
                            stream.putNextEntry(new ZipEntry(groupName(i)));
                            try (InputStream in = new BufferedInputStream(new FileInputStream(pdf))) {
                                int n;
                                while ((n = in.read(buffer)) != -1) { h.progress(done, parts.size()); stream.write(buffer,0,n); }
                            }
                            stream.closeEntry();
                        } finally { pdf.delete(); }
                    }
                }
                complete = true; return zip;
            } finally { if (!complete) zip.delete(); }
        }, out -> save(out, base(source.name) + "-parts.zip", true));
    }
    private void exit() { if (!back()) h.home(); }
    boolean back() {
        if (pdfTool != null) return pdfTool.back();
        if (groups != null) { groups = null; show(); return true; }
        if (!dirty) return false;
        new PageSheet(h).title("Leave this edit?").message("Unsaved changes in this session will be discarded.")
                .negative("Keep editing", null).positive("Leave", (d,w) -> h.home()).show(); return true;
    }
    void close() {
        closed = true;
        if (pdfTool != null) pdfTool.close();
        images.shutdownNow(); imageRequests.clear(); imageCache.evictAll(); previews.close();
    }
}
