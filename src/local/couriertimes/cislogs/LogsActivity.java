// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.animation.ValueAnimator;
import android.view.animation.OvershootInterpolator;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

public class LogsActivity extends Activity {
    private static final int PICK = 501, SAVE = 502, SETUP = 503, PICK_DEBUG = 504;
    private static final String DOWNLOADS = "com.android.providers.downloads.documents";
    private static final String STORAGE = "com.android.externalstorage.documents";
    private static final int CONTACT_CARD_DARK = 0xff241b31;
    private static final int PAGE = 0xfff6f3e8, SURFACE = 0xfffffef8, INK = 0xff241b35, PURPLE = 0xff452078;
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("MMMM uuuu", Locale.getDefault());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private LogArchive store;
    private LocalDate selected = LocalDate.now();
    private YearMonth month = YearMonth.from(selected);
    private int preferredDay=selected.getDayOfMonth();
    private boolean archive, busy, hasResumed, setupInProgress;
    private enum Zoom { DAYS, MONTHS, YEARS }
    private Zoom zoom=Zoom.DAYS;
    private LocalDate drawerStart, drawerEnd;
    private String drawerTitle;
    private final Set<String> checked=new LinkedHashSet<>();
    private boolean selecting;
    private LogArchive.Entry detail;
    private LinearLayout sheetBody;
    private int sheetHeight, motion;
    private LocalDate importDate;
    private String importDescription="";
    private int yearsBack=100;
    private LinearLayout dayBackups;
    private final Map<LocalDate,CalendarDay> dayCells=new HashMap<>();
    private Set<LocalDate> markedDates=Collections.emptySet();
    private boolean addingYears;
    private final Set<String> archiveExpanded=new HashSet<>();
    private boolean archivePrimed, archiveSectionOpen, directBackupDetail;
    private String pendingExport;
    private boolean debugImportInFlight,saveInFlight,interruptedSave;
    private AlertDialog debugConsentDialog;
    private final PickerResumeState<Uri> pickerResult=new PickerResumeState<>();
    private boolean archiveLoaded,sourceImportInFlight,interruptedImport;

    private Uri incoming;
    private FrameLayout frame;
    private LinearLayout root;
    private Dialog sheet;
    private Dialog exportProgress;
    private List<LogArchive.Entry> entries = Collections.emptyList();

    protected boolean diagnosticsEnabled() { return false; }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        if(android.os.Build.VERSION.SDK_INT>=33)setRecentsScreenshotEnabled(false);
        getWindow().setStatusBarColor(PAGE);
        getWindow().setNavigationBarColor(PAGE);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        if (state != null) {
            selected = LocalDate.parse(state.getString("date", LocalDate.now().toString()));
            month = YearMonth.parse(state.getString("month", YearMonth.from(selected).toString()));
            preferredDay=state.getInt("preferredDay",selected.getDayOfMonth());
            archive = state.getBoolean("archive");
            archivePrimed=state.getBoolean("archivePrimed");
            archiveSectionOpen=state.getBoolean("archiveSectionOpen");
            ArrayList<String> expanded=state.getStringArrayList("archiveExpanded");
            if(expanded!=null)archiveExpanded.addAll(expanded);
            zoom = Zoom.valueOf(state.getString("zoom",Zoom.DAYS.name()));
            String importDay=state.getString("importDate");
            if(importDay!=null) importDate=LocalDate.parse(importDay);
            String staging = state.getString("staging");
            if (PickerResumeState.validStageToken(staging)) {
                pendingExport = staging;
            }
            interruptedImport=state.getBoolean("interruptedImport");
            interruptedSave=state.getBoolean("interruptedSave");
            incoming=interruptedImport?null:state.getParcelable("incoming");
            setupInProgress=state.getBoolean("setupInProgress");
            int request=state.getInt("pickerRequest");
            if(request==PICK||request==PICK_DEBUG||request==SAVE){
                pickerResult.defer(request,state.getInt("pickerStatus"),state.getParcelable("pickerUri"));
            }
        } else if (Intent.ACTION_SEND.equals(getIntent().getAction())) {
            Uri candidate=null;
            try{candidate=getIntent().getParcelableExtra(Intent.EXTRA_STREAM);}catch(RuntimeException malformed){/* Reject malformed shared extra. */}
            if (candidate != null && CisShareSource.accepts(candidate.getScheme(),candidate.getAuthority(),getIntent().getType(),
                    checkUriPermission(candidate,android.os.Process.myPid(),android.os.Process.myUid(),Intent.FLAG_GRANT_READ_URI_PERMISSION)==android.content.pm.PackageManager.PERMISSION_GRANTED)) {
                incoming = candidate;
                importDate=today();
            } else {
                message("Open CIS Driver, choose Email System Logs, then share its ZIP to CIS Logs.");
            }
        }
        if(!setupInProgress)openProtectedArchive();
        else showArchiveLoading();
    }

    private void showArchiveLoading(){
        LinearLayout page=new LinearLayout(this);page.setOrientation(LinearLayout.VERTICAL);page.setGravity(Gravity.CENTER);
        ProgressBar spinner=new ProgressBar(this);page.addView(spinner);
        setContentView(page);
    }

    private void openProtectedArchive(){
        archiveLoaded=false;showArchiveLoading();
        final String retained=pendingExport;
        run(()->AndroidVaultManager.open(this,retained),archiveStore->{
            store=archiveStore;
            refresh(()->{
                archiveLoaded=true;
                if(interruptedImport){interruptedImport=false;message("An import was interrupted. Check the archive before importing again.");}
                if(interruptedSave){interruptedSave=false;message("An export save was interrupted. Check the destination before using the file; delete it if incomplete.");}
                if(!dispatchPickerResult())handleIncoming();
            });
        }, unavailable->{
            setupInProgress=true;
            // Retain the original receiving Activity and its Android URI grant underneath setup.
            startActivityForResult(new Intent(this,ArchiveSetupActivity.class),SETUP);
        },ignored->{});
    }

    private void handleIncoming(){
        if(incoming==null)return;
        if(!CisShareSource.isProvider(incoming.getScheme(),incoming.getAuthority())){confirmImport();return;}
        final Uri candidate=incoming;
        if(checkUriPermission(candidate,android.os.Process.myPid(),android.os.Process.myUid(),Intent.FLAG_GRANT_READ_URI_PERMISSION)
                !=android.content.pm.PackageManager.PERMISSION_GRANTED){
            incoming=null;importDate=null;
            message("The shared ZIP is no longer available. Share it again from CIS Driver.");return;
        }
        AndroidShareTrust.Identity identity=AndroidShareTrust.resolve(this,candidate);
        LocalDate day=importDate==null?today():importDate;
        if(AndroidShareTrust.isApproved(this,identity,candidate)){new AutomaticImport(candidate,day).begin();return;}
        String source=identity.label+" ("+identity.packageName+")";
        AlertDialog prompt=new AlertDialog.Builder(this).setTitle("Confirm log source")
            .setMessage("Import this ZIP from "+source+"? Only continue if you recognise the app and are authorised to store these records. Two report endpoint labels may identify customers. Review or remove them before sharing. Trust and import allows future shares from this app to import automatically.")
            .setNegativeButton("Cancel",(d,w)->{incoming=null;importDate=null;})
            .setPositiveButton("Import",null).create();
        if(identity.fingerprint!=null)prompt.setButton(DialogInterface.BUTTON_NEUTRAL,"Trust and import",(d,w)->{
            if(AndroidShareTrust.approve(this,identity,candidate))new AutomaticImport(candidate,day).begin();
            else message("The log source could not be verified. Share the ZIP again.");
        });
        prompt.setOnCancelListener(d->{incoming=null;importDate=null;});
        prompt.show();
        if(prompt.getWindow()!=null)prompt.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        prompt.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v->{
            prompt.dismiss();
            if(AndroidShareTrust.stillMatches(this,identity,candidate))new AutomaticImport(candidate,day).begin();
            else message("The log source changed. Share the ZIP again.");
        });
    }

    @Override protected void onResume() {
        super.onResume();
        if(store!=null && archiveLoaded && hasResumed && !busy)refresh(()->{if(detail!=null)drawSheet();});
        hasResumed=true;
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString("date", selected.toString());
        state.putString("month", month.toString());
        state.putInt("preferredDay",preferredDay);
        state.putBoolean("archive", archive);
        state.putBoolean("archivePrimed",archivePrimed);
        state.putBoolean("archiveSectionOpen",archiveSectionOpen);
        state.putStringArrayList("archiveExpanded",new ArrayList<>(archiveExpanded));
        state.putString("zoom",zoom.name());
        if(importDate!=null) state.putString("importDate",importDate.toString());
        // Do not automatically replay an import which could already have committed
        // in the old Activity after state was captured.
        state.putBoolean("interruptedImport",sourceImportInFlight||debugImportInFlight||debugConsentDialog!=null||interruptedImport);
        state.putBoolean("interruptedSave",saveInFlight||interruptedSave);
        if(!sourceImportInFlight)state.putParcelable("incoming",incoming);
        state.putBoolean("setupInProgress",setupInProgress);
        PickerResumeState.Result<Uri> queued=pickerResult.snapshot();
        if(queued!=null){state.putInt("pickerRequest",queued.request);state.putInt("pickerStatus",queued.status);state.putParcelable("pickerUri",queued.value);}
        if (pendingExport != null) state.putString("staging", pendingExport);
    }

    @Override protected void onDestroy() {
        hideExportProgress();
        if(debugConsentDialog!=null)debugConsentDialog.dismiss();
        if (sheet != null) sheet.dismiss();
        io.shutdown();
        super.onDestroy();
    }

    private int canvasWidth() {
        int width=getResources().getDisplayMetrics().widthPixels;
        if(android.os.Build.VERSION.SDK_INT>=30)
            width=getWindowManager().getCurrentWindowMetrics().getBounds().width();
        return Math.min(width,dp(660));
    }
    private int screenGutter() { return Math.max(dp(8),Math.round(canvasWidth()*.032f))+2*wrapperSpacing(); }
    private int panelInset() { return Math.max(dp(5),Math.round(gridWidth()*.018f)); }
    private int gridWidth() {
        return Math.max(dp(140),canvasWidth()-2*screenGutter());
    }

    private int rem(float value) {
        // A 16sp root text size defines one rem for this native Android layout.
        return Math.round(android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,
            16f*value,getResources().getDisplayMetrics()));
    }
    private int wrapperSpacing() { return rem(.15f); }
    private int calendarGap() { return rem(.24f); }
    private void verticalPadding(View wrapper,int top,int bottom) {
        wrapper.setPaddingRelative(wrapper.getPaddingStart(),top,wrapper.getPaddingEnd(),bottom);
    }
    private FrameLayout wrapUi(View content,int height) {
        FrameLayout wrapper=new FrameLayout(this);
        // Only the root surface owns horizontal gutters. Wrappers add vertical rhythm.
        verticalPadding(wrapper,wrapperSpacing(),wrapperSpacing());
        wrapper.addView(content,new FrameLayout.LayoutParams(-1,height));
        return wrapper;
    }

    private int dp(float size) { return Math.round(size * getResources().getDisplayMetrics().density); }
    private void message(String text) { Toast.makeText(this, text, Toast.LENGTH_LONG).show(); }
    private LinearLayout column() { LinearLayout l = new LinearLayout(this); l.setOrientation(1); return l; }
    private LinearLayout row() { LinearLayout l = new LinearLayout(this); l.setGravity(Gravity.CENTER_VERTICAL); return l; }
    private TextView label(String text, int size, boolean strong) {
        TextView v = new TextView(this);
        v.setText(text); v.setTextSize(size); v.setTextColor(INK);
        if (strong) v.setTypeface(null, Typeface.BOLD);
        return v;
    }
    private Button button(String text, Runnable action) {
        Button b = new Button(this); b.setAllCaps(false); b.setText(text); b.setTextColor(PURPLE);
        b.setMinHeight(dp(48)); b.setMinimumHeight(dp(48)); b.setMinWidth(0); b.setMinimumWidth(0);
        b.setPadding(dp(8),0,dp(8),0);
        b.setStateListAnimator(null);b.setElevation(0);
        b.setBackground(new android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(0x33452078),rounded(0xffeee8f8,12),null));
        b.setOnClickListener(v -> action.run());
        return b;
    }
    private GradientDrawable rounded(int color, int radius) {
        GradientDrawable d = new GradientDrawable(); d.setColor(color); d.setCornerRadius(dp(radius)); return d;
    }
    private void weight(LinearLayout l, View v) { weight(l,v,0); }
    private void weight(LinearLayout l,View v,int gapBefore) {
        LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(0,-2,1);
        params.setMarginStart(gapBefore);
        l.addView(v,params);
    }

    private void render() {
        frame = new FrameLayout(this); frame.setBackgroundColor(PAGE);
        root = column();
        int spacing=wrapperSpacing();
        int gutter=screenGutter();
        root.setPadding(gutter,dp(8)+spacing,gutter,dp(4)+spacing);
        frame.addView(root,new FrameLayout.LayoutParams(canvasWidth(),-1,Gravity.TOP|Gravity.CENTER_HORIZONTAL));
        setContentView(frame);
        frame.setOnApplyWindowInsetsListener((v, insets) -> {
            root.setPadding(gutter,insets.getSystemWindowInsetTop()+dp(8)+spacing,gutter,
                    insets.getSystemWindowInsetBottom()+dp(4)+spacing);
            return insets;
        });
        frame.requestApplyInsets();
        TextView title=label("CIS Logs",25,true);
        title.setOnLongClickListener(view->{aboutApp();return true;});
        FrameLayout titleWrapper=wrapUi(title,-2);
        if(!archive)verticalPadding(titleWrapper,spacing,0);
        root.addView(titleWrapper);
        LinearLayout tabs = row();
        Button calendar = button("Calendar", () -> { archive = false; render(); });
        Button saved = button("Settings", () -> { archive = true; render(); });
        calendar.setSelected(!archive); saved.setSelected(archive);
        (archive ? saved : calendar).setBackground(new android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(0x33452078),rounded(0xffd8c9ef,12),null));
        FrameLayout calendarTab=wrapUi(calendar,-2), archiveTab=wrapUi(saved,-2);
        if(!archive) {
            verticalPadding(calendarTab,calendarGap(),0);
            verticalPadding(archiveTab,calendarGap(),0);
        }
        weight(tabs,calendarTab);weight(tabs,archiveTab,2*spacing);
        FrameLayout tabWrapper=wrapUi(tabs,-2);
        // Draw the separator above the scrolling viewport so it stays with the tabs.
        int tabBottom=archive ? 2*spacing : calendarGap();
        verticalPadding(tabWrapper,archive ? spacing : 0,tabBottom);
        tabWrapper.setBackgroundColor(PAGE);
        root.addView(tabWrapper);
        ScrollView scroll = new ScrollView(this); scroll.setFillViewport(false);
        scroll.setScrollBarStyle(View.SCROLLBARS_INSIDE_OVERLAY);
        LinearLayout page = column(); scroll.addView(page);
        FrameLayout pageWrapper=wrapUi(scroll,-1);
        verticalPadding(pageWrapper,0,spacing);
        root.addView(pageWrapper,new LinearLayout.LayoutParams(-1,0,1));
        if (archive) settingsPage(page); else {
            if(zoom==Zoom.DAYS) calendar(page); else if(zoom==Zoom.MONTHS) months(page); else years(page);
            if(motion!=0) {
                float scale=motion>0?.94f:1.06f; motion=0;
                page.setAlpha(0f); page.setScaleX(scale); page.setScaleY(scale);
                page.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(190).start();
            }
        }
        if(diagnosticsEnabled())root.addView(wrapUi(debugButton(),-2));
    }

    private LocalDate today() { return LocalDate.now(); }

    private String ordinal(LocalDate date) {
        int d=date.getDayOfMonth();
        String suffix=d>=11 && d<=13 ? "th" : d%10==1 ? "st" : d%10==2 ? "nd" : d%10==3 ? "rd" : "th";
        return d+suffix+" of "+date.format(DateTimeFormatter.ofPattern("MMM",Locale.getDefault()));
    }

    private List<LogArchive.Entry> between(LocalDate first, LocalDate last) {
        List<LogArchive.Entry> result=new ArrayList<>();
        for(LogArchive.Entry e:entries) if(!e.date.isBefore(first)&&!e.date.isAfter(last)) result.add(e);
        result.sort(LogArchive.RECENT_FIRST);
        return result;
    }

    private void changeZoom(Zoom next) {
        motion=next.ordinal()>zoom.ordinal()?-1:1;
        zoom=next; render();
    }

    private void header(LinearLayout page,String title,Runnable back,Runnable up,Runnable next) {
        LinearLayout line=row();
        if(back!=null) line.addView(yellowActionButton("‹",back),new LinearLayout.LayoutParams(dp(42),-2));
        if(up==null) {
            TextView name=label(title,17,true); name.setGravity(Gravity.CENTER); weight(line,name);
        } else weight(line,yellowActionButton(title,up));
        if(next!=null) line.addView(yellowActionButton("›",next),new LinearLayout.LayoutParams(dp(42),-2));
        int sideMargin=rem(.12f);
        for(int i=0;i<line.getChildCount();i++){
            LinearLayout.LayoutParams params=(LinearLayout.LayoutParams)line.getChildAt(i).getLayoutParams();
            params.setMarginStart(i==0 ? 0 : sideMargin);
            params.setMarginEnd(i==line.getChildCount()-1 ? 0 : sideMargin);
        }
        FrameLayout controls=wrapUi(line,-2);
        verticalPadding(controls,0,calendarGap());
        page.addView(controls);
    }

    private void addCalendarPanel(LinearLayout page,View panel,int height) {
        int outerStroke=rem(.1f), innerStroke=rem(.05f);
        int frameWidth=outerStroke+innerStroke;
        android.graphics.drawable.LayerDrawable border=new android.graphics.drawable.LayerDrawable(
            new android.graphics.drawable.Drawable[]{
                new android.graphics.drawable.ColorDrawable(Color.WHITE),
                new android.graphics.drawable.ColorDrawable(CONTACT_CARD_DARK)
            });
        border.setLayerInset(1,outerStroke,outerStroke,outerStroke,outerStroke);
        FrameLayout frame=new FrameLayout(this);
        frame.setBackground(border);
        frame.setPadding(frameWidth,frameWidth,frameWidth,frameWidth);
        frame.addView(panel,new FrameLayout.LayoutParams(-1,height));
        LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(-1,-2);
        params.bottomMargin=calendarGap();
        page.addView(frame,params);
    }

    private void calendar(LinearLayout page) {
        header(page,MONTH.format(month),()->shiftMonth(-1),()->changeZoom(Zoom.MONTHS),()->shiftMonth(1));
        dayCalendar(page);
    }

    private void dayCalendar(LinearLayout page) {
        dayCells.clear();
        LinearLayout grid=column();
        grid.setBackgroundColor(SURFACE);
        int width=gridWidth(), inset=panelInset(), verticalInset=inset+calendarGap();
        int headingHeight=Math.max(dp(24),Math.round(width*.075f));
        int weekHeight=Math.max(1,Math.round((width-2*inset-headingHeight)/6f));
        grid.setPadding(inset,verticalInset,inset,verticalInset);
        addCalendarPanel(page,grid,-2);
        LinearLayout headings=row();
        for(String name:new String[]{"M","T","W","T","F","S","S"}) {
            TextView cell=label(name,13,true); cell.setGravity(Gravity.CENTER);weight(headings,cell);
        }
        grid.addView(headings,new LinearLayout.LayoutParams(-1,headingHeight));
        LocalDate now=today(), first=month.atDay(1);
        Set<LocalDate> present=new HashSet<>();
        for(LogArchive.Entry e:between(first,month.atEndOfMonth())) present.add(e.date);
        int start=MonthGrid.firstColumn(month);
        int weeks=MonthGrid.weekCount(month);
        for(int week=0;week<weeks;week++){
            LinearLayout line=row();
            for(int col=0;col<7;col++){
                int day=week*7+col+1-start;
                View cell=new View(this);
                if(day>=1 && day<=month.lengthOfMonth()){
                    LocalDate date=month.atDay(day);
                    boolean stored=present.contains(date);
                    CalendarDay display=new CalendarDay(date,now,stored);
                    display.updateAccessibility();
                    display.setSelected(date.equals(selected));
                    dayCells.put(date,display);
                    display.setOnClickListener(v->selectDay(date));
                    display.setOnLongClickListener(v->{
                        selectDay(date);openPeriod(date,date,ordinal(date));return true;
                    });
                    cell=display;
                }
                line.addView(cell,new LinearLayout.LayoutParams(0,-1,1));
            }
            grid.addView(line,new LinearLayout.LayoutParams(-1,weekHeight));
        }
        dayBackups=column();page.addView(dayBackups);
        refreshDayBackups();
    }

    private void selectDay(LocalDate date) {
        CalendarDay previous=dayCells.get(selected);
        if(previous!=null){previous.setSelected(false);previous.invalidate();}
        selected=date; preferredDay=date.getDayOfMonth();
        CalendarDay next=dayCells.get(selected);
        if(next!=null){next.setSelected(true);next.invalidate();}
        refreshDayBackups();
    }

    private void refreshDayBackups() {
        dayBackups.removeAllViews();
        showInline(dayBackups,selected,selected,ordinal(selected));
    }

    private final class CalendarDay extends TextView {
        private final Paint mark=new Paint(Paint.ANTI_ALIAS_FLAG);
        private final boolean past, stored, today;
        private final LocalDate date;
        CalendarDay(LocalDate date,LocalDate now,boolean hasLog) {
            super(LogsActivity.this); this.date=date;past=date.isBefore(now);stored=hasLog;today=date.equals(now);
            setText(Integer.toString(date.getDayOfMonth()));setTextColor(INK); setTextSize(14);
            setTypeface(null,Typeface.NORMAL);setGravity(Gravity.CENTER);
            setFocusable(true);
        }
        void updateAccessibility(){
            setContentDescription(date.format(DateTimeFormatter.ofPattern("EEEE d MMMM uuuu"))+(stored?", has saved logs":"")+(today?", today":"")+(markedDates.contains(date)?", marked":""));
        }
        @Override protected void onDraw(Canvas canvas) {
            drawCalendarMarks(canvas,mark,getWidth(),getHeight(),1f,1f,0f,past,stored,isSelected(),markedDates.contains(date));
            super.onDraw(canvas);
        }
    }

    private void chooseMonth(YearMonth target) {
        selected=target.atDay(Math.min(preferredDay,target.lengthOfMonth()));
        month=target;
    }

    private static void drawCalendarMarks(Canvas canvas,Paint paint,int width,int height,
                                          float stretch,float size,float turnTowardDiagonal,boolean past,boolean stored,boolean selected,boolean marked) {
        if(width<=0||height<=0)return;
        float x=width/2f,y=height/2f;
        float span=Math.min(width,height)*size;
        float ringStroke=CalendarMarks.ringStroke(span);
        int marks=CalendarMarks.flags(past,stored);
        if(marks!=0) {
            float line=CalendarMarks.lineStroke(span);
            float dy=span*(18f*.76f/66f);
            float dx=dy*stretch;
            if(turnTowardDiagonal>0f) {
                double original=Math.atan2(dy,dx);
                double angle=original+(Math.PI/4-original)*turnTowardDiagonal;
                double length=Math.hypot(dx,dy);
                dx=(float)(length*Math.cos(angle));
                dy=(float)(length*Math.sin(angle));
            }
            // Scale both axes together so the line clears cell edges at the same angle.
            float fit=Math.min(1f,Math.min((width*.34f-line*.5f)/dx,(height*.34f-line*.5f)/dy));
            dx*=fit;dy*=fit;
            paint.setColor(0xffdf8f92);paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.BUTT);paint.setStrokeWidth(line);
            if((marks&CalendarMarks.PAST)!=0)canvas.drawLine(x-dx,y+dy,x+dx,y-dy,paint);
            if((marks&CalendarMarks.STORED)!=0)canvas.drawLine(x-dx,y-dy,x+dx,y+dy,paint);
        }
        if(selected||marked) {
            paint.setColor(0xffc32735);paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(ringStroke);
            // A permanent mark is 80.96% of the selection ring diameter.
            if(marked)canvas.drawCircle(x,y,CalendarMarks.permanentRadius(span),paint);
            if(selected)canvas.drawCircle(x,y,CalendarMarks.selectionRadius(span),paint);
        }
    }

    private TextView periodCell(String name,String accessibility,boolean active,boolean past,boolean hasBackups,float size,float turnTowardDiagonal,
                                Runnable tap,Runnable longPress) {
        TextView cell=new TextView(this) {
            private final Paint ring=new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override protected void onDraw(Canvas canvas) {
                drawCalendarMarks(canvas,ring,getWidth(),getHeight(),1.45f,size,turnTowardDiagonal,past,hasBackups,active,false);
                super.onDraw(canvas);
            }
        };
        cell.setText(name);cell.setTextSize(14);cell.setTextColor(INK);
        cell.setGravity(Gravity.CENTER);cell.setFocusable(true);cell.setSelected(active);
        cell.setContentDescription(accessibility+(hasBackups?", has saved logs":""));
        cell.setOnClickListener(v->tap.run());
        cell.setOnLongClickListener(v->{longPress.run();return true;});
        return cell;
    }

    private void months(LinearLayout page) {
        int year=month.getYear();
        header(page,Integer.toString(year),()->shiftYear(-1),()->changeZoom(Zoom.YEARS),()->shiftYear(1));
        monthPicker(page,this::render);
        Button selectedMonth=yellowActionButton(MONTH.format(month),()->changeZoom(Zoom.DAYS));
        selectedMonth.setContentDescription("Open full "+MONTH.format(month)+" calendar");
        page.addView(wrapUi(selectedMonth,-2));
        dayCalendar(page);
    }

    private void monthPicker(LinearLayout page,Runnable onMonthSelected) {
        int year=month.getYear();
        LinearLayout board=column();board.setBackgroundColor(SURFACE);
        int inset=panelInset();board.setPadding(inset,inset,inset,inset);
        Set<YearMonth> available=new HashSet<>();
        for(LogArchive.Entry e:entries)available.add(YearMonth.from(e.date));
        int cellHeight=Math.max(dp(48),Math.round(gridWidth()*.21f));
        for(int j=0;j<3;j++){
            LinearLayout line=row();
            for(int i=1;i<=4;i++){
                YearMonth m=YearMonth.of(year,j*4+i);
                TextView cell=periodCell(m.format(DateTimeFormatter.ofPattern("MMM")),MONTH.format(m),m.equals(month),m.isBefore(YearMonth.now()),available.contains(m),.82f,.5f,
                    ()->{chooseMonth(m);onMonthSelected.run();},
                    ()->openPeriod(m.atDay(1),m.atEndOfMonth(),MONTH.format(m)));
                line.addView(cell,new LinearLayout.LayoutParams(0,cellHeight,1));
            }
            board.addView(line);
        }
        addCalendarPanel(page,board,-2);
    }

    private void years(LinearLayout page) {
        int latest=Math.max(today().getYear(),month.getYear());
        int earliest=Math.max(1,latest-yearsBack+1);
        final int[] firstVisibleYear={earliest};
        LinearLayout heading=column();page.addView(heading);
        Runnable updateHeading=()->{
            heading.removeAllViews();header(heading,ordinal(selected),null,()->changeZoom(Zoom.DAYS),null);
        };
        updateHeading.run();
        ScrollView scroll=new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(true);
        scroll.setNestedScrollingEnabled(true);
        scroll.setBackgroundColor(SURFACE);
        scroll.setOnTouchListener((v,e)->{
            if(e.getActionMasked()==MotionEvent.ACTION_DOWN)v.getParent().requestDisallowInterceptTouchEvent(true);
            if(e.getActionMasked()==MotionEvent.ACTION_UP || e.getActionMasked()==MotionEvent.ACTION_CANCEL)
                v.getParent().requestDisallowInterceptTouchEvent(false);
            return false;
        });
        LinearLayout all=column();int inset=panelInset();all.setPadding(inset,inset,inset,inset);
        int cellHeight=Math.max(dp(48),Math.round(gridWidth()*.158f));
        Set<Integer> available=new HashSet<>();
        for(LogArchive.Entry e:entries)available.add(e.date.getYear());
        scroll.addView(all);
        addCalendarPanel(page,scroll,cellHeight*5+2*inset);
        LinearLayout preview=column();page.addView(preview);
        Map<Integer,View> visibleYears=new HashMap<>();
        Runnable updatePreview=()->{
            preview.removeAllViews();
            Button selectedYear=yellowActionButton(Integer.toString(month.getYear()),()->changeZoom(Zoom.MONTHS));
            selectedYear.setContentDescription("Open full "+month.getYear()+" year calendar");
            preview.addView(wrapUi(selectedYear,-2));
            monthPicker(preview,()->changeZoom(Zoom.MONTHS));
        };
        java.util.function.IntConsumer pickYear=year->{
            View previous=visibleYears.get(month.getYear());
            if(previous!=null){previous.setSelected(false);previous.invalidate();}
            chooseMonth(YearMonth.of(year,month.getMonth()));
            View next=visibleYears.get(year);
            if(next!=null){next.setSelected(true);next.invalidate();}
            updateHeading.run();updatePreview.run();
        };
        updatePreview.run();
        for(int rowFirst=earliest;rowFirst<=latest;rowFirst+=5)
            all.addView(yearRow(rowFirst,latest,cellHeight,available,visibleYears,pickYear));
        addingYears=true;
        scroll.post(()->{
            if(month.getYear()>=latest-24) scroll.scrollTo(0,all.getHeight());
            else scroll.scrollTo(0,Math.max(0,(month.getYear()-earliest)/5-2)*cellHeight);
            addingYears=false;
        });
        scroll.setOnScrollChangeListener((v,x,y,px,py)->{
            if(!addingYears && y<=dp(12) && py>y && firstVisibleYear[0]>1){
                addingYears=true;
                int previousFirst=firstVisibleYear[0];
                int count=Math.min(25,previousFirst-1);
                yearsBack+=count;int newFirst=previousFirst-count;
                firstVisibleYear[0]=newFirst;
                int rows=(count+4)/5;
                for(int n=rows-1;n>=0;n--)
                    all.addView(yearRow(newFirst+n*5,previousFirst-1,cellHeight,available,visibleYears,pickYear),0);
                scroll.post(()->{scroll.scrollTo(0,y+rows*cellHeight);addingYears=false;});
            }
        });
    }

    private LinearLayout yearRow(int start,int end,int height,Set<Integer> available,
                                 Map<Integer,View> visibleYears,java.util.function.IntConsumer pickYear) {
        LinearLayout line=row();
        for(int offset=0;offset<5;offset++){
            int year=start+offset;
            View cell=year>end?new View(this):periodCell(Integer.toString(year),"Year "+year,year==month.getYear(),year<today().getYear(),available.contains(year),1f,0f,
                ()->pickYear.accept(year),
                ()->openPeriod(LocalDate.of(year,1,1),LocalDate.of(year,12,31),Integer.toString(year)));
            if(year<=end)visibleYears.put(year,cell);
            line.addView(cell,new LinearLayout.LayoutParams(0,height,1));
        }
        return line;
    }

    private void showInline(LinearLayout page,LocalDate first,LocalDate last,String periodLabel) {
        LinearLayout line=row(); TextView periodText=label(periodLabel,17,true);weight(line,periodText);
        if(first.equals(last)){
            periodText.setFocusable(true);
            periodText.setContentDescription(periodLabel+", long press for date details");
            periodText.setOnLongClickListener(v->{openPeriod(first,last,periodLabel);return true;});
        }
        Button storeLogs=button("Store logs",()->chooseImportDay(first,last));
        storeLogs.setEnabled(!first.isAfter(today()));
        line.addView(storeLogs);
        page.addView(wrapUi(line,-2));
        List<LogArchive.Entry> list=between(first,last);
        if(list.isEmpty()) page.addView(label("No logs stored for this period.",14,false));
        for(LogArchive.Entry entry:list){
            Runnable open=()->openPeriod(entry.date,entry.date,ordinal(entry.date),entry);
            page.addView(wrapUi(calendarBackupRow(entry,open),-2));

        }
    }

    private static final int ARCHIVE_START_DP=8, ARCHIVE_CARET_DP=18, ARCHIVE_INDENT_DP=8;

    private void settingsPage(LinearLayout page) {
        addReportSettings(page);
        LinearLayout sectionBody=column();
        Button section=button("Archive",()->{
            archiveSectionOpen=!archiveSectionOpen;
            updateArchiveSection((Button)sectionBody.getTag(),sectionBody);
        });
        section.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
        section.setTextSize(18);
        sectionBody.setTag(section);
        page.addView(wrapUi(section,-2),new LinearLayout.LayoutParams(-1,-2));
        page.addView(sectionBody,new LinearLayout.LayoutParams(-1,-2));
        updateArchiveSection(section,sectionBody);
    }

    private void updateArchiveSection(Button section,LinearLayout body) {
        section.setText(archiveSectionOpen?"▾   Archive":"▸   Archive");
        section.setContentDescription(archiveSectionOpen?"Archive, expanded":"Archive, collapsed");
        body.removeAllViews();
        body.setVisibility(archiveSectionOpen?View.VISIBLE:View.GONE);
        if(archiveSectionOpen){
            body.setPaddingRelative(dp(ARCHIVE_START_DP),dp(8),0,0);
            archive(body);
        }
    }

    private void archive(LinearLayout page) {
        SortedMap<Integer,SortedMap<YearMonth,SortedMap<LocalDate,List<LogArchive.Entry>>>> years=
            new TreeMap<>(Comparator.reverseOrder());
        for(LogArchive.Entry entry:entries){
            years.computeIfAbsent(entry.date.getYear(),k->new TreeMap<>(Comparator.reverseOrder()))
                .computeIfAbsent(YearMonth.from(entry.date),k->new TreeMap<>(Comparator.reverseOrder()))
                .computeIfAbsent(entry.date,k->new ArrayList<>()).add(entry);
        }
        if(years.isEmpty()){page.addView(label("No stored logs yet",18,true));return;}
        DateTimeFormatter monthName=DateTimeFormatter.ofPattern("MMMM",Locale.getDefault());
        int step=dp(ARCHIVE_INDENT_DP);
        if(!archivePrimed){
            archivePrimed=true;
            int year=years.firstKey();YearMonth m=years.get(year).firstKey();LocalDate day=years.get(year).get(m).firstKey();
            archiveExpanded.add("y"+year);archiveExpanded.add("m"+m);archiveExpanded.add("d"+day);
        }
        for(Integer year:years.keySet()){
            LocalDate yearStart=LocalDate.of(year,1,1),yearEnd=LocalDate.of(year,12,31);
            archiveSection(page,"y"+year,Integer.toString(year),24,0,
                ()->exportFor(LogArchive.Scope.YEARLY,yearStart,between(yearStart,yearEnd)),
                ()->openPeriod(yearStart,yearEnd,Integer.toString(year)),yearBody->{
                for(YearMonth m:years.get(year).keySet()){
                    archiveSection(yearBody,"m"+m,m.format(monthName),20,step,
                        ()->exportFor(LogArchive.Scope.MONTHLY,m.atDay(1),between(m.atDay(1),m.atEndOfMonth())),
                        ()->openPeriod(m.atDay(1),m.atEndOfMonth(),MONTH.format(m)),monthBody->{
                        for(LocalDate day:years.get(year).get(m).keySet()){
                            List<LogArchive.Entry> dayLogs=years.get(year).get(m).get(day);
                            if(dayLogs.size()==1){
                                archiveSingleDay(monthBody,day,dayLogs.get(0),step*2);
                                continue;
                            }
                            archiveSection(monthBody,"d"+day,ordinal(day),17,step*2,
                                ()->exportFor(LogArchive.Scope.DAY_BUNDLE,day,between(day,day)),
                                ()->openPeriod(day,day,ordinal(day)+", "+day.getYear()),dayBody->{
                                dayLogs.sort(LogArchive.RECENT_FIRST);
                                for(LogArchive.Entry entry:dayLogs){
                                    View item=backupRow(entry,()->openArchiveEntry(entry),null);
                                    item.setPaddingRelative(step*3+dp(ARCHIVE_CARET_DP/2),0,0,0);
                                    dayBody.addView(wrapUi(item,-2));
                                }
                            });
                        }
                    });
                }
            });
        }
    }

    private void archiveSingleDay(LinearLayout parent,LocalDate day,LogArchive.Entry entry,int indent) {
        LinearLayout line=row();line.setPaddingRelative(indent+dp(ARCHIVE_CARET_DP+3),dp(4),0,0);
        TextView name=label("",17,true);
        name.setText(backupName(entry));
        name.setMinimumHeight(dp(44));name.setGravity(Gravity.CENTER_VERTICAL);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        name.setContentDescription(name.getText()+", "+ordinal(day)+", "+day.getYear()+". Open backup details.");
        if(android.os.Build.VERSION.SDK_INT>=28)name.setAccessibilityHeading(true);
        Runnable open=()->openArchiveEntry(entry);
        name.setOnClickListener(v->open.run());
        weight(line,name);
        addBackupTimestamp(line,entry);
        Button download=button("Share",()->openTimes(entry));
        download.setTextSize(12);
        download.setContentDescription("Share report for "+ordinal(day));
        line.addView(download);
        bindBackupLongPress(line,open);
        parent.addView(wrapUi(line,-2));
    }

    private void archiveSection(LinearLayout parent,String key,String title,int size,int indent,Runnable export,
                                Runnable focusPeriod,Consumer<LinearLayout> populate) {
        LinearLayout line=row();line.setPaddingRelative(indent,dp(4),0,0);
        LinearLayout body=column();
        TextView caret=label("",14,true);caret.setTextColor(PURPLE);
        caret.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        caret.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);line.addView(caret,new LinearLayout.LayoutParams(dp(ARCHIVE_CARET_DP),dp(44)));
        TextView name=label(title,size,true);
        name.setMinimumHeight(dp(44));name.setGravity(Gravity.CENTER_VERTICAL);weight(line,name);
        if(android.os.Build.VERSION.SDK_INT>=28)name.setAccessibilityHeading(true);
        if(export!=null){
            Button download=button("Download",export);download.setTextSize(12);
            download.setContentDescription("Download "+title+" backups");line.addView(download);
        }
        Runnable reflect=()->{
            boolean expanded=archiveExpanded.contains(key);
            if(expanded && body.getChildCount()==0)populate.accept(body);
            body.setVisibility(expanded?View.VISIBLE:View.GONE);
            caret.setText(expanded?"▾":"▸");
            name.setContentDescription(title+(expanded?", expanded":", collapsed")+". Long press to open backups for this period.");
        };
        View.OnClickListener toggle=v->{
            if(!archiveExpanded.remove(key))archiveExpanded.add(key);
            reflect.run();
        };
        View.OnLongClickListener open=v->{focusPeriod.run();return true;};
        name.setFocusable(true);name.setOnClickListener(toggle);caret.setOnClickListener(toggle);line.setOnClickListener(toggle);
        name.setOnLongClickListener(open);caret.setOnLongClickListener(open);line.setOnLongClickListener(open);
        parent.addView(wrapUi(line,-2));parent.addView(body);reflect.run();
    }

    private void shiftMonth(int n) {
        chooseMonth(month.plusMonths(n));render();
    }
    private void shiftYear(int n) {
        if(month.getYear()+n<1)return;
        chooseMonth(month.plusYears(n));render();
    }
    private void openTimes(LogArchive.Entry entry) {
        Intent intent=new Intent();
        intent.setClassName(getPackageName(),"local.couriertimes.cislogs.ArchivedTimesActivity");
        intent.putExtra("date",entry.date.toString());
        intent.putExtra("entry",entry.zip.getName());
        startActivity(intent);
    }

    private void download(LogArchive.Entry entry) {
        exportFor(LogArchive.Scope.DAILY,entry.date,Collections.singletonList(entry));
    }

    private void openArchiveEntry(LogArchive.Entry entry) {
        openPeriod(entry.date,entry.date,ordinal(entry.date),entry);
    }

    private void openPeriod(LocalDate first, LocalDate last,String title) {
        openPeriod(first,last,title,null);
    }

    private void openPeriod(LocalDate first, LocalDate last,String title,LogArchive.Entry initialDetail) {
        dismissSheet();
        drawerStart=first;drawerEnd=last;drawerTitle=title;
        detail=initialDetail;directBackupDetail=initialDetail!=null;
        Dialog dlg=new Dialog(this);sheet=dlg;
        LinearLayout wrapper=column(); wrapper.setBackground(rounded(SURFACE,24));wrapper.setPadding(dp(14),dp(4),dp(14),dp(4));
        TextView grip=label("━━━━",16,true);grip.setTextColor(PURPLE);grip.setGravity(Gravity.CENTER);
        grip.setContentDescription("Resize log drawer");grip.setFocusable(true);
        wrapper.addView(grip,new LinearLayout.LayoutParams(-1,dp(36)));
        sheetBody=column();wrapper.addView(sheetBody,new LinearLayout.LayoutParams(-1,0,1));
        dlg.setContentView(wrapper);
        Window window=dlg.getWindow();
        if(window==null)return;
        window.setGravity(Gravity.BOTTOM);window.setBackgroundDrawableResource(android.R.color.transparent);
        dlg.setOnCancelListener(d->{if(sheet==dlg)clearSheetState();});
        dlg.show();
        if(dlg.getWindow()!=null)dlg.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        int useful=frame.getHeight()>0?frame.getHeight():getResources().getDisplayMetrics().heightPixels;
        final int min=Math.round(useful*.50f),max=Math.round(useful*.80f);
        sheetHeight=min;window.setLayout(-1,min);
        final float[] drag=new float[2];
        final boolean[] moved={false};
        final ValueAnimator[] animator={null};
        Consumer<Integer> settle=target->{
            if(animator[0]!=null)animator[0].cancel();
            ValueAnimator a=ValueAnimator.ofInt(sheetHeight,target);
            animator[0]=a;a.setDuration(245);a.setInterpolator(new OvershootInterpolator(.85f));
            a.addUpdateListener(v->{sheetHeight=Math.max(min,Math.min(max,(Integer)v.getAnimatedValue()));window.setLayout(-1,sheetHeight);});
            a.start();
        };
        grip.setOnClickListener(v->settle.accept(sheetHeight>(min+max)/2?min:max));
        grip.setOnTouchListener((v,event)->{
            switch(event.getActionMasked()){
            case MotionEvent.ACTION_DOWN:
                if(animator[0]!=null)animator[0].cancel();
                drag[0]=event.getRawY();drag[1]=sheetHeight;moved[0]=false;return true;
            case MotionEvent.ACTION_MOVE:
                float dy=drag[0]-event.getRawY();moved[0]|=Math.abs(dy)>dp(5);
                if(moved[0]){sheetHeight=Math.max(min,Math.min(max,Math.round(drag[1]+dy)));window.setLayout(-1,sheetHeight);}return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if(!moved[0] && event.getActionMasked()==MotionEvent.ACTION_UP)v.performClick();
                else if(moved[0])settle.accept(sheetHeight>(min+max)/2?max:min);
                return true;
            default:return false;
            }
        });
        drawSheet();
    }

    private void drawSheet() {
        if(sheetBody==null)return;
        sheetBody.removeAllViews();
        LinearLayout line=row();weight(line,label(detail==null?drawerTitle:"Backup details",18,true));
        Runnable back=()->{
            if(directBackupDetail || (!archive && zoom==Zoom.DAYS && detail!=null)) dismissSheet();
            else if(detail!=null){detail=null;drawSheet();}
            else if(selecting){selecting=false;checked.clear();drawSheet();}
            else dismissSheet();
        };
        line.addView(button(detail!=null?"Back":selecting?"Cancel selection":"Close",back));
        sheetBody.addView(wrapUi(line,-2));
        if(detail!=null){singleEntry(detail);return;}
        List<LogArchive.Entry> logs=between(drawerStart,drawerEnd);
        LinearLayout actions=row();
        Button remove=button("Delete selected",()->{
            Set<LogArchive.Entry> picked=new LinkedHashSet<>();
            for(LogArchive.Entry e:logs)if(checked.contains(e.zip.getName()))picked.add(e);
            confirmDelete(picked);
        });
        if(drawerStart.equals(drawerEnd)){
            LocalDate day=drawerStart;boolean marked=markedDates.contains(day);
            weight(actions,button(marked?"Unmark":"Mark",()->{
                Dialog active=sheet;
                run(()->store.setMarked(day,!marked),dates->{
                    markedDates=dates;
                    CalendarDay cell=dayCells.get(day);
                    if(cell!=null){cell.updateAccessibility();cell.invalidate();}
                    if(sheet==active&&detail==null&&day.equals(drawerStart))drawSheet();
                },failure->message("Could not change the calendar mark. Reopen the archive and try again."),unused->{});
            }));
        }else if(selecting){
            weight(actions,button("Select all",()->{
                for(LogArchive.Entry e:logs)checked.add(e.zip.getName());drawSheet();
            }));
            remove.setEnabled(!checked.isEmpty());weight(actions,remove);
        }else{
            if(!logs.isEmpty())weight(actions,button("Select",()->{selecting=true;drawSheet();}));
            if(!archive && zoom==Zoom.MONTHS && !drawerStart.equals(drawerEnd) && drawerStart.getMonth()==drawerEnd.getMonth())
                weight(actions,button("Show days",()->{chooseMonth(YearMonth.from(drawerStart));dismissSheet();changeZoom(Zoom.DAYS);}));
            if(!archive && zoom==Zoom.YEARS && drawerStart.equals(LocalDate.of(drawerStart.getYear(),1,1)) && drawerEnd.getMonthValue()==12)
                weight(actions,button("Show months",()->{chooseMonth(YearMonth.from(drawerStart));dismissSheet();changeZoom(Zoom.MONTHS);}));
        }
        sheetBody.addView(actions);
        if(archive && !selecting && !logs.isEmpty()){
            boolean daily=drawerStart.equals(drawerEnd);
            boolean yearly=drawerStart.getMonthValue()!=drawerEnd.getMonthValue();
            LogArchive.Scope scope=daily?LogArchive.Scope.DAY_BUNDLE:yearly?LogArchive.Scope.YEARLY:LogArchive.Scope.MONTHLY;
            sheetBody.addView(wrapUi(button(daily?"Download day":yearly?"Download year":"Download month",
                ()->exportFor(scope,drawerStart,logs)),-2));
        }
        ScrollView scroll=new ScrollView(this);scroll.setScrollBarStyle(View.SCROLLBARS_INSIDE_OVERLAY);
        LinearLayout list=column();scroll.addView(list);
        if(logs.isEmpty())list.addView(label("No logs stored for this period.",15,false));
        for(LogArchive.Entry e:logs){
            list.addView(wrapUi(backupRow(e,()->{detail=e;drawSheet();},selecting?remove:null),-2));
        }
        sheetBody.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        if(diagnosticsEnabled())sheetBody.addView(debugButton());
    }

    private CharSequence backupName(LogArchive.Entry e) {
        String prefix=!archive && e.backdated()?"[BACKDATED] ":"";
        String title=archive?ArchiveDescription.withoutLeadingTags(e.displayLabel()):e.displayLabel();
        android.text.SpannableString text=new android.text.SpannableString(prefix+(title.isEmpty()?"untitled":title));
        if(title.isEmpty()) text.setSpan(new android.text.style.StyleSpan(Typeface.ITALIC),prefix.length(),text.length(),33);
        return text;
    }

    private View calendarBackupRow(LogArchive.Entry entry,Runnable open) {
        LinearLayout card=column();
        card.setBackground(rounded(SURFACE,12));
        card.setPaddingRelative(dp(12),dp(10),dp(12),dp(10));
        LinearLayout top=row();
        TextView name=label("",15,true);
        name.setIncludeFontPadding(false);
        name.setText(backupName(entry));name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        name.setOnClickListener(v->open.run());
        weight(top,name);
        TextView timestamp=label(entry.rowTimestamp(),12,false);
        timestamp.setTypeface(Typeface.MONOSPACE);
        timestamp.setTextColor(0xff666666);
        timestamp.setSingleLine(true);timestamp.setIncludeFontPadding(false);
        timestamp.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
        timestamp.setContentDescription("Created "+entry.captured.format(DateTimeFormatter.ofPattern("d MMM uuuu, HH:mm:ss")));
        LinearLayout.LayoutParams stampLayout=new LinearLayout.LayoutParams(-2,-2);
        stampLayout.setMarginStart(dp(10));
        top.addView(timestamp,stampLayout);
        card.addView(top,new LinearLayout.LayoutParams(-1,-2));

        LinearLayout bottom=row();bottom.setGravity(Gravity.BOTTOM);bottom.setBaselineAligned(false);
        LinearLayout summary=column();
        TextView work=calendarShiftText("—",false), session=calendarShiftText("—",false),
            odometer=calendarShiftText("— km",false);
        summary.addView(work);
        for(TextView field:new TextView[]{session,odometer}){
            LinearLayout.LayoutParams detailLayout=new LinearLayout.LayoutParams(-1,-2);
            detailLayout.topMargin=dp(4);
            summary.addView(field,detailLayout);
        }
        bottom.addView(summary,new LinearLayout.LayoutParams(0,-2,1));
        Button share=button("Share",()->openTimes(entry));
        share.setSingleLine(true);share.setTextSize(17);
        share.setMinWidth(dp(129));share.setMinHeight(dp(79));
        LinearLayout.LayoutParams shareLayout=new LinearLayout.LayoutParams(-2,-2);
        shareLayout.setMarginStart(dp(12));
        bottom.addView(share,shareLayout);
        LinearLayout.LayoutParams bottomLayout=new LinearLayout.LayoutParams(-1,-2);
        bottomLayout.topMargin=dp(10);
        card.addView(bottom,bottomLayout);

        bindBackupLongPress(card,open);
        bindBackupLongPress(top,open);
        bindBackupLongPress(bottom,open);
        bindBackupLongPress(summary,open);
        io.execute(()->{
            if(isDestroyed())return;
            CalendarShift shift;
            try{shift=CalendarShift.fromDetails(StoredTimes.details(store,entry));}
            catch(Exception unavailable){shift=CalendarShift.fromDetails("");}
            final CalendarShift displayed=shift;
            runOnUiThread(()->{
                if(isDestroyed() || !card.isAttachedToWindow())return;
                work.setText(displayed.workLine());
                work.setContentDescription("Elapsed time "+displayed.duration+
                    ", first arrival to last delivery "+displayed.workRange);
                session.setText(displayed.sessionLine());
                session.setContentDescription("Session duration "+displayed.sessionDuration+", login to logoff "+displayed.sessionRange);
                odometer.setText(displayed.odometer);
                odometer.setContentDescription("Odometer "+displayed.odometer);
            });
        });
        return card;
    }

    private TextView calendarShiftText(String initial,boolean bold) {
        TextView text=label(initial,13,bold);
        text.setTypeface(Typeface.MONOSPACE,bold?Typeface.BOLD:Typeface.NORMAL);
        text.setSingleLine(true);text.setIncludeFontPadding(false);
        return text;
    }

    private View backupRow(LogArchive.Entry entry,Runnable open,Button bulkDelete) {
        LinearLayout line=row();line.setMinimumHeight(dp(48));
        TextView name;
        if(bulkDelete!=null){
            CheckBox box=new CheckBox(this);box.setChecked(checked.contains(entry.zip.getName()));
            box.setOnCheckedChangeListener((v,on)->{
                if(on)checked.add(entry.zip.getName());else checked.remove(entry.zip.getName());
                bulkDelete.setEnabled(!checked.isEmpty());
            });
            name=box;
        }else{
            name=label("",15,false);name.setMinHeight(dp(48));name.setGravity(Gravity.CENTER_VERTICAL);
            name.setOnClickListener(v->open.run());
        }
        name.setTypeface(null,Typeface.NORMAL);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        name.setText(backupName(entry));
        weight(line,name);

        addBackupTimestamp(line,entry);
        if(bulkDelete==null){
            Button download=button("Share",()->openTimes(entry));
            download.setSingleLine(true);download.setTextSize(12);
            line.addView(download,new LinearLayout.LayoutParams(-2,dp(48)));
        }
        if(bulkDelete==null)bindBackupLongPress(line,open);
        return line;
    }

    private static void bindBackupLongPress(LinearLayout row,Runnable open) {
        View.OnLongClickListener showDetails=v->{open.run();return true;};
        row.setOnLongClickListener(showDetails);
        // Clickable children own their gestures; consuming the hold keeps row actions tap-only.
        for(int i=0;i<row.getChildCount();i++)row.getChildAt(i).setOnLongClickListener(showDetails);
    }

    private void addBackupTimestamp(LinearLayout line,LogArchive.Entry entry) {
        TextView stamp=label(entry.rowTimestamp(),12,true);
        if(archive)stamp.setTextColor(0xff888888);
        stamp.setTypeface(Typeface.MONOSPACE,Typeface.BOLD);
        stamp.setSingleLine(true);stamp.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
        stamp.setPadding(dp(6),0,dp(4),0);
        stamp.setContentDescription("Created "+entry.captured.format(DateTimeFormatter.ofPattern("d MMM uuuu, HH:mm:ss")));
        LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(-2,dp(48));
        params.setMarginEnd(rem(.48f));
        line.addView(stamp,params);
    }

    private void singleEntry(LogArchive.Entry e) {
        ScrollView scroll=new ScrollView(this);scroll.setScrollBarStyle(View.SCROLLBARS_INSIDE_OVERLAY);
        LinearLayout content=column();scroll.addView(content);
        TextView title=label("",19,false);title.setText(backupName(e));content.addView(wrapUi(title,-2));
        content.addView(wrapUi(label("Driver number: "+e.driver,15,false),-2));
        LinearLayout times=column();
        times.addView(wrapUi(label("Reading times…",15,false),-2));
        content.addView(times);
        content.addView(wrapUi(label("Created: "+e.captured.format(DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS")),15,false),-2));
        TextView originalHeading=label("Original report",14,true);
        originalHeading.setTypeface(originalHeading.getTypeface(),Typeface.BOLD_ITALIC);
        content.addView(wrapUi(originalHeading,-2));
        LinearLayout originalTimes=column();
        TextView originalLoading=label("Reading original report…",14,false);
        originalLoading.setTypeface(originalLoading.getTypeface(),Typeface.ITALIC);
        originalTimes.addView(wrapUi(originalLoading,-2));content.addView(originalTimes);
        io.execute(()->{
            String report;
            try { report=StoredTimes.details(store,e); }
            catch(Exception failure){ report="Could not read times from this backup."; }
            final String shown=report;
            final String original=StoredTimes.originalDetails(store,e);
            boolean restoredLabels=false;
            try{restoredLabels=store.readSidecar(e,PortableDebugRecord.LABEL_ORIGIN)!=null;}catch(IOException ignored){}
            final boolean showLabelNotice=restoredLabels;
            runOnUiThread(()->{
                if(isDestroyed() || detail!=e)return;
                times.removeAllViews();
                for(String row:shown.split("\\R")){
                    if(!row.trim().isEmpty())times.addView(wrapUi(label(row,15,false),-2));
                }
                originalTimes.removeAllViews();
                if(showLabelNotice)originalTimes.addView(wrapUi(label("Restored site labels: check against your source records.",14,false),-2));
                for(String line:original.split("\\R")){
                    if(line.trim().isEmpty())continue;
                    TextView value=label(line,14,false);value.setTypeface(value.getTypeface(),Typeface.ITALIC);
                    originalTimes.addView(wrapUi(value,-2));
                }
            });
        });
        sheetBody.addView(wrapUi(scroll,-1),new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout actions=row();weight(actions,wrapUi(button("Edit details",()->editEntry(e)),-2));
        weight(actions,wrapUi(button("Download",()->download(e)),-2),2*wrapperSpacing());
        weight(actions,wrapUi(button("Delete",()->confirmDelete(Collections.singleton(e))),-2),2*wrapperSpacing());
        sheetBody.addView(wrapUi(actions,-2));
        if(diagnosticsEnabled())sheetBody.addView(wrapUi(debugButton(),-2));
    }

    private void editEntry(LogArchive.Entry e) {
        run(()->StoredTimes.editableValues(store,e),
            values->{if(detail==e)showDetailsEditor(e,values);});
    }

    private void showDetailsEditor(LogArchive.Entry e,String[] current) {
        LinearLayout fields=column();fields.setPadding(dp(20),0,dp(20),0);
        ScrollView scroll=new ScrollView(this);scroll.addView(fields);
        fields.addView(label("Description",15,false));
        EditText description=descriptionField(e.displayLabel());fields.addView(description);
        fields.addView(label("Corrections apply to this report only. The stored ZIP is kept.",14,false));
        EditText[] times=new EditText[current.length];
        for(int i=0;i<current.length;i++){
            TextView caption=label(TimeCorrections.LABELS[i],15,false);
            EditText field=new EditText(this);
            field.setId(View.generateViewId());caption.setLabelFor(field.getId());
            field.setSingleLine(true);field.setSaveEnabled(false);
            field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            field.setHint(i==1||i==2?"HH:mm and authorised site only":"HH:mm");
            field.setText("UNKNOWN".equals(current[i])?"":current[i]);
            fields.addView(caption);fields.addView(field);times[i]=field;
        }
        AlertDialog dlg=new AlertDialog.Builder(this).setTitle("Edit details").setView(scroll)
            .setNegativeButton("Cancel",null).setPositiveButton("Save",null).create();
        dlg.setOnShowListener(d->dlg.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v->{
            if(busy)return;
            String value=description.getText().toString();
            if(value.trim().isEmpty()){description.setError("Enter a description");description.requestFocus();return;}
            String[] corrected=new String[times.length];
            for(int i=0;i<times.length;i++){
                try{corrected[i]=TimeCorrections.normalize(i,times[i].getText().toString());}
                catch(IllegalArgumentException invalid){times[i].setError(invalid.getMessage());times[i].requestFocus();return;}
            }
            dlg.getButton(DialogInterface.BUTTON_POSITIVE).setEnabled(false);
            run(()->{
                byte[] corrections=java.util.Arrays.equals(current,corrected)?null:StoredTimes.prepareCorrections(store,e,corrected);
                boolean metadataChanged=!value.equals(e.displayLabel());
                if(corrections==null&&!metadataChanged)return e;
                return store.updateDetails(e,e.named?e.title:"",metadataChanged?value:null,corrections);
            },updated->{dlg.dismiss();if(detail==e)detail=updated;refresh(()->drawSheet());},
              failure->{dlg.getButton(DialogInterface.BUTTON_POSITIVE).setEnabled(true);
                        message("Could not finish saving. Please try again.");},unused->{});
        }));
        dlg.show();
        if(dlg.getWindow()!=null)dlg.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }

    private EditText descriptionField(String value) {
        EditText field=new EditText(this);field.setHint("Description (no customer details)");field.setSaveEnabled(false);field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        field.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        field.setMinLines(2);field.setMaxLines(4);
        field.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(LogArchive.DESCRIPTION_LIMIT)});
        field.setText(value);return field;
    }

    private void dismissSheet() {
        if(sheet!=null)sheet.dismiss();
        clearSheetState();
    }

    private void clearSheetState() {
        sheet=null;sheetBody=null;detail=null;directBackupDetail=false;selecting=false;checked.clear();
    }
    private Button exportButton(Runnable action) {
        return yellowActionButton("Export",action);
    }
    private Button yellowActionButton(String text,Runnable action) {
        Button control=button(text,action);
        control.setTextColor(0xff3d3100);
        control.setBackground(new android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(0x333d3100),rounded(0xffffd21f,12),null));
        int horizontal=rem(.48f);
        control.setPaddingRelative(horizontal,control.getPaddingTop(),horizontal,control.getPaddingBottom());
        return control;
    }

    private Button debugButton() {
        Button control=button("Debug",this::debug);
        control.setTextColor(0xff090102);
        control.setBackground(new android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(0x33bb1725),rounded(0xfff8c9cd,12),null));
        return control;
    }

    private static boolean validReportSignature(String name) {
        return name.length()<=120 && name.codePoints().noneMatch(c->{
            int type=Character.getType(c);
            return type==Character.CONTROL || type==Character.FORMAT ||
                   type==Character.LINE_SEPARATOR || type==Character.PARAGRAPH_SEPARATOR;
        });
    }

    private void addReportSettings(LinearLayout page) {
        // A passive exceptional warning only: a local archive remains usable at any supported
        // local size, but Google cloud backup can stop when its quota is exceeded.
        TextView backupNotice=label("Archive exceeds Android’s cloud backup limit. Your local logs are retained, but cloud backup may be incomplete.",14,false);
        FrameLayout backupNoticeWrapper=wrapUi(backupNotice,-2);
        backupNoticeWrapper.setVisibility(View.GONE);page.addView(backupNoticeWrapper);
        io.execute(()->{
            try{
                boolean over=AndroidVaultManager.backupEligibleBytes(this)>(25L<<20);
                if(over)runOnUiThread(()->{if(!isDestroyed()&&backupNoticeWrapper.isAttachedToWindow())backupNoticeWrapper.setVisibility(View.VISIBLE);});
            }catch(IOException ignored){/* A size estimate cannot prove successful cloud backup. */}
        });
        AndroidVaultManager.BackupState backupState=AndroidVaultManager.backupState(this);
        page.addView(wrapUi(button(backupState==AndroidVaultManager.BackupState.ENABLED?"Android backup enabled":"Enable Android backup",()->{
            startActivity(new Intent(this,ArchiveSetupActivity.class).putExtra("enroll",true));
        }),-2));
        SharedPreferences settings=AndroidVaultManager.safePreferences(this);
        EditText signature=new EditText(this);
        signature.setHint("Signature");
        signature.setSingleLine(true);
        signature.setSaveEnabled(false);signature.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        final boolean[] canSaveSignature={false};
        signature.setEnabled(false);
        io.execute(()->{
            String remembered=null;boolean readable=true;
            try{remembered=AndroidVaultManager.readPrivatePreference(this,"signature");}
            catch(IOException unavailable){readable=false;}
            final String value=remembered;final boolean available=readable;
            runOnUiThread(()->{
                if(isDestroyed()||!signature.isAttachedToWindow())return;
                canSaveSignature[0]=available;signature.setEnabled(available);
                if(available)signature.setText(value==null?"":value);
                else signature.setError("Protected archive unavailable.");
            });
        });
        page.addView(wrapUi(signature,-2));
        page.addView(wrapUi(button("Privacy and data handling",this::privacyNotice),-2));
        CheckBox odometer=new CheckBox(this);
        odometer.setText("Odometer");
        odometer.setChecked(settings.getBoolean("odometer",true));
        page.addView(wrapUi(odometer,-2));
        CheckBox aggressive=new CheckBox(this);
        aggressive.setText("Aggressive Sanitization");
        aggressive.setChecked(settings.getBoolean(LogArchive.AGGRESSIVE_SETTING,LogArchive.AGGRESSIVE_DEFAULT));
        page.addView(wrapUi(aggressive,-2));
        page.addView(wrapUi(yellowActionButton("Save settings",()->{
            String name=signature.getText().toString();
            if(!validReportSignature(name)){
                signature.setError("Enter a single-line name (up to 120 characters).");
                return;
            }
            if(!canSaveSignature[0]){message("Protected archive unavailable. Settings were not saved.");return;}
            final boolean sanitize=aggressive.isChecked(),rememberOdometer=odometer.isChecked();
            run(()->{AndroidVaultManager.writePrivatePreference(this,"signature",name.trim());
                settings.edit().putBoolean(LogArchive.AGGRESSIVE_SETTING,sanitize).putBoolean("odometer",rememberOdometer).apply();return true;
            },saved->{
                ((android.view.inputmethod.InputMethodManager)getSystemService(INPUT_METHOD_SERVICE))
                    .hideSoftInputFromWindow(signature.getWindowToken(),0);
                signature.clearFocus();message("Settings saved.");
            },failure->message("Protected archive unavailable. Settings were not saved."),ignored->{});
        }),-2));
    }

    private void privacyNotice() {
        new AlertDialog.Builder(this).setTitle("Privacy and data handling")
            .setMessage("Use only records you are authorised to store and share. Logs may contain driver and customer information. Imports, descriptions and corrections are encrypted on this phone. The app does not upload logs. Optional Android backup and device transfer may copy encrypted archives outside this phone. Reports may retain two endpoint site labels to recall work sites, verify times and support correct payment. These labels can identify customers. Only keep authorised labels and edit or remove them before sharing. Check the recipient and contents. Portable Debug exports retain additional structured diagnostic evidence and permitted report annotations. With explicit consent, older archive custom descriptions can be restored into encrypted records, including opted-in encrypted Android backup. Unsupported custom descriptions prevent portable Debug export; ordinary exports exclude descriptions. These exported files are plaintext; keep them private. Unrelated source content is removed. Keep recovery files separate and private. Delete records when no longer needed; downloaded files and prior Android backups are not erased by in-app deletion. For support use synthetic or redacted examples only.")
            .setPositiveButton("Close",null).show();
    }

    private void aboutApp() {
        new AlertDialog.Builder(this).setTitle("About CIS Logs")
            .setMessage("Created by jee-mj.\n\nCIS Logs is an independent work-record tool for couriers using CIS Driver 3 to track their own shifts, including login, waiting for dispatch, work events and logoff. It helps review, correct and share recorded times and verify payment; it is not an official payroll record.")
            .setNeutralButton("GitHub",(d,w)->{
                try{startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse("https://github.com/jee-mj")));}
                catch(android.content.ActivityNotFoundException missing){message("GitHub: github.com/jee-mj");}
            })
            .setPositiveButton("Close",null).show();
    }

    private void debug() {
        if(!diagnosticsEnabled())return;
        LinearLayout actions=column();
        int padding=rem(.5f);
        actions.setPaddingRelative(padding,padding,padding,padding);
        GradientDrawable background=new GradientDrawable();
        background.setColor(SURFACE);
        background.setCornerRadius(padding);
        actions.setBackground(background);
        actions.setClipToOutline(true);
        Dialog dialog=new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(actions);
        LinearLayout.LayoutParams downloadParams=new LinearLayout.LayoutParams(-1,-2);
        downloadParams.bottomMargin=rem(.12f);
        LinearLayout.LayoutParams importParams=new LinearLayout.LayoutParams(-1,-2);
        importParams.bottomMargin=rem(.12f);
        actions.addView(button("Import debug archive",()->{
            dialog.dismiss();
            new AlertDialog.Builder(this).setTitle("Import diagnostic archive?")
                .setMessage("Portable archives restore validated retained records, including permitted annotations, corrections and calendar marks. Calendar marks are added to existing marks. Imported history does not count as a new source import on this device. Restored labels are not authenticated; review them. Unsafe or inconsistent portable data is rejected. Older diagnostic archives are filtered and may omit unsupported metadata. Only import records you are authorised to keep.")
                .setNegativeButton("Cancel",null).setPositiveButton("Choose archive",(d,w)->pickDebugArchive()).show();
        }),importParams);
        actions.addView(button("Download all stored logs",()->{
            dialog.dismiss();
            new AlertDialog.Builder(this).setTitle("Download diagnostic logs?")
                .setMessage("Portable diagnostic exports retain permitted stored data, report annotations, correction details and calendar marks. They are plaintext, not anonymous or authenticated. They omit unrelated source content. If unsupported retained data is found, export stops without saving. Save only where authorised; never post real exports publicly.")
                .setNegativeButton("Cancel",null)
                .setPositiveButton("Download",(d,w)->exportFor(LogArchive.Scope.ALL,LocalDate.now(),entries))
                .show();
        }),downloadParams);
        LinearLayout.LayoutParams clearParams=new LinearLayout.LayoutParams(-1,-2);
        clearParams.bottomMargin=rem(.12f);
        actions.addView(button("Clear data",()->{dialog.dismiss();confirmClearData();}),clearParams);
        LinearLayout.LayoutParams closeParams=new LinearLayout.LayoutParams(-1,-2);
        closeParams.topMargin=rem(.12f);
        actions.addView(button("Close",dialog::dismiss),closeParams);
        dialog.show();
        if(dialog.getWindow()!=null)dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        Window window=dialog.getWindow();
        if(window!=null) {
            window.setBackgroundDrawableResource(android.R.color.transparent);
            window.getDecorView().setPadding(0,0,0,0);
            window.setLayout(Math.min(dp(420),canvasWidth()-2*screenGutter()),-2);
        }
    }
    private void confirmClearData(){
        if(busy||pendingExport!=null||!diagnosticsEnabled())return;
        AlertDialog warning=new AlertDialog.Builder(this).setTitle("Clear data")
            .setMessage("This will delete all your stored records!\n\nCalendar marks are also cleared. External backup copies are not deleted.\n\nContinue?")
            .setNegativeButton("Stop",null)
            .setPositiveButton("Continue",(d,w)->run(()->store.clearData(),complete->{
                dismissSheet();detail=null;selecting=false;checked.clear();entries=Collections.emptyList();markedDates=Collections.emptySet();
                refresh(()->message(complete?"Stored data cleared.":"Stored records cleared; some encrypted remnants could not be removed."));
            },failure->message("Could not confirm complete clearing. Review the archive before trying again."),ignored->{})).create();
        warning.show();
        if(warning.getWindow()!=null)warning.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        Button stop=warning.getButton(AlertDialog.BUTTON_NEGATIVE),go=warning.getButton(AlertDialog.BUTTON_POSITIVE);
        android.util.TypedValue theme=new android.util.TypedValue();
        boolean light=!warning.getContext().getTheme().resolveAttribute(android.R.attr.isLightTheme,theme,true)||theme.data!=0;
        // Existing calendar red hue, AlbumOne action green hue, matched saturation.
        // Green needs lower lightness on a light native dialog for readable text.
        stop.setTextColor(light?0xffc32735:0xffe67f89);
        go.setTextColor(light?0xff1a7f5e:0xff7fe6c3);
        stop.setFocusableInTouchMode(true);
        stop.requestFocus();
        stop.post(stop::requestFocus);
        warning.setOnKeyListener((dialog,key,event)->{
            if((key==android.view.KeyEvent.KEYCODE_ENTER||key==android.view.KeyEvent.KEYCODE_NUMPAD_ENTER)&&!go.hasFocus()){
                if(event.getAction()==android.view.KeyEvent.ACTION_UP)warning.dismiss();
                return true;
            }
            return false;
        });
    }
    private void pickDebugArchive(){
        if(busy||!diagnosticsEnabled())return;
        Intent intent=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*").putExtra(Intent.EXTRA_LOCAL_ONLY,true);
        try{startActivityForResult(intent,PICK_DEBUG);}
        catch(ActivityNotFoundException e){message("No system file picker is available.");}
    }
    private void confirmDelete(Set<LogArchive.Entry> requested) {
        if (busy || requested.isEmpty()) return;
        List<LogArchive.Entry> remove = new ArrayList<>(requested);
        new AlertDialog.Builder(this).setTitle("Delete " + remove.size() + " stored logs?")
            .setMessage("Only the app’s copies are removed. Existing downloads, shared copies and earlier Android backups are not erased.")
            .setNegativeButton("Cancel",null).setPositiveButton("Delete",(d,w) -> run(() -> {
                store.delete(remove); return store.entries();
            }, value -> {
                entries=value;
                if(directBackupDetail)dismissSheet();
                detail=null;selecting=false;this.checked.clear();render();drawSheet();
            })).show();
    }
    private void chooseImportDay(LocalDate first,LocalDate last) {
        if(busy)return;
        LocalDate now=today();
        if(first.isAfter(now)){message("Choose today or an earlier work date.");return;}
        if(first.equals(last)){importDate=first;startImport();return;}
        LocalDate end=last.isAfter(now)?now:last;
        LocalDate initial=selected.isBefore(first)||selected.isAfter(end)?end:selected;
        DatePickerDialog calendar=new DatePickerDialog(this,(picker,y,m,d)->{
            importDate=LocalDate.of(y,m+1,d);startImport();
        },initial.getYear(),initial.getMonthValue()-1,initial.getDayOfMonth());
        ZoneId zone=ZoneId.systemDefault();
        calendar.getDatePicker().setMinDate(first.atStartOfDay(zone).toInstant().toEpochMilli());
        calendar.getDatePicker().setMaxDate(end.atTime(23,59,59).atZone(zone).toInstant().toEpochMilli());
        calendar.setTitle("Choose the work date for this backup");
        calendar.show();
        if(calendar.getWindow()!=null)calendar.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }
    private void startImport() {
        // An explicit manual import always opens the picker for a fresh URI.
        incoming=null;importDescription="";
        new AlertDialog.Builder(this).setTitle("Store CIS logs")
            .setMessage("For a fresh backup, open CIS Driver, share its log ZIP, and choose CIS Logs.\nAndroid does not let this app read CIS’s private files directly.\nTo archive a ZIP already saved on your phone, choose it below.")
            .setPositiveButton("Choose saved ZIP",(d,w)->pickZip())
            .setNegativeButton("Close",(d,w)->clearManualImport()).setOnCancelListener(d->clearManualImport()).show();
    }
    private void clearManualImport(){incoming=null;importDate=null;importDescription="";}
    private void pickZip() {
        if(busy)return;
        // Some Downloads providers classify ZIPs as application/octet-stream.
        // Let the user choose a local document; the archive validates its ZIP structure before saving.
        Intent intent=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*").putExtra(Intent.EXTRA_LOCAL_ONLY,true);
        try {startActivityForResult(intent,PICK);}
        catch(ActivityNotFoundException e){clearManualImport();message("No system file picker is available.");}
    }
    private void confirmImport() {
        if(busy || incoming==null)return;
        final Uri zip=incoming;
        final LocalDate day=importDate==null?selected:importDate;
        if(day.isAfter(today())){message("Choose today or an earlier work date.");return;}
        LinearLayout fields=column();fields.setPadding(dp(20),0,dp(20),0);
        EditText description=descriptionField(importDescription);
        fields.addView(description);
        fields.setFocusableInTouchMode(true);fields.requestFocus();
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("Store logs for "+ordinal(day))
            .setMessage(day.isBefore(today())?"This backup will be labelled [BACKDATED]. Store only records you are authorised to keep. The two report endpoint labels may identify customers.":"Work-date evidence is stored privately. Store only records you are authorised to keep. The two report endpoint labels may identify customers.")
            .setView(fields)
            .setPositiveButton("Store",null)
            .setNeutralButton("Change work date",null)
            .setNegativeButton("Cancel",(d,w)->clearManualImport()).create();
        Runnable keepDraft=()->importDescription=description.getText().toString();
        dialog.setOnCancelListener(d->clearManualImport());
        dialog.setOnShowListener(d->{
            dialog.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener(v->{
                keepDraft.run();dialog.dismiss();changeIncomingDate(day);
            });
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v->{
                keepDraft.run();
                if(importDescription.trim().isEmpty()){description.setError("Enter a description");description.requestFocus();return;}
                dialog.dismiss();saveBackup(zip,day,null,importDescription);
            });
        });
        dialog.show();
        if(dialog.getWindow()!=null)dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }

    private void changeIncomingDate(LocalDate day) {
        DatePickerDialog picker=new DatePickerDialog(this,(v,y,m,d)->{
            importDate=LocalDate.of(y,m+1,d);confirmImport();
        },day.getYear(),day.getMonthValue()-1,day.getDayOfMonth());
        picker.getDatePicker().setMaxDate(today().atTime(23,59,59).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli());
        picker.setOnCancelListener(d->confirmImport());
        picker.show();
        if(picker.getWindow()!=null)picker.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }
    private final class AutomaticImport {
        final Uri zip;
        final LocalDate day;
        final boolean needsOdometer=AndroidVaultManager.safePreferences(LogsActivity.this).getBoolean("odometer",true);
        final LinearLayout body=column();
        final AlertDialog dialog;
        Button next;
        LogArchive.Entry saved;
        String reading;
        boolean accurateTimes,writingReading;

        AutomaticImport(Uri zip,LocalDate day){
            this.zip=zip;this.day=day;
            int inset=dp(20);
            body.setPadding(inset,inset,inset,inset);
            dialog=new AlertDialog.Builder(LogsActivity.this).setTitle("Importing file…").setView(body)
                .setPositiveButton("Next",null).setCancelable(false).create();
        }

        void begin(){
            showProgress("Importing file…");
            dialog.show();
            if(dialog.getWindow()!=null)dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            next=dialog.getButton(DialogInterface.BUTTON_POSITIVE);
            next.setVisibility(View.GONE);
            if(needsOdometer)body.postDelayed(()->{
                if(!isDestroyed() && dialog.isShowing() && reading==null && !askingDriver)askReading();
            },2000);
            saveSource(null);
        }

        void showProgress(String title){
            dialog.setTitle(title);
            body.removeAllViews();
            ProgressBar spinner=new ProgressBar(LogsActivity.this);
            LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(dp(38),dp(38));
            params.gravity=Gravity.CENTER_HORIZONTAL;
            body.addView(spinner,params);
            if(next!=null)next.setVisibility(View.GONE);
        }

        void showImportKeyboard(EditText field){
            Window window=dialog.getWindow();
            if(window==null)return;
            window.clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM |
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE |
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
            field.requestFocus();
            field.post(()->{
                if(!dialog.isShowing() || !field.hasFocus())return;
                android.view.inputmethod.InputMethodManager keyboard=
                    (android.view.inputmethod.InputMethodManager)getSystemService(INPUT_METHOD_SERVICE);
                keyboard.restartInput(field);
                keyboard.showSoftInput(field,android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
                if(android.os.Build.VERSION.SDK_INT>=30 && field.getWindowInsetsController()!=null)
                    field.getWindowInsetsController().show(WindowInsets.Type.ime());
            });
        }

        void askReading(){
            dialog.setTitle("Odometer");
            body.removeAllViews();
            EditText field=new EditText(LogsActivity.this);
            field.setSingleLine(true);field.setSaveEnabled(false);field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            field.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
            field.setHint("Enter whole kilometres");
            body.addView(field,new LinearLayout.LayoutParams(-1,-2));
            showImportKeyboard(field);
            next.setVisibility(View.VISIBLE);
            next.setOnClickListener(v->{
                String candidate=field.getText().toString().trim();
                if(!candidate.matches("[0-9]{1,9}")){field.setError("Enter the reading in whole kilometres.");return;}
                reading=candidate;
                ((android.view.inputmethod.InputMethodManager)getSystemService(INPUT_METHOD_SERVICE))
                    .hideSoftInputFromWindow(field.getWindowToken(),0);
                showProgress("Importing file…");
                finishWhenReady();
            });
        }

        boolean askingDriver;
        void askMissingDriver(){
            askingDriver=true;
            dialog.setTitle("Driver number");
            body.removeAllViews();
            EditText field=new EditText(LogsActivity.this);
            field.setSingleLine(true);field.setSaveEnabled(false);field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            field.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
            field.setHint("Driver number");
            body.addView(field,new LinearLayout.LayoutParams(-1,-2));
            showImportKeyboard(field);
            next.setVisibility(View.VISIBLE);
            next.setOnClickListener(v->{
                String driver=field.getText().toString().trim();
                if(!LogArchive.validDriver(driver)){field.setError("Enter 1–8 digits.");return;}
                askingDriver=false;
                showProgress("Importing file…");
                saveSource(driver);
                if(needsOdometer && reading==null)askReading();
            });
        }

        void saveSource(String fallback){
            if(busy)return;sourceImportInFlight=true;
            run(()->{
                try(InputStream in=getContentResolver().openInputStream(zip)){
                    if(in==null)throw new IOException("Cannot read ZIP");
                    LogArchive.Entry entry=store.storeDescribed(fallback,day,LocalDateTime.now(),
                        displayName(zip),in,DailyReportBackup.description(day));
                    boolean parsed;
                    try{StoredTimes.details(store,entry);parsed=true;}
                    catch(Exception ex){parsed=false;}
                    final boolean hasTimes=parsed;
                    return ()->{saved=entry;accurateTimes=hasTimes;};
                }catch(LogArchive.MissingDriverException e){return null;}
            },(Runnable result)->{
                sourceImportInFlight=false;
                if(result==null){askMissingDriver();return;}
                result.run();
                incoming=null; // The encrypted source is now committed; never replay it after recreation.
                finishWhenReady();
            },failure->{
                sourceImportInFlight=false;dialog.dismiss();incoming=null;importDate=null;
                message("Could not import this ZIP. Nothing was added.");
            },unused->{});
        }

        void finishWhenReady(){
            if(saved==null || (needsOdometer && reading==null) || writingReading)return;
            if(!needsOdometer){finishImport();return;}
            writingReading=true;
            run(()->{StoredTimes.saveOdometer(store,saved,reading);return true;},unused->finishImport(),failure->{
                writingReading=false;askReading();
                message("The ZIP was saved, but the odometer could not be saved. Try again.");
            },unused->{});
        }

        void finishImport(){
            dialog.dismiss();
            incoming=null;importDate=null;importDescription="";
            selected=day;preferredDay=day.getDayOfMonth();month=YearMonth.from(day);zoom=Zoom.DAYS;archive=false;
            refresh(()->{});
            message(accurateTimes?"Log imported.":"ZIP saved; shift times could not be read.");
        }
    }

    private static final class ManualImportResult {
        final LogArchive.Entry entry;final boolean remembered;
        ManualImportResult(LogArchive.Entry e,boolean remembered){this.entry=e;this.remembered=remembered;}
    }
    private void saveBackup(Uri zip,LocalDate day,String manual,String description) {
        if(busy)return;sourceImportInFlight=true;
        run(()->{
            String originalName=displayName(zip);
            try(InputStream in=getContentResolver().openInputStream(zip)){
                if(in==null)throw new IOException("Cannot read ZIP");
                LogArchive.Entry saved=store.storeDescribed(manual,day,LocalDateTime.now(),originalName,in,description);
                try{StoredTimes.details(store,saved);}catch(Exception ignored){/* Keep the scoped ZIP for diagnostics. */}
                boolean remembered=true;
                try {
                    // An unreadable private preference must never be replaced by an import.
                    AndroidVaultManager.readPrivatePreference(this,"driver");
                    AndroidVaultManager.writePrivatePreference(this,"driver",saved.driver);
                }catch(IOException unavailable){remembered=false;}
                return new ManualImportResult(saved,remembered);
            }catch(LogArchive.MissingDriverException e){return null;}
        },result->{
            sourceImportInFlight=false;
            if(result==null){askDriver(zip,day,description);return;}
            incoming=null;importDate=null;importDescription="";selected=day;preferredDay=day.getDayOfMonth();month=YearMonth.from(day);
            refresh(()->{if(sheetBody!=null)drawSheet();});
            message("Stored locally for driver "+result.entry.driver+"."+(result.remembered?"":" Driver preference could not be saved."));
        },failure->{sourceImportInFlight=false;message("The import could not finish. Check the archive before trying again.");},ignored->{});
    }
    private void askDriver(Uri zip,LocalDate day,String description) {
        EditText number=new EditText(this);
        number.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);number.setHint("Driver number");
        number.setSaveEnabled(false);number.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        io.execute(()->{
            String value=null;try{value=AndroidVaultManager.readPrivatePreference(this,"driver");}catch(IOException unavailable){}
            final String remembered=value;
            runOnUiThread(()->{if(!isDestroyed()&&number.isAttachedToWindow()&&number.getText().length()==0)number.setText(remembered==null?"":remembered);});
        });
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("Driver number not found")
            .setMessage("This ZIP did not identify a driver. Confirm the driver number to store it.").setView(number)
            .setNegativeButton("Cancel",null).setPositiveButton("Store",null).create();
        dialog.setOnShowListener(v->dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(b->{
            String value=number.getText().toString().trim();
            if(!LogArchive.validDriver(value)){number.setError("Enter 1–8 digits");return;}
            dialog.dismiss();saveBackup(zip,day,value,description);
        }));
        dialog.show();
        if(dialog.getWindow()!=null)dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }
    private String displayName(Uri zip) {
        try(android.database.Cursor c=getContentResolver().query(zip,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)){
            if(c!=null && c.moveToFirst())return c.getString(0);
        }catch(RuntimeException ignored){}
        return null;
    }

    private void exportFor(LogArchive.Scope scope, LocalDate date, List<LogArchive.Entry> candidates) {
        if(scope==LogArchive.Scope.ALL && !diagnosticsEnabled())return;
        if(busy || pendingExport!=null){message("Please wait for the current operation to finish.");return;}
        if (candidates.isEmpty()) {
            if(scope==LogArchive.Scope.ALL&&!markedDates.isEmpty()){stage(scope,date,candidates,null);return;}
            message("No logs are stored for this selection."); return;
        }
        Set<String> drivers = new TreeSet<>();
        for (LogArchive.Entry e : candidates) drivers.add(e.driver);
        if (drivers.size()==1) { stage(scope,date,candidates,drivers.iterator().next()); return; }
        if (scope.includesAllDrivers()) {
            run(()->{try{return AndroidVaultManager.readPrivatePreference(this,"driver");}catch(IOException unavailable){return null;}},driver->{
                boolean useHint=driver!=null&&(scope==LogArchive.Scope.ALL?LogArchive.validDriver(driver):drivers.contains(driver));
                stage(scope,date,candidates,useHint?driver:drivers.iterator().next());
            });
            return;
        }
        String[] options=drivers.toArray(new String[0]);
        AlertDialog chooser=new AlertDialog.Builder(this).setTitle("Select driver for export").setItems(options,(d,w) -> {
            List<LogArchive.Entry> filtered=new ArrayList<>();
            for (LogArchive.Entry e:candidates) if (e.driver.equals(options[w])) filtered.add(e);
            stage(scope,date,filtered,options[w]);
        }).setNegativeButton("Cancel",null).create();
        chooser.show();
        if(chooser.getWindow()!=null)chooser.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }

    private void showExportProgress(String status) {
        FrameLayout overlay=new FrameLayout(this);
        overlay.setBackgroundColor(0x66000000);
        overlay.setOnTouchListener((v,event)->true);
        LinearLayout card=column();
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        int cardInset=rem(1.25f);
        card.setPaddingRelative(cardInset,cardInset,cardInset,cardInset);
        card.setBackground(rounded(SURFACE,16));
        int cardWidth=Math.min(dp(300),canvasWidth()-2*screenGutter());
        int spinnerBase=rem(3.8f);
        int availableHeight=frame!=null && frame.getHeight()>0
            ? frame.getHeight() : getResources().getDisplayMetrics().heightPixels;
        int spinnerBox=Math.max(1,Math.min(Math.round(spinnerBase*3.8f),
            Math.min(cardWidth-2*cardInset,availableHeight-2*cardInset-rem(4f))));
        card.addView(new ExportSpinner(this,PURPLE),new LinearLayout.LayoutParams(spinnerBox,spinnerBox));
        TextView title=label(status,16,true);
        title.setGravity(Gravity.CENTER);
        title.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        LinearLayout.LayoutParams titleParams=new LinearLayout.LayoutParams(-1,-2);
        titleParams.topMargin=rem(.75f);
        card.addView(title,titleParams);
        overlay.addView(card,new FrameLayout.LayoutParams(cardWidth,-2,Gravity.CENTER));
        Dialog progress=new Dialog(this);
        progress.requestWindowFeature(Window.FEATURE_NO_TITLE);
        progress.setCancelable(false);
        progress.setCanceledOnTouchOutside(false);
        progress.setContentView(overlay);
        Window window=progress.getWindow();
        if(window!=null){
            window.setBackgroundDrawableResource(android.R.color.transparent);
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.getDecorView().setPadding(0,0,0,0);
        }
        exportProgress=progress;
        progress.show();
        if(progress.getWindow()!=null)progress.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        if(window!=null)window.setLayout(-1,-1);
    }

    private void hideExportProgress() {
        if(exportProgress==null)return;
        exportProgress.dismiss();exportProgress=null;
    }

    private static String preparingExport(LogArchive.Scope scope, LocalDate date) {
        switch(scope){
        case MONTHLY: return "Preparing " + date.format(DateTimeFormatter.ofPattern("uuMM",Locale.ROOT)) + " export…";
        case YEARLY: return "Preparing " + date.format(DateTimeFormatter.ofPattern("uuuu",Locale.ROOT)) + " year export…";
        case ALL: return "Preparing full diagnostic export…";
        case DAY_BUNDLE: return "Preparing daily export…";
        default: return "Preparing backup export…";
        }
    }

    private void stage(LogArchive.Scope scope, LocalDate date, List<LogArchive.Entry> candidates, String driver) {
        if(busy || pendingExport!=null){message("Please wait for the current operation to finish.");return;}
        showExportProgress(preparingExport(scope,date));
        LocalDateTime stamp=scope.isSingleZip() ? candidates.get(0).captured : LocalDateTime.now();
        String name=scope==LogArchive.Scope.ALL&&candidates.isEmpty()
            ?"cisLogs-calendar-marks-"+date.format(DateTimeFormatter.BASIC_ISO_DATE)+"-"+LogArchive.FILE_TIME.format(stamp)+".tar.gz"
            :LogArchive.filename(driver,date,scope,stamp);
        run(() -> {
            if(scope==LogArchive.Scope.ALL && !diagnosticsEnabled())throw new IOException("Full export requires Debug Mode");
            return store.prepareExport(candidates,scope);
        }, token -> {
            hideExportProgress();
            pendingExport=token;
            Intent intent=new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(scope.isSingleZip() ? "application/zip" : "application/gzip")
                .putExtra(Intent.EXTRA_TITLE,name).putExtra(Intent.EXTRA_LOCAL_ONLY,true);
            try { startActivityForResult(intent,SAVE); }
            catch (ActivityNotFoundException e) {pendingExport=null;run(()->{store.discardPrepared(token);return true;},ignored->message("No system file picker is available."));}
        }, failure->{
            hideExportProgress();
            if(failure instanceof PortableDebugRecord.UnsupportedDescription)message("Portable export supports automatic date descriptions, the date-specific issue label, or empty descriptions only. Your existing descriptions are unchanged. No file was saved.");
            else message(scope==LogArchive.Scope.ALL?"Could not prepare the portable archive. No file was saved. Check annotations, source evidence and available storage.":"Could not prepare the export. No file was saved. Check the log format and available storage.");
        },store::discardPrepared);
    }

    @Override protected void onActivityResult(int request,int status,Intent data) {
        super.onActivityResult(request,status,data);
        Uri uri=data==null ? null : data.getData();
        if(request==SETUP){
            setupInProgress=false;
            if(status==RESULT_OK)openProtectedArchive();else finish();
            return;
        }
        if(request!=PICK&&request!=PICK_DEBUG&&request!=SAVE)return;
        pickerResult.defer(request,status,uri);
        dispatchPickerResult();
    }

    private void confirmDebugImport(Uri uri){
        if(debugConsentDialog!=null||isDestroyed())return;
        AlertDialog dialog=new AlertDialog.Builder(this)
            .setTitle("Restore legacy descriptions?")
            .setMessage("Supported date descriptions and the date-specific issue label are always restored. Older archives may also include other user-entered descriptions with personal information. Restore those only if you wrote them or are authorised to keep them. They will be encrypted on this phone; optional encrypted Android backup may include them. Regular exports exclude descriptions. Portable Debug export refuses unsupported custom descriptions until you edit them to a supported value. Unsafe annotations are omitted.")
            .setPositiveButton("Restore descriptions",(d,w)->importDebug(uri,true))
            .setNegativeButton("Exclude custom",(d,w)->importDebug(uri,false))
            .setNeutralButton("Stop",(d,w)->{})
            .create();
        debugConsentDialog=dialog;
        dialog.setOnDismissListener(d->{if(debugConsentDialog==dialog)debugConsentDialog=null;});
        dialog.setOnShowListener(d->{dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);dialog.getButton(AlertDialog.BUTTON_NEGATIVE).requestFocus();});
        dialog.show();
    }
    private void importDebug(Uri uri,boolean restoreCustom){
        if(isDestroyed()||busy)return;
        showExportProgress("Importing debug archive…");
        debugImportInFlight=true;
        run(()->{
            try(InputStream in=getContentResolver().openInputStream(uri)){
                if(in==null)throw new IOException("Missing diagnostic archive");
                return store.importDebugArchive(in,restoreCustom);
            }
        },result->{
            debugImportInFlight=false;
            hideExportProgress();message("Imported "+result.imported+" backups; "+result.duplicates+" already stored."+
                (result.enriched>0?" Restored descriptions on "+result.enriched+" existing backups.":"")+
                (result.omittedAnnotations>0?" Unsupported legacy annotations omitted from "+result.omittedAnnotations+" submitted backups.":"")+
                (result.marksAdded>0?" Added "+result.marksAdded+" calendar marks.":""));
            refresh(()->{});
        },failure->{
            debugImportInFlight=false;
            hideExportProgress();message(failure instanceof PortableDebugRecord.UnsupportedDescription?"Portable import contains an unsupported description. No records were added.":"Could not import the debug archive. Existing backups were not overwritten.");
            refresh(()->{});
        },unused->{});
    }

    /** Activity results can arrive before the asynchronous cold archive has opened. */
    private boolean dispatchPickerResult(){
        PickerResumeState.Result<Uri> queued=pickerResult.take(store!=null&&archiveLoaded&&!isDestroyed(),busy);
        if(queued==null)return false;
        int request=queued.request,status=queued.status;Uri uri=queued.value;
        if (request==PICK) {
            if(status!=RESULT_OK||uri==null||!"content".equals(uri.getScheme())){
                clearManualImport();return true;
            }
            if(!CisShareSource.acceptsLocalDocument(uri.getScheme(),uri.getAuthority())){
                clearManualImport();message("Select a ZIP in on-device Downloads or internal storage.");return true;
            }
            incoming=uri; importDescription="";confirmImport();
        } else if(request==PICK_DEBUG){
            if(!diagnosticsEnabled()||status!=RESULT_OK||uri==null||!"content".equals(uri.getScheme()))return true;
            if(!(DOWNLOADS.equals(uri.getAuthority())||STORAGE.equals(uri.getAuthority()))){message("Select a diagnostic archive in on-device Downloads or internal storage.");return true;}
            confirmDebugImport(uri);
        } else if (request==SAVE) {
            String staged=pendingExport; pendingExport=null;
            if(staged==null){if(status==RESULT_OK)message("Export interrupted. Please prepare the export again.");return true;}
            if(status!=RESULT_OK||uri==null){run(()->{store.discardPrepared(staged);return true;},ignored->{});return true;}
            if (!"content".equals(uri.getScheme()) || !(DOWNLOADS.equals(uri.getAuthority()) || STORAGE.equals(uri.getAuthority()))) {
                run(()->{store.discardPrepared(staged);return true;},ignored->message("Select on-device Downloads or internal storage. No logs were written."));return true;
            }
            showExportProgress("Saving export…");
            saveInFlight=true;
            run(() -> {
                try (InputStream in=store.openPrepared(staged); OutputStream out=getContentResolver().openOutputStream(uri,"wt")) {
                    if (out==null) throw new IOException("Destination cannot be opened");
                    byte[] buffer=new byte[32768];
                    for (int n;(n=in.read(buffer))!=-1;) out.write(buffer,0,n);
                } catch(IOException e) { throw new IOException("Save failed; destination may be incomplete",e); }
                finally { store.discardPrepared(staged); }
                return true;
            }, done -> {
                saveInFlight=false;
                hideExportProgress();message("Saved to this device.");
            }, failure->{
                saveInFlight=false;
                hideExportProgress();message("Save failed. Delete any incomplete file at the destination.");
            },done->{});
        }
        return true;
    }
    private static final class ArchiveView {
        final List<LogArchive.Entry> entries;final Set<LocalDate> marks;
        ArchiveView(List<LogArchive.Entry> entries,Set<LocalDate> marks){this.entries=entries;this.marks=marks;}
    }
    private void refresh(Runnable after) {
        if(store==null)return;
        run(()->new ArchiveView(store.entries(),store.markedDates()),value->{entries=value.entries;markedDates=value.marks;render();after.run();},failure->{
            if(!archiveLoaded)showArchiveUnavailable();
            else message("The archive could not be refreshed. No records were reset.");
        },unused->{});
    }
    private void showArchiveUnavailable(){
        LinearLayout page=column();page.addView(label("The protected archive could not be opened. No records were reset.",16,false));
        page.addView(button("Retry",()->openProtectedArchive()));page.addView(button("Close",this::finish));setContentView(page);
    }
    private <T> void run(Callable<T> task, Consumer<T> success) {
        run(task,success,e->{
            if(e instanceof java.util.zip.ZipException)message("Not a readable ZIP. Nothing was stored.");
            else message("The log operation could not finish. Check the file or available storage and try again.");
            // Do not decrypt or retry synchronously from the UI failure path.
        },unused->{});
    }

    private <T> void run(Callable<T> task,Consumer<T> success,Consumer<Exception> failure,Consumer<T> discard) {
        if(busy)return;
        busy=true;
        io.execute(()->{
            try {
                T result=task.call();
                runOnUiThread(()->{
                    busy=false;
                    if(isDestroyed()){new Thread(()->{try{discard.accept(result);}catch(RuntimeException ignored){}},"discard-cancelled-operation").start();return;}
                    try{success.accept(result);}catch(RuntimeException callbackFailure){if(!archiveLoaded)showArchiveUnavailable();else message("The operation completed, but the archive display could not be refreshed. Reopen CIS Logs.");}
                    dispatchPickerResult();
                });
            } catch(Exception e) {
                runOnUiThread(()->{
                    busy=false;
                    if(!isDestroyed()){try{failure.accept(e);}catch(RuntimeException callbackFailure){message("The archive operation could not finish. Reopen CIS Logs.");}dispatchPickerResult();}
                });
            }
        });
    }
}
