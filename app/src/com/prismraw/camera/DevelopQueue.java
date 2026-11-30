package com.prismraw.camera;

import android.app.*;
import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.widget.Toast;
import org.json.*;
import java.util.*;

/** Per-original intent survives capture sessions. Opening a photo never submits a cloud job. */
final class DevelopQueue {
 static final String PREF="capture-development";
 static final class Entry {
  final Uri source;final String mode,profile,name,result;final long created;final boolean pending;
  Entry(JSONObject j){source=Uri.parse(j.optString("source"));mode=j.optString("mode");profile=j.optString("profile","vivid");name=j.optString("name","原始 DNG");result=j.optString("result");created=j.optLong("created");pending=j.optBoolean("pending",true);}
  String title(){return "开始"+(mode.equals("cloud")?"二瞬":"JTL")+"显影";}
 }
 private static SharedPreferences prefs(Context c){return c.getSharedPreferences(PREF,0);}
 static synchronized void linkKnownResults(Context c){SharedPreferences p=prefs(c);if(p.getBoolean("result-links-v1",false))return;SharedPreferences.Editor out=p.edit();for(Object value:p.getAll().values())if(value instanceof String)try{JSONObject j=new JSONObject((String)value);String result=j.optString("result");if(!result.isEmpty())out.putString(PhotoLibrary.key(Uri.parse(result)),j.toString());}catch(JSONException ignored){}out.putBoolean("result-links-v1",true).apply();}
 static synchronized void captured(Context c,Uri source,String name,String mode,String profile){if(!mode.equals("jtl")&&!mode.equals("cloud"))throw new IllegalArgumentException("mode");try{JSONObject j=new JSONObject().put("source",source.toString()).put("name",name).put("mode",mode).put("profile",profile).put("created",System.currentTimeMillis()).put("pending",true);prefs(c).edit().putString(PhotoLibrary.key(source),j.toString()).apply();}catch(JSONException e){throw new IllegalStateException(e);}}
 static Entry get(Context c,Uri source){if(source==null)return null;String value=prefs(c).getString(PhotoLibrary.key(source),"");if(value.isEmpty())return null;try{return new Entry(new JSONObject(value));}catch(JSONException e){return null;}}
 static List<Entry> pending(Context c){ArrayList<Entry>out=new ArrayList<>();for(Object value:prefs(c).getAll().values())if(value instanceof String)try{Entry e=new Entry(new JSONObject((String)value));if(e.pending)out.add(e);}catch(JSONException ignored){}out.sort((a,b)->Long.compare(b.created,a.created));return out;}
 static synchronized void completed(Context c,Uri source,Uri result){Entry e=get(c,source);if(e==null)return;try{JSONObject j=new JSONObject(prefs(c).getString(PhotoLibrary.key(source),"{}"));j.put("pending",false).put("result",result.toString());prefs(c).edit().putString(PhotoLibrary.key(source),j.toString()).putString(PhotoLibrary.key(result),j.toString()).apply();}catch(JSONException ignored){}}
 static JSONObject recipe(Context c,Uri source){try{return new JSONObject(c.getSharedPreferences("development-edits",0).getString(PhotoLibrary.key(source),"{}"));}catch(JSONException e){return new JSONObject();}}
 static void recipe(Context c,Uri source,String profile,int edge,JSONObject grade){try{JSONObject r=new JSONObject().put("profile",profile).put("edge",edge).put("grade",grade);c.getSharedPreferences("development-edits",0).edit().putString(PhotoLibrary.key(source),r.toString()).apply();}catch(JSONException ignored){}}
 static void open(Activity a,Entry e){if(e==null)return;try{try(Cursor cursor=a.getContentResolver().query(e.source,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)){if(cursor==null||!cursor.moveToFirst())throw new IllegalStateException("找不到原始 DNG");}a.startActivity(new Intent(a,e.mode.equals("cloud")?CloudActivity.class:ColorActivity.class).putExtra("source",e.source).putExtra("profile",e.profile));}catch(Exception ex){Toast.makeText(a,"无法打开原始 DNG，请检查相册授权或文件是否仍在",Toast.LENGTH_LONG).show();}}
 static void choose(Activity a,List<Entry> entries){if(entries.isEmpty())return;if(entries.size()==1){open(a,entries.get(0));return;}String[]labels=new String[entries.size()];for(int i=0;i<labels.length;i++){Entry e=entries.get(i);labels[i]=e.title()+" · "+e.name;}new AlertDialog.Builder(a).setTitle("选择待显影原片").setItems(labels,(d,i)->open(a,entries.get(i))).setNegativeButton("取消",null).show();}
}
