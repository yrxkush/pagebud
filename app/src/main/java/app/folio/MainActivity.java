package app.folio;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.*;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.view.*;
import android.widget.*;

import com.tom_roush.pdfbox.android.PDFBoxResourceLoader;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

public final class MainActivity extends Activity {
    public static final class Input {
        public final File file;
        public final String name;
        Input(File file, String name) { this.file=file; this.name=name; }
    }

    private static final int PICK = 71, SAVE = 72, MAX_IMPORTS = 256;
    private static final long RESERVED_BYTES = 24L << 20;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final HashSet<Uri> sourceUris = new HashSet<>();
    private SessionFiles session;
    private Editor editor;
    private FrameLayout shell;
    private boolean viewerEdgeToEdge;
    private boolean dark, black, pickerImages;
    private Consumer<List<Input>> picked;
    private Runnable saved;
    private File export;
    private AlertDialog busy;
    private ProgressBar bar;
    private TextView jobStatus;
    private volatile boolean cancelled, dead;
    private long lastProgress;
    private final Object workerGuard = new Object();
    private Thread activeWorker;
    private void cancelWork() {
        synchronized(workerGuard) {
            cancelled=true;
            if(activeWorker!=null) activeWorker.interrupt();
        }
    }
    private volatile int generation;

    @Override public void onCreate(Bundle state) {
        int theme = getSharedPreferences("settings",MODE_PRIVATE).getInt("theme",0);
        black = theme == 3;
        dark = black || theme == 2 || (theme == 0 &&
            (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES);
        setTheme(dark ? R.style.FolioDark : R.style.FolioLight);
        super.onCreate(state);
        PDFBoxResourceLoader.init(getApplicationContext());
        try { session = new SessionFiles(getCacheDir()); }
        catch(IOException ex) { new AlertDialog.Builder(this).setMessage(ex.getMessage())
            .setPositiveButton("Close",(d,w)->finish()).setOnCancelListener(d->finish()).show(); return; }
        io.execute(session::sweepAbandoned);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 29) getWindow().setNavigationBarContrastEnforced(false);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE |
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION |
            (dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR));
        shell = new FrameLayout(this);
        shell.setBackgroundColor(paper());
        shell.setOnApplyWindowInsetsListener((v,i)->{
            if (viewerEdgeToEdge) {
                v.setPadding(0, 0, 0, 0);
            } else if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets safe = i.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                v.setPadding(safe.left,safe.top,safe.right,safe.bottom);
            } else v.setPadding(i.getSystemWindowInsetLeft(),i.getSystemWindowInsetTop(),i.getSystemWindowInsetRight(),i.getSystemWindowInsetBottom());
            return i;
        });
        setContentView(shell);
        home();
        Intent intent = getIntent();
        if (state == null && Intent.ACTION_VIEW.equals(intent.getAction()) && local(intent.getData())) {
            importUris(Collections.singletonList(intent.getData()),false,this::openViewer);
        } else if (state != null && state.getBoolean("editing")) {
            error("Your editing session was interrupted. Open the original files to start again.");
        }
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean("editing", editor != null || busy != null || export != null);
    }

    public int dp(float n) { return Math.round(getResources().getDisplayMetrics().density * n); }
    public int ink() { return dark ? 0xffe7eee6 : 0xff182c24; }
    public int muted() { return dark ? 0xffaebbb1 : 0xff55635a; }
    public int accent() { return dark ? 0xffa5d9b9 : 0xff285e48; }
    public int paper() { return black ? Color.BLACK : dark ? 0xff171b19 : 0xfff8f8f3; }
    public int surface() { return black ? 0xff101410 : dark ? 0xff222a25 : 0xffeef1e9; }
    void viewerEdgeToEdge(boolean enabled) {
        viewerEdgeToEdge = enabled;
        if (enabled) shell.setPadding(0, 0, 0, 0);
        shell.requestApplyInsets();
    }

    public void screen(View v) {
        View previous = shell.getChildAt(0);
        boolean navigate = previous != null && (previous instanceof ScrollView || v instanceof ScrollView);
        shell.removeAllViews();
        shell.addView(v,new FrameLayout.LayoutParams(-1,-1));
        if (navigate && android.animation.ValueAnimator.areAnimatorsEnabled()) {
            v.setAlpha(0.82f);
            v.setTranslationY(dp(4));
            v.animate().alpha(1f).translationY(0).setDuration(145)
                .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
        }
    }
    public void sharePdf(File file,String name) { SharePdf.share(this,file,name); }
    public File temp(String suffix) { return session.file(suffix.startsWith(".") ? suffix : "."+suffix); }

    private TextView label(String s,int size,int color, String family) {
        TextView t = new TextView(this);
        t.setText(s); t.setTextColor(color); t.setTextSize(size); t.setTypeface(Typeface.create(family,Typeface.NORMAL));
        t.setIncludeFontPadding(false); return t;
    }
    private GradientDrawable shape(int fill,int radius) {
        GradientDrawable d = new GradientDrawable(); d.setColor(fill); d.setCornerRadius(dp(radius)); return d;
    }
    private RippleDrawable feedback(int fill,int radius) {
        return new RippleDrawable(ColorStateList.valueOf(dark ? 0x30ffffff : 0x180c3d20), shape(fill,radius),shape(Color.WHITE,radius));
    }
    private LinearLayout.LayoutParams sized(int w,int h) {
        return new LinearLayout.LayoutParams(w<0?w:dp(w),h<0?h:dp(h));
    }
    private void space(LinearLayout l,int h) { l.addView(new Space(this),sized(1,h)); }
    private void divider(LinearLayout l,int indent) {
        View v = new View(this); v.setBackgroundColor(dark?0xff374039:0xffdce2d8);
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,1); p.leftMargin=dp(indent); l.addView(v,p);
    }
    public void home() {
        if (editor != null) { editor.close(); editor=null; }
        sourceUris.clear();
        // Queue cleanup before the next job, away from the UI thread.
        if (session != null) io.execute(session::clear);
        ScrollView scroll = new ScrollView(this); scroll.setFillViewport(true); scroll.setVerticalScrollBarEnabled(false);
        FrameLayout container = new FrameLayout(this);
        scroll.addView(container);
        LinearLayout page = new LinearLayout(this); page.setOrientation(LinearLayout.VERTICAL);
        int width = getResources().getConfiguration().screenWidthDp;
        int gutter = dp(width<360 ? 16 : 24);
        page.setPadding(gutter,dp(14),gutter,dp(24));
        container.addView(page,new FrameLayout.LayoutParams(width>620?dp(620):-1,-2,Gravity.TOP|Gravity.CENTER_HORIZONTAL));
        LinearLayout brand = new LinearLayout(this); brand.setGravity(Gravity.CENTER_VERTICAL);
        ImageView logo = new ImageView(this); logo.setImageResource(R.drawable.folio_mark); brand.addView(logo,sized(32,32));
        TextView name=label("Pagebud",23,ink(),"sans-serif-medium"); name.setLetterSpacing(-0.04f);
        LinearLayout.LayoutParams brandText = new LinearLayout.LayoutParams(0,-2,1); brandText.leftMargin=dp(10); brand.addView(name,brandText);
        FrameLayout themeButton = new FrameLayout(this); themeButton.setBackground(feedback(surface(),24));
        themeButton.addView(new Mark(this,"theme",accent()),new FrameLayout.LayoutParams(dp(22),dp(22),Gravity.CENTER));
        themeButton.setContentDescription("Appearance"); themeButton.setOnClickListener(v->appearance()); themeButton.setFocusable(true);
        brand.addView(themeButton,sized(48,48)); page.addView(brand);
        space(page,30);
        TextView title = label("PDF toolbox",36,ink(),"serif"); if (Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
        page.addView(title); space(page,6);
        page.addView(label("Private, offline document tools",15,muted(),"sans-serif"));
        space(page,22); divider(page,0);
        String[][] entries={
            {"merge","Merge PDF","Combine documents in your chosen order"},
            {"image","Image to PDF","Turn photos and scans into a document"},
            {"organize","Organize pages","Reorder, rotate, insert or remove pages"},
            {"split","Split PDF","Extract pages or divide a document"},
            {"compress","Compress PDF","Reduce file size without quality loss"},
            {"viewer","PDF viewer","Read, zoom and navigate"}
        };
        for(int i=0;i<entries.length;i++) {
            String[] e=entries[i];
            LinearLayout row = new LinearLayout(this); row.setGravity(Gravity.CENTER_VERTICAL); row.setMinimumHeight(dp(76));
            row.setPadding(0,dp(10),0,dp(10)); row.setBackground(feedback(Color.TRANSPARENT,8));
            FrameLayout tile = new FrameLayout(this);
            int color=i%3==0?(dark?0xff2a3e32:0xffdcebdd):i%3==1?(dark?0xff42382b:0xfff0e6d4):(dark?0xff303a41:0xffe1e8ec);
            int iconColor=i%3==0?accent():i%3==1?(dark?0xffe8c798:0xff695237):(dark?0xffbbd3e3:0xff425c69);
            tile.setBackground(shape(color,12));
            tile.addView(new Mark(this,e[0],iconColor),new FrameLayout.LayoutParams(dp(23),dp(23),Gravity.CENTER));
            row.addView(tile,sized(44,44));
            LinearLayout copy = new LinearLayout(this); copy.setOrientation(LinearLayout.VERTICAL);
            copy.addView(label(e[1],18,ink(),"sans-serif-medium")); space(copy,3);
            copy.addView(label(e[2],13,muted(),"sans-serif"));
            LinearLayout.LayoutParams copyParams=new LinearLayout.LayoutParams(0,-2,1); copyParams.leftMargin=dp(14); copyParams.rightMargin=dp(8); row.addView(copy,copyParams);
            row.addView(new Mark(this,"chevron",muted()),sized(16,16)); row.setFocusable(true);
            row.setContentDescription(e[1]+". "+e[2]); row.setOnClickListener(v->{
                if(e[0].equals("viewer")) pick(false,false,this::openViewer);
                else { editor=new Editor(this,e[0]); editor.show(); }
            });
            page.addView(row); divider(page,i==entries.length-1?0:58);
        }
        screen(scroll);
    }

    private void appearance() {
        String[] modes={"Follow system","Light","Dark","AMOLED black"};
        new AlertDialog.Builder(this).setTitle("Appearance").setSingleChoiceItems(modes,getSharedPreferences("settings",0).getInt("theme",0),
            (d,i)->{ getSharedPreferences("settings",0).edit().putInt("theme",i).apply(); d.dismiss(); recreate(); })
            .setNegativeButton("Close",null).show();
    }
    private void openViewer(List<Input> values) {
        if (!values.isEmpty()) Viewer.show(this,values.get(0).file,values.get(0).name,this::home);
    }

    public void pick(boolean images,boolean multiple,Consumer<List<Input>> result) {
        if (picked != null || busy != null) return;
        Intent intent = null;
        if (images && Build.VERSION.SDK_INT >= 33) {
            intent = new Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*");
            if (multiple) intent.putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX,
                Math.min(MAX_IMPORTS,MediaStore.getPickImagesMaxLimit()));
            
        }
        if (intent == null) intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(images ? "image/*" : "application/pdf").putExtra(Intent.EXTRA_ALLOW_MULTIPLE,multiple);
        intent.putExtra(Intent.EXTRA_LOCAL_ONLY,true);
        pickerImages = images; picked = result;
        try { startActivityForResult(intent,PICK); }
        catch(ActivityNotFoundException ex) {
            if (images && Build.VERSION.SDK_INT >= 33) {
                Intent fallback = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("image/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE,multiple).putExtra(Intent.EXTRA_LOCAL_ONLY,true);
                try { startActivityForResult(fallback,PICK); return; } catch(ActivityNotFoundException ignored) {}
            }
            picked=null; error("The system file picker is unavailable.");
        }
    }
    public void save(File staged,String filename,Runnable done) {
        if (!staged.isFile() || staged.length()==0) { error("The output is empty. Try creating it again."); return; }
        saved=done; export=staged;
        String name = displayName(filename,"Document.pdf");
        Intent intent=new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .putExtra(Intent.EXTRA_LOCAL_ONLY,true).setType(name.toLowerCase(Locale.ROOT).endsWith(".zip") ?
                "application/zip" : "application/pdf").putExtra(Intent.EXTRA_TITLE,name);
        try { startActivityForResult(intent,SAVE); }
        catch(ActivityNotFoundException ex) { saved=null; export=null; error("The system save dialog is unavailable."); }
    }

    @Override protected void onActivityResult(int request,int result,Intent data) {
        super.onActivityResult(request,result,data);
        if (request==PICK) {
            Consumer<List<Input>> callback=picked; picked=null;
            if (result!=RESULT_OK || data==null || callback==null) return;
            LinkedHashSet<Uri> uris=new LinkedHashSet<>();
            ClipData clip=data.getClipData();
            if (clip!=null) {
                if (clip.getItemCount()>MAX_IMPORTS) { error("Choose up to "+MAX_IMPORTS+" files at a time."); return; }
                for(int i=0;i<clip.getItemCount();i++) uris.add(clip.getItemAt(i).getUri());
            } else uris.add(data.getData());
            importUris(new ArrayList<>(uris),pickerImages,callback);
        } else if(request==SAVE) {
            File staged=export; Runnable done=saved; export=null; saved=null;
            if (result!=RESULT_OK || data==null || staged==null) return;
            Uri uri=data.getData();
            if (!local(uri) || sourceUris.contains(uri)) { error("Choose a new document as the destination."); return; }
            work("Saving document",true,()->{
                writeExport(staged,uri);
                return Boolean.TRUE;
            },ok->{ Toast.makeText(this,"Saved to your selected location",Toast.LENGTH_LONG).show(); if(done!=null) done.run(); });
        }
    }

    private boolean local(Uri uri) { return uri!=null && "content".equals(uri.getScheme()) && uri.getAuthority()!=null; }
    private String displayName(String value,String fallback) {
        if(value==null) return fallback;
        String clean=value.replaceAll("[\\p{Cc}\\p{Cf}/\\\\]"," ").trim();
        if(clean.length()>160) clean=clean.substring(0,160);
        return clean.isEmpty()?fallback:clean;
    }
    private void importUris(List<Uri> uris,boolean images,Consumer<List<Input>> callback) {
        for(Uri uri:uris) if(!local(uri)) { error("Choose a file supplied by the Android file picker."); return; }
        work(uris.size()==1?"Opening file":"Opening files",()->{
            ArrayList<Input> staged=new ArrayList<>(); ArrayList<File> partial=new ArrayList<>();
            boolean complete=false;
            try {
                for (int i=0;i<uris.size();i++) {
                    Uri uri=uris.get(i);
                    String name=images?"Image":"Document.pdf";
                    try(Cursor c=getContentResolver().query(uri,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)) {
                        if(c!=null && c.moveToFirst()) name=displayName(c.getString(0),name);
                    }
                    File f=temp(images?".img":".pdf"); partial.add(f);
                    try(InputStream in=getContentResolver().openInputStream(uri); OutputStream out=new BufferedOutputStream(new FileOutputStream(f))) {
                        if(in==null) throw new IOException("This file could not be opened.");
                        byte[] buffer=new byte[65536]; int n; long sinceCheck=4L<<20, size=0;
                        while((n=in.read(buffer))!=-1) {
                            checkCancel();
                            if(sinceCheck>=(4L<<20)) {
                                if(f.getParentFile().getUsableSpace()<RESERVED_BYTES) throw new IOException("There is insufficient free space for this file.");
                                sinceCheck=0;
                            }
                            size+=n;
                            if(size > (512L<<20)) throw new IOException("Choose files of 512 MiB or less.");
                            out.write(buffer,0,n); sinceCheck+=n;
                        }
                    }
                    if (f.length()==0) throw new IOException("The selected file is empty.");
                    staged.add(new Input(f,name)); progress(i+1,uris.size());
                }
                complete=true; return staged;
            } finally { if(!complete) for(File f:partial) f.delete(); }
        },values->{sourceUris.addAll(uris); callback.accept(values);});
    }

    private void writeExport(File staged,Uri uri) throws IOException {
        boolean opened=false;
        // A provider may offer replacement in its picker. Never truncate a nonempty file.
        try (ParcelFileDescriptor target=getContentResolver().openFileDescriptor(uri,"rw")) {
            if(target==null) throw new IOException("The destination could not be opened.");
            if(target.getStatSize()<0) throw new IOException("This location cannot verify the saved file. Choose a local folder such as Downloads.");
            if(target.getStatSize()>0) throw new IOException("This destination already contains data. Choose a new filename.");
            try(FileOutputStream out=new FileOutputStream(target.getFileDescriptor()); InputStream in=new FileInputStream(staged)) {
                opened=true;
                byte[] buffer=new byte[65536]; int n; long written=0;
                while((n=in.read(buffer))!=-1) {
                    checkCancel(); out.write(buffer,0,n); written+=n;
                    progress((int)(written*100L/staged.length()),100);
                }
                out.flush();
                if(target.getStatSize()>=0) out.getFD().sync();
                long size=target.getStatSize();
                if(written!=staged.length() || (size>=0 && size!=written)) throw new IOException("The saved size did not match the prepared file.");
            }
        } catch(IOException | RuntimeException ex) {
            if(opened) {
                // Restore the verified empty destination, including if it existed before this export.
                boolean interrupted=Thread.interrupted();
                try(ParcelFileDescriptor rollback=getContentResolver().openFileDescriptor(uri,"rwt")) {
                    if(rollback==null || rollback.getStatSize()!=0) throw new IOException("Rollback failed.");
                } catch(Exception cleanup) {
                    throw new IOException("Saving was interrupted. Check the destination and remove any partial copy.", cleanup);
                } finally { if(interrupted) Thread.currentThread().interrupt(); }
            }
            throw ex;
        }
    }
    private void checkCancel() throws InterruptedIOException {
        if(cancelled || dead || Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Operation cancelled.");
    }
    public void progress(int done,int total) throws InterruptedIOException {
        checkCancel();
        long now=SystemClock.uptimeMillis();
        if (now-lastProgress<90 && done!=total) return;
        lastProgress=now;
        int token=generation;
        main.post(()->{
            if (token!=generation || busy==null || cancelled) return;
            if(total>0) { bar.setIndeterminate(false); bar.setMax(total); bar.setProgress(done); jobStatus.setText(Math.round(100.0*done/total)+"%"); }
        });
    }
    public <T> void work(String title,Callable<T> task,Consumer<T> success) {
        work(title,false,task,success);
    }
    private <T> void work(String title,boolean committing,Callable<T> task,Consumer<T> success) {
        if(busy!=null || dead) return;
        cancelled=false; lastProgress=0; ++generation;
        LinearLayout content=new LinearLayout(this); content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(24),dp(18),dp(24),dp(4));
        bar=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);
        bar.setIndeterminate(true); content.addView(bar,sized(-1,8)); space(content,10);
        jobStatus=label("Working…",14,muted(),"sans-serif"); content.addView(jobStatus);
        busy=new AlertDialog.Builder(this).setTitle(title).setView(content).setNegativeButton("Cancel",null).create();
        busy.setCancelable(false); busy.show();
        busy.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v->{
            cancelWork(); v.setEnabled(false); jobStatus.setText("Cancelling…");
        });
        io.execute(()->{
            synchronized(workerGuard) { activeWorker=Thread.currentThread(); }
            try {
                checkCancel();
                T value=task.call();
                main.post(()->{
                    if(dead) return;
                    boolean stopped=cancelled;
                    finishWork();
                    if(!stopped || committing) success.accept(value);
                });
            } catch(Exception | OutOfMemoryError ex) {
                main.post(()->{
                    if(dead) return;
                    boolean stopped=cancelled || ex instanceof InterruptedIOException;
                    finishWork();
                    if(!stopped || (committing && !(ex instanceof InterruptedIOException))) {
                        if(ex instanceof OutOfMemoryError) error("This document needs more memory than the device can provide.");
                        else if(ex instanceof IOException && ex.getMessage()!=null) error(displayName(ex.getMessage(),"Could not process this file."));
                        else if(ex instanceof SecurityException) error("Access to the file was denied. Select it again in the system picker.");
                        else error("This file could not be processed. Check that it is valid and that enough storage is available.");
                    }
                });
            } finally {
                synchronized(workerGuard) { activeWorker=null; Thread.interrupted(); }
            }
        });
    }
    private void finishWork() { ++generation; if(busy!=null) busy.dismiss(); busy=null; }
    public void error(String message) {
        if(!dead && !isFinishing()) new AlertDialog.Builder(this).setTitle("Couldn’t finish").setMessage(message).setPositiveButton("OK",null).show();
    }
    @Override public void onBackPressed() {
        if(busy!=null) return;
        if(Viewer.handleBack(this)) return;
        if(editor!=null) { if(!editor.back()) home(); return; }
        super.onBackPressed();
    }
    @Override protected void onDestroy() {
        dead=true; cancelWork();
        if(editor!=null) editor.close();
        Viewer.dispose(this);
        finishWork();
        main.removeCallbacksAndMessages(null);
        if(session!=null) io.execute(session::close);
        io.shutdown();
        super.onDestroy();
    }
}
