package app.pagebud;

import android.app.Activity;

import android.content.*;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.view.*;
import android.widget.*;

import com.tom_roush.pdfbox.android.PDFBoxResourceLoader;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

public class MainActivity extends Activity {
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
    final PageUi ui = new PageUi(this);
    private FrameLayout shell;
    private boolean viewerEdgeToEdge;
    private boolean dark, black, pickerImages;
    private Consumer<List<Input>> picked;
    private Runnable saved;
    private File export;
    private PreviewLoader homePreviews;
    private static final String[][] TOOLS = {
        {"merge","Merge PDF","Combine documents"}, {"image","Image to PDF","Turn images into a document"},
        {"organize","Organize pages","Reorder, rotate and edit"}, {"split","Split PDF","Extract page ranges"},
        {"compress","Compress PDF","Reduce file size"}, {"viewer","PDF viewer","Read documents"}
    };
    private static final String[][] CATEGORIES = {
        {"Create & convert","merge","image","pdf-image"}, {"Edit & organize","organize","split","number","crop"},
        {"Optimize & protect","compress","protect","unlock"}, {"Read","viewer"}
    };
    private PageSheet busy;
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
        setTheme(black ? R.style.PagebudAmoled : dark ? R.style.PagebudDark : R.style.PagebudLight);
        super.onCreate(state);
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
        io.execute(()->{
            try {
                PDFBoxResourceLoader.init(getApplicationContext());
                session=new SessionFiles(getCacheDir());
                main.post(()->{if(!dead)openInitialScreen(state);});
                session.sweepAbandoned();
            } catch(IOException ex){
                main.post(()->{if(!dead)new PageSheet(this).message(ex.getMessage())
                        .positive("Close",(d,w)->finish()).onCancel(d->finish()).show();});
            }
        });
    }

    private void openInitialScreen(Bundle state) {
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
        if (homePreviews != null && previous != null && previous.getTag() == homePreviews) {
            homePreviews.close();
            homePreviews = null;
        }
        shell.removeAllViews();
        shell.addView(v,new FrameLayout.LayoutParams(-1,-1));
        if (navigate) ui.enter(v);
    }
    public void sharePdf(File file,String name) { SharePdf.share(this,file,name); }
    public File temp(String suffix) { return session.file(suffix.startsWith(".") ? suffix : "."+suffix); }

    private TextView label(String s,int size,int color, String family) {
        TextView t = new TextView(this);
        t.setText(s); t.setTextColor(color); t.setTextSize(size); t.setTypeface(Typeface.create(family,Typeface.NORMAL));
        t.setIncludeFontPadding(false); return t;
    }
    private LinearLayout.LayoutParams sized(int w,int h) {
        return new LinearLayout.LayoutParams(w<0?w:dp(w),h<0?h:dp(h));
    }
    private void space(LinearLayout l,int h) { l.addView(new Space(this),sized(1,h)); }
    public void home() {
        if (editor != null) { editor.close(); editor=null; }
        sourceUris.clear();
        // Queue cleanup before the next job, away from the UI thread.
        if (session != null) io.execute(session::clear);
        LinearLayout home = new LinearLayout(this); home.setOrientation(LinearLayout.VERTICAL);
        ScrollView scroll = new ScrollView(this); scroll.setFillViewport(true); scroll.setVerticalScrollBarEnabled(false);
        FrameLayout container = new FrameLayout(this);
        scroll.addView(container);
        LinearLayout page = ui.column(620,true);
        container.addView(page,new FrameLayout.LayoutParams(-1,-2,Gravity.TOP|Gravity.CENTER_HORIZONTAL));
        LinearLayout brand = new LinearLayout(this); brand.setGravity(Gravity.CENTER_VERTICAL);
        ImageView logo = new ImageView(this); logo.setImageResource(R.drawable.pagebud_mark); brand.addView(logo,sized(32,32));
        TextView name=label("Pagebud",23,ink(),"sans-serif-medium"); name.setLetterSpacing(-0.04f);
        LinearLayout.LayoutParams brandText = new LinearLayout.LayoutParams(0,-2,1); brandText.leftMargin=dp(10); brand.addView(name,brandText);
        brand.addView(ui.action("theme","Appearance",false,this::appearance),sized(48,48));
        FrameLayout masthead=new FrameLayout(this);
        masthead.addView(brand,new FrameLayout.LayoutParams(-1,-2,Gravity.CENTER_HORIZONTAL));
        masthead.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
            int width=Math.min(r-l,dp(620));
            int gutter=dp(width<dp(360) ? 16 : 24);
            FrameLayout.LayoutParams params=(FrameLayout.LayoutParams)brand.getLayoutParams();
            if (params.width!=width-2*gutter) {
                params.width=width-2*gutter;
                brand.setLayoutParams(params);
            }
        });
        home.addView(masthead);
        Map<String,String[]> tools = new LinkedHashMap<>();
        for (String[] tool : TOOLS) tools.put(tool[0],tool);
        for (PdfToolEditor.Tool tool : PdfToolEditor.Tool.values())
            tools.put(tool.id,new String[]{tool.id,tool.title,tool.description});
        Set<String> favorites = getSharedPreferences("settings",0).getStringSet("quickTools",
                new HashSet<>(Arrays.asList("merge","image","organize","compress")));
        section(page,"Quick tools","Customize",() -> customize(tools,favorites));
        LinearLayout pair = null;
        int index = 0;
        for (String[] tool : tools.values()) {
            if (!favorites.contains(tool[0])) continue;
            if (index++ % 2 == 0) {
                pair = new LinearLayout(this);
                page.addView(pair); space(page,8);
            }
            LinearLayout.LayoutParams slot = new LinearLayout.LayoutParams(0,-1,1);
            if (index % 2 == 0) slot.setMarginStart(dp(8));
            pair.addView(toolCard(tool,true),slot);
        }
        if (index % 2 == 1) {
            LinearLayout.LayoutParams empty=new LinearLayout.LayoutParams(0,-1,1);
            empty.setMarginStart(dp(8));
            pair.addView(new Space(this),empty);
        }
        if (index == 0) page.addView(ui.text("Choose your favorite tools.",14,muted(),false));
        JSONArray recent = recentFiles();
        section(page,"Recent files",recent.length()>0 ? "See all" : null,() -> recentSheet(recent));
        PreviewLoader thumbnails = recent.length()>0 ? new PreviewLoader(this) : null;
        if (thumbnails != null) {
            HorizontalScrollView strip = new HorizontalScrollView(this);
            strip.setHorizontalScrollBarEnabled(false);
            LinearLayout cards = new LinearLayout(this);
            strip.addView(cards);
            for (int i=0;i<Math.min(3,recent.length());i++) {
                LinearLayout.LayoutParams card = sized(156,-1);
                card.setMarginEnd(dp(8));
                cards.addView(recentCard(recent.optJSONObject(i),thumbnails,null),card);
            }
            page.addView(strip);
        } else page.addView(ui.text("No recent files",14,muted(),false));
        section(page,"All tools",null,null);
        for (String[] category : CATEGORIES) {
            TextView heading = ui.text(category[0],14,muted(),true);
            heading.setPadding(0,dp(8),0,dp(8));
            page.addView(heading);
            LinearLayout group = new LinearLayout(this);
            group.setOrientation(LinearLayout.VERTICAL);
            group.setBackground(ui.shape(surface(),18,0));
            group.setClipToOutline(true);
            for (int i=1;i<category.length;i++) group.addView(toolCard(tools.get(category[i]),false));
            page.addView(group); space(page,8);
        }
        home.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        // Keep the primary action within thumb reach while the tools scroll independently.
        FrameLayout dock = new FrameLayout(this);
        LinearLayout footer = ui.column(620,true);
        LinearLayout scan = new LinearLayout(this) {
            @Override public CharSequence getAccessibilityClassName() { return Button.class.getName(); }
        };
        scan.setGravity(Gravity.CENTER); scan.setMinimumHeight(dp(56));
        scan.setPadding(dp(20),dp(12),dp(20),dp(12));
        scan.setBackground(ui.surface(accent(),-1,false));
        scan.addView(new Mark(this,"scan",paper()),sized(22,22));
        TextView scanLabel = label("Scan Document",16,paper(),"sans-serif-medium");
        scanLabel.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams scanText = sized(-2,-2); scanText.leftMargin=dp(10);
        scan.addView(scanLabel,scanText);
        scan.setFocusable(true); scan.setContentDescription("Scan Document");
        scan.setOnClickListener(v->startActivity(new Intent(this,ScannerActivity.class)));
        footer.addView(scan,sized(-1,-2));
        dock.addView(footer,new FrameLayout.LayoutParams(-1,-2,Gravity.CENTER_HORIZONTAL));
        home.addView(dock,sized(-1,-2));
        screen(home);
        homePreviews=thumbnails;
        home.setTag(thumbnails);
    }

    private void section(LinearLayout page,String title,String action,Runnable run) {
        LinearLayout row=new LinearLayout(this);
        row.setMinimumHeight(dp(48));
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView heading=ui.text(title,20,ink(),true);
        if (Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
        row.addView(heading,new LinearLayout.LayoutParams(0,-2,1));
        if (action!=null) {
            Button button=ui.button(action,false,run);
            button.setBackground(ui.surface(Color.TRANSPARENT,-1,false));
            row.addView(button);
        }
        page.addView(row);
    }

    private LinearLayout toolCard(String[] tool,boolean quick) {
        LinearLayout card=new LinearLayout(this);
        card.setOrientation(quick ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setMinimumHeight(dp(quick ? 102 : 64));
        card.setBackground(ui.surface(surface(),quick ? 20 : 0,false));
        card.setPadding(dp(16),dp(12),dp(16),dp(12));
        card.addView(new Mark(this,tool[0],accent()),sized(22,22));
        LinearLayout copy=new LinearLayout(this);
        copy.setOrientation(LinearLayout.VERTICAL);
        copy.setPadding(quick ? 0 : dp(12),quick ? dp(8) : 0,0,0);
        copy.addView(ui.text(tool[1],16,ink(),true));
        copy.addView(ui.text(tool[2],13,muted(),false));
        if (quick) card.addView(copy);
        else {
            card.addView(copy,new LinearLayout.LayoutParams(0,-2,1));
            card.addView(new Mark(this,"chevron",muted()),sized(20,20));
        }
        card.setFocusable(true);
        card.setContentDescription(tool[1]+". "+tool[2]);
        card.setOnClickListener(v -> {
            editor=new Editor(this,tool[0]);
            editor.show();
        });
        return card;
    }

    void pickViewer() { pick(false,false,this::openViewer); }

    private void customize(Map<String,String[]> tools,Set<String> current) {
        Set<String> draft=new HashSet<>(current);
        LinearLayout options=new LinearLayout(this);
        options.setOrientation(LinearLayout.VERTICAL);
        for (String[] tool : tools.values()) {
            CheckBox check=new CheckBox(this);
            check.setText(tool[1]); check.setTextColor(ink());
            check.setMinHeight(dp(48)); check.setChecked(draft.contains(tool[0]));
            check.setOnCheckedChangeListener((button,on)->{
                if (!on) draft.remove(tool[0]);
                else if (draft.size()<6) draft.add(tool[0]);
                else { button.setChecked(false); Toast.makeText(this,"Choose up to six tools",Toast.LENGTH_SHORT).show(); }
            });
            options.addView(check);
        }
        new PageSheet(this).title("Quick tools").message("Choose up to six tools.").view(options)
                .negative("Cancel",null).positive("Done",(d,w)->{
                    getSharedPreferences("settings",0).edit().putStringSet("quickTools",draft).apply();
                    home();
                }).show();
    }

    private JSONArray recentFiles() {
        try { return new JSONArray(getSharedPreferences("settings",0).getString("recent","[]")); }
        catch (JSONException invalid) { return new JSONArray(); }
    }

    private void releaseRecent(Uri uri) {
        try { getContentResolver().releasePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION); }
        catch (SecurityException revoked) { /* Permission already expired. */ }
    }

    private void forgetRecent(Uri uri) {
        if (dead) return;
        JSONArray recent=recentFiles();
        for (int i=recent.length()-1;i>=0;i--) {
            if (uri.toString().equals(recent.optJSONObject(i).optString("uri"))) recent.remove(i);
        }
        releaseRecent(uri);
        getSharedPreferences("settings",0).edit().putString("recent",recent.toString()).apply();
        home();
    }

    private void remember(Uri uri,Input input) {
        try { getContentResolver().takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION); }
        catch (SecurityException temporary) { return; }
        JSONArray next=new JSONArray(), old=recentFiles();
        try {
            next.put(new JSONObject().put("uri",uri.toString()).put("name",input.name)
                    .put("size",input.file.length()).put("opened",System.currentTimeMillis()));
        } catch (JSONException invalid) { return; }
        for (int i=0;i<old.length();i++) {
            JSONObject entry=old.optJSONObject(i);
            if (entry==null || uri.toString().equals(entry.optString("uri"))) continue;
            if (next.length()<8) next.put(entry);
            else releaseRecent(Uri.parse(entry.optString("uri")));
        }
        getSharedPreferences("settings",0).edit().putString("recent",next.toString()).apply();
    }

    private LinearLayout recentCard(JSONObject entry,PreviewLoader previews,PageSheet sheet) {
        Uri uri=Uri.parse(entry.optString("uri"));
        LinearLayout card=new LinearLayout(this);
        card.setPadding(dp(12),dp(12),dp(12),dp(12));
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(ui.surface(surface(),16,false));
        FrameLayout tile=new FrameLayout(this);
        tile.addView(new Mark(this,"viewer",accent()),new FrameLayout.LayoutParams(dp(22),dp(22),Gravity.CENTER));
        ImageView image=new ImageView(this);
        tile.addView(image,-1,-1);
        card.addView(tile,sized(44,54));
        previews.recentThumbnail(uri,dp(64),image);
        TextView name=ui.text(entry.optString("name"),15,ink(),true);
        name.setSingleLine(); name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        card.addView(name);
        card.addView(ui.text(android.text.format.Formatter.formatShortFileSize(this,entry.optLong("size"))+" · "+
                android.text.format.DateUtils.getRelativeTimeSpanString(entry.optLong("opened"),
                        System.currentTimeMillis(),60000),12,muted(),false));
        card.setFocusable(true);
        card.setOnClickListener(v->{
            if (sheet!=null) sheet.dismiss();
            importUris(Collections.singletonList(uri),false,this::openViewer,true);
        });
        return card;
    }

    private void recentSheet(JSONArray recent) {
        PageSheet sheet=new PageSheet(this).title("Recent files");
        for (int i=0;i<recent.length();i++) sheet.view(recentCard(recent.optJSONObject(i),homePreviews,sheet));
        sheet.negative("Close",null).positive("Clear history",(d,w)->{
            for (int i=0;i<recent.length();i++)
                releaseRecent(Uri.parse(recent.optJSONObject(i).optString("uri")));
            getSharedPreferences("settings",0).edit().remove("recent").apply();
            home();
        }).show();
    }

    private void appearance() {
        String[] modes={"Follow system","Light","Dark","AMOLED black"};
        new PageSheet(this).title("Appearance").choices(modes,getSharedPreferences("settings",0).getInt("theme",0),
            (d,i)->{ getSharedPreferences("settings",0).edit().putInt("theme",i).apply(); d.dismiss(); recreate(); })
            .negative("Close",null).show();
    }
    private void openViewer(List<Input> values) {
        if (values.isEmpty()) return;
        if (editor!=null) { editor.close(); editor=null; }
        Viewer.show(this,values.get(0).file,values.get(0).name,this::home);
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
        String lower = name.toLowerCase(Locale.ROOT);
        String mime = lower.endsWith(".zip") ? "application/zip" : lower.endsWith(".jpg") ? "image/jpeg" :
                lower.endsWith(".png") ? "image/png" : "application/pdf";
        Intent intent=new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .putExtra(Intent.EXTRA_LOCAL_ONLY,true).setType(mime).putExtra(Intent.EXTRA_TITLE,name);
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
        importUris(uris,images,callback,false);
    }
    private void importUris(List<Uri> uris,boolean images,Consumer<List<Input>> callback,boolean fromHistory) {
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
                    if (f.length()==0) throw new IOException("The selected file is empty — " + name);
                    staged.add(new Input(f,name)); progress(i+1,uris.size());
                }
                complete=true; return staged;
            } catch (FileNotFoundException | SecurityException inaccessible) {
                if (fromHistory) main.post(()->forgetRecent(uris.get(0)));
                throw new IOException("This document is unavailable. Choose it again in the file picker.",inaccessible);
            } finally { if(!complete) for(File f:partial) f.delete(); }
        },values->{
            sourceUris.addAll(uris);
            if (!images) for (int i=0;i<values.size();i++) remember(uris.get(i),values.get(i));
            callback.accept(values);
        });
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
        work(title,committing,task,success,null);
    }
    <T> void workWithCleanup(String title,Callable<T> task,Consumer<T> success,Runnable cleanup) {
        work(title,false,task,success,cleanup);
    }
    private <T> void work(String title,boolean committing,Callable<T> task,Consumer<T> success,Runnable cleanup) {
        if(busy!=null || dead) {
            if(cleanup!=null) cleanup.run();
            return;
        }
        cancelled=false; lastProgress=0; ++generation;
        LinearLayout content=new LinearLayout(this); content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(0,dp(4),0,0);
        bar=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);
        bar.setIndeterminate(true); content.addView(bar,sized(-1,8)); space(content,10);
        jobStatus=label("Working…",14,muted(),"sans-serif"); content.addView(jobStatus);
        busy=new PageSheet(this).title(title).view(content).negative("Cancel",null);
        busy.setCancelable(false); busy.show();
        busy.getButton(PageSheet.BUTTON_NEGATIVE).setOnClickListener(v->{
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
                if(cleanup!=null) cleanup.run();
                synchronized(workerGuard) { activeWorker=null; Thread.interrupted(); }
            }
        });
    }
    void discard(File file) { if(!dead)io.execute(file::delete); }
    boolean working() { return busy != null; }
    private void finishWork() { ++generation; if(busy!=null) busy.dismiss(); busy=null; }
    public void error(String message) {
        if(!dead && !isFinishing()) new PageSheet(this).title("Couldn’t finish").message(message).positive("OK",null).show();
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
        if (homePreviews!=null) homePreviews.close();
        Viewer.dispose(this);
        finishWork();
        main.removeCallbacksAndMessages(null);
        io.execute(()->{if(session!=null)session.close();});
        io.shutdown();
        super.onDestroy();
    }
}
