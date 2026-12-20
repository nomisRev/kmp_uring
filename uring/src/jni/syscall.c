// Freestanding JNI shim for the two Linux LP64 ABIs. The first two JNI
// arguments (JNIEnv*, jclass) are opaque. Resolve libc in the host process.
extern long syscall(long, ...);
extern int *__errno_location(void);

long Java_uring_Backend_syscall6(void *env, void *cls, long n, long a, long b,
                                long c, long d, long e, long f) {
    long rc = syscall(n, a, b, c, d, e, f);
    return rc == -1 ? -*__errno_location() : rc;
}
