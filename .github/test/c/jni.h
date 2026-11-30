typedef struct JNIEnvS *JNIEnv_;
typedef const char *jstring; typedef void *jobject; typedef int jint; typedef double jdouble;
struct Fn { const char *(*GetStringUTFChars)(void*, jstring, void*); void (*ReleaseStringUTFChars)(void*, jstring, const char*); };
typedef const struct Fn *JNIEnv;
#define JNIEXPORT
#define JNICALL
