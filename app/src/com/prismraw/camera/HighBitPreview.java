package com.prismraw.camera;

import android.content.Context;
import android.graphics.*;
import android.graphics.drawable.BitmapDrawable;
import android.hardware.*;
import android.view.*;

/** SDR photo layer for Android 14+. The activity's UI swapchain may independently be 8-bit. */
final class HighBitPreview extends SurfaceView implements SurfaceHolder.Callback {
    private final FilmPreview image;
    private SurfaceControl layer;
    private boolean busy,dirty,failed;
    private int generation;
    int presentedFormat,frames;
    private static final long USAGE=HardwareBuffer.USAGE_GPU_COLOR_OUTPUT |
            HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE | HardwareBuffer.USAGE_COMPOSER_OVERLAY;
    HighBitPreview(Context c,FilmPreview image){
        super(c);this.image=image;setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        getHolder().addCallback(this);
    }
    @Override public void surfaceCreated(SurfaceHolder holder){
        try{
            layer=new SurfaceControl.Builder().setName("JCam graded photo").setParent(getSurfaceControl()).build();
        }catch(RuntimeException e){fallback(e);}
    }
    @Override public void surfaceChanged(SurfaceHolder holder,int format,int w,int h){
        if(layer==null)return;
        try{
            Canvas canvas=holder.lockCanvas();
            if(canvas!=null){try{canvas.drawColor(Color.BLACK);}finally{holder.unlockCanvasAndPost(canvas);}}
            requestFrame();
        }catch(RuntimeException e){fallback(e);}
    }
    @Override public void surfaceDestroyed(SurfaceHolder holder){
        generation++;
        if(layer!=null){
            try(SurfaceControl.Transaction tx=new SurfaceControl.Transaction()){tx.reparent(layer,null).apply();}
            layer.release();layer=null;
        }
    }
    private void fallback(Exception e){
        android.util.Log.w("PrismPreview","High precision presentation unavailable",e);
        failed=true;post(()->setVisibility(GONE));
    }
    void requestFrame(){
        if(failed||layer==null)return;
        if(busy){dirty=true;return;}
        boolean shader=image.usesShader();
        Bitmap bitmap=image.getDrawable() instanceof BitmapDrawable?((BitmapDrawable)image.getDrawable()).getBitmap():null;
        if(!shader&&(bitmap==null||bitmap.isRecycled()))return;
        int w=shader?image.imageWidth():bitmap.getWidth(),h=shader?image.imageHeight():bitmap.getHeight();
        int format=HardwareBuffer.RGBA_1010102;
        if(!HardwareBuffer.isSupported(w,h,format,1,USAGE))format=HardwareBuffer.RGBA_FP16;
        HardwareBuffer buffer=null;HardwareBufferRenderer renderer=null;
        try{
            buffer=HardwareBuffer.create(w,h,format,1,USAGE);renderer=new HardwareBufferRenderer(buffer);
            RenderNode node=new RenderNode("Prism graded preview");node.setPosition(0,0,w,h);
            Canvas canvas=node.beginRecording(w,h);
            if(shader)image.drawNative(canvas);else canvas.drawBitmap(bitmap,null,new Rect(0,0,w,h),null);
            node.endRecording();renderer.setContentRoot(node);
            final HardwareBuffer frame=buffer;final HardwareBufferRenderer owner=renderer;final int token=generation;
            busy=true;dirty=false;
            renderer.obtainRenderRequest().setColorSpace(ColorSpace.get(ColorSpace.Named.SRGB)).draw(
                getContext().getMainExecutor(),result->{
                try(SyncFence fence=result.getFence()){
                    if(token==generation&&layer!=null){
                        if(result.getStatus()!=HardwareBufferRenderer.RenderResult.SUCCESS)throw new IllegalStateException("GPU presentation failed");
                        float scale=Math.min(getWidth()/(float)w,getHeight()/(float)h);
                        try(SurfaceControl.Transaction tx=new SurfaceControl.Transaction()){
                            tx.setBuffer(layer,frame,fence).setDataSpace(layer,DataSpace.DATASPACE_SRGB)
                              .setScale(layer,scale,scale).setPosition(layer,(getWidth()-w*scale)/2,(getHeight()-h*scale)/2)
                              .setLayer(layer,1).setVisibility(layer,true).apply();
                        }
                        presentedFormat=frame.getFormat();frames++;
                    }
                }catch(RuntimeException e){fallback(e);}
                finally{owner.close();frame.close();node.discardDisplayList();busy=false;if(dirty)requestFrame();}
            });
        }catch(RuntimeException e){
            busy=false;if(renderer!=null)renderer.close();if(buffer!=null)buffer.close();fallback(e);
        }
    }
}