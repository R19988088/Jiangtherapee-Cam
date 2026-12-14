package com.prismraw.camera;
import android.content.*;
import android.graphics.*;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import java.io.*;
import org.json.*;

/** One worker and one replaceable preview request per editor. DNG is opened read-only.
 * Both output sizes share NativeRaw's signed linear ProPhoto graph. */
final class RawRenderPipeline implements RenderPipeline {
 private static RawRenderPipeline capturePipeline;
 private final Context context;private final HandlerThread thread=new HandlerThread("Prism development",android.os.Process.THREAD_PRIORITY_DEFAULT);private final Handler worker,main=new Handler(Looper.getMainLooper());
 private final NativeRaw.Cancellation lifecycle=new NativeRaw.Cancellation();private volatile boolean closed;private volatile int generation;private NativeRaw.Cancellation previewCancellation;private long raw;private long filmEvHandle;private volatile double filmEvCache=Double.NaN;private Uri loaded;private JSONObject metadata;private Runnable pending;private FilmEngine film;
 RawRenderPipeline(Context c){context=c.getApplicationContext();thread.start();worker=new Handler(thread.getLooper());}
 int exportProgress(){return lifecycle.percent;}
 public boolean isAvailable(){return !closed;}
 interface Prepared {void ready(Bitmap camera,JSONObject metadata,FilmEngine film);void failed(String reason);}
 void prepareGpu(Uri source,int method,Prepared callback){worker.post(()->{try{load(source);prepare(method,false,lifecycle);int w=metadata.getInt("width"),h=metadata.getInt("height"),step=RawDecoder.step(w,h,method);w=(w+step-1)/step;h=(h+step-1)/step;int flip=metadata.getInt("flip");boolean rotate=flip==5||flip==6;Bitmap camera=Bitmap.createBitmap(rotate?h:w,rotate?w:h,Bitmap.Config.RGBA_F16);NativeRaw.linearPreview(raw,camera);if(film==null)film=FilmEngine.get(context);main.post(()->{if(closed)camera.recycle();else callback.ready(camera,metadata,film);});}catch(Exception|LinkageError e){main.post(()->{if(!closed)callback.failed(e.toString());});}});}
 private void load(Uri source)throws Exception{if(raw!=0&&source.equals(loaded))return;if(raw!=0){NativeRaw.close(raw);raw=0;}try(ParcelFileDescriptor fd=context.getContentResolver().openFileDescriptor(source,"r")){if(fd==null)throw new IOException("无法读取 DNG");raw=NativeRaw.open(fd.getFd());}loaded=source;filmEvHandle=raw;filmEvCache=Double.NaN;metadata=new JSONObject(NativeRaw.metadata(raw));RawStore.audit(context,"render-source.json",metadata);}
 private EditRecipe snapshot(Uri source,EditRecipe recipe)throws Exception{return EditRecipe.fromJson(recipe.toJson(source.toString()),source.toString());}
 private void prepare(int method,boolean full,NativeRaw.Cancellation token)throws Exception{
  long started=SystemClock.elapsedRealtime();
  NativeRaw.prepareDecode(raw,context.getAssets(),method,full,token);
  JSONObject report=new JSONObject(NativeRaw.decodeStats(raw)).put("method",RawDecoder.IDS[method])
      .put("full",full).put("elapsedMs",SystemClock.elapsedRealtime()-started);
  RawStore.audit(context,full?"raw-decode-full.json":"raw-decode-preview.json",report);
 }
 private Bitmap render(EditRecipe r,boolean full,NativeRaw.Cancellation cancellation,double autoEv)throws Exception{
  int method=r.mode==2?0:r.decoder;prepare(method,full,cancellation);int w=metadata.getInt("width"),h=metadata.getInt("height"),flip=metadata.getInt("flip");if(!full){int step=RawDecoder.step(w,h,method);w=(w+step-1)/step;h=(h+step-1)/step;}boolean rotate=flip==5||flip==6;
  Bitmap bitmap=Bitmap.createBitmap(rotate?h:w,rotate?w:h,full?Bitmap.Config.ARGB_8888:Bitmap.Config.RGBA_F16,false,ColorSpace.get(ColorSpace.Named.SRGB));double[]m=r.mode==2?new double[9]:DngColor.cameraToProphoto(metadata,r);
  if(r.mode==3)return filmRender(r,full,cancellation,autoEv,bitmap,m);
  float[]lut=null;if(r.mode==1){if(film==null)film=FilmEngine.get(context);lut=film.lut;}
  try{NativeRaw.render(raw,bitmap,m,renderParams(r),r.mode,lut,DngColor.toSrgb(),full);return bitmap;}catch(Exception e){bitmap.recycle();throw e;}
 }
 /** Film render plus a tonal match against the camera look of the same frame.
  *
  * The engine prints at the sensor's absolute exposure and its print curve sits lower than the
  * camera look's neutral curve, which is what "开滤镜就发黑" looks like. We already own the camera
  * look for this very frame: renderCapture draws it into the target before the film render
  * overwrites it, so its median luma is free. Stretching the film with one power curve that stacks
  * the two medians on top of each other fixes the darkness without touching exposure or size, and
  * cancels itself out wherever the two already agree. */
 private Bitmap filmRender(EditRecipe r,boolean full,NativeRaw.Cancellation cancellation,double autoEv,Bitmap bitmap,double[] m)throws Exception{
  double refMid=Double.NaN;
  if(ToneMatch.enabled(context)){
   if(full){try{double ev=NativeRaw.renderCapture(raw,bitmap,DngColor.cameraToSrgb(metadata,r),Double.isFinite(autoEv)?autoEv:0);refMid=ToneMatch.mid(bitmap);RawStore.audit(context,"spectral-meter.json",new JSONObject(ToneMatch.report(refMid,Double.NaN)).put("renderEv",Double.isFinite(ev)?ev:JSONObject.NULL));}catch(Exception|LinkageError unavailable){refMid=Double.NaN;}}
   else{Bitmap reference=null;try{reference=Bitmap.createBitmap(bitmap.getWidth(),bitmap.getHeight(),Bitmap.Config.ARGB_8888);NativeRaw.renderCapture(raw,reference,DngColor.cameraToSrgb(metadata,r),Double.isFinite(autoEv)?autoEv:0);refMid=ToneMatch.mid(reference);}catch(Exception|LinkageError unavailable){refMid=Double.NaN;}finally{if(reference!=null)reference.recycle();}}
  }
  try{NativeRaw.spectralGraded(raw,context.getAssets(),bitmap,SpectralColor.cameraInput(m),SpectralColor.outputToSrgb(DngColor.toSrgb()),r.filmStock,Math.max(-5,Math.min(5,r.exposureEv)),r.grain,r.halation,r.scanFilm,full,true,cancellation,curveParams(r,m));}catch(Exception e){bitmap.recycle();throw e;}
  double filmMid=ToneMatch.mid(bitmap);if(Double.isFinite(refMid))ToneMatch.apply(bitmap,refMid,filmMid,FilmMeter.offset(context));
  RawStore.audit(context,"spectral-timing.json",new JSONObject(NativeRaw.spectralTiming()).put("gpu",new JSONObject(NativeRaw.spectralStats())));
  return bitmap;
 }
 private static double[] renderParams(EditRecipe r){
  double[] basic={r.exposureEv,r.contrast,r.highlights,r.shadows,r.mode==2?0:r.saturation,r.filmStrength};
  if(r.curveMask()==0)return basic;
  double[] p=java.util.Arrays.copyOf(basic,103);
  System.arraycopy(r.curveData(),0,p,6,97);return p;
 }
 private static double[] curveParams(EditRecipe r,double[] matrix){
  if(r.curveMask()==0)return null;
  double[] p=java.util.Arrays.copyOf(r.curveData(),115);
  System.arraycopy(matrix,0,p,97,9);
  for(int row=0;row<3;row++)System.arraycopy(SpectralColor.TO_ENGINE[row],0,p,106+3*row,3);
  return p;
 }
 void cancelPreview(){generation++;if(previewCancellation!=null)previewCancellation.cancelled=true;if(pending!=null)worker.removeCallbacks(pending);}
 public void preview(Uri source,EditRecipe recipe,PreviewCallback callback){if(closed)return;cancelPreview();final int token=generation;final NativeRaw.Cancellation cancellation=new NativeRaw.Cancellation();previewCancellation=cancellation;final EditRecipe r;try{r=snapshot(source,recipe);}catch(Exception e){callback.unavailable(e.getMessage());return;}if(pending!=null)worker.removeCallbacks(pending);
  pending=()->{if(closed||token!=generation)return;long start=SystemClock.elapsedRealtimeNanos();try{load(source);if(closed||token!=generation)return;Bitmap bitmap=render(r,false,cancellation,Double.NaN);double ms=(SystemClock.elapsedRealtimeNanos()-start)/1e6;String detail=r.mode==3?"Spektrafilm · "+FilmStocks.NAMES[r.filmStock]:r.mode==2?"RAW G · 绿色采样插值":r.mode==1?"胶片研究 01 · "+film.backend:"原色 · ProPhoto 工作域";
   main.post(()->{if(closed||token!=generation)bitmap.recycle();else callback.complete(bitmap,detail+" · "+Math.round(ms)+" ms");});
  }catch(Exception|LinkageError e){main.post(()->{if(!closed&&token==generation)callback.unavailable("显影失败："+e.getMessage());});}};worker.postDelayed(pending,60);
 }
 public void renderPreview(Uri source,EditRecipe r,Callback callback){callback.unavailable("请使用内存预览接口");}
 static synchronized void exportCaptureJpeg(Context context,RawStore.Saved capture,EditRecipe recipe,double autoEv,Callback callback) {
  if(capturePipeline==null) capturePipeline=new RawRenderPipeline(context);
  String name=capture.name.substring(0,capture.name.lastIndexOf('.'))+".jpg";
  capturePipeline.worker.post(()->capturePipeline.writeJpeg(capture.uri,recipe,name,autoEv,callback));
 }
 public void exportJpeg(Uri source,EditRecipe recipe,Callback callback) {
  lifecycle.percent=-1;
  if(closed)return;
  final EditRecipe r;
  try {r=snapshot(source,recipe);}catch(Exception e){callback.unavailable(e.getMessage());return;}
  worker.post(()->writeJpeg(source,r,null,Double.NaN,callback));
 }
 private void writeJpeg(Uri source,EditRecipe r,String captureName,double autoEv,Callback callback) {
  String suffix=r.mode==3?"SPEKTRA":r.mode==2?"G_MONO":r.mode==1?"FILM01":"COLOR";
  String name=captureName!=null?captureName:"JCam_"+System.currentTimeMillis()+"_"+suffix+".jpg";
  Uri output=null;
  File temp=null;
  Bitmap bitmap=null;
  try {
   load(source);
   long start=SystemClock.elapsedRealtimeNanos();
   boolean cameraLook=captureName!=null&&r.mode==0;
   float renderEv=0;
   if(cameraLook){
    int w=metadata.getInt("width"),h=metadata.getInt("height"),flip=metadata.getInt("flip");
    boolean rotated=flip==5||flip==6;
    bitmap=Bitmap.createBitmap(rotated?h:w,rotated?w:h,Bitmap.Config.ARGB_8888);
    renderEv=NativeRaw.renderCapture(raw,bitmap,DngColor.cameraToSrgb(metadata,r),autoEv);
    int[] tone=JpegTone.read(context.getSharedPreferences("preferences",0));
    int[] denoise=JpegDenoise.read(context.getSharedPreferences("preferences",0));
    int[] vignette=JpegVignette.read(context.getSharedPreferences("preferences",0));
    JpegDenoise.apply(bitmap,denoise[0],denoise[1]);
    JpegTone.apply(bitmap,tone[0],tone[1],tone[2]);
    JpegVignette.apply(bitmap,vignette[0]);
   }else bitmap=render(r,true,lifecycle,autoEv);
   temp=File.createTempFile("jcam-export-",".jpg",context.getCacheDir());
   try(OutputStream out=new BufferedOutputStream(new FileOutputStream(temp))) {
    if(!bitmap.compress(Bitmap.CompressFormat.JPEG,95,out))throw new IOException("JPEG 编码失败");
   }
   bitmap.recycle();
   bitmap=null;
   ContentValues values=new ContentValues();
   values.put(MediaStore.Images.Media.DISPLAY_NAME,name);
   values.put(MediaStore.Images.Media.MIME_TYPE,"image/jpeg");
   values.put(MediaStore.Images.Media.RELATIVE_PATH,"Pictures/JCam");
   values.put(MediaStore.Images.Media.IS_PENDING,1);
   ContentResolver resolver=context.getContentResolver();
   output=resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,values);
   if(output==null)throw new IOException("无法建立 JPEG");
   byte[] icc=FilmEngine.asset(context,"srgb.icc");
   if(icc.length>65000)throw new IOException("ICC 尺寸无效");
   try(InputStream in=new BufferedInputStream(new FileInputStream(temp));
       OutputStream out=resolver.openOutputStream(output,"w")) {
    if(out==null)throw new IOException("JPEG 输出不可用");
    JpegProfile.replace(in,out,icc);
   }
   ContentValues done=new ContentValues();
   done.put(MediaStore.Images.Media.IS_PENDING,0);
   if(resolver.update(output,done,null,null)!=1)throw new IOException("JPEG 发布失败");
   JSONObject audit=new JSONObject().put("source",source.toString()).put("output",output.toString()).put("mode",r.mode)
       .put("recipe",r.toJson(source.toString())).put("elapsedMs",(SystemClock.elapsedRealtimeNanos()-start)/1e6)
       .put("embeddedIcc",true).put("sourceUnmodified",true);
   if(cameraLook)audit.put("renderer","s5m2x").put("renderEv",renderEv).put("autoMeter",Double.isFinite(autoEv));
   RawStore.audit(context,"last-render.json",audit);
   if(captureName!=null)android.util.Log.i("JCamCapture","JPEG_SAVED "+name+" source="+source+" output="+output+
       (cameraLook?" renderer=s5m2x ev="+renderEv:""));
   Uri finished=output;
   main.post(()->{if(!closed)callback.complete(finished);});
  } catch(Exception|LinkageError e) {
   if(output!=null)context.getContentResolver().delete(output,null,null);
   if(captureName!=null)android.util.Log.w("JCamCapture","JPEG_FAILED "+name,e);
   main.post(()->{if(!closed)callback.unavailable("导出失败："+e.getMessage());});
  } finally {
   if(raw!=0){
    if(captureName!=null){NativeRaw.close(raw);raw=0;loaded=null;}
    else NativeRaw.dropFull(raw);
   }
   if(bitmap!=null)bitmap.recycle();
   if(temp!=null)temp.delete();
  }
 }
 public void close(){closed=true;lifecycle.cancelled=true;cancelPreview();worker.post(()->{if(raw!=0){NativeRaw.close(raw);raw=0;}thread.quitSafely();});}
}
