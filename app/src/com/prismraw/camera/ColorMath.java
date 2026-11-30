package com.prismraw.camera;

/** Pure reference math. Linear ProPhoto coordinates, D50, unbounded signed doubles.
 * Not a RAW decoder, ICC engine, gamut mapper, or display calibration. */
public final class ColorMath {
    private ColorMath() {}
    public static final double[] D50 = xyWhite(.3457, .3585);
    public static final double[] D65 = xyWhite(.3127, .3290);
    public static final double[][] PROPHOTO_TO_XYZ = primaryMatrix(
        new double[][]{{.7347,.2653},{.1596,.8404},{.0366,.0001}}, D50);
    public static final double[][] XYZ_TO_PROPHOTO = inverse(PROPHOTO_TO_XYZ);
    public static final double[][] SRGB_TO_XYZ = primaryMatrix(
        new double[][]{{.64,.33},{.30,.60},{.15,.06}}, D65);
    private static final double[][] BRADFORD = {{.8951,.2664,-.1614},{-.7502,1.7135,.0367},{.0389,-.0685,1.0296}};
    public static double[] xyWhite(double x,double y) { return new double[]{x/y,1,(1-x-y)/y}; }
    public static double[] multiply(double[][] m,double[] v) {
        if(v.length!=3) throw new IllegalArgumentException("three components required");
        double[] o=new double[3];
        for(int i=0;i<3;i++) { for(int j=0;j<3;j++) o[i]+=m[i][j]*finite(v[j]); finite(o[i]); }
        return o;
    }
    public static double[][] inverse(double[][] m) {
        double a=m[0][0],b=m[0][1],c=m[0][2],d=m[1][0],e=m[1][1],f=m[1][2],g=m[2][0],h=m[2][1],i=m[2][2];
        double det=a*(e*i-f*h)-b*(d*i-f*g)+c*(d*h-e*g);
        if(!Double.isFinite(det)||Math.abs(det)<1e-15) throw new IllegalArgumentException("singular matrix");
        return new double[][]{{(e*i-f*h)/det,(c*h-b*i)/det,(b*f-c*e)/det},{(f*g-d*i)/det,(a*i-c*g)/det,(c*d-a*f)/det},{(d*h-e*g)/det,(b*g-a*h)/det,(a*e-b*d)/det}};
    }
    private static double[][] primaryMatrix(double[][] p,double[] w) {
        double[][] m=new double[3][3];
        for(int j=0;j<3;j++){double[] c=xyWhite(p[j][0],p[j][1]);for(int i=0;i<3;i++)m[i][j]=c[i];}
        double[] s=multiply(inverse(m),w);
        for(int i=0;i<3;i++)for(int j=0;j<3;j++)m[i][j]*=s[j];
        return m;
    }
    public static double[] adapt(double[] xyz,double[] srcWhite,double[] dstWhite) {
        double[] src=multiply(BRADFORD,srcWhite),dst=multiply(BRADFORD,dstWhite),cone=multiply(BRADFORD,xyz);
        for(int i=0;i<3;i++){if(src[i]<=0||dst[i]<=0)throw new IllegalArgumentException("invalid reference white");cone[i]*=dst[i]/src[i];}
        return multiply(inverse(BRADFORD),cone);
    }
    public static double[] srgbEncodedToLinearProPhoto(double[] v) {
        double[] lin=new double[3];for(int i=0;i<3;i++){double c=unit(v[i]);lin[i]=c<=.04045?c/12.92:Math.pow((c+.055)/1.055,2.4);}
        return multiply(XYZ_TO_PROPHOTO,adapt(multiply(SRGB_TO_XYZ,lin),D65,D50));
    }
    public static double[] expose(double[] v,double stops) {
        double gain=Math.pow(2,finite(stops));finite(gain);
        double[] out=v.clone();for(int i=0;i<out.length;i++)out[i]=finite(finite(out[i])*gain);return out;
    }
    /** Bounded export curve. Mapping/clipping must be explicit upstream, never implicit here. */
    public static double encodeProPhoto(double linear) { double c=unit(linear);return c<1.0/512?16*c:Math.pow(c,1/1.8); }
    public static double decodeProPhoto(double encoded) { double c=unit(encoded);return c<1.0/32?c/16:Math.pow(c,1.8); }
    private static double unit(double v) { finite(v);if(v<0||v>1)throw new IllegalArgumentException("output mapping required for value outside [0,1]");return v; }
    private static double finite(double v) { if(!Double.isFinite(v))throw new IllegalArgumentException("non-finite color");return v; }
}
