// SPDX-License-Identifier: EPL-2.0
// Uses the pinned Graphviz 16.1 scanner context so parser resource failures are
// not mislabeled as document syntax errors by agmemread's nullable result.
#include <cghdr.h>
#include <grammar.h>
#include <stddef.h>
#include <string.h>
#include <util/agxbuf.h>

struct source_input {
    const char *bytes;
    size_t size;
    size_t offset;
};
static int read_source_bytes(void *owner, char *buffer, int capacity) {
    struct source_input *input = owner;
    if (capacity <= 0 || input->offset >= input->size) return 0;
    size_t count = input->size - input->offset;
    if (count > (size_t)capacity) count = (size_t)capacity;
    memcpy(buffer, input->bytes + input->offset, count);
    input->offset += count;
    return (int)count;
}

// 0: complete graph; 1: verified parse rejection; 2: setup/resource/no-result.
int alldoc_read_dot(const char *source, Agraph_t **result) {
    *result = NULL;
    struct source_input input = {source, strlen(source), 0};
    // Cgraph retains this discipline on the returned graph; keep it alive
    // through layout and agclose in this single-request worker process.
    static Agiodisc_t io;
    io.afread = read_source_bytes;
    io.putstr = AgIoDisc.putstr;
    io.flush = AgIoDisc.flush;
    Agdisc_t discipline = {.id = &AgIdDisc, .io = &io};
    aagextra_t context = {.Disc = &discipline, .Ifile = &input, .line_num = 1};
    aagscan_t scanner = NULL;
    agreseterrors();
    if (aaglex_init_extra(&context, &scanner) != 0) return 2;
    aagset_in((FILE *)&input, scanner);
    const int status = aagparse(scanner);
    const int errors = agerrors();
    if (context.G == NULL) aglexbad(scanner);
    const int disposed = aaglex_destroy(scanner);
    agxbfree(&context.InputFileBuffer);
    agxbfree(&context.Sbuf);
    if (status == 0 && errors < AGERR && context.G != NULL && disposed == 0) {
        *result = context.G;
        return 0;
    }
    if (context.G != NULL) agclose(context.G);
    if (disposed != 0 || status == 2) return 2;
    return status == 1 || errors >= AGERR ? 1 : 2;
}
