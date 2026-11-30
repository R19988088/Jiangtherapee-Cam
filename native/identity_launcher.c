#include <sys/types.h>
#include <sys/prctl.h>
#include <unistd.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
int main(int argc,char **argv){
    fprintf(stderr,"JCAM_NATIVE_ID uid=%u euid=%u gid=%u pid=%u\n",getuid(),geteuid(),getgid(),getpid());
    FILE *f=fopen("/proc/self/attr/current","r");char b[512];
    if(f){if(fgets(b,sizeof(b),f))fprintf(stderr,"JCAM_SELINUX %s\n",b);fclose(f);}
    f=fopen("/proc/self/status","r");
    if(f){while(fgets(b,sizeof(b),f))if(!strncmp(b,"CapEff:",7))fprintf(stderr,"JCAM_%s",b);fclose(f);}
    if(argc<2)return 2;
    if(getuid()==0||geteuid()==0){fputs("JCAM_REFUSED_ROOT_FOR_UNPRIVILEGED_TEST\n",stderr);return 3;}
    if(prctl(PR_SET_NO_NEW_PRIVS,1,0,0,0)){perror("no_new_privs");return 4;}
    fputs("JCAM_NO_NEW_PRIVS 1\n",stderr);fflush(stderr);
    execv(argv[1],argv+1);perror("execv");return 127;
}
