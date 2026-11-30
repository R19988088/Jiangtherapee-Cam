package com.prismraw.camera;
import android.content.Context;import android.graphics.*;import android.util.Half;import android.widget.ImageView;import java.nio.*;import org.json.*;
/** Data textures bypass Android color conversion. Only final encoded sRGB reaches Canvas.
 * FP16 preview storage; full-resolution export stays FP32. API 33+; CPU fallback exists. */
final class FilmPreview extends ImageView {
 private boolean spectral;
 void setSpectral(boolean value){spectral=value;invalidate();}
 private RuntimeShader shader;private final Paint paint=new Paint();private Bitmap linear,lut;private JSONObject metadata;private double[]lastMatrix;private boolean lastAsShot;private double lastTemperature,lastTint;int updates;
 FilmPreview(Context c){super(c);setScaleType(ScaleType.FIT_CENTER);}
 boolean usesShader(){return !spectral&&shader!=null;}
 boolean ready(){return shader!=null;}
 void prepare(Bitmap camera,JSONObject meta,FilmEngine engine)throws Exception{
  RuntimeShader candidate=new RuntimeShader(new String(FilmEngine.asset(getContext(),"develop.agsl"),"UTF-8"));Bitmap table=Bitmap.createBitmap(33,1089,Bitmap.Config.RGBA_F16);ByteBuffer b=ByteBuffer.allocateDirect(33*1089*8).order(ByteOrder.nativeOrder());for(int i=0;i<engine.lut.length;i+=3){for(int c=0;c<3;c++)b.putShort(Half.toHalf(engine.lut[i+c]));b.putShort(Half.toHalf(1));}b.rewind();table.copyPixelsFromBuffer(b);
  BitmapShader source=new BitmapShader(camera,Shader.TileMode.CLAMP,Shader.TileMode.CLAMP);source.setFilterMode(BitmapShader.FILTER_MODE_LINEAR);BitmapShader look=new BitmapShader(table,Shader.TileMode.CLAMP,Shader.TileMode.CLAMP);look.setFilterMode(BitmapShader.FILTER_MODE_NEAREST);candidate.setInputBuffer("camera",source);candidate.setInputBuffer("film",look);
  double[]s=DngColor.toSrgb();for(int i=0;i<3;i++)candidate.setFloatUniform("s"+i,(float)s[i*3],(float)s[i*3+1],(float)s[i*3+2]);linear=camera;lut=table;metadata=meta;shader=candidate;paint.setShader(shader);
 }
 void update(EditRecipe r)throws Exception{if(shader==null)return;if(lastMatrix==null||lastAsShot!=r.asShotWhiteBalance||lastTemperature!=r.temperatureK||lastTint!=r.tint){lastMatrix=DngColor.cameraToProphoto(metadata,r);lastAsShot=r.asShotWhiteBalance;lastTemperature=r.temperatureK;lastTint=r.tint;}for(int i=0;i<3;i++)shader.setFloatUniform("m"+i,(float)lastMatrix[i*3],(float)lastMatrix[i*3+1],(float)lastMatrix[i*3+2]);shader.setFloatUniform("exposure",(float)Math.pow(2,r.exposureEv));shader.setFloatUniform("contrast",(float)Math.pow(2,r.contrast/100));shader.setFloatUniform("highlights",(float)r.highlights/100);shader.setFloatUniform("shadows",(float)r.shadows/100);shader.setFloatUniform("saturation",r.mode==2?1:(float)(1+r.saturation/100));shader.setFloatUniform("strength",(float)r.filmStrength);for(int i=0;i<4;i++){shader.setFloatUniform("tone"+i,r.curves[i].coefficients());shader.setIntUniform("useTone"+i,(r.curveMask()>>i)&1);}shader.setIntUniform("mode",r.mode);updates++;invalidate();}
 void drawNative(Canvas canvas){canvas.drawRect(0,0,linear.getWidth(),linear.getHeight(),paint);}
 int imageWidth(){return linear.getWidth();}int imageHeight(){return linear.getHeight();}
 @Override protected void onDraw(Canvas c){if(spectral||shader==null||!c.isHardwareAccelerated()){super.onDraw(c);return;}float scale=Math.min(getWidth()/(float)linear.getWidth(),getHeight()/(float)linear.getHeight());c.save();c.translate((getWidth()-linear.getWidth()*scale)/2,(getHeight()-linear.getHeight()*scale)/2);c.scale(scale,scale);drawNative(c);c.restore();}
}
