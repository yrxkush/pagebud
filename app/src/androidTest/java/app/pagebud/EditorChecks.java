package app.pagebud;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.*;
import android.view.accessibility.AccessibilityNodeInfo;
import android.util.Log;
import android.view.*;
import android.widget.TextView;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.pdmodel.PDPage;
import java.io.*;
import java.util.*;
import java.util.zip.*;

/** End-to-end debug instrumentation. Replaces external picker UI with synthetic content URIs. */
public final class EditorChecks extends Instrumentation {
    private MainActivity activity;
    private final List<String> passed = new ArrayList<>();
    private static final String AUTH = "content://app.pagebud.debug.test.fixtures/";
    private String only,theme;
    private String lastOutput;
    @Override public void onCreate(Bundle b) { super.onCreate(b); only=b==null?null:b.getString("tool"); theme=b==null?null:b.getString("theme");start(); }
    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            if ("scanner-photos".equals(only)) {
                result.putString("stream",ScannerChecks.photos(getTargetContext()));finish(Activity.RESULT_OK,result);return;
            }
            if ("scanner-engine".equals(only)) {
                result.putString("stream","\nPASS "+ScannerChecks.run(getTargetContext())+"\n");
                finish(Activity.RESULT_OK,result);return;
            }
            if ("share-provider".equals(only)) {
                ShareChecks.run(getTargetContext());
                result.putString("stream", "\nPASS readonly share provider, expiry, safe filenames, independent lifetime\n");
                finish(Activity.RESULT_OK, result);
                return;
            }
            Intent intent = new Intent(Intent.ACTION_MAIN).setClassName(getTargetContext(), MainActivity.class.getName())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity = (MainActivity) startActivitySync(intent);
            if ("pdf-tools-engine".equals(only)) {
                await("Quick tools");
                pass(PdfToolChecks.run(activity));
            }
            if ("pdf-tools-ui".equals(only)) pdfToolsUi();
            if("scanner".equals(only) || "scanner-denied".equals(only) || "scanner-auto".equals(only)){
                if(theme!=null){
                    click("Appearance");click(new String[]{"Follow system","Light","Dark","AMOLED black"}[Integer.parseInt(theme)]);
                }
                if("scanner-denied".equals(only)){
                    click("Scan Document");
                    click(Build.VERSION.SDK_INT < 29 ? "Deny" : "Don’t allow");await("Allow camera access or choose Gallery");
                    pick("Gallery","first.png");await("Page 1 of 1");click("Save");
                    File jpg=exported("JPEG · page 1",".jpg");check(jpg.delete(),"Saved JPEG missing");
                    pass("gallery import and save following camera denial");
                } else if("scanner-auto".equals(only)){
                    click("Scan Document");click("Batch off");await("1 page in batch · Frame the next page");
                    SystemClock.sleep(2200);click("Pages");await("Page 1 of 1");
                    pass("stable camera document automatically captured once in continuous batch");
                } else scanner();
            }
            if (only==null || only.equals("merge")) merge();
            if (only==null || only.equals("image")) images();
            if (only==null || only.equals("organize")) organize();
            if (only==null || only.equals("split")) split();
            if (only==null || only.equals("compress")) compress();
            if (only==null || only.equals("jpeg-pair")) checkJpegPair();
            if (only==null || only.equals("drag-merge")) dragMerge();
            if (only==null || only.equals("drag-image")) dragImages();
            if (only==null || only.equals("drag-pages")) dragPages();
            if (only==null || only.equals("viewer")) viewer();
            check(!passed.isEmpty(),"Unknown tool test "+only);
            result.putString("stream", "\nPASS " + passed + "\n"); finish(Activity.RESULT_OK,result);
        } catch (Throwable e) {
            Log.e("PagebudChecks","Failure",e);
            result.putString("stream","\nCompleted " + passed + "\n" + Log.getStackTraceString(e));
            finish(Activity.RESULT_CANCELED,result);
        }
    }
    private static void check(boolean ok,String message) { if (!ok) throw new AssertionError(message); }
    private void pass(String name) { passed.add(name); Log.i("PagebudChecks","PASS " + name); }
    private static Uri uri(String name) { return Uri.parse(AUTH + name); }
    private void fresh(String tool) {
        runOnMainSync(() -> activity.home());
        click(tool);
    }
    private AccessibilityNodeInfo node(AccessibilityNodeInfo root,String text) {
        if(root==null)return null;
        String description=String.valueOf(root.getContentDescription());
        if(text.equalsIgnoreCase(String.valueOf(root.getText())) || text.equalsIgnoreCase(description)
                || description.startsWith(text+". ")) return root;
        for(int i=0;i<root.getChildCount();i++) {
            AccessibilityNodeInfo found=node(root.getChild(i),text); if(found!=null)return found;
        }
        return null;
    }
    private AccessibilityNodeInfo await(String text) {
        long end=SystemClock.uptimeMillis()+45000;
        while(SystemClock.uptimeMillis()<end) {
            AccessibilityNodeInfo n=node(getUiAutomation().getRootInActiveWindow(),text);
            if(n!=null)return n;
            SystemClock.sleep(200);
        }
        throw new AssertionError("Timed out waiting for " + text + ", visible: " + tree(getUiAutomation().getRootInActiveWindow()));
    }
    private String tree(AccessibilityNodeInfo n) {
        if(n==null)return "";
        String s=n.getText()==null?"":(" "+n.getText());
        if(n.getContentDescription()!=null)s+=" ["+n.getContentDescription()+"]";
        for(int i=0;i<n.getChildCount();i++)s+=tree(n.getChild(i));
        return s;
    }
    private View control(View v,String label) {
        if (!v.isShown()) return null;
        boolean match=(v instanceof TextView && label.equalsIgnoreCase(String.valueOf(((TextView)v).getText())))
                || label.equals(String.valueOf(v.getContentDescription()));
        if (match) {
            while(v!=null&&!v.isClickable())v=v.getParent() instanceof View?(View)v.getParent():null;
            return v;
        }
        if(v instanceof ViewGroup) {
            ViewGroup g=(ViewGroup)v;
            for (int i=0;i<g.getChildCount();i++) { View found=control(g.getChildAt(i),label); if(found!=null)return found; }
        }
        return null;
    }
    @SuppressWarnings("unchecked")
    private List<View> windows() {
        if(Build.VERSION.SDK_INT>=29)return android.view.inspector.WindowInspector.getGlobalWindowViews();
        // Test-only fallback for enumerating app-owned modal windows on API 26–28.
        try {
            Class<?> type=Class.forName("android.view.WindowManagerGlobal");
            Object manager=type.getDeclaredMethod("getInstance").invoke(null);
            java.lang.reflect.Field field=type.getDeclaredField("mViews"); field.setAccessible(true);
            return new ArrayList<>((List<View>)field.get(manager));
        } catch(ReflectiveOperationException denied) {
            return Collections.singletonList(activity.getWindow().getDecorView());
        }
    }
    private void click(String text) {
        Log.i("PagebudChecks","Click " + text);
        long end=SystemClock.uptimeMillis()+45000;
        while(SystemClock.uptimeMillis()<end) {
            boolean[] handled={false};
            runOnMainSync(() -> {
                List<View> roots=windows();
                for(int i=roots.size()-1;i>=0;i--) {
                    View root=roots.get(i); if(!root.isShown() || !root.hasWindowFocus())continue;
                    View v=control(root,text);
                    if (v!=null && v.isEnabled()) handled[0]=v.performClick();
                    break;
                }
            });
            if(handled[0]) { waitForIdleSync(); return; }
            AccessibilityNodeInfo n=node(getUiAutomation().getRootInActiveWindow(),text);
            while(n!=null&&!n.isClickable())n=n.getParent();
            if(n!=null&&n.performAction(AccessibilityNodeInfo.ACTION_CLICK)){waitForIdleSync();return;}
            SystemClock.sleep(150);
        }
        throw new AssertionError("Cannot click "+text+"; window "+tree(getUiAutomation().getRootInActiveWindow()));
    }
    private Intent selection(String... names) {
        Intent result=new Intent();
        result.setData(uri(names[0]));
        if(names.length>1) {
            ClipData clips=ClipData.newRawUri("fixture",uri(names[0]));
            for(int i=1;i<names.length;i++) clips.addItem(new ClipData.Item(uri(names[i])));
            result.setClipData(clips);
        }
        return result;
    }
    private ActivityMonitor intercept(String action,Intent result) {
        IntentFilter filter=new IntentFilter(action);
        // An intent carrying a MIME type only matches filters declaring that type.
        try { filter.addDataType("*/*"); } catch(IntentFilter.MalformedMimeTypeException impossible){throw new AssertionError(impossible);}
        filter.addCategory(Intent.CATEGORY_OPENABLE);
        return addMonitor(filter,new ActivityResult(Activity.RESULT_OK,result),true);
    }
    private void pick(String button,String... names) {
        Intent picked=selection(names);
        ActivityMonitor pdf=intercept(Intent.ACTION_OPEN_DOCUMENT,picked);
        ActivityMonitor photos=intercept("android.provider.action.PICK_IMAGES",picked);
        try {
            click(button);
            long end=SystemClock.uptimeMillis()+15000;
            while(pdf.getHits()+photos.getHits()==0 && SystemClock.uptimeMillis()<end)SystemClock.sleep(150);
            check(pdf.getHits()+photos.getHits()>0,"Picker was not launched by "+button);
        } finally { removeMonitor(pdf); removeMonitor(photos); }
    }
    private File exported(String button,String ext) throws Exception {
        lastOutput="output"+SystemClock.uptimeMillis()+ext;
        Uri target=uri(lastOutput);
        ActivityMonitor save=intercept(Intent.ACTION_CREATE_DOCUMENT,new Intent().setData(target));
        try {
            click(button);
            long end=SystemClock.uptimeMillis()+90000;
            while(SystemClock.uptimeMillis()<end) {
                if(save.getHits()>0) {
                    waitForIdleSync();
                    boolean[] working = {true};
                    runOnMainSync(() -> working[0] = activity.working());
                    if (working[0]) { SystemClock.sleep(200); continue; }
                    try(android.os.ParcelFileDescriptor fd=getTargetContext().getContentResolver().openFileDescriptor(target,"r")) {
                        if(fd!=null && fd.getStatSize()>0) {
                            File local=File.createTempFile("check-",ext,getTargetContext().getCacheDir());
                            try(InputStream in=getTargetContext().getContentResolver().openInputStream(target);
                                OutputStream out=new FileOutputStream(local)) {
                                byte[] bytes=new byte[8192];int n;
                                while((n=in.read(bytes))!=-1)out.write(bytes,0,n);
                            }
                            return local;
                        }
                    } catch(FileNotFoundException waitForSave) { }
                }
                SystemClock.sleep(200);
            }
            throw new AssertionError("No saved "+ext+" after "+button+"; visible "+tree(getUiAutomation().getRootInActiveWindow()));
        } finally { removeMonitor(save); }
    }

    private void pdfToolsUi() throws Exception {
        if (theme != null) {
            ActivityMonitor recreate = addMonitor(MainActivity.class.getName(), null, false);
            click("Appearance");
            click(new String[]{"Follow system", "Light", "Dark", "AMOLED black"}[Integer.parseInt(theme)]);
            Activity replacement = waitForMonitorWithTimeout(recreate, 10000);
            check(replacement instanceof MainActivity, "Appearance did not recreate the activity");
            activity = (MainActivity) replacement;
            awaitToolText("Quick tools");
        }
        fresh("PDF to Image");
        pick("Choose PDF", "a.pdf");
        awaitToolText("Page 1 of 2");
        awaitToolPreview();
        click("Image format, JPG"); click("PNG");
        click("Resolution, 150 DPI"); click("300 DPI");
        click("Pages, All pages"); click("Page ranges");
        click("Edit ranges · 1 page");
        edit("Page ranges", "2");
        click("Apply");
        File png = exported("Convert", ".png");
        try {
            android.graphics.BitmapFactory.Options bounds = new android.graphics.BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeFile(png.getPath(), bounds);
            check("image/png".equals(bounds.outMimeType) && bounds.outWidth == 1083, "UI PNG selection and DPI");
        } finally { png.delete(); }

        fresh("Protect PDF");
        pick("Choose PDF", "a.pdf");
        awaitToolText("Show password");
        edit("Password", "Test phrase 7");
        edit("Confirm password", "Mismatch");
        click("Protect");
        awaitToolText("The passwords do not match.");
        click("OK");
        click("Show password");
        edit("Confirm password", "Test phrase 7");
        File encrypted = exported("Protect", ".pdf");
        String protectedFixture = lastOutput;
        try (PDDocument doc = PDDocument.load(encrypted, "Test phrase 7")) {
            check(doc.isEncrypted() && doc.getNumberOfPages() == 2, "UI protect output");
        } finally { encrypted.delete(); }

        fresh("Unlock PDF");
        pick("Choose PDF", protectedFixture);
        awaitToolText("Show password");
        edit("Password", "Wrong password");
        click("Unlock");
        awaitToolText("Incorrect password. Check it and try again.");
        click("OK");
        edit("Password", "Test phrase 7");
        File unlocked = exported("Unlock", ".pdf");
        try (PDDocument doc = PDDocument.load(unlocked)) {
            check(!doc.isEncrypted() && doc.getNumberOfPages() == 2, "UI unlock output");
        } finally { unlocked.delete(); }

        fresh("Page Numbering");
        pick("Choose PDF", "a.pdf");
        awaitToolText("Page 1 of 2");
        awaitToolPreview();
        click("Placement, Bottom center"); click("Top right");
        click("Number format, 1"); click("Page 1");
        edit("Starting number", "8");
        File numbered = exported("Save PDF", ".pdf");
        try (PDDocument doc = PDDocument.load(numbered)) {
            String text = new com.tom_roush.pdfbox.text.PDFTextStripper().getText(doc);
            check(text.contains("Page 8") && text.contains("Page 9"), "UI vector numbering output");
        } finally { numbered.delete(); }

        fresh("Crop PDF");
        pick("Choose PDF", "a.pdf");
        awaitToolText("Page 1 of 2");
        dragPdfCropHandle();
        click("Undo");
        click("Detect white margins");
        awaitToolText("Page 1 of 2");
        click("Reset crop"); click("Undo");
        click("Crop scope, This page"); click("Selected pages");
        click("Select pages");
        awaitToolText("Page 2");
        runOnMainSync(() -> {
            for (View root : windows()) {
                if (!root.hasWindowFocus()) continue;
                View row = findView(root, v -> v instanceof android.widget.CheckedTextView &&
                        "Page 2".contentEquals(((TextView) v).getText()));
                if (row == null) continue;
                android.widget.ListView pages = (android.widget.ListView) row.getParent();
                check(pages.performItemClick(row, 1, pages.getItemIdAtPosition(1)), "Could not select crop page");
                return;
            }
            throw new AssertionError("No checked page row");
        });
        click("Done");
        click("Adjust margins");
        edit("Left margin (pt)", "18");
        edit("Top margin (pt)", "20");
        edit("Right margin (pt)", "15");
        edit("Bottom margin (pt)", "12");
        click("Apply");
        File cropped = exported("Save PDF", ".pdf");
        try (PDDocument doc = PDDocument.load(cropped)) {
            check(Math.abs(doc.getPage(1).getCropBox().getWidth() - 227) < .02f, "UI selected crop page width");
            check(doc.getPage(1).getMediaBox().getWidth() == 260, "UI crop changed original page box");
        } finally { cropped.delete(); }
        pass("all five PDF tools through import, preview and save in appearance mode " + theme);
    }

    private void awaitToolText(String text) {
        boolean[] visible = {false};
        long deadline = SystemClock.uptimeMillis() + 15000;
        while (!visible[0] && SystemClock.uptimeMillis() < deadline) {
            runOnMainSync(() -> {
                for (View root : windows()) {
                    if (!root.hasWindowFocus()) continue;
                    visible[0] = findView(root, v -> v.isShown() && v instanceof TextView &&
                            text.contentEquals(((TextView) v).getText())) != null;
                }
            });
            if (!visible[0]) SystemClock.sleep(100);
        }
        check(visible[0], "Timed out waiting for " + text);
    }

    private View findView(View view, java.util.function.Predicate<View> match) {
        if (match.test(view)) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findView(group.getChildAt(i), match);
                if (found != null) return found;
            }
        }
        return null;
    }

    private void edit(String hint, String value) {
        boolean[] changed = {false};
        long deadline = SystemClock.uptimeMillis() + 10000;
        while (!changed[0] && SystemClock.uptimeMillis() < deadline) {
            runOnMainSync(() -> {
                for (View root : windows()) {
                    if (!root.hasWindowFocus()) continue;
                    android.widget.EditText field = (android.widget.EditText) findView(root,
                            v -> v instanceof android.widget.EditText &&
                                    hint.equals(String.valueOf(((android.widget.EditText) v).getHint())));
                    if (field != null) { field.setText(value); changed[0] = true; }
                }
            });
            if (!changed[0]) SystemClock.sleep(100);
        }
        check(changed[0], "No field with hint " + hint);
    }

    private void awaitToolPreview() {
        boolean[] ready = {false};
        long deadline = SystemClock.elapsedRealtime() + 15000;
        while (!ready[0] && SystemClock.elapsedRealtime() < deadline) {
            runOnMainSync(() -> ready[0] = findView(activity.getWindow().getDecorView(),
                    v -> v instanceof PdfToolPreview && hasPreviewPixels(v))!=null);
            if (!ready[0]) SystemClock.sleep(100);
        }
        check(ready[0], "PDF tool preview unavailable");
    }

    private void dragPdfCropHandle() {
        awaitToolPreview();
        android.graphics.RectF bounds = new android.graphics.RectF();
        runOnMainSync(() -> {
            PdfToolPreview preview = (PdfToolPreview) findView(activity.getWindow().getDecorView(),
                    v -> v instanceof PdfToolPreview);
            android.graphics.drawable.Drawable drawable = preview.getDrawable();
            bounds.set(0, 0, drawable.getIntrinsicWidth(), drawable.getIntrinsicHeight());
            preview.getImageMatrix().mapRect(bounds);
            int[] location = new int[2];
            preview.getLocationOnScreen(location);
            bounds.offset(location[0], location[1]);
        });
        long start = SystemClock.uptimeMillis();
        for (int i = 0; i <= 10; i++) {
            MotionEvent event = MotionEvent.obtain(start, SystemClock.uptimeMillis(),
                    i == 0 ? MotionEvent.ACTION_DOWN : i == 10 ? MotionEvent.ACTION_UP : MotionEvent.ACTION_MOVE,
                    bounds.left + 2 + i * bounds.width() / 60, bounds.top + 2 + i * bounds.height() / 60, 0);
            event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            try { check(getUiAutomation().injectInputEvent(event, true), "Crop handle drag failed"); }
            finally { event.recycle(); }
        }
    }

    private void scanner() throws Exception {
        long start=SystemClock.elapsedRealtime();
        click("Scan Document");
        await("Frame the page");
        final androidx.camera.view.PreviewView[] preview={null};
        long end=SystemClock.elapsedRealtime()+15000;
        boolean[] streaming={false};
        while(!streaming[0] && SystemClock.elapsedRealtime()<end){
            runOnMainSync(()->{
                for(View root:windows())preview[0]=cameraPreview(root);
                if(preview[0]!=null)streaming[0]=preview[0].getPreviewStreamState().getValue()==androidx.camera.view.PreviewView.StreamState.STREAMING;
            });
            SystemClock.sleep(20);
        }
        check(streaming[0],"Camera did not stream");
        long startup=SystemClock.elapsedRealtime()-start;
        scannerScreenshot("camera");
        click("Auto capture on");start=SystemClock.elapsedRealtime();click("Capture");await("Page 1 of 1");
        long capture=SystemClock.elapsedRealtime()-start;
        click("Scan more");pick("Gallery","first.png","second.jpg");await("Page 2 of 3");
        click("Crop");click("Full page");dragScanCorner();click("Apply");click("Rotate");
        click("Auto");click("Grayscale");scannerScreenshot("review");
        click("Page options");click("Move earlier");await("Page 1 of 3");
        click("Save");click("Paper · A4");click("Letter");
        File pdf=exported("Save PDF",".pdf");
        try(PDDocument doc=PDDocument.load(pdf)){check(doc.getNumberOfPages()==3,"Scanner PDF page count");}
        finally{pdf.delete();}
        click("Save");File jpg=exported("JPEG · page 1",".jpg");
        try {check(android.graphics.BitmapFactory.decodeFile(jpg.getPath())!=null,"JPEG unreadable");}
        finally{jpg.delete();}
        click("Page options");click("Retake");await("Frame the page");click("Capture");await("Page 1 of 3");
        click("Page options");click("Delete");click("Delete");await("Page 1 of 2");
        pass("camera start to stream "+startup+" ms, shutter to review "+capture+" ms, gallery batch, crop, rotate, reorder, retake, filter, delete, JPEG and PDF");
    }

    private void dragScanCorner(){
        android.graphics.Rect area=new android.graphics.Rect();
        await("Drag the four corners to crop the page").getBoundsInScreen(area);
        // The 90 x 120 fixture is fit-centred in the editor.
        float scale=Math.min(area.width()/90f,area.height()/120f);
        float left=area.exactCenterX()-45*scale+2, top=area.exactCenterY()-60*scale+2;
        long start=SystemClock.uptimeMillis();
        for(int i=0;i<=10;i++){
            MotionEvent event=MotionEvent.obtain(start,SystemClock.uptimeMillis(),i==0?MotionEvent.ACTION_DOWN:
                    i==10?MotionEvent.ACTION_UP:MotionEvent.ACTION_MOVE,left+i*scale,top+i*scale,0);
            event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            try{check(getUiAutomation().injectInputEvent(event,true),"Crop drag failed");}
            finally{event.recycle();}
        }
    }

    private void scannerScreenshot(String screen) throws IOException {
        if(theme==null)return;
        SystemClock.sleep(400);
        android.graphics.Bitmap image=getUiAutomation().takeScreenshot();
        try(FileOutputStream out=new FileOutputStream(new File(getTargetContext().getCacheDir(),"qa-"+theme+"-"+screen+".png"))){
            image.compress(android.graphics.Bitmap.CompressFormat.PNG,100,out);
        } finally {image.recycle();}
    }

    private androidx.camera.view.PreviewView cameraPreview(View view){
        if(view instanceof androidx.camera.view.PreviewView)return (androidx.camera.view.PreviewView)view;
        if(view instanceof ViewGroup)for(int i=0;i<((ViewGroup)view).getChildCount();i++){
            androidx.camera.view.PreviewView found=cameraPreview(((ViewGroup)view).getChildAt(i));if(found!=null)return found;
        }
        return null;
    }

    private boolean hasPreviewPixels(View view) {
        if (view instanceof android.widget.ImageView
                && ((android.widget.ImageView)view).getDrawable() instanceof android.graphics.drawable.BitmapDrawable) {
            android.graphics.Bitmap bitmap = ((android.graphics.drawable.BitmapDrawable)
                    ((android.widget.ImageView)view).getDrawable()).getBitmap();
            if (bitmap != null && bitmap.getWidth() > 16 && bitmap.getHeight() > 16) return true;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup)view;
            for (int i=0; i<group.getChildCount(); i++) if (hasPreviewPixels(group.getChildAt(i))) return true;
        }
        return false;
    }

    private void viewerTouch(View target,int action,long down,float x,float y) {
        runOnMainSync(()->{
            MotionEvent event=MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,x,y,0);
            try { target.dispatchTouchEvent(event); } finally { event.recycle(); }
        });
    }

    private boolean shown(View root,String label) {
        boolean[] result={false};
        runOnMainSync(()->result[0]=findView(root,v->v.isShown() && label.contentEquals(
                String.valueOf(v.getContentDescription())))!=null);
        return result[0];
    }

    private void tapPage(View list) {
        long down=SystemClock.uptimeMillis();
        viewerTouch(list,MotionEvent.ACTION_DOWN,down,list.getWidth()/2,list.getHeight()/2);
        viewerTouch(list,MotionEvent.ACTION_UP,down,list.getWidth()/2,list.getHeight()/2);
    }

    private void pinchPage(View pages) {
        int x=pages.getWidth()/2,y=pages.getHeight()/2;
        long down=SystemClock.uptimeMillis();
        viewerTouch(pages,MotionEvent.ACTION_DOWN,down,x-50,y);
        MotionEvent.PointerProperties[] fingers=new MotionEvent.PointerProperties[2];
        MotionEvent.PointerCoords[] points=new MotionEvent.PointerCoords[2];
        for (int i=0;i<2;i++) {
            fingers[i]=new MotionEvent.PointerProperties();
            fingers[i].id=i;
            fingers[i].toolType=MotionEvent.TOOL_TYPE_FINGER;
            points[i]=new MotionEvent.PointerCoords();
            points[i].y=y;
            points[i].pressure=1;
        }
        for (int i=0;i<=8;i++) {
            points[0].x=x-50-i*10;
            points[1].x=x+50+i*10;
            int action=i==0 ? MotionEvent.ACTION_POINTER_DOWN | (1<<MotionEvent.ACTION_POINTER_INDEX_SHIFT) :
                    i==8 ? MotionEvent.ACTION_POINTER_UP | (1<<MotionEvent.ACTION_POINTER_INDEX_SHIFT) : MotionEvent.ACTION_MOVE;
            MotionEvent event=MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,2,fingers,points,
                    0,0,1,1,0,0,InputDevice.SOURCE_TOUCHSCREEN,0);
            runOnMainSync(()->pages.dispatchTouchEvent(event));
            event.recycle();
            SystemClock.sleep(20);
        }
        viewerTouch(pages,MotionEvent.ACTION_UP,down,points[0].x,y);
    }

    private void viewer() throws Exception {
        // A second activity supplies a temporary content URI, as a messaging app would.
        String filename="output"+SystemClock.uptimeMillis()+".pdf";
        byte[] original;
        try (PDDocument doc=new PDDocument(); ByteArrayOutputStream bytes=new ByteArrayOutputStream()) {
            for (int i=0;i<12;i++) doc.addPage(new PDPage());
            doc.save(bytes); original=bytes.toByteArray();
        }
        try (OutputStream file=getTargetContext().getContentResolver().openOutputStream(uri(filename))) {
            file.write(original);
        }
        Intent open=new Intent(Intent.ACTION_VIEW).setDataAndType(uri(filename),"application/pdf")
                .setClassName(getTargetContext(),MainActivity.class.getName())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        activity=(MainActivity)startActivitySync(open);
        await("PDF menu");
        View root=activity.getWindow().getDecorView();
        android.widget.ListView[] found={null};
        long end=SystemClock.uptimeMillis()+15000;
        while(found[0]==null && SystemClock.uptimeMillis()<end) {
            runOnMainSync(()->found[0]=(android.widget.ListView)findView(root,v->v instanceof android.widget.ListView
                    && hasPreviewPixels(v)));
            SystemClock.sleep(80);
        }
        android.widget.ListView pages=found[0];
        check(pages!=null,"Document did not render");
        int mid=pages.getWidth()/2, high=pages.getHeight()*3/4, low=pages.getHeight()/4;
        long down=SystemClock.uptimeMillis();
        viewerTouch(pages,MotionEvent.ACTION_DOWN,down,mid,high);
        for(int i=1;i<=8;i++) {
            viewerTouch(pages,MotionEvent.ACTION_MOVE,down,mid,high+(low-high)*i/8);
            SystemClock.sleep(30);
        }
        View[] handle={null};
        runOnMainSync(()->handle[0]=findView(root,v->v.isShown() &&
                String.valueOf(v.getContentDescription()).matches("Page [0-9]+ of 12")));
        check(handle[0]!=null && !shown(root,"PDF menu"),"Scroll chrome visibility");
        viewerTouch(pages,MotionEvent.ACTION_UP,down,mid,low);
        down=SystemClock.uptimeMillis();
        viewerTouch(handle[0],MotionEvent.ACTION_DOWN,down,20,20);
        viewerTouch(handle[0],MotionEvent.ACTION_MOVE,down,20,pages.getHeight());
        SystemClock.sleep(180);
        check(shown(root,"Page 12 of 12"),"Handle did not reach last page");
        viewerTouch(handle[0],MotionEvent.ACTION_UP,down,20,20);
        SystemClock.sleep(800);
        check(!shown(root,"PDF menu") && !shown(root,"Page 12 of 12"),"Bottom restored chrome");
        tapPage(pages); SystemClock.sleep(900);
        check(shown(root,"PDF menu"),"Confirmed tap did not restore toolbar");
        tapPage(pages); SystemClock.sleep(900);
        check(!shown(root,"PDF menu"),"Confirmed tap did not hide toolbar");
        tapPage(pages); SystemClock.sleep(75); tapPage(pages); SystemClock.sleep(900);
        check(!shown(root,"PDF menu"),"Double tap triggered single tap");
        pinchPage(pages); SystemClock.sleep(900);
        check(!shown(root,"PDF menu"),"Pinch triggered single tap");
        tapPage(pages); SystemClock.sleep(75); tapPage(pages); SystemClock.sleep(900);
        down=SystemClock.uptimeMillis();
        viewerTouch(pages,MotionEvent.ACTION_DOWN,down,mid,low);
        for (int i=1;i<=8;i++) {
            viewerTouch(pages,MotionEvent.ACTION_MOVE,down,mid,low+(high-low)*i/8);
            SystemClock.sleep(20);
        }
        viewerTouch(pages,MotionEvent.ACTION_UP,down,mid,high);
        down=SystemClock.uptimeMillis();
        viewerTouch(handle[0],MotionEvent.ACTION_DOWN,down,20,20);
        viewerTouch(handle[0],MotionEvent.ACTION_MOVE,down,20,-pages.getHeight());
        SystemClock.sleep(200);
        viewerTouch(handle[0],MotionEvent.ACTION_UP,down,20,20);
        await("PDF menu");
        click("PDF menu");
        File copy=exported("Download PDF",".pdf");
        try { check(Arrays.equals(original,java.nio.file.Files.readAllBytes(copy.toPath())),"Download bytes changed"); }
        finally { copy.delete(); }
        ActivityMonitor chooser = addMonitor(new IntentFilter(Intent.ACTION_CHOOSER),
                new ActivityResult(Activity.RESULT_CANCELED,null), true);
        try {
            click("Share PDF");
            long shareEnd = SystemClock.uptimeMillis()+15000;
            while(chooser.getHits()==0 && SystemClock.uptimeMillis()<shareEnd) SystemClock.sleep(100);
            check(chooser.getHits()>0,"Share did not launch the Android chooser");
        } finally { removeMonitor(chooser); }
        click("PDF menu"); pick("Open PDF","b.pdf"); awaitToolText("b.pdf");
        click("Back");
        fresh("PDF viewer"); pick("Choose PDF","a.pdf"); awaitToolText("a.pdf");
        pass("viewer external open, scroll, rail drag, bottom and top settling, tap, double tap, byte-identical download, open picker and share");
    }

    private void verify(File file,int[] widths,int[] rotations) throws IOException {
        try(PDDocument doc=PDDocument.load(file)) {
            check(doc.getNumberOfPages()==widths.length,"Expected "+widths.length+" pages; got "+doc.getNumberOfPages());
            for(int i=0;i<widths.length;i++) {
                PDPage page=doc.getPage(i);
                if(widths[i]>0)check(Math.round(page.getMediaBox().getWidth())==widths[i],"Wrong source or order at page "+i);
                if(rotations!=null)check(page.getRotation()==rotations[i],"Wrong rotation at page "+i);
            }
        } finally { file.delete(); }
    }
    private android.graphics.Point center(String description) {
        android.graphics.Point point = new android.graphics.Point();
        long end = SystemClock.uptimeMillis() + 45000;
        while (SystemClock.uptimeMillis() < end) {
            runOnMainSync(() -> {
                View target = control(activity.getWindow().getDecorView(), description);
                if (target != null && target.hasWindowFocus() && target.getHeight() > 0) {
                    int[] xy = new int[2]; target.getLocationOnScreen(xy);
                    point.set(xy[0] + target.getWidth()/2, xy[1] + target.getHeight()/2);
                }
            });
            if (point.y > 0) return point;
            AccessibilityNodeInfo grip = node(getUiAutomation().getRootInActiveWindow(), description);
            if (grip != null && grip.isVisibleToUser()) {
                android.graphics.Rect bounds = new android.graphics.Rect();
                grip.getBoundsInScreen(bounds);
                if (!bounds.isEmpty()) return new android.graphics.Point(bounds.centerX(), bounds.centerY());
            }
            SystemClock.sleep(150);
        }
        throw new AssertionError("Grip unavailable: " + description);
    }
    private void drag(String source, String target) {
        android.graphics.Point start = center("Reorder or edit " + source);
        android.graphics.Point finish = center("Reorder or edit " + target);
        long down = SystemClock.uptimeMillis();
        for (int i = 0; i <= 10; i++) {
            int action = i == 0 ? MotionEvent.ACTION_DOWN : i == 10 ? MotionEvent.ACTION_UP : MotionEvent.ACTION_MOVE;
            float y = start.y + (finish.y - start.y) * i / 10f;
            MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, start.x, y, 0);
            event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            try { check(getUiAutomation().injectInputEvent(event, true), "Touch injection failed"); }
            finally { event.recycle(); }
            SystemClock.sleep(20);
        }
        waitForIdleSync();
    }
    private void dragMerge() throws Exception {
        fresh("Merge PDF"); pick("Choose PDFs","b.pdf","a.pdf");
        drag("b.pdf","a.pdf");
        verify(exported("Merge PDFs",".pdf"),new int[]{160,260,450},null);
        pass("direct merge drag changes saved page order");
    }
    private void dragImages() throws Exception {
        fresh("Image to PDF"); pick("Choose images","first.png","second.jpg");
        drag("second.jpg","first.png");
        verify(exported("Save PDF",".pdf"),new int[]{180,90},null);
        pass("direct image drag changes saved image order");
    }
    private void dragPages() throws Exception {
        fresh("Organize pages"); pick("Choose PDF","a.pdf");
        drag("Page 1","Page 2");
        click("Undo"); click("Redo");
        verify(exported("Save PDF",".pdf"),new int[]{260,160},null);
        pass("direct page drag, undo, redo, and exported page order");
    }
    private void merge() throws Exception {
        fresh("Merge PDF");
        pick("Choose PDFs","b.pdf","a.pdf");
        verify(exported("Merge PDFs",".pdf"),new int[]{450,160,260},null);
        pass("merge mixed page dimensions and order");
    }
    private void images() throws Exception {
        fresh("Image to PDF");
        pick("Choose images","first.png","second.jpg");
        verify(exported("Save PDF",".pdf"),new int[]{90,180},null);
        pass("PNG + JPEG, original page size");
    }
    private void organize() throws Exception {
        fresh("Organize pages");
        pick("Choose PDF","a.pdf");
        click("Page 1"); click("Rotate");
        click("Duplicate");
        click("Delete");
        click("Undo"); click("Redo");
        click("Add"); pick("Pages from PDF","b.pdf");
        click("Page 3"); verify(exported("Export",".pdf"),new int[]{450},null);
        click("Add"); pick("Images","first.png");
        click("Reorder or edit Page 4"); click("Move to position…");
        AccessibilityNodeInfo position=await("4");
        Bundle value=new Bundle(); value.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,"2");
        check(position.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,value),"Move position input failed");
        click("Continue");
        verify(exported("Save PDF",".pdf"),new int[]{160,90,260,450},new int[]{90,0,0,0});
        pass("rotate, duplicate, delete, undo/redo, insert PDF and image, reorder, extract and save");
    }
    private void split() throws Exception {
        fresh("Split PDF");pick("Choose PDF","a.pdf");
        click("Choose pages");click("Every page separately");
        await("Part-0002.pdf");
        File archive=exported("Save ZIP",".zip");
        try(ZipFile zip=new ZipFile(archive)) {
            check(zip.size()==2,"2 split parts expected");
            for(int i=1;i<=2;i++) {
                String name=String.format(Locale.ROOT,"Part-%04d.pdf",i);
                try(InputStream in=zip.getInputStream(zip.getEntry(name));PDDocument pdf=PDDocument.load(in)) {
                    check(pdf.getNumberOfPages()==1, "Expected single page");
                    check(Math.round(pdf.getPage(0).getMediaBox().getWidth())==(i==1?160:260),"Wrong split content");
                }
            }
        } finally { archive.delete(); }
        pass("review and export individual split PDFs in ZIP");
    }
    private void checkJpegPair() throws Exception {
        File directory = java.nio.file.Files.createTempDirectory(activity.getCacheDir().toPath(), "jpeg-test").toFile();
        File source = new File(directory, "pages.pdf");
        try (PreviewLoader renderer = new PreviewLoader(activity)) {
            try (InputStream in = getContext().getAssets().open("a.pdf")) {
                java.nio.file.Files.copy(in, source.toPath());
            }
            PdfEngine.PageImage[] targets = new PdfEngine.PageImage[2];
            byte[][] expected = new byte[2][];
            for (int i = 0; i < targets.length; i++) {
                File jpeg = File.createTempFile("page", ".jpg", directory);
                float[] box = {0, 0, 0, 0, 0, 0, 600 + i * 40, 840, 0, 1};
                targets[i] = new PdfEngine.PageImage(box, PdfEngine.Level.MEDIUM, jpeg);
                renderer.renderJpeg(source, i, 60, new PdfEngine.PageImage[]{targets[i]});
                expected[i] = java.nio.file.Files.readAllBytes(jpeg.toPath());
                check(expected[i].length > 0, "Empty page JPEG");
                java.nio.file.Files.write(jpeg.toPath(), new byte[0]);
            }
            long single = 0, paired = 0;
            for (int run = 0; run < 8; run++) {
                for (int stage = 0; stage < 2; stage++) {
                    long start = SystemClock.elapsedRealtimeNanos();
                    if ((run + stage) % 2 == 0) {
                        renderer.renderJpeg(source, 0, 60, targets);
                        paired += SystemClock.elapsedRealtimeNanos() - start;
                    } else {
                        for (int i = 0; i < targets.length; i++)
                            renderer.renderJpeg(source, i, 60, new PdfEngine.PageImage[]{targets[i]});
                        single += SystemClock.elapsedRealtimeNanos() - start;
                    }
                    for (int i = 0; i < targets.length; i++)
                        check(Arrays.equals(expected[i], java.nio.file.Files.readAllBytes(targets[i].jpeg.toPath())),
                                "Page JPEG bytes changed for page " + i);
                }
            }
            pass("identical JPEGs for 16 pages, single " + single / 1000000 + " ms, paired " + paired / 1000000 + " ms");
        } finally {
            File[] files = directory.listFiles();
            if (files != null) for (File file : files) file.delete();
            directory.delete();
        }
    }

    private void compress() throws Exception {
        fresh("Compress PDF");pick("Choose PDF","a.pdf");click("Compress PDF");
        File compressed=exported("Save PDF",".pdf");
        try(android.os.ParcelFileDescriptor fd=getTargetContext().getContentResolver().openFileDescriptor(uri("a.pdf"),"r")) {
            check(compressed.length()<fd.getStatSize(),"Expected lossless size decrease");
        }
        verify(compressed,new int[]{160,260},null);
        pass("measured lossless compression and save");
    }
}
