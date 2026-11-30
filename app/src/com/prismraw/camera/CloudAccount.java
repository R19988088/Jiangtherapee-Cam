package com.prismraw.camera;
import android.content.Context;
import android.security.keystore.*;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyStore;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;

/** User sessions are installed at run time, encrypted by a non-exportable device key. */
final class CloudAccount {
    static final String SID="hyperos_sec_common";
    private static final String ALIAS="JCam-Xiaomi-Session-v1";
    static String apiKey()throws Exception{Class<?> c=Class.forName("com.leicainstant.cloud.CloudKeys");java.lang.reflect.Field f=c.getDeclaredField("SECRET");f.setAccessible(true);return (String)f.get(null);}
    private static javax.crypto.SecretKey key()throws Exception{KeyStore s=KeyStore.getInstance("AndroidKeyStore");s.load(null);if(s.containsAlias(ALIAS))return (javax.crypto.SecretKey)s.getKey(ALIAS,null);
        KeyGenerator g=KeyGenerator.getInstance("AES","AndroidKeyStore");g.init(new KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());return g.generateKey();}
    static synchronized void save(Context c,JSONObject data)throws Exception{
        String id=data.getString("mi_id"),cookie=data.getString("cookie");if(!id.matches("[0-9]{1,32}")||cookie.length()>32768||cookie.contains("\n")||cookie.contains("\r")||!cookie.contains("serviceToken="))throw new IOException("小米会话无效");
        // The API signing constant belongs to the referenced protocol, never to the developer's account.
        data.put("app_secret",apiKey());Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.ENCRYPT_MODE,key());byte[] iv=cipher.getIV(),enc=cipher.doFinal(data.toString().getBytes(StandardCharsets.UTF_8));
        File tmp=new File(c.getFilesDir(),"cloud-session.enc.tmp");try(DataOutputStream out=new DataOutputStream(new FileOutputStream(tmp))){out.writeInt(iv.length);out.write(iv);out.write(enc);}
        if(!tmp.renameTo(new File(c.getFilesDir(),"cloud-session.enc")))throw new IOException("无法保存小米登录");
    }
    static synchronized JSONObject read(Context c)throws Exception{
        File bootstrap=new File(c.getFilesDir(),"cloud-bootstrap.json");
        if(bootstrap.isFile()){JSONObject data=new JSONObject(new String(Files.readAllBytes(bootstrap.toPath()),StandardCharsets.UTF_8));save(c,data);if(!bootstrap.delete())throw new IOException("临时登录资料清理失败");}
        try(DataInputStream in=new DataInputStream(new FileInputStream(new File(c.getFilesDir(),"cloud-session.enc")))){
            int n=in.readInt();if(n<12||n>16)throw new IOException("会话格式错误");byte[] iv=new byte[n];in.readFully(iv);ByteArrayOutputStream bytes=new ByteArrayOutputStream();byte[] b=new byte[4096];int k;while((k=in.read(b))!=-1)bytes.write(b,0,k);
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.DECRYPT_MODE,key(),new GCMParameterSpec(128,iv));return new JSONObject(new String(cipher.doFinal(bytes.toByteArray()),StandardCharsets.UTF_8));
        }
    }
    static void logout(Context c){((android.app.job.JobScheduler)c.getSystemService(Context.JOB_SCHEDULER_SERVICE)).cancel(7308);new File(c.getFilesDir(),"cloud-session.enc").delete();new File(c.getFilesDir(),"cloud-bootstrap.json").delete();}
}
