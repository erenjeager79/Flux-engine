// link <nsServer> <nsClient> <trace> <delayMs one way> <queueKB> <loss> <seed> <secs> [capA capB capC capD (MB/s, 0=none)]
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <fcntl.h>
#include <sched.h>
#include <unistd.h>
#include <poll.h>
#include <time.h>
#include <errno.h>
#include <sys/ioctl.h>
#include <net/if.h>
#include <linux/if_tun.h>
#include <arpa/inet.h>
typedef unsigned char u8; typedef struct { int len; double due; u8 d[1600]; } P;
#define N 16384
static double now(){struct timespec t;clock_gettime(CLOCK_MONOTONIC,&t);return t.tv_sec+t.tv_nsec/1e9;}
static int tun(const char*ns,const char*ip,int extra){char b[200];sprintf(b,"/var/run/netns/%s",ns);int f=open(b,O_RDONLY);if(f<0||setns(f,CLONE_NEWNET)){perror("ns");exit(1);}
 int t=open("/dev/net/tun",O_RDWR|O_NONBLOCK);struct ifreq r;memset(&r,0,sizeof r);r.ifr_flags=IFF_TUN|IFF_NO_PI;strcpy(r.ifr_name,"t0");if(ioctl(t,TUNSETIFF,&r)){perror("tun");exit(1);}
 sprintf(b,"ip link set lo up; ip addr add %s dev t0; ip link set t0 mtu 1500 txqueuelen 10000 up; ip route add default dev t0",ip);if(system(b)){}
 for(int i=2;i<=extra;i++){sprintf(b,"ip addr add 10.9.0.%d/32 dev t0",i);if(system(b)){}} return t;}
typedef struct{P*p;unsigned h,t;}Q; static Q mk(){Q q;q.p=malloc(sizeof(P)*(size_t)N);q.h=q.t=0;return q;}
static double tt[20000],tr[20000];static int nt;static double rate(double t){static int i=0;while(i+1<nt&&tt[i+1]<=t)i++;return tr[i]*1e6;}
typedef struct{int port,ad;double first,last;double bytes;}F;static F fl[70000];
int main(int c,char**a){FILE*f=fopen(a[3],"r");while(fscanf(f,"%lf %lf",&tt[nt],&tr[nt])==2)nt++;double delay=atof(a[4])/1e3;long lim=atol(a[5])*1000;double loss=atof(a[6]);srand48(atol(a[7]));double secs=atof(a[8]);double cap[4]={0},alo[4]={0};if(getenv("ALOSS"))sscanf(getenv("ALOSS"),"%lf,%lf,%lf,%lf",alo,alo+1,alo+2,alo+3);for(int i=0;i<4&&9+i<c;i++)cap[i]=atof(a[9+i])*1e6;
 int s=tun(a[1],"10.9.0.1/32",4),k=tun(a[2],"10.8.0.1/32",0);Q in=mk(),dn=mk(),up=mk();long qb=0;double credit=0,ac[4]={0};double t0=-1,last=now();double sec=0,del=0,drop=0,lost=0;long qmax=0;double tot=0;
 Q aq[4];long aqb[4]={0};for(int i=0;i<4;i++)if(cap[i]>0)aq[i]=mk();
 setvbuf(stdout,0,_IOLBF,0);
 for(;;){struct pollfd p[2]={{s,POLLIN,0},{k,POLLIN,0}};poll(p,2,1);double n=now();double dt=n-last;last=n;double el=t0<0?0:n-t0;if(t0>=0&&el>secs+3)break;
  int l; 
  for(int g=0;g<4000;g++){P*x=&in.p[in.t%N];l=read(s,x->d,1600);if(l<=0)break;if((x->d[0]>>4)!=4)continue;x->len=l;int ad=x->d[15]-1;if(ad>=0&&ad<4&&cap[ad]>0){if(aqb[ad]+l>300000){drop++;continue;}P*y=&aq[ad].p[aq[ad].t%N];memcpy(y->d,x->d,l);y->len=l;aq[ad].t++;aqb[ad]+=l;continue;}
   if(qb+l>lim||in.t-in.h>=N-1){drop++;continue;}in.t++;qb+=l;}
  for(int i=0;i<4;i++)if(cap[i]>0){ac[i]+=cap[i]*dt;if(ac[i]>cap[i]*0.02)ac[i]=cap[i]*0.02;while(aq[i].h!=aq[i].t){P*y=&aq[i].p[aq[i].h%N];if(ac[i]<y->len)break;ac[i]-=y->len;aq[i].h++;aqb[i]-=y->len;if(qb+y->len>lim){drop++;continue;}P*x=&in.p[in.t%N];memcpy(x->d,y->d,y->len);x->len=y->len;in.t++;qb+=y->len;}}
  if(qb>qmax)qmax=qb;
  for(int g=0;g<4000;g++){P*x=&up.p[up.t%N];l=read(k,x->d,1600);if(l<=0)break;if((x->d[0]>>4)!=4)continue;if(t0<0)t0=n;x->len=l;x->due=n+delay;up.t++;}
  double r=t0<0?1e6:rate(el);credit+=r*dt;if(credit>r*0.005+1600)credit=r*0.005+1600;
  while(in.h!=in.t){P*x=&in.p[in.h%N];if(credit<x->len)break;credit-=x->len;in.h++;qb-=x->len;int ax=(x->d[15]-1)&3;double lz=loss+alo[ax];if(lz>0&&drand48()<lz){lost++;continue;}
    P*y=&dn.p[dn.t%N];memcpy(y->d,x->d,x->len);y->len=x->len;y->due=n+delay;dn.t++;}
  while(dn.h!=dn.t&&dn.p[dn.h%N].due<=n){P*x=&dn.p[dn.h%N];if(write(k,x->d,x->len)<0&&errno==EAGAIN)break;dn.h++;del+=x->len;tot+=x->len;int h=(x->d[0]&15)*4;int port=x->d[h+2]<<8|x->d[h+3];F*q=&fl[port];if(!q->port){q->port=port;q->ad=x->d[15];q->first=el;}q->last=el;q->bytes+=x->len;}
  while(up.h!=up.t&&up.p[up.h%N].due<=n){P*x=&up.p[up.h%N];if(write(s,x->d,x->len)<0&&errno==EAGAIN)break;up.h++;}
  if(el>=sec+1){printf("S %d %.2f %.2f %ld %.0f %.0f\n",(int)sec+1,del/1e6,r/1e6,qmax/1000,drop,lost);del=drop=lost=0;qmax=qb;sec+=1;}
 }
 for(int i=0;i<70000;i++)if(fl[i].bytes>3000)printf("F %d %d %.1f %.1f %.2f\n",fl[i].port,fl[i].ad,fl[i].first,fl[i].last,fl[i].bytes/1e6);printf("T %.1f\n",tot/1e6);return 0;}
