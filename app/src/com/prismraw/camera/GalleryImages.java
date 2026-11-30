package com.prismraw.camera;

import android.content.Context;
import android.graphics.*;
import android.media.MediaMetadataRetriever;
import android.os.*;
import android.util.LruCache;
import android.util.Size;
import android.widget.ImageView;
import java.util.concurrent.*;

/** Shared bounded cache and recycled-view requests, independent of collection size. */
final class GalleryImages {
 static final LruCache<String,Bitmap>cache=new LruCache<String,Bitmap>(24*1024*1024){protected int sizeOf(String key,Bitmap b){return b.getAllocationByteCount();}};
 final ThreadPoolExecutor workers=new ThreadPoolExecutor(2,2,20,TimeUnit.SECONDS,new ArrayBlockingQueue<>(96),new ThreadPoolExecutor.DiscardOldestPolicy());
 private final Context app;private final Handler main=new Handler(Looper.getMainLooper());
 GalleryImages(Context c){app=c.getApplicationContext();workers.allowCoreThreadTimeOut(true);}
 void close(){workers.shutdownNow();}
 void load(ImageView view,GalleryStore.Item item,int edge){String key=item.key()+":"+edge;view.setTag(key);Bitmap cached=cache.get(key);if(cached!=null){view.setImageBitmap(cached);return;}view.setImageDrawable(null);workers.execute(()->{if(!key.equals(view.getTag()))return;Bitmap b=null;try{b=decode(app,item,edge);}catch(Exception|LinkageError ignored){}final Bitmap result=b;if(result!=null)cache.put(key,result);main.post(()->{if(key.equals(view.getTag())&&result!=null)view.setImageBitmap(result);});});}
 static Bitmap decode(Context c,GalleryStore.Item item,int edge)throws Exception{
  if(item.video){try{return c.getContentResolver().loadThumbnail(item.uri,new Size(edge,edge),new CancellationSignal());}catch(Exception e){try(MediaMetadataRetriever retriever=new MediaMetadataRetriever()){retriever.setDataSource(c,item.uri);return retriever.getScaledFrameAtTime(0,MediaMetadataRetriever.OPTION_CLOSEST_SYNC,edge,edge);}}}
  return GalleryThumbnails.decode(c,item.uri,item.raw,item.color,edge,new CancellationSignal());
 }
}
