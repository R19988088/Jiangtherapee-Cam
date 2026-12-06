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

/** Phone-only command line image entry. Independent CPU segmentation, style and Colorfix on package-owned model data. */
public final class NpuInstant {
    static final int W=4096,H=3072,N=W*H;
    public interface BitmapRenderer {Bitmap render(Bitmap input,String preset,File log)throws Exception;}
    static BitmapRenderer renderer;static Bitmap preparedBitmap;
    public static synchronized void processWithRenderer(File input,File output,String preset,BitmapRenderer run)throws Exception{
        renderer=run;try{process(input,output,preset,false,false);}finally{renderer=null;}
    }
    public static synchronized void processBitmapWithRenderer(File input,Bitmap prepared,File output,String preset,BitmapRenderer run)throws Exception{
        renderer=run;preparedBitmap=prepared;try{process(input,output,preset,false,false);}finally{renderer=null;preparedBitmap=null;if(!prepared.isRecycled())prepared.recycle();}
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
        if(!b.hasAlpha())return b;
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
        try(OutputStream out=new FileOutputStream(file)){if(!bitmap.compress(Bitmap.CompressFormat.JPEG,95,out))throw new IOException("PNG write failed");}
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
    public static void clearScratch(File scratch)throws IOException {
        if(java.nio.file.Files.isSymbolicLink(scratch.toPath()))throw new IOException("Unsafe scratch path");File[] files=scratch.listFiles();if(files==null)return;
        java.util.List<String> direct=java.util.Arrays.asList("input.nv12","output.nv12","native.rgb","native.nv12","result.partial.jpg");
        for(File f:files){
            if(f.getName().equals("native.work")){
                if(java.nio.file.Files.isSymbolicLink(f.toPath())||!f.isDirectory())throw new IOException("Unsafe CPU scratch");File[]children=f.listFiles();if(children==null)throw new IOException("Unreadable CPU scratch");
                java.util.List<String> allowed=java.util.Arrays.asList("seg_input.bin","seg","seg.u8","style_input.bin","style","style.u8","image","image.rgb","image.nv12","image.style");
                for(File child:children)if(!allowed.contains(child.getName())||java.nio.file.Files.isSymbolicLink(child.toPath())||!child.isFile())throw new IOException("Unknown CPU scratch file");
                for(File child:children)if(!child.delete())throw new IOException("Cannot release CPU scratch");if(!f.delete())throw new IOException("Cannot release CPU scratch folder");
            }else if(!direct.contains(f.getName())||java.nio.file.Files.isSymbolicLink(f.toPath())||!f.isFile())throw new IOException("Unknown image scratch file");
            else if(!f.delete())throw new IOException("Cannot release image scratch");
        }
        if(!scratch.delete())throw new IOException("Cannot release scratch folder");
    }
    static void process(File input,File output,String preset,boolean untested,boolean keep) throws Exception {
        long start=System.nanoTime();JSONObject report=new JSONObject();JSONObject info=platform();
        if(!input.isFile())throw new IOException("Input image not found: "+input);
        if(output.exists()&&output.list()!=null&&output.list().length!=0)throw new IOException("Output directory must be empty");
        if(!output.isDirectory()&&!output.mkdirs())throw new IOException("Cannot create output directory");
        if(output.getUsableSpace()<250L*1024*1024)throw new IOException("Need at least 250 MiB temporary free space");
        File scratch=new File(output,".work-"+UUID.randomUUID());if(!scratch.mkdir())throw new IOException("Cannot create scratch directory");
        File inNv=new File(scratch,"input.nv12"),outNv=new File(scratch,"native.nv12"),nativeRgb=new File(scratch,"native.rgb"),resultFile=new File(output,"result.jpg"),partial=new File(scratch,"result.partial.jpg");
        report.put("status","started").put("platform",info).put("preset",preset).put("input_sha256",sha(input))
            .put("processing","Three standard LiteRT graphs: mobile person segmentation + original style/Colorfix, package-owned model data")
            .put("image_preparation","Android sRGB decode, EXIF orientation, fast bilinear resize, symmetric padding")
            .put("scope_limit","Package-owned standard LiteRT model graphs compiled on device; physical compatibility verified on original SM8850 only");
        try{
            System.out.println("Preparing image on phone...");Bitmap original=preparedBitmap!=null?preparedBitmap:decode(input);int ow=original.getWidth(),oh=original.getHeight();
            boolean rotated=oh>ow;Bitmap landscape=original;
            if(rotated){Matrix m=new Matrix();m.setRotate(-90);landscape=Bitmap.createBitmap(original,0,0,ow,oh,m,false);}
            double scale=Math.min((double)W/landscape.getWidth(),(double)H/landscape.getHeight());
            int rw=Math.max(2,Math.min(W,(int)Math.rint(landscape.getWidth()*scale/2)*2));
            int rh=Math.max(2,Math.min(H,(int)Math.rint(landscape.getHeight()*scale/2)*2));
            Bitmap resized=Bitmap.createScaledBitmap(landscape,rw,rh,true);
            int left=(W-rw)/2,top=(H-rh)/2;Bitmap canvas;
            if(rw==W&&rh==H){canvas=resized;}else{canvas=Bitmap.createBitmap(W,H,Bitmap.Config.ARGB_8888);
            int[] pixels=new int[rw*rh],row=new int[W];resized.getPixels(pixels,0,rw,0,0,rw,rh);
            for(int y=0;y<H;y++){int sy=reflect(y-top,rh);for(int x=0;x<W;x++)row[x]=pixels[sy*rw+reflect(x-left,rw)];canvas.setPixels(row,0,W,0,y,W,1);}}

            report.put("mapping",new JSONObject().put("original_size",new JSONArray(new int[]{ow,oh}))
                .put("rotated_90_ccw",rotated).put("resize",new JSONArray(new int[]{rw,rh}))
                .put("crop",new JSONArray(new int[]{left,top,left+rw,top+rh})));
            if(original!=canvas)original.recycle();if(landscape!=original&&landscape!=canvas)landscape.recycle();if(resized!=landscape&&resized!=canvas)resized.recycle();
            long prepared=System.nanoTime();report.put("prepare_seconds",(prepared-start)/1e9);
            Bitmap full;
            try {full=renderer.render(canvas,preset,new File(output,"native.log"));}
            finally {canvas.recycle();}
            long rendered=System.nanoTime();report.put("render_seconds",(rendered-prepared)/1e9);
            JSONObject stages=new JSONObject(text(new File(output,"native-stages.json")));
            report.put("native_rgb_sha256",stages.getString("nativeRgbSha256")).put("nativeStages",stages);
            Bitmap crop=Bitmap.createBitmap(full,left,top,rw,rh);if(crop!=full)full.recycle();
            if(rotated){Matrix m=new Matrix();m.setRotate(90);Bitmap t=Bitmap.createBitmap(crop,0,0,crop.getWidth(),crop.getHeight(),m,false);if(t!=crop)crop.recycle();crop=t;}
            Bitmap result=Bitmap.createScaledBitmap(crop,ow,oh,true);report.put("output_rgb_sha256",pixelSha(result));png(result,partial);
            report.put("finish_seconds",(System.nanoTime()-rendered)/1e9);
            if(!partial.renameTo(resultFile))throw new IOException("Cannot publish result JPEG");
            result.recycle();if(crop!=result)crop.recycle();
            if(keep){Files.move(inNv.toPath(),new File(output,"input.nv12").toPath());Files.move(outNv.toPath(),new File(output,"output.nv12").toPath());}
            report.put("status","passed").put("output_sha256",sha(resultFile)).put("stages",new JSONObject().put("segmentation",true).put("style",true).put("colorfix",true).put("bypass",false));
        }catch(Throwable e){report.put("status","failed").put("error",e.toString());throw e;}
        finally{
            clearScratch(scratch);
            report.put("wall_seconds",(System.nanoTime()-start)/1e9);json(new File(output,"report.json"),report);
        }
        System.out.println("Saved "+resultFile);
    }
}
