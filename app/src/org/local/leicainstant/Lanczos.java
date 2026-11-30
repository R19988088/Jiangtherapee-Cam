package org.local.leicainstant;
import android.graphics.Bitmap;

/** RGB Lanczos-3, matching Pillow's 22-bit separable 8-bit resampling semantics.
 * Algorithm reference: Pillow 12.2.0 src/libImaging/Resample.c (HPND license).
 * Bounds, normalized coefficients, rounding and per-pass clipping are preserved.
 */
final class Lanczos {
    static double sinc(double x){if(x==0)return 1;double p=x*Math.PI;return Math.sin(p)/p;}
    static double filter(double x){return x>=-3&&x<3?sinc(x)*sinc(x/3):0;}
    static int clip(int x){return Math.max(0,Math.min(255,x>>22));}
    static final class Coeffs {
        int[] start;int[][] weight;
        Coeffs(int input,int output){
            start=new int[output];weight=new int[output][];
            double scale=(double)((float)input)/output,fs=Math.max(1,scale),support=3*fs;
            for(int i=0;i<output;i++){
                double center=(i+.5)*scale;int lo=Math.max(0,(int)(center-support+.5));
                int hi=Math.min(input,(int)(center+support+.5));start[i]=lo;
                double[] values=new double[hi-lo];double sum=0;
                for(int k=0;k<values.length;k++){values[k]=filter((k+lo-center+.5)/fs);sum+=values[k];}
                weight[i]=new int[values.length];
                for(int k=0;k<values.length;k++){
                    double v=sum==0?values[k]:values[k]/sum;
                    weight[i][k]=(int)(v*(1<<22)+(v<0?-.5:.5));
                }
            }
        }
    }
    static Bitmap resize(Bitmap image,int w,int h){
        int iw=image.getWidth(),ih=image.getHeight();if(iw==w&&ih==h)return image;
        int[] input=new int[iw*ih];image.getPixels(input,0,iw,0,0,iw,ih);
        int[] horizontal;
        if(iw==w)horizontal=input;
        else{
            Coeffs c=new Coeffs(iw,w);horizontal=new int[w*ih];
            for(int y=0;y<ih;y++)for(int x=0;x<w;x++){
                int rs=1<<21,gs=1<<21,bs=1<<21;int[] k=c.weight[x];int offset=y*iw+c.start[x];
                for(int j=0;j<k.length;j++){int p=input[offset+j],v=k[j];rs+=((p>>16)&255)*v;gs+=((p>>8)&255)*v;bs+=(p&255)*v;}
                horizontal[y*w+x]=0xff000000|(clip(rs)<<16)|(clip(gs)<<8)|clip(bs);
            }
        }
        int[] result;
        if(ih==h)result=horizontal;
        else{
            Coeffs c=new Coeffs(ih,h);result=new int[w*h];
            for(int y=0;y<h;y++)for(int x=0;x<w;x++){
                int rs=1<<21,gs=1<<21,bs=1<<21;int[] k=c.weight[y];int offset=c.start[y]*w+x;
                for(int j=0;j<k.length;j++){int p=horizontal[offset+j*w],v=k[j];rs+=((p>>16)&255)*v;gs+=((p>>8)&255)*v;bs+=(p&255)*v;}
                result[y*w+x]=0xff000000|(clip(rs)<<16)|(clip(gs)<<8)|clip(bs);
            }
        }
        return Bitmap.createBitmap(result,w,h,Bitmap.Config.ARGB_8888);
    }
}
