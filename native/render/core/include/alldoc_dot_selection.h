#ifndef ALLDOC_DOT_SELECTION_OBSERVER_H
#define ALLDOC_DOT_SELECTION_OBSERVER_H
#include "alldoc_diagram_fonts.h"
#ifdef __cplusplus
extern "C" {
#endif

/* Request-owned. Callbacks run synchronously on the isolated graph thread and must
 * contain panics/exceptions. Output remains provisional until normalized SVG,
 * graph cleanup and the final metadata write all succeed. */
typedef struct AlldocDotSelectionObserver {
    void *state;
    size_t remaining_clusters, remaining_glyphs;
    int (*resolve)(const AlldocDiagramFontPlan *, const uint8_t *, size_t, uint32_t, uint8_t,
        const uint8_t *, size_t, double, uint8_t, size_t, size_t, size_t, size_t,
        const AlldocDiagramLabel **, AlldocDiagramTextMetrics *);
    int (*usage)(const AlldocDiagramLabel *, size_t *, size_t *);
    /* Whole occurrence byte interval in the unbuffered raw stream. Retain the
     * label explicitly if used beyond this callback. left/baseline are exact for
     * PATHS. For TEXT, use each actual normalized x/y and its text-anchor. */
    void (*occurrence)(void *, const AlldocDiagramLabel *, size_t first, size_t end,
        size_t run_count, double left, double baseline, double shaped_size, uint8_t plain);
    /* A successful normalized opening element started at this exact output offset.
     * Its source start comes from Expat, not a search for text or Graphviz IDs. */
    void (*element)(void *, size_t raw_start, size_t normalized_start);
    void (*omit)(void *, const char *reason);
} AlldocDotSelectionObserver;

typedef struct AlldocDotFontScope AlldocDotFontScope;
void alldoc_dot_fonts_observe_layout(AlldocDotFontScope *, AlldocDotSelectionObserver *);
void alldoc_dot_fonts_observe_stream(AlldocDotFontScope *, void *stream, size_t (*offset)(void *));
int alldoc_dot_main_with_selection(int argc, char **argv, const AlldocDiagramFontPlan *, AlldocDotSelectionObserver *);
#ifdef __cplusplus
}
#endif
#endif
