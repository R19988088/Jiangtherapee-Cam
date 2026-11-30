package com.prismraw.camera;

import android.content.Context;
import android.system.Os;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** App-owned model data and read-only installed executables; never starts su. */
final class InstantAppRuntime {
    static File install(Context app,File bundle,File log)throws Exception{
        File base=new File(app.getFilesDir(),"instant-app-v2"),root=new File(base,"LeicaInstantAndroid");
        File nativeDir=new File(app.getApplicationInfo().nativeLibraryDir);
        File marker=new File(base,"native-library-generation");String generation=nativeDir.getCanonicalPath();
        File dataReady=new File(base,"data-ready");
        if(!dataReady.isFile()){
            base.mkdirs();java.lang.Process p=new ProcessBuilder("/system/bin/tar","-xzf",bundle.toString(),"-C",base.toString()).redirectErrorStream(true).redirectOutput(log).start();
            if(!p.waitFor(60,TimeUnit.SECONDS)){p.destroy();throw new IOException("一瞬资源准备超时");}
            if(p.exitValue()!=0)throw new IOException("一瞬资源解包失败");
            Files.write(dataReady.toPath(),InstantService.BUNDLE.getBytes(StandardCharsets.UTF_8));
        }
        if(!marker.isFile()||!generation.equals(new String(Files.readAllBytes(marker.toPath()),StandardCharsets.UTF_8))){
            JSONObject links=new JSONObject(new String(readAsset(app,"instant-native-links.json"),StandardCharsets.UTF_8));
            java.util.Iterator<String> names=links.keys();while(names.hasNext()){
                String name=names.next();File dest=new File(root,name),target=new File(nativeDir,links.getString(name));
                if(!dest.getCanonicalPath().startsWith(base.getCanonicalPath()+File.separator)&&!Files.isSymbolicLink(dest.toPath()))throw new IOException("一瞬资源路径越界");
                if(!target.isFile())throw new IOException("一瞬安装组件缺失");
                // Only enumerated package entries in this app's runtime can be replaced.
                if(Files.isSymbolicLink(dest.toPath())||dest.exists())Files.delete(dest.toPath());
                dest.getParentFile().mkdirs();Os.symlink(target.getAbsolutePath(),dest.getAbsolutePath());
            }
            Files.write(marker.toPath(),generation.getBytes(StandardCharsets.UTF_8));
        }
        return root;
    }
    private static byte[] readAsset(Context app,String name)throws Exception{
        try(InputStream in=app.getAssets().open(name);ByteArrayOutputStream out=new ByteArrayOutputStream()){
            byte[] b=new byte[8192];int n;while((n=in.read(b))!=-1)out.write(b,0,n);return out.toByteArray();
        }
    }
}
