package com.prismraw.camera;
import java.util.*;
/** Reference layout ladder: aspect mosaic,3columns,4columns. No pixel processing. */
final class GalleryPacking {
 static float aspect(int width,int height){return width<=0||height<=0?1:Math.max(.62f,Math.min(2.5f,width/(float)height));}
 static List<int[]>mosaic(float[]aspects){int n=aspects.length;float[]cost=new float[n+1];int[]take=new int[n];Arrays.fill(cost,Float.POSITIVE_INFINITY);cost[n]=0;
  for(int at=n-1;at>=0;at--){float sum=0;for(int end=at+1;end<=Math.min(n,at+3);end++){sum+=Math.max(.1f,aspects[end-1]);int count=end-at;boolean tail=end==n;float delta=sum-2.15f,penalty=delta*delta;if(sum>2.95f){float x=sum-2.95f;penalty+=4*x*x;}if(count==1){if(!tail&&sum<1.9f){float x=1.9f-sum;penalty+=6*x*x+.8f;}else if(tail&&sum<1.6f){float x=1.6f-sum;penalty+=1.5f*x*x;}}float value=penalty+cost[end];if(value<cost[at]){cost[at]=value;take[at]=count;}}}
  ArrayList<int[]>rows=new ArrayList<>();Boolean wideLeft=null;for(int at=0;at<n;){int count=Math.max(1,Math.min(take[at],n-at));int[]row=new int[count];for(int i=0;i<count;i++)row[i]=at+i;if(count==2){float a=aspects[at],b=aspects[at+1];if(Math.max(a,b)/Math.max(.1f,Math.min(a,b))>=1.35f){boolean naturally=a>b,desired=wideLeft==null?naturally:!wideLeft;if(naturally!=desired){row[0]=at+1;row[1]=at;}wideLeft=desired;}}rows.add(row);at+=count;}return rows;
 }
}
