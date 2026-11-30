package com.prismraw.camera;

import android.content.Context;
import android.graphics.*;
import android.os.SystemClock;
import android.view.*;

final class JtlCanvas extends View {
    interface Sample { void at(float x,float y); }
    final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG); final RectF area=new RectF();
    Bitmap view,source,layer,sheet; int frames; long began; float curtain=.5f; boolean compare,inspect,drag; float downX,downY; Sample sample;
    JtlCanvas(Context c){super(c);setContentDescription("显影预览。对照时拖动分界线，透视时点按照片取样。");}
    void stopMasks(){sheet=null;invalidate();}
    void animateMasks(Bitmap bitmap,int count){sheet=bitmap;frames=count;began=SystemClock.uptimeMillis();invalidate();}
    private void draw(Canvas c,Bitmap image){if(image!=null){p.setColor(-1);c.drawBitmap(image,null,area,p);}}
    @Override protected void onDraw(Canvas c){super.onDraw(c);c.drawColor(0xfff0f0f2);Bitmap b=view!=null?view:source;if(b==null)return;
        float scale=Math.min((float)getWidth()/b.getWidth(),(float)getHeight()/b.getHeight());float w=b.getWidth()*scale,h=b.getHeight()*scale;
        area.set((getWidth()-w)/2,(getHeight()-h)/2,(getWidth()+w)/2,(getHeight()+h)/2);draw(c,b);
        float x=area.left+curtain*w;boolean split=compare||inspect||sheet!=null;
        if(split){c.save();c.clipRect(area.left,area.top,x,area.bottom);
            if(sheet!=null&&frames>0&&!compare){double phase=(SystemClock.uptimeMillis()-began)/960.;int step=(int)phase;double t=Math.max(0,(phase-step-.2)/.8);int fh=sheet.getHeight()/frames;
                for(int i=0;i<2;i++){int index=(step+i)%frames;p.setColor(-1);p.setAlpha(i==0?255:(int)(255*t*t*(3-2*t)));c.drawBitmap(sheet,new Rect(0,fh*index,sheet.getWidth(),fh*(index+1)),area,p);}p.setAlpha(255);postInvalidateOnAnimation();
            }else draw(c,compare?source:layer);c.restore();p.setColor(0xfffaf5e8);p.setStrokeWidth(2*getResources().getDisplayMetrics().density);c.drawLine(x,area.top,x,area.bottom,p);c.drawCircle(x,area.centerY(),Ui.dp(getContext(),9),p);p.setColor(0xff545550);c.drawLine(x,area.centerY()-5,x,area.centerY()+5,p);}
    }
    @Override public boolean onTouchEvent(MotionEvent e){if(!(inspect||compare||sheet!=null)||area.width()==0)return false;
        switch(e.getActionMasked()){
            case MotionEvent.ACTION_DOWN:if(!area.contains(e.getX(),e.getY()))return false;downX=e.getX();downY=e.getY();drag=Math.abs(downX-(area.left+curtain*area.width()))<Ui.dp(getContext(),24);getParent().requestDisallowInterceptTouchEvent(true);return true;
            case MotionEvent.ACTION_MOVE:if(drag||Math.abs(e.getX()-downX)>Ui.dp(getContext(),7)){drag=true;curtain=Math.max(0,Math.min(1,(e.getX()-area.left)/area.width()));invalidate();}return true;
            case MotionEvent.ACTION_UP:if(!drag&&inspect&&sample!=null)sample.at(Math.min(.9999f,Math.max(0,(downX-area.left)/area.width())),Math.min(.9999f,Math.max(0,(downY-area.top)/area.height())));performClick();return true;
            default:return true;}
    }
    @Override public boolean performClick(){super.performClick();return true;}
}
