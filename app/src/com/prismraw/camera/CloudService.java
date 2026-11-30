package com.prismraw.camera;
import android.app.job.*;
import android.content.*;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

public final class CloudService extends JobService {
    static final int JOB=7308;private volatile boolean stopped;private static volatile boolean active;
    private final java.util.concurrent.ExecutorService worker=java.util.concurrent.Executors.newSingleThreadExecutor();
    static SharedPreferences prefs(Context c){return c.getSharedPreferences("cloud",0);}
    static synchronized boolean busy(Context c){
        if(active)return true;
        boolean marked=prefs(c).getBoolean("busy",false);
        if(marked&&((JobScheduler)c.getSystemService(JOB_SCHEDULER_SERVICE)).getPendingJob(JOB)==null){
            prefs(c).edit().putBoolean("busy",false).putString("message","上次二瞬已中断，可继续同一 DNG 任务").apply();return false;
        }
        return marked;
    }
    static synchronized void enqueue(Context c,Uri source)throws Exception{
        if(source==null)throw new IOException("请先选择原始 DNG");
        if(busy(c))throw new IOException("二瞬已有任务正在处理");PersistableBundle data=new PersistableBundle();data.putString("source",source.toString());
        JobInfo job=new JobInfo.Builder(JOB,new ComponentName(c,CloudService.class)).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setExtras(data).setOverrideDeadline(0).build();
        prefs(c).edit().putBoolean("busy",true).putString("lastSource",source.toString()).putString("message","二瞬已排队").remove("result").apply();
        if(((JobScheduler)c.getSystemService(JOB_SCHEDULER_SERVICE)).schedule(job)!=JobScheduler.RESULT_SUCCESS){prefs(c).edit().putBoolean("busy",false).apply();throw new IOException("无法安排二瞬任务");}
    }
    private void stage(String message)throws IOException{if(stopped||Thread.currentThread().isInterrupted())throw new IOException("任务已中断");prefs(this).edit().putString("message",message).apply();}
    @Override public boolean onStartJob(JobParameters job){stopped=false;active=true;worker.execute(()->{try{run(job);}catch(Exception|LinkageError e){prefs(this).edit().putString("message","二瞬未完成："+(e instanceof LinkageError?e.getClass().getSimpleName():e.getMessage())+"；原 DNG 已保留").apply();android.util.Log.e("JCamCloud","Job failed: "+e.getClass().getSimpleName());}finally{active=false;prefs(this).edit().putBoolean("busy",false).apply();if(!stopped)jobFinished(job,false);}});return true;}
    @Override public boolean onStopJob(JobParameters job){stopped=true;prefs(this).edit().putBoolean("busy",false).putString("message","二瞬已中断，可从原 DNG 续接同一任务").apply();return false;}
    @Override public void onDestroy(){worker.shutdownNow();super.onDestroy();}
    private static void write(File p,JSONObject value)throws Exception{File tmp=new File(p.getParentFile(),p.getName()+".tmp");try(OutputStream out=new FileOutputStream(tmp)){out.write(value.toString().getBytes(StandardCharsets.UTF_8));}if(!tmp.renameTo(p))throw new IOException("无法保存二瞬进度");}
    private void run(JobParameters params)throws Exception{
        long start=SystemClock.elapsedRealtime();stage("正在准备二瞬 DNG");JSONObject auth=CloudAccount.read(this);CloudTransport client=new CloudTransport(auth,this);
        String account=CloudTransport.hex(auth.getString("mi_id").getBytes(StandardCharsets.UTF_8),"SHA-256");
        Uri source=Uri.parse(params.getExtras().getString("source"));File folder=new File(getFilesDir(),"cloud-job-"+account.substring(0,16));folder.mkdirs();File input=new File(folder,"input.dng"),stateFile=new File(folder,"state.json");
        try(InputStream in=getContentResolver().openInputStream(source);OutputStream out=new FileOutputStream(input)){if(in==null)throw new IOException("无法打开 DNG");byte[] b=new byte[65536];int n;long total=0;while((n=in.read(b))!=-1){total+=n;if(total>134217728)throw new IOException("DNG 超过 128 MiB");out.write(b,0,n);}}
        String inputSha=InstantService.sha(input);JSONObject state=stateFile.isFile()?new JSONObject(new String(Files.readAllBytes(stateFile.toPath()),StandardCharsets.UTF_8)):null;
        if(state!=null&&!state.optString("inputSha256").equals(inputSha)&&!state.optString("status").equals("completed"))throw new IOException("请先续接上次未完成的 DNG，避免重复创建云端任务");
        if(state==null||!state.optString("inputSha256").equals(inputSha)){
            // Completed intermediate image is disposable; retain the original DNG in MediaStore.
            for(File f:folder.listFiles())if(f.getName().startsWith("JCamCloud_")||f.getName().equals("returned.jpg")||f.getName().equals("returned.jpg.partial")||f.getName().startsWith("cloud-plain-"))f.delete();
            stage("正在打包 DNG");CloudPack.Result packed=CloudPack.wrap(this,input,folder);
            state=new JSONObject().put("inputSha256",inputSha).put("accountHash",account).put("container",packed.file.getName()).put("pack",packed.receipt).put("requestId",java.util.UUID.randomUUID().toString()).put("status","new");write(stateFile,state);
        }
        if(!state.getString("accountHash").equals(account))throw new IOException("账号与二瞬任务不匹配");
        if(state.optString("status").equals("completed")&&state.has("publishedResult")){
            Uri existing=Uri.parse(state.getString("publishedResult"));
            try(android.os.ParcelFileDescriptor checked=getContentResolver().openFileDescriptor(existing,"r")){
                if(checked!=null){DevelopQueue.completed(this,source,existing);prefs(this).edit().putString("message","这张 DNG 的二瞬结果已保存").putString("result",existing.toString()).apply();input.delete();return;}
            }catch(FileNotFoundException ignored){}
        }
        String request=state.getString("requestId");
        if(state.optBoolean("createInFlight")&&!state.has("taskId"))throw new IOException("任务创建结果待确认，已停止自动重发");
        if(!state.has("uploadedUrl")){stage("正在上传打包 DNG");File container=new File(folder,state.getString("container"));if(!InstantService.sha(container).equals(state.getJSONObject("pack").getString("containerSha256")))throw new IOException("封装文件身份不一致");state.put("uploadedUrl",client.upload(container,request)).put("status","uploaded");write(stateFile,state);}
        if(!state.has("taskId")){
            stage("正在创建小米二瞬任务");state.put("createInFlight",true);write(stateFile,state);
            try{JSONObject response=client.post("legend/create",client.identity(request).put("imgUrl",state.getString("uploadedUrl")));state.put("taskId",response.getString("taskId")).put("createInFlight",false).put("status","pending");write(stateFile,state);}
            catch(CloudTransport.Rejected rejected){if(rejected.code==401||rejected.code==403||rejected.code==429){state.put("createInFlight",false).put("lastCreateRejectedCode",rejected.code);write(stateFile,state);}throw rejected;}
        }
        long deadline=SystemClock.elapsedRealtime()+300000;
        while(!state.has("resultUrl")){
            stage("小米云端正在处理二瞬");if(SystemClock.elapsedRealtime()>deadline)throw new IOException("云端仍在处理，进度已保存，可续接");
            JSONObject response=client.post("legend/getResult",client.identity(request).put("taskId",state.getString("taskId")));String status=response.optString("status","pending");
            if(status.equals("completed"))state.put("resultUrl",response.getString("imgUrl"));
            else if(!status.equals("pending")&&!status.equals("processing"))throw new IOException("云端任务返回 "+status);
            state.put("status",status);write(stateFile,state);if(!state.has("resultUrl"))Thread.sleep(3000);
        }
        stage("正在保存二瞬结果");File image=new File(folder,"returned.jpg");
        if(image.isFile())try{CloudTransport.validateImage(image);}catch(Exception invalid){if(!image.delete())throw new IOException("无法回收不完整的云端结果");}
        if(!image.isFile())CloudTransport.download(state.getString("resultUrl"),image);
        if(!InstantService.sha(input).equals(inputSha))throw new IOException("原 DNG 身份不一致");
        stage("正在保存二瞬结果");ContentValues values=new ContentValues();values.put(MediaStore.Images.Media.DISPLAY_NAME,"JCam_Cloud_"+System.currentTimeMillis()+".jpg");values.put(MediaStore.Images.Media.MIME_TYPE,"image/jpeg");values.put(MediaStore.Images.Media.RELATIVE_PATH,"Pictures/JCam/");values.put(MediaStore.Images.Media.IS_PENDING,1);Uri result=getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,values);if(result==null)throw new IOException("无法保存二瞬结果");boolean published=false;
        try{try(InputStream in=new FileInputStream(image);OutputStream out=getContentResolver().openOutputStream(result)){byte[] b=new byte[65536];int n;while((n=in.read(b))!=-1)out.write(b,0,n);}values.clear();values.put(MediaStore.Images.Media.IS_PENDING,0);if(getContentResolver().update(result,values,null,null)!=1)throw new IOException("发布失败");published=true;}finally{if(!published)getContentResolver().delete(result,null,null);}
        BitmapFactory.Options bounds=new BitmapFactory.Options();bounds.inJustDecodeBounds=true;BitmapFactory.decodeFile(image.toString(),bounds);
        JSONObject receipt=new JSONObject().put("status","passed").put("pack",state.getJSONObject("pack")).put("source",source.toString()).put("result",result.toString()).put("outputSha256",InstantService.sha(image)).put("outputWidth",bounds.outWidth).put("outputHeight",bounds.outHeight).put("taskHash",CloudTransport.hex(state.getString("taskId").getBytes(StandardCharsets.UTF_8),"SHA-256")).put("sourceDngUnmodified",true).put("appWallSeconds",(SystemClock.elapsedRealtime()-start)/1000.0);
        RawStore.audit(this,"cloud-last.json",receipt);state.put("status","completed").put("publishedResult",result.toString());write(stateFile,state);
        DevelopQueue.completed(this,source,result);prefs(this).edit().putString("message","二瞬已保存到照片").putString("result",result.toString()).apply();input.delete();image.delete();new File(folder,state.getString("container")).delete();
    }
}
