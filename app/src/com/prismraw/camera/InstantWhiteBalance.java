package com.prismraw.camera;

import android.hardware.camera2.*;
import android.hardware.camera2.params.*;
import android.util.Rational;

/** 5000 K in calibrated sensor coordinates, shared by preview and still requests. */
final class InstantWhiteBalance {
 final RggbChannelVector gains;final ColorSpaceTransform transform;
 private InstantWhiteBalance(RggbChannelVector g,ColorSpaceTransform t){gains=g;transform=t;}
 private static double[][] matrix(ColorSpaceTransform t){double[][]m=new double[3][3];for(int r=0;r<3;r++)for(int c=0;c<3;c++)m[r][c]=t.getElement(c,r).doubleValue();return m;}
 static InstantWhiteBalance create(CameraCharacteristics c){ColorSpaceTransform first=c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1),second=c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2);Integer one=c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1);Byte two=c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2);if(first==null||one==null)throw new IllegalStateException("镜头缺少5000K标定");double a=DngColor.temp(one),b=second==null||two==null?a:DngColor.temp(two.intValue());if(second==null)second=first;
  ColorSpaceTransform cal1=c.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1),cal2=c.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2);double[][]identity={{1,0,0},{0,1,0},{0,0,1}};double w=DngColor.weight(5000,a,b);double[][]cal=DngColor.mix(cal1==null?identity:matrix(cal1),cal2==null?(cal1==null?identity:matrix(cal1)):matrix(cal2),w);double[][]xyzToSensor=DngColor.product(cal,DngColor.mix(matrix(first),matrix(second),w));double[]white=DngColor.white(5000,0),neutral=ColorMath.multiply(xyzToSensor,white);double max=0;for(double v:neutral){if(!(v>0&&Double.isFinite(v)))throw new IllegalStateException("5000K标定无效");max=Math.max(max,v);}double[]g=new double[3];for(int i=0;i<3;i++)g[i]=max/neutral[i];
  double[][]ccm=DngColor.product(ColorMath.inverse(ColorMath.SRGB_TO_XYZ),DngColor.product(DngColor.adaptation(white,ColorMath.D65),DngColor.product(ColorMath.inverse(xyzToSensor),DngColor.diagonal(new double[]{1/g[0],1/g[1],1/g[2]}))));Rational[]values=new Rational[9];for(int r=0;r<3;r++){double sum=ccm[r][0]+ccm[r][1]+ccm[r][2];if(!(sum>.00001))throw new IllegalStateException("5000K色彩矩阵无效");for(int col=0;col<3;col++)values[r*3+col]=new Rational((int)Math.round(ccm[r][col]/sum*1000000),1000000);}
  return new InstantWhiteBalance(new RggbChannelVector((float)g[0],(float)g[1],(float)g[1],(float)g[2]),new ColorSpaceTransform(values));
 }
}
