package com.prismraw.camera;
import android.content.Context;
import android.graphics.Bitmap;
import org.json.JSONObject;
import java.io.*;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import org.tensorflow.lite.Interpreter;
import com.qualcomm.qti.QnnDelegate;

/** One serialized in-memory NPU pipeline; public package-owned runtime/model assets. */
final class InstantNpuRuntime {
 private static final ScheduledExecutorService queue=Executors.newSingleThreadScheduledExecutor();
 private static File root;private static JSONObject manifest;private static Interpreter segmentation;private static QnnDelegate segmentDelegate;private static ByteBuffer segmentIn,segmentOut;private static QnnDelegate colorDelegate;private static Interpreter color;
 private static final QnnDelegate[] styleDelegate=new QnnDelegate[2];private static final Interpreter[] styles=new Interpreter[2];
 private static ByteBuffer styleIn,styleOut,colorIn,colorOut;private static volatile long epoch;private static volatile boolean warming;private static ScheduledFuture<?>idle;
 private static final Map<String, InstantPortableModel> portable = new HashMap<>();
 private static boolean portableCpuOnly;
 static String identity(Context c)throws Exception{return manifest(c).getString("identity");}
 private static JSONObject manifest(Context c)throws Exception{if(manifest==null){try(InputStream in=c.getAssets().open("instant-npu-manifest.json");ByteArrayOutputStream out=new ByteArrayOutputStream()){byte[]b=new byte[8192];int n;while((n=in.read(b))!=-1)out.write(b,0,n);manifest=new JSONObject(new String(out.toByteArray(),StandardCharsets.UTF_8));}}return manifest;}
 private static File install(Context c)throws Exception{
  if(root!=null)return root;JSONObject m=manifest(c),files=m.getJSONObject("files"),nativeFiles=m.getJSONObject("native");File dir=new File(c.getFilesDir(),"instant-npu-v1");dir.mkdirs();
  if(dir.getUsableSpace()<200L*1024*1024)throw new IOException("一瞬加速需要200 MB可用空间");Iterator<String>names=nativeFiles.keys();File libs=new File(c.getApplicationInfo().nativeLibraryDir);
  while(names.hasNext()){String name=names.next();if(!name.matches("lib[A-Za-z0-9_]+\\.so"))throw new IOException("一瞬组件名称无效");if((InstantBackend.qualcomm()||name.equals("libPortableNpuBridge.so"))&&!InstantService.sha(new File(libs,name)).equals(nativeFiles.getJSONObject(name).getString("sha256")))throw new IOException("一瞬组件校验失败");}
  names=files.keys();while(names.hasNext()){
   String name=names.next();if(!name.matches("(high|low|colorfix|segment)\\.tflite"))throw new IOException("NPU模型名称无效");File f=new File(dir,name);JSONObject row=files.getJSONObject(name);if(Files.isSymbolicLink(f.toPath()))throw new IOException("NPU模型路径无效");
   if(!f.isFile()||f.length()!=row.getLong("bytes")||!InstantService.sha(f).equals(row.getString("sha256"))){try(InputStream in=c.getAssets().open("npu/"+name);OutputStream out=new FileOutputStream(f)){byte[]b=new byte[65536];int n;while((n=in.read(b))!=-1)out.write(b,0,n);}if(!InstantService.sha(f).equals(row.getString("sha256")))throw new IOException("NPU模型校验失败");}
  }root=dir;return root;
 }
 private static QnnDelegate delegate(Context c,String name)throws Exception{
  QnnDelegate.Options o=new QnnDelegate.Options();o.setBackendType(QnnDelegate.Options.BackendType.HTP_BACKEND);o.setLibraryPath(new File(c.getApplicationInfo().nativeLibraryDir,"libQnnHtp.so").toString());o.setSkelLibraryDir(c.getApplicationInfo().nativeLibraryDir);o.setHtpPrecision(QnnDelegate.Options.HtpPrecision.HTP_PRECISION_FP16);o.setHtpPerformanceMode(QnnDelegate.Options.HtpPerformanceMode.HTP_PERFORMANCE_BURST);o.setLogLevel(QnnDelegate.Options.LogLevel.LOG_LEVEL_WARN);File cache=new File(c.getCodeCacheDir(),"instant-"+name+"-v1");cache.mkdirs();o.setCacheDir(cache.toString());o.setModelToken("instant-"+name+"-"+manifest(c).getJSONObject("files").getJSONObject(name+".tflite").getString("sha256").substring(0,20));return new QnnDelegate(o);
 }
 private static Interpreter interpreter(String name,QnnDelegate d)throws Exception{File f=new File(root,name+".tflite");MappedByteBuffer b;try(FileInputStream in=new FileInputStream(f)){b=in.getChannel().map(FileChannel.MapMode.READ_ONLY,0,f.length());}return new Interpreter(b,new Interpreter.Options().setUseXNNPACK(false).setNumThreads(4).addDelegate(d));}
 private static boolean hasBinaryCache(Context c,String name){File[]files=new File(c.getCodeCacheDir(),"instant-"+name+"-v1").listFiles();if(files!=null)for(File f:files)if(f.getName().matches("qnn_binary_[0-9]+\\.bin")&&f.length()>100000)return true;return false;}
 private static void color(Context c)throws Exception{boolean cached=hasBinaryCache(c,"colorfix");colorDelegate=delegate(c,"colorfix");color=interpreter("colorfix",colorDelegate);if(!cached){color.run(buffer(544*544*8),buffer(544*544*3));color.close();colorDelegate.close();colorDelegate=delegate(c,"colorfix");color=interpreter("colorfix",colorDelegate);}}
 private static void style(Context c,String preset,int i)throws Exception{boolean cached=hasBinaryCache(c,preset);styleDelegate[i]=delegate(c,preset);styles[i]=interpreter(preset,styleDelegate[i]);if(!cached){styles[i].run(buffer(280*216*64),buffer(1120*864*3));styles[i].close();styleDelegate[i].close();styleDelegate[i]=delegate(c,preset);styles[i]=interpreter(preset,styleDelegate[i]);}}
 private static ByteBuffer buffer(int floats){return ByteBuffer.allocateDirect(floats*4).order(ByteOrder.nativeOrder());}
 private static boolean ensure(Context c,String preset)throws Exception{
  install(c);boolean reused=segmentation!=null&&color!=null&&styles[preset.equals("low")?1:0]!=null;
  PortableNpuNative.identity();if(segmentation==null){boolean cached=hasBinaryCache(c,"segment");segmentDelegate=delegate(c,"segment");segmentation=interpreter("segment",segmentDelegate);if(!cached){segmentation.run(buffer(256*256*3),buffer(256*256));segmentation.close();segmentDelegate.close();segmentDelegate=delegate(c,"segment");segmentation=interpreter("segment",segmentDelegate);}segmentIn=buffer(256*256*3);segmentOut=buffer(256*256);}
  if(color==null){color(c);colorIn=buffer(544*544*8);colorOut=buffer(544*544*3);styleIn=buffer(280*216*64);styleOut=buffer(1120*864*3);}
  int i=preset.equals("low")?1:0;if(styles[i]==null)style(c,preset,i);return reused;
 }
 static JSONObject cacheState(Context c){JSONObject o=new JSONObject();try{o.put("htpLoaded",segmentation!=null||color!=null||styles[0]!=null||styles[1]!=null).put("segmentCached",hasBinaryCache(c,"segment")).put("colorCached",hasBinaryCache(c,"colorfix")).put("highCached",hasBinaryCache(c,"high")).put("lowCached",hasBinaryCache(c,"low")).put("qualcomm",InstantBackend.qualcomm());}catch(Exception ignored){}return o;}
 static boolean ready(String preset){return !warming&&segmentation!=null&&color!=null&&styles[preset.equals("low")?1:0]!=null;}
 static synchronized void warm(Context context,String preset){if(!InstantBackend.qualcomm()||InstantBackend.requested(context).equals("cpu")||warming)return;warming=true;Context c=context.getApplicationContext();queue.execute(()->{long start=System.nanoTime();try{ensure(c,preset);armIdle();}catch(Throwable e){close();android.util.Log.w("JCamNpu","Warmup failed",e);}finally{warming=false;try{RawStore.audit(c,"instant-npu-prepare.json",new JSONObject().put("seconds",(System.nanoTime()-start)/1e9).put("ready",styles[preset.equals("low")?1:0]!=null));}catch(Exception ignored){}}});}
 static void cancel(){epoch++;}
 private static void check(long expected)throws IOException{if(epoch!=expected||Thread.currentThread().isInterrupted())throw new IOException("处理已中断");}
 private static void close(){for(InstantPortableModel model:portable.values())model.close();portable.clear();for(int i=0;i<2;i++){if(styles[i]!=null)styles[i].close();styles[i]=null;if(styleDelegate[i]!=null)styleDelegate[i].close();styleDelegate[i]=null;}if(color!=null)color.close();color=null;if(colorDelegate!=null)colorDelegate.close();colorDelegate=null;if(segmentation!=null)segmentation.close();segmentation=null;if(segmentDelegate!=null)segmentDelegate.close();segmentDelegate=null;segmentIn=segmentOut=null;styleIn=styleOut=colorIn=colorOut=null;}
 private static void armIdle(){if(idle!=null)idle.cancel(false);idle=queue.schedule(InstantNpuRuntime::close,600,TimeUnit.SECONDS);}
 private static boolean ensurePortable(Context c, boolean cpuOnly) throws Exception {
  if (segmentIn != null && !portable.isEmpty() && portableCpuOnly == cpuOnly) return true;
  close();
  install(c);
  PortableNpuNative.identity();
  portableCpuOnly = cpuOnly;
  segmentIn = buffer(256*256*3);
  segmentOut = buffer(256*256);
  styleIn = buffer(280*216*64);
  styleOut = buffer(1120*864*3);
  colorIn = buffer(544*544*8);
  colorOut = buffer(544*544*3);
  return false;
 }
 private static String infer(Context c, String name, Interpreter htp, ByteBuffer in, ByteBuffer out,
                             boolean portableBackend) throws IOException {
  if (!portableBackend) {
   in.rewind();
   out.rewind();
   htp.run(in, out);
   return "htp";
  }
  InstantPortableModel model = portable.computeIfAbsent(name, key ->
      new InstantPortableModel(c, new File(root, key + ".tflite"), portableCpuOnly));
  return model.run(in, out);
 }
 static Bitmap render(Context context,Bitmap input,String preset,File log,boolean cpuOnly)throws Exception{
  Context c=context.getApplicationContext();long expected=epoch;Future<Bitmap>future=queue.submit(()->{
   if(idle!=null)idle.cancel(false);
   check(expected);
   try {
    if (!cpuOnly && InstantBackend.qualcomm()) {
     try {
      if (!portable.isEmpty()) close();
      return renderJob(c,input,preset,log,false,false,expected);
     } catch (Exception | LinkageError | OutOfMemoryError failure) {
      check(expected);
      android.util.Log.w("JCamInstant","HTP failed, retrying the same image",failure);
      close();
     }
    }
    return renderJob(c,input,preset,log,true,cpuOnly,expected);
   } finally {
    armIdle();
   }
  });
  try{return future.get(600,TimeUnit.SECONDS);}
  catch(ExecutionException e){
   Throwable failure=e.getCause();
   if(failure instanceof Exception)throw (Exception)failure;
   throw new IOException("一瞬推理未完成",failure);
  }
  catch(InterruptedException | TimeoutException e){
   cancel();
   // Wait until the worker releases the shared Bitmap before the caller recycles it.
   boolean interrupted=e instanceof InterruptedException;
   try{
    while(true){
     try{Bitmap unused=future.get();unused.recycle();break;}
     catch(InterruptedException again){interrupted=true;}
     catch(ExecutionException ignored){break;}
    }
   }finally{if(interrupted)Thread.currentThread().interrupt();}
   throw new IOException("一瞬推理已中断",e);
  }
 }
 private static Bitmap renderJob(Context c, Bitmap input, String preset, File log, boolean portableBackend,
                                 boolean cpuOnly, long expected) throws Exception {
   long setup=System.nanoTime();boolean reused=portableBackend?ensurePortable(c,cpuOnly):ensure(c,preset);double setupSeconds=(System.nanoTime()-setup)/1e9;check(expected);long job=0,begin=System.nanoTime();
   try{
    Files.write(log.toPath(),(PortableNpuNative.identity()+"\nNPU_JOB_BEGIN\n").getBytes(StandardCharsets.UTF_8));
    job=PortableNpuNative.beginBitmap(input,segmentIn);check(expected);long t=System.nanoTime();
    String segmentBackend=infer(c,"segment",segmentation,segmentIn,segmentOut,portableBackend);
    double segSeconds=(System.nanoTime()-t)/1e9;PortableNpuNative.mask(job,segmentOut,styleIn);check(expected);t=System.nanoTime();
    String styleBackend=infer(c,preset,styles[preset.equals("low")?1:0],styleIn,styleOut,portableBackend);
    double styleSeconds=(System.nanoTime()-t)/1e9;PortableNpuNative.style(job,styleOut);double cfSeconds=0;
    Set<String> colorBackends=new LinkedHashSet<>();
    double[] tileMs=new double[48];
    for(int tile=0;tile<48;tile++){check(expected);PortableNpuNative.tileInput(job,tile,colorIn);t=System.nanoTime();colorBackends.add(infer(c,"colorfix",color,colorIn,colorOut,portableBackend));double tileWall=(System.nanoTime()-t)/1e6;tileMs[tile]=tileWall;cfSeconds+=tileWall/1e3;PortableNpuNative.tileOutput(job,tile,colorOut);}
    check(expected);Bitmap result=Bitmap.createBitmap(4096,3072,Bitmap.Config.ARGB_8888);PortableNpuNative.finishBitmap(job,result);JSONObject stats=new JSONObject(PortableNpuNative.stats(job));stats.put("segmentationSeconds",segSeconds).put("segmentationModel","mediapipe-selfie-standard").put("styleSeconds",styleSeconds).put("colorfixInferenceSeconds",cfSeconds).put("pipelineSeconds",(System.nanoTime()-begin)/1e9).put("setupSeconds",setupSeconds).put("modelsReused",reused).put("maskRetained",true);
    stats.put("segmentationBackend",segmentBackend).put("styleBackend",styleBackend)
        .put("colorfixBackends",new org.json.JSONArray(colorBackends));
    double[] sortedTiles=tileMs.clone();java.util.Arrays.sort(sortedTiles);
    stats.put("colorfixTiles",48).put("colorfixTileMinMs",sortedTiles[0]).put("colorfixTileMedianMs",sortedTiles[24]).put("colorfixTileMaxMs",sortedTiles[47]).put("colorfixTileFirstMs",tileMs[0]).put("colorfixTileSecondMs",tileMs[1]).put("idleCloseSeconds",600);
    android.util.Log.i("JCamInstant","48 tiles completed: "+stats);
    Files.write(new File(log.getParentFile(),"native-stages.json").toPath(),stats.toString(2).getBytes(StandardCharsets.UTF_8));Files.write(log.toPath(),(PortableNpuNative.identity()+"\nNPU_PIPELINE_COMPLETE tiles=48 segmentation="+segmentBackend+" style="+styleBackend+" colorfix="+colorBackends+"\n"+stats.toString()+"\n").getBytes(StandardCharsets.UTF_8));check(expected);return result;
   }finally{if(job!=0)PortableNpuNative.release(job);}
 }
}
