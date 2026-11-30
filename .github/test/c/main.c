#include "jni.h"
#include <stdio.h>
static const char *g(void*e,jstring s,void*x){return s;}
static void r(void*e,jstring s,const char*c){}
static struct Fn fn={g,r};
jint Java_com_example_ov_ReportActivity_analyze(JNIEnv *env, jobject thiz, jstring jpath, jstring jout);
int main(int c,char**v){JNIEnv e=&fn; return Java_com_example_ov_ReportActivity_analyze(&e,0,v[1],v[2])?0:1;}
