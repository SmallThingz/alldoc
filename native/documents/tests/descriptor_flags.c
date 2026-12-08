/* Linux host regression for the actual shared primitive, not Android/provider evidence. */
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <unistd.h>
extern int32_t alldoc_descriptor_fcntl(int32_t, int32_t, int32_t);
extern int __real_fcntl(int, int, ...);
static int calls, interrupt_next;
int __wrap_fcntl(int fd, int command, ...) {
    va_list args; va_start(args, command); int argument = va_arg(args, int); va_end(args);
    ++calls;
    if (interrupt_next > 0) { --interrupt_next; errno = EINTR; return -1; }
    return __real_fcntl(fd, command, argument);
}
int main(void) {
    int fd = open("/dev/null", O_RDWR | O_CLOEXEC);
    assert(fd >= 0);
    int original = alldoc_descriptor_fcntl(fd, F_GETFL, 0);
    assert(original >= 0);
    interrupt_next = 2;
    int before = calls;
    assert(alldoc_descriptor_fcntl(fd, F_GETFL, 0) == original);
    assert(calls == before + 3 && interrupt_next == 0);
    assert(alldoc_descriptor_fcntl(fd, F_SETFL, original | O_NONBLOCK) == 0);
    assert(alldoc_descriptor_fcntl(fd, F_GETFL, 0) & O_NONBLOCK);
    before = calls;
    assert(alldoc_descriptor_fcntl(fd, F_DUPFD, 0) == -EINVAL);
    assert(calls == before); /* rejected before any system call/acquisition */
    assert(alldoc_descriptor_fcntl(-1, F_GETFL, 0) == -EBADF);
    assert(alldoc_descriptor_fcntl(fd, F_SETFL, original) == 0);
    assert(alldoc_descriptor_fcntl(fd, F_GETFL, 0) == original);
    assert(__real_fcntl(fd, F_GETFD) & FD_CLOEXEC); /* borrowed fd still owned by us */
    assert(close(fd) == 0);
    puts("PASS shared descriptor flags: real fd, EINTR retry, errno, command bound, borrowed ownership");
}
