package com.prismraw.camera;

import android.app.job.*;
import android.content.*;
import android.net.Uri;
import android.os.*;
import java.util.*;
import java.util.concurrent.*;

public final class HdrRenderService extends JobService {
    static final String UPDATED="com.prismraw.camera.HDR_FINISHED";
    private static final ExecutorService queue=Executors.newSingleThreadExecutor();
    private final Map<Integer,HdrJob> running=new HashMap<>();
    private final Handler main=new Handler(Looper.getMainLooper());

    static boolean enqueue(Context context,ArrayList<Uri> frames,long[] times,int[] iso,long started){
        PersistableBundle args=new PersistableBundle();
        String[] sources=new String[frames.size()];
        for(int i=0;i<sources.length;i++)sources[i]=frames.get(i).toString();
        args.putStringArray("sources",sources);
        args.putLongArray("times",times);
        args.putIntArray("iso",iso);
        args.putLong("started",started);
        JobScheduler scheduler=context.getSystemService(JobScheduler.class);
        int id=(int)(ContentUris.parseId(frames.get(0)) & 0x7fffffff);
        JobInfo.Builder job=new JobInfo.Builder(id,new ComponentName(context,HdrRenderService.class)).setExtras(args);
        if(Build.VERSION.SDK_INT>=31){
            if(scheduler.schedule(job.setExpedited(true).build())==JobScheduler.RESULT_SUCCESS)return true;
            job.setExpedited(false);
        }
        return scheduler.schedule(job.setOverrideDeadline(0).build())==JobScheduler.RESULT_SUCCESS;
    }

    static void listen(Context context,BroadcastReceiver receiver){
        IntentFilter filter=new IntentFilter(UPDATED);
        if(Build.VERSION.SDK_INT>=33)context.registerReceiver(receiver,filter,Context.RECEIVER_NOT_EXPORTED);
        else context.registerReceiver(receiver,filter);
    }

    @Override public boolean onStartJob(JobParameters params){
        PersistableBundle args=params.getExtras();
        ArrayList<Uri> inputs=new ArrayList<>();
        for(String source:args.getStringArray("sources"))inputs.add(Uri.parse(source));
        HdrJob job=new HdrJob(this,(stage,done,total)->{});
        running.put(params.getJobId(),job);
        queue.execute(()->{
            if(job.cancelled)return;
            String error=null;
            try{
                job.run(inputs,args.getLongArray("times"),args.getIntArray("iso"),args.getLong("started"));
            }catch(Exception|LinkageError|OutOfMemoryError failure){
                error="HDR 合成未完成，原片已保存："+failure.getMessage();
                android.util.Log.w("PrismHDR",error,failure);
            }
            final String message=error;
            main.post(()->{
                if(running.get(params.getJobId())!=job)return;
                running.remove(params.getJobId());
                if(message!=null)getSharedPreferences("renderStatus",0).edit().putString("error",message).apply();
                sendBroadcast(new Intent(UPDATED).setPackage(getPackageName()));
                jobFinished(params,false);
            });
        });
        return true;
    }

    @Override public boolean onStopJob(JobParameters params){
        HdrJob job=running.remove(params.getJobId());
        if(job!=null)job.cancelled=true;
        return true;
    }
}
