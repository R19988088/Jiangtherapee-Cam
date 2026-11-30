package com.prismraw.camera;
/** Explicit coordinate adapters for the pinned engine's rounded ProPhoto matrices.
 * No transfer functions or gamut clipping here. Engine inputs/outputs are linear. */
public final class SpectralColor {
 private static double[][] mul(double[][]a,double[][]b){double[][]o=new double[3][3];for(int y=0;y<3;y++)for(int x=0;x<3;x++)for(int k=0;k<3;k++)o[y][x]+=a[y][k]*b[k][x];return o;}
 private static final double[][] CAT02={{.7328,.4296,-.1624},{-.7036,1.6975,.0061},{.003,.0136,.9834}};
 private static double[][] cat(double[]a,double[]b){double[]s=ColorMath.multiply(CAT02,a),t=ColorMath.multiply(CAT02,b);double[][]d=new double[3][3];for(int i=0;i<3;i++)d[i][i]=t[i]/s[i];return mul(ColorMath.inverse(CAT02),mul(d,CAT02));}
 // Exact constants from pinned runtime/stages/filming.cpp and model/color_output.cpp.
 private static final double[][] ENGINE_RGB_TO_XYZ_D55={{.7815775876144749,.12427353211547089,.05084064074531416},{.28106991658512925,.7111246050020191,.0078043503519031375},{.0008785229438793953,.0012166783269637077,.9190442562432091}};
 private static final double[][] ENGINE_XYZ_D50_TO_RGB={{1.3460511557389605,-.25549887834774693,-.05112002291427066},{-.5445537190485934,1.5081028885618692,.020497944497017227},{-1.0509873740792862e-6,6.8692002868351891e-8,1.2122747140648567}};
 public static final double[][] TO_ENGINE=mul(ColorMath.inverse(ENGINE_RGB_TO_XYZ_D55),mul(cat(ColorMath.D50,ColorMath.xyWhite(.33243,.34744)),ColorMath.PROPHOTO_TO_XYZ));
 public static final double[][] FROM_ENGINE=mul(ColorMath.XYZ_TO_PROPHOTO,ColorMath.inverse(ENGINE_XYZ_D50_TO_RGB));
 private static double[][] matrix(double[]v){double[][]m=new double[3][3];for(int i=0;i<9;i++)m[i/3][i%3]=v[i];return m;}
 private static double[] flat(double[][]m){double[]v=new double[9];for(int i=0;i<9;i++)v[i]=m[i/3][i%3];return v;}
 static double[] cameraInput(double[]cameraToProphoto){return flat(mul(TO_ENGINE,matrix(cameraToProphoto)));}
 static double[] outputToSrgb(double[]prophotoToSrgb){return flat(mul(matrix(prophotoToSrgb),FROM_ENGINE));}
}
