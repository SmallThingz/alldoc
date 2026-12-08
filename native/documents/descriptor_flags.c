#include <errno.h>
#include <fcntl.h>
#include <stdint.h>

/* F_GETFL/F_SETFL operate on the borrowed descriptor without duplicating or closing it. */
int32_t alldoc_descriptor_fcntl(int32_t fd, int32_t command, int32_t argument) {
    if (command != F_GETFL && command != F_SETFL) return -EINVAL;
    int result;
    do { result = fcntl(fd, command, argument); } while (result == -1 && errno == EINTR);
    return result == -1 ? -errno : result;
}
