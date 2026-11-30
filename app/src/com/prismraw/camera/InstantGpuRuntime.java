package com.prismraw.camera;

import android.content.Context;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;

/** Persistent ordinary-UID GPU worker. A driver failure is contained in its child process. */
final class InstantGpuRuntime {
    private static final ScheduledExecutorService queue=Executors.newSingleThreadScheduledExecutor();
    private static volatile Process process;private static BufferedReader reader;private static BufferedWriter writer;
    private static File models;private static boolean warmQueued;private static ScheduledFuture<?> idle;
    interface Stage {int run(File log,String...command)throws Exception;}
    private static JSONObject manifest(Context c)throws Exception{try(InputStream in=c.getAssets().open("instant-gpu-manifest.json");ByteArrayOutputStream out=new ByteArrayOutputStream()){byte[]b=new byte[8192];int n;while((n=in.read(b))!=-1)out.write(b,0,n);return new JSONObject(new String(out.toByteArray(),StandardCharsets.UTF_8));}}
    private static File install(Context c)throws Exception{
        if(models!=null)return models;JSONObject m=manifest(c),files=m.getJSONObject("files");File root=new File(c.getFilesDir(),"instant-gpu-v1");root.mkdirs();
        if(root.getUsableSpace()<200L*1024*1024)throw new IOException("一瞬加速需至少200 MB可用空间");
        Iterator<String>names=files.keys();while(names.hasNext()){
            String name=names.next();if(!name.matches("(high|low|colorfix)\\.(bin|param)"))throw new IOException("加速模型名称无效");JSONObject row=files.getJSONObject(name);File f=new File(root,name);
            if(Files.isSymbolicLink(f.toPath()))throw new IOException("加速模型路径无效");
            if(!f.isFile()||f.length()!=row.getLong("bytes")||!InstantService.sha(f).equals(row.getString("sha256"))){
                try(InputStream in=c.getAssets().open("gpu/"+name);OutputStream out=new FileOutputStream(f)){byte[]b=new byte[65536];int n;while((n=in.read(b))!=-1)out.write(b,0,n);}
                if(!InstantService.sha(f).equals(row.getString("sha256")))throw new IOException("加速模型校验失败");
            }
        }
        File nativeFile=new File(c.getApplicationInfo().nativeLibraryDir,"libInstantGpu.so");if(!InstantService.sha(nativeFile).equals(m.getString("nativeSha256")))throw new IOException("加速组件校验失败");models=root;return root;
    }
    private static void append(File log,String line)throws IOException{try(Writer out=new OutputStreamWriter(new FileOutputStream(log,true),StandardCharsets.UTF_8)){out.write(line);out.write('\n');}}
    private static void ensure(Context c,String preset,File log)throws Exception{
        if(process!=null&&process.isAlive()){append(log,"GPU_SERVER_REUSED true");return;}
        File root=install(c);File bin=new File(c.getApplicationInfo().nativeLibraryDir),identity=new File(bin,"libjcam_instant_identity.so");
        Process active=new ProcessBuilder(identity.toString(),new File(bin,"libInstantGpu.so").toString(),root.toString(),preset).redirectErrorStream(true).start();process=active;
        reader=new BufferedReader(new InputStreamReader(active.getInputStream(),StandardCharsets.UTF_8));writer=new BufferedWriter(new OutputStreamWriter(active.getOutputStream(),StandardCharsets.UTF_8));
        String line;while((line=reader.readLine())!=null){append(log,line);if(line.equals("GPU_SERVER_READY")){armIdle();return;}}
        throw new IOException("一瞬加速准备失败");
    }
    private static void armIdle(){if(idle!=null)idle.cancel(false);Process expected=process;idle=queue.schedule(()->{if(process==expected)cancel();},120,TimeUnit.SECONDS);}
    static synchronized void warm(Context context,String preset){
        if(InstantBackend.requested(context).equals("cpu")||warmQueued||(process!=null&&process.isAlive()))return;warmQueued=true;Context c=context.getApplicationContext();
        queue.execute(()->{try{File log=new File(c.getFilesDir(),"instant-gpu-prepare.log");if(log.exists())log.delete();ensure(c,preset,log);}catch(Exception e){cancel();}finally{synchronized(InstantGpuRuntime.class){warmQueued=false;}}});
    }
    static void cancel(){Process active=process;process=null;if(active!=null){active.destroy();Thread killer=new Thread(()->{try{if(!active.waitFor(4,TimeUnit.SECONDS))active.destroyForcibly();}catch(InterruptedException e){active.destroyForcibly();Thread.currentThread().interrupt();}},"Instant-GPU-stop");killer.setDaemon(true);killer.start();}}
    static int render(Context c,File identity,File log,String[]args,Stage stage)throws Exception{
        File data=new File(args[1]),input=new File(args[2]),prefix=new File(args[3]),bin=identity.getParentFile(),work=new File(prefix+".work");String preset=args[4];
        if(!work.mkdir())throw new IOException("无法准备一瞬临时目录");File segInput=new File(work,"seg_input.bin"),seg=new File(work,"seg"),styleInput=new File(work,"style_input.bin"),image=new File(work,"image");
        File resize=new File(bin,"libImagePreprocess.so"),segment=new File(bin,"libCpuResearch.so");
        int rc=stage.run(log,resize.toString(),"seg",input.toString(),segInput.toString());if(rc!=0)return rc;
        rc=stage.run(log,segment.toString(),new File(data,"seg-768-addresses.qad").toString(),new File(data,"seg768.plan").toString(),new File(data,"seg768.qnn.bin").toString(),seg.toString(),"0",segInput.toString(),"120");if(rc!=0)return rc;
        rc=stage.run(log,resize.toString(),"style",input.toString(),styleInput.toString(),seg+".u8");if(rc!=0)return rc;
        Future<Integer> task=queue.submit(()->{
            if(idle!=null)idle.cancel(false);ensure(c.getApplicationContext(),preset,log);String id=UUID.randomUUID().toString();
            for(String path:new String[]{input.toString(),styleInput.toString(),image.toString()})if(path.indexOf('\n')>=0||path.indexOf('\t')>=0)throw new IOException("一瞬路径无效");
            writer.write(id+"\t"+input+"\t"+styleInput+"\t"+image+"\t"+preset+"\n");writer.flush();String line;
            while((line=reader.readLine())!=null){append(log,line);if(line.startsWith("GPU_JOB_DONE "+id+" ")){int code=Integer.parseInt(line.substring(line.lastIndexOf(' ')+1));armIdle();return code;}}
            throw new IOException("一瞬加速进程已退出");
        });
        try{rc=task.get(180,TimeUnit.SECONDS);}catch(Exception e){cancel();task.cancel(true);throw new IOException("一瞬加速未完成",e);}if(rc!=0)return rc;
        if(!new File(image+".rgb").renameTo(new File(prefix+".rgb"))||!new File(image+".nv12").renameTo(new File(prefix+".nv12")))throw new IOException("无法发布一瞬处理数据");
        for(String name:new String[]{"seg_input.bin","seg","seg.u8","style_input.bin","image.style"}){File f=new File(work,name);if(f.exists()&&!f.delete())throw new IOException("无法回收一瞬临时数据");}
        if(!work.delete())throw new IOException("无法释放一瞬临时目录");append(log,"PIPELINE_COMPLETE segmentation=cpu style=vulkan colorfix=vulkan");return 0;
    }
}
