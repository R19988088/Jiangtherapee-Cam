#pragma once
namespace neural {
inline int reflect(int x,int size){if(size<=1)return 0;int period=2*(size-1);x=(x%period+period)%period;return x<size?x:period-x;}
inline bool redAt(int x,int y,int rx,int ry){return (x&1)==rx&&(y&1)==ry;}
inline int channel(int x,int y,int rx,int ry){return redAt(x,y,rx,ry)?0:redAt(x,y,1-rx,1-ry)?2:1;}
}
