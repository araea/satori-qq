// 知弦的 Zygisk 原生模块。
//
// 这个 .so 由 Zygisk Next 直接加载进 QQ 的每个进程（main / :MSF ...），不带任何 ART hook
// 引擎：全部能力都走 JNI 层。为什么换成这条路：自带 LSPlant 的版本功能完全正常，但人脸验证
// 仍被判失败，而「零动作只注入」的探针能过——被判的正是 hook 引擎自己留下的痕迹（libart
// 内联钩子、可执行 trampoline、生成的 hooker dex）。所以这里一条 ArtMethod 都不改写。
//
// 用到的 JNI 层手段：
//   1. 引导：.so 起来后在独立线程里轮询 android.app.ActivityThread.currentApplication()，
//      拿到 Application 的 classloader。**不需要钩 Instrumentation.callApplicationOnCreate**。
//   2. 加载自己：dex 用 .incbin 嵌在 .so 的 rodata（注入后进程已在应用沙箱里，读不了
//      /data/adb/modules），运行时 InMemoryDexClassLoader 加载。
//   3. 注册自己：模块 .so 不在应用的库搜索路径里，System.loadLibrary 找不到它，所以 native
//      侧自己 RegisterNatives 把 Xp 的入口挂上去。
//   4. 抓会话：QQ 的会话对象不用钩构造器——IKernelService.getWrapperSession() 就是公开接口
//      方法，Java 侧反射直接拿（见 QQClient）。
//   5. 抓回包：QQNT 的裸 SSO 请求只有一条回包路，就是 native 方法
//      IQQNTWrapperSession$CppProxy.native_onSendSSOReply。用 RegisterNatives 换成自己的
//      实现（纯 JNI，不改 ArtMethod）；非本模块的 requestId 再转交原实现——原函数指针从
//      ArtMethod 的 data_ 字段读出来（只读不写，见 InstallSsoHook 里的前后比对）。
//
// 没有 STL、没有第三方依赖：NEEDED 只有 liblog/libdl/libm/libc。
#include <jni.h>
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <link.h>
#include <pthread.h>
#include <stdint.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include <android/log.h>

#include "zygisk.hpp"

#define TAG "Q.Kernel"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

// 由 build.sh 生成的 dex_blob.S 提供（.incbin 进来的 classes.dex）。
extern "C" const uint8_t satori_dex_start[];
extern "C" const uint8_t satori_dex_end[];

// 同一份落盘都在 files/.svc 下（不带模块名，0700），见 src/com/satori/qq/Paths.java。
static const char *kNLogDir = "/data/data/com.tencent.mobileqq/files/.svc";
static const char *kNLogFile = "/data/data/com.tencent.mobileqq/files/.svc/native.log";
static const char *kTarget = "com.tencent.mobileqq";
static const char *kPrimaryData = "/data/user/0/com.tencent.mobileqq";
static const char *kPrimaryDataAlias = "/data/data/com.tencent.mobileqq";
static const char *kXpClass = "com.satori.qq.xp.Xp";
static const char *kSsoClass = "com.tencent.qqnt.kernel.nativeinterface.IQQNTWrapperSession$CppProxy";
static const char *kSsoMethod = "native_onSendSSOReply";
static const char *kSsoSignature =
    "(JJLjava/lang/String;ILjava/lang/String;Lcom/tencent/qqnt/kernel/nativeinterface/MsfRspInfo;)V";
static const char *kSsoCallbackClass = "com.satori.qq.packet.PacketSvc";
static const char *kSsoCallbackMethod = "onNativeSsoReply";
static const char *kSsoCallbackSignature = "(JLjava/lang/String;ILjava/lang/String;Ljava/lang/Object;)Z";

static JavaVM *g_vm = nullptr;
static jclass g_sso_class = nullptr;      // 全局引用
static jclass g_callback_class = nullptr; // 全局引用
static jmethodID g_callback_method = nullptr;
static void *g_orig_sso_reply = nullptr;
static char g_process[256] = {0};
static bool g_bootstrap_started = false;
// 模块目录里的 config.json（模块管理页写的设置）。只能在 preAppSpecialize 里读：那时还拿得到模块目录的句柄，
// 特化之后进程已在 QQ 的沙箱里，/data/adb 下什么都读不了。
static char g_config[16384] = {0};
static char g_hook_info[256] = "not-attempted";
static unsigned long g_sso_calls = 0;    // 进过我们替换实现的次数
static unsigned long g_sso_consumed = 0; // 其中被本模块消费掉的次数

// ---- 痕迹收敛 -------------------------------------------------------------------
//
// 模块不带 ART hook，能写进宿主进程的只有三样：线程名、环境变量、自己的映射权限。这里把
// 三样都按宿主自己的样子收好，并保留一份「最近说了什么」的内存日志——默认不落盘，宿主
// 扫自己的数据目录时看不到任何一条启动记录。

static bool g_verbose_logs = false;
constexpr int kRingLines = 24;
constexpr int kRingWidth = 200;
static char g_ring[kRingLines][kRingWidth];
static int g_ring_next = 0;
static int g_ring_count = 0;
static pthread_mutex_t g_ring_mu = PTHREAD_MUTEX_INITIALIZER;

struct SelfSeal {
    bool found = false;
    unsigned long long base = 0;
    int segments = 0;
    int sealed = 0;
    unsigned long long sealed_bytes = 0;
    int wx_left = 0;
};
static SelfSeal g_self_seal;

static const char *const kFootprintTokens[] = {
    "satori", "zygisk", "magisk", "lsposed", "xposed", "riru", "shamiko", "frida", "/data/adb",
};

static bool HasFootprintToken(const char *text) {
    if (text == nullptr || *text == '\0') return false;
    for (const char *token : kFootprintTokens) {
        const size_t n = strlen(token);
        for (const char *p = text; p && *p; ++p) {
            if (!strncasecmp(p, token, n)) return true;
        }
    }
    return false;
}

static void RingPush(const char *line) {
    pthread_mutex_lock(&g_ring_mu);
    snprintf(g_ring[g_ring_next], kRingWidth, "%s", line ? line : "");
    g_ring_next = (g_ring_next + 1) % kRingLines;
    if (g_ring_count < kRingLines) ++g_ring_count;
    pthread_mutex_unlock(&g_ring_mu);
}

static int ReadWhole(const char *path, char *out, size_t cap) {
    const int fd = open(path, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
    if (fd < 0) return -1;
    size_t used = 0;
    while (used + 1 < cap) {
        const ssize_t n = read(fd, out + used, cap - 1 - used);
        if (n < 0) {
            if (errno == EINTR) continue;
            close(fd);
            return -1;
        }
        if (n == 0) break;
        used += static_cast<size_t>(n);
    }
    out[used] = '\0';
    close(fd);
    return static_cast<int>(used);
}

// 注入框架可能把名字留在环境里；清掉之后宿主读 /proc/self/environ 也看不到。
static void ScrubEnv() {
    char *buffer = static_cast<char *>(malloc(65536));
    if (buffer == nullptr) return;
    if (ReadWhole("/proc/self/environ", buffer, 65536) < 0) {
        free(buffer);
        return;
    }
    for (char *entry = buffer; entry < buffer + 65536 && *entry;) {
        const size_t len = strlen(entry);
        char *eq = strchr(entry, '=');
        if (eq != nullptr && HasFootprintToken(entry)) {
            char name[128];
            const size_t name_len = static_cast<size_t>(eq - entry);
            if (name_len > 0 && name_len < sizeof(name)) {
                memcpy(name, entry, name_len);
                name[name_len] = '\0';
                unsetenv(name);
            }
        }
        entry += len + 1;
    }
    free(buffer);
}

struct MapEntry {
    unsigned long long start;
    unsigned long long end;
    unsigned long long offset;
    char perms[5];
    char path[160];
};

static int ReadMaps(MapEntry *out, int cap) {
    FILE *file = fopen("/proc/self/maps", "re");
    if (file == nullptr) return -1;
    int count = 0;
    char line[512];
    while (count < cap && fgets(line, sizeof(line), file)) {
        unsigned long long start = 0, end = 0, offset = 0;
        char perms[5] = {};
        char path[160] = {};
        const int got = sscanf(line, "%llx-%llx %4s %llx %*s %*s %159[^\n]", &start, &end, perms, &offset, path);
        if (got < 4) continue;
        char *trimmed = path;
        while (*trimmed == ' ' || *trimmed == '\t') ++trimmed;
        if (trimmed != path) memmove(path, trimmed, strlen(trimmed) + 1);
        out[count].start = start;
        out[count].end = end;
        out[count].offset = offset;
        memcpy(out[count].perms, perms, 5);
        memcpy(out[count].path, path, sizeof(path));
        ++count;
    }
    fclose(file);
    return count;
}

static int PermsToProt(const char *perms) {
    int prot = 0;
    if (perms[0] == 'r') prot |= PROT_READ;
    if (perms[1] == 'w') prot |= PROT_WRITE;
    if (perms[2] == 'x') prot |= PROT_EXEC;
    return prot;
}

struct SelfObject {
    bool found = false;
    unsigned long long base = 0;
    const ElfW(Phdr) *phdr = nullptr;
    size_t phnum = 0;
};

static int FindSelfCb(struct dl_phdr_info *info, size_t, void *data) {
    auto *self = static_cast<SelfObject *>(data);
    const unsigned long long addr = reinterpret_cast<unsigned long long>(&FindSelfCb);
    if (info == nullptr || info->dlpi_addr == 0) return 0;
    for (size_t i = 0; i < info->dlpi_phnum; ++i) {
        const ElfW(Phdr) *ph = &info->dlpi_phdr[i];
        if (ph->p_type != PT_LOAD) continue;
        const unsigned long long start = info->dlpi_addr + ph->p_vaddr;
        const unsigned long long end = start + ph->p_memsz;
        if (addr < start || addr >= end) continue;
        self->found = true;
        self->base = info->dlpi_addr;
        self->phdr = info->dlpi_phdr;
        self->phnum = info->dlpi_phnum;
        return 1;
    }
    return 0;
}

// 把「当前可写又可执行」的页降回 ELF 声明的权限，只减不增。找不到自己就什么都不做。
static SelfSeal SealSelf() {
    SelfSeal seal;
    SelfObject self;
    dl_iterate_phdr(FindSelfCb, &self);
    if (!self.found) return seal;
    seal.found = true;
    seal.base = self.base;
    int capacity = 8192;
    int map_count = -1;
    MapEntry *maps = nullptr;
    while (capacity <= 65536) {
        MapEntry *grown = static_cast<MapEntry *>(realloc(maps, sizeof(MapEntry) * capacity));
        if (grown == nullptr) break;
        maps = grown;
        map_count = ReadMaps(maps, capacity);
        if (map_count < capacity) break;
        capacity *= 2;
    }
    if (maps == nullptr || map_count <= 0) {
        free(maps);
        return seal;
    }
    for (size_t i = 0; i < self.phnum; ++i) {
        const ElfW(Phdr) *ph = &self.phdr[i];
        if (ph->p_type != PT_LOAD || ph->p_memsz == 0) continue;
        ++seal.segments;
        const unsigned long long start = self.base + ph->p_vaddr;
        const unsigned long long end = start + ph->p_memsz;
        int desired = 0;
        if (ph->p_flags & PF_R) desired |= PROT_READ;
        if (ph->p_flags & PF_W) desired |= PROT_WRITE;
        if (ph->p_flags & PF_X) desired |= PROT_EXEC;
        for (int m = 0; m < map_count; ++m) {
            const MapEntry &map = maps[m];
            if (!strchr(map.perms, 'w') || !strchr(map.perms, 'x')) continue;
            const unsigned long long from = start > map.start ? start : map.start;
            const unsigned long long to = end < map.end ? end : map.end;
            if (to <= from) continue;
            const int current = PermsToProt(map.perms);
            const int prot = desired & current;
            if (prot == current) continue;
            if (mprotect(reinterpret_cast<void *>(from), to - from, prot) == 0) {
                ++seal.sealed;
                seal.sealed_bytes += to - from;
            }
        }
    }
    const int after = ReadMaps(maps, capacity);
    for (int m = 0; m < after; ++m) {
        const MapEntry &map = maps[m];
        if (!strchr(map.perms, 'w') || !strchr(map.perms, 'x')) continue;
        for (size_t i = 0; i < self.phnum; ++i) {
            const ElfW(Phdr) *ph = &self.phdr[i];
            if (ph->p_type != PT_LOAD || ph->p_memsz == 0) continue;
            const unsigned long long start = self.base + ph->p_vaddr;
            const unsigned long long end = start + ph->p_memsz;
            if (map.start < end && map.end > start) {
                ++seal.wx_left;
                break;
            }
        }
    }
    free(maps);
    return seal;
}

static const char *StealthThreadName() {
    static const char *const kNames[] = {
        "pool-4-thread-1", "pool-5-thread-2", "pool-6-thread-3",
        "pool-7-thread-4", "pool-8-thread-5", "pool-9-thread-6",
    };
    static unsigned next;
    const unsigned index = __atomic_fetch_add(&next, 1, __ATOMIC_RELAXED) % (sizeof(kNames) / sizeof(kNames[0]));
    return kNames[index];
}

static bool JsonBool(const char *json, const char *key) {
    if (json == nullptr) return false;
    char needle[64];
    snprintf(needle, sizeof(needle), "\"%s\"", key);
    const char *at = strstr(json, needle);
    if (at == nullptr) return false;
    const char *colon = strchr(at + strlen(needle), ':');
    if (colon == nullptr) return false;
    ++colon;
    while (*colon == ' ' || *colon == '\t') ++colon;
    return strncmp(colon, "true", 4) == 0;
}

// 在启动线程里调用：此时已在 QQ 的沙箱内，数据目录可读写。
static void StealthInit() {
    ScrubEnv();
    g_self_seal = SealSelf();
    // 默认不落盘：启动记录只在内存里。打开 verbose_logs 才写 native.log，并清掉之前留下的。
    if (g_verbose_logs) return;
    struct stat info{};
    if (!stat(kNLogFile, &info) && S_ISREG(info.st_mode)) unlink(kNLogFile);
}

/**
 * 记一行：先进内存环（/healthz 的 stealth.recent），verbose 时才落盘。
 *
 * 只写 logcat 不够：主缓冲只有 256KiB，QQ 启动时几秒就把它刷掉了，重启后回头再看什么都没有
 * （2026-09-19 首启实测）。但默认落盘本身也是痕迹，所以改成内存 + 显式打开 verbose_logs。
 */
static void NLog(const char *fmt, ...) {
    char buf[512];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    __android_log_print(ANDROID_LOG_INFO, TAG, "%s", buf);
    RingPush(buf);
    if (!g_verbose_logs) return;
    static bool prepared = false;
    if (!prepared) {
        prepared = true;
        mkdir(kNLogDir, 0700);
        struct stat info{};
        if (!stat(kNLogFile, &info) && info.st_size > 64 * 1024) unlink(kNLogFile);
    }
    FILE *f = fopen(kNLogFile, "ae");
    if (f == nullptr) return;
    fprintf(f, "%s\n", buf);
    fclose(f);
}

// 替换 QQ native 方法的函数：必须在取地址之前先行声明。
static void SatoriSsoReply(JNIEnv *env, jobject thiz, jlong native_ref, jlong request_id, jstring cmd, jint result_code,
                           jstring error_msg, jobject info);

// ---- JNI 小工具 -----------------------------------------------------------------

/** 在当前线程拿 JNIEnv；native 线程要自己 attach。 */
static JNIEnv *GetEnv(bool *attached) {
    *attached = false;
    if (g_vm == nullptr) return nullptr;
    JNIEnv *env = nullptr;
    jint r = g_vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (r == JNI_OK) return env;
    if (r == JNI_EDETACHED && g_vm->AttachCurrentThread(&env, nullptr) == JNI_OK) {
        *attached = true;
        return env;
    }
    return nullptr;
}

static void ReleaseEnv(bool attached) {
    if (attached && g_vm != nullptr) g_vm->DetachCurrentThread();
}

/** 用给定 classloader 按名字取类；取不到返回 nullptr（并清掉异常）。 */
static jclass LoadClass(JNIEnv *env, jobject loader, const char *name) {
    if (loader == nullptr) return nullptr;
    jclass loader_cls = env->FindClass("java/lang/ClassLoader");
    if (loader_cls == nullptr) {
        env->ExceptionClear();
        return nullptr;
    }
    jmethodID load_class = env->GetMethodID(loader_cls, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
    if (load_class == nullptr) {
        env->ExceptionClear();
        return nullptr;
    }
    jstring n = env->NewStringUTF(name);
    auto cls = static_cast<jclass>(env->CallObjectMethod(loader, load_class, n));
    env->DeleteLocalRef(n);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return nullptr;
    }
    return cls;
}

// hidden API 豁免是反作弊最容易读到的一条「装过框架」证据。本模块反射的全是 QQ 自己的类
// （应用类不受 hidden API 限制），所以这里一条都不设，只把宿主当前的列表读出来供 /healthz
// 核对：正常应该是空的；非空说明别的框架在这个进程里动过手。
static void JsonEscapeAppend(char *out, size_t cap, size_t *used, const char *text) {
    if (text == nullptr) return;
    for (const char *p = text; *p && *used + 2 < cap; ++p) {
        unsigned char c = static_cast<unsigned char>(*p);
        if (c == '"' || c == '\\') {
            out[(*used)++] = '\\';
            out[(*used)++] = static_cast<char>(c);
        } else if (c < 0x20) {
            out[(*used)++] = ' ';
        } else {
            out[(*used)++] = static_cast<char>(c);
        }
    }
    out[*used] = '\0';
}

static void HiddenApiExemptions(JNIEnv *env, char *out, size_t cap) {
    out[0] = '\0';
    size_t used = 0;
    out[0] = '\0';
    jclass vm_runtime = env->FindClass("dalvik/system/VMRuntime");
    if (vm_runtime == nullptr) {
        env->ExceptionClear();
        return;
    }
    jmethodID get_runtime = env->GetStaticMethodID(vm_runtime, "getRuntime", "()Ldalvik/system/VMRuntime;");
    jmethodID get_list = env->GetMethodID(vm_runtime, "getHiddenApiExemptions", "()[Ljava/lang/String;");
    if (get_runtime == nullptr || get_list == nullptr) {
        env->ExceptionClear();
        return;
    }
    jobject runtime = env->CallStaticObjectMethod(vm_runtime, get_runtime);
    auto list = static_cast<jobjectArray>(env->CallObjectMethod(runtime, get_list));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return;
    }
    if (list == nullptr) return;
    const jsize count = env->GetArrayLength(list);
    for (jsize i = 0; i < count; ++i) {
        auto item = static_cast<jstring>(env->GetObjectArrayElement(list, i));
        if (item == nullptr) continue;
        const char *text = env->GetStringUTFChars(item, nullptr);
        if (text != nullptr) {
            if (used > 0 && used + 2 < cap) out[used++] = ',';
            JsonEscapeAppend(out, cap, &used, text);
            env->ReleaseStringUTFChars(item, text);
        }
        env->DeleteLocalRef(item);
    }
    env->DeleteLocalRef(list);
    env->DeleteLocalRef(runtime);
    env->DeleteLocalRef(vm_runtime);
}

/**
 * 轮询宿主的 Application。
 *
 * 这就是「不用钩子也能引导」的那一步：0.22.0 的 Instrumentation.callApplicationOnCreate
 * 钩子只是当时拿 classloader 的手段，而 ActivityThread 上本来就有公开静态方法一直返回它。
 * 三条路依次退：currentApplication() → currentActivityThread().getApplication() → 读
 * mInitialApplication 字段。
 */
static jobject CurrentApplicationOnce(JNIEnv *env, jclass at_cls, jmethodID current_app, jmethodID current_at,
                                      jmethodID get_app, jfieldID initial_app) {
    if (current_app != nullptr) {
        jobject a = env->CallStaticObjectMethod(at_cls, current_app);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        } else if (a != nullptr)
            return a;
    }
    jobject at = nullptr;
    if (current_at != nullptr) {
        at = env->CallStaticObjectMethod(at_cls, current_at);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            at = nullptr;
        }
    }
    if (at != nullptr) {
        if (get_app != nullptr) {
            jobject a = env->CallObjectMethod(at, get_app);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
            } else if (a != nullptr)
                return a;
        }
        if (initial_app != nullptr) {
            jobject a = env->GetObjectField(at, initial_app);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
            } else if (a != nullptr)
                return a;
        }
    }
    return nullptr;
}

static jobject WaitForApplication(JNIEnv *env, int timeout_ms) {
    jclass at_cls = env->FindClass("android/app/ActivityThread");
    if (at_cls == nullptr) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        return nullptr;
    }
    jmethodID current_app = env->GetStaticMethodID(at_cls, "currentApplication", "()Landroid/app/Application;");
    env->ExceptionClear();
    jmethodID current_at = env->GetStaticMethodID(at_cls, "currentActivityThread", "()Landroid/app/ActivityThread;");
    env->ExceptionClear();
    jmethodID get_app = env->GetMethodID(at_cls, "getApplication", "()Landroid/app/Application;");
    env->ExceptionClear();
    jfieldID initial_app = env->GetFieldID(at_cls, "mInitialApplication", "Landroid/app/Application;");
    env->ExceptionClear();
    if (current_app == nullptr && current_at == nullptr) {
        LOGE("ActivityThread has no currentApplication/currentActivityThread");
        return nullptr;
    }
    for (int waited = 0; waited < timeout_ms; waited += 20) {
        jobject app = CurrentApplicationOnce(env, at_cls, current_app, current_at, get_app, initial_app);
        if (app != nullptr) return app;
        usleep(20 * 1000);
    }
    return nullptr;
}

static jobject HostLoaderFromApplication(JNIEnv *env, jobject app) {
    jclass context_cls = env->FindClass("android/content/Context");
    jmethodID get_loader = env->GetMethodID(context_cls, "getClassLoader", "()Ljava/lang/ClassLoader;");
    if (get_loader == nullptr) {
        env->ExceptionClear();
        return nullptr;
    }
    jobject loader = env->CallObjectMethod(app, get_loader);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return nullptr;
    }
    return loader;
}

static jobject MakeEmbeddedLoader(JNIEnv *env, jobject parent) {
    const auto *begin = satori_dex_start;
    size_t size = static_cast<size_t>(satori_dex_end - satori_dex_start);
    if (size == 0) {
        LOGE("embedded dex is empty");
        return nullptr;
    }
    jobject buffer = env->NewDirectByteBuffer(const_cast<uint8_t *>(begin), size);
    if (buffer == nullptr) {
        LOGE("NewDirectByteBuffer failed");
        return nullptr;
    }
    jclass loader_cls = env->FindClass("dalvik/system/InMemoryDexClassLoader");
    if (loader_cls == nullptr) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        return nullptr;
    }
    jmethodID ctor = env->GetMethodID(loader_cls, "<init>", "(Ljava/nio/ByteBuffer;Ljava/lang/ClassLoader;)V");
    if (ctor == nullptr) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        return nullptr;
    }
    jobject loader = env->NewObject(loader_cls, ctor, buffer, parent);
    if (loader == nullptr) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        return nullptr;
    }
    return loader;
}

// ---- native_onSendSSOReply 的替换 -------------------------------------------------

/**
 * 在 ArtMethod 里找 data_（native 方法里存的 JNI 函数指针）。
 *
 * 不写死字段偏移，靠两条特征一起认：值必须落在一段可执行的映射里，而且不在 libart（那里是
 * 通用 JNI trampoline 的地址）也不在本模块自己的 .so 里。
 */
static bool MappingOf(const void *p, bool *exec, char *path, size_t path_size) {
    if (path_size > 0) path[0] = '\0';
    if (p == nullptr) return false;
    FILE *f = fopen("/proc/self/maps", "re");
    if (f == nullptr) return false;
    char line[1024];
    auto target = reinterpret_cast<uintptr_t>(p);
    bool found = false;
    while (fgets(line, sizeof(line), f) != nullptr) {
        uintptr_t start = 0, end = 0;
        char perms[8] = {0};
        if (sscanf(line, "%lx-%lx %7s", &start, &end, perms) != 3) continue;
        if (target < start || target >= end) continue;
        *exec = perms[2] == 'x';
        // 路径在第 6 个字段之后；找不到就留空（匿名映射）。
        const char *sp = strchr(line, ' ');
        for (int i = 0; sp != nullptr && i < 4; i++) sp = strchr(sp + 1, ' ');
        if (sp != nullptr) {
            while (*sp == ' ') sp++;
            snprintf(path, path_size, "%s", sp);
            size_t n = strlen(path);
            while (n > 0 && (path[n - 1] == '\n' || path[n - 1] == ' ')) path[--n] = '\0';
        }
        found = true;
        break;
    }
    fclose(f);
    return found;
}

static bool IsExecutableAddress(const void *p) {
    bool exec = false;
    return MappingOf(p, &exec, nullptr, 0) && exec;
}

/**
 * 原实现必须在**某个第三方 .so**里。
 *
 * 我们装钩子的时机可能早于 QQ 原生库注册这块 JNI：那时 data_ 里放的还是 ART 的解析存根
 * （落在 /system 或 boot.oat 里），把它当成原实现去调，存根会把调用派回方法自己的 JNI 入口
 * ——也就是我们，于是两边互相递归，每秒几百万次把 CPU 打满（2026-09-19 实测）。
 */
static bool LooksLikeThirdPartyJni(void *p, char *path, size_t path_size) {
    bool exec = false;
    if (!MappingOf(p, &exec, path, path_size) || !exec) return false;
    if (path[0] == '\0') return false; // 匿名映射：说不清是谁的，不装
    if (strstr(path, "/system/") != nullptr) return false;
    if (strstr(path, "/apex/") != nullptr) return false;
    if (strstr(path, ".oat") != nullptr) return false;
    return strstr(path, ".so") != nullptr;
}

static int FindJniEntrySlot(uintptr_t *words, int kWords, void **out, char *path, size_t path_size) {
    for (int i = 0; i < kWords; ++i) {
        auto *p = reinterpret_cast<void *>(words[i]);
        char candidate[512];
        if (!LooksLikeThirdPartyJni(p, candidate, sizeof(candidate))) continue;
        if (strstr(candidate, "libsatori") != nullptr) continue;
        *out = p;
        snprintf(path, path_size, "%s", candidate);
        return i;
    }
    return -1;
}

/**
 * 装 SSO 回包的拦截。
 *
 * RegisterNatives 不给旧函数指针，所以先自己把原实现读出来：在 ArtMethod 里认出 data_
 * （见 {@link FindJniEntrySlot}），认不出来就**不注册**——装了却转交不了原实现会把 QQ 自己
 * 的 SSO 回包全丢掉。注册完再验一次那个字是不是变成了自己的函数地址，不是就用原指针原样
 * 注册回去。
 */
static bool InstallSsoHook(JNIEnv *env, jobject moduleLoader, jobject qqLoader) {
    jclass cpp = qqLoader != nullptr ? LoadClass(env, qqLoader, kSsoClass) : nullptr;
    if (cpp == nullptr) cpp = LoadClass(env, moduleLoader, kSsoClass);
    if (cpp == nullptr) {
        snprintf(g_hook_info, sizeof(g_hook_info), "failed: cannot load %s", kSsoClass);
        NLog("%s", g_hook_info);
        return false;
    }
    jclass cb = LoadClass(env, moduleLoader, kSsoCallbackClass);
    if (cb == nullptr) cb = LoadClass(env, qqLoader, kSsoCallbackClass);
    if (cb == nullptr) {
        snprintf(g_hook_info, sizeof(g_hook_info), "failed: cannot load %s", kSsoCallbackClass);
        NLog("%s", g_hook_info);
        return false;
    }
    jmethodID cb_method = env->GetStaticMethodID(cb, kSsoCallbackMethod, kSsoCallbackSignature);
    if (cb_method == nullptr) {
        env->ExceptionClear();
        snprintf(g_hook_info, sizeof(g_hook_info), "failed: no callback %s", kSsoCallbackMethod);
        NLog("%s", g_hook_info);
        return false;
    }

    jmethodID mid = env->GetMethodID(cpp, kSsoMethod, kSsoSignature);
    if (mid == nullptr) {
        env->ExceptionClear();
        snprintf(g_hook_info, sizeof(g_hook_info), "failed: no %s in QQ", kSsoMethod);
        NLog("%s", g_hook_info);
        return false;
    }

    auto *words = reinterpret_cast<uintptr_t *>(mid);
    constexpr int kWords = 8;

    void *orig = nullptr;
    char lib[512] = {0};
    int slot = FindJniEntrySlot(words, kWords, &orig, lib, sizeof(lib));
    if (slot < 0) {
        snprintf(g_hook_info, sizeof(g_hook_info),
                 "failed: no third-party jni entry in ArtMethod (natives not registered yet?)");
        NLog("%s", g_hook_info);
        return false;
    }

    JNINativeMethod method{kSsoMethod, const_cast<char *>(kSsoSignature), reinterpret_cast<void *>(&SatoriSsoReply)};
    if (env->RegisterNatives(cpp, &method, 1) != JNI_OK) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        snprintf(g_hook_info, sizeof(g_hook_info), "failed: RegisterNatives rejected");
        NLog("%s", g_hook_info);
        return false;
    }
    if (words[slot] != reinterpret_cast<uintptr_t>(&SatoriSsoReply)) {
        JNINativeMethod back{kSsoMethod, const_cast<char *>(kSsoSignature), orig};
        env->RegisterNatives(cpp, &back, 1);
        env->ExceptionClear();
        snprintf(g_hook_info, sizeof(g_hook_info), "failed: slot %d did not take our fn", slot);
        NLog("%s", g_hook_info);
        return false;
    }

    g_callback_class = static_cast<jclass>(env->NewGlobalRef(cb));
    g_callback_method = cb_method;
    g_orig_sso_reply = orig;
    g_sso_class = static_cast<jclass>(env->NewGlobalRef(cpp));
    snprintf(g_hook_info, sizeof(g_hook_info), "installed slot=%d orig=%p in %s", slot, orig, lib);
    NLog("%s jni entry at slot %d: %p in %s", kSsoMethod, slot, orig, lib);
    return true;
}

/** Xp.nativeSsoHookInfo()：healthz 用，不用翻 logcat。 */
static jstring NativeSsoHookInfo(JNIEnv *env, jclass) {
    char buf[320];
    snprintf(buf, sizeof(buf), "%s calls=%lu consumed=%lu", g_hook_info,
             __atomic_load_n(&g_sso_calls, __ATOMIC_RELAXED), __atomic_load_n(&g_sso_consumed, __ATOMIC_RELAXED));
    return env->NewStringUTF(buf);
}

/** Xp.nativeHiddenApiExemptions()：宿主当前的 hidden API 豁免清单（读不到就是空串）。 */
static jstring NativeHiddenApiExemptions(JNIEnv *env, jclass) {
    char list[1024];
    HiddenApiExemptions(env, list, sizeof(list));
    return env->NewStringUTF(list);
}

/**
 * Xp.nativeStealthInfo()：native 侧的痕迹自检。
 *
 * 只报事实：自身 ELF 段有没有收敛、最近说了什么（内存环）、hidden API 豁免清单、是否 verbose。
 * maps/线程/宿主目录的名字由 Java 侧的 Stealth 补全。
 */
static jstring NativeStealthInfo(JNIEnv *env, jclass) {
    char ring[kRingLines][kRingWidth];
    int lines = 0;
    int start = 0;
    pthread_mutex_lock(&g_ring_mu);
    lines = g_ring_count;
    start = (g_ring_count < kRingLines) ? 0 : g_ring_next;
    for (int i = 0; i < lines; ++i) {
        memcpy(ring[i], g_ring[(start + i) % kRingLines], kRingWidth);
        ring[i][kRingWidth - 1] = '\0';
    }
    pthread_mutex_unlock(&g_ring_mu);

    char hidden[1024];
    HiddenApiExemptions(env, hidden, sizeof(hidden));

    char out[8192];
    size_t used = 0;
    out[0] = '\0';
    auto append = [&](const char *text) { JsonEscapeAppend(out, sizeof(out), &used, text); };
    auto raw = [&](const char *text) {
        if (!text) return;
        for (const char *p = text; *p && used + 1 < sizeof(out); ++p) out[used++] = *p;
        out[used] = '\0';
    };
    raw("{\"verbose\":");
    raw(g_verbose_logs ? "true" : "false");
    raw(",\"log\":");
    raw(g_verbose_logs ? "\"file\"" : "\"memory\"");
    raw(",\"sealed\":{\"found\":");
    raw(g_self_seal.found ? "true" : "false");
    raw(",\"segments\":");
    char number[64];
    snprintf(number, sizeof(number), "%d", g_self_seal.segments);
    raw(number);
    raw(",\"sealed\":");
    snprintf(number, sizeof(number), "%d", g_self_seal.sealed);
    raw(number);
    raw(",\"sealed_bytes\":");
    snprintf(number, sizeof(number), "%llu", g_self_seal.sealed_bytes);
    raw(number);
    raw(",\"wx_left\":");
    snprintf(number, sizeof(number), "%d", g_self_seal.wx_left);
    raw(number);
    raw("},\"hidden_api\":\"");
    append(hidden);
    raw("\",\"recent\":[");
    for (int i = 0; i < lines; ++i) {
        if (i) raw(",");
        raw("\"");
        append(ring[i]);
        raw("\"");
    }
    raw("]}");
    return env->NewStringUTF(out);
}

/** 把回包交给 Java 侧；返回 true 表示本模块已经消费掉，不要再喂给 QQ 原生会话。 */
static thread_local bool g_in_sso_reply = false;

static void SatoriSsoReply(JNIEnv *env, jobject thiz, jlong native_ref, jlong request_id, jstring cmd, jint result_code,
                           jstring error_msg, jobject info) {
    // 重入护栏：如果被换掉的那个入口本来就指向「派回方法自身」的存根，转交原实现会再进到这里。
    // 没有这道闸就是每秒几百万次的互相递归（实测过）。重入直接返回。
    if (g_in_sso_reply) return;
    g_in_sso_reply = true;
    __atomic_add_fetch(&g_sso_calls, 1, __ATOMIC_RELAXED);
    if (g_callback_method != nullptr) {
        jboolean consumed = env->CallStaticBooleanMethod(g_callback_class, g_callback_method, request_id, cmd,
                                                         result_code, error_msg, info);
        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
        } else if (consumed == JNI_TRUE) {
            __atomic_add_fetch(&g_sso_consumed, 1, __ATOMIC_RELAXED);
            g_in_sso_reply = false;
            return;
        }
    }
    if (g_orig_sso_reply != nullptr) {
        using OrigFn = void (*)(JNIEnv *, jobject, jlong, jlong, jstring, jint, jstring, jobject);
        reinterpret_cast<OrigFn>(g_orig_sso_reply)(env, thiz, native_ref, request_id, cmd, result_code, error_msg,
                                                   info);
    }
    g_in_sso_reply = false;
}

/** Xp.nativeInstallSsoHook(ClassLoader moduleLoader, ClassLoader qqLoader)：幂等。 */
static jboolean NativeInstallSsoHook(JNIEnv *env, jclass, jobject loader, jobject qqLoader) {
    if (g_orig_sso_reply != nullptr) return JNI_TRUE; // 幂等
    return InstallSsoHook(env, loader, qqLoader) ? JNI_TRUE : JNI_FALSE;
}

// ---- 引导 ------------------------------------------------------------------------

static bool StartJava(JNIEnv *env, jobject loader, jobject host, jobject app, const char *process) {
    jclass boot = LoadClass(env, loader, "com.satori.qq.Boot");
    if (boot == nullptr) {
        LOGE("com.satori.qq.Boot not found in the embedded dex");
        return false;
    }
    jmethodID start = env->GetStaticMethodID(
        boot, "start",
        "(Ljava/lang/String;Ljava/lang/ClassLoader;Ljava/lang/String;Landroid/app/Application;)V");
    if (start == nullptr) {
        LOGE("Boot.start(String, ClassLoader, String, Application) not found");
        return false;
    }

    jclass xp = LoadClass(env, loader, kXpClass);
    if (xp == nullptr) {
        LOGE("Xp class not found");
        return false;
    }
    static const JNINativeMethod kXpMethods[] = {
        {"nativeInstallSsoHook", "(Ljava/lang/ClassLoader;Ljava/lang/ClassLoader;)Z", reinterpret_cast<void *>(&NativeInstallSsoHook)},
        {"nativeSsoHookInfo", "()Ljava/lang/String;", reinterpret_cast<void *>(&NativeSsoHookInfo)},
        {"nativeStealthInfo", "()Ljava/lang/String;", reinterpret_cast<void *>(&NativeStealthInfo)},
        {"nativeHiddenApiExemptions", "()Ljava/lang/String;", reinterpret_cast<void *>(&NativeHiddenApiExemptions)},
    };
    if (env->RegisterNatives(xp, kXpMethods, 4) != JNI_OK) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        LOGE("RegisterNatives(Xp) failed");
        return false;
    }

    jstring proc = env->NewStringUTF(process);
    jstring config = g_config[0] ? env->NewStringUTF(g_config) : nullptr;
    env->CallStaticVoidMethod(boot, start, proc, host, config, app);
    env->DeleteLocalRef(proc);
    if (config != nullptr) env->DeleteLocalRef(config);
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        return false;
    }
    LOGI("Boot.start(%s) returned", process);
    return true;
}

static void *BootstrapThread(void *) {
    // 线程名从 /proc/<pid>/task/*/comm 读得到；不取默认名（会继承 zygote），用宿主里遍地都是的池名。
    pthread_setname_np(pthread_self(), StealthThreadName());
    bool attached = false;
    JNIEnv *env = GetEnv(&attached);
    if (env == nullptr) {
        LOGE("cannot attach bootstrap thread");
        return nullptr;
    }

    // 环境变量、自身 RWX 与落盘日志在这一步收敛；之后才启动 Java 侧。
    StealthInit();

    // ActivityThread 的那几个入口都用 JNI 调（GetStaticMethodID / CallStaticObjectMethod），
    // 不经过 Java 反射，也就完全不需要 setHiddenApiExemptions。
    jobject app = WaitForApplication(env, 120000);
    if (app == nullptr) {
        NLog("Application never appeared");
        ReleaseEnv(attached);
        return nullptr;
    }
    NLog("application ready in %s", g_process);

    jobject host = HostLoaderFromApplication(env, app);
    if (host == nullptr) {
        NLog("no host classloader");
        ReleaseEnv(attached);
        return nullptr;
    }
    NLog("host classloader captured");

    // 内嵌 dex 的父加载器就用宿主的：这样模块自己的 Java 代码可以直接按名字引用 QQ 的类，
    // 也让 native 侧 loadClass 一次就能同时找到两边的类。
    jobject loader = MakeEmbeddedLoader(env, host);
    if (loader == nullptr) {
        NLog("cannot create embedded dex loader");
        ReleaseEnv(attached);
        return nullptr;
    }

    NLog("StartJava(%s)", g_process);
    StartJava(env, loader, host, app, g_process);
    ReleaseEnv(attached);
    return nullptr;
}

static bool StringEquals(JNIEnv *env, jstring value, const char *expected, const char *alias = nullptr) {
    if (value == nullptr || env->ExceptionCheck()) return false;
    const char *text = env->GetStringUTFChars(value, nullptr);
    if (text == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return false;
    }
    const bool match = !strcmp(text, expected) || (alias != nullptr && !strcmp(text, alias));
    env->ReleaseStringUTFChars(value, text);
    return match;
}

class SatoriModule : public zygisk::ModuleBase {
public:
    void onLoad(zygisk::Api *api, JNIEnv *env) override {
        api_ = api;
        env_ = env;
        if (env != nullptr) env->GetJavaVM(&g_vm);
    }

    // 只注入 QQ 主进程、只注入 Android 主用户。
    //
    // 从 0.57.0 起不再进 :MSF / :qzone / :peak 等子进程：那套能力（会话、SSO 回包、通知、
    // 保活）本来就只有主进程在用，多注入一个进程只是多一处可被扫到的映射与线程。
    //
    // PROCESS_ON_DENYLIST 只说明「这个进程在加载器的名单里」，不代表加载器没执行策略：
    // Zygisk Next / KernelSU 已经决定要不要把模块递进来。过去在这里再拒绝一次，QQ 被加进
    // 名单后就再也起不来服务（2026-12-11 实测：重启后 deny=1，端口消失，而机器上并没有
    // 任何模块级错误日志）。与 satori-wx 保持一致：既然回调到了，就按主进程/主用户条件判断，
    // 名单是否生效交给加载器。
    void preAppSpecialize(zygisk::AppSpecializeArgs *args) override {
        const bool denylisted = api_ != nullptr && (api_->getFlags() & zygisk::PROCESS_ON_DENYLIST);
        if (args != nullptr && env_ != nullptr) {
            const char *n = args->nice_name ? env_->GetStringUTFChars(args->nice_name, nullptr) : nullptr;
            const char *d = args->app_data_dir ? env_->GetStringUTFChars(args->app_data_dir, nullptr) : nullptr;
            LOGE("pre uid=%d child=%d deny=%d name=%s data=%s", args->uid,
                 args->is_child_zygote != nullptr && *args->is_child_zygote, denylisted ? 1 : 0,
                 n ? n : "(null)", d ? d : "(null)");
            if (n) env_->ReleaseStringUTFChars(args->nice_name, n);
            if (d) env_->ReleaseStringUTFChars(args->app_data_dir, d);
        }
        const bool target = args != nullptr && env_ != nullptr && args->uid >= 10000 &&
                            args->uid < 20000 && !(args->is_child_zygote != nullptr && *args->is_child_zygote) &&
                            StringEquals(env_, args->nice_name, kTarget) &&
                            StringEquals(env_, args->app_data_dir, kPrimaryData, kPrimaryDataAlias);
        if (!target) {
            if (api_ != nullptr) api_->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
            return;
        }
        snprintf(g_process, sizeof(g_process), "%s", kTarget);
        ReadModuleConfig();
        g_verbose_logs = JsonBool(g_config, "verbose_logs");
    }

    void postAppSpecialize(const zygisk::AppSpecializeArgs *) override {
        if (g_process[0] == '\0' || g_bootstrap_started) return;
        g_bootstrap_started = true;
        pthread_t t;
        if (pthread_create(&t, nullptr, BootstrapThread, nullptr) == 0) {
            pthread_detach(t);
            LOGI("bootstrap thread started for %s", g_process);
        } else {
            LOGE("cannot start bootstrap thread");
        }
    }

private:
    /** 读模块目录里的 config.json；没有、读不全或超过缓冲区都当没有（Java 侧退回旧的配置路径与默认值）。 */
    void ReadModuleConfig() {
        const int dir = api_ == nullptr ? -1 : api_->getModuleDir();
        const int fd = dir >= 0 ? openat(dir, "config.json", O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK) : -1;
        size_t used = 0;
        bool ok = fd >= 0;
        while (ok) {
            ssize_t n = read(fd, g_config + used, sizeof(g_config) - 1 - used);
            if (n < 0)
                ok = false;
            else if (n == 0)
                break;
            else if ((used += static_cast<size_t>(n)) >= sizeof(g_config) - 1)
                ok = false;
        }
        g_config[ok ? used : 0] = '\0';
        if (fd >= 0) close(fd);
        if (dir >= 0) close(dir);
    }

    zygisk::Api *api_ = nullptr;
    JNIEnv *env_ = nullptr;
};

REGISTER_ZYGISK_MODULE(SatoriModule)
