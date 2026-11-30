package com.prismraw.camera;
import java.io.*;
import java.util.Arrays;
/** Replace every existing ICC APP2 segment without recompressing JPEG pixels. */
public final class JpegProfile {
 private static final byte[] ID={'I','C','C','_','P','R','O','F','I','L','E',0};
 private static void profile(OutputStream out,byte[]icc)throws IOException{out.write(255);out.write(226);int length=icc.length+16;out.write(length>>8);out.write(length&255);out.write(ID);out.write(1);out.write(1);out.write(icc);}
 public static void replace(InputStream source,OutputStream out,byte[]icc)throws IOException{
  if(icc.length<128||icc.length>65000)throw new IOException("ICC length outside supported range");DataInputStream in=new DataInputStream(source);if(in.readUnsignedShort()!=0xffd8)throw new IOException("Invalid JPEG SOI");out.write(255);out.write(216);boolean written=false;
  while(true){if(in.readUnsignedByte()!=255)throw new IOException("Invalid JPEG marker");int marker;do{marker=in.readUnsignedByte();}while(marker==255);if(marker==0||marker==216||marker==217||marker>=208&&marker<=215)throw new IOException("Unexpected JPEG marker");int size=in.readUnsignedShort();if(size<2)throw new IOException("Invalid JPEG segment length");byte[]data=new byte[size-2];in.readFully(data);
   boolean oldIcc=marker==226&&data.length>=14&&Arrays.equals(Arrays.copyOf(data,12),ID);
   if(oldIcc)continue;
   // Keep JFIF APP0 immediately following SOI; replace ICC before other markers.
   if(!written&&marker!=224){profile(out,icc);written=true;}
   out.write(255);out.write(marker);out.write(size>>8);out.write(size&255);out.write(data);
   if(marker==218){byte[]buffer=new byte[16384];int n;while((n=in.read(buffer))>0)out.write(buffer,0,n);return;}
  }
 }
}
