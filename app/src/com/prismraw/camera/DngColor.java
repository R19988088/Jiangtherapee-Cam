package com.prismraw.camera;
import org.json.*;
/** DNG dual-illuminant matrix path. Robertson CCT; no OEM JPEG colors enter it. */
final class DngColor {
 static final double[] PCS_D50=ColorMath.D50; // DNG SDK xy=(.3457,.3585), not rounded ICC header XYZ.
 static double[][] matrix(JSONArray a)throws JSONException{double[][]m=new double[3][3];for(int i=0;i<9;i++)m[i/3][i%3]=a.getDouble(i);return m;}
 static double[][] product(double[][]a,double[][]b){double[][]c=new double[3][3];for(int i=0;i<3;i++)for(int j=0;j<3;j++)for(int k=0;k<3;k++)c[i][j]+=a[i][k]*b[k][j];return c;}
 static double[] flat(double[][]m){double[]v=new double[9];for(int i=0;i<9;i++)v[i]=m[i/3][i%3];return v;}
 static double[][] diagonal(double[]v){return new double[][]{{v[0],0,0},{0,v[1],0},{0,0,v[2]}};}
 static double[][] adaptation(double[]src,double[]dst){double[][]m=new double[3][3];for(int c=0;c<3;c++){double[]v=new double[3];v[c]=1;double[]o=ColorMath.adapt(v,src,dst);for(int r=0;r<3;r++)m[r][c]=o[r];}return m;}
 static double[] toSrgb(){return flat(product(ColorMath.inverse(ColorMath.SRGB_TO_XYZ),product(adaptation(ColorMath.D50,ColorMath.D65),ColorMath.PROPHOTO_TO_XYZ)));}
 static double[] cameraToSrgb(JSONObject meta, EditRecipe recipe)throws Exception {
  double[] left=toSrgb(),right=cameraToProphoto(meta,recipe),out=new double[9];
  for(int y=0;y<3;y++)for(int x=0;x<3;x++)for(int k=0;k<3;k++)out[3*y+x]+=left[3*y+k]*right[3*k+x];
  return out;
 }
 static double temp(int i){switch(i){case 17:case 3:return 2856;case 21:return 6504;case 23:return 5003;case 20:return 5503;case 22:return 7504;case 1:case 4:return 5500;default:throw new IllegalArgumentException("不支持的 DNG 标定光源 "+i);}}
 static double[][] mix(double[][]a,double[][]b,double w){double[][]m=new double[3][3];for(int i=0;i<3;i++)for(int j=0;j<3;j++)m[i][j]=a[i][j]*w+b[i][j]*(1-w);return m;}
 static double weight(double t,double a,double b){return a==b?1:Math.max(0,Math.min(1,(1/t-1/b)/(1/a-1/b)));}
 static boolean empty(double[][] m){for(double[] row:m)for(double v:row)if(v!=0)return false;return true;}
 static double[][] calibration(JSONObject p)throws Exception{
  double[][] m=matrix(p.getJSONArray("calibration"));
  return empty(m)?diagonal(new double[]{1,1,1}):m;
 }
 static double[] cameraToProphoto(JSONObject meta,EditRecipe recipe)throws Exception{
  JSONArray ps=meta.getJSONArray("profiles");JSONObject p1=ps.getJSONObject(0),p2=ps.getJSONObject(1);if(empty(matrix(p1.getJSONArray("color"))))p1=p2;
  if(empty(matrix(p2.getJSONArray("color")))||p2.getInt("illuminant")==0)p2=p1;
  double a=temp(p1.getInt("illuminant")),b=temp(p2.getInt("illuminant"));
  double[][] cm1=matrix(p1.getJSONArray("color")),cm2=matrix(p2.getJSONArray("color")),cc1=calibration(p1),cc2=calibration(p2);
  double[]neutral=new double[3],analog=new double[3];for(int i=0;i<3;i++){neutral[i]=meta.getJSONArray("neutral").getDouble(i);analog[i]=meta.getJSONArray("analog").getDouble(i);if(!(neutral[i]>0&&analog[i]>0))throw new IllegalArgumentException("无有效 DNG 中性点");}
  double t=5000;double[][]ab=diagonal(analog);for(int i=0;i<40;i++){double w=weight(t,a,b);double[][]xyzToCamera=product(ab,product(mix(cc1,cc2,w),mix(cm1,cm2,w)));double[]xyz=ColorMath.multiply(ColorMath.inverse(xyzToCamera),neutral);double next=temperature(xyz);if(Math.abs(next-t)<.001){t=next;break;}t=(t+next)/2;}
  if(!recipe.asShotWhiteBalance)t=recipe.temperatureK;double w=weight(t,a,b);double[][]cc=mix(cc1,cc2,w),cm=mix(cm1,cm2,w);double[][]individualToReference=ColorMath.inverse(product(ab,cc));
  if(!recipe.asShotWhiteBalance)neutral=ColorMath.multiply(product(ab,product(cc,cm)),white(t,recipe.tint));
  double[]ref=ColorMath.multiply(individualToReference,neutral);double green=neutral[1];double[]gain=new double[3];for(int i=0;i<3;i++){if(!(ref[i]>0))throw new IllegalArgumentException("无效白平衡");gain[i]=green/ref[i];}
  double[][] f1=matrix(p1.getJSONArray("forward")),f2=matrix(p2.getJSONArray("forward"));
  if(empty(f1)||empty(f2)){
   double[][] cameraToXyz=ColorMath.inverse(product(ab,product(cc,cm)));
   double[] wp=ColorMath.multiply(cameraToXyz,neutral);
   if(!(wp[0]>0&&wp[1]>0&&wp[2]>0))throw new IllegalArgumentException("无有效 DNG 白点");
   double luminance=wp[1];for(int i=0;i<3;i++)wp[i]/=luminance;
   double[][] adapted=product(adaptation(wp,ColorMath.D50),cameraToXyz);
   for(double[] row:adapted)for(int i=0;i<3;i++)row[i]*=green/luminance;
   return flat(product(ColorMath.XYZ_TO_PROPHOTO,adapted));
  }
  double[][]fm=mix(f1,f2,w);
  // ForwardMatrix must map unit camera neutral to PCS D50. Normalize vendor rational rounding.
  for(int i=0;i<3;i++){double sum=fm[i][0]+fm[i][1]+fm[i][2];if(!(sum>.01))throw new IllegalArgumentException("缺少有效 ForwardMatrix");for(int j=0;j<3;j++)fm[i][j]*=PCS_D50[i]/sum;}
  double[][]toXYZ=product(fm,product(diagonal(gain),individualToReference));
  return flat(product(ColorMath.XYZ_TO_PROPHOTO,product(adaptation(PCS_D50,ColorMath.D50),toXYZ)));
 }
 // Robertson (1968) isotherm data; numerical table, independently implemented interpolation.
 static final double[][]R={{0,.18006,.26352,-.24341},{10,.18066,.26589,-.25479},{20,.18133,.26846,-.26876},{30,.18208,.27119,-.28539},{40,.18293,.27407,-.30470},{50,.18388,.27709,-.32675},{60,.18494,.28021,-.35156},{70,.18611,.28342,-.37915},{80,.18740,.28668,-.40955},{90,.18880,.28997,-.44278},{100,.19032,.29326,-.47888},{125,.19462,.30141,-.58204},{150,.19962,.30921,-.70471},{175,.20525,.31647,-.84901},{200,.21142,.32312,-1.0182},{225,.21807,.32909,-1.2168},{250,.22511,.33439,-1.4512},{275,.23247,.33904,-1.7298},{300,.24010,.34308,-2.0637},{325,.24792,.34655,-2.4681},{350,.25591,.34951,-2.9641},{375,.264,.352,-3.5814},{400,.27218,.35407,-4.3633},{425,.28039,.35577,-5.3762},{450,.28863,.35714,-6.7262},{475,.29685,.35823,-8.5955},{500,.30505,.35907,-11.324},{525,.31320,.35968,-15.628},{550,.32129,.36011,-23.325},{575,.32931,.36038,-40.770},{600,.33724,.36051,-116.45}};
 static double temperature(double[]xyz){double den=xyz[0]+15*xyz[1]+3*xyz[2],u=4*xyz[0]/den,v=6*xyz[1]/den,prev=0;for(int i=0;i<R.length;i++){double[]r=R[i];double d=((v-r[2])-r[3]*(u-r[1]))/Math.sqrt(1+r[3]*r[3]);if(i>0&&(d<=0||i==R.length-1)){double f=prev/(prev-d);return 1e6/(R[i-1][0]*(1-f)+r[0]*f);}prev=d;}throw new IllegalArgumentException("无效色温");}
 static double[]white(double kelvin,double tint){double m=1e6/kelvin;for(int i=1;i<R.length;i++)if(m<=R[i][0]){double f=(m-R[i-1][0])/(R[i][0]-R[i-1][0]);double u=R[i-1][1]*(1-f)+R[i][1]*f,v=R[i-1][2]*(1-f)+R[i][2]*f;double slope=R[i-1][3]*(1-f)+R[i][3]*f,du=1/Math.sqrt(1+slope*slope),dv=slope*du;u+=du*tint*1e-4;v+=dv*tint*1e-4;double den=2*u-8*v+4;return ColorMath.xyWhite(3*u/den,2*v/den);}throw new IllegalArgumentException("色温范围");}
}
