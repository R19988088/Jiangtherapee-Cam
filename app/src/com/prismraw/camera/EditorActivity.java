package com.prismraw.camera;

import android.app.*;
import android.content.*;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.view.*;
import android.widget.*;
import org.json.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

public final class EditorActivity extends Activity {
    private static final int BG=Ui.DARK,PANEL=Ui.SURFACE,TEXT=Ui.FOREGROUND,MUTED=Ui.DIM,ACCENT=Ui.BLUE;
    private final java.util.Map<String,Button> adjustmentButtons=new java.util.HashMap<>();
    private LinearLayout adjustmentPanel;private LinearLayout panelToggle;private TextView panelLabel;private View panelChevron;private float touchX,touchY;private RenderPipeline pipeline;private LinearLayout spectralControls;private Button stockButton,routeButton;private static final String[] STOCKS=FilmStocks.NAMES;
    private HighBitPreview highBit;private ImageView image;private TextView renderStatus;private Button export;private final Button[] modeButtons=new Button[3];private android.graphics.Bitmap displayed;private boolean exporting,gpuPreparing;private String neuralBackend="";
    private Uri source;private String fileName,key;private EditRecipe recipe;private TextView savedState,selectedTitle,valueLabel;private SeekBar slider;private Button whiteBalance;private String selected="exposureEv";private boolean changing,dirty;
    private int dp(float v){return Math.round(v*getResources().getDisplayMetrics().density);}
    private TextView label(String s,int size,int color){TextView t=new TextView(this);t.setText(s);t.setTextSize(size);t.setTextColor(color);t.setGravity(Gravity.CENTER_VERTICAL);return t;}
    private Button button(String s,View.OnClickListener click){Button b=new Button(this);b.setText(s);b.setTextColor(TEXT);b.setTextSize(14);b.setAllCaps(false);b.setPadding(dp(12),0,dp(12),0);b.setMinHeight(dp(48));b.setMinimumHeight(dp(48));GradientDrawable d=new GradientDrawable();d.setColor(PANEL);d.setCornerRadius(dp(12));b.setBackground(d);b.setOnClickListener(click);return b;}
    @Override public void onCreate(Bundle state){super.onCreate(state);JtlWorker.prepare(this);getWindow().setStatusBarColor(BG);getWindow().setNavigationBarColor(BG);
        source=getIntent().getParcelableExtra("source");fileName=getIntent().getStringExtra("name");
        if(source==null||!"content".equals(source.getScheme())||!"media".equals(source.getAuthority())){finish();return;}
        try{byte[] digest=MessageDigest.getInstance("SHA-256").digest(source.toString().getBytes(StandardCharsets.UTF_8));StringBuilder id=new StringBuilder();for(byte b:digest)id.append(String.format(Locale.US,"%02x",b&255));key=id.toString();}catch(Exception e){throw new IllegalStateException(e);}
        recipe=new EditRecipe();String stored=getSharedPreferences("recipes",MODE_PRIVATE).getString(key,null);String problem=null;
        if(stored!=null)try{recipe=EditRecipe.fromJson(new JSONObject(stored),source.toString());}catch(Exception e){problem="已有配方不兼容，未覆盖原记录";}
        if(state!=null){selected=state.getString("selected","exposureEv");String unsaved=state.getString("recipe");if(unsaved!=null)try{recipe=EditRecipe.fromJson(new JSONObject(unsaved),source.toString());dirty=state.getBoolean("dirty");}catch(Exception ignored){}}
        pipeline=new RawRenderPipeline(this);buildUi();if(state!=null)setAdjustmentPanel(state.getBoolean("panelOpen",false));requestPreview();if(problem!=null)savedState.setText(problem);else if(recipe.mode!=2&&recipe.decoder==RawDecoder.ENHANCED)savedState.setText("增强伪色抑制 · LCNN-JDD");else savedState.setText(stored==null?"原始 DNG 未改动":dirty?"调整尚未保存":"已载入编辑配方");
    }
    private void buildUi(){
        Ui.window(this,true);LinearLayout root=Ui.column(this);root.setBackgroundColor(BG);Ui.insets(this,root,16);SupportPanel.content(this,root,true);
        LinearLayout header=Ui.row(this);header.setPadding(0,dp(8),0,dp(12));View back=Ui.iconButton(this,"back","返回照片",true,v->onBackPressed());header.addView(back,new LinearLayout.LayoutParams(dp(48),dp(48)));LinearLayout heading=Ui.column(this);heading.setPadding(dp(16),0,0,0);heading.addView(Ui.title(this,"暗房",23,TEXT));
        TextView name=label(fileName==null?"原始 DNG":fileName,10,MUTED);name.setSingleLine(true);name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);Ui.gap(heading,3);heading.addView(name);
        header.addView(heading,new LinearLayout.LayoutParams(0,-2,1));View more=Ui.iconButton(this,"more","原片与编辑选项",true,this::showTools);more.setTag("editor_more");header.addView(more,new LinearLayout.LayoutParams(dp(52),dp(48)));root.addView(header);
        FrameLayout frame=new FrameLayout(this);frame.setBackgroundColor(android.graphics.Color.BLACK);image=android.os.Build.VERSION.SDK_INT>=33?new FilmPreview(this):new ImageView(this);image.setScaleType(ImageView.ScaleType.FIT_CENTER);image.setContentDescription("DNG 显影预览；上下划动展开或收起调整，胶片模式左右划动切换胶片");image.setOnTouchListener((v,e)->{if(e.getAction()==MotionEvent.ACTION_DOWN){touchX=e.getX();touchY=e.getY();return true;}if(e.getAction()==MotionEvent.ACTION_UP){float dx=e.getX()-touchX,dy=e.getY()-touchY;if(Math.abs(dy)>dp(48)&&Math.abs(dy)>Math.abs(dx))setAdjustmentPanel(dy<0);else if(recipe.mode==3&&Math.abs(dx)>dp(64)&&Math.abs(dx)>Math.abs(dy)){recipe.filmStock=(recipe.filmStock+(dx<0?1:3))%4;dirty=true;updateModes();requestPreview();}v.performClick();}return true;});frame.addView(image,new FrameLayout.LayoutParams(-1,-1));if(android.os.Build.VERSION.SDK_INT>=34){
            highBit=new HighBitPreview(this,(FilmPreview)image);frame.addView(highBit,new FrameLayout.LayoutParams(-1,-1));
        }
        root.addView(frame,new LinearLayout.LayoutParams(-1,0,1));
        renderStatus=label("正在读取原片…",11,MUTED);renderStatus.setGravity(Gravity.CENTER);root.addView(renderStatus,new LinearLayout.LayoutParams(-1,dp(30)));
        // Keep the picture and the export actions on screen when controls grow with font size.
        ScrollView controlsViewport=new ScrollView(this){
            @Override protected void onMeasure(int widthSpec,int heightSpec){
                int limit=Math.min(MeasureSpec.getSize(heightSpec),dp(getResources().getConfiguration().screenHeightDp*.52f));
                super.onMeasure(widthSpec,MeasureSpec.makeMeasureSpec(limit,MeasureSpec.AT_MOST));
            }
        };
        LinearLayout controls=Ui.column(this);
        controlsViewport.addView(controls);
        root.addView(controlsViewport,new LinearLayout.LayoutParams(-1,-2));

        LinearLayout modes=Ui.row(this);
        String[] names={"原色","胶片","G 黑白"};
        for(int i=0;i<names.length;i++){
            final int mode=i==1?3:i;
            Button b=Ui.button(this,names[i],false,true,v->{recipe.mode=mode;dirty=true;updateModes();requestPreview();});
            b.setTag("mode_"+i);
            modeButtons[i]=b;
            LinearLayout.LayoutParams ml=new LinearLayout.LayoutParams(0,-2,1);
            ml.setMargins(dp(3),0,dp(3),0);
            modes.addView(b,ml);
        }
        controls.addView(modes);
        Button leica=Ui.button(this,"ToLeica · 本机显影",false,true,v->{
            GalleryThumbnails.handoff(source,displayed);
            Intent i=new Intent(this,ColorActivity.class);
            i.putExtra("source",source); i.putExtra("decoder",recipe.decoder);
            startActivity(i);
        });
        leica.setTag("leica_color"); controls.addView(leica,new LinearLayout.LayoutParams(-1,-2));
        spectralControls=Ui.row(this);
        spectralControls.setPadding(dp(3),dp(8),dp(3),0);
        stockButton=Ui.button(this,"",false,true,v->FilmStocks.choose(this,recipe.filmStock,which->{
            recipe.filmStock=which;dirty=true;updateModes();requestPreview();
        }));
        stockButton.setTag("editor_stock");
        spectralControls.addView(stockButton,new LinearLayout.LayoutParams(0,-2,1));
        routeButton=Ui.button(this,"相纸成片",false,true,v->{
            recipe.scanFilm=!recipe.scanFilm;dirty=true;updateModes();requestPreview();
        });
        LinearLayout.LayoutParams route=new LinearLayout.LayoutParams(-2,-2);
        route.leftMargin=dp(8);
        spectralControls.addView(routeButton,route);
        controls.addView(spectralControls);

        Ui.gap(controls,10);
        Ui.line(controls,0xff363633);
        panelToggle=Ui.row(this);
        panelToggle.setTag("editor_adjustments");
        panelToggle.setPadding(dp(6),dp(8),dp(6),dp(8));
        panelToggle.setMinimumHeight(dp(48));
        panelToggle.setFocusable(true);
        panelToggle.setBackground(Ui.ripple(this,BG,6));
        panelToggle.setOnClickListener(v->setAdjustmentPanel(adjustmentPanel.getVisibility()!=View.VISIBLE));
        panelLabel=Ui.title(this,"显影参数",15,TEXT);
        panelToggle.addView(panelLabel,new LinearLayout.LayoutParams(0,-2,1));
        panelChevron=new Ui.Glyph(this,"chevron",MUTED);
        panelToggle.addView(panelChevron,new LinearLayout.LayoutParams(dp(20),dp(20)));
        controls.addView(panelToggle);
        adjustmentPanel=Ui.column(this);
        controls.addView(adjustmentPanel);

        LinearLayout readout=Ui.row(this);readout.setPadding(dp(6),dp(12),dp(6),0);selectedTitle=label("曝光",14,MUTED);readout.addView(selectedTitle,new LinearLayout.LayoutParams(0,dp(44),1));valueLabel=Ui.title(this,"0.0 EV",28,TEXT);readout.addView(valueLabel);adjustmentPanel.addView(readout);
        slider=new SeekBar(this);slider.setMax(1000);slider.setProgressTintList(android.content.res.ColorStateList.valueOf(ACCENT));slider.setThumbTintList(android.content.res.ColorStateList.valueOf(ACCENT));adjustmentPanel.addView(slider,new LinearLayout.LayoutParams(-1,dp(48)));slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){public void onStartTrackingTouch(SeekBar s){}public void onStopTrackingTouch(SeekBar s){}public void onProgressChanged(SeekBar s,int p,boolean user){if(user&&!changing){change(p);dirty=true;savedState.setText("调整尚未保存 · 原件未改动");requestPreview();}}});
        HorizontalScrollView tabs=new HorizontalScrollView(this);tabs.setHorizontalScrollBarEnabled(false);LinearLayout choices=Ui.row(this);Button tone=Ui.button(this,"曲线",false,true,v->ToneEditor.show(this,recipe,()->{
            dirty=true;savedState.setText("曲线已调整 · 尚未保存");requestPreview();
        }));tone.setTag("tone_editor");LinearLayout.LayoutParams toneBox=new LinearLayout.LayoutParams(-2,-2);toneBox.rightMargin=dp(6);choices.addView(tone,toneBox);String[][] options={{"颗粒","grain"},{"光晕","halation"},{"强度","filmStrength"},{"曝光","exposureEv"},{"色温","temperatureK"},{"色调","tint"},{"对比","contrast"},{"高光","highlights"},{"阴影","shadows"},{"饱和","saturation"}};for(String[] option:options){final String id=option[1];Button b=Ui.button(this,option[0],false,true,v->select(id));b.setTextSize(13);adjustmentButtons.put(id,b);LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-2,-2);lp.rightMargin=dp(6);choices.addView(b,lp);}tabs.addView(choices);adjustmentPanel.addView(tabs,new LinearLayout.LayoutParams(-1,-2));
        whiteBalance=Ui.button(this,"白平衡：拍摄时",false,true,v->{recipe.asShotWhiteBalance=true;dirty=true;select(selected);savedState.setText("白平衡已恢复拍摄时，尚未保存");requestPreview();});whiteBalance.setTextSize(12);whiteBalance.setBackground(Ui.ripple(this,BG,12));adjustmentPanel.addView(whiteBalance,new LinearLayout.LayoutParams(-1,-2));
        savedState=label("原件未改动",11,MUTED);savedState.setGravity(Gravity.CENTER);savedState.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);root.addView(savedState,new LinearLayout.LayoutParams(-1,dp(32)));
        LinearLayout actions=Ui.row(this);Button save=Ui.button(this,"保存调整",false,true,v->save());LinearLayout.LayoutParams sl=new LinearLayout.LayoutParams(0,-2,1);sl.rightMargin=dp(8);actions.addView(save,sl);export=Ui.button(this,"导出 JPEG",true,true,v->export());export.setTextSize(13);export.setEnabled(false);export.setTag("export_jpeg");actions.addView(export,new LinearLayout.LayoutParams(0,-2,1));root.addView(actions);Ui.gap(root,8);
        select(selected);updateModes();setAdjustmentPanel(false);
    }
    private void chooseDecoder(){
        int[] decoders={RawDecoder.AMAZE,RawDecoder.REFERENCE};
        String[] labels={"AMaZE（默认）","BayerNet（原版 FP32）"};
        int selected=-1;
        for(int i=0;i<decoders.length;i++)if(decoders[i]==recipe.decoder)selected=i;
        new AlertDialog.Builder(this).setTitle("RAW 解码").setSingleChoiceItems(labels,selected,(dialog,index)->{
            dialog.dismiss();
            int decoder=decoders[index];
            if(decoder==recipe.decoder)return;
            recipe.decoder=decoder;dirty=true;recreate();
        }).setNegativeButton("取消",null).show();
    }
    private void showTools(View anchor){
        PopupMenu menu=new PopupMenu(this,anchor);menu.getMenu().add(0,901,0,"RAW 解码 · "+(RawDecoder.LABELS[recipe.decoder])).setEnabled(recipe.mode!=2);menu.getMenu().add("分享 DNG 原件");menu.getMenu().add("重置调整");
        menu.setOnMenuItemClickListener(item->{if(item.getItemId()==901){chooseDecoder();return true;}if(item.getTitle().equals("分享 DNG 原件")){
            Intent intent=new Intent(Intent.ACTION_SEND);intent.setType("image/x-adobe-dng");intent.putExtra(Intent.EXTRA_STREAM,source);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);startActivity(Intent.createChooser(intent,"分享原始 DNG"));
        }else{int oldDecoder=recipe.decoder;recipe=new EditRecipe();dirty=true;if(oldDecoder!=recipe.decoder){recreate();return true;}select(selected);savedState.setText("调整已重置，尚未保存");updateModes();requestPreview();}return true;});menu.show();
    }
    private void setAdjustmentPanel(boolean open){adjustmentPanel.setVisibility(open?View.VISIBLE:View.GONE);panelLabel.setText(open?"收起显影参数":"显影参数");panelToggle.setContentDescription(open?"收起显影参数":"展开显影参数");panelChevron.setRotation(open?-90:90);panelToggle.setSelected(open);}
    private void updateModes(){for(int i=0;i<3;i++){boolean active=recipe.mode==(i==1?3:i)||(i==1&&recipe.mode==1);modeButtons[i].setBackground(Ui.ripple(this,active?0xffeae8de:BG,18));modeButtons[i].setSelected(active);modeButtons[i].setTextColor(active?Ui.INK:MUTED);}boolean spectral=recipe.mode==3;spectralControls.setVisibility(spectral?View.VISIBLE:View.GONE);FilmStocks.style(stockButton,recipe.filmStock);routeButton.setText(recipe.scanFilm?"负片直扫":"相纸成片");
        for(String id:new String[]{"grain","halation"}){Button b=adjustmentButtons.get(id);b.setVisibility(spectral?View.VISIBLE:View.GONE);}
        for(String id:new String[]{"contrast","highlights","shadows","saturation","filmStrength"}){Button b=adjustmentButtons.get(id);b.setVisibility(spectral?View.GONE:View.VISIBLE);}
        if((spectral&&(selected.equals("contrast")||selected.equals("highlights")||selected.equals("shadows")||selected.equals("saturation")||selected.equals("filmStrength")))||(!spectral&&(selected.equals("grain")||selected.equals("halation"))))select("exposureEv");boolean mono=recipe.mode==2;whiteBalance.setEnabled(!mono);for(String id:new String[]{"temperatureK","tint","saturation"}){Button b=adjustmentButtons.get(id);if(b!=null){b.setEnabled(!mono);b.setAlpha(mono?.35f:1);}}Button strength=adjustmentButtons.get("filmStrength");if(strength!=null){strength.setEnabled(recipe.mode==1);strength.setAlpha(recipe.mode==1?1:.35f);}if((mono&&(selected.equals("temperatureK")||selected.equals("tint")||selected.equals("saturation")))||(recipe.mode!=1&&selected.equals("filmStrength")))select("exposureEv");}
    private void requestPreview(){if(pipeline==null)return;if(image instanceof FilmPreview)((FilmPreview)image).setSpectral(recipe.mode==3||recipe.mode==2);if(recipe.mode!=3&&recipe.mode!=2&&image instanceof FilmPreview&&((FilmPreview)image).ready()){((RawRenderPipeline)pipeline).cancelPreview();export.setEnabled(!exporting);try{((FilmPreview)image).update(recipe);if(highBit!=null)highBit.requestFrame();renderStatus.setText(recipe.mode==2?"RAW G · 绿色采样插值":recipe.mode==1?"胶片研究 01 · "+neuralBackend:"原色 · ProPhoto 工作域");return;}catch(Exception e){android.util.Log.e("PrismPreview","Shader uniforms",e);renderStatus.setText(e.getMessage());return;}}renderStatus.setText(recipe.mode==3?"正在显影 · "+STOCKS[recipe.filmStock]:"正在更新预览…");export.setEnabled(false);pipeline.preview(source,recipe,new RenderPipeline.PreviewCallback(){public void complete(android.graphics.Bitmap bitmap,String detail){if(isDestroyed()){bitmap.recycle();return;}android.graphics.Bitmap old=displayed;displayed=bitmap;image.setImageBitmap(bitmap);if(highBit!=null)highBit.requestFrame();if(old!=null)image.postDelayed(()->old.recycle(),250);renderStatus.setText(detail);export.setEnabled(!exporting);if(recipe.mode!=3&&recipe.mode!=2)prepareGpu();}public void unavailable(String reason){if(!isDestroyed()){renderStatus.setText(reason);export.setEnabled(false);}}});}
    private void prepareGpu(){if(gpuPreparing||!(image instanceof FilmPreview))return;gpuPreparing=true;((RawRenderPipeline)pipeline).prepareGpu(source,recipe.decoder,new RawRenderPipeline.Prepared(){public void ready(android.graphics.Bitmap camera,JSONObject meta,FilmEngine film){if(isDestroyed()){camera.recycle();return;}try{((FilmPreview)image).prepare(camera,meta,film);neuralBackend=film.backend;requestPreview();}catch(Exception e){android.util.Log.e("PrismPreview","Shader setup",e);camera.recycle();renderStatus.setText("CPU 预览 · "+e.getMessage());}}public void failed(String reason){android.util.Log.e("PrismPreview",reason);renderStatus.setText("CPU 预览可用 · GPU 初始化失败");}});}
    private void showExportProgress(){
        if(!exporting||isDestroyed())return;
        int p=((RawRenderPipeline)pipeline).exportProgress();
        if(p>=0)export.setText(p>=100?"正在显影…":"解码 "+p+"%");
        export.postDelayed(this::showExportProgress,550);
    }
    private void export(){if(exporting)return;exporting=true;export.setEnabled(false);export.setText("正在导出…");export.postDelayed(this::showExportProgress,550);pipeline.exportJpeg(source,recipe,new RenderPipeline.Callback(){public void complete(Uri uri){exporting=false;export.setText("导出 JPEG");export.setEnabled(true);savedState.setText("JPEG 已保存到 Pictures/JCam");Toast.makeText(EditorActivity.this,"JPEG 已保存，DNG 原件保留",Toast.LENGTH_LONG).show();}public void unavailable(String reason){exporting=false;export.setText("重试导出");export.setEnabled(true);savedState.setText(reason);}});}
    @Override protected void onDestroy(){if(pipeline!=null)pipeline.close();image.setImageDrawable(null);if(displayed!=null){displayed.recycle();displayed=null;}super.onDestroy();}
    private double value(){switch(selected){case "grain":return recipe.grain*100;case "halation":return recipe.halation*100;case "filmStrength":return recipe.filmStrength*100;case "temperatureK":return recipe.temperatureK;case "tint":return recipe.tint;case "contrast":return recipe.contrast;case "highlights":return recipe.highlights;case "shadows":return recipe.shadows;case "saturation":return recipe.saturation;default:return recipe.exposureEv;}}
    private void select(String name){selected=name;changing=true;String caption;double p;
        switch(name){case "grain":caption="颗粒";p=recipe.grain*500;break;case "halation":caption="光晕";p=recipe.halation*500;break;case "filmStrength":caption="胶片强度";p=recipe.filmStrength*1000;break;case "temperatureK":caption="色温";p=(recipe.temperatureK-2000)/10;break;case "tint":caption="色调";p=(recipe.tint+100)*5;break;case "contrast":caption="对比度";p=(recipe.contrast+100)*5;break;case "highlights":caption="高光";p=(recipe.highlights+100)*5;break;case "shadows":caption="阴影";p=(recipe.shadows+100)*5;break;case "saturation":caption="饱和度";p=(recipe.saturation+100)*5;break;default:caption="曝光";p=(recipe.exposureEv+5)*100;}
        for(java.util.Map.Entry<String,Button> entry:adjustmentButtons.entrySet()){boolean active=entry.getKey().equals(name);entry.getValue().setBackground(Ui.ripple(this,active?Ui.BLUE:PANEL,14));entry.getValue().setTextColor(active?Ui.WHITE:MUTED);}
        selectedTitle.setText(caption);slider.setContentDescription(caption+"调整");slider.setProgress((int)Math.round(p));formatValue();changing=false;
    }
    private void formatValue(){if(selected.equals("temperatureK"))valueLabel.setText(recipe.asShotWhiteBalance?"拍摄时":String.format(Locale.US,"%.0f K",value()));else if(selected.equals("tint"))valueLabel.setText(recipe.asShotWhiteBalance?"拍摄时":String.format(Locale.US,"%+.1f",value()));else valueLabel.setText(String.format(Locale.US,selected.equals("exposureEv")?"%+.2f EV":(selected.equals("grain")||selected.equals("halation"))?"%.0f%%":"%+.1f",value()));whiteBalance.setVisibility((selected.equals("temperatureK")||selected.equals("tint"))&&recipe.mode!=2?View.VISIBLE:View.GONE);whiteBalance.setText(recipe.asShotWhiteBalance?"白平衡：拍摄时":"恢复拍摄时白平衡");}
    private void change(int p){double normal=p/5.0-100;switch(selected){case "grain":recipe.grain=p/500.0;break;case "halation":recipe.halation=p/500.0;break;case "filmStrength":recipe.filmStrength=p/1000.0;break;case "temperatureK":recipe.temperatureK=2000+p*10;recipe.asShotWhiteBalance=false;break;case "tint":recipe.tint=normal;recipe.asShotWhiteBalance=false;break;case "contrast":recipe.contrast=normal;break;case "highlights":recipe.highlights=normal;break;case "shadows":recipe.shadows=normal;break;case "saturation":recipe.saturation=normal;break;default:recipe.exposureEv=p/100.0-5;}formatValue();}
    private void save(){try{boolean ok=getSharedPreferences("recipes",MODE_PRIVATE).edit().putString(key,recipe.toJson(source.toString()).toString()).commit();if(!ok)throw new IllegalStateException("存储未完成");dirty=false;savedState.setText("调整配方已保存 · 尚未生成 JPEG");}catch(Exception e){savedState.setText("保存失败："+e.getMessage());}}
    @Override protected void onSaveInstanceState(Bundle out){super.onSaveInstanceState(out);try{out.putString("recipe",recipe.toJson(source.toString()).toString());out.putBoolean("dirty",dirty);out.putString("selected",selected);out.putBoolean("panelOpen",adjustmentPanel.getVisibility()==View.VISIBLE);}catch(Exception ignored){}}
    @Override public void onBackPressed(){if(!dirty){super.onBackPressed();return;}new AlertDialog.Builder(this).setTitle("保存这次调整？").setPositiveButton("保存",(d,w)->{save();if(!dirty)finish();}).setNegativeButton("不保存",(d,w)->finish()).setNeutralButton("继续调整",null).show();}
}
