package org.local.leicainstant;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorSpace;
import android.graphics.Matrix;
import android.media.ExifInterface;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Phone-only command line image entry. All inference remains in the supplied original ARM64 library. */
public final class Instant {
    static final int W=4096,H=3072,N=W*H;
    static final String SUCCESS="STAGES segmentation=1 style=1 colorfix=1 bypass=0";
    static File root;
        static File identityLauncher;
    public interface NativeExecutor {int execute(File log,String... argv)throws Exception;}
    static NativeExecutor executor;
    public static synchronized void processWithExecutor(File runtimeRoot,File launcher,File input,File output,String preset,NativeExecutor run)throws Exception {
        root=runtimeRoot.getCanonicalFile();identityLauncher=launcher;executor=run;
        try{process(input,output,preset,false,false);}finally{executor=null;}
    }
    static String sha(File f) throws Exception {
        MessageDigest d=MessageDigest.getInstance("SHA-256");byte[] b=new byte[65536];
        try(InputStream in=new FileInputStream(f)){int n;while((n=in.read(b))!=-1)d.update(b,0,n);}
        StringBuilder s=new StringBuilder();for(byte v:d.digest())s.append(String.format(Locale.ROOT,"%02x",v&255));return s.toString();
    }
    static String text(File f) throws Exception {return new String(Files.readAllBytes(f.toPath()),StandardCharsets.UTF_8);}
    static void json(File f,JSONObject obj) throws Exception {
        try(OutputStream out=new FileOutputStream(f)){out.write(obj.toString(2).getBytes(StandardCharsets.UTF_8));}
    }
    static String prop(String key) throws Exception {
        Process p=new ProcessBuilder("/system/bin/getprop",key).start();
        ByteArrayOutputStream buffer=new ByteArrayOutputStream();byte[] bytes=new byte[256];int n;
        try(InputStream in=p.getInputStream()){while((n=in.read(bytes))!=-1)buffer.write(bytes,0,n);}
        String s=new String(buffer.toByteArray(),StandardCharsets.UTF_8).trim();
        if(p.waitFor()!=0)throw new IOException("getprop failed");return s;
    }
    static JSONObject platform() throws Exception {
        JSONObject info=new JSONObject();
        for(String k:new String[]{"ro.product.device","ro.product.model","ro.soc.model","ro.product.cpu.abi","ro.build.version.sdk","ro.build.version.incremental"})info.put(k,prop(k));
        return info;
    }
    static void check(JSONObject info,boolean untested) throws Exception {
        if(!info.getString("ro.product.cpu.abi").equals("arm64-v8a")||info.getInt("ro.build.version.sdk")<29)
            throw new IOException("Requires ARM64 Android 10 or newer");
        if(!untested&&!info.getString("ro.soc.model").equals("SM8850"))
            throw new IOException("Only SM8850 / HTP V81 is currently verified. This is "+info.getString("ro.soc.model")+
                ". --allow-untested permits a research attempt; successful numerical self-test is still required.");
        File manifest=new File(root,"SHA256SUMS.txt");
        for(String line:text(manifest).split("\\n")){
            if(line.isEmpty())continue;
            if(line.length()<67||!line.substring(64,66).equals("  "))throw new IOException("Malformed manifest");
            File target=new File(root,line.substring(66));
            if(!target.getCanonicalPath().startsWith(root.getCanonicalPath()+File.separator)){
                String relative=line.substring(66),nativeName=null;
                if(relative.equals("instant_runner"))nativeName="libjcam_instant_runner.so";
                else if(relative.equals("runtime_probe"))nativeName="libjcam_instant_probe.so";
                else if(relative.matches("(lib|dsp)/lib[A-Za-z0-9_+.-]+\\.so"))nativeName=relative.endsWith("/libc++_shared.so")?"libjcam_instant_c++_shared.so":new File(relative).getName();
                if(identityLauncher==null||nativeName==null||!target.getCanonicalFile().equals(new File(identityLauncher.getParentFile(),nativeName).getCanonicalFile()))throw new IOException("Unsafe manifest path");
            }
            if(!target.isFile()||!sha(target).equals(line.substring(0,64)))throw new IOException("Missing or changed package file: "+line.substring(66));
        }
    }
    static int run(File log,String... argv) throws Exception {
        if(executor!=null)return executor.execute(log,argv);
        java.util.ArrayList<String> command=new java.util.ArrayList<>();
        if(identityLauncher!=null)command.add(identityLauncher.getAbsolutePath());
        java.util.Collections.addAll(command,argv);
        Process p=new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log).start();
        if(!p.waitFor(150,TimeUnit.SECONDS)){p.destroyForcibly();p.waitFor();throw new IOException("Phone processing timed out");}
        return p.exitValue();
    }
    static Bitmap decode(File input) throws Exception {
        BitmapFactory.Options bounds=new BitmapFactory.Options();bounds.inJustDecodeBounds=true;BitmapFactory.decodeFile(input.toString(),bounds);
        if(bounds.outWidth<=0||bounds.outHeight<=0||(long)bounds.outWidth*bounds.outHeight>40000000L)
            throw new IOException("Unsupported image or more than 40 megapixels");
        BitmapFactory.Options options=new BitmapFactory.Options();options.inPreferredConfig=Bitmap.Config.ARGB_8888;
        options.inPreferredColorSpace=ColorSpace.get(ColorSpace.Named.SRGB);
        Bitmap b=BitmapFactory.decodeFile(input.toString(),options);if(b==null)throw new IOException("Image decoding failed");
        Matrix m=new Matrix();int orientation=1;
        try{orientation=new ExifInterface(input.toString()).getAttributeInt(ExifInterface.TAG_ORIENTATION,1);}catch(IOException ignored){}
        switch(orientation){
            case 2:m.setScale(-1,1);break;
            case 3:m.setRotate(180);break;
            case 4:m.setScale(1,-1);break;
            case 5:m.setRotate(90);m.postScale(-1,1);break;
            case 6:m.setRotate(90);break;
            case 7:m.setRotate(-90);m.postScale(-1,1);break;
            case 8:m.setRotate(-90);break;
        }
        if(!m.isIdentity()){Bitmap oriented=Bitmap.createBitmap(b,0,0,b.getWidth(),b.getHeight(),m,false);if(oriented!=b)b.recycle();b=oriented;}
        Bitmap opaque=Bitmap.createBitmap(b.getWidth(),b.getHeight(),Bitmap.Config.ARGB_8888);
        Canvas c=new Canvas(opaque);c.drawColor(Color.WHITE);c.drawBitmap(b,0,0,null);b.recycle();return opaque;
    }
    static int reflect(int x,int size){int p=Math.floorMod(x,2*size);return p<size?p:2*size-1-p;}
    static int roundClamp(float x){return Math.min(255,Math.max(0,(int)Math.rint((double)x)));}
    static byte[] nv12(Bitmap bitmap){
        int[] row=new int[W];byte[] yuv=new byte[N*3/2];
        for(int y=0;y<H;y++){
            bitmap.getPixels(row,0,W,0,y,W,1);
            for(int x=0;x<W;x++){
                int p=row[x];float r=(p>>16)&255,g=(p>>8)&255,b=p&255;
                yuv[y*W+x]=(byte)roundClamp(.299f*r+.587f*g+.114f*b);
                if((y&1)==0&&(x&1)==0){int a=N+(y/2)*W+x;
                    yuv[a]=(byte)roundClamp(-.169f*r-.331f*g+.5f*b+128f);
                    yuv[a+1]=(byte)roundClamp(.5f*r-.419f*g-.081f*b+128f);
                }
            }
        }
        return yuv;
    }
    static Bitmap fromNv12(byte[] a) throws Exception {
        if(a.length!=N*3/2)throw new IOException("Invalid NV12 output length");
        Bitmap b=Bitmap.createBitmap(W,H,Bitmap.Config.ARGB_8888);int[] row=new int[W];
        for(int y=0;y<H;y++){
            for(int x=0;x<W;x++){
                float l=a[y*W+x]&255,u=(a[N+y/2*W+(x&~1)]&255)-128,v=(a[N+y/2*W+(x&~1)+1]&255)-128;
                row[x]=0xff000000|(roundClamp(l+1.403f*v)<<16)|(roundClamp(l-.714f*v-.343f*u)<<8)|roundClamp(l+1.770f*u);
            }
            b.setPixels(row,0,W,0,y,W,1);
        }
        return b;
    }
    static void png(Bitmap bitmap,File file) throws Exception {
        try(OutputStream out=new FileOutputStream(file)){if(!bitmap.compress(Bitmap.CompressFormat.PNG,100,out))throw new IOException("PNG write failed");}
    }
    static String pixelSha(Bitmap b) throws Exception {
        MessageDigest d=MessageDigest.getInstance("SHA-256");int w=b.getWidth();int[] pixels=new int[w];byte[] rgb=new byte[w*3];
        for(int y=0;y<b.getHeight();y++){
            b.getPixels(pixels,0,w,0,y,w,1);
            for(int x=0;x<w;x++){int p=pixels[x];rgb[x*3]=(byte)(p>>16);rgb[x*3+1]=(byte)(p>>8);rgb[x*3+2]=(byte)p;}
            d.update(rgb);
        }
        StringBuilder s=new StringBuilder();for(byte v:d.digest())s.append(String.format(Locale.ROOT,"%02x",v&255));return s.toString();
    }
    static void process(File input,File output,String preset,boolean untested,boolean keep) throws Exception {
        long start=System.nanoTime();JSONObject report=new JSONObject();JSONObject info=platform();check(info,untested);
        if(!input.isFile())throw new IOException("Input image not found: "+input);
        if(output.exists()&&output.list()!=null&&output.list().length!=0)throw new IOException("Output directory must be empty");
        if(!output.isDirectory()&&!output.mkdirs())throw new IOException("Cannot create output directory");
        if(output.getUsableSpace()<250L*1024*1024)throw new IOException("Need at least 250 MiB temporary free space");
        File scratch=new File(output,".work-"+UUID.randomUUID());if(!scratch.mkdir())throw new IOException("Cannot create scratch directory");
        File inNv=new File(scratch,"input.nv12"),outNv=new File(scratch,"output.nv12"),resultFile=new File(output,"result.png"),partial=new File(scratch,"result.partial.png");
        report.put("status","started").put("platform",info).put("preset",preset).put("input_sha256",sha(input))
            .put("processing","Original segmentation + StyleTrans + Colorfix, phone-only single image replay")
            .put("image_preparation","Android sRGB decode, EXIF orientation, Pillow-compatible RGB Lanczos-3, symmetric padding")
            .put("scope_limit","Qualcomm OpenCL/FastRPC drivers required; HTP V81 models; full RAW capture pipeline excluded");
        try{
            System.out.println("Preparing image on phone...");Bitmap original=decode(input);int ow=original.getWidth(),oh=original.getHeight();
            boolean rotated=oh>ow;Bitmap landscape=original;
            if(rotated){Matrix m=new Matrix();m.setRotate(-90);landscape=Bitmap.createBitmap(original,0,0,ow,oh,m,false);}
            double scale=Math.min((double)W/landscape.getWidth(),(double)H/landscape.getHeight());
            int rw=Math.max(2,Math.min(W,(int)Math.rint(landscape.getWidth()*scale/2)*2));
            int rh=Math.max(2,Math.min(H,(int)Math.rint(landscape.getHeight()*scale/2)*2));
            Bitmap resized=Lanczos.resize(landscape,rw,rh);
            int left=(W-rw)/2,top=(H-rh)/2;Bitmap canvas=Bitmap.createBitmap(W,H,Bitmap.Config.ARGB_8888);
            int[] pixels=new int[rw*rh],row=new int[W];resized.getPixels(pixels,0,rw,0,0,rw,rh);
            for(int y=0;y<H;y++){int sy=reflect(y-top,rh);for(int x=0;x<W;x++)row[x]=pixels[sy*rw+reflect(x-left,rw)];canvas.setPixels(row,0,W,0,y,W,1);}
            png(original,new File(output,"input_srgb.png"));
            report.put("mapping",new JSONObject().put("original_size",new JSONArray(new int[]{ow,oh}))
                .put("rotated_90_ccw",rotated).put("resize",new JSONArray(new int[]{rw,rh}))
                .put("crop",new JSONArray(new int[]{left,top,left+rw,top+rh})));
            original.recycle();if(landscape!=original)landscape.recycle();if(resized!=landscape)resized.recycle();
            try(OutputStream s=new FileOutputStream(inNv)){s.write(nv12(canvas));}canvas.recycle();
            report.put("nv12_input_sha256",sha(inNv));System.out.println("Running original segmentation, style and Colorfix...");
            int code=run(new File(output,"native.log"),"/system/bin/timeout","120","/system/bin/sh",new File(root,"run.sh").toString(),
                inNv.toString(),outNv.toString(),"4096","3072",preset.equals("low")?"300":"200",preset.equals("low")?"3000":"5500");
            String log=text(new File(output,"native.log"));report.put("native_exit",code);
            if(code!=0||!log.contains(SUCCESS)||!log.contains("styletrans_"+preset+".minn"))throw new IOException("Original stages incomplete. See native.log; no result saved.");
            report.put("nv12_output_sha256",sha(outNv));Bitmap full=fromNv12(Files.readAllBytes(outNv.toPath()));
            Bitmap crop=Bitmap.createBitmap(full,left,top,rw,rh);if(crop!=full)full.recycle();
            if(rotated){Matrix m=new Matrix();m.setRotate(90);Bitmap t=Bitmap.createBitmap(crop,0,0,crop.getWidth(),crop.getHeight(),m,false);if(t!=crop)crop.recycle();crop=t;}
            Bitmap result=Lanczos.resize(crop,ow,oh);report.put("output_rgb_sha256",pixelSha(result));png(result,partial);
            if(!partial.renameTo(resultFile))throw new IOException("Cannot publish result PNG");
            result.recycle();if(crop!=result)crop.recycle();
            if(keep){Files.move(inNv.toPath(),new File(output,"input.nv12").toPath());Files.move(outNv.toPath(),new File(output,"output.nv12").toPath());}
            report.put("status","passed").put("output_sha256",sha(resultFile)).put("stages",new JSONObject().put("segmentation",true).put("style",true).put("colorfix",true).put("bypass",false));
        }catch(Throwable e){report.put("status","failed").put("error",e.toString());throw e;}
        finally{
            for(File f:new File[]{inNv,outNv,partial})if(f.exists())f.delete();scratch.delete();
            report.put("wall_seconds",(System.nanoTime()-start)/1e9);json(new File(output,"report.json"),report);
        }
        System.out.println("Saved "+resultFile);
    }
}
