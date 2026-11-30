package com.prismraw.camera;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.*;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Build;
import android.util.Size;
import android.util.SizeF;
import java.util.*;
import org.json.*;

/** Camera2 routes and bounded stream combinations for rear Bayer capture. */
final class CameraCatalog {
    static final class Stream {
        final int format;
        final Size raw, preview;
        Stream(int format,Size raw,Size preview){this.format=format;this.raw=raw;this.preview=preview;}
    }

    private static long pixels(Size s){return (long)s.getWidth()*s.getHeight();}
    private static long rank(Size s,Size array,Rect active){
        long n=pixels(s);
        boolean sensor=s.equals(array)||(active!=null&&s.getWidth()==active.width()&&s.getHeight()==active.height());
        long score=ColorDng.supports(s.getWidth(),s.getHeight())?100000000L+n:n<=16000000L?50000000L+n:-n;
        return sensor?score+300000000L:score;
    }
    static List<Size> rawChoices(Size[] normal,Size[] high,Size array,Rect active,int format){
        Set<Size> unique=new LinkedHashSet<>();
        for(Size[] group:new Size[][]{normal,high})if(group!=null)for(Size s:group){
            if(s==null||s.getWidth()<32||s.getHeight()<32||s.getWidth()>12000||s.getHeight()>12000||pixels(s)>32000000L)continue;
            if(format==ImageFormat.RAW10&&(s.getWidth()%4!=0||s.getHeight()%2!=0))continue;
            unique.add(s);
        }
        List<Size> ranked=new ArrayList<>(unique);
        ranked.sort(Comparator.comparingLong((Size s)->rank(s,array,active)).reversed());
        // Prefer the calibrated sensor geometry. Keep regular-stream and smaller fallbacks.
        LinkedHashSet<Size> choices=new LinkedHashSet<>();
        if(!ranked.isEmpty()){
            choices.add(ranked.get(0));
            if(normal!=null)for(Size s:ranked)if(Arrays.asList(normal).contains(s)){choices.add(s);break;}
            choices.add(Collections.min(ranked,Comparator.comparingLong(CameraCatalog::pixels)));
        }
        return new ArrayList<>(choices);
    }
    static List<Size> previewChoices(Size[] offered,Size raw){
        LinkedHashSet<Size> choices=new LinkedHashSet<>();
        double aspect=(double)raw.getWidth()/raw.getHeight();
        for(int target:new int[]{1920,1440,960,640}){
            double best=Double.MAX_VALUE;Size chosen=null;
            for(Size s:offered){
                if(s==null||s.getWidth()<1||s.getHeight()<1)continue;
                if(target!=1440 && s.getWidth()>target)continue;
                double score=Math.abs(Math.log(((double)s.getWidth()/s.getHeight())/aspect))*5
                    +Math.abs(Math.log((double)s.getWidth()/target));
                if(s.getWidth()>1920||s.getHeight()>1440)score+=10;
                if(score<best){best=score;chosen=s;}
            }
            if(chosen!=null)choices.add(chosen);
        }
        return new ArrayList<>(choices);
    }
    private static Size[] sizes(StreamConfigurationMap map,int format,boolean high){
        try{return high?map.getHighResolutionOutputSizes(format):map.getOutputSizes(format);}
        catch(RuntimeException unavailable){return null;}
    }
    static float equivalent(CameraCharacteristics c,float focal){
        SizeF size=c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        return size==null||size.getWidth()<=0||size.getHeight()<=0||focal<=0?0:
                (float)(43.2666*focal/Math.hypot(size.getWidth(),size.getHeight()));
    }
    static boolean has(int[] values,int value){if(values!=null)for(int v:values)if(v==value)return true;return false;}
    static boolean houji(){return "xiaomi".equalsIgnoreCase(Build.MANUFACTURER)&&"houji".equals(Build.DEVICE);}
    private static void add(CameraManager manager,String id,String parent,Integer parentFacing,Map<String,CameraEngine.Lens> lenses,JSONArray record){
        try{
            CameraCharacteristics c=manager.getCameraCharacteristics(id);
            Integer facing=c.get(CameraCharacteristics.LENS_FACING);
            if(facing==null)facing=parentFacing;
            if(facing==null||facing!=CameraCharacteristics.LENS_FACING_BACK)return;
            Integer cfa=c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT);
            if(cfa==null||cfa<0||cfa>3)return;
            StreamConfigurationMap map=c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if(map==null)return;
            Size[] previews=map.getOutputSizes(SurfaceTexture.class);
            if(previews==null||previews.length==0)return;
            Size array=c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
            Rect active=c.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE);
            boolean standard=has(c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW);
            List<Stream> streams=new ArrayList<>();
            for(int format:new int[]{ImageFormat.RAW_SENSOR,ImageFormat.RAW10}){
                if(format==ImageFormat.RAW_SENSOR&&!standard)continue;
                if(format==ImageFormat.RAW10){
                    Integer white=c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL);
                    if(white==null||white<=0||white>1023||c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)==null
                        ||c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)==null||c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1)==null)continue;
                }
                for(Size raw:rawChoices(sizes(map,format,false),sizes(map,format,true),array,active,format))
                    for(Size preview:previewChoices(previews,raw))streams.add(new Stream(format,raw,preview));
            }
            if(streams.isEmpty())return;
            float[] f=c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            CameraEngine.Lens lens=new CameraEngine.Lens(id,parent,c,id.equals(parent)?c:manager.getCameraCharacteristics(parent),streams,f==null||f.length==0?0:f[0]);
            CameraEngine.Lens previous=lenses.get(id);
            if(previous==null)lenses.put(id,lens);
            else {
                while(!previous.openId.equals(parent)&&previous.alternative!=null)previous=previous.alternative;
                if(previous.openId.equals(parent))return;
                previous.alternative=lens;
            }
            Stream first=streams.get(0);
            record.put(new JSONObject().put("id",id).put("openId",parent).put("route",id.equals(parent)?"direct":"physical")
                .put("size",first.raw.toString()).put("format",first.format).put("combinations",streams.size())
                .put("cfa",cfa).put("equivalentMm",lens.equivalent).put("manual",lens.manual()));
        }catch(CameraAccessException|RuntimeException|JSONException e){
            android.util.Log.w("JCam","Camera2 metadata unavailable: "+parent+" / "+id,e);
        }
    }
    static ArrayList<CameraEngine.Lens> discover(CameraManager m,JSONArray record)throws CameraAccessException{
        String[] ids=m.getCameraIdList();Map<String,CameraEngine.Lens> lenses=new LinkedHashMap<>();
        for(String id:ids)add(m,id,id,null,lenses,record);
        if(houji())for(String id:new String[]{"2","3","4"})add(m,id,id,null,lenses,record);
        for(String parent:ids)try{
            CameraCharacteristics c=m.getCameraCharacteristics(parent);
            if(has(c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA))
                for(String physical:new TreeSet<>(c.getPhysicalCameraIds()))
                    add(m,physical,parent,c.get(CameraCharacteristics.LENS_FACING),lenses,record);
        }catch(CameraAccessException|RuntimeException ignored){}
        ArrayList<CameraEngine.Lens> out=new ArrayList<>(lenses.values());
        out.sort(Comparator.comparingDouble(l->l.equivalent>0?l.equivalent:1000+l.focal));
        return out;
    }
    static int main(List<CameraEngine.Lens> lenses){
        int best=0;double nearest=Double.MAX_VALUE;
        for(int i=0;i<lenses.size();i++){
            CameraEngine.Lens l=lenses.get(i);
            if(houji()&&"2".equals(l.id))return i;
            double score=l.equivalent>0?Math.abs(Math.log(l.equivalent/26.0)):100;
            if(score<nearest){nearest=score;best=i;}
        }
        return best;
    }
}
