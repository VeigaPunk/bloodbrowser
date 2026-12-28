/* Loaded into the engine before anything else runs.
 *
 * Android's app sandbox answers system calls it does not know with SIGSYS, which ends the
 * process. glibc and the engine expect ENOSYS and carry on without the call, so this turns
 * one into the other. Calls that only have an older name here are made under the new one.
 *
 * Freestanding on purpose: no libc, so one source builds for every CPU without a sysroot. */

typedef unsigned long ul;
typedef struct { int signo, error, code, pad; void *addr; int nr; unsigned arch; } info_t;

#define ENOSYS 38
#define SIGSYS 31
#define AT_FDCWD (-100L)
#define SA_SIGINFO 4ul
#define SA_NODEFER 0x40000000ul
#define SA_RESTART 0x10000000ul
#define SA_ONSTACK 0x08000000ul

struct ksa { void *handler; ul flags; void *restorer; ul mask; };

#if defined(__x86_64__)
#define SA_RESTORER 0x04000000ul
/* ucontext_t: flags, link, stack (3 words), then the registers in this order. */
enum { R8, R9, R10, R11, R12, R13, R14, R15, RDI, RSI, RBP, RBX, RDX, RAX, RCX, RSP, RIP };
#define REGS(uc) ((long *)((ul *)(uc) + 5))

static long call(long n, long a, long b, long c, long d, long e, long f) {
    long r;
    register long r10 __asm__("r10") = d;
    register long r8 __asm__("r8") = e;
    register long r9 __asm__("r9") = f;
    __asm__ volatile("syscall" : "=a"(r) : "a"(n), "D"(a), "S"(b), "d"(c), "r"(r10), "r"(r8), "r"(r9)
                     : "rcx", "r11", "memory");
    return r;
}

__attribute__((naked, used)) static void restore(void) {
    __asm__("mov $15, %eax\n syscall");
}

static void trapped(int sig, info_t *info, void *uc) {
    long *g = REGS(uc), a = g[RDI], b = g[RSI], c = g[RDX], d = g[R10], r = -ENOSYS;
    (void)sig;
    switch (info->nr) {
    case 4:   r = call(262, AT_FDCWD, a, b, 0, 0, 0); break;           /* stat */
    case 6:   r = call(262, AT_FDCWD, a, b, 0x100, 0, 0); break;       /* lstat */
    case 7:   {                                                        /* poll */
        long t[2] = { c / 1000, (c % 1000) * 1000000 };
        r = call(271, a, b, (int)c < 0 ? 0 : (long)t, 0, 8, 0);
        break;
    }
    case 21:  r = call(269, AT_FDCWD, a, b, 0, 0, 0); break;           /* access */
    case 22:  r = call(293, a, 0, 0, 0, 0, 0); break;                  /* pipe */
    case 33:  r = a == b ? a : call(292, a, b, 0, 0, 0, 0); break;     /* dup2 */
    case 82:  r = call(264, AT_FDCWD, a, AT_FDCWD, b, 0, 0); break;    /* rename */
    case 83:  r = call(258, AT_FDCWD, a, b, 0, 0, 0); break;           /* mkdir */
    case 84:  r = call(263, AT_FDCWD, a, 0x200, 0, 0, 0); break;       /* rmdir */
    case 87:  r = call(263, AT_FDCWD, a, 0, 0, 0, 0); break;           /* unlink */
    case 88:  r = call(266, a, AT_FDCWD, b, 0, 0, 0); break;           /* symlink */
    case 90:  r = call(268, AT_FDCWD, a, b, 0, 0, 0); break;           /* chmod */
    case 213: r = call(291, 0, 0, 0, 0, 0, 0); break;                  /* epoll_create */
    case 232: r = call(281, a, b, c, d, 0, 8); break;                  /* epoll_wait */
    case 284: r = call(290, a, 0, 0, 0, 0, 0); break;                  /* eventfd */
    case 439: r = call(269, a, b, c, 0, 0, 0); break;                  /* faccessat2 */
    }
    g[RAX] = r;
}

static void install(void) {
    struct ksa s = { (void *)trapped, SA_SIGINFO | SA_NODEFER | SA_RESTART | SA_ONSTACK | SA_RESTORER, (void *)restore, 0 };
    ul unblock = 1ul << (SIGSYS - 1);
    call(13, SIGSYS, (long)&s, 0, 8, 0, 0);
    call(14, 1, (long)&unblock, 0, 8, 0, 0);
}

#elif defined(__aarch64__)
static long call(long n, long a, long b, long c, long d) {
    register long x8 __asm__("x8") = n;
    register long x0 __asm__("x0") = a;
    register long x1 __asm__("x1") = b;
    register long x2 __asm__("x2") = c;
    register long x3 __asm__("x3") = d;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3) : "memory", "cc");
    return x0;
}

/* ucontext_t: flags, link, stack (3 words), signal mask padded to 1024 bits, then aligned to
 * 16: fault address, x0..x30. */
static void trapped(int sig, info_t *info, void *uc) {
    long *x = (long *)((char *)uc + 184), r = -ENOSYS;
    (void)sig;
    if (info->nr == 439) r = call(48, x[0], x[1], x[2], 0); /* faccessat2 */
    x[0] = r;
}

static void install(void) {
    struct ksa s = { (void *)trapped, SA_SIGINFO | SA_NODEFER | SA_RESTART | SA_ONSTACK, 0, 0 };
    ul unblock = 1ul << (SIGSYS - 1);
    call(134, SIGSYS, (long)&s, 0, 8);
    call(135, 1, (long)&unblock, 0, 8);
}
#else
#error "unsupported CPU"
#endif

/* Files a Linux system has and Android keeps elsewhere: the app puts them in sys/ of the
 * engine's working directory. Everything else opens as asked. */

extern int *__errno_location(void);

static const char *after(const char *path, const char *prefix) {
    while (*prefix) if (*path++ != *prefix++) return 0;
    return path;
}

static const char *const moved[][2] = {
    {"/etc/ssl/certs/ca-certificates.crt", "sys/ca.pem"},
    {"/etc/fonts/fonts.conf", "sys/fonts.conf"},
    {"/etc/resolv.conf", "sys/resolv.conf"},
    {"/usr/share/zoneinfo/", "sys/zoneinfo/"},
};

static int opened(long dir, const char *path, int flags, int mode) {
    char other[128];
    long r;
    for (unsigned i = 0; i < sizeof moved / sizeof *moved; i++) {
        const char *rest = after(path, moved[i][0]);
        long n = 0;
        // Only a folder, which ends in a slash, has more after it.
        if (!rest || (*rest && rest[-1] != '/')) continue;
        for (const char *c = moved[i][1]; *c; c++) other[n++] = *c;
        while (*rest && n < (long)sizeof other - 1) other[n++] = *rest++;
        other[n] = 0;
        if (!*rest) path = other;
        break;
    }
#if defined(__x86_64__)
    r = call(257, dir, (long)path, flags, mode, 0, 0);
#else
    r = call(56, dir, (long)path, flags, mode);
#endif
    if (r < 0) {
        *__errno_location() = (int)-r;
        return -1;
    }
    return (int)r;
}

/* An absent mode is read from a register all the same, and the kernel looks at it only when
 * the flags say that there is one. */
int open(const char *path, int flags, int mode) { return opened(AT_FDCWD, path, flags, mode); }
int openat(int dir, const char *path, int flags, int mode) { return opened(dir, path, flags, mode); }

__attribute__((constructor)) static void start(void) { install(); }
