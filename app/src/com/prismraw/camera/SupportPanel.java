package com.prismraw.camera;

import android.app.*;
import android.content.*;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.view.*;
import android.widget.*;

final class SupportPanel {
    static final String ANCHOR="jcam_support_anchor";
    private static final String QQ="QQ 1025168246";
    static void content(Activity activity,View page,boolean dark){
        LinearLayout shell=Ui.column(activity);int paper=dark?Ui.DARK:0xfff6f3eb;shell.setBackgroundColor(paper);
        shell.addView(page,new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout footer=Ui.row(activity);footer.setGravity(Gravity.CENTER);footer.setBackgroundColor(paper);
        TextView anchor=Ui.text(activity,"Support Me",13,dark?0xffeadbbd:0xff295d52);anchor.setGravity(Gravity.CENTER);anchor.setTag(ANCHOR);anchor.setFocusable(true);anchor.setContentDescription("Support Me · 支持作者");anchor.setBackground(Ui.ripple(activity,dark?0xff343633:0xffe7e8dc,18));anchor.setOnClickListener(v->((JCamApplication)activity.getApplication()).support(activity));
        footer.addView(anchor,new LinearLayout.LayoutParams(Ui.dp(activity,124),Ui.dp(activity,38)));
        TextView feedback=Ui.text(activity,QQ,13,dark?0xffeadbbd:0xff295d52);
        feedback.setGravity(Gravity.CENTER_VERTICAL);
        feedback.setSingleLine(true);
        LinearLayout.LayoutParams feedbackSize=new LinearLayout.LayoutParams(-2,Ui.dp(activity,38));
        feedbackSize.leftMargin=Ui.dp(activity,16);
        footer.addView(feedback,feedbackSize);
        shell.addView(footer);
        if(Build.VERSION.SDK_INT>=35)shell.setOnApplyWindowInsetsListener((v,insets)->{int bottom=insets.getInsets(WindowInsets.Type.navigationBars()).bottom;v.setPadding(0,0,0,bottom);android.view.WindowInsets.Builder b=new android.view.WindowInsets.Builder(insets);b.setInsets(WindowInsets.Type.navigationBars(),android.graphics.Insets.NONE);return b.build();});
        activity.setContentView(shell);
    }
    final Activity owner;final Dialog dialog;final FrameLayout stage;final View scrim;final LinearLayout card,updates;final Runnable after;boolean closing;
    SupportPanel(Activity activity,Runnable after){owner=activity;this.after=after;dialog=new Dialog(activity);dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);dialog.setOwnerActivity(activity);stage=new FrameLayout(activity);scrim=new View(activity);scrim.setBackgroundColor(0x88151e1c);stage.addView(scrim,new FrameLayout.LayoutParams(-1,-1));
        card=Ui.column(activity);int pad=Ui.dp(activity,20);card.setPadding(pad,pad,pad,pad);card.setBackground(Ui.shape(activity,0xfff6f3eb,22));card.setElevation(Ui.dp(activity,7));
        FrameLayout.LayoutParams pos=new FrameLayout.LayoutParams(Math.min(Ui.dp(activity,390),activity.getResources().getDisplayMetrics().widthPixels-Ui.dp(activity,40)),-2,Gravity.CENTER);stage.addView(card,pos);
        LinearLayout heading=Ui.row(activity);heading.setGravity(Gravity.CENTER_VERTICAL);heading.addView(Ui.title(activity,"Support Me",24,0xff213c34),new LinearLayout.LayoutParams(0,-2,1));TextView x=Ui.text(activity,"×",27,0xff42534b);x.setGravity(Gravity.CENTER);x.setContentDescription("关闭支持弹窗");x.setTag("support_close");x.setFocusable(true);x.setBackground(Ui.ripple(activity,0xffe7e8dc,22));x.setOnClickListener(v->collapse());heading.addView(x,new LinearLayout.LayoutParams(Ui.dp(activity,44),Ui.dp(activity,44)));card.addView(heading);Ui.gap(card,14);
        TextView body=Ui.text(activity,"JC是月度付费软件，但不付费也不锁任何功能。",16,0xff263e36);card.addView(body);Ui.gap(card,12);card.addView(Ui.text(activity,"支持作者链接：",14,0xff475a51));TextView link=Ui.text(activity,LaunchPolicy.SUPPORT,14,0xff20665a);link.setPaintFlags(link.getPaintFlags()|android.graphics.Paint.UNDERLINE_TEXT_FLAG);link.setFocusable(true);link.setMinHeight(Ui.dp(activity,44));link.setGravity(Gravity.CENTER_VERTICAL);link.setOnClickListener(v->{collapse();JCamApplication.open(activity,LaunchPolicy.SUPPORT);});card.addView(link);updates=Ui.column(activity);card.addView(updates);
        TextView feedback=Ui.text(activity,"反馈QQ群1025168246 答案上海交通大学",14,0xff475a51);
        card.addView(feedback,card.getChildCount()-1);
        dialog.setContentView(stage);dialog.setCancelable(false);dialog.setOnKeyListener((d,key,e)->{if(key!=KeyEvent.KEYCODE_BACK)return false;if(e.getAction()==KeyEvent.ACTION_UP)collapse();return true;});dialog.setOnDismissListener(d->after.run());}
    void show(){Window w=dialog.getWindow();w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);w.setLayout(-1,-1);dialog.show();w.setLayout(-1,-1);}
    void update(String title,String url){if(updates.getChildCount()>0)return;Ui.gap(updates,8);Ui.line(updates,0xffcdd5c9);Ui.gap(updates,8);updates.addView(Ui.title(owner,title,16,0xff213c34));if(!url.isEmpty())updates.addView(Ui.button(owner,"查看更新",false,false,v->JCamApplication.open(owner,url)));}
    void collapse(){if(closing)return;closing=true;View target=owner.findViewById(android.R.id.content).findViewWithTag(ANCHOR);if(target==null||!target.isShown()||card.getWidth()==0||!android.animation.ValueAnimator.areAnimatorsEnabled()){dialog.dismiss();return;}
        int[] from=new int[2],to=new int[2];card.getLocationOnScreen(from);target.getLocationOnScreen(to);float dx=to[0]+target.getWidth()/2f-from[0]-card.getWidth()/2f,dy=to[1]+target.getHeight()/2f-from[1]-card.getHeight()/2f;
        scrim.animate().alpha(0).setDuration(270);card.animate().translationX(dx).translationY(dy).scaleX(target.getWidth()/(float)card.getWidth()).scaleY(target.getHeight()/(float)card.getHeight()).alpha(.12f).setInterpolator(new android.view.animation.AccelerateDecelerateInterpolator()).setDuration(300).withEndAction(()->{dialog.dismiss();if(target.isAttachedToWindow()){target.setScaleX(.93f);target.setScaleY(.93f);target.animate().scaleX(1).scaleY(1).setDuration(150);}});}
}
