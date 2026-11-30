package com.prismraw.camera;

import android.content.Context;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Package-owned data and installed executables for the independent CPU backend. */
final class InstantCpuRuntime {
    private static File installed;
    static String digest(Context c)throws Exception{return asset(c,"instant-cpu-manifest.json").getString("bundleSha256");}
    private static String text(File f)throws Exception{return new String(Files.readAllBytes(f.toPath()),StandardCharsets.UTF_8);}
    private static JSONObject asset(Context c,String name)throws Exception{
        try(InputStream in=c.getAssets().open(name);ByteArrayOutputStream out=new ByteArrayOutputStream()){
            byte[]b=new byte[8192];int n;while((n=in.read(b))!=-1)out.write(b,0,n);return new JSONObject(new String(out.toByteArray(),StandardCharsets.UTF_8));
        }
    }
    static synchronized File install(Context c)throws Exception{
        if(installed!=null)return installed;
        JSONObject manifest=asset(c,"instant-cpu-manifest.json");String digest=manifest.getString("bundleSha256");JSONObject files=manifest.getJSONObject("files"),nativeFiles=manifest.getJSONObject("native");
        File nativeDir=new File(c.getApplicationInfo().nativeLibraryDir);Iterator<String>names=nativeFiles.keys();
        while(names.hasNext()){
            String name=names.next();if(!name.matches("lib[A-Za-z0-9_]+\\.so"))throw new IOException("兼容组件名称无效");
            File f=new File(nativeDir,name);if(!f.isFile()||!InstantService.sha(f).equals(nativeFiles.getString(name)))throw new IOException("兼容处理组件校验失败");
        }
        File base=new File(c.getFilesDir(),"instant-cpu-v1"),root=new File(base,"LeicaInstantCPU"),ready=new File(base,"data-ready");base.mkdirs();
        if(!ready.isFile()||!digest.equals(text(ready))){
            if(base.getUsableSpace()<500L*1024*1024)throw new IOException("首次兼容处理需至少500 MB可用空间");
            if(root.exists()){
                File[]children=root.listFiles();if(children==null)throw new IOException("无法读取兼容资源");
                for(File f:children){String name=f.getName();if((!files.has(name)&&!name.equals("SHA256SUMS.txt"))||Files.isSymbolicLink(f.toPath())||!f.isFile())throw new IOException("兼容资源包含未知文件");}
                for(File f:children)if(!f.delete())throw new IOException("无法更新兼容资源");
            }
            File bundle=new File(base,"data.tar.gz");
            try(InputStream in=c.getAssets().open("instant-cpu-runtime.tar.gz");OutputStream out=new FileOutputStream(bundle)){byte[]b=new byte[65536];int n;while((n=in.read(b))!=-1)out.write(b,0,n);}
            if(!InstantService.sha(bundle).equals(digest))throw new IOException("兼容资源包校验失败");
            Process p=new ProcessBuilder("/system/bin/tar","-xzf",bundle.toString(),"-C",base.toString()).redirectErrorStream(true).redirectOutput(new File(base,"install.log")).start();
            if(!p.waitFor(60,TimeUnit.SECONDS)){p.destroyForcibly();throw new IOException("兼容资源准备超时");}
            if(p.exitValue()!=0)throw new IOException("兼容资源解包失败");bundle.delete();
        }
        String canonical=root.getCanonicalPath()+File.separator;names=files.keys();
        while(names.hasNext()){
            String name=names.next();if(!name.matches("[A-Za-z0-9_.-]+"))throw new IOException("兼容资源路径无效");File f=new File(root,name);
            if(!f.getCanonicalPath().startsWith(canonical)||!f.isFile()||!InstantService.sha(f).equals(files.getString(name)))throw new IOException("兼容资源校验失败："+name);
        }
        try(OutputStream out=new FileOutputStream(ready)){out.write(digest.getBytes(StandardCharsets.UTF_8));}installed=root;return root;
    }
}
