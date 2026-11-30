package com.prismraw.camera;

import org.json.JSONException;

final class RawDecoder {
    static final int AMAZE=1, REFERENCE=2, ENHANCED=3, FAST=4;
    static final String[] IDS={"legacy-linear","amaze-rtprocess-v1","gharbi-grbg-v1","lcnn-jdd-164000-v1","lidn-basic-global-proxy-v1"};
    static final String[] LABELS={"线性插值","AMaZE","BayerNet","LCNN-JDD","LIDN-basic"};
    static int parse(String id,int version)throws JSONException {
        if(version==5){
            if(id.equals("old337-435981-gharbi-v1"))return REFERENCE;
            if(id.equals("gharbi-grbg-v1"))return AMAZE;
        }
        for(int i=0;i<IDS.length;i++)if(IDS[i].equals(id))return i;
        throw new JSONException("未知 RAW 解码配方");
    }
    static int step(int w,int h,int method){return Math.max(1,(Math.max(w,h)+1023)/1024);}
}
