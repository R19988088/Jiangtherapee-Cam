package com.prismraw.camera;

import android.content.*;
import android.graphics.ImageFormat;
import android.hardware.camera2.*;
import android.media.Image;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import org.json.*;
import java.io.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.nio.ByteBuffer;
import java.util.zip.CRC32;

final class RawStore {
    static final class Saved {
        final Uri uri; final String name; final JSONObject metadata;
        Saved(Uri uri,String name,JSONObject metadata){this.uri=uri;this.name=name;this.metadata=metadata;}
    }
    // Android RAW10 stores four high bytes followed by the four two-bit tails.
    static ByteBuffer unpackRaw10(ByteBuffer source,int width,int height,int rowStride) throws IOException {
        return unpackPacked(source,width,height,rowStride,10);
    }

    static ByteBuffer unpackPacked(ByteBuffer source,int width,int height,int rowStride,int bits) throws IOException {
        long pixels=(long)width*height;
        if(width<4||height<2||width%4!=0||height%2!=0||pixels>Integer.MAX_VALUE/2
                || (bits!=10 && bits!=12))
            throw new IOException("打包 RAW 画幅或位深无效");
        int tailBits=bits-8, groupSize=8/tailBits, groupBytes=groupSize+1;
        int packed=width/groupSize*groupBytes;
        if(rowStride<packed||(long)(height-1)*rowStride+packed>source.remaining())
            throw new IOException("打包 RAW 行长度不完整");
        ByteBuffer input=source.slice();
        ByteBuffer output=ByteBuffer.allocateDirect((int)pixels*2);
        byte[] row=new byte[packed], plain=new byte[width*2];
        int mask=(1<<tailBits)-1;
        for(int y=0;y<height;y++){
            input.position(y*rowStride);input.get(row);
            for(int i=0,j=0;i<packed;i+=groupBytes){
                int tails=row[i+groupSize]&255;
                for(int k=0;k<groupSize;k++){
                    int value=((row[i+k]&255)<<tailBits)|((tails>>(tailBits*k))&mask);
                    plain[j++]=(byte)value;plain[j++]=(byte)(value>>8);
                }
            }
            output.put(plain);
        }
        output.flip();return output;
    }
    static Saved write(Context context,Image image,CameraCharacteristics chars,CaptureResult result,int orientation) throws Exception {
        return write(context,image,chars,result,orientation,true);
    }
    static Saved write(Context context,Image image,CameraCharacteristics chars,CaptureResult result,int orientation,boolean compact) throws Exception {
        return write(context,image,chars,result,orientation,compact,false);
    }
    static Saved write(Context context,Image image,CameraCharacteristics chars,CaptureResult result,int orientation,
                       boolean compact,boolean highResolution) throws Exception {
        Long timestamp=result.get(CaptureResult.SENSOR_TIMESTAMP);
        if(timestamp==null||timestamp.longValue()!=image.getTimestamp())throw new IOException("RAW 与元数据时间戳不一致");
        if(android.os.Build.VERSION.SDK_INT>=31
                && (highResolution || Integer.valueOf(CaptureRequest.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
                    .equals(result.get(CaptureResult.SENSOR_PIXEL_MODE)))
                && Boolean.TRUE.equals(result.get(CaptureResult.SENSOR_RAW_BINNING_FACTOR_USED)))
            throw new IOException("该传感器返回非标准 Bayer 排列，当前 DNG 写入器无法标记其 CFA");
        Image.Plane plane=image.getPlanes()[0];
        int format=image.getFormat();
        int bits=format==ImageFormat.RAW10?10:format==ImageFormat.RAW12?12:0;
        boolean packed=bits!=0;
        int rowBytes=image.getWidth()*2;
        ByteBuffer sensor;int stride;
        if(packed){
            Integer white=result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL);
            if(white==null)white=chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL);
            if(white==null||white<=0||white>=(1<<bits))throw new IOException("打包 RAW 白电平与传感器数据不一致");
            sensor=unpackPacked(plane.getBuffer(),image.getWidth(),image.getHeight(),plane.getRowStride(),bits);stride=rowBytes;
        }else{
            if(format!=ImageFormat.RAW_SENSOR||plane.getPixelStride()!=2)
                throw new IOException("不支持的 RAW 像素格式");
            sensor=plane.getBuffer().slice();stride=plane.getRowStride();
        }
        if (stride<rowBytes||(long)(image.getHeight()-1)*stride+rowBytes>sensor.remaining())
            throw new IOException("RAW 行长度不完整");
        if (highResolution && emptyRawTail(sensor, rowBytes, stride, image.getHeight())) {
            throw new IOException("高像素 RAW 末尾至少四分之一为空，未保存不完整读出");
        }
        ByteBuffer pixels=sensor.asReadOnlyBuffer();
        byte[] row=new byte[rowBytes];CRC32 checksum=new CRC32();java.security.MessageDigest sha=java.security.MessageDigest.getInstance("SHA-256");
        for(int y=0;y<image.getHeight();y++){pixels.position(y*stride);pixels.get(row);checksum.update(row);sha.update(row);}
        String name="JCam_"+new SimpleDateFormat("yyyyMMdd_HHmmss_SSS",Locale.US).format(new Date())+".dng";
        ContentValues values=new ContentValues();values.put(MediaStore.Images.Media.DISPLAY_NAME,name);
        values.put(MediaStore.Images.Media.MIME_TYPE,"image/x-adobe-dng");
        values.put(MediaStore.Images.Media.RELATIVE_PATH,Environment.DIRECTORY_DCIM+"/JCam");
        values.put(MediaStore.Images.Media.IS_PENDING,1);
        ContentResolver resolver=context.getContentResolver();
        Uri uri=resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,values);
        if(uri==null)throw new IOException("无法创建 DNG 文件");
        boolean published=false;
        try {
            File template=File.createTempFile("sensor-", ".dng", context.getCacheDir());
            boolean jxl=false;String fallback=null;long templateBytes;
            try {
                try(OutputStream stream=new FileOutputStream(template);DngCreator dng=new DngCreator(chars,result)){
                    dng.setOrientation(orientation);dng.setDescription("JCam: original Camera2 sensor capture; no app pixel processing");
                    if(packed)dng.writeByteBuffer(stream,new android.util.Size(image.getWidth(),image.getHeight()),sensor.duplicate(),0);
                    else dng.writeImage(stream,image);
                }
                templateBytes=template.length();
                try(android.os.ParcelFileDescriptor input=android.os.ParcelFileDescriptor.open(template,android.os.ParcelFileDescriptor.MODE_READ_ONLY);
                    android.os.ParcelFileDescriptor output=resolver.openFileDescriptor(uri,"rwt")){
                    if(output==null)throw new IOException("无法写入 DNG");
                    if(!compact)throw new IOException("Cloud-compatible uncompressed DNG requested");
                    NativeRaw.packJxl(input.getFd(),output.getFd(),sensor,stride,image.getWidth(),image.getHeight());
                    jxl=true;
                }catch(IOException|LinkageError unavailable){
                    fallback=compact?unavailable.toString():null;
                    android.util.Log.w("JCam","JPEG XL fallback: "+fallback);
                    try(InputStream in=new FileInputStream(template);OutputStream out=resolver.openOutputStream(uri,"rwt")){
                        if(out==null)throw new IOException("无法保存相机原始文件");
                        byte[] bytes=new byte[65536];int n;while((n=in.read(bytes))!=-1)out.write(bytes,0,n);
                    }
                }
            }finally{template.delete();}
            JSONObject meta=new JSONObject();meta.put("name",name);meta.put("uri",uri.toString());
            meta.put("rawCompression",jxl?"JPEG XL lossless":"Camera2 DNG").put("camera2DngBytes",templateBytes);
            if(fallback!=null)meta.put("compressionFallback",fallback);
            meta.put("timestampNs",timestamp);meta.put("width",image.getWidth());meta.put("height",image.getHeight());
            meta.put("iso",result.get(CaptureResult.SENSOR_SENSITIVITY));meta.put("exposureNs",result.get(CaptureResult.SENSOR_EXPOSURE_TIME));
            meta.put("orientationExif",orientation);meta.put("format",image.getFormat());
            meta.put("whiteLevelStatic",chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL));
            meta.put("whiteLevelDynamic",result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL));
            meta.put("cfa",chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT));
            if(android.os.Build.VERSION.SDK_INT>=31){
                meta.put("rawBinningFactorUsed",result.get(CaptureResult.SENSOR_RAW_BINNING_FACTOR_USED));
                meta.put("sensorBinningFactor",String.valueOf(chars.get(CameraCharacteristics.SENSOR_INFO_BINNING_FACTOR)));
            }
            meta.put("blackDynamic",String.valueOf(Arrays.toString(result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL))));
            meta.put("blackStatic",String.valueOf(chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)));
            meta.put("neutral",String.valueOf(Arrays.toString(result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT))));
            meta.put("colorTransform1",String.valueOf(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)));
            meta.put("colorTransform2",String.valueOf(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)));
            meta.put("forwardMatrix1",String.valueOf(chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)));
            meta.put("forwardMatrix2",String.valueOf(chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)));
            meta.put("rawUnmodified",true);meta.put("renderedColorSpace",JSONObject.NULL);
            meta.put("sensorBufferCrc32LE",String.format(Locale.US,"%08x",checksum.getValue()));
            StringBuilder digest=new StringBuilder();for(byte v:sha.digest())digest.append(String.format(Locale.US,"%02x",v&255));
            meta.put("sensorSha256LE",digest.toString());meta.put("sensorRowStride",plane.getRowStride());meta.put("sensorPixelStride",plane.getPixelStride());
            ContentValues done=new ContentValues();done.put(MediaStore.Images.Media.IS_PENDING,0);
            if(resolver.update(uri,done,null,null)!=1)throw new IOException("DNG 发布失败");
            published=true;
            return new Saved(uri,name,meta);
        } finally { if(!published)resolver.delete(uri,null,null); }
    }
    static boolean emptyRawTail(ByteBuffer data, int rowBytes, int stride, int height) {
        int tailRows = (height + 3) / 4;
        for (int y = height - 1; y >= height - tailRows; y--) {
            int start = y * stride;
            int x = 0;
            for (; x <= rowBytes - Long.BYTES; x += Long.BYTES) {
                if (data.getLong(start + x) != 0) return false;
            }
            for (; x < rowBytes; x++) {
                if (data.get(start + x) != 0) return false;
            }
        }
        return true;
    }
    static Saved writeBurstFrame(Context context, JsrSfBurst batch, int index) throws Exception {
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date());
        String name = String.format(Locale.US, "JCam_JSR_SF_%s_%02d.dng", stamp, index + 1);
        return writeBurstFrame(context, batch, index, name, Environment.DIRECTORY_DCIM + "/JCam");
    }

    static Saved writeBurstFrame(Context context, JsrSfBurst batch, int index, String name, String path)
            throws Exception {
        JsrSfBurst.Frame frame = batch.frames[index];
        CaptureResult result = batch.results[index];
        JSONObject metadata = new JSONObject()
            .put("name", name).put("timestampNs", batch.timestamps[index])
            .put("width", frame.width).put("height", frame.height)
            .put("exposureNs", result.get(CaptureResult.SENSOR_EXPOSURE_TIME))
            .put("iso", result.get(CaptureResult.SENSOR_SENSITIVITY))
            .put("rawUnmodified", true);
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng");
        values.put(MediaStore.Images.Media.RELATIVE_PATH, path);
        values.put(MediaStore.Images.Media.IS_PENDING, 1);
        ContentResolver resolver = context.getContentResolver();
        Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("无法创建连拍原片");
        boolean published = false;
        try {
            metadata.put("uri", uri.toString());
            try (OutputStream stream = resolver.openOutputStream(uri)) {
                if (stream == null) throw new IOException("无法写入连拍原片");
                writeBurstFrame(batch, index, stream);
            }
            values.clear();
            values.put(MediaStore.Images.Media.IS_PENDING, 0);
            if (resolver.update(uri, values, null, null) != 1) throw new IOException("连拍原片发布失败");
            published = true;
            return new Saved(uri, name, metadata);
        } finally {
            if (!published) resolver.delete(uri, null, null);
        }
    }
    static void writeBurstFrame(JsrSfBurst batch, int index, OutputStream stream) throws Exception {
        JsrSfBurst.Frame frame = batch.frames[index];
        CaptureResult result = batch.results[index];
        Integer white = result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL);
        if (frame.format == android.graphics.ImageFormat.RAW10 && white != null && (white <= 0 || white > 1023)) {
            throw new IOException("RAW10 白电平与传感器数据不一致");
        }
        try (DngCreator dng = new DngCreator(batch.characteristics, result)) {
            dng.setOrientation(batch.orientation);
            dng.setDescription("JCam: original Camera2 sensor capture for " + (batch.n7 ? "N7" : "JSR-SF"));
            dng.writeByteBuffer(stream, new android.util.Size(frame.width, frame.height), frame.unpacked(), 0);
        }
    }

    static Saved writeDualGain(Context context, Image high, Image low, CameraCharacteristics chars,
                               CaptureResult result, int orientation, DualGainProfile profile) throws Exception {
        Long timestamp=result.get(CaptureResult.SENSOR_TIMESTAMP);
        if(timestamp==null||timestamp!=high.getTimestamp()||timestamp!=low.getTimestamp())
            throw new IOException("双增益 RAW 与拍摄元数据不同步");
        if(high.getFormat()!=ImageFormat.RAW_SENSOR||low.getFormat()!=profile.secondFormat||
                high.getWidth()!=low.getWidth()||high.getHeight()!=low.getHeight())
            throw new IOException("双增益 RAW 几何或格式不匹配");
        if(android.os.Build.VERSION.SDK_INT>=31
                && Integer.valueOf(CaptureRequest.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION).equals(result.get(CaptureResult.SENSOR_PIXEL_MODE))
                && Boolean.TRUE.equals(result.get(CaptureResult.SENSOR_RAW_BINNING_FACTOR_USED)))
            throw new IOException("双增益融合需要标准 Bayer 排列");
        profile.validate(result,chars);
        int width=high.getWidth(),height=high.getHeight();
        Image.Plane highPlane=high.getPlanes()[0],lowPlane=low.getPlanes()[0];
        if(highPlane.getPixelStride()!=2)throw new IOException("高增益 RAW 像素步长无效");
        ByteBuffer highData=highPlane.getBuffer().slice();
        int highStride=highPlane.getRowStride(), lowBits=profile.secondFormat==ImageFormat.RAW10?10:12;
        ByteBuffer lowData=unpackPacked(lowPlane.getBuffer(),width,height,lowPlane.getRowStride(),lowBits);
        if(highStride<width*2||(long)(height-1)*highStride+width*2>highData.remaining())
            throw new IOException("高增益 RAW 行不完整");
        if(emptyRawTail(highData,width*2,highStride,height)||emptyRawTail(lowData,width*2,width*2,height))
            throw new IOException("双增益 RAW 读出不完整");
        ByteBuffer merged=DualGainFusion.fuse(highData,highStride,lowData,width*2,width,height,profile.calibration);
        File template=File.createTempFile("dual-gain-", ".dng",context.getCacheDir());
        try{
            try(OutputStream stream=new FileOutputStream(template);DngCreator dng=new DngCreator(chars,result)){
                dng.setOrientation(orientation);
                dng.setDescription("JCam calibrated dual conversion gain linear Bayer RAW");
                dng.writeByteBuffer(stream,new android.util.Size(width,height),merged,0);
            }
            LinearBayerDng.normalize(template,DualGainFusion.BLACK,DualGainFusion.WHITE);
            String name="JCam_DualGain_"+new SimpleDateFormat("yyyyMMdd_HHmmss_SSS",Locale.US).format(new Date())+".dng";
            JSONObject metadata=new JSONObject().put("capture","Calibrated dual-gain RAW")
                    .put("width",width).put("height",height).put("timestampNs",timestamp)
                    .put("rawUnmodified",false).put("whiteLevel",DualGainFusion.WHITE).put("blackLevel",DualGainFusion.BLACK)
                    .put("radiancePerCode",profile.calibration.radiancePerCode).put("calibrationSource",profile.evidence)
                    .put("highFormat",high.getFormat()).put("lowFormat",low.getFormat())
                    .put("rawCompression","Camera2 uncompressed linear DNG");
            return publishFiles(context,new File[]{template},new String[]{name},metadata);
        }finally{template.delete();}
    }

    static Saved publishJsrSf(Context context, File[] sources, String[] names) throws Exception {
        return publishFiles(context,sources,names,new JSONObject().put("capture", "JSR-SF v19.2.1"));
    }

    static Saved publishFiles(Context context, File[] sources, String[] names, JSONObject metadata) throws Exception {
        ContentResolver resolver = context.getContentResolver();
        ArrayList<Uri> rows = new ArrayList<>();
        ArrayList<ContentProviderOperation> commit = new ArrayList<>();
        boolean published = false;
        try {
            for (int i = 0; i < sources.length; i++) {
                boolean jpeg = names[i].endsWith(".jpg");
                ContentValues values = new ContentValues();
                values.put(MediaStore.Images.Media.DISPLAY_NAME, names[i]);
                values.put(MediaStore.Images.Media.MIME_TYPE, jpeg ? "image/jpeg" : "image/x-adobe-dng");
                values.put(MediaStore.Images.Media.RELATIVE_PATH,
                        (jpeg ? Environment.DIRECTORY_PICTURES : Environment.DIRECTORY_DCIM) + "/JCam");
                values.put(MediaStore.Images.Media.IS_PENDING, 1);
                Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                if (uri == null) throw new IOException("无法创建 " + names[i]);
                rows.add(uri);
                try (OutputStream stream = resolver.openOutputStream(uri)) {
                    if (stream == null) throw new IOException("无法写入 " + names[i]);
                    java.nio.file.Files.copy(sources[i].toPath(), stream);
                }
                commit.add(ContentProviderOperation.newUpdate(uri)
                        .withValue(MediaStore.Images.Media.IS_PENDING, 0).withExpectedCount(1).build());
            }
            resolver.applyBatch(MediaStore.AUTHORITY, commit);
            published = true;
            return new Saved(rows.get(0), names[0], metadata.put("uri",rows.get(0).toString()));
        } finally {
            if (!published) for (Uri uri : rows) resolver.delete(uri, null, null);
        }
    }
    static Saved writeJpeg(Context context,Image image,CaptureResult result)throws Exception {
        if(image.getFormat()!=android.graphics.ImageFormat.JPEG)throw new IOException("不是相机 JPEG");
        String name="JCam_Instant_Source_"+System.currentTimeMillis()+".jpg";
        ContentValues values=new ContentValues();values.put(MediaStore.Images.Media.DISPLAY_NAME,name);values.put(MediaStore.Images.Media.MIME_TYPE,"image/jpeg");values.put(MediaStore.Images.Media.RELATIVE_PATH,"Pictures/JCam/Original/");values.put(MediaStore.Images.Media.IS_PENDING,1);
        ContentResolver resolver=context.getContentResolver();Uri uri=resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,values);if(uri==null)throw new IOException("无法保存一瞬原图");boolean done=false;
        try{try(OutputStream stream=resolver.openOutputStream(uri)){ByteBuffer b=image.getPlanes()[0].getBuffer();byte[] bytes=new byte[65536];while(b.hasRemaining()){int n=Math.min(b.remaining(),bytes.length);b.get(bytes,0,n);stream.write(bytes,0,n);}}
            values.clear();values.put(MediaStore.Images.Media.IS_PENDING,0);if(resolver.update(uri,values,null,null)!=1)throw new IOException("原图发布失败");done=true;
            return new Saved(uri,name,new JSONObject().put("uri",uri.toString()).put("capture","Camera2 JPEG for Instant").put("width",image.getWidth()).put("height",image.getHeight()).put("timestampNs",image.getTimestamp()));
        }finally{if(!done)resolver.delete(uri,null,null);}
    }
    static void audit(Context context,String name,JSONObject value) {
        // Bounded latest evidence only. Atomic replacement inside the application's private directory.
        File temp=new File(context.getFilesDir(),name+".tmp"),target=new File(context.getFilesDir(),name);
        try(FileOutputStream out=new FileOutputStream(temp)){out.write(value.toString(2).getBytes("UTF-8"));out.getFD().sync();}
        catch(Exception ignored){return;}
        temp.renameTo(target);
    }
}
