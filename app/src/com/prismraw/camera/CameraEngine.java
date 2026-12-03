package com.prismraw.camera;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.*;
import android.hardware.camera2.*;
import android.hardware.camera2.params.MeteringRectangle;
import android.media.*;
import android.os.*;
import android.util.*;
import android.view.Surface;
import org.json.*;
import java.util.*;
import java.util.function.Consumer;

final class CameraEngine {
    static final long MAX_SHUTTER_NS = 62_500_000L;

    interface Listener {
        void state(String text,boolean ready);
        void opened(Lens lens,Size previewSize,Size rawSize);
        void observed(int iso,long exposureNs,float diopters);
        void saved(RawStore.Saved file);
        void burstSaved(android.net.Uri lastFrame);
    }
    private static final class TapFocus {
        final MeteringRectangle[] region;
        final Consumer<Boolean> result;
        final long startedAt = SystemClock.elapsedRealtime();
        long triggerFrame = Long.MAX_VALUE;
        boolean scanning = true;
        Float distance;
        Integer lastState;

        TapFocus(MeteringRectangle region, Consumer<Boolean> result) {
            this.region = new MeteringRectangle[]{region};
            this.result = result;
        }
    }
    static final class Lens {
        final String id,openId; final float equivalent; final CameraCharacteristics characteristics; final List<CameraCatalog.Stream> streams; final float focal; Lens alternative;
        final Set<CaptureRequest.Key<?>> requestKeys;
        Lens(String id,String openId,CameraCharacteristics c,CameraCharacteristics owner,List<CameraCatalog.Stream> streams,float focal){this.id=id;this.openId=openId;this.equivalent=CameraCatalog.equivalent(c,focal);characteristics=c;this.streams=streams;this.focal=focal;
            requestKeys=new HashSet<>(owner.getAvailableCaptureRequestKeys());
        }
        String label(){if(CameraCatalog.houji()){if(id.equals("3"))return "超广";if(id.equals("2"))return "主摄";if(id.equals("4"))return "长焦";}return equivalent>0?String.format(Locale.US,"%.0f mm",equivalent):String.format(Locale.US,"相机 %s",id);}
        boolean manual(){return requestKeys.contains(CaptureRequest.SENSOR_EXPOSURE_TIME)&&requestKeys.contains(CaptureRequest.SENSOR_SENSITIVITY)
                &&requestKeys.contains(CaptureRequest.CONTROL_AE_MODE)&&characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)!=null&&characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)!=null&&has(characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR);}
        long maxShutter(){
            Range<Long> r=characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
            return r==null?MAX_SHUTTER_NS:Math.min(MAX_SHUTTER_NS,r.getUpper());
        }
        Range<Integer> limitedAeFps(){
            Range<Integer>[] ranges=characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            Range<Integer> best=null;
            if(ranges!=null)for(Range<Integer> fps:ranges){
                if(fps.getLower()<16)continue;
                if(best==null || fps.getLower()<best.getLower() ||
                    (fps.getLower().equals(best.getLower()) && Math.abs(fps.getUpper()-30)<Math.abs(best.getUpper()-30)))best=fps;
            }
            return best;
        }
        float maxDiopters(){if(!requestKeys.contains(CaptureRequest.LENS_FOCUS_DISTANCE))return 0;Float v=characteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);return v==null?0:v;}
        boolean supportsTapFocus(){
            Integer regions=characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
            return regions!=null && regions>0 &&
                    has(characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES),CaptureRequest.CONTROL_AF_MODE_AUTO) &&
                    requestKeys.contains(CaptureRequest.CONTROL_AF_TRIGGER) &&
                    requestKeys.contains(CaptureRequest.CONTROL_AF_MODE) &&
                    requestKeys.contains(CaptureRequest.CONTROL_AF_REGIONS);
        }
    }
    final ArrayList<Lens> lenses=new ArrayList<>();
    private final Context context;private final Listener listener;private final CameraManager manager;
    private final HandlerThread thread=new HandlerThread("Prism-Camera");private final Handler worker;private final Handler main=new Handler(Looper.getMainLooper());
    private final java.util.concurrent.ExecutorService burstWriter=java.util.concurrent.Executors.newSingleThreadExecutor();
    private CameraDevice device;private CameraCaptureSession session;private ImageReader reader;private Surface previewSurface;
    private CaptureRequest.Builder repeating;private Lens lens;private int generation;private long captureSequence;private boolean ready,busy;
    volatile boolean jpegMode,cloudMode,instantMode,instant5000K;volatile int deviceDegrees;private InstantWhiteBalance fixedWhite;
    volatile boolean jsrSfAvailable;
    private volatile boolean burstWriting;
    private Image pendingImage;private CaptureResult pendingResult;
    private int iso=100,ev=0;private long exposure=10000000L;private float focus=0;private boolean manual,manualFocus,awbLock;
    private boolean metered;private int observedIso=100;private long observedExposure=10000000;private float observedFocus;private long lastUi,lastExposureAudit;
    private Rect focusCrop;
    private TapFocus tapFocus;
    private Runnable shotAfterFocus;
    private final Runnable focusTimeout = () -> finishTapFocus(false, null);
    private final Runnable focusReset = this::restorePreviewFocus;
    private final Runnable captureTimeout=()->failCapture("拍摄超时，请重试");
    private long pendingJsrSfShutterAt, minBurstFrameDuration;
    private boolean pendingJsrSfTca, pendingJsrSfArtifact;
    private final Runnable jsrSfMeteringTimeout=()->{
        pendingJsrSfShutterAt=0;
        status("JSR-SF 自动测光超时，请重试",ready);
    };
    CameraEngine(Context context,Listener listener)throws Exception{
        this.context=context.getApplicationContext();this.listener=listener;manager=(CameraManager)context.getSystemService(Context.CAMERA_SERVICE);
        discover();thread.start();worker=new Handler(thread.getLooper());
    }
    private static boolean has(int[] values,int wanted){if(values!=null)for(int v:values)if(v==wanted)return true;return false;}
    private void discover()throws Exception{
        JSONObject audit=new JSONObject();audit.put("model",Build.MODEL);audit.put("manufacturer",Build.MANUFACTURER);audit.put("sdk",Build.VERSION.SDK_INT);
        JSONArray cameras=new JSONArray();
        lenses.addAll(CameraCatalog.discover(manager,cameras));
        audit.put("cameras",cameras);RawStore.audit(context,"capabilities.json",audit);
    }
    private void status(String s,boolean r){main.post(()->listener.state(s,r));}
    void open(Lens selected,SurfaceTexture texture){worker.post(()->openWorker(selected,texture));}
    @SuppressLint("MissingPermission") private void openWorker(Lens selected,SurfaceTexture texture){
        closeWorker();metered=false;lens=selected;fixedWhite=null;manual=false;manualFocus=false;awbLock=false;ev=0;final int token=++generation;
        status("正在连接相机",false);
        try{
            manager.openCamera(lens.openId,new CameraDevice.StateCallback(){
                public void onOpened(CameraDevice d){if(token!=generation){d.close();return;}device=d;configure(token,texture,0);}
                public void onDisconnected(CameraDevice d){d.close();if(token==generation){closeWorker();status("相机已断开，请重新进入",false);}}
                public void onError(CameraDevice d,int error){
                    d.close();if(token!=generation)return;
                    if(error==ERROR_CAMERA_DEVICE)routeFailed(texture,"相机暂不可用（"+error+"）");
                    else {closeWorker();status("相机暂不可用（"+error+"）",false);}
                }
            },worker);
        }catch(IllegalArgumentException e){routeFailed(texture,"打开失败："+e.getMessage());}
        catch(CameraAccessException e){
            if(e.getReason()==CameraAccessException.CAMERA_ERROR)routeFailed(texture,"打开失败："+e.getMessage());
            else{closeWorker();status("打开失败："+e.getMessage(),false);}
        }catch(RuntimeException e){closeWorker();status("打开失败："+e.getMessage(),false);}
    }
    private void routeFailed(SurfaceTexture texture,String message){
        Lens next=lens.alternative;
        if(next!=null){openWorker(next,texture);return;}
        closeWorker();status(message,false);
    }
    private void configure(int token,SurfaceTexture texture,int index){
        if(token!=generation)return;
        releaseStreams();
        if(index>=lens.streams.size()){
            routeFailed(texture,"该镜头的 RAW 和预览组合不可用，请切换镜头或从照片页导入 DNG");return;
        }
        CameraCatalog.Stream stream=lens.streams.get(index);
        Runnable retry=()->worker.post(()->configure(token,texture,index+1));
        try{
            texture.setDefaultBufferSize(stream.preview.getWidth(),stream.preview.getHeight());
            previewSurface=new Surface(texture);
            Size captureSize=stream.raw;
            if(jpegMode){Size[] choices=lens.characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP).getOutputSizes(ImageFormat.JPEG);Size best=null;double score=Double.MAX_VALUE;for(Size s:choices){long pixels=(long)s.getWidth()*s.getHeight();if(pixels>16000000L)continue;double rank=Math.abs(Math.log((double)s.getWidth()/s.getHeight()/(4.0/3)))*10+Math.abs(Math.log(pixels/12582912.0));if(rank<score){score=rank;best=s;}}if(best==null)throw new IllegalStateException("镜头未开放 JPEG");captureSize=best;}
            final Size actualSize=captureSize;
            reader=ImageReader.newInstance(captureSize.getWidth(),captureSize.getHeight(),jpegMode?ImageFormat.JPEG:stream.format,2);
            final ImageReader attempt=reader;
            reader.setOnImageAvailableListener(r->{
                if(token!=generation||r!=reader)return;
                Image image=null;try{image=r.acquireNextImage();if(image==null)return;
                    if(!busy){image.close();return;}
                    if (sfBurst!=null) {
                        try (Image raw=image) { sfBurst.image(raw); }
                        finally { image=null; }
                        finishJsrSfIfReady();
                        return;
                    }
                    if (publishingBurst) { image.close(); return; }
                    if(pendingImage!=null)pendingImage.close();pendingImage=image;tryWrite();
                }catch(Exception e){if(image!=null&&image!=pendingImage)image.close();failCapture("RAW 接收失败："+e.getMessage());}
            },worker);
            CameraCaptureSession.StateCallback callback=new CameraCaptureSession.StateCallback(){
                public void onConfigured(CameraCaptureSession s){
                    if(token!=generation||reader!=attempt){s.close();return;}
                    session=s;
                    try{
                        repeating=device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);repeating.addTarget(previewSurface);
                        apply(repeating);session.setRepeatingRequest(repeating.build(),previewCallback,worker);ready=true;
                        jsrSfAvailable = lens.manual() && !jpegMode &&
                            JsrSfBurst.supports(stream.format, actualSize.getWidth(), actualSize.getHeight());
                        if (jsrSfAvailable) {
                            android.hardware.camera2.params.StreamConfigurationMap map =
                                lens.characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                            try {
                                minBurstFrameDuration = Math.max(map.getOutputMinFrameDuration(stream.format, stream.raw),
                                    map.getOutputMinFrameDuration(SurfaceTexture.class, stream.preview));
                            } catch (IllegalArgumentException unavailable) {
                                minBurstFrameDuration = 0;
                            }
                        }
                        Lens current=lens;main.post(()->listener.opened(current,stream.preview,actualSize));status("准备就绪",true);
                    }catch(CameraAccessException|RuntimeException e){session=null;s.close();retry.run();}
                }
                public void onConfigureFailed(CameraCaptureSession s){
                    s.close();if(token==generation&&reader==attempt)retry.run();
                }
            };
            if(lens.id.equals(lens.openId)){
                device.createCaptureSession(Arrays.asList(previewSurface,reader.getSurface()),callback,worker);
            }else{
                android.hardware.camera2.params.OutputConfiguration display=new android.hardware.camera2.params.OutputConfiguration(previewSurface);
                android.hardware.camera2.params.OutputConfiguration raw=new android.hardware.camera2.params.OutputConfiguration(reader.getSurface());
                display.setPhysicalCameraId(lens.id);raw.setPhysicalCameraId(lens.id);
                android.hardware.camera2.params.SessionConfiguration config=new android.hardware.camera2.params.SessionConfiguration(
                    android.hardware.camera2.params.SessionConfiguration.SESSION_REGULAR,Arrays.asList(display,raw),r->worker.post(r),callback);
                device.createCaptureSession(config);
            }
        }catch(SecurityException e){closeWorker();status("相机会话失败："+e.getMessage(),false);}
        catch(CameraAccessException e){if(e.getReason()==CameraAccessException.CAMERA_ERROR)retry.run();else{closeWorker();status("相机会话失败："+e.getMessage(),false);}}
        catch(RuntimeException e){retry.run();}
    }
    private <T> void setIfAvailable(CaptureRequest.Builder request,CaptureRequest.Key<T> key,T value){
        if(lens.requestKeys.contains(key))request.set(key,value);
    }
    private void apply(CaptureRequest.Builder request){
        setIfAvailable(request,CaptureRequest.CONTROL_MODE,CaptureRequest.CONTROL_MODE_AUTO);
        if(manual&&lens.manual()){
            request.set(CaptureRequest.CONTROL_AE_MODE,CaptureRequest.CONTROL_AE_MODE_OFF);
            request.set(CaptureRequest.SENSOR_SENSITIVITY,iso);request.set(CaptureRequest.SENSOR_EXPOSURE_TIME,exposure);
        }else{
            if(jpegMode||!lens.manual()){
                Range<Integer> fps=lens.limitedAeFps();
                if(fps!=null)setIfAvailable(request,CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,fps);
            }
            setIfAvailable(request,CaptureRequest.CONTROL_AE_MODE,CaptureRequest.CONTROL_AE_MODE_ON);setIfAvailable(request,CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,ev);
        }
        int[] af=lens.characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        if(manualFocus&&lens.maxDiopters()>0){setIfAvailable(request,CaptureRequest.CONTROL_AF_MODE,CaptureRequest.CONTROL_AF_MODE_OFF);request.set(CaptureRequest.LENS_FOCUS_DISTANCE,focus);}
        else if(tapFocus!=null)setIfAvailable(request,CaptureRequest.CONTROL_AF_MODE,CaptureRequest.CONTROL_AF_MODE_AUTO);
        else if(has(af,CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE))setIfAvailable(request,CaptureRequest.CONTROL_AF_MODE,CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
        else if(has(af,CaptureRequest.CONTROL_AF_MODE_AUTO))setIfAvailable(request,CaptureRequest.CONTROL_AF_MODE,CaptureRequest.CONTROL_AF_MODE_AUTO);
        else setIfAvailable(request,CaptureRequest.CONTROL_AF_MODE,CaptureRequest.CONTROL_AF_MODE_OFF);
        setIfAvailable(request,CaptureRequest.CONTROL_AF_REGIONS,tapFocus==null?null:tapFocus.region);
        if(instant5000K){if(fixedWhite==null)fixedWhite=InstantWhiteBalance.create(lens.characteristics);if(!has(lens.characteristics.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES),CaptureRequest.CONTROL_AWB_MODE_OFF)||!lens.requestKeys.contains(CaptureRequest.COLOR_CORRECTION_GAINS)||!lens.requestKeys.contains(CaptureRequest.COLOR_CORRECTION_TRANSFORM))throw new IllegalStateException("此镜头不支持5000K锁定，请在滤镜库关闭");setIfAvailable(request,CaptureRequest.CONTROL_AWB_MODE,CaptureRequest.CONTROL_AWB_MODE_OFF);setIfAvailable(request,CaptureRequest.CONTROL_AWB_LOCK,false);setIfAvailable(request,CaptureRequest.COLOR_CORRECTION_MODE,CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX);request.set(CaptureRequest.COLOR_CORRECTION_GAINS,fixedWhite.gains);request.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM,fixedWhite.transform);}else{setIfAvailable(request,CaptureRequest.COLOR_CORRECTION_MODE,CaptureRequest.COLOR_CORRECTION_MODE_FAST);setIfAvailable(request,CaptureRequest.CONTROL_AWB_MODE,CaptureRequest.CONTROL_AWB_MODE_AUTO);if(Boolean.TRUE.equals(lens.characteristics.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE)))setIfAvailable(request,CaptureRequest.CONTROL_AWB_LOCK,awbLock);}
        if(jpegMode){setIfAvailable(request,CaptureRequest.TONEMAP_MODE,CaptureRequest.TONEMAP_MODE_FAST);setIfAvailable(request,CaptureRequest.CONTROL_ENABLE_ZSL,false);}
        setIfAvailable(request,CaptureRequest.FLASH_MODE,CaptureRequest.FLASH_MODE_OFF);
        int[] shading=lens.characteristics.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES);
        if(has(shading,CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON))setIfAvailable(request,CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE,CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON);
    }
    private final CameraCaptureSession.CaptureCallback previewCallback=new CameraCaptureSession.CaptureCallback(){
        @Override public void onCaptureStarted(CameraCaptureSession s,CaptureRequest req,long timestamp,long frameNumber) {
            if(s==session && tapFocus!=null && req.getTag()==tapFocus &&
                    Objects.equals(req.get(CaptureRequest.CONTROL_AF_TRIGGER),CaptureRequest.CONTROL_AF_TRIGGER_START))
                tapFocus.triggerFrame=frameNumber;
        }
        public void onCaptureCompleted(CameraCaptureSession s,CaptureRequest req,TotalCaptureResult result){
            if(s!=session)return;
            CaptureResult meter=physicalResult(result);
            if(meter==null)meter=result;
            Rect crop=meter.get(CaptureResult.SCALER_CROP_REGION);
            if(crop!=null&&!crop.isEmpty())focusCrop=crop;
            Integer i=meter.get(CaptureResult.SENSOR_SENSITIVITY);Long t=meter.get(CaptureResult.SENSOR_EXPOSURE_TIME);Float f=meter.get(CaptureResult.LENS_FOCUS_DISTANCE);
            if(jpegMode&&SystemClock.elapsedRealtime()-lastExposureAudit>2000){lastExposureAudit=SystemClock.elapsedRealtime();android.util.Log.i("JCamExposure","PREVIEW iso="+i+" exposureNs="+t+" requested5000K="+instant5000K+" awb="+meter.get(CaptureResult.CONTROL_AWB_MODE)+" gains="+meter.get(CaptureResult.COLOR_CORRECTION_GAINS));}
            Integer ae=req.get(CaptureRequest.CONTROL_AE_MODE);
            Integer compensation=req.get(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION);
            boolean exposureMatches=manual || ((ae==null || ae==CaptureRequest.CONTROL_AE_MODE_ON) &&
                    (compensation==null?0:compensation)==ev);
            if(exposureMatches){
                metered=i!=null && i>0 && t!=null && t>0;
                if(i!=null)observedIso=i;
                if(t!=null)observedExposure=t;
            }
            if(f!=null)observedFocus=f;
            if(tapFocus!=null && tapFocus.scanning && req.getTag()==tapFocus && result.getFrameNumber()>=tapFocus.triggerFrame) {
                Integer state=meter.get(CaptureResult.CONTROL_AF_STATE);
                if(state==null)state=result.get(CaptureResult.CONTROL_AF_STATE);
                tapFocus.lastState=state;
                if(Objects.equals(state,CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED))finishTapFocus(true,f);
                else if(Objects.equals(state,CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED))finishTapFocus(false,null);
            }
            if(!exposureMatches)return;
            if (metered && pendingJsrSfShutterAt != 0) {
                long shutterAt = pendingJsrSfShutterAt;
                pendingJsrSfShutterAt = 0;
                worker.removeCallbacks(jsrSfMeteringTimeout);
                captureJsrSfWorker(shutterAt, pendingJsrSfTca, pendingJsrSfArtifact);
            }
            if(SystemClock.elapsedRealtime()-lastUi>250){lastUi=SystemClock.elapsedRealtime();final int outIso=observedIso;final long outTime=observedExposure;final float outFocus=observedFocus;main.post(()->listener.observed(outIso,outTime,outFocus));}
        }
    };
    private void submitPreview() throws CameraAccessException {
        apply(repeating);
        repeating.setTag(tapFocus);
        session.setRepeatingRequest(repeating.build(),previewCallback,worker);
    }
    private void update(){if(!ready||busy||session==null)return;try{submitPreview();}catch(Exception e){status("参数未生效："+e.getMessage(),ready);}}

    void focusAt(Lens selected,float x,float y,float previewAspect,Consumer<Boolean> report) {
        worker.post(()->{
            if(!ready || busy || session==null || selected!=lens || shotAfterFocus!=null) {
                main.post(()->report.accept(false));
                return;
            }
            Rect crop=focusCrop;
            if(crop==null)crop=lens.characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            if(crop==null || crop.isEmpty() || !lens.supportsTapFocus()) {
                Log.i("JCamFocus","Point AF unavailable lens="+lens.id);
                main.post(()->report.accept(false));
                return;
            }
            RectF visible=new RectF(crop);
            float extraWidth=visible.width()-visible.height()*previewAspect;
            if(extraWidth>0)visible.inset(extraWidth/2,0);
            else visible.inset(0,(visible.height()-visible.width()/previewAspect)/2);
            int size=Math.max(1,Math.round(Math.min(visible.width(),visible.height())*.12f));
            int left=Math.max(crop.left,Math.min(crop.right-size,Math.round(visible.left+x*visible.width()-size/2f)));
            int top=Math.max(crop.top,Math.min(crop.bottom-size,Math.round(visible.top+y*visible.height()-size/2f)));
            MeteringRectangle region=new MeteringRectangle(left,top,size,size,MeteringRectangle.METERING_WEIGHT_MAX);
            boolean replaceTap=tapFocus!=null;
            clearTapFocus();
            manualFocus=false;
            tapFocus=new TapFocus(region,report);
            try {
                apply(repeating);
                repeating.setTag(tapFocus);
                CaptureRequest cancel=null;
                if(replaceTap){
                    repeating.set(CaptureRequest.CONTROL_AF_TRIGGER,CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
                    cancel=repeating.build();
                }
                repeating.set(CaptureRequest.CONTROL_AF_TRIGGER,CaptureRequest.CONTROL_AF_TRIGGER_START);
                CaptureRequest start=repeating.build();
                if(cancel==null)session.capture(start,previewCallback,worker);
                else session.captureBurst(Arrays.asList(cancel,start),previewCallback,worker);
                repeating.set(CaptureRequest.CONTROL_AF_TRIGGER,CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
                submitPreview();
                worker.postDelayed(focusTimeout,2000);
                Log.i("JCamFocus","START lens="+lens.id+" region="+region);
            } catch(CameraAccessException|RuntimeException failure) {
                repeating.set(CaptureRequest.CONTROL_AF_TRIGGER,CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
                finishTapFocus(false,null);
                Log.w("JCamFocus","Could not trigger autofocus",failure);
            }
        });
    }

    private void clearTapFocus() {
        worker.removeCallbacks(focusTimeout);
        worker.removeCallbacks(focusReset);
        tapFocus=null;
    }

    private void restorePreviewFocus() {
        clearTapFocus();
        if(!ready || busy || session==null)return;
        try {
            // AUTO-only lenses need an explicit cancel to release the tap lock.
            repeating.setTag(null);
            repeating.set(CaptureRequest.CONTROL_AF_TRIGGER,CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
            session.capture(repeating.build(),previewCallback,worker);
        } catch(CameraAccessException|RuntimeException failure) {
            Log.w("JCamFocus","Could not release autofocus",failure);
        } finally {
            repeating.set(CaptureRequest.CONTROL_AF_TRIGGER,CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
            update();
        }
    }

    private void finishTapFocus(boolean locked,Float distance) {
        TapFocus tap=tapFocus;
        if(tap==null || !tap.scanning)return;
        tap.scanning=false;
        tap.distance=distance;
        worker.removeCallbacks(focusTimeout);
        main.post(()->tap.result.accept(locked));
        Log.i("JCamFocus","RESULT lens="+lens.id+" focused="+locked+" distance="+distance+" state="+tap.lastState+
                " elapsedMs="+(SystemClock.elapsedRealtime()-tap.startedAt));
        if(locked)worker.postDelayed(focusReset,5000);
        else focusReset.run();
        runShotAfterFocus();
    }

    private void runShotAfterFocus() {
        Runnable shot=shotAfterFocus;
        shotAfterFocus=null;
        if(shot!=null)shot.run();
    }

    private void captureAfterFocus(Runnable shot) {
        if(tapFocus==null || !tapFocus.scanning)shot.run();
        else if(shotAfterFocus==null)shotAfterFocus=shot;
    }

    private void lockStillFocus(CaptureRequest.Builder request,float diopters) {
        setIfAvailable(request,CaptureRequest.CONTROL_AF_MODE,CaptureRequest.CONTROL_AF_MODE_OFF);
        setIfAvailable(request,CaptureRequest.CONTROL_AF_REGIONS,null);
        request.set(CaptureRequest.LENS_FOCUS_DISTANCE,diopters);
    }
    void manualExposure(boolean on,int requestedIso,long requestedTime){worker.post(()->{if(lens==null)return;if(manual&&!on)metered=false;manual=on&&lens.manual();Range<Integer> ir=lens.characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);Range<Long> tr=lens.characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);iso=ir==null?requestedIso:ir.clamp(requestedIso);exposure=Math.min(lens.maxShutter(),tr==null?requestedTime:tr.clamp(requestedTime));update();});}
    void setEv(int index){worker.post(()->{if(lens==null)return;Range<Integer> r=lens.characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);int next=r==null?0:r.clamp(index);if(next!=ev)metered=false;ev=next;update();});}
    void setFocus(boolean manual,float diopters){worker.post(()->{if(lens==null)return;clearTapFocus();manualFocus=manual;focus=Math.max(0,Math.min(lens.maxDiopters(),diopters));update();runShotAfterFocus();});}
    void setInstant5000K(boolean on){worker.post(()->{instant5000K=on;awbLock=false;fixedWhite=null;update();android.util.Log.i("JCamWB","5000K="+on);});}
    void lockAwb(boolean locked){worker.post(()->{awbLock=locked;update();});}
    private JsrSfBurst sfBurst;
    private boolean publishingBurst;
    private long latestCaptureTimestamp;
    private boolean canStartExposure(){
        if(!ready||busy||session==null)return false;
        Range<Long> range=lens.characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        if(range!=null && range.getLower()>MAX_SHUTTER_NS){status("该镜头无法达到 1/16 s 快门上限",true);return false;}
        if(lens.manual()&&!manual&&!metered){status("等待自动测光，请再按一次快门",true);return false;}
        return true;
    }
    private int autoIsoFor(long time){
        Range<Integer> range=lens.characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        if(range==null)return observedIso;
        long equivalent=Math.round(observedIso*(observedExposure/(double)time));
        return (int)Math.max(range.getLower(),Math.min(range.getUpper(),equivalent));
    }
    void capture(){worker.post(()->captureAfterFocus(()->{if(canStartExposure())captureOne();}));}

    void captureJsrSf(long shutterAt, boolean tca, boolean artifact) {
        worker.post(() -> captureAfterFocus(() -> captureJsrSfWorker(shutterAt, tca, artifact)));
    }

    private void captureJsrSfWorker(long shutterAt, boolean tca, boolean artifact) {
        if (!ready || busy || session == null || pendingJsrSfShutterAt != 0) return;
        if (!jsrSfAvailable) {
            status("当前镜头的 RAW 不支持 JSR-SF 连拍", true);
            return;
        }
        if (burstWriting) {
            status("正在保存上一组连拍", true);
            return;
        }
        if (!manual && !metered) {
            pendingJsrSfShutterAt = shutterAt;
            pendingJsrSfTca = tca;
            pendingJsrSfArtifact = artifact;
            worker.postDelayed(jsrSfMeteringTimeout, 2000);
            status("JSR-SF 正在测光", false);
            return;
        }
        if (!canStartExposure()) return;
        try {
            long exposureNs = manual ? exposure : Math.min(observedExposure, lens.maxShutter());
            CaptureRequest.Builder request = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            request.addTarget(reader.getSurface());
            apply(request);
            request.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
            request.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureNs);
            if (minBurstFrameDuration > 0) {
                setIfAvailable(request, CaptureRequest.SENSOR_FRAME_DURATION, Math.max(minBurstFrameDuration, exposureNs));
            }
            request.set(CaptureRequest.SENSOR_SENSITIVITY, manual ? iso : autoIsoFor(exposureNs));
            if (lens.maxDiopters() > 0) {
                lockStillFocus(request,manualFocus ? focus : tapFocus!=null && tapFocus.distance!=null ? tapFocus.distance : observedFocus);
            }
            if (Boolean.TRUE.equals(lens.characteristics.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE))) {
                setIfAvailable(request, CaptureRequest.CONTROL_AWB_LOCK, true);
            }
            List<CaptureRequest> requests = new ArrayList<>(JsrSfBurst.FRAME_COUNT);
            for (int i = 0; i < JsrSfBurst.FRAME_COUNT; i++) {
                request.setTag(i);
                requests.add(request.build());
            }
            JsrSfBurst batch = new JsrSfBurst(lens.characteristics, rawOrientation(), shutterAt, latestCaptureTimestamp, tca, artifact);
            sfBurst = batch;
            busy = true;
            batch.submittedAt = SystemClock.elapsedRealtimeNanos();
            session.captureBurst(requests, new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureStarted(CameraCaptureSession s, CaptureRequest req, long timestamp, long frameNumber) {
                    if (s != session) return;
                    latestCaptureTimestamp = Math.max(latestCaptureTimestamp, timestamp);
                    if (sfBurst == batch && batch.firstStartedAt == 0) batch.firstStartedAt = SystemClock.elapsedRealtimeNanos();
                }

                @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest req, TotalCaptureResult result) {
                    if (s != session || sfBurst != batch) return;
                    CaptureResult actual = physicalResult(result);
                    if (actual == null) {
                        failCapture("JSR-SF 缺少物理传感器拍摄结果");
                        return;
                    }
                    try {
                        batch.result((Integer)req.getTag(), actual);
                        finishJsrSfIfReady();
                    } catch (java.io.IOException e) {
                        failCapture("JSR-SF 连拍失败：" + e.getMessage());
                    }
                }

                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest req, CaptureFailure failure) {
                    if (s == session && sfBurst == batch) failCapture("JSR-SF 连拍中断，请重试");
                }

                @Override public void onCaptureBufferLost(CameraCaptureSession s, CaptureRequest req, Surface target, long frameNumber) {
                    if (s == session && sfBurst == batch) failCapture("JSR-SF 缺少 RAW 帧，请重试");
                }

                @Override public void onCaptureSequenceAborted(CameraCaptureSession s, int sequenceId) {
                    if (s == session && sfBurst == batch) failCapture("JSR-SF 连拍已中止");
                }
            }, worker);
            worker.postDelayed(captureTimeout, 20000);
            status("JSR-SF 正在连拍 " + JsrSfBurst.FRAME_COUNT + " 张 RAW", false);
        } catch (Exception e) {
            failCapture("JSR-SF 连拍失败：" + e.getMessage());
        }
    }

    private void finishJsrSfIfReady() {
        JsrSfBurst batch = sfBurst;
        if (batch == null || batch.received != JsrSfBurst.FRAME_COUNT) return;
        sfBurst = null;
        publishingBurst = true;
        burstWriting = true;
        worker.removeCallbacks(captureTimeout);
        int token = generation;
        long capturedAt = SystemClock.elapsedRealtimeNanos();
        status("JSR-SF 正在合成 RAW", false);
        burstWriter.execute(() -> {
            RawStore.Saved last = null;
            String message;
            final boolean equal = batch.equalExposure();
            try {
                if (equal) {
                    last = JsrSfProcessor.merge(context, batch);
                    message = batch.artifact ? "JSR-SF · 去伪影与未去伪影双图已保存" : "JSR-SF · 2× RAW 已保存";
                } else {
                    for (int i = 0; i < JsrSfBurst.FRAME_COUNT; i++) last = RawStore.writeBurstFrame(context, batch, i);
                    message = "实测曝光不一致 · 已保留连拍原片";
                }
            } catch (Exception error) {
                Log.w("JCamJsrSf", "Burst processing", error);
                message = "JSR-SF 融合失败 · 已保留连拍原片";
                if (equal) {
                    try {
                        for (int i = 0; i < JsrSfBurst.FRAME_COUNT; i++) last = RawStore.writeBurstFrame(context, batch, i);
                    } catch (Exception fallback) {
                        Log.w("JCamJsrSf", "Burst source recovery", fallback);
                        message = "JSR-SF 连拍原片保存失败";
                    }
                } else message = "JSR-SF 连拍原片保存失败";
            } finally {
                Arrays.fill(batch.frames, null);
                burstWriting = false;
            }
            try {
                JSONObject metrics = new JSONObject()
                    .put("frames", batch.received).put("equalExposure", equal)
                    .put("tca", batch.tca).put("advancedArtifact", batch.artifact)
                    .put("shutterToRequestMs", (batch.submittedAt - batch.shutterAt) / 1e6)
                    .put("shutterToFirstCaptureCallbackMs", batch.firstStartedAt == 0 ? JSONObject.NULL : (batch.firstStartedAt - batch.shutterAt) / 1e6)
                    .put("firstToLastSensorFrameMs", (batch.timestamps[JsrSfBurst.FRAME_COUNT - 1] - batch.timestamps[0]) / 1e6)
                    .put("shutterToAllRawBuffersMs", (capturedAt - batch.shutterAt) / 1e6)
                    .put("shutterToDngSavedMs", (SystemClock.elapsedRealtimeNanos() - batch.shutterAt) / 1e6);
                Log.i("JCamJsrSf", metrics.toString());
                RawStore.audit(context, "jsr-sf-capture.json", metrics);
            } catch (Exception error) { Log.w("JCamJsrSf", "Capture metrics", error); }
            RawStore.Saved saved = last;
            String finalStatus = message;
            worker.post(() -> {
                if (token != generation) return;
                publishingBurst = false;
                busy = false;
                if (saved != null) main.post(() -> listener.burstSaved(saved.uri));
                status(finalStatus, ready);
                update();
            });
        });
    }

    private CaptureResult physicalResult(TotalCaptureResult result) {
        return lens.id.equals(lens.openId) ? result : result.getPhysicalCameraResults().get(lens.id);
    }

    private int rawOrientation() {
        Integer angle = lens.characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
        int rotated = ((angle == null ? 0 : angle) + deviceDegrees) % 360;
        return rotated == 90 ? 6 : rotated == 180 ? 3 : rotated == 270 ? 8 : 1;
    }
    private void captureOne(){
        if(!ready||busy||session==null)return;busy=true;status("正在采集 RAW",false);worker.postDelayed(captureTimeout,20000);final int token=generation;final long shot=++captureSequence;
        try{
            CaptureRequest.Builder request=device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);request.addTarget(reader.getSurface());apply(request);
            if(tapFocus!=null && tapFocus.distance!=null && lens.maxDiopters()>0)lockStillFocus(request,tapFocus.distance);
            if(jpegMode){Integer angle=lens.characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);setIfAvailable(request,CaptureRequest.JPEG_ORIENTATION,((angle==null?0:angle)+deviceDegrees)%360);setIfAvailable(request,CaptureRequest.JPEG_QUALITY,(byte)97);}
            if(!jpegMode && !manual && lens.manual()){
                long time=Math.min(observedExposure,lens.maxShutter());
                request.set(CaptureRequest.CONTROL_AE_MODE,CaptureRequest.CONTROL_AE_MODE_OFF);
                request.set(CaptureRequest.SENSOR_EXPOSURE_TIME,time);
                request.set(CaptureRequest.SENSOR_SENSITIVITY,autoIsoFor(time));
            }
            session.capture(request.build(),new CameraCaptureSession.CaptureCallback(){
                public void onCaptureStarted(CameraCaptureSession s,CaptureRequest r,long timestamp,long frameNumber){if(s==session)latestCaptureTimestamp=Math.max(latestCaptureTimestamp,timestamp);}
                public void onCaptureCompleted(CameraCaptureSession s,CaptureRequest r,TotalCaptureResult result){if(token!=generation||shot!=captureSequence||!busy)return;pendingResult=physicalResult(result);
                    if(pendingResult==null){failCapture("此镜头未返回匹配的物理传感器信息，请切换其他镜头");return;}tryWrite();}
                public void onCaptureFailed(CameraCaptureSession s,CaptureRequest r,CaptureFailure f){if(token==generation&&shot==captureSequence&&busy)failCapture("拍摄失败，请重试");}
            },worker);
        }catch(Exception e){failCapture("拍摄失败："+e.getMessage());}
    }
    private void tryWrite(){
        if(pendingImage==null||pendingResult==null)return;
        Long expected=pendingResult.get(CaptureResult.SENSOR_TIMESTAMP);
        if(expected==null){failCapture("缺少 RAW 时间戳，未保存");return;}
        if(pendingImage.getTimestamp()<expected){pendingImage.close();pendingImage=null;return;}
        if(pendingImage.getTimestamp()!=expected){failCapture("RAW 与拍摄结果不匹配，未保存");return;}
        Long shutter=pendingResult.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        if(shutter==null||shutter<=0||shutter>MAX_SHUTTER_NS){
            failCapture("镜头未确认 1/16 s 快门上限，本帧未保存");return;
        }
        worker.removeCallbacks(captureTimeout);status("正在保存原始 DNG",false);
        try{
            RawStore.Saved saved=jpegMode?RawStore.writeJpeg(context,pendingImage,pendingResult):RawStore.write(context,pendingImage,lens.characteristics,pendingResult,rawOrientation(),!(cloudMode||instantMode));
            if(instantMode){captureTuning(pendingResult,saved.metadata);saved.metadata.put("lensEquivalent",lens.equivalent);}
            saved.metadata.put("cameraId",lens.id);saved.metadata.put("activePhysicalId",pendingResult.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID));
            saved.metadata.put("actualAwbMode",pendingResult.get(CaptureResult.CONTROL_AWB_MODE)).put("actualWbGains",String.valueOf(pendingResult.get(CaptureResult.COLOR_CORRECTION_GAINS))).put("requested5000K",instant5000K).put("deviceDegrees",deviceDegrees).put("exposureNs",pendingResult.get(CaptureResult.SENSOR_EXPOSURE_TIME)).put("iso",pendingResult.get(CaptureResult.SENSOR_SENSITIVITY));android.util.Log.i("JCamCapture","SAVED "+saved.metadata.toString());RawStore.audit(context,"last-capture.json",saved.metadata);
            main.post(()->listener.saved(saved));clearPending();status(instantMode?"原始 DNG 已保留，一瞬在后台处理":jpegMode?"原图已保存":"已保存原始 DNG",ready);update();
        }catch(Exception e){failCapture("保存失败："+e.getMessage());}
    }
    @SuppressWarnings({"rawtypes","unchecked"}) private static void captureTuning(CaptureResult result,org.json.JSONObject out){
        try{for(CaptureResult.Key<?> key:result.getKeys()){
            String n=key.getName();String field=(n.equals("org.quic.camera2.statsconfigs.AECLuxIndex")||n.equals("com.xiaomi.mivi2.luxIndex"))?"sceneLux":(n.equals("org.quic.camera2.statsconfigs.AWBFrameControlCCT")||n.equals("xiaomi.miawb.outputdata.cct"))?"sceneCct":null;
            if(field==null||out.has(field))continue;Object v=result.get((CaptureResult.Key)key);double number=v instanceof Number?((Number)v).doubleValue():v instanceof float[]&&((float[])v).length>0?((float[])v)[0]:v instanceof int[]&&((int[])v).length>0?((int[])v)[0]:0;
            if(Double.isFinite(number)&&number>0&&(field.equals("sceneLux")?number<1000:number>=1500&&number<=20000))out.put(field,number);
        }}catch(Exception ignored){}
    }
    private void failCapture(String message){
        if(sfBurst!=null){
            sfBurst=null;
            try { session.abortCaptures(); } catch (CameraAccessException | RuntimeException ignored) {}
        }
        worker.removeCallbacks(captureTimeout);clearPending();status(message,ready);update();
    }
    private void clearPending(){if(pendingImage!=null)pendingImage.close();pendingImage=null;pendingResult=null;busy=false;}
    void close(){worker.post(this::closeWorker);}
    private void closeWorker(){
        generation++;ready=false;jsrSfAvailable=false;sfBurst=null;publishingBurst=false;latestCaptureTimestamp=0;
        clearTapFocus();shotAfterFocus=null;focusCrop=null;
        pendingJsrSfShutterAt=0;minBurstFrameDuration=0;worker.removeCallbacks(jsrSfMeteringTimeout);
        worker.removeCallbacks(captureTimeout);clearPending();repeating=null;
        if(session!=null){session.close();session=null;}if(device!=null){device.close();device=null;}releaseStreams();
    }
    private void releaseStreams(){
        if(reader!=null){reader.close();reader=null;}
        if(previewSurface!=null){previewSurface.release();previewSurface=null;}
    }
    void destroy(){worker.post(()->{closeWorker();burstWriter.shutdown();thread.quitSafely();});}
}
