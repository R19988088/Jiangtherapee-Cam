package com.prismraw.camera;

import android.app.*;
import android.graphics.*;
import android.graphics.drawable.ColorDrawable;
import android.view.*;
import android.widget.*;
import java.util.Locale;

final class ToneEditor extends View {
    private ToneCurve curve;
    private int channel;
    private static final int[] COLORS={Ui.FOREGROUND,0xfff28e81,0xff9ac69d,0xff93b7f3};
    private final Runnable changed;
    private final Paint pen=new Paint(Paint.ANTI_ALIAS_FLAG);
    private TextView readout;
    private int zone=3;
    private final int edge;
    private float downY;
    private double initial;
    private ToneEditor(Activity a,ToneCurve curve,Runnable changed){
        super(a);this.curve=curve;this.changed=changed;edge=Ui.dp(a,18);
        setTag("tone_plot");setContentDescription("亮度曲线，横轴为输入曝光，纵轴为输出曝光，零点为中灰");
    }
    static void show(Activity a,EditRecipe recipe,Runnable changed){
        ToneEditor graph=new ToneEditor(a,recipe.curves[0],changed);
        Dialog sheet=new Dialog(a);sheet.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout body=Ui.column(a);int p=Ui.dp(a,14);body.setPadding(p,p,p,p);body.setBackgroundColor(Ui.DARK);
        LinearLayout header=Ui.row(a);
        header.addView(Ui.title(a,"曝光曲线",19,Ui.FOREGROUND),new LinearLayout.LayoutParams(0,-2,1));
        header.addView(Ui.button(a,"归零",false,true,v->{graph.curve.reset();graph.refresh(true);}));
        Button done=Ui.button(a,"完成",false,true,v->sheet.dismiss());done.setTag("tone_done");LinearLayout.LayoutParams doneBox=new LinearLayout.LayoutParams(-2,-2);doneBox.leftMargin=Ui.dp(a,8);header.addView(done,doneBox);
        body.addView(header);
        LinearLayout channels=Ui.row(a);String[] names={"亮度","红","绿","蓝"};Button[] tabs=new Button[4];
        for(int i=0;i<(recipe.mode==2?1:4);i++){
            final int index=i;Button tab=Ui.button(a,names[i],false,true,v->{
                graph.channel=index;graph.curve=recipe.curves[index];
                for(int j=0;j<4;j++)if(tabs[j]!=null){tabs[j].setSelected(j==index);tabs[j].setBackground(Ui.ripple(a,j==index?0xff42423d:Ui.DARK,10));}
                graph.refresh(false);
            });
            tabs[i]=tab;tab.setTag("tone_channel_"+i);tab.setTextColor(COLORS[i]);tab.setSelected(i==0);
            tab.setBackground(Ui.ripple(a,i==0?0xff42423d:Ui.DARK,10));channels.addView(tab,new LinearLayout.LayoutParams(0,-2,1));
        }
        body.addView(channels);body.addView(graph,new LinearLayout.LayoutParams(-1,Ui.dp(a,144)));
        graph.readout=Ui.text(a,"",14,Ui.FOREGROUND);graph.readout.setGravity(Gravity.CENTER);body.addView(graph.readout);
        LinearLayout keys=Ui.row(a);
        String[] captions={"上一档","−","＋","下一档"};
        String[] hints={"选择较暗节点","减少 0.05 EV","增加 0.05 EV","选择较亮节点"};
        for(int k=0;k<4;k++){
            final int key=k;
            Button b=Ui.button(a,captions[k],false,true,v->{
                if(key==0||key==3){graph.zone=Math.max(0,Math.min(6,graph.zone+(key==0?-1:1)));graph.refresh(false);}
                else{graph.curve.set(graph.zone,graph.curve.offset(graph.zone)+(key==1?-.05:.05));graph.refresh(true);}
            });
            b.setSingleLine(true);b.setPadding(0,0,0,0);b.setContentDescription(hints[k]);b.setTag("tone_key_"+k);
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,-2,1);lp.setMargins(3,p/2,3,0);keys.addView(b,lp);
        }
        body.addView(keys);sheet.setContentView(body);Window w=sheet.getWindow();w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        w.setGravity(Gravity.BOTTOM);w.setLayout(-1,-2);w.setDimAmount(0);graph.refresh(false);sheet.show();
    }
    private void refresh(boolean edit){
        readout.setText(String.format(Locale.US,"输入 %+.0f EV     调整 %+.2f EV",ToneCurve.input(zone),curve.offset(zone)));
        invalidate();if(edit)changed.run();
    }
    private float x(double ev){return edge+(float)((ev+6)/12)*(getWidth()-2*edge);}
    private float y(double ev){return getHeight()-edge-(float)((ev+8)/16)*(getHeight()-2*edge);}
    @Override protected void onDraw(Canvas canvas){
        float[] c=curve.coefficients();pen.setStrokeWidth(1);pen.setColor(0xff41413e);
        for(int i=0;i<7;i++){float x=x(ToneCurve.input(i)),y=y(ToneCurve.input(i));canvas.drawLine(x,edge,x,getHeight()-edge,pen);canvas.drawLine(edge,y,getWidth()-edge,y,pen);}
        pen.setTextSize(Ui.dp(getContext(),10));pen.setColor(Ui.DIM);
        for(int value:new int[]{-6,0,6}){
            String label=value==0?"中灰":(value>0?"+":"")+value+" EV";
            pen.setTextAlign(value<0?Paint.Align.LEFT:value>0?Paint.Align.RIGHT:Paint.Align.CENTER);
            canvas.drawText(label,x(value),getHeight()-Ui.dp(getContext(),3),pen);
        }
        pen.setColor(0xff74716c);canvas.drawLine(x(-6),y(-6),x(6),y(6),pen);
        pen.setStrokeWidth(Ui.dp(getContext(),2));pen.setColor(COLORS[channel]);
        Path path=new Path();for(int i=0;i<=192;i++){double e=-6+i/16.;float py=y(e+ToneCurve.delta(e,c));if(i==0)path.moveTo(x(e),py);else path.lineTo(x(e),py);}
        pen.setStyle(Paint.Style.STROKE);canvas.drawPath(path,pen);pen.setStyle(Paint.Style.FILL);
        for(int i=0;i<7;i++){double e=ToneCurve.input(i);pen.setColor(i==zone?0xffed775d:Ui.FOREGROUND);canvas.drawCircle(x(e),y(e+curve.offset(i)),Ui.dp(getContext(),i==zone?6:3),pen);}
    }
    @Override public boolean onTouchEvent(MotionEvent e){
        switch(e.getActionMasked()){
        case MotionEvent.ACTION_DOWN:
            zone=Math.max(0,Math.min(6,Math.round((e.getX()-edge)*6/Math.max(1,getWidth()-2*edge))));
            downY=e.getY();initial=curve.offset(zone);refresh(false);getParent().requestDisallowInterceptTouchEvent(true);return true;
        case MotionEvent.ACTION_MOVE:
            double value=initial+(downY-e.getY())*16/Math.max(1,getHeight()-2*edge);
            curve.set(zone,Math.round(value*100)/100.);refresh(true);return true;
        case MotionEvent.ACTION_UP:performClick();return true;
        case MotionEvent.ACTION_CANCEL:return true;
        default:return super.onTouchEvent(e);}
    }
    @Override public boolean performClick(){super.performClick();return true;}
}