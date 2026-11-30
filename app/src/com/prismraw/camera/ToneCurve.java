package com.prismraw.camera;

import org.json.JSONArray;
import org.json.JSONException;

/** Seven scene exposure anchors, two stops apart, relative to 18% gray. */
final class ToneCurve {
    static final int COUNT=7;
    private final double[] offset=new double[COUNT];
    static double input(int i){return 2*i-6;}
    double offset(int i){return offset[i];}
    double min(int i){return i==0?-2:Math.max(-2,offset[i-1]-1.95);}
    double max(int i){return i==COUNT-1?2:Math.min(2,offset[i+1]+1.95);}
    void set(int i,double value){offset[i]=Math.max(min(i),Math.min(max(i),value));}
    void reset(){java.util.Arrays.fill(offset,0);}
    boolean active(){for(double v:offset)if(v!=0)return true;return false;}
    JSONArray json()throws JSONException{JSONArray a=new JSONArray();for(double v:offset)a.put(v);return a;}
    void read(JSONArray a)throws JSONException{
        if(a.length()!=COUNT)throw new JSONException("曲线节点数量错误");
        for(int i=0;i<COUNT;i++){
            double v=a.getDouble(i);
            if(!Double.isFinite(v)||Math.abs(v)>2||(i>0&&2+v-offset[i-1]<.049999))throw new JSONException("曲线节点顺序错误");
            offset[i]=v;
        }
    }
    // Cubic Hermite interpolation in log exposure. Harmonic mean slopes keep the output ordered.
    float[] coefficients(){
        float[] c=new float[24];double[] d=new double[6],m=new double[7];
        for(int i=0;i<6;i++)d[i]=2+offset[i+1]-offset[i];
        m[0]=Math.min(2,2*d[0]);m[6]=Math.min(2,2*d[5]);
        for(int i=1;i<6;i++)m[i]=2*d[i-1]*d[i]/(d[i-1]+d[i]);
        for(int i=0;i<6;i++){
            c[4*i]=(float)offset[i];c[4*i+1]=(float)(m[i]-2);
            c[4*i+2]=(float)(3*d[i]-2*m[i]-m[i+1]);c[4*i+3]=(float)(m[i]+m[i+1]-2*d[i]);
        }
        return c;
    }
    static double delta(double ev,float[] c){
        double pos=Math.max(0,Math.min(6,(ev+6)*.5));int i=Math.min(5,(int)pos);
        double t=pos-i;int k=4*i;
        return c[k]+t*(c[k+1]+t*(c[k+2]+t*c[k+3]));
    }
}