#include <android/NeuralNetworks.h>
#include <cstdio>
int main(){uint32_t n=0;int e=ANeuralNetworks_getDeviceCount(&n);printf("status=%d count=%u\n",e,n);for(uint32_t i=0;i<n;i++){ANeuralNetworksDevice*d=nullptr;ANeuralNetworks_getDevice(i,&d);const char *name,*version;int32_t type;int64_t level;ANeuralNetworksDevice_getName(d,&name);ANeuralNetworksDevice_getVersion(d,&version);ANeuralNetworksDevice_getType(d,&type);ANeuralNetworksDevice_getFeatureLevel(d,&level);printf("%u type=%d level=%lld name=%s version=%s\n",i,type,(long long)level,name,version);} }
