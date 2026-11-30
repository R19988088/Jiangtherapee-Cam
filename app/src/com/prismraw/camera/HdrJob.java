package com.prismraw.camera;

import android.content.*;
import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.MediaStore;
import org.json.*;
import java.io.*;
import java.nio.file.Files;
import java.util.*;

final class HdrJob {
    private final Context context;
    interface Listener { void status(String text,int done,int total); }
    private final Listener listener;
    volatile boolean cancelled;
    HdrJob(Context context,Listener listener){
        this.context=context.getApplicationContext();
        this.listener=listener;
    }
    private static native double[] merge(AssetManager assets,String dir,int w,int h,int flip,int[] phase,
            double[] matrices,double[] display,double[] exposures,Bitmap bitmap)throws IOException;
    private static long now(){return SystemClock.elapsedRealtimeNanos();}
    private static double elapsed(long t){return (now()-t)/1e9;}
    private void check()throws IOException{if(cancelled)throw new IOException("已取消合成");}

    Uri run(ArrayList<Uri> inputs,long[] times,int[] iso,long captureStart)throws Exception {
        int count=inputs==null?0:inputs.size();
        int group=count/3;
        if((count!=3 && count!=9) || new HashSet<>(inputs).size()!=count ||
            times==null || times.length!=count || iso==null || iso.length!=count)throw new IOException("需要完整的三档包围曝光 DNG");
        double[] ratios=new double[count];
        for(int i=0;i<count;i++){
            if(times[i]<=0 || iso[i]<=0)throw new IOException("缺少实测曝光参数");
            ratios[i]=(times[i]*(double)iso[i])/(times[0]*(double)iso[0]);
            if(i%group!=0 && Math.abs(ratios[i]/ratios[i-i%group]-1)>.05)throw new IOException("同档连拍的实际曝光偏差超过 5%");
            if(i>0 && i%group==0 && ratios[i]<1.15*ratios[i-1])throw new IOException("原始 DNG 的曝光差不足");
        }
        long start=now();
        System.loadLibrary("prism_hdr");
        long firstId=ContentUris.parseId(inputs.get(0));
        String outputName="JCam_"+firstId+"_HDR.jpg";
        ContentResolver resolver=context.getContentResolver();
        // A rescheduled job may have published just before Android stopped its process.
        Uri collection=MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        String match="relative_path=? AND _display_name=?";
        String[] args={"Pictures/JCam/",outputName};
        File folder=new File(context.getCacheDir(),"hdr-job-"+firstId);
        try(android.database.Cursor prior=resolver.query(MediaStore.setIncludePending(collection),
                new String[]{"_id","is_pending"},match,args,null)){
            if(prior!=null)while(prior.moveToNext()){
                Uri existing=ContentUris.withAppendedId(collection,prior.getLong(0));
                if(prior.getInt(1)==0){clearFolder(folder);return existing;}
                resolver.delete(existing,null,null);
            }
        }
        if(!folder.isDirectory()&&!folder.mkdir())throw new IOException("无法建立 HDR 临时目录");
        File jpeg=new File(folder,"render.jpg");Bitmap bitmap=null;
        Uri uri=null;boolean published=false;
        int w=0,h=0,flip=0;int[] phase=null;
        double[] matrices=new double[27];double maxMatrixDelta=0;
        try{
            for(int i=0;i<count;i++){
                check();listener.status("读取包围曝光原片",i,count);
                try(ParcelFileDescriptor fd=resolver.openFileDescriptor(inputs.get(i),"r")){
                    if(fd==null)throw new IOException("无法打开 DNG");
                    long raw=NativeRaw.open(fd.getFd());
                    try{
                        JSONObject meta=new JSONObject(NativeRaw.metadata(raw));
                        if(i==0){
                            w=meta.getInt("width");h=meta.getInt("height");flip=meta.getInt("flip");
                            if(folder.getUsableSpace()<4L*count*w*h+32L*1024*1024)throw new IOException("HDR 临时存储空间不足");
                        }else if(meta.getInt("width")!=w || meta.getInt("height")!=h || meta.getInt("flip")!=flip)
                            throw new IOException("包围曝光原片的尺寸或方向发生变化");
                        double[] matrix=DngColor.cameraToProphoto(meta,new EditRecipe());
                        int offset=9*(i/group);
                        if(i%group==0)System.arraycopy(matrix,0,matrices,offset,9);
                        // Same sensor-native CFA: render each group with the as-shot white balance
                        // of its anchor. A later HAL as-shot estimate can legitimately differ.
                        else for(int c=0;c<9;c++)maxMatrixDelta=Math.max(maxMatrixDelta,Math.abs(matrix[c]-matrices[offset+c]));
                        int[] layout=NativeRaw.k14Mosaic(raw,new File(folder,i+".f32").getPath());
                        if(i==0)phase=layout;else if(!Arrays.equals(phase,layout))throw new IOException("包围曝光原片的 Bayer 排列不同");
                    }finally{NativeRaw.close(raw);}
                }
            }
            // All nine inputs came from one sensor. Fix the rendering white point to
            // the first middle exposure so that changing blend weights cannot change it.
            if(count==9){
                System.arraycopy(matrices,9,matrices,0,9);
                System.arraycopy(matrices,9,matrices,18,9);
            }
            check();double decode=elapsed(start);listener.status("对齐曝光并融合全尺寸照片",0,0);
            boolean rotate=flip==5 || flip==6;
            int outW=rotate?h:w,outH=rotate?w:h;
            bitmap=Bitmap.createBitmap(outW,outH,Bitmap.Config.ARGB_8888);
            double[] timings=merge(context.getAssets(),folder.getPath(),w,h,flip,phase,matrices,DngColor.toSrgb(),ratios,bitmap);
            check();long encoding=now();listener.status("写入 HDR 合成照片",0,0);
            try(OutputStream stream=new BufferedOutputStream(new FileOutputStream(jpeg))){
                if(!bitmap.compress(Bitmap.CompressFormat.JPEG,95,stream))throw new IOException("JPEG 编码失败");
            }
            bitmap.recycle();bitmap=null;
            ContentValues values=new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME,outputName);
            values.put(MediaStore.Images.Media.MIME_TYPE,"image/jpeg");
            values.put(MediaStore.Images.Media.RELATIVE_PATH,"Pictures/JCam");
            values.put(MediaStore.Images.Media.IS_PENDING,1);
            uri=resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,values);
            if(uri==null)throw new IOException("无法创建 HDR 输出");
            try(InputStream in=new BufferedInputStream(new FileInputStream(jpeg));OutputStream stream=resolver.openOutputStream(uri,"w")){
                if(stream==null)throw new IOException("无法写入 HDR 输出");
                try(OutputStream out=new BufferedOutputStream(stream)){JpegProfile.replace(in,out,FilmEngine.asset(context,"srgb.icc"));}
            }
            check();values.clear();values.put(MediaStore.Images.Media.IS_PENDING,0);
            if(resolver.update(uri,values,null,null)!=1)throw new IOException("无法发布 HDR 输出");
            published=true;
            JSONArray originals=new JSONArray();for(Uri frame:inputs)originals.put(frame.toString());
            JSONObject report=new JSONObject().put("sourceFrames",count).put("whiteBalance",count==9?"middle exposure anchor":"per-frame DNG").put("maxGroupAsShotMatrixDelta",maxMatrixDelta).put("alignment",count==9?"RASD exposure scaling and triplet grouping; CFA block matching; LuckyHDR cross-exposure guides":"LuckyHDR").put("inputs",originals).put("output",uri.toString())
                .put("sensorWidth",w).put("sensorHeight",h).put("width",outW).put("height",outH)
                .put("exposureTimeNs",new JSONArray(times)).put("iso",new JSONArray(iso)).put("ratios",new JSONArray(ratios))
                .put("model","LuckyHDR f5aec06; 512x384 learned guides; native-resolution linear ProPhoto fusion")
                .put("backend","ONNX Runtime 1.22.0 CPU FP32").put("decode_s",decode)
                .put("prepare_s",timings[0]).put("network_s",timings[1]).put("fusion_s",timings[2])
                .put("jpeg_s",elapsed(encoding)).put("total_s",elapsed(start));
            if(captureStart>0 && captureStart<=start)report.put("capture_to_gallery_s",elapsed(captureStart));
            RawStore.audit(context,count==9?"last-hdr-nine.json":"last-hdr.json",report);return uri;
        }finally{
            if(bitmap!=null)bitmap.recycle();
            if(uri!=null && !published)resolver.delete(uri,null,null);
            clearFolder(folder);
        }
    }
    private static void clearFolder(File folder){
        File[] files=folder.listFiles();
        if(files!=null)for(File file:files)file.delete();
        folder.delete();
    }

}