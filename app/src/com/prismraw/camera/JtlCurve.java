package com.prismraw.camera;

import android.content.Context;
import android.graphics.*;
import android.view.*;

final class JtlCurve extends View {
    static final int[] KNOTS={0,156,625,1842,4000,7200,10000};
    static final int[] COLORS={0xffe8dfce,0xffee8f73,0xff85cba4,0xff8ebcf1};
    interface Change {void changed(int node,int value,boolean finish);}
    final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);final RectF rect=new RectF();final Change change;
    int channel,node;int[] points;float[] lut;
    JtlCurve(Context c,int channel,int node,int[] points,Change callback){super(c);this.channel=channel;this.node=node;this.points=points;this.change=callback;setContentDescription("影调曲线，拖动五个节点调节输出");}
    static float screen(float v){return v<=.0031308f?12.92f*v:(float)(1.055*Math.pow(v,1/2.4)-.055);}
    static float linear(float v){return v<=.04045f?v/12.92f:(float)Math.pow((v+.055)/1.055,2.4);}
    float x(int i){return rect.left+screen(KNOTS[i]/10000f)*rect.width();}float y(int i){return rect.bottom-screen(points[i]/10000f)*rect.height();}
    @Override protected void onDraw(Canvas c){float d=getResources().getDisplayMetrics().density;rect.set(14*d,12*d,getWidth()-14*d,getHeight()-12*d);
        c.drawColor(0xff242b2c);paint.setStrokeWidth(d);paint.setColor(0xff485254);for(int i=0;i<=4;i++){float x=rect.left+i*rect.width()/4,y=rect.top+i*rect.height()/4;c.drawLine(x,rect.top,x,rect.bottom,paint);c.drawLine(rect.left,y,rect.right,y,paint);}
        paint.setColor(COLORS[channel]);paint.setStrokeWidth(2*d);if(lut!=null){Path path=new Path();for(int i=0;i<lut.length;i++){float x=rect.left+i*rect.width()/(lut.length-1),y=rect.bottom-lut[i]*rect.height();if(i==0)path.moveTo(x,y);else path.lineTo(x,y);}paint.setStyle(Paint.Style.STROKE);c.drawPath(path,paint);paint.setStyle(Paint.Style.FILL);}else for(int i=1;i<7;i++)c.drawLine(x(i-1),y(i-1),x(i),y(i),paint);
        for(int i=0;i<7;i++)c.drawCircle(x(i),y(i),(i==node?5:3)*d,paint);}
    @Override public boolean onTouchEvent(MotionEvent e){if(rect.width()<=0)return false;int a=e.getActionMasked();if(a==MotionEvent.ACTION_DOWN){getParent().requestDisallowInterceptTouchEvent(true);node=1;for(int i=2;i<=5;i++)if(Math.abs(e.getX()-x(i))<Math.abs(e.getX()-x(node)))node=i;}
        if(a==MotionEvent.ACTION_DOWN||a==MotionEvent.ACTION_MOVE||a==MotionEvent.ACTION_UP){float pos=Math.max(0,Math.min(1,(rect.bottom-e.getY())/rect.height()));int val=Math.max(points[node-1],Math.min(points[node+1],Math.round(10000*linear(pos))));points[node]=val;lut=null;change.changed(node,val,a==MotionEvent.ACTION_UP);invalidate();if(a==MotionEvent.ACTION_UP)performClick();return true;}return true;}
    @Override public boolean performClick(){super.performClick();return true;}
}
