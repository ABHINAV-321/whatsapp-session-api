#include <jni.h>
#include <android/log.h>
#include <pthread.h>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <unistd.h>
#include <vector>

// digidem nodejs-mobile Node 24 exports node::Start (no node_start wrapper).
namespace node {
int Start(int argc, char *argv[]);
}

namespace {
// Forward Node stdout/stderr to logcat (tag WA-Bridge-Node). Message bodies
// and tokens are never printed by the worker in release use.
void *logThread(void *arg) {
    int fd = *static_cast<int *>(arg);
    char buf[1024];
    std::string line;
    ssize_t n;
    while ((n = read(fd, buf, sizeof(buf) - 1)) > 0) {
        buf[n] = '\0';
        line += buf;
        size_t pos;
        while ((pos = line.find('\n')) != std::string::npos) {
            __android_log_write(ANDROID_LOG_INFO, "WA-Bridge-Node",
                                line.substr(0, pos).c_str());
            line.erase(0, pos + 1);
        }
    }
    return nullptr;
}

void redirectStdioToLogcat() {
    static bool done = false;
    if (done) return;
    done = true;
    int pipefd[2];
    if (pipe(pipefd) != 0) return;
    dup2(pipefd[1], STDOUT_FILENO);
    dup2(pipefd[1], STDERR_FILENO);
    static int readFd;
    readFd = pipefd[0];
    pthread_t t;
    pthread_create(&t, nullptr, logThread, &readFd);
    pthread_detach(t);
}
}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_in_zenvx_wasession_NodeBridge_startNode(JNIEnv *env, jobject /*thiz*/,
                                             jobjectArray args) {
    redirectStdioToLogcat();
    jsize argc = env->GetArrayLength(args);
    std::vector<std::string> storage;
    storage.reserve(argc);
    for (jsize i = 0; i < argc; i++) {
        auto s = static_cast<jstring>(env->GetObjectArrayElement(args, i));
        const char *utf = env->GetStringUTFChars(s, nullptr);
        storage.emplace_back(utf ? utf : "");
        if (utf) env->ReleaseStringUTFChars(s, utf);
        env->DeleteLocalRef(s);
    }
    std::vector<char *> argv;
    argv.reserve(argc + 1);
    for (auto &s : storage) argv.push_back(s.data());
    argv.push_back(nullptr);
    __android_log_print(ANDROID_LOG_INFO, "WA-Bridge-Node",
                        "starting embedded Node (%d args)", (int)argc);
    int rc = node::Start((int)argc, argv.data());
    __android_log_print(ANDROID_LOG_INFO, "WA-Bridge-Node",
                        "embedded Node exited rc=%d", rc);
    return rc;
}
