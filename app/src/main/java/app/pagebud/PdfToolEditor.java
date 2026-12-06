package app.pagebud;

import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.text.method.PasswordTransformationMethod;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;

import java.io.File;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Locale;
import java.util.function.IntConsumer;

/** Editor for the single-document PDF tools. Background jobs receive snapshots of page settings. */
final class PdfToolEditor {
    enum Tool {
        RASTER("pdf-image", "PDF to Image", "Save PDF pages as JPG or PNG"),
        PROTECT("protect", "Protect PDF", "Require a password to open a PDF"),
        UNLOCK("unlock", "Unlock PDF", "Remove PDF encryption with your password"),
        NUMBER("number", "Page Numbering", "Add page numbers to a PDF"),
        CROP("crop", "Crop PDF", "Adjust visible page margins");

        final String id, title, description;
        Tool(String id, String title, String description) {
            this.id = id;
            this.title = title;
            this.description = description;
        }

        static Tool from(String id) {
            for (Tool tool : values()) if (tool.id.equals(id)) return tool;
            return null;
        }
    }

    private static final String[] FORMATS = {"JPG", "PNG"};
    private static final String[] DPI = {"150 DPI", "200 DPI", "300 DPI"};
    private static final int[] RESOLUTION = {150, 200, 300};
    private static final String[] PLACEMENTS = {
        "Top left", "Top center", "Top right", "Bottom left", "Bottom center", "Bottom right"
    };
    private static final String[] PATTERNS = {"1", "Page 1", "1 of 10"};
    private static final String[] COLOR_NAMES = {"Black", "White", "Dark blue", "Dark red"};
    private static final int[] COLORS = {Color.BLACK, Color.WHITE, 0xff163f89, 0xff941e2b};
    private static final String[] CROP_SCOPE = {"This page", "Selected pages", "All pages"};
    private static final String[] IMAGE_SCOPE = {"All pages", "Selected pages", "Page ranges"};
    private static final String[] NUMBER_SCOPE = {"All pages", "Page ranges"};

    private final MainActivity host;
    private final Tool tool;
    private final PreviewLoader renderer;
    private final BitSet selected = new BitSet();
    private final ArrayDeque<PdfToolEngine.Bounds[]> history = new ArrayDeque<>();
    private MainActivity.Input source;
    private File staged;
    private PdfToolEngine.Protection protection;
    private PdfToolEngine.Geometry[] geometry;
    private PdfToolEngine.Bounds[] crops;
    private int page, scope, format, dpi, quality = 90, placement = 4, color;
    private String rangeText = "1";
    private BitSet ranges;
    private boolean cropDirty;
    private TextView pageLabel, previewStatus, numberStatus;
    private Button previous, next, selectionButton, rangeButton, undoButton, saveButton;
    private PdfToolPreview preview;
    private EditText startField, sizeField, marginField, password, confirmation;

    PdfToolEditor(MainActivity host, Tool tool, PreviewLoader renderer) {
        this.host = host;
        this.tool = tool;
        this.renderer = renderer;
    }

    void show() {
        LinearLayout shell = host.ui.column(720, false);
        shell.setBackgroundColor(host.paper());
        LinearLayout header = new LinearLayout(host);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(host.ui.action("back", "Back", false, () -> { if (!back()) host.home(); }),
                host.dp(48), host.dp(48));
        TextView title = host.ui.text(tool.title, 28, host.ink(), true);
        title.setPadding(host.dp(12), 0, 0, 0);
        if (Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        shell.addView(header);

        ScrollView scroll = new ScrollView(host);
        scroll.setFillViewport(true);
        LinearLayout body = column();
        body.setFocusableInTouchMode(true);
        scroll.addView(body);
        shell.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        if (source == null) {
            body.setGravity(Gravity.CENTER);
            body.addView(new Mark(host,tool.id,host.accent()),host.dp(24),host.dp(24));
            TextView detail=label(tool.description);
            detail.setGravity(Gravity.CENTER);
            add(body,detail);
            add(shell, host.ui.button("Choose PDF", true, this::choose));
        } else {
            LinearLayout document=new LinearLayout(host);
            document.setGravity(Gravity.CENTER_VERTICAL);
            ImageView thumbnail=new ImageView(host);
            LinearLayout metadata=column();
            metadata.setPadding(host.dp(8),0,host.dp(8),0);
            metadata.addView(host.ui.text(source.name,16,host.ink(),true));
            String size=android.text.format.Formatter.formatShortFileSize(host,source.file.length());
            TextView detail=label(size);
            metadata.addView(detail);
            if (protection != PdfToolEngine.Protection.PASSWORD) {
                document.addView(thumbnail,host.dp(40),host.dp(56));
                renderer.load(source.file,0,host.dp(64),thumbnail);
                if (geometry!=null) detail.setText(size+" · "+geometry.length+" pages");
                else renderer.count(source.file,(count,error)->{
                    if (count>0) detail.setText(size+" · "+count+" pages");
                });
            } else detail.setText(size+" · Encrypted");
            document.addView(metadata,new LinearLayout.LayoutParams(0,-2,1));
            document.addView(host.ui.button("Replace",false,this::replace));
            add(body,document);
            if (tool == Tool.PROTECT || tool == Tool.UNLOCK) passwordFields(body);
            else {
                if (tool == Tool.CROP)
                    add(body, label("Drag the handles or enter margins. Cropped content remains recoverable in the PDF."));
                pagePreview(body);
                switch (tool) {
                    case RASTER: imageOptions(body); break;
                    case NUMBER: numberOptions(body); break;
                    case CROP: cropOptions(body); break;
                    default: throw new AssertionError(tool);
                }
                showPage();
            }
            String save = tool == Tool.RASTER ? "Convert" : tool == Tool.PROTECT ? "Protect" :
                    tool == Tool.UNLOCK ? "Unlock" : "Save PDF";
            saveButton = host.ui.button(save, true, this::export);
            add(shell, saveButton);
            updateSave();
        }
        FrameLayout stage = new FrameLayout(host);
        stage.addView(shell, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER_HORIZONTAL));
        host.screen(stage);
        body.requestFocus();
    }

    private void replace() {
        if (cropDirty) new PageSheet(host).title("Replace PDF?").message("Replacing this PDF discards its crop adjustments.")
                .negative("Cancel",null).positive("Choose PDF",(d,w)->choose()).show();
        else choose();
    }

    private void useSource(MainActivity.Input input) {
        if (source!=null) host.discard(source.file);
        clearPasswords();
        source=input;
        selected.clear();
        history.clear();
        page=0;
        scope=0;
        rangeText="1";
        cropDirty=false;
    }

    private void choose() {
        host.pick(false, false, files -> {
            if (files.isEmpty()) return;
            MainActivity.Input input = files.get(0);
            if (tool == Tool.PROTECT || tool == Tool.UNLOCK) {
                host.work("Checking PDF", () -> PdfToolEngine.protection(input.file), state -> {
                    if (tool == Tool.UNLOCK && state == PdfToolEngine.Protection.NONE) {
                        host.discard(input.file);
                        host.error("This PDF is already unlocked.");
                    } else if (tool == Tool.PROTECT && state != PdfToolEngine.Protection.NONE) {
                        host.discard(input.file);
                        host.error("This PDF is already encrypted. Open it in Unlock PDF first.");
                    } else {
                        useSource(input);
                        protection = state;
                        show();
                    }
                });
            } else {
                host.work("Reading page sizes", () -> PdfToolEngine.geometry(input.file, host::progress), sizes -> {
                    useSource(input);
                    geometry = sizes;
                    ranges = single(0);
                    if (tool == Tool.CROP) crops = new PdfToolEngine.Bounds[sizes.length];
                    show();
                });
            }
        });
    }

    private void passwordFields(LinearLayout body) {
        boolean protect = tool == Tool.PROTECT;
        add(body, label(protect ? "A password will be required each time this copy is opened." :
                protection == PdfToolEngine.Protection.OPENS_EMPTY
                    ? "This PDF opens without a password. Enter the owner password if the document has restrictions."
                    : "Enter the document password. Restricted files require the owner password."));
        password = passwordField("Password");
        add(body, password);
        if (protect) {
            confirmation = passwordField("Confirm password");
            add(body, confirmation);
        }
        CheckBox visible = checkBox("Show password");
        visible.setOnCheckedChangeListener((button, checked) -> {
            visibility(password, checked);
            if (confirmation != null) visibility(confirmation, checked);
        });
        add(body, visible);
    }

    private EditText passwordField(String name) {
        EditText field = field(name, "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        field.setTypeface(Typeface.DEFAULT);
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(1024)});
        field.setSaveEnabled(false);
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        field.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        return field;
    }

    private static void visibility(EditText field, boolean show) {
        int end = field.getSelectionEnd();
        field.setTransformationMethod(show ? null : PasswordTransformationMethod.getInstance());
        if (end >= 0) field.setSelection(end);
    }

    private void pagePreview(LinearLayout body) {
        LinearLayout nav = new LinearLayout(host);
        previous = host.ui.button("‹", false, () -> navigate(page - 1));
        previous.setContentDescription("Previous page");
        next = host.ui.button("›", false, () -> navigate(page + 1));
        next.setContentDescription("Next page");
        pageLabel = host.ui.button("", false, this::jump);
        nav.addView(previous, host.dp(48), -2);
        LinearLayout.LayoutParams center = new LinearLayout.LayoutParams(0, -2, 1);
        center.setMargins(host.dp(8), 0, host.dp(8), 0);
        nav.addView(pageLabel, center);
        nav.addView(next, host.dp(48), -2);
        add(body, nav);
        preview = new PdfToolPreview(host);
        add(body, preview, host.dp(280));
        previewStatus = label("");
        previewStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        previewStatus.setVisibility(View.GONE);
        add(body, previewStatus);
    }

    private void showPage() {
        pageLabel.setText("Page " + (page + 1) + " of " + geometry.length);
        enabled(previous, page > 0);
        enabled(next, page + 1 < geometry.length);
        preview.setContentDescription("Preview of page " + (page + 1));
        preview.page(geometry[page]);
        previewStatus.setVisibility(View.GONE);
        renderer.load(source.file, page, Math.min(host.dp(560), 1200), preview, (w, h, error) -> {
            previewStatus.setText(error);
            previewStatus.setVisibility(error == null ? View.GONE : View.VISIBLE);
        });
        updateControls();
    }

    private void navigate(int to) {
        if (to >= 0 && to < geometry.length) {
            page = to;
            showPage();
        }
    }

    private void jump() {
        EditText index = field("Page number", Integer.toString(page + 1), InputType.TYPE_CLASS_NUMBER);
        PageSheet sheet = new PageSheet(host).title("Go to page").view(index).negative("Cancel", null);
        applySheet(sheet, "Go", () -> {
            int target = integer(index, 1, geometry.length, "Page number");
            navigate(target - 1);
        });
    }

    private void imageOptions(LinearLayout body) {
        pageScope(body, IMAGE_SCOPE);
        LinearLayout qualitySettings = column();
        choice(body, "Image format", FORMATS, format, i -> {
            format = i;
            qualitySettings.setVisibility(i == 0 ? View.VISIBLE : View.GONE);
        });
        choice(body, "Resolution", DPI, dpi, i -> dpi = i);
        TextView value = label("JPEG quality " + quality + "%");
        SeekBar slider = new SeekBar(host);
        slider.setContentDescription("JPEG quality");
        slider.setMax(99);
        slider.setProgress(quality - 1);
        slider.setMinimumHeight(host.dp(48));
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                quality = progress + 1;
                value.setText("JPEG quality " + quality + "%");
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });
        qualitySettings.addView(value);
        qualitySettings.addView(slider);
        add(body, qualitySettings);
    }

    private void numberOptions(LinearLayout body) {
        numberStatus = label("");
        numberStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(body, numberStatus);
        pageScope(body, NUMBER_SCOPE);
        choice(body, "Placement", PLACEMENTS, placement, i -> { placement = i; updateNumber(); });
        choice(body, "Number format", PATTERNS, format, i -> { format = i; updateNumber(); });
        choice(body, "Number color", COLOR_NAMES, color, i -> { color = i; updateNumber(); });
        startField = numberField(body, "Starting number", "1", false);
        sizeField = numberField(body, "Font size (pt)", "12", true);
        marginField = numberField(body, "Margin (pt)", "18", true);
        TextWatcher watcher = new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { updateNumber(); }
            @Override public void afterTextChanged(Editable s) {}
        };
        for (EditText input : new EditText[]{startField, sizeField, marginField}) input.addTextChangedListener(watcher);
    }

    private PdfToolEngine.Numbers numberStyle() {
        return new PdfToolEngine.Numbers(integer(startField, 1, 9999999, "Starting number"),
                decimal(sizeField, "Font size"), decimal(marginField, "Margin"), placement, format, COLORS[color]);
    }

    private void updateNumber() {
        if (numberStatus == null || startField == null) return;
        try {
            BitSet pages = exportPages();
            PdfToolEngine.Numbers style = numberStyle();
            boolean included = pages.get(page);
            String text = included ? style.label(pages.get(0, page).cardinality(), pages.cardinality()) : null;
            boolean fits = preview.number(style, text);
            numberStatus.setText(!included ? "This page is outside the numbering range." :
                    !fits ? "The number does not fit on this page." : "");
            numberStatus.setVisibility(included && fits ? View.GONE : View.VISIBLE);
        } catch (IllegalArgumentException invalid) {
            preview.number(null, null);
            numberStatus.setText(invalid.getMessage());
            numberStatus.setVisibility(View.VISIBLE);
        }
    }

    private void cropOptions(LinearLayout body) {
        pageScope(body, CROP_SCOPE);
        add(body, host.ui.button("Adjust margins", false, this::adjustMargins));
        add(body, host.ui.button("Detect white margins", false, this::autoCrop));
        LinearLayout actions = new LinearLayout(host);
        undoButton = host.ui.button("Undo", false, () -> {
            if (history.isEmpty()) return;
            crops = history.pop();
            cropDirty = true;
            updateControls();
        });
        actions.addView(undoButton, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams reset = new LinearLayout.LayoutParams(0, -2, 1);
        reset.setMarginStart(host.dp(PageUi.GAP));
        actions.addView(host.ui.button("Reset crop", false, () -> {
            BitSet targets = cropTargets();
            if (targets.isEmpty()) { host.error("Select at least one page first."); return; }
            applyCrop(targets, PdfToolEngine.Bounds.FULL);
        }), reset);
        add(body, actions);
    }

    private void pageScope(LinearLayout body, String[] values) {
        choice(body, tool == Tool.CROP ? "Crop scope" : "Pages", values, scope, i -> {
            scope = i;
            updateControls();
        });
        if (tool != Tool.NUMBER) {
            selectionButton = host.ui.button("Select pages", false, this::selectPages);
            add(body, selectionButton);
        }
        if (tool != Tool.CROP) {
            rangeButton = host.ui.button("Edit ranges", false, this::editRanges);
            add(body, rangeButton);
        }
    }

    private void updateControls() {
        if (selectionButton != null) {
            selectionButton.setText(selected.isEmpty() ? "Select pages" : "Select pages (" + selected.cardinality() + ")");
            selectionButton.setVisibility(scope == 1 ? View.VISIBLE : View.GONE);
        }
        if (rangeButton != null) {
            rangeButton.setVisibility(scope == (tool == Tool.RASTER ? 2 : 1) ? View.VISIBLE : View.GONE);
            int count = ranges.cardinality();
            rangeButton.setText("Edit ranges · " + count + (count == 1 ? " page" : " pages"));
        }
        if (tool == Tool.NUMBER) updateNumber();
        if (tool == Tool.CROP) {
            PdfToolEngine.Bounds bounds = currentCrop();
            preview.crop(bounds, scope == 1 && !selected.get(page) ? null : this::dragCrop);
            enabled(undoButton, !history.isEmpty());
        }
        updateSave();
    }

    private void updateSave() {
        if (saveButton != null && tool == Tool.CROP)
            enabled(saveButton, Arrays.stream(crops).anyMatch(crop -> crop != null));
    }

    private void selectPages() {
        BitSet draft = (BitSet) selected.clone();
        ListView list = new ListView(host);
        list.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
        list.setDividerHeight(0);
        list.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return geometry.length; }
            @Override public Object getItem(int position) { return position; }
            @Override public long getItemId(int position) { return position; }
            @Override public View getView(int position, View convert, android.view.ViewGroup parent) {
                CheckedTextView item = convert == null ? (CheckedTextView) host.getLayoutInflater()
                        .inflate(android.R.layout.simple_list_item_multiple_choice, parent, false) : (CheckedTextView) convert;
                item.setText("Page " + (position + 1));
                item.setTextColor(host.ink());
                item.setCheckMarkTintList(android.content.res.ColorStateList.valueOf(host.accent()));
                return item;
            }
        });
        for (int p = draft.nextSetBit(0); p >= 0; p = draft.nextSetBit(p + 1)) list.setItemChecked(p, true);
        list.setSelection(page);
        list.setOnItemClickListener((parent, view, position, id) -> draft.set(position, list.isItemChecked(position)));
        list.setOnTouchListener((v, event) -> {
            v.getParent().requestDisallowInterceptTouchEvent(true);
            return false;
        });
        FrameLayout frame = new FrameLayout(host);
        frame.addView(list, new FrameLayout.LayoutParams(-1,
                Math.min(host.dp(280), host.getResources().getDisplayMetrics().heightPixels / 3)));
        new PageSheet(host).title("Select pages").view(frame).negative("Cancel", null)
                .positive("Done", (d, w) -> {
                    selected.clear();
                    selected.or(draft);
                    updateControls();
                }).show();
    }

    private void editRanges() {
        EditText input = field("Page ranges", rangeText, InputType.TYPE_CLASS_TEXT);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(16384)});
        PageSheet sheet = new PageSheet(host).title("Page ranges").message("Use commas between pages or ranges, such as 1–3, 5.")
                .view(input).negative("Cancel", null);
        applySheet(sheet, "Apply", () -> {
            String value = input.getText().toString();
            ranges = PdfToolEngine.ranges(value, geometry.length);
            rangeText = value;
            updateControls();
        });
    }

    private BitSet exportPages() {
        if (scope == 0) return PdfToolEngine.all(geometry.length);
        if (tool == Tool.RASTER && scope == 1) return (BitSet) selected.clone();
        return (BitSet) ranges.clone();
    }

    private BitSet cropTargets() {
        if (scope == 2) return PdfToolEngine.all(geometry.length);
        if (scope == 1) return (BitSet) selected.clone();
        return single(page);
    }

    private static BitSet single(int page) {
        BitSet pages = new BitSet();
        pages.set(page);
        return pages;
    }

    private PdfToolEngine.Bounds currentCrop() {
        return crops[page] == null ? PdfToolEngine.Bounds.FULL : crops[page];
    }

    private void dragCrop(PdfToolEngine.Bounds crop) {
        applyCrop(cropTargets(), crop);
    }

    private void applyCrop(BitSet pages, PdfToolEngine.Bounds crop) {
        PdfToolEngine.Bounds[] plan = crops.clone();
        for (int p = pages.nextSetBit(0); p >= 0; p = pages.nextSetBit(p + 1))
            plan[p] = crop.isFull() ? null : crop;
        setCrops(plan);
    }

    private void setCrops(PdfToolEngine.Bounds[] plan) {
        for (int i = 0; i < crops.length; i++) {
            if (crops[i] == plan[i] || (crops[i] != null && crops[i].same(plan[i]))) continue;
            if (history.size() == 20) history.removeLast();
            history.push(crops);
            crops = plan;
            cropDirty = true;
            break;
        }
        updateControls();
    }

    private void adjustMargins() {
        BitSet targets = cropTargets();
        if (targets.isEmpty()) { host.error("Select at least one page first."); return; }
        PdfToolEngine.Bounds crop = currentCrop();
        PdfToolEngine.Geometry size = geometry[page];
        LinearLayout fields = column();
        EditText left = numberField(fields, "Left margin (pt)", points(crop.left * size.width()), true);
        EditText top = numberField(fields, "Top margin (pt)", points(crop.top * size.height()), true);
        EditText right = numberField(fields, "Right margin (pt)", points((1 - crop.right) * size.width()), true);
        EditText bottom = numberField(fields, "Bottom margin (pt)", points((1 - crop.bottom) * size.height()), true);
        PageSheet sheet = new PageSheet(host).title("Crop margins").view(fields).negative("Cancel", null);
        applySheet(sheet, "Apply", () -> {
            float l = decimal(left, "Left margin"), t = decimal(top, "Top margin");
            float r = decimal(right, "Right margin"), b = decimal(bottom, "Bottom margin");
            PdfToolEngine.Bounds[] plan = crops.clone();
            for (int p = targets.nextSetBit(0); p >= 0; p = targets.nextSetBit(p + 1)) {
                try {
                    PdfToolEngine.Bounds bounds = geometry[p].margins(l, t, r, b);
                    plan[p] = bounds.isFull() ? null : bounds;
                } catch (IllegalArgumentException invalid) {
                    throw new IllegalArgumentException("The margins leave no visible area on page " + (p + 1) + ".");
                }
            }
            setCrops(plan);
        });
    }

    private void autoCrop() {
        BitSet targets = cropTargets();
        if (targets.isEmpty()) { host.error("Select at least one page first."); return; }
        PdfToolEngine.Bounds[] plan = crops.clone();
        host.work("Detecting white margins", () -> {
            int done = 0, total = targets.cardinality();
            for (int p = targets.nextSetBit(0); p >= 0; p = targets.nextSetBit(p + 1)) {
                host.progress(done, total);
                PdfToolEngine.Bounds bounds = renderer.contentBounds(source.file, p, geometry[p]);
                plan[p] = bounds.isFull() ? null : bounds;
                done++;
            }
            host.progress(total, total);
            return plan;
        }, this::setCrops);
    }

    private void export() {
        switch (tool) {
            case RASTER: imageExportOptions(); break;
            case PROTECT: case UNLOCK: exportSecurity(); break;
            case NUMBER:
                try {
                    PdfToolEngine.Numbers style = numberStyle();
                    BitSet pages = exportPages();
                    stage("Adding page numbers", "-numbered.pdf", out ->
                            PdfToolEngine.number(source.file, out, pages, style, host.getAssets(), host::progress));
                } catch (IllegalArgumentException invalid) { host.error(invalid.getMessage()); }
                break;
            case CROP:
                PdfToolEngine.Bounds[] plan = crops.clone();
                stage("Cropping PDF", "-cropped.pdf", out -> PdfToolEngine.crop(source.file, out, plan, host::progress));
                break;
        }
    }

    private void imageExportOptions() {
        BitSet pages = exportPages();
        if (pages.isEmpty()) { host.error("Select at least one page first."); return; }
        if (pages.cardinality() == 1) {
            exportImages(pages, false);
        } else {
            PageSheet sheet = new PageSheet(host).title("Export images")
                    .positive("Save " + pages.cardinality() + " images as ZIP", (d, w) -> exportImages(pages, true));
            if (pages.get(page)) sheet.negative("Save page " + (page + 1), (d, w) -> exportImages(single(page), false));
            else sheet.message("Navigate to a selected page to save it individually.").negative("Cancel", null);
            sheet.show();
        }
    }

    private void exportImages(BitSet pages, boolean archive) {
        boolean png = format == 1;
        int resolution = RESOLUTION[dpi], jpegQuality = quality;
        String suffix = archive ? "-images.zip" : "-" + PdfImageExport.pageName(pages.nextSetBit(0), png);
        stage("Rendering PDF pages", suffix, out ->
                PdfImageExport.write(source.file, out, geometry, pages, resolution, png, jpegQuality,
                        archive, renderer, host::progress));
    }

    private void exportSecurity() {
        boolean protect = tool == Tool.PROTECT;
        char[] secret = passwordChars(password);
        try {
            if (protect) {
                PdfToolEngine.validatePassword(secret);
                char[] repeated = passwordChars(confirmation);
                try {
                    if (!Arrays.equals(secret, repeated)) throw new IllegalArgumentException("The passwords do not match.");
                } finally { Arrays.fill(repeated, '\0'); }
            } else if (secret.length == 0 && protection == PdfToolEngine.Protection.PASSWORD) {
                throw new IllegalArgumentException("Enter the PDF password.");
            }
        } catch (IllegalArgumentException invalid) {
            Arrays.fill(secret, '\0');
            host.error(invalid.getMessage());
            return;
        }
        clearPasswords();
        InputMethodManager keyboard = host.getSystemService(InputMethodManager.class);
        if (keyboard != null) keyboard.hideSoftInputFromWindow(password.getWindowToken(), 0);
        stage(protect ? "Encrypting PDF" : "Unlocking PDF", protect ? "-protected.pdf" : "-unlocked.pdf", out -> {
            if (protect) PdfToolEngine.protect(source.file, out, secret, host::progress);
            else PdfToolEngine.unlock(source.file, out, secret, host::progress);
        }, () -> Arrays.fill(secret, '\0'));
    }

    private static char[] passwordChars(EditText field) {
        Editable text = field.getText();
        char[] copy = new char[text.length()];
        text.getChars(0, text.length(), copy, 0);
        return copy;
    }

    private void clearPasswords() {
        if (password != null) password.getText().clear();
        if (confirmation != null) confirmation.getText().clear();
    }

    interface Write { void run(File out) throws Exception; }

    private void stage(String title, String suffix, Write task) { stage(title, suffix, task, () -> {}); }

    private void stage(String title, String suffix, Write task, Runnable cleanup) {
        if (staged != null) host.discard(staged);
        String extension = suffix.substring(suffix.lastIndexOf('.'));
        File out = host.temp(extension);
        staged = out;
        String base = source.name.replaceFirst("(?i)\\.pdf$", "");
        // Leave room for the suffix when the Android picker sanitizes the suggested filename.
        if (base.length() > 140) base = base.substring(0, 140);
        String name = base + suffix;
        host.workWithCleanup(title, () -> {
            task.run(out);
            return out;
        }, ready -> host.save(ready, name, () -> {
            if (tool == Tool.CROP) cropDirty = false;
            host.discard(ready);
            if (staged == ready) staged = null;
        }), cleanup);
    }

    boolean back() {
        if (tool != Tool.CROP || !cropDirty) return false;
        new PageSheet(host).title("Leave this edit?").message("Unsaved crop adjustments will be discarded.")
                .negative("Keep editing", null).positive("Leave", (d, w) -> host.home()).show();
        return true;
    }

    void close() { clearPasswords(); }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(host);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private TextView label(String value) { return host.ui.text(value, 14, host.muted(), false); }

    private void add(LinearLayout layout, View view) { add(layout, view, -2); }

    private void add(LinearLayout layout, View view, int height) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, height);
        params.topMargin = host.dp(PageUi.GAP);
        layout.addView(view, params);
    }

    private void choice(LinearLayout body, String label, String[] options, int initial, IntConsumer update) {
        add(body, host.ui.text(label, 14, host.ink(), true));
        Button button = host.ui.button(options[initial], false, () -> {});
        button.setTag(initial);
        button.setContentDescription(label + ", " + options[initial]);
        button.setOnClickListener(v -> new PageSheet(host).title(label).choices(options, (int) button.getTag(), (d, i) -> {
            button.setTag(i);
            button.setText(options[i]);
            button.setContentDescription(label + ", " + options[i]);
            update.accept(i);
        }).negative("Cancel", null).show());
        add(body, button);
    }

    private CheckBox checkBox(String text) {
        CheckBox box = new CheckBox(host);
        box.setText(text);
        box.setTextColor(host.ink());
        box.setButtonTintList(android.content.res.ColorStateList.valueOf(host.accent()));
        box.setMinimumHeight(host.dp(48));
        return box;
    }

    private EditText numberField(LinearLayout body, String caption, String value, boolean fractional) {
        TextView label = host.ui.text(caption, 14, host.ink(), true);
        EditText input = field(caption, value, InputType.TYPE_CLASS_NUMBER | (fractional ? InputType.TYPE_NUMBER_FLAG_DECIMAL : 0));
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(12)});
        input.setId(View.generateViewId());
        label.setLabelFor(input.getId());
        add(body, label);
        add(body, input);
        return input;
    }

    private EditText field(String caption, String value, int type) {
        EditText field = new EditText(host);
        field.setSingleLine(true);
        field.setInputType(type);
        field.setTextColor(host.ink());
        field.setHintTextColor(host.muted());
        field.setTextSize(16);
        field.setMinimumHeight(host.dp(48));
        field.setHint(caption);
        field.setText(value);
        return field;
    }

    private static int integer(EditText field, int low, int high, String label) {
        try {
            int value = Integer.parseInt(field.getText().toString());
            if (value >= low && value <= high) return value;
        } catch (NumberFormatException invalid) { /* Report the accepted range below. */ }
        throw new IllegalArgumentException(label + " must be between " + low + " and " + high + ".");
    }

    private static float decimal(EditText input, String label) {
        try {
            float value = Float.parseFloat(input.getText().toString().replace(',', '.'));
            if (Float.isFinite(value) && value >= 0) return value;
        } catch (NumberFormatException invalid) { /* Report the field below. */ }
        throw new IllegalArgumentException("Enter a valid value for " + label.toLowerCase(Locale.ROOT) + ".");
    }

    private static String points(float value) { return String.format(Locale.ROOT, "%.2f", value); }

    private void applySheet(PageSheet sheet, String action, Runnable apply) {
        sheet.positive(action, null).show();
        sheet.getButton(PageSheet.BUTTON_POSITIVE).setOnClickListener(v -> {
            try {
                apply.run();
                sheet.dismiss();
            } catch (IllegalArgumentException invalid) { host.error(invalid.getMessage()); }
        });
    }

    private static void enabled(View view, boolean enabled) {
        view.setEnabled(enabled);
        view.setAlpha(enabled ? 1 : .45f);
    }
}
