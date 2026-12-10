"""Build libam_hq_resample.so (Android ARM64) and am_hq_resample.dll (Windows host).

Compiles both libsoxr (0.1.3, cr32/cr64 + fft4g) and our pure-C Kaiser-windowed
sinc polyphase resampler into a single shared library with zero external runtime
dependencies beyond Android libc.so + libm.so.
"""

import argparse
import hashlib
import json
import shutil
import subprocess
from pathlib import Path

HERE = Path(__file__).resolve().parent
STAGE2 = HERE.parent
SOXR_SRC = HERE / "third_party" / "soxr" / "src"

SOXR_FILES = [
    "soxr.c",
    "data-io.c",
    "dbesi0.c",
    "filter.c",
    "fft4g32.c",
    "fft4g64.c",
    "cr.c",
    "cr32.c",
    "cr64.c",
]

ANDROID_HEADERS = {
    "stddef.h": """#pragma once
typedef unsigned long size_t;
typedef long ptrdiff_t;
#define NULL ((void *)0)
#define offsetof(t, m) __builtin_offsetof(t, m)
""",
    "stdint.h": """#pragma once
typedef signed char int8_t;
typedef unsigned char uint8_t;
typedef short int16_t;
typedef unsigned short uint16_t;
typedef int int32_t;
typedef unsigned int uint32_t;
typedef long long int64_t;
typedef unsigned long long uint64_t;
typedef unsigned long uintptr_t;
typedef long intptr_t;
#define INT16_MIN (-32768)
#define INT16_MAX 32767
#define INT32_MIN (-2147483647 - 1)
#define INT32_MAX 2147483647
#define UINT32_MAX 0xffffffffu
#define SIZE_MAX (~(size_t)0)
""",
    "stdbool.h": """#pragma once
#define bool _Bool
#define true 1
#define false 0
""",
    "limits.h": """#pragma once
#define CHAR_BIT 8
#define SCHAR_MIN (-128)
#define SCHAR_MAX 127
#define UCHAR_MAX 255
#define SHRT_MIN (-32768)
#define SHRT_MAX 32767
#define USHRT_MAX 65535
#define INT_MIN (-2147483647 - 1)
#define INT_MAX 2147483647
#define UINT_MAX 0xffffffffu
#define LONG_MIN (-9223372036854775807L - 1L)
#define LONG_MAX 9223372036854775807L
#define ULONG_MAX 0xffffffffffffffffUL
""",
    "float.h": """#pragma once
#define FLT_EPSILON __FLT_EPSILON__
#define DBL_EPSILON __DBL_EPSILON__
#define FLT_MIN __FLT_MIN__
#define FLT_MAX __FLT_MAX__
#define DBL_MIN __DBL_MIN__
#define DBL_MAX __DBL_MAX__
#define FLT_MANT_DIG __FLT_MANT_DIG__
#define DBL_MANT_DIG __DBL_MANT_DIG__
""",
    "stdlib.h": """#pragma once
#include <stddef.h>
typedef struct { int quot; int rem; } div_t;
void *malloc(size_t size);
void *calloc(size_t nmemb, size_t size);
void *realloc(void *ptr, size_t size);
void free(void *ptr);
void abort(void);
#define atexit(fn) (0)
int abs(int x);
long labs(long x);
int atoi(const char *nptr);
char *getenv(const char *name);
div_t div(int numer, int denom);
void qsort(void *base, size_t nmemb, size_t size, int (*compar)(const void *, const void *));
""",
    "string.h": """#pragma once
#include <stddef.h>
void *memcpy(void *dst, const void *src, size_t n);
void *memmove(void *dst, const void *src, size_t n);
void *memset(void *s, int c, size_t n);
int memcmp(const void *s1, const void *s2, size_t n);
size_t strlen(const char *s);
int strcmp(const char *s1, const char *s2);
int strncmp(const char *s1, const char *s2, size_t n);
char *strchr(const char *s, int c);
""",
    "math.h": """#pragma once
#define M_PI 3.14159265358979323846
#define M_LN2 0.69314718055994530942
#define M_LN10 2.30258509299404568402
#define HUGE_VAL __builtin_huge_val()
#define INFINITY __builtin_inff()
#define NAN __builtin_nanf("")
double sin(double x);
double cos(double x);
double tan(double x);
double asin(double x);
double acos(double x);
double atan(double x);
double atan2(double y, double x);
double sinh(double x);
double cosh(double x);
double tanh(double x);
double exp(double x);
double log(double x);
double log10(double x);
double pow(double x, double y);
double sqrt(double x);
double fabs(double x);
double floor(double x);
double ceil(double x);
double fmod(double x, double y);
double rint(double x);
long lrint(double x);
long lrintf(float x);
double round(double x);
float sinf(float x);
float cosf(float x);
float atanf(float x);
float expf(float x);
float logf(float x);
float powf(float x, float y);
float sqrtf(float x);
float fabsf(float x);
float floorf(float x);
float ceilf(float x);
""",
    "assert.h": """#pragma once
#define assert(expr) ((void)0)
""",
    "stdio.h": """#pragma once
#include <stddef.h>
typedef struct __sFILE FILE;
int snprintf(char *str, size_t size, const char *format, ...);
""",
    "stdarg.h": """#pragma once
typedef __builtin_va_list va_list;
#define va_start(ap, last) __builtin_va_start(ap, last)
#define va_end(ap) __builtin_va_end(ap)
#define va_arg(ap, type) __builtin_va_arg(ap, type)
""",
    "time.h": """#pragma once
typedef long time_t;
time_t time(time_t *tloc);
""",
    "errno.h": """#pragma once
int *__errno(void);
#define errno (*__errno())
#define EINTR 4
#define EIO 5
#define ENODEV 19
#define EINVAL 22
#define EPIPE 32
#define ESHUTDOWN 108
""",
    "sys/ioctl.h": """#pragma once
int ioctl(int fd, int request, ...);
""",
    "sys/resource.h": """#pragma once
#define PRIO_PROCESS 0
int setpriority(int which, int who, int prio);
""",
    "unistd.h": """#pragma once
#include <stddef.h>
int usleep(unsigned int usec);
""",
    "pthread.h": """#pragma once
#include <stdint.h>
typedef long pthread_t;
typedef struct { uint64_t __pad[8]; } pthread_mutex_t;
typedef struct { uint64_t __pad[8]; } pthread_cond_t;
typedef struct { uint64_t __pad[8]; } pthread_attr_t;
typedef struct { uint64_t __pad[2]; } pthread_mutexattr_t;
typedef struct { uint64_t __pad[2]; } pthread_condattr_t;
int pthread_create(pthread_t *thread, const pthread_attr_t *attr, void *(*start_routine)(void *), void *arg);
int pthread_join(pthread_t thread, void **retval);
int pthread_mutex_init(pthread_mutex_t *mutex, const pthread_mutexattr_t *attr);
int pthread_mutex_destroy(pthread_mutex_t *mutex);
int pthread_mutex_lock(pthread_mutex_t *mutex);
int pthread_mutex_unlock(pthread_mutex_t *mutex);
int pthread_cond_init(pthread_cond_t *cond, const pthread_condattr_t *attr);
int pthread_cond_destroy(pthread_cond_t *cond);
int pthread_cond_signal(pthread_cond_t *cond);
int pthread_cond_broadcast(pthread_cond_t *cond);
int pthread_cond_wait(pthread_cond_t *cond, pthread_mutex_t *mutex);
""",
}

LIBC_STUB_C = """
#include <stddef.h>
void *malloc(size_t n) { (void)n; return 0; }
void *calloc(size_t a, size_t b) { (void)a; (void)b; return 0; }
void *realloc(void *p, size_t n) { (void)p; (void)n; return 0; }
void free(void *p) { (void)p; }
void abort(void) { for (;;) {} }
int abs(int x) { return x < 0 ? -x : x; }
long labs(long x) { return x < 0 ? -x : x; }
int atoi(const char *s) { (void)s; return 0; }
char *getenv(const char *s) { (void)s; return 0; }
typedef struct { int quot; int rem; } div_t;
div_t div(int a, int b) { div_t r = { a / b, a % b }; return r; }
long time(long *t) { (void)t; return 0; }
void qsort(void *a, size_t b, size_t c, int (*d)(const void *, const void *)) {
    (void)a; (void)b; (void)c; (void)d;
}
void *memcpy(void *a, const void *b, size_t n) { (void)b; (void)n; return a; }
void *memmove(void *a, const void *b, size_t n) { (void)b; (void)n; return a; }
void *memset(void *a, int b, size_t n) { (void)b; (void)n; return a; }
int memcmp(const void *a, const void *b, size_t n) { (void)a; (void)b; (void)n; return 0; }
size_t strlen(const char *s) { (void)s; return 0; }
int strcmp(const char *a, const char *b) { (void)a; (void)b; return 0; }
int strncmp(const char *a, const char *b, size_t n) { (void)a; (void)b; (void)n; return 0; }
char *strchr(const char *s, int c) { (void)s; (void)c; return 0; }
int snprintf(char *s, size_t n, const char *f, ...) { (void)s; (void)n; (void)f; return 0; }
static int g_errno = 0;
int *__errno(void) { return &g_errno; }
int ioctl(int fd, int req, ...) { (void)fd; (void)req; return 0; }
int setpriority(int w, int who, int p) { (void)w; (void)who; (void)p; return 0; }
int usleep(unsigned int u) { (void)u; return 0; }
int pthread_create(long *t, const void *a, void *(*f)(void *), void *arg) { (void)t; (void)a; (void)f; (void)arg; return 0; }
int pthread_join(long t, void **r) { (void)t; (void)r; return 0; }
int pthread_mutex_init(void *m, const void *a) { (void)m; (void)a; return 0; }
int pthread_mutex_destroy(void *m) { (void)m; return 0; }
int pthread_mutex_lock(void *m) { (void)m; return 0; }
int pthread_mutex_unlock(void *m) { (void)m; return 0; }
int pthread_cond_init(void *c, const void *a) { (void)c; (void)a; return 0; }
int pthread_cond_destroy(void *c) { (void)c; return 0; }
int pthread_cond_signal(void *c) { (void)c; return 0; }
int pthread_cond_broadcast(void *c) { (void)c; return 0; }
int pthread_cond_wait(void *c, void *m) { (void)c; (void)m; return 0; }
"""


def find_zig(explicit: Path | None) -> Path:
    if explicit:
        return explicit.resolve()
    found = shutil.which("zig")
    if not found:
        raise RuntimeError("zig is required (winget install zig.zig)")
    return Path(found).resolve()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--zig", type=Path, default=None)
    parser.add_argument("--output", type=Path, default=STAGE2 / "build" / "hq-resample")
    parser.add_argument(
        "--jni-include",
        type=Path,
        default=STAGE2 / "build" / "deps" / "zulu21.54.201-ca-jdk21.0.13.1-win_x64" / "include",
    )
    parser.add_argument(
        "--libm",
        type=Path,
        default=STAGE2 / "build" / "deps" / "android-libm.so",
    )
    args = parser.parse_args()

    zig = find_zig(args.zig)
    out = args.output.resolve()
    out.mkdir(parents=True, exist_ok=True)
    inc = out / "android-inc"
    inc.mkdir(parents=True, exist_ok=True)

    for name, content in ANDROID_HEADERS.items():
        hdr_path = inc / name
        hdr_path.parent.mkdir(parents=True, exist_ok=True)
        hdr_path.write_text(content, encoding="ascii")

    jni_h = (args.jni_include / "jni.h").read_text(encoding="utf-8")
    (inc / "jni.h").write_text(jni_h.replace("#include <stdio.h>", ""), encoding="utf-8")
    (inc / "jni_md.h").write_text(
        "#pragma once\n"
        "#define JNIEXPORT __attribute__((visibility(\"default\")))\n"
        "#define JNIIMPORT\n"
        "#define JNICALL\n"
        "typedef int jint;\n"
        "typedef long long jlong;\n"
        "typedef signed char jbyte;\n",
        encoding="ascii",
    )

    # 1. Build stub libc.so so libam_hq_resample.so records DT_NEEDED: libc.so
    libc_stub_c = out / "libc_stub.c"
    libc_stub_c.write_text(LIBC_STUB_C, encoding="ascii")
    libc_stub_so = out / "libc.so"
    subprocess.run(
        [
            str(zig), "cc", "-target", "aarch64-linux-android",
            "-nostdlib", "-nostdinc", "-I", str(inc),
            "-shared", "-fPIC", "-Wl,-soname,libc.so",
            str(libc_stub_c), "-o", str(libc_stub_so),
        ],
        check=True,
    )

    soxr_sources = [str(SOXR_SRC / name) for name in SOXR_FILES]
    all_sources = [
        str(HERE / "kaiser_resampler.c"),
        str(HERE / "hq_resample_jni.c"),
        str(HERE / "uac2_usbdevfs.c"),
        *soxr_sources,
    ]

    # 2. Build Android ARM64 libam_hq_resample.so
    android_so = out / "libam_hq_resample.so"
    subprocess.run(
        [
            str(zig), "cc", "-target", "aarch64-linux-android",
            "-nostdlib", "-nostdinc", "-fno-stack-protector", "-mno-outline-atomics",
            "-Wl,-z,max-page-size=16384",
            "-shared", "-fPIC", "-O2",
            "-DSOXR_LIB", "-DNDEBUG",
            "-I", str(inc),
            "-I", str(HERE),
            "-I", str(SOXR_SRC),
            "-Wl,-soname,libam_hq_resample.so",
            *all_sources,
            str(libc_stub_so),
            str(args.libm.resolve()),
            "-o", str(android_so),
        ],
        check=True,
    )

    elf = android_so.read_bytes()
    if elf[:4] != b"\x7fELF" or elf[18:20] != b"\xb7\x00":
        raise RuntimeError("libam_hq_resample.so is not an AArch64 ELF binary")

    # 3. Build Windows host am_hq_resample.dll for test-host.ps1
    host_dll = out / "am_hq_resample.dll"
    subprocess.run(
        [
            str(zig), "cc", "-shared", "-O2",
            "-DSOXR_LIB", "-DNDEBUG",
            "-I", str(args.jni_include),
            "-I", str(args.jni_include / "win32"),
            "-I", str(HERE),
            "-I", str(SOXR_SRC),
            *all_sources,
            "-lm",
            "-o", str(host_dll),
        ],
        check=True,
    )

    manifest = {
        "schema": 1,
        "outputs": {
            android_so.name: hashlib.sha256(android_so.read_bytes()).hexdigest(),
            host_dll.name: hashlib.sha256(host_dll.read_bytes()).hexdigest(),
        },
    }
    (out / "hq-resample-build.json").write_text(json.dumps(manifest, indent=2), encoding="utf-8")
    print(f"PASS: built {android_so} ({android_so.stat().st_size} bytes)")
    print(f"PASS: built {host_dll} ({host_dll.stat().st_size} bytes)")


if __name__ == "__main__":
    main()
