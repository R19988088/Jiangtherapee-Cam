package com.prismraw.camera;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.SortedMap;
import java.util.TreeMap;

/** Classic TIFF with packed 10-bit linear sRGB, active area in sensor orientation. */
final class ColorDng {
    private static final class Tag {
        final int type,count;
        final byte[] value;
        Tag(int type,int count,byte[] value){this.type=type;this.count=count;this.value=value;}
    }
    private final SortedMap<Integer,Tag> tags=new TreeMap<>();
    private static ByteBuffer bytes(int size){return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);}
    private void numbers(int id,int type,int... values){
        int n=(type==1?1:type==3?2:4);
        ByteBuffer b=bytes(n*values.length);
        for(int v:values){if(n==1)b.put((byte)v);else if(n==2)b.putShort((short)v);else b.putInt(v);}
        tags.put(id,new Tag(type,values.length/(type==5||type==10?2:1),b.array()));
    }
    static boolean supports(int w,int h){
        return w>=512&&h>=384&&(long)w*h<=16000000&&Math.abs(3L*w-4L*h)*100<=8L*h;
    }
    static byte[] jtlHeader(int w,int h){return new ColorDng().build(w,h,0,2);}
    static byte[] header(int w,int h,int flip){return new ColorDng().build(w,h,flip,0);}
    static android.graphics.Bitmap preview(android.content.Context context,android.net.Uri uri,int edge)throws Exception{
        try(android.os.ParcelFileDescriptor fd=context.getContentResolver().openFileDescriptor(uri,"r")){
            if(fd==null)throw new java.io.IOException("成片无法读取");
            try(java.io.FileInputStream in=new android.os.ParcelFileDescriptor.AutoCloseInputStream(
                    android.os.ParcelFileDescriptor.dup(fd.getFileDescriptor()))){
                java.nio.channels.FileChannel file=in.getChannel();
                ByteBuffer head=bytes(1024);read(file,head,0);head.flip();
                if(head.getInt(4)!=8||head.getShort(0)!=0x4949)throw new java.io.IOException("成片格式有误");
                int n=head.getShort(8)&65535,w=0,h=0,offset=0,flip=0;
                if(n<1||n>75)throw new java.io.IOException("DNG 目录有误");
                for(int i=0;i<n;i++){int at=10+12*i,tag=head.getShort(at)&65535;
                    if(tag==256)w=head.getInt(at+8);if(tag==257)h=head.getInt(at+8);
                    if(tag==273)offset=head.getInt(at+8);
                    if(tag==274){int t=head.getShort(at+8);flip=t==6?6:t==8?5:t==3?3:0;}
                }
                if(w<1||h<1||(long)w*h>150000000)throw new java.io.IOException("成片尺寸有误");
                byte[] expected=header(w,h,flip);
                if(offset!=expected.length||!java.util.Arrays.equals(expected,java.util.Arrays.copyOf(head.array(),offset)))
                    expected=new ColorDng().build(w,h,flip,1);
                if(offset!=expected.length||!java.util.Arrays.equals(expected,java.util.Arrays.copyOf(head.array(),offset)))
                    expected=jtlHeader(w,h);
                if(offset!=expected.length||!java.util.Arrays.equals(expected,java.util.Arrays.copyOf(head.array(),offset)))
                    throw new java.io.IOException("此 DNG 格式不受支持");
                int stride=(w*30+7)/8;if(file.size()!=offset+(long)stride*h)throw new java.io.IOException("成片不完整");
                int tw=Math.max(1,(int)((long)w*Math.min(edge,Math.max(w,h))/Math.max(w,h))),th=Math.max(1,(int)((long)h*tw/w));
                int[] pixels=new int[tw*th],srgb=new int[1024];ByteBuffer row=bytes(stride);
                for(int i=0;i<1024;i++){double v=i/1023.;srgb[i]=(int)Math.round(255*(v<=.0031308?12.92*v:1.055*Math.pow(v,1/2.4)-.055));}
                for(int y=0;y<th;y++){row.clear();read(file,row,offset+(long)(y*h/th)*stride);
                    byte[] a=row.array();
                    for(int x=0;x<tw;x++){int bit=(x*w/tw)*30,color=0xff000000;
                        for(int c=0;c<3;c++,bit+=10){int j=bit/8;
                            int code=(((a[j]&255)<<8)|(a[j+1]&255))>>(6-(bit%8))&1023;color|=srgb[code]<<(16-8*c);}
                        pixels[y*tw+x]=color;
                    }
                }
                android.graphics.Bitmap b=android.graphics.Bitmap.createBitmap(pixels,tw,th,android.graphics.Bitmap.Config.ARGB_8888);
                if(flip==0)return b;
                android.graphics.Matrix matrix=new android.graphics.Matrix();matrix.setRotate(flip==6?90:flip==5?-90:180);
                android.graphics.Bitmap shown=android.graphics.Bitmap.createBitmap(b,0,0,tw,th,matrix,true);b.recycle();return shown;
            }
        }
    }
    private static void read(java.nio.channels.FileChannel f,ByteBuffer out,long start)throws java.io.IOException{
        while(out.hasRemaining())if(f.read(out,start+out.position())<=0)throw new java.io.EOFException("DNG 文件不完整");
    }
    private byte[] build(int w,int h,int flip,int model){
        numbers(256,4,w);numbers(257,4,h);numbers(258,3,10,10,10);numbers(259,3,1);numbers(262,3,34892);
        numbers(273,4,0);numbers(274,3,flip==6?6:flip==5?8:flip==3?3:1);numbers(277,3,3);
        numbers(278,4,h);numbers(279,4,((w*30+7)/8)*h);numbers(284,3,1);
        numbers(50706,1,1,4,0,0);numbers(50707,1,1,1,0,0);
        byte[] name=(model==2?"JCam JTL Linear sRGB\0":model==1?"Prism RAW 65000 Linear sRGB\0":"JCam ToLeica 65000 Linear sRGB\0").getBytes(StandardCharsets.US_ASCII);
        tags.put(50708,new Tag(2,name.length,name));numbers(50717,4,1023,1023,1023);
        numbers(50721,10,3240454,1000000,-1537139,1000000,-498531,1000000,-969266,1000000,1876011,1000000,41556,1000000,55643,1000000,-204026,1000000,1057225,1000000);
        numbers(50728,5,1,1,1,1,1,1);numbers(50778,3,21);
        int extra=8+2+12*tags.size()+4,total=extra;
        for(Tag t:tags.values())if(t.value.length>4)total+=(t.value.length+1)&~1;
        numbers(273,4,total);ByteBuffer b=bytes(total);
        b.putShort((short)0x4949).putShort((short)42).putInt(8).putShort((short)tags.size());
        for(java.util.Map.Entry<Integer,Tag> entry:tags.entrySet()){
            Tag t=entry.getValue();
            b.putShort(entry.getKey().shortValue()).putShort((short)t.type).putInt(t.count);
            int pos=b.position();
            if(t.value.length<=4){b.put(t.value);b.position(pos+4);}
            else{b.putInt(extra);System.arraycopy(t.value,0,b.array(),extra,t.value.length);extra+=(t.value.length+1)&~1;}
        }
        return b.array();
    }
}
