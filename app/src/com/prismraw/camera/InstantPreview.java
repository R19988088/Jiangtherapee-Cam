package com.prismraw.camera;

import android.content.Context;
import android.graphics.*;
import android.os.Build;
import android.util.Log;
import android.view.TextureView;
import android.view.View;
import android.widget.ImageView;
import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Color-only live approximation. No image reader buffers or final model results are modified. */
final class InstantPreview {
 private static JSONObject manifest;private static final HashMap<String,Bitmap>luts=new HashMap<>();
 private static JSONObject manifest(Context c)throws Exception{if(manifest==null){try(InputStream in=c.getAssets().open("instant-preview/manifest.json");ByteArrayOutputStream out=new ByteArrayOutputStream()){byte[]b=new byte[4096];int n;while((n=in.read(b))!=-1)out.write(b,0,n);manifest=new JSONObject(new String(out.toByteArray(),StandardCharsets.UTF_8));}}return manifest;}
 private static Bitmap lut(Context c,String preset)throws Exception{Bitmap b=luts.get(preset);if(b==null){try(InputStream in=c.getAssets().open("instant-preview/"+manifest(c).getJSONObject(preset).getString("file"))){BitmapFactory.Options options=new BitmapFactory.Options();options.inScaled=false;options.inPreferredConfig=Bitmap.Config.ARGB_8888;b=BitmapFactory.decodeStream(in,null,options);}if(b==null||b.getWidth()!=289||b.getHeight()!=17)throw new IOException("Preview LUT dimensions");luts.put(preset,b);}return b;}
 static String apply(View view,String preset){if(view==null)return"none";try{if(Build.VERSION.SDK_INT>=31)view.setRenderEffect(null);if(view instanceof ImageView)((ImageView)view).clearColorFilter();if(view instanceof TextureView)((TextureView)view).setLayerPaint(null);if(preset==null||preset.isEmpty())return"none";if(!preset.equals("high")&&!preset.equals("low"))throw new IllegalArgumentException("preview preset");if(Build.VERSION.SDK_INT>=33){Api33.apply(view,lut(view.getContext(),preset));return"agsl_lut";}}catch(Exception|LinkageError e){Log.w("JCamPreview","GPU LUT unavailable; use simple preview",e);}if(preset==null||preset.isEmpty())return"none";try{JSONArray a=manifest(view.getContext()).getJSONObject(preset).getJSONArray("colorMatrix");float[]values=new float[20];for(int i=0;i<20;i++)values[i]=(float)a.getDouble(i);ColorMatrixColorFilter filter=new ColorMatrixColorFilter(values);if(view instanceof ImageView)((ImageView)view).setColorFilter(filter);else if(view instanceof TextureView){Paint paint=new Paint();paint.setColorFilter(filter);((TextureView)view).setLayerPaint(paint);}return"color_matrix";}catch(Exception e){Log.w("JCamPreview","Preview unavailable",e);return"none";}}
 static void exposure(View view,float value){if(Build.VERSION.SDK_INT>=33)Api33.exposure(view,value);}
 static boolean factory(View view){if(Build.VERSION.SDK_INT<33)return false;File f=new File(view.getContext().getFilesDir(),"instant-preview-factory.png");if(!f.isFile())return false;Bitmap b=BitmapFactory.decodeFile(f.getPath());if(b==null||b.getWidth()!=289||b.getHeight()!=17){if(b!=null)b.recycle();return false;}Api33.apply(view,b);return true;}
 @android.annotation.TargetApi(33) private static final class Api33 {
  private static final String SOURCE="uniform shader content; uniform shader colorLut; uniform float exposureGain; half4 main(float2 p) { half4 s=content.eval(p); float3 rgb=clamp(float3(s.rgb)/max(float(s.a),0.0001),0.0,1.0); float r=rgb.r*16.0; float g=rgb.g*16.0; float b=rgb.b*16.0; float lo=floor(b); float hi=min(lo+1.0,16.0); float3 a=float3(colorLut.eval(float2(lo*17.0+r+0.5,g+0.5)).rgb); float3 z=float3(colorLut.eval(float2(hi*17.0+r+0.5,g+0.5)).rgb); return half4(clamp(mix(a,z,fract(b))*exposureGain,0.0,1.0)*float(s.a),s.a); }";
  private static final WeakHashMap<View,RuntimeShader>active=new WeakHashMap<>();
  static void exposure(View view,float value){RuntimeShader s=active.get(view);if(s!=null){s.setFloatUniform("exposureGain",value);view.setRenderEffect(RenderEffect.createRuntimeShaderEffect(s,"content"));view.invalidate();}}
  static void apply(View view,Bitmap bitmap){BitmapShader lookup=new BitmapShader(bitmap,Shader.TileMode.CLAMP,Shader.TileMode.CLAMP);lookup.setFilterMode(BitmapShader.FILTER_MODE_LINEAR);RuntimeShader shader=new RuntimeShader(SOURCE);shader.setFloatUniform("exposureGain",1f);active.put(view,shader);shader.setInputShader("colorLut",lookup);view.setRenderEffect(RenderEffect.createRuntimeShaderEffect(shader,"content"));}
 }
 static final class Stats {
  private final float[]intervals=new float[2000];private String preset="",backend="none";private long started,last,frames;private int count;
  void start(Context c,String value,String renderer){value=value==null?"":value;if(value.equals(preset)&&renderer.equals(backend))return;stop(c);preset=value;backend=renderer;if(!value.isEmpty()){started=System.nanoTime();Log.i("JCamPreview","START preset="+preset+" backend="+backend+" preview_neural_runs=0");}}
  void frame(){if(preset.isEmpty())return;long now=System.nanoTime();if(last!=0){intervals[count%intervals.length]=(now-last)/1e6f;count++;}last=now;frames++;}
  void stop(Context c){if(!preset.isEmpty()){try{int size=Math.min(count,intervals.length);float[]copy=Arrays.copyOf(intervals,size);Arrays.sort(copy);int over=0;for(float v:copy)if(v>50)over++;JSONObject value=new JSONObject().put("preset",preset).put("backend",backend).put("frames",frames).put("seconds",(System.nanoTime()-started)/1e9).put("intervalsMeasured",size).put("neuralRunsPerPreviewFrame",0).put("measurement","SurfaceTexture callback intervals while approximate GPU look is selected; UI render cost is separately in gfxinfo");if(size>0)value.put("medianMs",copy[size/2]).put("p95Ms",copy[Math.min(size-1,(int)Math.ceil(size*.95)-1)]).put("maximumMs",copy[size-1]).put("intervalsOver50Ms",over);RawStore.audit(c,"instant-preview-look.json",value);Log.i("JCamPreview","SUMMARY "+value.toString());}catch(Exception ignored){}}preset="";backend="none";last=started=frames=0;count=0;}
 }
}
