package com.prismraw.camera;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import javax.net.ssl.HttpsURLConnection;

/** The same upload/create/poll sequence verified in the 4060 cloud collector. */
final class CloudTransport {
    static final class Rejected extends IOException {final int code;Rejected(int code){super("小米服务拒绝请求 "+code);this.code=code;}}
    static final String ORIGIN="https://avatar-ai.sec.miui.com",BASE="/aiPhotoCloud/api/";
    private final JSONObject auth;private final android.content.Context context;
    CloudTransport(JSONObject auth,android.content.Context context){this.auth=auth;this.context=context;}
    static String hex(byte[] bytes,String algorithm)throws Exception{byte[] d=MessageDigest.getInstance(algorithm).digest(bytes);StringBuilder s=new StringBuilder();for(byte b:d)s.append(String.format(Locale.US,"%02x",b&255));return s.toString();}
    static byte[] read(InputStream in,int max)throws IOException{ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] b=new byte[65536];int n;while((n=in.read(b))!=-1){if(out.size()+n>max)throw new IOException("云端响应超过大小限制");out.write(b,0,n);}return out.toByteArray();}
    private HttpsURLConnection open(String operation,byte[] data)throws Exception{
        if(!Arrays.asList("file/upload","legend/create","legend/getResult").contains(operation))throw new IOException("未知云端接口");
        HttpsURLConnection c=(HttpsURLConnection)new URL(ORIGIN+BASE+operation).openConnection();c.setConnectTimeout(15000);c.setReadTimeout(60000);c.setInstanceFollowRedirects(false);c.setRequestMethod("POST");c.setDoOutput(true);
        long seconds=System.currentTimeMillis()/1000;String inner=data==null?"":hex(data,"MD5");
        c.setRequestProperty("signature",hex((inner+"&appSecret="+auth.getString("app_secret")+"&timeStamp="+seconds).getBytes(StandardCharsets.UTF_8),"MD5"));
        c.setRequestProperty("timeStamp",Long.toString(seconds));c.setRequestProperty("Cookie",auth.getString("cookie"));c.setRequestProperty("Accept","application/json");c.setRequestProperty("User-Agent","LeicaInstantCloud/1");
        RawStore.audit(context,"cloud-transport-diagnostic",new JSONObject().put("operation",operation).put("timeStamp",seconds)
            .put("authCookieSha256",hex(auth.getString("cookie").getBytes(StandardCharsets.UTF_8),"SHA-256"))
            .put("headerCookieSha256",hex(String.valueOf(c.getRequestProperty("Cookie")).getBytes(StandardCharsets.UTF_8),"SHA-256"))
            .put("appSecretSha256",hex(auth.getString("app_secret").getBytes(StandardCharsets.UTF_8),"SHA-256"))
            .put("miIdSha256",hex(auth.getString("mi_id").getBytes(StandardCharsets.UTF_8),"SHA-256"))
            .put("signatureSha256",hex(String.valueOf(c.getRequestProperty("signature")).getBytes(StandardCharsets.UTF_8),"SHA-256"))
            .put("cookieHandler",java.net.CookieHandler.getDefault()==null?"null":java.net.CookieHandler.getDefault().getClass().getName()));
        return c;
    }
    private static JSONObject response(HttpsURLConnection c)throws Exception{
        int http=c.getResponseCode();if(http==401||http==403||http==429)throw new Rejected(http);if(http<200||http>=300)throw new IOException("小米云端 HTTP "+http);
        JSONObject d;try(InputStream in=c.getInputStream()){d=new JSONObject(new String(read(in,1048576),StandardCharsets.UTF_8));}
        int code=d.optInt("code",Integer.MIN_VALUE);if(code!=0)throw new Rejected(code);return d.getJSONObject("data");
    }
    JSONObject identity(String request)throws Exception{return new JSONObject().put("miId",auth.getString("mi_id")).put("oaid",auth.optString("oaid","")).put("requestId",request);}
    static byte[] canonical(JSONObject body)throws Exception{
        LinkedHashMap<String,Object> map=new LinkedHashMap<>();Iterator<String> keys=body.keys();while(keys.hasNext()){String key=keys.next();map.put(key,body.get(key));}
        String text=com.leicainstant.core.Json.write(map);StringBuilder compact=new StringBuilder();boolean quoted=false,escaped=false;
        for(int i=0;i<text.length();i++){char ch=text.charAt(i);if(quoted){compact.append(ch);if(escaped)escaped=false;else if(ch=='\\')escaped=true;else if(ch=='"')quoted=false;}else if(ch=='"'){compact.append(ch);quoted=true;}else if(ch!=' '&&ch!='\n'&&ch!='\r'&&ch!='\t')compact.append(ch);}
        return compact.toString().getBytes(StandardCharsets.UTF_8);
    }
    JSONObject post(String op,JSONObject body)throws Exception{byte[] bytes=canonical(body);HttpsURLConnection c=open(op,bytes);try{c.setRequestProperty("Content-Type","application/json");c.setFixedLengthStreamingMode(bytes.length);try(OutputStream out=c.getOutputStream()){out.write(bytes);}return response(c);}finally{c.disconnect();}}
    String upload(File file,String request)throws Exception{
        String boundary="JCam"+UUID.randomUUID().toString().replace("-","");ByteArrayOutputStream head=new ByteArrayOutputStream();JSONObject fields=identity(request).put("source","legend").put("type","img");
        for(String name:new String[]{"source","miId","oaid","type","requestId"})head.write(("--"+boundary+"\r\nContent-Disposition: form-data; name=\""+name+"\"\r\n\r\n"+fields.getString(name)+"\r\n").getBytes(StandardCharsets.UTF_8));
        head.write(("--"+boundary+"\r\nContent-Disposition: form-data; name=\"file\"; filename=\""+file.getName()+"\"\r\nContent-Type: image/jpg\r\n\r\n").getBytes(StandardCharsets.UTF_8));byte[] tail=("\r\n--"+boundary+"--\r\n").getBytes(StandardCharsets.UTF_8);
        HttpsURLConnection c=open("file/upload",null);try{c.setRequestProperty("Content-Type","multipart/form-data; boundary="+boundary);c.setFixedLengthStreamingMode(head.size()+file.length()+tail.length);
            try(OutputStream out=c.getOutputStream();InputStream in=new FileInputStream(file)){head.writeTo(out);byte[] b=new byte[65536];int n;while((n=in.read(b))!=-1)out.write(b,0,n);out.write(tail);}return response(c).getString("url");
        }finally{c.disconnect();}
    }
    static void download(String address,File target)throws Exception{
        URL u=new URL(address);if(!u.getProtocol().equals("https")||u.getUserInfo()!=null||u.getRef()!=null||(u.getPort()!=-1&&u.getPort()!=443))throw new IOException("云端结果地址无效");
        for(InetAddress ip:InetAddress.getAllByName(u.getHost()))if(ip.isAnyLocalAddress()||ip.isLoopbackAddress()||ip.isLinkLocalAddress()||ip.isSiteLocalAddress()||ip.isMulticastAddress())throw new IOException("云端结果地址不可用");
        HttpsURLConnection c=(HttpsURLConnection)u.openConnection();c.setConnectTimeout(15000);c.setReadTimeout(30000);c.setInstanceFollowRedirects(false);c.setRequestProperty("User-Agent","LeicaInstantCloud/1");
        File partial=new File(target.getParentFile(),target.getName()+".partial");boolean done=false;
        try{
            if(c.getResponseCode()!=200)throw new IOException("云端结果下载失败");long declared=c.getContentLengthLong(),total=0;
            try(InputStream in=c.getInputStream();FileOutputStream out=new FileOutputStream(partial)){byte[] b=new byte[65536];int n;long deadline=System.nanoTime()+120000000000L;while((n=in.read(b))!=-1){total+=n;if(total>268435456||System.nanoTime()>deadline)throw new IOException("结果超限或下载超时");out.write(b,0,n);}out.getFD().sync();}
            if(declared>=0&&declared!=total)throw new IOException("云端结果下载不完整");validateImage(partial);
            if(!partial.renameTo(target))throw new IOException("无法完成二瞬下载");done=true;
        }finally{c.disconnect();if(!done)partial.delete();}
    }
    static void validateImage(File file)throws Exception{
        try(java.io.RandomAccessFile in=new java.io.RandomAccessFile(file,"r")){if(in.length()<4)throw new IOException("云端 JPEG 不完整");in.seek(in.length()-2);if(in.readUnsignedShort()!=0xffd9)throw new IOException("云端 JPEG 缺少结束标记");}
        android.graphics.BitmapFactory.Options o=new android.graphics.BitmapFactory.Options();o.inJustDecodeBounds=true;android.graphics.BitmapFactory.decodeFile(file.toString(),o);if(o.outWidth<1||o.outHeight<1||!"image/jpeg".equals(o.outMimeType))throw new IOException("云端未返回有效 JPEG");
        if((long)o.outWidth*o.outHeight>100000000L)throw new IOException("云端 JPEG 尺寸超过限制");
        try(android.os.ParcelFileDescriptor input=android.os.ParcelFileDescriptor.open(file,android.os.ParcelFileDescriptor.MODE_READ_ONLY)){CloudDngBridge.validateJpeg(input.getFd());}
        android.graphics.Bitmap check=android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(file),(decoder,info,source)->{decoder.setAllocator(android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE);decoder.setTargetSampleSize(16);decoder.setOnPartialImageListener(error->false);});
        if(check==null)throw new IOException("云端 JPEG 无法解码");check.recycle();
    }
}
