package com.prismraw.camera;
import android.content.Context;
import android.graphics.*;
import android.view.View;
/** Small native line icons for gallery controls. */
final class GalleryGlyph extends View {
 final String icon;final int color;final Paint p=new Paint(3);
 GalleryGlyph(Context c,String name,int tint){super(c);icon=name;color=tint;setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);}
 protected void onDraw(Canvas canvas){float unit=Math.min(getWidth(),getHeight())/24f;canvas.save();canvas.translate((getWidth()-24*unit)/2,(getHeight()-24*unit)/2);canvas.scale(unit,unit);p.setColor(color);p.setStrokeWidth(1.7f);p.setStrokeCap(Paint.Cap.ROUND);p.setStrokeJoin(Paint.Join.ROUND);p.setStyle(Paint.Style.STROKE);Path path=new Path();
  switch(icon){case"heart":case"heart-filled":if(icon.endsWith("filled"))p.setStyle(Paint.Style.FILL);path.moveTo(12,21);path.cubicTo(9,18,2,14,2,8);path.cubicTo(2,2,9,1,12,6);path.cubicTo(15,1,22,2,22,8);path.cubicTo(22,14,15,18,12,21);canvas.drawPath(path,p);break;
  case"share":canvas.drawLine(12,15,12,2,p);path.moveTo(7,7);path.lineTo(12,2);path.lineTo(17,7);canvas.drawPath(path,p);path.reset();path.moveTo(6,10);path.lineTo(3,10);path.lineTo(3,22);path.lineTo(21,22);path.lineTo(21,10);path.lineTo(18,10);canvas.drawPath(path,p);break;
  case"edit":canvas.drawRoundRect(3,5,19,22,2,2,p);canvas.drawLine(8,16,10,11,p);canvas.drawLine(10,11,18,2,p);canvas.drawLine(18,2,22,6,p);canvas.drawLine(22,6,13,14,p);canvas.drawLine(13,14,8,16,p);break;
  case"cloud":path.moveTo(6,19);path.cubicTo(-1,19,0,10,6,10);path.cubicTo(6,1,19,1,19,10);path.cubicTo(26,10,25,19,19,19);path.close();canvas.drawPath(path,p);canvas.drawLine(12,10,12,22,p);canvas.drawLine(8,18,12,22,p);canvas.drawLine(16,18,12,22,p);break;
  case"search":canvas.drawCircle(10,10,7,p);canvas.drawLine(15,15,21,21,p);break;
  case"albums":canvas.drawRoundRect(3,6,21,22,3,3,p);canvas.drawLine(6,3,18,3,p);canvas.drawLine(8,1,16,1,p);break;
  case"photos":canvas.drawRoundRect(2,3,22,21,3,3,p);canvas.drawCircle(8,8,1.5f,p);path.moveTo(3,18);path.lineTo(9,12);path.lineTo(13,16);path.lineTo(17,11);path.lineTo(22,16);canvas.drawPath(path,p);break;
  case"close":canvas.drawLine(6,6,18,18,p);canvas.drawLine(6,18,18,6,p);break;
  case"more":p.setStyle(Paint.Style.FILL);for(int x=4;x<=20;x+=8)canvas.drawCircle(x,12,1.5f,p);break;
  default:canvas.drawCircle(12,12,9,p);
  }canvas.restore();
 }
}
