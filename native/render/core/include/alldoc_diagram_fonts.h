#ifndef ALLDOC_DIAGRAM_FONTS_H
#define ALLDOC_DIAGRAM_FONTS_H
#include <stddef.h>
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif

/* The Rust request plan owns each face through layout and SVG emission. */
typedef struct AlldocExactDiagramFace AlldocExactDiagramFace;
typedef struct AlldocDiagramFontPlan AlldocDiagramFontPlan;
typedef struct AlldocDiagramTextLayout AlldocDiagramTextLayout;
typedef struct {
    double advance_width;
    double ascent;
    double descent;
    double line_height;
} AlldocDiagramTextMetrics;

enum AlldocDiagramMeasureStatus {
    ALLDOC_DIAGRAM_MEASURE_OK = 0,
    ALLDOC_DIAGRAM_MEASURE_INVALID_ARGUMENT = 1,
    ALLDOC_DIAGRAM_MEASURE_IDENTITY_MISMATCH = 2,
    ALLDOC_DIAGRAM_MEASURE_UNSUPPORTED_FACE = 3,
    ALLDOC_DIAGRAM_MEASURE_INVALID_TEXT = 4,
    ALLDOC_DIAGRAM_MEASURE_MISSING_GLYPH = 5,
    ALLDOC_DIAGRAM_MEASURE_SHAPING_FAILED = 6,
    ALLDOC_DIAGRAM_MEASURE_INVALID_METRICS = 7,
    ALLDOC_DIAGRAM_MEASURE_PANIC = 8,
    ALLDOC_DIAGRAM_MEASURE_NO_MATCHING_FACE = 9,
    ALLDOC_DIAGRAM_MEASURE_UNSUPPORTED_MIXED_DIRECTION = 10,
    ALLDOC_DIAGRAM_MEASURE_UNSUPPORTED_MIXED_SCRIPT = 11
};

/* Borrowed NUL-terminated alias. Do not free it; null means no admitted face. */
const char *alldoc_diagram_face_alias(const AlldocExactDiagramFace *face);

/* Effective real style, with no new lookup/synthesis. Outputs unchanged on error. */
int alldoc_diagram_face_style(const AlldocExactDiagramFace *face,
    uint32_t *out_weight, uint8_t *out_italic);

/* Metrics are typographic points, NOT ink bounds. Output is untouched on error.
 * One UTF-8 span, no line/control characters, and no independent font fallback.
 * Check request cancellation before and after; the isolated worker remains killable.
 * Latch any nonzero result and reject publication after gvLayout: Graphviz's
 * false textlayout return alone would silently enable its estimated-width fallback.
 */
int alldoc_diagram_measure_face(const AlldocExactDiagramFace *face,
    const unsigned char *text, size_t length, double point_size,
    AlldocDiagramTextMetrics *out);

/* Resolve and shape against the captured plan, without a second family lookup.
 * On success out_face owns one reference, alive through all Graphviz cleanup uses.
 * On error both outputs are untouched; latch it and reject SVG publication.
 * Italic is 0 or 1; weight is 1..1000. The plan records requested/effective style.
 */
int alldoc_diagram_resolve_span(const AlldocDiagramFontPlan *plan,
    const unsigned char *family, size_t family_length, uint32_t weight, uint8_t italic,
    const unsigned char *text, size_t length, double point_size,
    const AlldocExactDiagramFace **out_face, AlldocDiagramTextMetrics *out_metrics);

/* Only for references returned by resolve_span; never for an unrelated borrowed face.
 * A copied owner calls retain once, then each owner releases exactly once.
 */
void alldoc_diagram_retain_face(const AlldocExactDiagramFace *face);
void alldoc_diagram_release_face(const AlldocExactDiagramFace *face);

/* Additive positioned-run path. Calls the original whole-span resolver first.
 * Mixed fallback currently admits level-zero LTR simple scripts only; unsupported
 * direction/complex joining fails explicitly. Outputs unchanged on failure.
 * Success owns one text-layout reference through ALL Graphviz cleanup callbacks.
 */
int alldoc_diagram_resolve_text(const AlldocDiagramFontPlan *plan,
    const unsigned char *family, size_t family_length, uint32_t weight, uint8_t italic,
    const unsigned char *text, size_t length, double point_size,
    const AlldocDiagramTextLayout **out_layout, AlldocDiagramTextMetrics *out_metrics);

typedef struct {
    const AlldocExactDiagramFace *face; /* borrowed from the text layout */
    const char *text;                 /* stable, NUL-terminated merged run */
    size_t byte_start;                /* range in original UTF-8 span */
    size_t byte_length;
    double x;                        /* points from aggregate LEFT origin */
    AlldocDiagramTextMetrics metrics;
} AlldocDiagramTextRun;

size_t alldoc_diagram_text_run_count(const AlldocDiagramTextLayout *layout);
int alldoc_diagram_text_run_at(const AlldocDiagramTextLayout *layout,
    size_t index, AlldocDiagramTextRun *out_run);
/* Run pointers borrow the layout; do not release their faces independently.
 * All runs share the aggregate baseline; y displacement is zero.
 */
void alldoc_diagram_retain_text(const AlldocDiagramTextLayout *layout);
void alldoc_diagram_release_text(const AlldocDiagramTextLayout *layout);

/* Additive plain-label routing: native chooses TEXT for the existing simple-LTR
 * path, PATHS for any nonzero resolved bidi level or complex/cursive script.
 * C must not infer scripts or retry a failed old resolver. PATHS is initially
 * supported only for plain, non-edge-aligned labels; HTML/decorations are separate.
 */
typedef struct AlldocDiagramLabel AlldocDiagramLabel;
enum { ALLDOC_LABEL_TEXT = 1, ALLDOC_LABEL_PATHS = 2 };
enum {
    ALLDOC_LABEL_INVALID_GLYPH = 12, ALLDOC_LABEL_MISSING_OUTLINE = 13,
    ALLDOC_LABEL_DRAW_FAILED = 14, ALLDOC_LABEL_PATH_LIMIT = 15,
    ALLDOC_LABEL_INVALID_GEOMETRY = 16, ALLDOC_LABEL_UNSUPPORTED_PAINT = 17,
    ALLDOC_LABEL_CANCELLED = 18, ALLDOC_LABEL_INVALID_CLUSTERS = 19
};
/* Both limits are REMAINING GRAPH budgets, not a fresh maximum for each span.
 * Debit exact path_usage costs once after success. Byte cost includes owned NULs.
 * Outputs remain untouched on failure. Success transfers one label reference.
 */
int alldoc_diagram_resolve_label(const AlldocDiagramFontPlan *plan,
    const uint8_t *family, size_t family_length, uint32_t weight, uint8_t italic,
    const uint8_t *text, size_t text_length, double point_size, uint8_t default_rtl,
    size_t max_path_elements, size_t max_svg_path_bytes,
    const AlldocDiagramLabel **out_label, AlldocDiagramTextMetrics *out_metrics);
int alldoc_diagram_label_kind(const AlldocDiagramLabel *label);
/* Borrowed old TextLayout for TEXT only; never independently release it. */
const AlldocDiagramTextLayout *alldoc_diagram_label_text(const AlldocDiagramLabel *label);
/* Borrowed unchanged logical UTF8; not NUL-terminated and never inferred from ink. */
int alldoc_diagram_label_logical(const AlldocDiagramLabel *label,
    const uint8_t **out_data, size_t *out_length);

typedef struct AlldocDiagramGlyph {
    const AlldocExactDiagramFace *face;
    uint32_t gid;
    size_t byte_start, byte_length;
    double x, y, scale;
    const char *path_d;
    size_t path_bytes;
} AlldocDiagramGlyph;
/* d is checked ASCII SVG path data in y-down FONT UNITS. Paint at
 * translate(label_left+x, label_baseline+y) scale(scale), where x/y are points.
 * Empty d is valid zero ink and must retain the label/cluster advance.
 * Face and NUL-terminated d borrow the label until its final release.
 */
size_t alldoc_diagram_label_glyph_count(const AlldocDiagramLabel *label);
int alldoc_diagram_label_glyph_at(const AlldocDiagramLabel *label,
    size_t index, AlldocDiagramGlyph *out_glyph);
typedef struct AlldocDiagramCluster {
    size_t byte_start, byte_length;
    uint8_t level;
    double x, advance, ascent, descent;
} AlldocDiagramCluster;
/* Visual order, original logical byte ranges; these are advance boxes, not ink. */
size_t alldoc_diagram_label_cluster_count(const AlldocDiagramLabel *label);
int alldoc_diagram_label_cluster_at(const AlldocDiagramLabel *label,
    size_t index, AlldocDiagramCluster *out_cluster);
int alldoc_diagram_label_path_usage(const AlldocDiagramLabel *label,
    size_t *out_elements, size_t *out_bytes);
void alldoc_diagram_retain_label(const AlldocDiagramLabel *label);
void alldoc_diagram_release_label(const AlldocDiagramLabel *label);

/* Optional interactive layout. Debit retained cluster/glyph counts against the shared
 * request budget while the original label is live. */
int alldoc_diagram_resolve_selectable_label(const AlldocDiagramFontPlan *plan,
    const uint8_t *family, size_t family_length, uint32_t weight, uint8_t italic,
    const uint8_t *text, size_t length, double point_size, uint8_t default_rtl,
    size_t path_elements, size_t path_bytes, size_t remaining_clusters, size_t remaining_glyphs,
    const AlldocDiagramLabel **out_label, AlldocDiagramTextMetrics *metrics);
int alldoc_diagram_selected_shape_usage(const AlldocDiagramLabel *label, size_t *clusters, size_t *glyphs);
typedef struct AlldocSelectionOutlineRuns AlldocSelectionOutlineRuns;
/* All original runs prepare atomically. remaining_elements is a separate writable
 * in/out request budget. Completed glyph work stays charged on later failure;
 * an unmeasurable failed draw consumes the remainder. The owned out and ordinary
 * TEXT are unchanged on error. */
int alldoc_diagram_selected_outlines(const AlldocDiagramLabel *label, size_t *remaining_elements,
    size_t remaining_path_bytes, AlldocSelectionOutlineRuns **out);
const AlldocDiagramLabel *alldoc_diagram_selected_outline_at(const AlldocSelectionOutlineRuns *runs, size_t index);
void alldoc_diagram_release_selected_outlines(AlldocSelectionOutlineRuns *runs);

#ifdef __cplusplus
}
#endif
#endif
