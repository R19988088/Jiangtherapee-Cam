package com.prismraw.camera;
import android.content.Context;
import android.os.SystemClock;


import java.nio.*;
import java.io.*;
import java.util.*;
import org.json.*;

/** Small neural color transform sampled once into a 33^3 float LUT.
 * Never run neural inference on the UI or on every viewfinder frame. */
final class FilmEngine {
 static final String MODEL="prism-film-study-01-v1";
 private static FilmEngine instance;
 final float[] lut;final String backend;final JSONObject evidence;
 static synchronized FilmEngine get(Context c)throws Exception{if(instance==null)instance=new FilmEngine(c.getApplicationContext());return instance;}
 static byte[] asset(Context c,String name)throws IOException{try(InputStream in=c.getAssets().open(name);ByteArrayOutputStream o=new ByteArrayOutputStream()){byte[]b=new byte[8192];int n;while((n=in.read(b))>0)o.write(b,0,n);return o.toByteArray();}}
 private FilmEngine(Context c)throws Exception{
  evidence=new JSONObject();int n=33*33*33;float[]reference=new float[n*3];ByteBuffer wb=ByteBuffer.wrap(asset(c,"film-study-01.weights")).order(ByteOrder.LITTLE_ENDIAN);float[]w=new float[675];wb.asFloatBuffer().get(w);float[]hidden=new float[96];
  long start=SystemClock.elapsedRealtimeNanos();int p=0;
  for(int z=0;z<33;z++)for(int y=0;y<33;y++)for(int x=0;x<33;x++){
   float r=x/32f,g=y/32f,b=z/32f;for(int j=0;j<96;j++)hidden[j]=Math.max(0,w[j*3]*r+w[j*3+1]*g+w[j*3+2]*b+w[288+j]);
   for(int k=0;k<3;k++){float v=w[672+k];for(int j=0;j<96;j++)v+=w[384+k*96+j]*hidden[j];reference[p++]=v;}}
  evidence.put("cpuReferenceMs",(SystemClock.elapsedRealtimeNanos()-start)/1e6);float[]chosen=reference;String used="CPU · 神经 LUT";
  evidence.put("htpRequestedAndExecuted",false);evidence.put("runtimePolicy","GPL spectral build; legacy model uses own CPU reference");
  lut=chosen;backend=used;evidence.put("backend",used);evidence.put("model",MODEL);evidence.put("lutSize",33);evidence.put("modelCard",new JSONObject(new String(asset(c,"film-model.json"),"UTF-8")));RawStore.audit(c,"film-runtime.json",evidence);
 }
}
