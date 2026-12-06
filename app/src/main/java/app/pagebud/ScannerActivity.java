package app.pagebud;

import android.Manifest;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.view.*;
import android.widget.*;

import androidx.camera.view.PreviewView;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleOwner;
import androidx.lifecycle.LifecycleRegistry;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Scanner uses the same picker, staged export, session lock, theme and cancellation UI as the
 * editors.
 */
public final class ScannerActivity extends MainActivity implements LifecycleOwner {
    private static final int CAMERA_REQUEST = 81;
    private static final String[] SIZES = {"A4", "Letter", "Original"},
            QUALITIES = {"High", "Medium", "Low"};
    private static final int[] EDGES = {3600, 2600, 1600}, JPEG = {93, 84, 70};

    private static final class Page {
        final File file;
        float[] corners;
        int rotation;
        ScannerEngine.Filter filter = ScannerEngine.Filter.Auto;

        Page(File file, float[] corners) {
            this.file = file;
            this.corners = corners;
        }
    }

    private final LifecycleRegistry lifecycle = new LifecycleRegistry(this);
    private final ExecutorService previews = Executors.newSingleThreadExecutor();
    private final ArrayList<Page> pages = new ArrayList<>();
    private ScanCamera camera;
    private boolean live,
            auto = true,
            cropping,
            askPermission = true,
            denied,
            returningFromSettings;
    private boolean batch;
    private float[] lastCaptured, visible;
    private long lastSeen;
    private int index, replace = -1, size, quality;
    private volatile int revision;
    private ScanOverlay overlay;
    private PreviewView preview;
    private FrameLayout scene;
    private LinearLayout layout;
    private LinearLayout pageButton;
    private TextView status;
    private Bitmap displayed;
    private File staged;
    private float[] editCorners;

    @Override
    public Lifecycle getLifecycle() {
        return lifecycle;
    }

    @Override
    public void onCreate(Bundle state) {
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_CREATE);
        super.onCreate(state);
        if (state != null)
            Toast.makeText(this, "The previous scan session was interrupted.", Toast.LENGTH_LONG)
                    .show();
    }

    @Override
    protected void onStart() {
        super.onStart();
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START);
    }

    @Override
    protected void onResume() {
        super.onResume();
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_RESUME);
        if (returningFromSettings) {
            returningFromSettings = false;
            openCamera();
        }
    }

    @Override
    protected void onPause() {
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE);
        super.onPause();
    }

    @Override
    protected void onStop() {
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP);
        super.onStop();
    }

    @Override
    public void home() {
        camera = new ScanCamera(this);
        liveScreen();
    }

    private void openCamera() {
        if (!live) return;
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            cameraStatus("Allow camera access or choose Gallery");
            if (askPermission) {
                askPermission = false;
                requestPermissions(new String[] {Manifest.permission.CAMERA}, CAMERA_REQUEST);
            }
        } else {
            PreviewView current = preview;
            current.post(
                    () -> {
                        if (live && current == preview) camera.start(current);
                    });
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(code, permissions, grants);
        if (code == CAMERA_REQUEST) {
            denied =
                    checkSelfPermission(Manifest.permission.CAMERA)
                            != PackageManager.PERMISSION_GRANTED;
            openCamera();
        }
    }

    private void layout(String title) {
        ++revision;
        if (overlay != null) overlay.display(null, null);
        if (displayed != null) {
            displayed.recycle();
            displayed = null;
        }
        layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setBackgroundColor(paper());
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(12), dp(8), dp(12), dp(8));
        top.addView(utility(live ? "clear" : "back", "Back", this::onBackPressed), dp(48), dp(48));
        status = ui.text(title, 17, ink(), true);
        status.setPadding(dp(12), 0, dp(8), 0);
        top.addView(status, new LinearLayout.LayoutParams(0, -2, 1));
        if (live) {
            top.addView(utility("flash", "Flashlight", camera::torch), dp(48), dp(48));
            if (replace < 0) {
                LinearLayout mode = utility("batch", batch ? "Batch on" : "Batch off", () -> {});
                updateBatch(mode);
                mode.setOnClickListener(v -> {
                    batch = !batch;
                    updateBatch(mode);
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(48), dp(48));
                lp.setMarginStart(dp(8));
                top.addView(mode, lp);
            }
        }
        layout.addView(top, -1, -2);
        scene = new FrameLayout(this);
        scene.setBackgroundColor(live ? paper() : surface());
        layout.addView(scene, new LinearLayout.LayoutParams(-1, 0, 1));
        screen(layout);
    }

    private void liveScreen() {
        lastCaptured = null;
        visible = null;
        live = true;
        cropping = false;
        layout(replace >= 0 ? "Retake · " + (replace + 1) : "Scan");
        preview = new PreviewView(this);
        preview.setImplementationMode(PreviewView.ImplementationMode.PERFORMANCE);
        scene.addView(preview);
        overlay = new ScanOverlay(this, false);
        scene.addView(overlay);
        status = ui.text("Frame the page", 14, ink(), false);
        status.setGravity(Gravity.CENTER);
        status.setPadding(dp(16), dp(10), dp(16), dp(10));
        status.setBackground(ui.shape(paper(), -1, 0));
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        FrameLayout.LayoutParams hint = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        hint.setMargins(dp(16), dp(8), dp(16), dp(16));
        scene.addView(status, hint);

        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setGravity(Gravity.CENTER_HORIZONTAL);
        controls.setPadding(dp(16), dp(8), dp(16), dp(8));
        Button captureMode = ui.button("Auto", false, () -> {});
        captureMode.setMinWidth(dp(112));
        captureMode.setMinimumWidth(dp(112));
        updateCaptureMode(captureMode);
        captureMode.setOnClickListener(v -> {
            auto = !auto;
            updateCaptureMode(captureMode);
        });
        controls.addView(captureMode, new LinearLayout.LayoutParams(-2, -2));

        LinearLayout shutterRow = new LinearLayout(this);
        shutterRow.setGravity(Gravity.CENTER_VERTICAL);
        shutterRow.setPadding(0, dp(8), 0, 0);
        shutterRow.addView(ui.action("image", "Gallery", true, this::gallery),
                new LinearLayout.LayoutParams(0, dp(80), 1));
        FrameLayout shutter = new FrameLayout(this) {
            @Override public CharSequence getAccessibilityClassName() { return Button.class.getName(); }
        };
        shutter.setBackground(ui.surface(android.graphics.Color.TRANSPARENT, -1, false));
        shutter.setFocusable(true);
        shutter.setContentDescription("Capture");
        shutter.setTooltipText("Capture");
        shutter.addView(new Mark(this, "shutter", accent()),
                new FrameLayout.LayoutParams(dp(72), dp(72), Gravity.CENTER));
        shutter.setOnClickListener(v -> capture());
        shutterRow.addView(shutter, dp(80), dp(80));
        pageButton = ui.action("overview", "Pages", true, () -> {
            if (pages.isEmpty()) {
                cameraStatus("Capture or import a page first");
                return;
            }
            replace = -1;
            review();
        });
        updatePages();
        shutterRow.addView(pageButton, new LinearLayout.LayoutParams(0, dp(80), 1));
        controls.addView(shutterRow, -1, -2);
        layout.addView(controls, -1, -2);
        openCamera();
    }

    private LinearLayout utility(String icon, String label, Runnable run) {
        LinearLayout control = ui.action(icon, label, false, run);
        control.setBackground(ui.surface(surface(), -1, false));
        return control;
    }

    private void updateBatch(LinearLayout mode) {
        String label = batch ? "Batch on" : "Batch off";
        mode.setContentDescription(label);
        mode.setTooltipText(label);
        mode.setSelected(batch);
        mode.setBackground(ui.surface(batch ? ui.alpha(accent(), 40) : surface(), -1, false));
    }

    private void updateCaptureMode(Button button) {
        button.setText(auto ? "Auto" : "Manual");
        button.setSelected(auto);
        button.setTextColor(auto ? paper() : ink());
        button.setBackground(ui.surface(auto ? accent() : surface(), -1, false));
        button.setContentDescription(auto ? "Auto capture on" : "Auto capture off");
        button.setTooltipText(auto ? "Switch to manual capture" : "Switch to auto capture");
    }

    private void updatePages() {
        if (pageButton == null) return;
        ((TextView) pageButton.getChildAt(1)).setText(pages.isEmpty() ? "Pages" : "Pages · " + pages.size());
        pageButton.setContentDescription(pages.isEmpty() ? "Pages" : "Pages. " + pages.size() + " scanned");
    }

    private void gallery() {
        pick(true, replace < 0, values -> {
            List<File> files = new ArrayList<>();
            for (Input input : values) files.add(input.file);
            add(files, false);
        });
    }

    private void capture() {
        if (checkSelfPermission(Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            if (denied
                    && !shouldShowRequestPermissionRationale(
                            Manifest.permission.CAMERA)) {
                new PageSheet(this)
                        .title("Camera access is off")
                        .message(
                                "Enable Camera in app settings or import a page from"
                                    + " Gallery.")
                        .negative("Close", null)
                        .positive(
                                "Settings",
                                (d, w) -> {
                                    returningFromSettings = true;
                                    startActivity(
                                            new android.content.Intent(
                                                    android.provider.Settings
                                                            .ACTION_APPLICATION_DETAILS_SETTINGS,
                                                    android.net.Uri.parse(
                                                            "package:"
                                                                    + getPackageName())));
                                })
                        .show();
            } else {
                askPermission = true;
                openCamera();
            }
        } else if (camera.ready()) camera.take();
        else openCamera();
    }

    void outline(float[] points, boolean stable) {
        if (!live) return;
        visible = points;
        overlay.display(null, points);
        long now = android.os.SystemClock.elapsedRealtime();
        if (points == null) {
            if (now - lastSeen > 400) lastCaptured = null;
        } else {
            lastSeen = now;
            if (lastCaptured != null && ScanTracker.gap(points, lastCaptured) > .09)
                lastCaptured = null;
        }
        if (auto
                && lastCaptured == null
                && stable
                && hasWindowFocus()
                && !working()
                && lifecycle.getCurrentState() == Lifecycle.State.RESUMED) camera.take();
    }

    void cameraStatus(String text) {
        if (live) status.setText(text);
    }

    void received(File file) {
        if (live && !working()) {
            lastCaptured = visible;
            add(Collections.singletonList(file), batch && replace < 0);
        } else discard(file);
    }

    private void add(List<File> files, boolean keepScanning) {
        if (files.isEmpty()) return;
        if (pages.size() + files.size() - (replace >= 0 ? 1 : 0) > 1000) {
            for (File f : files) discard(f);
            error("A scan can contain up to 1,000 pages.");
            return;
        }
        work(
                "Finding page corners",
                () -> {
                    ArrayList<Page> found = new ArrayList<>();
                    boolean complete = false;
                    try {
                        ScannerEngine.initialize();
                        for (File file : files) {
                            found.add(new Page(file, ScannerEngine.locate(file)));
                            progress(found.size(), files.size());
                        }
                        complete = true;
                        return found;
                    } finally {
                        if (!complete) for (File f : files) f.delete();
                    }
                },
                found -> {
                    if (replace >= 0) {
                        index = replace;
                        discard(pages.set(index, found.get(0)).file);
                        replace = -1;
                    } else {
                        index = pages.size();
                        pages.addAll(found);
                    }
                    updatePages();
                    if (keepScanning)
                        cameraStatus(
                                pages.size()
                                        + (pages.size() == 1 ? " page" : " pages")
                                        + " in batch · Frame the next page");
                    else review();
                });
    }

    private LinearLayout row() {
        HorizontalScrollView strip = new HorizontalScrollView(this);
        strip.setHorizontalScrollBarEnabled(false);
        strip.setFillViewport(true);
        LinearLayout items = new LinearLayout(this);
        items.setGravity(Gravity.CENTER);
        items.setPadding(dp(12), dp(8), dp(12), dp(8));
        android.graphics.drawable.GradientDrawable gap = ui.shape(android.graphics.Color.TRANSPARENT, 0, 0);
        gap.setSize(dp(8), 1);
        items.setDividerDrawable(gap);
        items.setShowDividers(LinearLayout.SHOW_DIVIDER_MIDDLE);
        strip.addView(items);
        layout.addView(strip, -1, -2);
        return items;
    }

    private LinearLayout bar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(4), dp(4), dp(4), dp(4));
        bar.setBackground(ui.shape(surface(), -1, 0));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(72));
        lp.setMargins(dp(12), dp(4), dp(12), dp(6));
        layout.addView(bar, lp);
        return bar;
    }

    private void action(LinearLayout bar, String icon, String name, Runnable run) {
        bar.addView(ui.action(icon, name, true, run), new LinearLayout.LayoutParams(0, -1, 1));
    }

    private void review() {
        live = false;
        camera.stop();
        cropping = false;
        Page page = pages.get(index);
        layout("Page " + (index + 1) + " of " + pages.size());
        overlay = new ScanOverlay(this, false);
        scene.addView(overlay);
        LinearLayout tools = row();
        tools.addView(ui.button("Crop", false, this::crop));
        tools.addView(
                ui.button(
                        "Rotate",
                        false,
                        () -> {
                            page.rotation = (page.rotation + 1) % 4;
                            refresh();
                        }));
        Button filter =
                ui.button(ScannerEngine.FILTER_NAMES[page.filter.ordinal()], false, () -> {});
        filter.setOnClickListener(
                v ->
                        choose(
                                "Filter",
                                ScannerEngine.FILTER_NAMES,
                                page.filter.ordinal(),
                                n -> {
                                    page.filter = ScannerEngine.Filter.values()[n];
                                    filter.setText(ScannerEngine.FILTER_NAMES[n]);
                                    refresh();
                                }));
        tools.addView(filter);
        tools.addView(ui.button("Page options", false, this::pageOptions));
        LinearLayout bar = bar();
        action(
                bar,
                "previous",
                "Previous",
                () -> {
                    if (index > 0) {
                        index--;
                        review();
                    }
                });
        action(
                bar,
                "add",
                "Scan more",
                () -> {
                    replace = -1;
                    liveScreen();
                });
        action(
                bar,
                "next",
                "Next",
                () -> {
                    if (index + 1 < pages.size()) {
                        index++;
                        review();
                    }
                });
        LinearLayout.LayoutParams primary = new LinearLayout.LayoutParams(-1,-2);
        primary.setMargins(dp(16),dp(4),dp(16),dp(12));
        layout.addView(ui.button("Save",true,this::exportOptions),primary);
        refresh();
    }

    private void crop() {
        cropping = true;
        Page page = pages.get(index);
        editCorners = page.corners.clone();
        layout("Drag the corners");
        overlay = new ScanOverlay(this, true);
        scene.addView(overlay);
        LinearLayout bar = bar();
        action(bar, "back", "Cancel", this::review);
        action(
                bar,
                "expand",
                "Full page",
                () -> {
                    editCorners = ScannerEngine.FULL.clone();
                    overlay.display(displayed, editCorners);
                });
        action(
                bar,
                "select",
                "Apply",
                () -> {
                    page.corners = editCorners;
                    review();
                });
        refresh();
    }

    private void refresh() {
        int token = ++revision;
        boolean original = cropping;
        Page page = pages.get(index);
        float[] crop = page.corners.clone();
        int rotation = page.rotation;
        ScannerEngine.Filter filter = page.filter;
        previews.execute(
                () -> {
                    if (token != revision) return;
                    try {
                        Bitmap result =
                                original
                                        ? ImageEngine.orientedBitmap(page.file, 1000)
                                        : ScannerEngine.render(
                                                page.file, crop, rotation, filter, 900);
                        runOnUiThread(
                                () -> {
                                    if (token != revision) {
                                        result.recycle();
                                        return;
                                    }
                                    Bitmap old = displayed;
                                    displayed = result;
                                    overlay.display(result, original ? editCorners : null);
                                    if (old != null) old.recycle();
                                });
                    } catch (Exception | OutOfMemoryError ex) {
                        runOnUiThread(
                                () -> {
                                    if (token == revision) error("Could not preview this page.");
                                });
                    }
                });
    }

    private void choose(
            String title, String[] values, int selected, java.util.function.IntConsumer apply) {
        new PageSheet(this)
                .title(title)
                .choices(
                        values,
                        selected,
                        (dialog, n) -> {
                            dialog.dismiss();
                            apply.accept(n);
                        })
                .negative("Cancel", null)
                .show();
    }

    private void pageOptions() {
        choose(
                "Page " + (index + 1),
                new String[] {"Move earlier", "Move later", "Retake", "Delete"},
                -1,
                n -> {
                    if (n < 2) {
                        int target = index + (n == 0 ? -1 : 1);
                        if (target >= 0 && target < pages.size()) {
                            Collections.swap(pages, index, target);
                            index = target;
                            review();
                        }
                    } else if (n == 2) {
                        replace = index;
                        liveScreen();
                    } else
                        new PageSheet(this)
                                .title("Delete this page?")
                                .negative("Cancel", null)
                                .positive(
                                        "Delete",
                                        (d, w) -> {
                                            discard(pages.remove(index).file);
                                            index = Math.max(0, Math.min(index, pages.size() - 1));
                                            if (pages.isEmpty()) liveScreen();
                                            else review();
                                        })
                                .show();
                });
    }

    private void exportOptions() {
        LinearLayout settings = new LinearLayout(this);
        settings.setOrientation(LinearLayout.VERTICAL);
        Button paper = ui.button("Paper · " + SIZES[size], false, () -> {});
        paper.setOnClickListener(
                v ->
                        choose(
                                "PDF page size",
                                SIZES,
                                size,
                                n -> {
                                    size = n;
                                    paper.setText("Paper · " + SIZES[n]);
                                }));
        Button q = ui.button("Quality · " + QUALITIES[quality], false, () -> {});
        q.setOnClickListener(
                v ->
                        choose(
                                "Export quality",
                                QUALITIES,
                                quality,
                                n -> {
                                    quality = n;
                                    q.setText("Quality · " + QUALITIES[n]);
                                }));
        settings.addView(paper);
        settings.addView(q);
        PageSheet sheet = new PageSheet(this).title("Save scan").view(settings);
        settings.addView(
                ui.button(
                        "JPEG · page " + (index + 1),
                        false,
                        () -> {
                            sheet.dismiss();
                            export(false);
                        }));
        sheet.positive("Save PDF", (d, w) -> export(true)).negative("Cancel", null).show();
    }

    private void export(boolean pdf) {
        List<Page> selected =
                pdf ? new ArrayList<>(pages) : Collections.singletonList(pages.get(index));
        if (staged != null) discard(staged);
        work(
                "Preparing " + (pdf ? "PDF" : "JPEG"),
                () -> {
                    ArrayList<File> encoded = new ArrayList<>();
                    File output = temp(pdf ? ".pdf" : ".jpg");
                    boolean complete = false;
                    try {
                        int edge =
                                Math.min(
                                        EDGES[quality],
                                        (int) Math.sqrt(Runtime.getRuntime().maxMemory() / 18.));
                        for (Page page : selected) {
                            progress(encoded.size(), selected.size());
                            File jpg = pdf ? temp(".jpg") : output;
                            encoded.add(jpg);
                            ScannerEngine.jpeg(
                                    ScannerEngine.render(
                                            page.file,
                                            page.corners,
                                            page.rotation,
                                            page.filter,
                                            edge),
                                    jpg,
                                    JPEG[quality]);
                        }
                        if (pdf)
                            ImageEngine.createScans(encoded, output, SIZES[size], this::progress);
                        complete = true;
                        return output;
                    } finally {
                        if (pdf) for (File f : encoded) f.delete();
                        if (!complete) output.delete();
                    }
                },
                file -> {
                    staged = file;
                    save(
                            file,
                            pdf ? "Scan.pdf" : "Scan-page-" + (index + 1) + ".jpg",
                            () -> discard(file));
                });
    }

    @Override
    public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        if (live && preview != null) preview.post(this::openCamera);
    }

    @Override
    public void onBackPressed() {
        if (working()) return;
        if (cropping) {
            review();
            return;
        }
        if (live && !pages.isEmpty()) {
            replace = -1;
            review();
            return;
        }
        if (!pages.isEmpty()) {
            new PageSheet(this)
                    .title("Close scan?")
                    .message("Unsaved pages will be discarded.")
                    .negative("Keep scanning", null)
                    .positive("Close", (d, w) -> finish())
                    .show();
            return;
        }
        finish();
    }

    @Override
    protected void onDestroy() {
        revision++;
        previews.shutdownNow();
        if (overlay != null) overlay.display(null, null);
        if (displayed != null) {
            displayed.recycle();
            displayed = null;
        }
        if (camera != null) camera.close();
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY);
        super.onDestroy();
    }
}
