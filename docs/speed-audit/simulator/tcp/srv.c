// srv <extraFirstMs>  file server on :8099, range, strong ETag
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <pthread.h>
#include <unistd.h>
#include <signal.h>
#include <sys/socket.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#define SZ 5367734192L
static char pat[1000003+65536];static int ms;
static void*cl(void*v){int s=(int)(long)v;char b[8192];int n=0,first=1;int one=1;setsockopt(s,6,TCP_NODELAY,&one,4);
 for(;;){int r=read(s,b+n,8191-n);if(r<=0)break;n+=r;b[n]=0;char*e=strstr(b,"\r\n\r\n");if(!e)continue;if(first){usleep(ms*1000);first=0;}
  long f=0,t=SZ-1;int rg=0;char*h=strcasestr(b,"\nRange:");if(h&&h<e){h=strchr(h,'=')+1;f=strtol(h,&h,10);h++;if(*h>='0'&&*h<='9')t=strtol(h,0,10);rg=1;}int head=!strncmp(b,"HEAD",4);
  char o[600];int l=sprintf(o,"HTTP/1.1 %s\r\nETag: \"v1\"\r\nLast-Modified: Mon, 01 Jan 2024 00:00:00 GMT\r\nDate: Thu, 24 Dec 2026 08:00:00 GMT\r\nAccept-Ranges: bytes\r\nContent-Type: application/zip\r\nContent-Length: %ld\r\n",rg?"206 Partial Content":"200 OK",t-f+1);if(rg)l+=sprintf(o+l,"Content-Range: bytes %ld-%ld/%ld\r\n",f,t,SZ);l+=sprintf(o+l,"\r\n");
  if(write(s,o,l)<0)break;n=0;if(head)continue;long p=f;while(p<=t){long c=t-p+1;if(c>65536)c=65536;long w=write(s,pat+p%1000003,c);if(w<=0)goto x;p+=w;}}
 x:close(s);return 0;}
int main(int c,char**a){signal(SIGPIPE,SIG_IGN);ms=atoi(a[1]);for(long i=0;i<sizeof pat;i++){long j=i%1000003;pat[i]=1+(j*31+j/257)%251;}int s=socket(2,1,0),o=1;setsockopt(s,1,2,&o,4);struct sockaddr_in d={0};d.sin_family=2;d.sin_port=htons(8099);bind(s,(void*)&d,sizeof d);listen(s,200);for(;;){int k=accept(s,0,0);pthread_t t;pthread_create(&t,0,cl,(void*)(long)k);pthread_detach(t);}}
