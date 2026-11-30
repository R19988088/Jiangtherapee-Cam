package com.prismraw.camera;
import android.content.Context;
import android.graphics.*;
import com.leicainstant.core.*;
import java.io.*;
import java.nio.file.Files;
import org.json.JSONObject;

/** Exact 4060-tested 1.2.4 core, with Android's JPEG scaler at the preview boundary. */
final class CloudPack {
    static final class Result {File file;JSONObject receipt;}
    private static byte[] asset(Context c,String name)throws Exception{try(InputStream in=c.getAssets().open("cloud/"+name)){return CloudTransport.read(in,16000000);}}
    static Result wrap(Context context,File dng,File folder)throws Exception{
        Config config=new Config();config.mode=Config.DEFAULT;config.resolution="source";config.basenameOverride="JCamCloud_"+System.currentTimeMillis()+".jpg";
        Pipeline.PreviewScaler scaler=new Pipeline.PreviewScaler(){
            private Bitmap decoded(byte[] bytes){Bitmap b=BitmapFactory.decodeByteArray(bytes,0,bytes.length);if(b==null)throw new IllegalArgumentException("无法读取 DNG 预览");return b;}
            public byte[] scaleAndRotate(byte[] bytes,int degrees,int w,int h){Bitmap b=decoded(bytes);Matrix m=new Matrix();m.setRotate(degrees);Bitmap rotated=degrees%360==0?b:Bitmap.createBitmap(b,0,0,b.getWidth(),b.getHeight(),m,true);Bitmap resized=Bitmap.createScaledBitmap(rotated,w,h,true);ByteArrayOutputStream out=new ByteArrayOutputStream();resized.compress(Bitmap.CompressFormat.JPEG,95,out);if(resized!=rotated)resized.recycle();if(rotated!=b)rotated.recycle();b.recycle();return out.toByteArray();}
            public int[] gainmapPixels(byte[] bytes,int w,int h){Bitmap b=decoded(bytes),r=Bitmap.createScaledBitmap(b,w,h,true);int[] pixels=new int[w*h];r.getPixels(pixels,0,w,0,0,w,h);if(r!=b)r.recycle();b.recycle();return pixels;}
        };
        String before=InstantService.sha(dng);JSONObject decoding=new JSONObject();byte[] source=cloudDngBytes(dng,folder,decoding);Dng original=Dng.parse(source);boolean attached=original.previewJpeg()==null;
        if(attached)source=attachPreview(dng,source,original);
        Pipeline.Result p=Pipeline.convert(source,asset(context,"leica-M9-portrait.jpg"),asset(context,"leica-M9-landscape.jpg"),config,scaler,s->{});
        MiContainer container=MiContainer.parse(p.file);if(!container.validate(p.file).isEmpty())throw new IOException("二瞬封装校验失败");
        File target=new File(folder,p.basename);try(OutputStream out=new FileOutputStream(target)){out.write(p.file);}
        if(!InstantService.sha(dng).equals(before))throw new IOException("原始 DNG 身份改变");Result result=new Result();result.file=target;
        result.receipt=new JSONObject().put("sourceSha256",before).put("containerSha256",InstantService.sha(target)).put("containerBytes",target.length()).put("rawWidth",container.rawItem.width).put("rawHeight",container.rawItem.height).put("rawPayloadSha256",CloudTransport.hex(container.templateRaw(),"SHA-256")).put("containerValidation",true)
            .put("packerCoreSha256","d52aa775b7a04452fee590f735420df3fb77cddf21073f7555d0a48629e30e37").put("previewAddedToTransportCopy",attached).put("sourceDngUnmodified",true).put("sourceDecoding",decoding);
        return result;
    }
    private static byte[] cloudDngBytes(File original,File folder,JSONObject receipt)throws Exception{
        try(android.os.ParcelFileDescriptor input=android.os.ParcelFileDescriptor.open(original,android.os.ParcelFileDescriptor.MODE_READ_ONLY)){
            boolean jxl=CloudDngBridge.isJxl(input.getFd());receipt.put("losslessJxlUnpacked",jxl);
            if(!jxl)return Files.readAllBytes(original.toPath());
            File plain=File.createTempFile("cloud-plain-", ".dng",folder);
            try{
                try(android.os.ParcelFileDescriptor output=android.os.ParcelFileDescriptor.open(plain,android.os.ParcelFileDescriptor.MODE_READ_WRITE|android.os.ParcelFileDescriptor.MODE_TRUNCATE)){
                    CloudDngBridge.unpack(input.getFd(),output.getFd());
                }
                byte[] bytes=Files.readAllBytes(plain.toPath());Dng decoded=Dng.parse(bytes);
                if(decoded.compression!=1)throw new IOException("JPEG XL 无损解包未完成");
                short[] mosaic=decoded.readMosaic();java.security.MessageDigest hash=java.security.MessageDigest.getInstance("SHA-256");byte[] block=new byte[65536];
                for(int at=0;at<mosaic.length;){int count=Math.min(block.length/2,mosaic.length-at);for(int i=0;i<count;i++){int value=mosaic[at+i]&65535;block[2*i]=(byte)value;block[2*i+1]=(byte)(value>>>8);}hash.update(block,0,count*2);at+=count;}
                StringBuilder digest=new StringBuilder();for(byte b:hash.digest())digest.append(String.format(java.util.Locale.US,"%02x",b&255));
                receipt.put("sourceCompression",52546).put("transportCompression",1).put("mosaicSha256LE",digest.toString()).put("mosaicPixels",mosaic.length)
                    .put("plainDngSha256",InstantService.sha(plain)).put("orientation",decoded.orientation).put("cfa",decoded.cfaPattern);
                return bytes;
            }finally{if(plain.exists()&&!plain.delete())throw new IOException("二瞬临时解包文件清理失败");}
        }
    }
    private static byte[] attachPreview(File file,byte[] source,Dng original)throws Exception{
        Bitmap bitmap;long handle=0;int flip;
        try(android.os.ParcelFileDescriptor fd=android.os.ParcelFileDescriptor.open(file,android.os.ParcelFileDescriptor.MODE_READ_ONLY)){
            handle=NativeRaw.open(fd.getFd());try{JSONObject meta=new JSONObject(NativeRaw.metadata(handle));int w=meta.getInt("width"),h=meta.getInt("height");flip=meta.getInt("flip");int step=RawDecoder.step(w,h,0);w=(w+step-1)/step;h=(h+step-1)/step;boolean rotated=flip==5||flip==6;
                bitmap=Bitmap.createBitmap(rotated?h:w,rotated?w:h,Bitmap.Config.ARGB_8888);NativeRaw.render(handle,bitmap,DngColor.cameraToProphoto(meta,new EditRecipe()),new double[6],0,null,DngColor.toSrgb(),false);
            }finally{NativeRaw.close(handle);}
        }
        int undo=flip==6?-90:flip==5?90:flip==3?180:0;if(undo!=0){Matrix m=new Matrix();m.setRotate(undo);Bitmap b=Bitmap.createBitmap(bitmap,0,0,bitmap.getWidth(),bitmap.getHeight(),m,true);bitmap.recycle();bitmap=b;}
        int pw=bitmap.getWidth(),ph=bitmap.getHeight();ByteArrayOutputStream jpeg=new ByteArrayOutputStream();bitmap.compress(Bitmap.CompressFormat.JPEG,95,jpeg);bitmap.recycle();byte[] preview=jpeg.toByteArray();
        java.nio.ByteOrder order=source[0]=='I'?java.nio.ByteOrder.LITTLE_ENDIAN:java.nio.ByteOrder.BIG_ENDIAN;java.nio.ByteBuffer old=java.nio.ByteBuffer.wrap(source).order(order);if(old.getShort(2)!=42)throw new IOException("不支持的 DNG 目录格式");int ifd=old.getInt(4),nextSlot=-1;
        for(int i=0;i<32;i++){if(ifd<8||ifd+2>source.length)throw new IOException("DNG 目录越界");int n=old.getShort(ifd)&65535;nextSlot=ifd+2+n*12;if(nextSlot<ifd||nextSlot+4>source.length)throw new IOException("DNG 目录越界");int next=old.getInt(nextSlot);if(next==0)break;if(i==31)throw new IOException("DNG 目录过多");ifd=next;}
        int offset=(source.length+1)&~1;int count=14,extra=offset+2+count*12+4,previewOffset=extra+6;
        byte[] result=java.util.Arrays.copyOf(source,previewOffset+preview.length);java.nio.ByteBuffer out=java.nio.ByteBuffer.wrap(result).order(order);out.putInt(nextSlot,offset);out.position(offset);out.putShort((short)count);
        int[][] tags={{254,4,1,1},{256,4,1,pw},{257,4,1,ph},{258,3,3,extra},{259,3,1,7},{262,3,1,2},{273,4,1,previewOffset},{274,3,1,original.orientation},{277,3,1,3},{278,4,1,ph},{279,4,1,preview.length},{284,3,1,1},{513,4,1,previewOffset},{514,4,1,preview.length}};
        for(int[] tag:tags){out.putShort((short)tag[0]);out.putShort((short)tag[1]);out.putInt(tag[2]);if(tag[1]==3&&tag[2]==1){out.putShort((short)tag[3]);out.putShort((short)0);}else out.putInt(tag[3]);}out.putInt(0);out.putShort((short)8).putShort((short)8).putShort((short)8);out.put(preview);
        Dng checked=Dng.parse(result);if(checked.previewJpeg()==null||checked.width!=original.width||checked.height!=original.height||checked.orientation!=original.orientation||!java.util.Arrays.equals(original.readMosaic(),checked.readMosaic()))throw new IOException("DNG 预览副本像素核对失败");
        return result;
    }
}
