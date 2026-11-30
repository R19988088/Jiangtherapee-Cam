package com.prismraw.camera;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.widget.*;

final class FilmStocks {
    // Index order is part of saved recipes and the native Spektrafilm interface.
    static final String[] NAMES={"Portra 400","Gold 200","Ektar 100","Pro 400H"};
    static final String[] MAKERS={"Kodak","Kodak","Kodak","Fujifilm"};
    static final int[] COLORS={0xffe3a06f,0xffe6bc58,0xffdc7973,0xff8fc3a4};
    interface Listener { void selected(int stock); }

    static void style(Button button,int stock){
        android.graphics.drawable.GradientDrawable swatch=Ui.shape(button.getContext(),COLORS[stock],2);
        swatch.setBounds(0,0,Ui.dp(button.getContext(),5),Ui.dp(button.getContext(),16));
        button.setCompoundDrawablesRelative(swatch,null,null,null);
        button.setCompoundDrawablePadding(Ui.dp(button.getContext(),8));
        button.setSingleLine(true);
        button.setText(NAMES[stock]+"  ▾");
        button.setContentDescription("选择胶卷，当前 "+NAMES[stock]);
    }
    static void choose(Activity a,int current,Listener listener){
        Dialog dialog=new Dialog(a);dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout body=Ui.column(a);int pad=Ui.dp(a,20);
        body.setPadding(pad,Ui.dp(a,12),pad,Ui.dp(a,22));body.setBackground(Ui.shape(a,0xff20211f,20));
        View handle=new View(a);handle.setBackground(Ui.shape(a,0xff666660,2));
        LinearLayout.LayoutParams grip=new LinearLayout.LayoutParams(Ui.dp(a,34),Ui.dp(a,3));
        grip.gravity=Gravity.CENTER_HORIZONTAL;body.addView(handle,grip);
        LinearLayout header=Ui.row(a);header.addView(Ui.title(a,"选择胶卷",22,Ui.FOREGROUND),new LinearLayout.LayoutParams(0,-2,1));
        Button close=Ui.button(a,"完成",false,true,v->dialog.dismiss());header.addView(close);body.addView(header,new LinearLayout.LayoutParams(-1,Ui.dp(a,64)));
        for(int i=0;i<NAMES.length;i++){
            final int index=i;boolean chosen=i==current;
            LinearLayout row=Ui.row(a);row.setPadding(Ui.dp(a,14),0,Ui.dp(a,16),0);
            row.setBackground(Ui.ripple(a,chosen?0xff383933:0xff282926,10));
            row.setTag("stock_choice_"+i);row.setSelected(chosen);row.setFocusable(true);
            row.setContentDescription(MAKERS[i]+" "+NAMES[i]+(chosen?"，已选中":""));
            View color=new View(a);color.setBackground(Ui.shape(a,COLORS[i],2));row.addView(color,new LinearLayout.LayoutParams(Ui.dp(a,5),Ui.dp(a,30)));
            LinearLayout name=Ui.column(a);name.setPadding(Ui.dp(a,14),0,0,0);
            name.addView(Ui.overline(a,MAKERS[i].toUpperCase(java.util.Locale.ROOT),Ui.DIM));Ui.gap(name,2);
            name.addView(Ui.title(a,NAMES[i],18,Ui.FOREGROUND));row.addView(name,new LinearLayout.LayoutParams(0,-2,1));
            if(chosen)row.addView(Ui.text(a,"✓",20,COLORS[i]));
            row.setOnClickListener(v->{listener.selected(index);dialog.dismiss();});
            LinearLayout.LayoutParams line=new LinearLayout.LayoutParams(-1,Ui.dp(a,63));line.topMargin=Ui.dp(a,5);body.addView(row,line);
        }
        ScrollView scroll=new ScrollView(a);scroll.addView(body);dialog.setContentView(scroll);
        Window window=dialog.getWindow();window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setGravity(Gravity.BOTTOM);window.setLayout(-1,-2);
        dialog.show();
    }
}