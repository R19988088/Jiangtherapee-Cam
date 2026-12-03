package com.prismraw.camera;

import android.content.*;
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
        if(width<4||height<2||width%4!=0||height%2!=0||(long)width*height>32000000L)
            throw new IOException("RAW10 画幅无效");
        int packed=width/4*5;
        if(rowStride<packed||(long)(height-1)*rowStride+packed>source.remaining())
            throw new IOException("RAW10 行长度不完整");
        ByteBuffer input=source.slice();
        ByteBuffer output=ByteBuffer.allocateDirect(width*height*2);
        byte[] row=new byte[packed], plain=new byte[width*2];
        for(int y=0;y<height;y++){
            input.position(y*rowStride);input.get(row);
            for(int i=0,j=0;i<packed;i+=5){
                int tails=row[i+4]&255;
                for(int k=0;k<4;k++){
                    int value=((row[i+k]&255)<<2)|((tails>>(2*k))&3);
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
        Long timestamp=result.get(CaptureResult.SENSOR_TIMESTAMP);
        if(timestamp==null||timestamp.longValue()!=image.getTimestamp())throw new IOException("RAW 与元数据时间戳不一致");
        Image.Plane plane=image.getPlanes()[0];
        boolean packed=image.getFormat()==android.graphics.ImageFormat.RAW10;
        int rowBytes=image.getWidth()*2;
        ByteBuffer sensor;int stride;
        if(packed){
            Integer white=result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL);
            if(white!=null&&(white<=0||white>1023))throw new IOException("RAW10 白电平与传感器数据不一致");
            sensor=unpackRaw10(plane.getBuffer(),image.getWidth(),image.getHeight(),plane.getRowStride());stride=rowBytes;
        }else{
            if(image.getFormat()!=android.graphics.ImageFormat.RAW_SENSOR||plane.getPixelStride()!=2)
                throw new IOException("不支持的 RAW 像素格式");
            sensor=plane.getBuffer().slice();stride=plane.getRowStride();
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
    static Saved writeBurstFrame(Context context, JsrSfBurst batch, int index) throws Exception {
        JsrSfBurst.Frame frame = batch.frames[index];
        CaptureResult result = batch.results[index];
        String name = String.format(Locale.US, "JCam_JSR_SF_%s_%02d.dng",
            new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date()), index + 1);
        JSONObject metadata = new JSONObject()
            .put("name", name).put("timestampNs", batch.timestamps[index])
            .put("width", frame.width).put("height", frame.height)
            .put("exposureNs", result.get(CaptureResult.SENSOR_EXPOSURE_TIME))
            .put("iso", result.get(CaptureResult.SENSOR_SENSITIVITY))
            .put("rawUnmodified", true);
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng");
        values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/JCam");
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
            dng.setDescription("JCam: original Camera2 sensor capture for JSR-SF");
            dng.writeByteBuffer(stream, new android.util.Size(frame.width, frame.height), frame.unpacked(), 0);
        }
    }

    static Saved publishJsrSf(Context context, File[] sources, String[] names) throws Exception {
        ContentResolver resolver = context.getContentResolver();
        ArrayList<Uri> rows = new ArrayList<>();
        ArrayList<ContentProviderOperation> commit = new ArrayList<>();
        boolean published = false;
        try {
            for (int i = 0; i < sources.length; i++) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Images.Media.DISPLAY_NAME, names[i]);
                values.put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng");
                values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/JCam");
                values.put(MediaStore.Images.Media.IS_PENDING, 1);
                Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                if (uri == null) throw new IOException("无法创建融合 DNG");
                rows.add(uri);
                try (OutputStream stream = resolver.openOutputStream(uri)) {
                    if (stream == null) throw new IOException("无法写入融合 DNG");
                    java.nio.file.Files.copy(sources[i].toPath(), stream);
                }
                commit.add(ContentProviderOperation.newUpdate(uri)
                        .withValue(MediaStore.Images.Media.IS_PENDING, 0).withExpectedCount(1).build());
            }
            resolver.applyBatch(MediaStore.AUTHORITY, commit);
            published = true;
            return new Saved(rows.get(0), names[0], new JSONObject().put("capture", "JSR-SF v19.2.1"));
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
