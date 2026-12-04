package com.prismraw.camera;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.CameraCharacteristics;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.util.*;
import android.view.*;
import android.widget.*;
import java.util.*;

/** UI owns controls and presentation only. Sensor buffers never enter this class. */
public final class MainActivity extends Activity implements CameraEngine.Listener {
    private static final int BG=Ui.DARK,PANEL=Ui.SURFACE,TEXT=Ui.FOREGROUND,MUTED=Ui.DIM,ACCENT=0xffe16d63;
    private final InstantExposurePreview instantExposure=new InstantExposurePreview();
    private final InstantPreview.Stats previewLookStats=new InstantPreview.Stats();
    private android.view.OrientationEventListener deviceOrientation;private int deviceDegrees;private CameraEngine engine;private CameraEngine.Lens lens;private TextureView preview;private GridViewfinder grid;
    private TextView status,observed,resolution,parameterTitle,parameterValue,hint;private Button shutter,isoButton,timeButton,focusButton,wbButton,evButton,autoButton;
    private LinearLayout lensRow,parameterTray,controlDrawer;private Button drawerToggle;private float touchX,touchY;private SeekBar slider;private boolean resumed,manual,manualFocus,whiteLocked,updating;private String parameter="EV";
    private boolean singlePreviewTouch;
    private PointF previewClick;
    private int focusTapVersion;
    private int currentIso=100,requestedIso=100;private long currentTime=10000000,requestedTime=10000000;private float currentFocus;private int evIndex;
    private static final String[] MODE_LABELS={"原色","胶片","G 黑白","JSR-SF","","","一瞬 · 日光","一瞬 · 低光","二瞬 · 云端","JTL"};
    private static final String[] MODE_DETAILS={"原始 DNG","光谱胶片","绿色采样","JSR-SF","","","徕卡一瞬日光","徕卡一瞬低光","二瞬打包 DNG","JTL 本地显影"};
    private final BroadcastReceiver hdrFinished=new BroadcastReceiver(){
        @Override public void onReceive(Context context,Intent intent){refreshThumbnail();showRenderError();}
    };
    private void showRenderError(){
        SharedPreferences prefs=getSharedPreferences("renderStatus",0);
        String error=prefs.getString("error",null);
        if(error!=null){prefs.edit().remove("error").apply();Toast.makeText(this,error,Toast.LENGTH_LONG).show();}
    }
    private Button rawKey,styleKey;
    private ImageView thumbnail;
    private CancellationSignal thumbnailRequest;
    private final java.util.concurrent.ExecutorService thumbnailWorker=java.util.concurrent.Executors.newSingleThreadExecutor();
    private View gridKey;
    private static final int SINGLE_DNG=0;
    private static final int JSR_SF=3;
    private int captureMode=SINGLE_DNG,pendingMode,filmStock,pendingStock;private String pendingJtlProfile="vivid";
    private final InstantPerformance instantPerf=new InstantPerformance();private boolean instantProcessing;
    private double[] previewAudit;private int previewAuditCount;private long lastPreviewAudit;
    private boolean cameraReady;private Size previewSize;private int selectedIndex;
    private int dp(float value){return Math.round(value*getResources().getDisplayMetrics().density);}
    private final Handler instantMain=new Handler(Looper.getMainLooper());
    private long instantShutterAt;private String instantOriginal="";
    private String lastInstantResult="",lastCloudResult="";private boolean cloudWasProcessing;
    private final Runnable instantPoll=new Runnable(){public void run(){
        if(!resumed)return;
        String result=InstantService.prefs(MainActivity.this).getString("result","");
        if(!result.isEmpty()&&!result.equals(lastInstantResult)){lastInstantResult=result;if(InstantPreview.factory(preview))instantExposure.tableChanged();instantExposure.result(MainActivity.this,preview,Uri.parse(result));refreshThumbnail(Uri.parse(result));}
        String cloud=CloudService.prefs(MainActivity.this).getString("result","");
        if(!cloud.isEmpty()&&!cloud.equals(lastCloudResult)){lastCloudResult=cloud;refreshThumbnail(Uri.parse(cloud));}
        boolean wasInstant=instantProcessing;instantProcessing=InstantService.busy(MainActivity.this);
        boolean cloudBusy=CloudService.busy(MainActivity.this);
        if(instantProcessing||wasInstant)status.setText(InstantService.prefs(MainActivity.this).getString("message","一瞬处理中"));
        else if(cloudBusy||cloudWasProcessing)status.setText(CloudService.prefs(MainActivity.this).getString("message","二瞬处理中"));
        instantExposure.maybe(MainActivity.this,preview,captureMode,cameraReady);cloudWasProcessing=cloudBusy;instantMain.postDelayed(this,500);
    }};

    @Override public void onCreate(Bundle state){super.onCreate(state);
        captureMode=sessionMode(state);if(state==null){int requested=getIntent().getIntExtra("captureMode",-1);if(availableMode(requested))captureMode=requested;}
        deviceOrientation=new android.view.OrientationEventListener(this){public void onOrientationChanged(int angle){if(angle<0)return;deviceDegrees=((angle+45)/90*90)%360;if(engine!=null)engine.deviceDegrees=deviceDegrees;}};getWindow().setStatusBarColor(BG);getWindow().setNavigationBarColor(BG);getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);buildUi();}
    static int sessionMode(Bundle state){
        int mode=state==null?SINGLE_DNG:state.getInt("sessionMode",SINGLE_DNG);
        return availableMode(mode)?mode:SINGLE_DNG;
    }
    private static boolean availableMode(int mode) {
        return mode>=0&&mode<MODE_LABELS.length&&mode!=4&&mode!=5;
    }
    @Override protected void onSaveInstanceState(Bundle state){super.onSaveInstanceState(state);state.putInt("sessionMode",captureMode);}
    private TextView text(String value,int size,int color){TextView v=new TextView(this);v.setText(value);v.setTextColor(color);v.setTextSize(size);v.setGravity(Gravity.CENTER_VERTICAL);v.setFontFeatureSettings("tnum");return v;}
    private GradientDrawable shape(int fill,int radius){GradientDrawable s=new GradientDrawable();s.setColor(fill);s.setCornerRadius(dp(radius));return s;}
    private Button button(String label,View.OnClickListener action){Button b=Ui.button(this,label,false,true,action);b.setTextSize(13);b.setPadding(dp(8),0,dp(8),0);return b;}
    private LinearLayout row(){LinearLayout r=new LinearLayout(this);r.setGravity(Gravity.CENTER_VERTICAL);return r;}
    private void addEqual(LinearLayout r,View v,int height){LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(0,dp(height),1);p.setMargins(dp(3),0,dp(3),0);r.addView(v,p);}
    private void buildUi(){
        Ui.window(this,true);LinearLayout root=Ui.column(this);root.setBackgroundColor(BG);Ui.insets(this,root,0);SupportPanel.content(this,root,true);
        LinearLayout top=row();
        top.setPadding(dp(12),0,dp(12),0);
        rawKey=button("单帧 DNG  ▾",v->showCaptureMenu());
        rawKey.setTag("raw_menu");
        rawKey.setBackground(Ui.ripple(this,PANEL,24));
        top.addView(rawKey,new LinearLayout.LayoutParams(-2,dp(48)));
        TextView title=Ui.overline(this,"JCAM",MUTED);
        title.setGravity(Gravity.CENTER);
        top.addView(title,new LinearLayout.LayoutParams(0,-1,1));
        gridKey=Ui.iconButton(this,"grid","构图线",true,v->grid.toggle());
        top.addView(gridKey,new LinearLayout.LayoutParams(dp(48),dp(48)));
        LinearLayout.LayoutParams settingsSize=new LinearLayout.LayoutParams(dp(48),dp(48));
        settingsSize.leftMargin=dp(8);
        top.addView(Ui.iconButton(this,"settings","拍摄设置",true,v->showSettings()),settingsSize);
        root.addView(top,new LinearLayout.LayoutParams(-1,dp(58)));
        FrameLayout finder=new FrameLayout(this);
        finder.setBackground(shape(Color.BLACK,14));finder.setClipToOutline(true);
        preview=new TextureView(this);finder.addView(preview,new FrameLayout.LayoutParams(-1,-1));
        grid=new GridViewfinder(this);finder.addView(grid,new FrameLayout.LayoutParams(-1,-1));
        root.addView(finder,new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout readings=row();readings.setPadding(dp(10),0,dp(10),0);
        readings.setBackground(shape(0xad171816,12));
        resolution=text("正在连接相机",11,TEXT);readings.addView(resolution);
        observed=text("",11,TEXT);observed.setPadding(dp(12),0,0,0);readings.addView(observed);
        FrameLayout.LayoutParams readingsSize=new FrameLayout.LayoutParams(-2,dp(26),Gravity.TOP|Gravity.START);
        readingsSize.setMargins(dp(12),dp(10),dp(10),0);finder.addView(readings,readingsSize);
        preview.setSurfaceTextureListener(new TextureView.SurfaceTextureListener(){public void onSurfaceTextureAvailable(SurfaceTexture t,int w,int h){startCamera();}public void onSurfaceTextureSizeChanged(SurfaceTexture t,int w,int h){transformPreview();}public boolean onSurfaceTextureDestroyed(SurfaceTexture t){if(engine!=null)engine.close();cameraReady=false;return true;}public void onSurfaceTextureUpdated(SurfaceTexture t){instantPerf.frame(instantProcessing);previewLookStats.frame();if(previewAudit!=null){long now=System.nanoTime();if(lastPreviewAudit!=0&&previewAuditCount<previewAudit.length)previewAudit[previewAuditCount++]=(now-lastPreviewAudit)/1e6;lastPreviewAudit=now;}}});
        preview.setOnTouchListener(this::touchPreview);
        preview.setOnClickListener(v->{
            PointF point=previewClick;
            if(point==null)focusPreview(grid.imageBounds.centerX(),grid.imageBounds.centerY());
            else focusPreview(point.x,point.y);
        });
        preview.setContentDescription("取景，轻点对焦。上下滑动控制栏，左右滑动切换镜头。");
        LinearLayout strip=row();strip.setGravity(Gravity.CENTER);strip.setPadding(dp(12),dp(4),dp(12),dp(4));
        HorizontalScrollView lensScroll=new HorizontalScrollView(this);
        lensScroll.setHorizontalScrollBarEnabled(false);lensRow=row();lensRow.setBackground(shape(0xff20211f,26));
        lensScroll.addView(lensRow);strip.addView(lensScroll);root.addView(strip,new LinearLayout.LayoutParams(-1,dp(56)));
        controlDrawer=Ui.column(this);controlDrawer.setPadding(dp(8),dp(4),dp(8),dp(4));
        controlDrawer.setVisibility(View.GONE);controlDrawer.setBackground(shape(0xf51e1f1c,16));
        FrameLayout.LayoutParams drawerSize=new FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM);
        drawerSize.setMargins(dp(8),0,dp(8),dp(8));finder.addView(controlDrawer,drawerSize);
        LinearLayout drawerHeader=row();
        drawerHeader.addView(text("拍摄参数",15,TEXT),new LinearLayout.LayoutParams(0,-2,1));
        autoButton=button("自动",v->resetAutomatic());drawerHeader.addView(autoButton);
        drawerToggle=button("收起",v->setDrawer(false));drawerHeader.addView(drawerToggle);
        drawerHeader.setPadding(dp(12),0,0,0);controlDrawer.addView(drawerHeader);
        parameterTray=Ui.column(this);parameterTray.setVisibility(View.GONE);parameterTray.setPadding(dp(22),dp(8),dp(22),0);parameterTray.setBackgroundColor(PANEL);LinearLayout caption=row();parameterTitle=text("曝光补偿",12,MUTED);caption.addView(parameterTitle,new LinearLayout.LayoutParams(0,dp(28),1));parameterValue=text("0.0 EV",18,ACCENT);caption.addView(parameterValue);parameterTray.addView(caption);slider=new SeekBar(this);slider.setMax(1000);slider.setProgressTintList(android.content.res.ColorStateList.valueOf(ACCENT));slider.setThumbTintList(android.content.res.ColorStateList.valueOf(ACCENT));parameterTray.addView(slider,new LinearLayout.LayoutParams(-1,dp(48)));controlDrawer.addView(parameterTray);
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){public void onStartTrackingTouch(SeekBar s){}public void onStopTrackingTouch(SeekBar s){}public void onProgressChanged(SeekBar s,int p,boolean user){if(user&&!updating)changeParameter(p);}});
        LinearLayout controls=row();controls.setPadding(dp(8),0,dp(8),0);
        evButton=button("EV",v->toggleParameter("EV"));isoButton=button("ISO",v->toggleParameter("ISO"));
        timeButton=button("快门",v->toggleParameter("TIME"));focusButton=button("对焦",v->toggleParameter("FOCUS"));
        wbButton=button("AWB",v->toggleWhiteBalance());
        for(Button control:new Button[]{wbButton,focusButton,timeButton,isoButton,evButton}){
            control.setBackground(Ui.ripple(this,PANEL,24));
            control.setSingleLine(true);control.setPadding(0,0,0,0);addEqual(controls,control,48);
        }
        root.addView(controls,new LinearLayout.LayoutParams(-1,dp(54)));
        LinearLayout capture=row();capture.setPadding(dp(14),dp(5),dp(14),dp(3));
        LinearLayout left=row();left.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
        FrameLayout gallery=(FrameLayout)Ui.iconButton(this,"library","照片",true,v->showGallery());
        thumbnail=new ImageView(this);thumbnail.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumbnail.setBackground(shape(Color.TRANSPARENT,12));thumbnail.setClipToOutline(true);
        thumbnail.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        gallery.addView(thumbnail,new FrameLayout.LayoutParams(-1,-1));
        gallery.setTag("nav_library");left.addView(gallery,new LinearLayout.LayoutParams(dp(56),dp(56)));
        capture.addView(left,new LinearLayout.LayoutParams(0,-2,1));
        shutter=button("",this::shutterPressed);
        GradientDrawable metal=new GradientDrawable(GradientDrawable.Orientation.TL_BR,new int[]{0xfff3eee1,0xffbab6aa,0xffe0d9ca});
        metal.setShape(GradientDrawable.OVAL);
        android.graphics.drawable.LayerDrawable release=new android.graphics.drawable.LayerDrawable(
            new android.graphics.drawable.Drawable[]{Ui.border(this,BG,0xff86847d,100),metal});
        release.setLayerInset(1,dp(5),dp(5),dp(5),dp(5));shutter.setBackground(release);
        shutter.setContentDescription("拍摄并保存原始 DNG");shutter.setEnabled(false);
        capture.addView(shutter,new LinearLayout.LayoutParams(dp(74),dp(74)));
        LinearLayout right=row();right.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
        styleKey=button("",v->CaptureStyles.show(this,captureMode,filmStock,this::chooseStyle));
        styleKey.setTag("capture_stock");styleKey.setGravity(Gravity.CENTER);styleKey.setBackground(Ui.ripple(this,PANEL,14));
        styleKey.setPadding(dp(6),0,dp(6),0);right.addView(styleKey,new LinearLayout.LayoutParams(-2,dp(54)));
        capture.addView(right,new LinearLayout.LayoutParams(0,-2,1));root.addView(capture);
        status=text("等待相机权限",11,MUTED);status.setGravity(Gravity.CENTER);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);root.addView(status,new LinearLayout.LayoutParams(-1,dp(26)));
    }
    @Override protected void onResume(){super.onResume();if(deviceOrientation!=null&&deviceOrientation.canDetectOrientation())deviceOrientation.enable();resumed=true;lastInstantResult=InstantService.prefs(this).getString("result","");lastCloudResult=CloudService.prefs(this).getString("result","");instantPerf.reset(captureMode);instantMain.post(instantPoll);HdrRenderService.listen(this,hdrFinished);showRenderError();refreshThumbnail();filmStock=Math.max(0,Math.min(FilmStocks.NAMES.length-1,getSharedPreferences("preferences",0).getInt("captureStock",0)));updateMode();grid.shown=getSharedPreferences("preferences",0).getBoolean("grid",true);grid.invalidate();gridKey.setSelected(grid.shown);gridKey.setAlpha(grid.shown?1f:.65f);if(getSharedPreferences("preferences",0).getBoolean("keepScreen",true))getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);if(checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED)requestPermissions(new String[]{Manifest.permission.CAMERA},41);else startCamera();}
    @Override protected void onPause(){instantExposure.stop();if(deviceOrientation!=null)deviceOrientation.disable();previewLookStats.stop(this);unregisterReceiver(hdrFinished);resumed=false;clearFocusMark();instantPerf.save(getApplicationContext());instantMain.removeCallbacks(instantPoll);if(thumbnailRequest!=null)thumbnailRequest.cancel();cameraReady=false;shutter.setEnabled(false);if(engine!=null)engine.close();super.onPause();}
    @Override protected void onDestroy(){thumbnailWorker.shutdownNow();if(engine!=null)engine.destroy();instantExposure.close();super.onDestroy();}
    @Override public void onRequestPermissionsResult(int request,String[] names,int[] values){super.onRequestPermissionsResult(request,names,values);if(request==41&&values.length>0&&values[0]==PackageManager.PERMISSION_GRANTED)startCamera();else{state("需要相机权限才能取景和拍摄",false);new AlertDialog.Builder(this).setTitle("允许相机权限").setMessage("允许 JCam 使用相机取景和保存原始 DNG。你也可以在照片页导入已有 DNG。").setPositiveButton("应用设置",(d,w)->startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+getPackageName())))).setNegativeButton("取消",null).show();}}
    private void startCamera(){
        if(!resumed||!preview.isAvailable()||checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED)return;
        clearFocusMark();
        try{
            if(engine==null){engine=new CameraEngine(this,this);selectedIndex=CameraCatalog.main(engine.lenses);buildLenses();}
            if(engine.lenses.isEmpty()){state("系统没有开放可用的后置 RAW 镜头",false);return;}
            selectedIndex=Math.min(selectedIndex,engine.lenses.size()-1);lens=engine.lenses.get(selectedIndex);engine.jpegMode=false;engine.instantMode=captureMode==6||captureMode==7;engine.cloudMode=captureMode==8;engine.deviceDegrees=deviceDegrees;engine.instant5000K=(captureMode==6||captureMode==7)&&getSharedPreferences("processing",0).getBoolean("instant5000K",true);engine.open(lens,preview.getSurfaceTexture());
        }catch(Exception e){state("初始化失败："+e.getMessage(),false);}
    }
    private void buildLenses(){lensRow.removeAllViews();int index=0;for(CameraEngine.Lens l:engine.lenses){final int i=index++;Button b=button(l.label(),v->{if(!resumed)return;selectedIndex=i;startCamera();});b.setContentDescription("镜头 "+l.label()+"，相机 "+l.id);LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(dp(68),dp(48));p.setMargins(0,0,dp(2),0);lensRow.addView(b,p);}}
    @Override public void state(String message,boolean ready){if(isFinishing()||isDestroyed())return;cameraReady=ready&&resumed;status.setText(message);shutter.setEnabled(cameraReady);shutter.setAlpha(cameraReady?1:.4f);slider.setEnabled(cameraReady&&!(parameter.equals("EV")&&manual));boolean lensRecoverable=message.startsWith("该镜头")||message.startsWith("相机会话失败")||message.startsWith("打开失败")||message.startsWith("预览启动失败")||message.startsWith("相机暂不可用");
        for(int i=0;i<lensRow.getChildCount();i++)lensRow.getChildAt(i).setEnabled(cameraReady||lensRecoverable);}
    @Override public void opened(CameraEngine.Lens opened,Size size,Size rawSize){if(!resumed)return;lens=opened;if((captureMode==JSR_SF&&!engine.jsrSfAvailable)||(captureMode>JSR_SF&&!lens.manual()))chooseMode(SINGLE_DNG);previewSize=size;android.util.Log.i("JCamPreview","CAMERA_STREAM "+size.getWidth()+"x"+size.getHeight());manual=false;manualFocus=false;whiteLocked=false;evIndex=0;autoButton.setText("自动");wbButton.setText("AWB");focusButton.setText("对焦");resolution.setText(String.format(Locale.US,"系统取景  ·  %.1f MP",rawSize.getWidth()*rawSize.getHeight()/1e6));
        isoButton.setEnabled(lens.manual());timeButton.setEnabled(lens.manual());focusButton.setEnabled(lens.maxDiopters()>0);wbButton.setEnabled(Boolean.TRUE.equals(lens.characteristics.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE)));
        for(int i=0;i<lensRow.getChildCount();i++){Button b=(Button)lensRow.getChildAt(i);boolean chosen=engine.lenses.get(i).id.equals(lens.id);b.setTextColor(chosen?0xffedc7a0:TEXT);b.setSelected(chosen);b.setBackground(shape(chosen?0xff393832:0x00000000,24));}
        refreshInstantWhiteBalance();selectParameter("EV");parameterTray.setVisibility(View.GONE);transformPreview();
    }
    private void transformPreview(){if(previewSize==null||preview.getWidth()==0)return;float w=preview.getWidth(),h=preview.getHeight();Integer sensor=lens.characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);boolean swapped=sensor!=null&&(sensor==90||sensor==270);float bw=swapped?previewSize.getHeight():previewSize.getWidth(),bh=swapped?previewSize.getWidth():previewSize.getHeight();float scale=w/bw;Matrix matrix=new Matrix();matrix.setScale(bw*scale/w,bh*scale/h,w/2,h/2);preview.setTransform(matrix);grid.imageBounds.set((w-bw*scale)/2,(h-bh*scale)/2,(w+bw*scale)/2,(h+bh*scale)/2);grid.invalidate();}
    private boolean touchPreview(View view,MotionEvent event) {
        switch(event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                touchX=event.getX();
                touchY=event.getY();
                singlePreviewTouch=true;
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
            case MotionEvent.ACTION_CANCEL:
                singlePreviewTouch=false;
                break;
            case MotionEvent.ACTION_UP:
                if(!singlePreviewTouch)break;
                float dx=event.getX()-touchX,dy=event.getY()-touchY;
                if(Math.abs(dy)>dp(48)&&Math.abs(dy)>Math.abs(dx))setDrawer(dy<0);
                else if(Math.abs(dx)>dp(64)&&Math.abs(dx)>Math.abs(dy))cycleLens(dx<0?1:-1);
                else if(Math.hypot(dx,dy)<dp(12)){
                    previewClick=new PointF(event.getX(),event.getY());
                    view.performClick();
                    previewClick=null;
                }
                break;
        }
        return true;
    }

    private void focusPreview(float viewX,float viewY) {
        RectF bounds=grid.imageBounds;
        if(!cameraReady||lens==null||previewSize==null||!bounds.contains(viewX,viewY))return;
        float x=(viewX-bounds.left)/bounds.width(),y=(viewY-bounds.top)/bounds.height();
        Integer sensor=lens.characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
        // TextureView applies the rear sensor rotation. Invert it for Camera2's sensor coordinates.
        float sensorX=x,sensorY=y;
        switch(sensor==null?0:sensor) {
            case 90: sensorX=y; sensorY=1-x; break;
            case 180: sensorX=1-x; sensorY=1-y; break;
            case 270: sensorX=1-y; sensorY=x; break;
        }
        final int version=++focusTapVersion;
        grid.showFocus(viewX,viewY,0xffedc7a0,0);
        if(manualFocus&&lens.supportsTapFocus()){
            manualFocus=false;
            focusButton.setText("对焦");
            if(parameter.equals("FOCUS"))selectParameter("FOCUS");
        }
        engine.focusAt(lens,sensorX,sensorY,previewSize.getWidth()/(float)previewSize.getHeight(),focused->{
            if(version==focusTapVersion&&resumed)grid.showFocus(viewX,viewY,focused?0xff89d0a1:ACCENT,850);
        });
    }

    private void clearFocusMark() {
        focusTapVersion++;
        grid.clearFocusMark();
    }
    @Override public void observed(int iso,long ns,float diopters){currentIso=iso;currentTime=ns;currentFocus=diopters;observed.setText("ISO "+iso+"    "+timeLabel(ns)+(manual?"    M":"    A"));}
    private String timeLabel(long ns){double s=ns/1e9;return s>=1?String.format(Locale.US,"%.1f s",s):"1/"+Math.max(1,Math.round(1/s))+" s";}
    private void resetAutomatic(){if(engine==null||lens==null||!cameraReady)return;clearFocusMark();manual=false;manualFocus=false;whiteLocked=false;evIndex=0;engine.manualExposure(false,currentIso,currentTime);engine.setFocus(false,0);engine.lockAwb(false);engine.setEv(0);autoButton.setText("自动");focusButton.setText("对焦");refreshInstantWhiteBalance();selectParameter("EV");}
    void refreshInstantWhiteBalance(){instantExposure.stop();InstantPreview.exposure(preview,1f);boolean instant=captureMode==6||captureMode==7,on=instant&&getSharedPreferences("processing",0).getBoolean("instant5000K",true);if(engine!=null)engine.setInstant5000K(on);wbButton.setText(on?"5000K":instant?"AWB":whiteLocked?"WB 锁定":"AWB");wbButton.setContentDescription(instant?"一瞬5000K锁定，"+(on?"已开启":"已关闭"):"白平衡");}
    private void toggleWhiteBalance(){if(engine==null||!cameraReady)return;if(captureMode==6||captureMode==7){boolean on=getSharedPreferences("processing",0).getBoolean("instant5000K",true);getSharedPreferences("processing",0).edit().putBoolean("instant5000K",!on).apply();refreshInstantWhiteBalance();return;}whiteLocked=!whiteLocked;engine.lockAwb(whiteLocked);wbButton.setText(whiteLocked?"WB 锁定":"AWB");}
    private void toggleParameter(String name){if(!cameraReady||lens==null)return;setDrawer(true);boolean hide=parameterTray.getVisibility()==View.VISIBLE&&parameter.equals(name);selectParameter(name);parameterTray.setVisibility(hide?View.GONE:View.VISIBLE);if(hide)setDrawer(false);}
    private void selectParameter(String name){if(lens==null)return;parameter=name;updating=true;slider.setMax(1000);slider.setEnabled(cameraReady);for(Button b:new Button[]{evButton,isoButton,timeButton,focusButton})b.setTextColor(TEXT);
        if(name.equals("EV")){evButton.setTextColor(ACCENT);parameterTitle.setText(manual?"手动曝光 · 点击自动恢复 EV":"曝光补偿");Range<Integer> range=lens.characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);int low=range==null?0:range.getLower(),high=range==null?0:range.getUpper();slider.setMax(Math.max(1,high-low));slider.setProgress(evIndex-low);slider.setEnabled(cameraReady&&!manual&&high>low);parameterValue.setText(evLabel(evIndex));}
        else if(name.equals("ISO")){isoButton.setTextColor(ACCENT);parameterTitle.setText("感光度 · 调节后切换手动曝光");Range<Integer> r=lens.characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);if(r!=null){int v=manual?requestedIso:currentIso;slider.setProgress(logPosition(v,r.getLower(),r.getUpper()));parameterValue.setText("ISO "+v);}}
        else if(name.equals("TIME")){timeButton.setTextColor(ACCENT);parameterTitle.setText("手动快门 · 最慢 " + timeLabel(lens.maxShutter()));Range<Long> r=lens.characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);if(r!=null){long max=lens.maxShutter();long v=Math.min(max,manual?requestedTime:currentTime);slider.setProgress(logPosition(v,r.getLower(),max));parameterValue.setText(timeLabel(v));}}
        else{focusButton.setTextColor(ACCENT);parameterTitle.setText("手动对焦 · 自动键恢复 AF");slider.setProgress((int)(currentFocus/Math.max(.001f,lens.maxDiopters())*1000));parameterValue.setText(manualFocus?String.format(Locale.US,"%.2f D",currentFocus):"自动 AF");}
        slider.setContentDescription(parameterTitle.getText());updating=false;
    }
    private int logPosition(double v,double low,double high){return high<=low?0:(int)Math.max(0,Math.min(1000,Math.log(Math.max(low,v)/low)/Math.log(high/low)*1000));}
    private double fromLog(int p,double low,double high){return low*Math.pow(high/low,p/1000.0);}
    private String evLabel(int index){Rational step=lens.characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);return String.format(Locale.US,"%+.1f EV",index*(step==null?0:step.doubleValue()));}
    private void changeParameter(int p){if(engine==null||lens==null||!cameraReady)return;
        if(parameter.equals("EV")){Range<Integer> r=lens.characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);evIndex=p+(r==null?0:r.getLower());engine.setEv(evIndex);parameterValue.setText(evLabel(evIndex));}
        else if(parameter.equals("FOCUS")){clearFocusMark();manualFocus=true;float diopters=lens.maxDiopters()*p/1000f;engine.setFocus(true,diopters);focusButton.setText("MF");parameterValue.setText(diopters<.01?"∞":String.format(Locale.US,"%.2f D",diopters));}
        else{if(!manual){requestedIso=currentIso;requestedTime=Math.min(currentTime,lens.maxShutter());}manual=true;autoButton.setText("恢复自动");
            if(parameter.equals("ISO")){Range<Integer> r=lens.characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);requestedIso=(int)Math.round(fromLog(p,r.getLower(),r.getUpper()));parameterValue.setText("ISO "+requestedIso);}
            else{Range<Long> r=lens.characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);requestedTime=Math.round(fromLog(p,r.getLower(),lens.maxShutter()));parameterValue.setText(timeLabel(requestedTime));}
            engine.manualExposure(true,requestedIso,requestedTime);
        }
    }
    @Override public void burstSaved(Uri lastFrame) {
        if (resumed) refreshThumbnail(lastFrame);
    }
    @Override public void saved(RawStore.Saved file){if(pendingMode==9||pendingMode==8){DevelopQueue.captured(this,file.uri,file.name,pendingMode==8?"cloud":"jtl",pendingJtlProfile);if(resumed)refreshThumbnail(file.uri);status.setText(pendingMode==8?"原始 DNG 已保留 · 到图库开始二瞬显影":"原始 DNG 已保留 · 到图库开始JTL显影");Toast.makeText(this,pendingMode==8?"原始 DNG 已保留，在图库开始二瞬显影":"原始 DNG 已保留，在图库开始JTL显影",Toast.LENGTH_LONG).show();return;}if(pendingMode==6||pendingMode==7){instantOriginal=file.uri.toString();try{InstantService.enqueue(this,file.uri,pendingMode==7?"low":"high",file.metadata);Toast.makeText(this,"一瞬已开始，可继续取景",Toast.LENGTH_SHORT).show();}catch(Exception e){Toast.makeText(this,e.getMessage(),Toast.LENGTH_LONG).show();}return;}if(isDestroyed())return;if(resumed)refreshThumbnail(file.uri);if(pendingMode==0)Toast.makeText(this,"已保存 "+file.name,Toast.LENGTH_SHORT).show();if(pendingMode!=0){try{EditRecipe recipe=new EditRecipe();recipe.mode=pendingMode==1?3:pendingMode;if(pendingMode==1)recipe.filmStock=pendingStock;getSharedPreferences("recipes",0).edit().putString(PhotoLibrary.key(file.uri),recipe.toJson(file.uri.toString()).toString()).apply();Intent intent=new Intent(this,EditorActivity.class);intent.putExtra("source",file.uri);intent.putExtra("name",file.name);startActivity(intent);}catch(Exception e){status.setText("原片已保存，打开暗房失败");}}}
    private void shutterPressed(View view) {
        if (engine == null || !cameraReady) return;
        if (captureMode == JSR_SF) {
            SharedPreferences prefs = getSharedPreferences("preferences", 0);
            engine.captureJsrSf(SystemClock.elapsedRealtimeNanos(),
                    prefs.getBoolean("jsrSfTca", true), prefs.getBoolean("jsrSfArtifact", false));
            shutterFeedback(view);
            return;
        }
        if (captureMode == 6 || captureMode == 7) {
            if (InstantService.busy(this)) {
                Toast.makeText(this,"一瞬正在处理",Toast.LENGTH_SHORT).show();
                return;
            }
            instantExposure.capture(preview);
            instantShutterAt = SystemClock.elapsedRealtime();
            instantOriginal = "";
        }
        shutterFeedback(view);
        pendingMode = captureMode;
        pendingStock = filmStock;
        pendingJtlProfile = getSharedPreferences("processing",0).getString("jtlLook","vivid");
        engine.capture();
    }

    private void shutterFeedback(View view) {
        if (getSharedPreferences("preferences",0).getBoolean("haptic",true)) {
            view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
        }
    }

    private void showCaptureMenu(){
        LinearLayout items=Ui.column(this);items.setPadding(dp(8),dp(8),dp(8),dp(8));
        PopupWindow popup=new PopupWindow(items,dp(208),-2,true);
        popup.setBackgroundDrawable(shape(0xff272825,18));popup.setElevation(dp(8));popup.setOutsideTouchable(true);
        int single=getSharedPreferences("preferences",0).getInt("singleStyle",captureMode<3?captureMode:0);
        int[] modes={Math.max(0,Math.min(2,single)),JSR_SF};
        for(int mode:modes){
            if(mode==JSR_SF&&(engine==null||!engine.jsrSfAvailable))continue;
            boolean active=mode<3?captureMode<3:captureMode==mode;
            String label=mode<3?"单帧 Bayer DNG":"JSR-SF 连拍 · "+JsrSfBurst.FRAME_COUNT+" 张";
            Button key=button(label+(active?"   ✓":""),v->{
                chooseMode(mode);
                popup.dismiss();
                if(mode==JSR_SF&&!active)showCaptureMenu();
            });
            key.setTag("pipeline_"+mode);key.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
            key.setSelected(active);key.setPadding(dp(12),0,dp(12),0);
            key.setBackground(Ui.ripple(this,active?0xff44453f:0xff272825,10));
            items.addView(key,new LinearLayout.LayoutParams(-1,dp(48)));
        }
        if(captureMode==JSR_SF){
            TextView holdingHint = Ui.text(this, "请手持拍摄，勿使用三脚架", 12, Ui.FOREGROUND);
            holdingHint.setPadding(dp(12), dp(4), dp(12), dp(8));
            items.addView(holdingHint);
            SharedPreferences prefs = getSharedPreferences("preferences", 0);
            Switch tca = jsrSfSwitch(items, "倍率色差校正", prefs.getBoolean("jsrSfTca", true));
            tca.setOnCheckedChangeListener((button, on) -> prefs.edit().putBoolean("jsrSfTca", on).apply());
            Switch artifact = jsrSfSwitch(items, "高级去伪影", prefs.getBoolean("jsrSfArtifact", false));
            TextView warning = Ui.text(this, "可能损失细节。同时保存去伪影和未去伪影的 DNG。", 12, Ui.FOREGROUND);
            warning.setPadding(dp(12), 0, dp(12), dp(8));
            warning.setVisibility(artifact.isChecked() ? View.VISIBLE : View.GONE);
            items.addView(warning);
            artifact.setOnCheckedChangeListener((button, on) -> {
                prefs.edit().putBoolean("jsrSfArtifact", on).apply();
                warning.setVisibility(on ? View.VISIBLE : View.GONE);
                popup.update(-1, -2);
            });
        }
        popup.showAsDropDown(rawKey,0,dp(4));
    }
    private Switch jsrSfSwitch(LinearLayout items, String label, boolean checked) {
        Switch toggle = new Switch(this);
        toggle.setText(label);
        toggle.setTextSize(14);
        toggle.setTextColor(Ui.FOREGROUND);
        toggle.setPadding(dp(12), 0, dp(12), 0);
        toggle.setChecked(checked);
        items.addView(toggle, new LinearLayout.LayoutParams(-1, dp(46)));
        return toggle;
    }
    private void chooseStyle(int mode,int stock){
        filmStock=stock;
        getSharedPreferences("preferences",0).edit().putInt("captureStock",stock).apply();
        chooseMode(mode);
    }
    private void chooseMode(int mode){
        SharedPreferences.Editor prefs=getSharedPreferences("preferences",0).edit();
        if(captureMode<3)prefs.putInt("singleStyle",captureMode);
        boolean oldCloud=captureMode==8;instantPerf.reset(mode);boolean oldJpeg=captureMode==6||captureMode==7;captureMode=mode;if(engine!=null)engine.cloudMode=mode==8;boolean newJpeg=mode==6||mode==7;
        if((oldJpeg!=newJpeg||oldCloud!=(mode==8))&&resumed&&engine!=null)startCamera();
        if(mode<3)prefs.putInt("singleStyle",mode);
        prefs.apply();updateMode();
    }
    private void updateMode(){instantExposure.stop();refreshInstantWhiteBalance();
        String previewPreset=captureMode==6?"high":captureMode==7?"low":null;String previewBackend=InstantPreview.apply(preview,previewPreset);previewLookStats.start(this,previewPreset,previewBackend);
        if(captureMode==6||captureMode==7)InstantNpuRuntime.warm(this,captureMode==7?"low":"high");
        rawKey.setText((captureMode<3||captureMode==9||captureMode==8?"单帧 DNG":captureMode==6||captureMode==7?"单张照片":MODE_LABELS[captureMode])+"  ▾");
        rawKey.setContentDescription("采集模式，当前"+(captureMode<3?"单帧 DNG":MODE_DETAILS[captureMode]));
        String style=captureMode==1?FilmStocks.NAMES[filmStock]:captureMode==2?"绿色黑白":"无滤镜";
        styleKey.setEnabled(true);
        shutter.setContentDescription(captureMode==JSR_SF?"JSR-SF 连拍 "+JsrSfBurst.FRAME_COUNT+" 张并合成 RAW":captureMode==9?"拍摄并保留 JTL 原始 DNG":captureMode==8?"拍摄并保留二瞬原始 DNG":captureMode==6||captureMode==7?"拍摄并处理徕卡一瞬":"拍摄并保存原始 DNG");
        styleKey.setText("滤镜库  ▴\n"+(captureMode==9?"JTL · "+(getSharedPreferences("processing",0).getString("jtlLook","vivid").equals("classic")?"经典":"生动"):captureMode==6?"一瞬 · 日光":captureMode==7?"一瞬 · 低光":captureMode==8?"云端二瞬":captureMode<3?style:"选择滤镜"));
        styleKey.setContentDescription("滤镜库，当前"+(captureMode==9?"JTL":captureMode==6?"一瞬日光":captureMode==7?"一瞬低光":captureMode==8?"云端二瞬":style));
    }
    private void setDrawer(boolean open){
        controlDrawer.setVisibility(open?View.VISIBLE:View.GONE);
        if(!open)parameterTray.setVisibility(View.GONE);
    }
    private void cycleLens(int direction){if(engine==null||!cameraReady||engine.lenses.size()<2)return;selectedIndex=(selectedIndex+direction+engine.lenses.size())%engine.lenses.size();startCamera();}
    @Override public boolean onKeyDown(int key,android.view.KeyEvent event){if(key==android.view.KeyEvent.KEYCODE_CAMERA&&event.getRepeatCount()==0){if(shutter.isEnabled())shutter.performClick();return true;}return super.onKeyDown(key,event);}
    private void showSettings(){Ui.navigate(this,"settings");}
    private void refreshThumbnail(){refreshThumbnail(null);}
    private void refreshThumbnail(Uri captured){
        if(thumbnailRequest!=null)thumbnailRequest.cancel();
        CancellationSignal request=new CancellationSignal();thumbnailRequest=request;
        int edge=dp(72);
        thumbnailWorker.execute(()->{
            try{
                Uri uri=captured;boolean raw=true,color=false;
                if(uri==null){
                    java.util.List<PhotoLibrary.Photo> photos=PhotoLibrary.load(this);
                    if(photos.isEmpty())return;
                    PhotoLibrary.Photo latest=photos.get(0);uri=latest.uri;raw=latest.raw;color=latest.color;
                }
                final Uri rendered=uri;
                Bitmap result=GalleryThumbnails.decode(this,uri,raw,color,edge,request);
                runOnUiThread(()->{
                    if(request.isCanceled()||isDestroyed()){if(result!=null)result.recycle();return;}
                    if(result!=null){thumbnail.setImageBitmap(result);thumbnail.setTag(rendered.toString());}if(instantShutterAt>0&&rendered.toString().equals(InstantService.prefs(this).getString("result",""))&&!instantOriginal.isEmpty()){long elapsed=SystemClock.elapsedRealtime()-instantShutterAt;instantShutterAt=0;try{RawStore.audit(this,"instant-capture-latency.json",new org.json.JSONObject().put("shutterToVisibleThumbnailSeconds",elapsed/1000.0).put("source",instantOriginal).put("result",rendered.toString()).put("mode",pendingMode).put("measurement","UI shutter click through actual camera capture, original save, full instant processing, MediaStore publish and first result thumbnail setImageBitmap"));}catch(Exception ignored){}}
                });
            }catch(android.os.OperationCanceledException ignored){}catch(Exception | LinkageError e){
                android.util.Log.w("JCamGallery","Capture thumbnail unavailable",e);
            }
        });
    }
    Bitmap filterPreviewFrame(){if(preview==null||!preview.isAvailable())return null;return preview.getBitmap(720,Math.max(1,Math.round(720f*preview.getHeight()/Math.max(1,preview.getWidth()))));}
    private void showGallery(){Ui.navigate(this,"library");}
    private final class GridViewfinder extends View {
        final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);final RectF imageBounds=new RectF();boolean shown=true;
        private final Paint focusPaint=new Paint(Paint.ANTI_ALIAS_FLAG);
        private float focusX,focusY;
        private int focusColor;
        private final Runnable hideFocus=this::clearFocusMark;
        GridViewfinder(Context c){super(c);setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);}
        void toggle(){shown=!shown;gridKey.setSelected(shown);gridKey.setAlpha(shown?1f:.65f);getSharedPreferences("preferences",0).edit().putBoolean("grid",shown).apply();invalidate();}
        void showFocus(float x,float y,int color,long hideAfterMs){
            removeCallbacks(hideFocus);
            focusX=x;focusY=y;focusColor=color;
            invalidate();
            if(hideAfterMs>0)postDelayed(hideFocus,hideAfterMs);
        }
        void clearFocusMark(){
            removeCallbacks(hideFocus);
            focusColor=0;
            invalidate();
        }
        @Override protected void onDraw(Canvas canvas){
            if(imageBounds.isEmpty())return;
            if(shown){
                paint.setColor(0x55ffffff);paint.setStrokeWidth(dp(.5f));
                float x=imageBounds.left,y=imageBounds.top,w=imageBounds.width(),h=imageBounds.height();
                for(int i=1;i<=2;i++){canvas.drawLine(x+w*i/3,y,x+w*i/3,y+h,paint);canvas.drawLine(x,y+h*i/3,x+w,y+h*i/3,paint);}
            }
            if(focusColor!=0){
                float r=dp(19),stroke=dp(2),margin=r+stroke;
                float x=Math.max(Math.max(0,imageBounds.left)+margin,Math.min(Math.min(getWidth(),imageBounds.right)-margin,focusX));
                float y=Math.max(Math.max(0,imageBounds.top)+margin,Math.min(Math.min(getHeight(),imageBounds.bottom)-margin,focusY));
                focusPaint.setStyle(Paint.Style.STROKE);
                focusPaint.setStrokeWidth(stroke);
                focusPaint.setColor(focusColor);
                focusPaint.setShadowLayer(dp(2),0,dp(1),0xa0000000);
                canvas.drawRoundRect(x-r,y-r,x+r,y+r,dp(4),dp(4),focusPaint);
            }
        }
    }
}
