#pragma once
#ifdef K14_TRACE
#include <map>
static const std::multimap<int,int>& tracePlan(){
    static std::multimap<int,int> plan=[](){
        std::multimap<int,int> results;std::ifstream file("trace.plan");
        int stage,id;while(file>>stage>>id)results.emplace(stage,id);return results;
    }();
    return plan;
}
static void saveSamples(int stage,int id,const float* p,int n){
    static FILE* f=fopen("trace.f32","wb");if(!f)return;
    uint32_t seed=251;
    for(int i=0;i<512;i++){
        seed=1664525u*seed+1013904223u;
        float x=p[i<256?(i*17)%n:(seed%n)];fwrite(&x,4,1,f);
    }
    fflush(f);
    if(std::getenv("K14_FULL_TRACE") && ((stage==5 && id==12)||(stage==8 && id==20))){
        std::string path="snapshot_"+std::to_string(stage)+"_"+std::to_string(id)+".f32";
        if(FILE* full=fopen(path.c_str(),"wb")){fwrite(p,4,n,full);fclose(full);}
    }
}
#endif
