/* OFFSIDE, UNCOMPILED/UNEXECUTED: real managed worker + Graphviz/SVG cleanup,
 * deterministic fake font ABI. No font-admission, baseline, pixel or Android parity claim.
 * Link dot_worker.cc with ALLDOC_DOT_MANAGED_FONTS and the selected managed-entry
 * patch, graphviz_font_shim.c, real Graphviz/Expat, and the existing gv_fopen wrap.
 * No duplicate SVG plugin symbols or build-default hook. argv[1] is an owned temp root.
 */
#define _POSIX_C_SOURCE 200809L
#include "alldoc_diagram_fonts.h"
#include <gvplugin_textlayout.h>
#include <expat.h>
#include <errno.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#define CHECK(c) do { if (!(c)) { fprintf(stderr, "%s:%d: %s\n", __FILE__, __LINE__, #c); exit(EXIT_FAILURE); } } while (0)
typedef struct AlldocDotFontScope AlldocDotFontScope;
AlldocDotFontScope *alldoc_dot_fonts_begin(const AlldocDiagramFontPlan *, size_t);
gvplugin_library_t *alldoc_dot_fonts_library(AlldocDotFontScope *);
int alldoc_dot_fonts_status(const AlldocDotFontScope *);
int alldoc_dot_fonts_end(AlldocDotFontScope *);
int alldoc_dot_main_with_font_plan(int, char **, const AlldocDiagramFontPlan *);

enum { MAX_LAYOUTS = 128, EXPECTED_SHIM_CLEANUP = 103, PATH_BUDGET = 12 * 1024 * 1024 };
enum OutlineCase { OUTLINE_OK, OUTLINE_HTML, OUTLINE_ALIGNED, OUTLINE_GETTER,
                   OUTLINE_USAGE, OUTLINE_BUDGET };
enum GeometryFault { GEOMETRY_VALID, WRONG_AGGREGATE_WIDTH, SHIFTED_SECOND_RUN };
typedef struct {
    const char *text;
    uint32_t effective_weight;
    uint32_t requested_weight;
    uint8_t requested_italic;
    double required_size; /* zero means only finite/positive and SVG-consistent */
} Expected;
static const Expected expected[] = {
    {"Plain", 400, 400, 0, 14}, {"Small", 450, 400, 0, 10},
    {"Large", 1000, 400, 0, 24}, {"Substitute", 400, 700, 1, 0},
    {"Under", 400, 400, 0, 0}, {"Super", 400, 400, 0, 0},
    {"Tall", 400, 400, 0, 14}, {"Mixed \xce\xa9", 400, 400, 0, 14},
    {"Aligned", 400, 400, 0, 14}
};
static const char corpus[] =
    "digraph Owned { graph [fontname=\"Requested Family\"];"
    "node [fontname=\"Requested Family\",fontsize=14]; edge [fontname=\"Requested Family\",fontsize=14];"
    "plain [shape=box,width=0,height=0,margin=0,label=\"Plain\"]; empty [label=\"\"];"
    "rich [shape=plain,label=<<TABLE BORDER=\"0\" CELLBORDER=\"0\"><TR><TD>"
    "<FONT POINT-SIZE=\"10\">Small</FONT><BR/>"
    "<FONT POINT-SIZE=\"24\">Large</FONT><BR/>"
    "<B><I>Substitute</I></B><BR/><U>Under</U><BR/><SUP>Super</SUP>"
    "</TD></TR></TABLE>>];"
    "tall [shape=box,width=0,height=0,margin=0,label=<Tall>];"
    "mixed [shape=box,width=0,height=0,margin=0,label=\"Mixed \xce\xa9\"];"
    "mixed_left [shape=box,width=0,height=0,margin=0,label=\"Mixed \xce\xa9\\l\"];"
    "mixed_right [shape=box,width=0,height=0,margin=0,label=\"Mixed \xce\xa9\\r\"];"
    "plain -> empty [label=\"Aligned\",labelaligned=true]; empty -> rich; }";
static const char mixed_aligned_corpus[] =
    "digraph Owned { node [label=\"\"]; edge [fontname=\"Requested Family\",fontsize=14];"
    "a -> b [label=\"Mixed \xce\xa9\",labelaligned=true]; }";
typedef struct TextLayout TextLayout;
typedef struct Label Label;
typedef struct {
    char alias[77]; TextLayout *owner; Label *label_owner; unsigned run_index; uint32_t weight;
} Face;
struct TextLayout {
    unsigned references, releases, expected_index, run_count; double size;
    AlldocDiagramTextMetrics metrics;
    Face faces[2]; AlldocDiagramTextRun runs[2]; char texts[2][32];
};
static TextLayout layouts[MAX_LAYOUTS];
struct Label {
    unsigned references, releases; int kind; TextLayout *text;
    char logical[64]; size_t logical_length; AlldocDiagramTextMetrics metrics;
    Face faces[2]; AlldocDiagramGlyph glyphs[2]; AlldocDiagramCluster clusters[2];
    size_t glyph_count, cluster_count, elements, bytes;
};
static Label labels[MAX_LAYOUTS];
static unsigned label_count, label_releases, path_resolutions, getter_failures, usage_failures, budget_failures;
static enum OutlineCase outline_case_mode;
static size_t remaining_bytes = PATH_BUDGET, total_elements;
static const char bidi_text[] = "\xd7\x90\xd7\x91"; /* Fake Hebrew visual order, not shaping proof. */
static const char zero_text[] = "\xe0\xa4\x95"; /* Fake complex-script zero ink, not a real glyph claim. */
static const char path_a[] = "M0,-700L500,-700L500,0L0,0ZM100,-600L100,-100L400,-100L400,-600Z";
static const char path_b[] = "M0,-500L300,-500L300,0L0,0Z";
static void labels_released_once(void) {
    CHECK(label_releases == label_count);
    for (unsigned i = 0; i < label_count; ++i) CHECK(labels[i].references == 0 && labels[i].releases == 1);
}
static void reset_labels(void) {
    labels_released_once(); memset(labels, 0, sizeof(labels));
    label_count = label_releases = path_resolutions = getter_failures = usage_failures = budget_failures = 0;
    outline_case_mode = OUTLINE_OK; remaining_bytes = PATH_BUDGET; total_elements = 0;
}
static unsigned layout_count, resolve_count, retain_count, release_count, fail_at;
static enum GeometryFault geometry_fault;
static unsigned geometry_injected;
static unsigned char plan_token;
static const AlldocDiagramFontPlan *const plan = (const AlldocDiagramFontPlan *)&plan_token;
static void close_to(double a, double b) { CHECK(isfinite(a) && fabs(a - b) < 1e-8); }
static unsigned expected_index(const unsigned char *text, size_t length) {
    for (unsigned i = 0; i < sizeof(expected) / sizeof(expected[0]); ++i)
        if (strlen(expected[i].text) == length && memcmp(text, expected[i].text, length) == 0) return i;
    CHECK(0); return 0;
}
static TextLayout *layout_for(const AlldocDiagramTextLayout *layout) {
    for (unsigned i = 0; i < layout_count; ++i)
        if ((const AlldocDiagramTextLayout *)&layouts[i] == layout) return &layouts[i];
    CHECK(0); return NULL;
}
static Face *face_for(const AlldocExactDiagramFace *face) {
    for (unsigned i = 0; i < layout_count; ++i) for (unsigned j = 0; j < layouts[i].run_count; ++j)
        if ((const AlldocExactDiagramFace *)&layouts[i].faces[j] == face) return &layouts[i].faces[j];
    for (unsigned i = 0; i < label_count; ++i) if (labels[i].kind == ALLDOC_LABEL_PATHS)
        for (size_t j = 0; j < labels[i].glyph_count; ++j)
            if ((const AlldocExactDiagramFace *)&labels[i].faces[j] == face) return &labels[i].faces[j];
    CHECK(0); return NULL;
}
static void released_once(void) {
    labels_released_once();
    CHECK(retain_count == 0 && release_count == layout_count);
    for (unsigned i = 0; i < layout_count; ++i) CHECK(layouts[i].references == 0 && layouts[i].releases == 1);
}
static void reset(unsigned failure_call) {
    released_once(); reset_labels(); memset(layouts, 0, sizeof(layouts));
    layout_count = resolve_count = retain_count = release_count = 0; fail_at = failure_call;
    geometry_fault = GEOMETRY_VALID; geometry_injected = 0;
}
int alldoc_diagram_resolve_text(const AlldocDiagramFontPlan *actual,
    const unsigned char *family, size_t family_length, uint32_t weight, uint8_t italic,
    const unsigned char *text, size_t length, double size,
    const AlldocDiagramTextLayout **out_layout, AlldocDiagramTextMetrics *out_metrics) {
    CHECK(actual == plan && out_layout && out_metrics);
    CHECK(family_length == 16 && memcmp(family, "Requested Family", 16) == 0);
    unsigned index = expected_index(text, length);
    CHECK(weight == expected[index].requested_weight && italic == expected[index].requested_italic);
    CHECK(isfinite(size) && size > 0);
    if (expected[index].required_size) close_to(size, expected[index].required_size);
    CHECK(layout_count < MAX_LAYOUTS); ++resolve_count;
    TextLayout *layout = &layouts[layout_count];
    layout->references = 1; layout->expected_index = index; layout->size = size;
    const int mixed = strcmp(expected[index].text, "Mixed \xce\xa9") == 0;
    const int tall_metrics = strcmp(expected[index].text, "Tall") == 0 ||
                             strcmp(expected[index].text, "Plain") == 0;
    layout->metrics = (AlldocDiagramTextMetrics){
        mixed ? 49 : (double)length * size * .5,
        tall_metrics ? 17 : size * .75, tall_metrics ? 3 : size * .25,
        tall_metrics ? 20 : (mixed ? size : size * 1.25)
    };
    layout->run_count = mixed ? 2 : 1;
    for (unsigned j = 0; j < layout->run_count; ++j) {
        Face *face = &layout->faces[j]; face->owner = layout; face->run_index = j;
        face->weight = mixed && j == 1 ? 500 : expected[index].effective_weight;
        memcpy(face->alias, "alldoc-font-", 12); memset(face->alias + 12, '0', 64);
        static const char hex[] = "0123456789abcdef"; unsigned identity = layout_count * 2 + j;
        face->alias[74] = hex[identity / 16]; face->alias[75] = hex[identity % 16]; face->alias[76] = '\0';
        const size_t start = mixed && j == 1 ? 6 : 0;
        const size_t run_length = mixed ? (j == 0 ? 6 : 2) : length;
        CHECK(run_length < sizeof(layout->texts[j]));
        memcpy(layout->texts[j], text + start, run_length); layout->texts[j][run_length] = '\0';
        AlldocDiagramTextMetrics metrics = layout->metrics;
        metrics.advance_width = mixed ? (j == 0 ? 42 : 7) : layout->metrics.advance_width;
        layout->runs[j] = (AlldocDiagramTextRun){(const AlldocExactDiagramFace *)face,
            layout->texts[j], start, run_length, mixed && j == 1 ? 42 : 0, metrics};
        CHECK(strlen(layout->runs[j].text) == run_length &&
              memcmp(layout->runs[j].text, text + start, run_length) == 0);
    }
    ++layout_count; *out_layout = (const AlldocDiagramTextLayout *)layout;
    *out_metrics = layout->metrics;
    if (mixed && geometry_fault != GEOMETRY_VALID) {
        CHECK(++geometry_injected == 1);
        if (geometry_fault == WRONG_AGGREGATE_WIDTH) out_metrics->advance_width += 1;
        else { CHECK(geometry_fault == SHIFTED_SECOND_RUN); layout->runs[1].x += 1; }
    }
    if (fail_at && resolve_count == fail_at) out_metrics->advance_width = NAN;
    return ALLDOC_DIAGRAM_MEASURE_OK;
}
size_t alldoc_diagram_text_run_count(const AlldocDiagramTextLayout *layout) {
    TextLayout *record = layout_for(layout); CHECK(record->references == 1); return record->run_count;
}
int alldoc_diagram_text_run_at(const AlldocDiagramTextLayout *layout, size_t index, AlldocDiagramTextRun *out) {
    TextLayout *record = layout_for(layout); CHECK(record->references == 1 && out);
    if (index >= record->run_count) return ALLDOC_DIAGRAM_MEASURE_INVALID_ARGUMENT;
    *out = record->runs[index]; return ALLDOC_DIAGRAM_MEASURE_OK;
}
const char *alldoc_diagram_face_alias(const AlldocExactDiagramFace *face) {
    Face *record = face_for(face); CHECK(record->label_owner && record->label_owner->references == 1); return record->alias;
}
int alldoc_diagram_face_style(const AlldocExactDiagramFace *face, uint32_t *weight, uint8_t *italic) {
    Face *record = face_for(face); CHECK(record->label_owner && record->label_owner->references == 1 && weight && italic);
    *weight = record->weight; *italic = 0; return ALLDOC_DIAGRAM_MEASURE_OK;
}
void alldoc_diagram_retain_text(const AlldocDiagramTextLayout *layout) { (void)layout; ++retain_count; CHECK(0); }
void alldoc_diagram_release_text(const AlldocDiagramTextLayout *layout) { (void)layout; CHECK(0); }
static void release_text_from_label(TextLayout *record) {
    CHECK(record && record->references == 1 && record->releases == 0);
    record->references = 0; ++record->releases; ++release_count;
}
/* These faces are borrowed from TextLayout; independent C ownership is a defect. */
void alldoc_diagram_retain_face(const AlldocExactDiagramFace *face) { (void)face; CHECK(0); }
void alldoc_diagram_release_face(const AlldocExactDiagramFace *face) { (void)face; CHECK(0); }

static Label *label_for(const AlldocDiagramLabel *label) {
    for (unsigned i = 0; i < label_count; ++i)
        if ((const AlldocDiagramLabel *)&labels[i] == label) {
            CHECK(labels[i].references == 1); return &labels[i];
        }
    CHECK(0); return NULL;
}
static size_t path_commands(const char *d) {
    size_t n = 0; for (; *d; ++d) if (strchr("MLQCZ", *d)) ++n; return n;
}
int alldoc_diagram_resolve_label(const AlldocDiagramFontPlan *actual,
    const uint8_t *family, size_t family_length, uint32_t weight, uint8_t italic,
    const uint8_t *text, size_t length, double size, uint8_t default_rtl,
    size_t max_elements, size_t max_bytes,
    const AlldocDiagramLabel **out_label, AlldocDiagramTextMetrics *out_metrics) {
    CHECK(actual == plan && out_label && out_metrics && default_rtl == 0);
    CHECK(max_elements == remaining_bytes && max_bytes == remaining_bytes);
    const int bidi = length == sizeof(bidi_text) - 1 && memcmp(text, bidi_text, length) == 0;
    const int zero = length == sizeof(zero_text) - 1 && memcmp(text, zero_text, length) == 0;
    if (bidi || zero) {
        CHECK(family_length == 16 && memcmp(family, "Requested Family", 16) == 0);
        CHECK(weight == 400 && italic == 0); close_to(size, 14);
        ++path_resolutions;
        if (outline_case_mode == OUTLINE_BUDGET && path_resolutions == 2) {
            CHECK(max_elements < PATH_BUDGET && max_bytes < PATH_BUDGET);
            ++budget_failures;
            return ALLDOC_LABEL_PATH_LIMIT; /* Deliberate native failure; both outputs untouched. */
        }
    }
    CHECK(label_count < MAX_LAYOUTS && length < sizeof(labels[0].logical));
    Label *label = &labels[label_count]; label->references = 1;
    memcpy(label->logical, text, length); label->logical[length] = '\0'; label->logical_length = length;
    if (!bidi && !zero) {
        const AlldocDiagramTextLayout *borrowed = NULL;
        CHECK(alldoc_diagram_resolve_text(actual, family, family_length, weight, italic,
            text, length, size, &borrowed, out_metrics) == ALLDOC_DIAGRAM_MEASURE_OK);
        label->kind = ALLDOC_LABEL_TEXT; label->text = layout_for(borrowed); label->metrics = *out_metrics;
        for (unsigned i = 0; i < label->text->run_count; ++i) label->text->faces[i].label_owner = label;
    } else {
        label->kind = ALLDOC_LABEL_PATHS;
        label->metrics = (AlldocDiagramTextMetrics){15, 9.8, 2.2, 12};
        label->glyph_count = label->cluster_count = zero ? 1 : 2;
        for (size_t i = 0; i < label->glyph_count; ++i) {
            Face *face = &label->faces[i]; face->label_owner = label; face->weight = 400;
            memcpy(face->alias, "alldoc-font-", 12); memset(face->alias + 12, '0', 64);
            static const char hex[] = "0123456789abcdef"; unsigned identity = 256 + label_count * 2 + (unsigned)i;
            face->alias[73] = hex[identity >> 8]; face->alias[74] = hex[(identity >> 4) & 15];
            face->alias[75] = hex[identity & 15]; face->alias[76] = '\0';
            const char *d = zero ? "" : (i == 0 ? path_a : path_b);
            const size_t start = zero ? 0 : (i == 0 ? 2 : 0);
            const size_t bytes = zero ? sizeof(zero_text) - 1 : 2;
            label->glyphs[i] = (AlldocDiagramGlyph){(const AlldocExactDiagramFace *)face,
                (uint32_t)(11 + i), start, bytes, i == 0 ? 0 : 8, 0, .014, d, strlen(d)};
            label->clusters[i] = (AlldocDiagramCluster){start, bytes, (uint8_t)(zero ? 0 : 1),
                i == 0 ? 0 : 8, zero ? 15 : (i == 0 ? 8 : 7), 9.8, 2.2};
            label->elements += path_commands(d); label->bytes += strlen(d) + 1;
        }
        CHECK(label->elements <= label->bytes && label->bytes <= remaining_bytes);
        /* Predict the next valid acquisition budget; error cases do not resume. */
        total_elements += label->elements; remaining_bytes -= label->bytes;
        *out_metrics = label->metrics;
    }
    ++label_count; *out_label = (const AlldocDiagramLabel *)label; return ALLDOC_DIAGRAM_MEASURE_OK;
}
int alldoc_diagram_label_kind(const AlldocDiagramLabel *label) { return label_for(label)->kind; }
const AlldocDiagramTextLayout *alldoc_diagram_label_text(const AlldocDiagramLabel *label) {
    Label *record = label_for(label); CHECK(record->kind == ALLDOC_LABEL_TEXT);
    return (const AlldocDiagramTextLayout *)record->text;
}
int alldoc_diagram_label_logical(const AlldocDiagramLabel *label, const uint8_t **out, size_t *length) {
    Label *record = label_for(label); CHECK(out && length);
    *out = (const uint8_t *)record->logical; *length = record->logical_length; return ALLDOC_DIAGRAM_MEASURE_OK;
}
size_t alldoc_diagram_label_glyph_count(const AlldocDiagramLabel *label) {
    Label *record = label_for(label); CHECK(record->kind == ALLDOC_LABEL_PATHS); return record->glyph_count;
}
int alldoc_diagram_label_glyph_at(const AlldocDiagramLabel *label, size_t index, AlldocDiagramGlyph *out) {
    Label *record = label_for(label); CHECK(record->kind == ALLDOC_LABEL_PATHS && out);
    if (outline_case_mode == OUTLINE_GETTER) { ++getter_failures; return ALLDOC_LABEL_DRAW_FAILED; }
    if (index >= record->glyph_count) return ALLDOC_DIAGRAM_MEASURE_INVALID_ARGUMENT;
    *out = record->glyphs[index]; return ALLDOC_DIAGRAM_MEASURE_OK;
}
size_t alldoc_diagram_label_cluster_count(const AlldocDiagramLabel *label) {
    Label *record = label_for(label); CHECK(record->kind == ALLDOC_LABEL_PATHS); return record->cluster_count;
}
int alldoc_diagram_label_cluster_at(const AlldocDiagramLabel *label, size_t index, AlldocDiagramCluster *out) {
    Label *record = label_for(label); CHECK(record->kind == ALLDOC_LABEL_PATHS && out);
    if (index >= record->cluster_count) return ALLDOC_DIAGRAM_MEASURE_INVALID_ARGUMENT;
    *out = record->clusters[index]; return ALLDOC_DIAGRAM_MEASURE_OK;
}
int alldoc_diagram_label_path_usage(const AlldocDiagramLabel *label, size_t *elements, size_t *bytes) {
    Label *record = label_for(label); CHECK(record->kind == ALLDOC_LABEL_PATHS && elements && bytes);
    *elements = record->elements; *bytes = record->bytes;
    if (outline_case_mode == OUTLINE_USAGE) { ++usage_failures; ++*bytes; }
    return ALLDOC_DIAGRAM_MEASURE_OK;
}
void alldoc_diagram_retain_label(const AlldocDiagramLabel *label) { (void)label; CHECK(0); }
void alldoc_diagram_release_label(const AlldocDiagramLabel *label) {
    Label *record = label_for(label); CHECK(record->releases == 0);
    if (record->kind == ALLDOC_LABEL_TEXT) release_text_from_label(record->text);
    record->references = 0; ++record->releases; ++label_releases;
}

static const char *attribute(const XML_Char **attrs, const char *name) {
    for (size_t i = 0; attrs[i]; i += 2) if (strcmp(attrs[i], name) == 0) return attrs[i + 1];
    return NULL;
}
static double number(const char *text) {
    CHECK(text != NULL && *text); char *end; errno = 0; double value = strtod(text, &end);
    CHECK(errno == 0 && *end == '\0' && isfinite(value)); return value;
}
typedef struct { unsigned polygons, texts; double top, baseline; } BaselineWitness;
static const char *const witness_nodes[] = {"tall", "plain"};
static const char *const witness_labels[] = {"Tall", "Plain"};
static const char *const mixed_nodes[] = {"mixed", "mixed_left", "mixed_right"};
typedef struct {
    unsigned polygons, texts; double left, right, x[2], y[2]; TextLayout *layout;
} MixedWitness;
typedef struct {
    unsigned seen, count, depth, node_depth, title_depth;
    Face *current; char text[128], node_title[32]; size_t length, title_length;
    BaselineWitness baselines[2];
    unsigned aligned_paths, path_depth;
    MixedWitness mixed[3];
} Svg;
static double polygon_top(const char *points, double *left, double *right) {
    CHECK(points && *points); unsigned pairs = 0; double top = INFINITY;
    double minimum_x = INFINITY, maximum_x = -INFINITY;
    while (*points) {
        while (*points == ' ' || *points == '\t' || *points == '\n') ++points;
        if (!*points) break;
        char *end; errno = 0; double x = strtod(points, &end);
        CHECK(end != points && errno == 0 && isfinite(x) && *end == ','); points = end + 1;
        errno = 0; double y = strtod(points, &end);
        CHECK(end != points && errno == 0 && isfinite(y));
        CHECK(!*end || *end == ' ' || *end == '\t' || *end == '\n');
        points = end; top = fmin(top, y); minimum_x = fmin(minimum_x, x); maximum_x = fmax(maximum_x, x); CHECK(++pairs <= 8);
    }
    CHECK(pairs >= 4 && isfinite(top));
    if (left) *left = minimum_x;
    if (right) *right = maximum_x;
    return top;
}
static void svg_start(void *state, const XML_Char *name, const XML_Char **attrs) {
    Svg *svg = state; ++svg->depth;
    const char *class_name = attribute(attrs, "class");
    if (strcmp(name, "g") == 0 && class_name && strcmp(class_name, "node") == 0) {
        CHECK(svg->node_depth == 0); svg->node_depth = svg->depth;
        svg->title_length = 0; svg->node_title[0] = '\0';
    }
    if (svg->node_depth && svg->depth == svg->node_depth + 1 && strcmp(name, "title") == 0)
        svg->title_depth = svg->depth;
    if (svg->node_depth && strcmp(name, "polygon") == 0)
        for (unsigned i = 0; i < 2; ++i) if (strcmp(svg->node_title, witness_nodes[i]) == 0) {
            CHECK(++svg->baselines[i].polygons == 1);
            svg->baselines[i].top = polygon_top(attribute(attrs, "points"), NULL, NULL);
        }
    if (svg->node_depth && strcmp(name, "polygon") == 0)
        for (unsigned i = 0; i < 3; ++i) if (strcmp(svg->node_title, mixed_nodes[i]) == 0) {
            CHECK(++svg->mixed[i].polygons == 1);
            (void)polygon_top(attribute(attrs, "points"), &svg->mixed[i].left, &svg->mixed[i].right);
        }
    if (strcmp(name, "textPath") == 0) {
        CHECK(svg->current && strcmp(expected[svg->current->owner->expected_index].text, "Aligned") == 0);
        CHECK(++svg->aligned_paths == 1 && svg->path_depth == 0);
        const char *href = attribute(attrs, "xlink:href"); CHECK(href && href[0] == '#' && strlen(href) > 1);
        CHECK(attribute(attrs, "startOffset") && strcmp(attribute(attrs, "startOffset"), "50%") == 0);
        svg->path_depth = svg->depth;
    }
    if (strcmp(name, "text") != 0) return;
    CHECK(svg->current == NULL); const char *family = attribute(attrs, "font-family"); CHECK(family);
    Face *face = NULL;
    for (unsigned i = 0; i < layout_count; ++i) for (unsigned j = 0; j < layouts[i].run_count; ++j)
        if (strcmp(family, layouts[i].faces[j].alias) == 0) face = &layouts[i].faces[j];
    CHECK(face != NULL); /* Exact selected alias: no original/fallback family list. */
    const Expected *item = &expected[face->owner->expected_index];
    CHECK(number(attribute(attrs, "font-weight")) == face->weight);
    CHECK(attribute(attrs, "font-style") && strcmp(attribute(attrs, "font-style"), "normal") == 0);
    CHECK(fabs(number(attribute(attrs, "font-size")) - face->owner->size) <= .0051);
    if (strcmp(item->text, "Under") == 0) {
        const char *decoration = attribute(attrs, "text-decoration"); CHECK(decoration && strstr(decoration, "underline"));
    }
    if (strcmp(item->text, "Super") == 0) {
        const char *shift = attribute(attrs, "baseline-shift"); CHECK(shift && strcmp(shift, "super") == 0);
    }
    for (unsigned i = 0; i < 2; ++i) if (strcmp(item->text, witness_labels[i]) == 0) {
        CHECK(svg->node_depth && strcmp(svg->node_title, witness_nodes[i]) == 0);
        CHECK(++svg->baselines[i].texts == 1);
        svg->baselines[i].baseline = number(attribute(attrs, "y"));
    }
    if (strcmp(item->text, "Mixed \xce\xa9") == 0) {
        CHECK(svg->node_depth); MixedWitness *mixed = NULL;
        for (unsigned i = 0; i < 3; ++i)
            if (strcmp(svg->node_title, mixed_nodes[i]) == 0) mixed = &svg->mixed[i];
        CHECK(mixed && mixed->texts < 2 && face->run_index == mixed->texts);
        if (!mixed->layout) mixed->layout = face->owner;
        CHECK(mixed->layout == face->owner);
        CHECK(attribute(attrs, "text-anchor") && strcmp(attribute(attrs, "text-anchor"), "start") == 0);
        mixed->x[mixed->texts] = number(attribute(attrs, "x"));
        mixed->y[mixed->texts] = number(attribute(attrs, "y")); ++mixed->texts;
    }
    if (strcmp(item->text, "Aligned") == 0) {
        CHECK(!svg->node_depth && !attribute(attrs, "x") && !attribute(attrs, "y"));
        CHECK(attribute(attrs, "text-anchor") && strcmp(attribute(attrs, "text-anchor"), "middle") == 0);
    }
    svg->current = face; svg->length = 0;
}
static void svg_text(void *state, const XML_Char *text, int length) {
    Svg *svg = state;
    if (svg->title_depth) {
        CHECK(length >= 0 && svg->title_length + (size_t)length < sizeof(svg->node_title));
        memcpy(svg->node_title + svg->title_length, text, (size_t)length);
        svg->title_length += (size_t)length; svg->node_title[svg->title_length] = '\0';
    }
    if (!svg->current) return;
    CHECK(length >= 0 && svg->length + (size_t)length < sizeof(svg->text));
    memcpy(svg->text + svg->length, text, (size_t)length); svg->length += (size_t)length;
}
static void svg_end(void *state, const XML_Char *name) {
    Svg *svg = state;
    if (strcmp(name, "text") == 0) {
        CHECK(svg->current != NULL); svg->text[svg->length] = '\0';
        const Face *face = svg->current;
        CHECK(strcmp(svg->text, face->owner->runs[face->run_index].text) == 0);
        svg->seen |= 1u << face->owner->expected_index; ++svg->count; svg->current = NULL;
    }
    if (svg->depth == svg->path_depth) svg->path_depth = 0;
    if (svg->depth == svg->title_depth) svg->title_depth = 0;
    if (svg->depth == svg->node_depth) svg->node_depth = 0;
    CHECK(svg->depth > 0); --svg->depth;
}
static char *read_file(const char *path, size_t limit, size_t *length) {
    FILE *file = fopen(path, "rb"); CHECK(file != NULL);
    char *bytes = malloc(limit + 1); CHECK(bytes != NULL);
    *length = fread(bytes, 1, limit, file); CHECK(!ferror(file) && fgetc(file) == EOF && !ferror(file));
    CHECK(fclose(file) == 0); bytes[*length] = '\0'; return bytes;
}
static void absent(const char *path) { struct stat info; errno = 0; CHECK(lstat(path, &info) == -1 && errno == ENOENT); }
static void remove_owned(const char *path) { errno = 0; CHECK(unlink(path) == 0 || errno == ENOENT); }
static void fixture_path(char *out, size_t capacity, const char *directory, const char *name) {
    int written = snprintf(out, capacity, "%s/%s", directory, name); CHECK(written > 0 && (size_t)written < capacity);
}
static void managed_case(const char *directory, unsigned failure_call, int mixed_aligned,
                         enum GeometryFault fault) {
    reset(failure_call); geometry_fault = fault;
    char input[1024], svg_path[1024], result[1024], raw[1024];
    fixture_path(input, sizeof(input), directory, "owned.dot"); fixture_path(svg_path, sizeof(svg_path), directory, "layout.svg");
    fixture_path(result, sizeof(result), directory, "result.json"); fixture_path(raw, sizeof(raw), directory, "layout.svg.raw");
    absent(input); absent(svg_path); absent(result); absent(raw);
    FILE *file = fopen(input, "wb"); CHECK(file != NULL);
    const char *source = mixed_aligned ? mixed_aligned_corpus : corpus;
    const size_t source_length = strlen(source);
    CHECK(fwrite(source, 1, source_length, file) == source_length && fclose(file) == 0);
    char *argv[] = {"font-shim-fixture", "--dot", input, svg_path, result, NULL};
    int status = alldoc_dot_main_with_font_plan(5, argv, plan);
    size_t length; char *json = read_file(result, 65536, &length); CHECK(length != 0);
    absent(raw); released_once();
    if (failure_call || mixed_aligned || fault != GEOMETRY_VALID) {
        CHECK(status == 2);
        if (failure_call) CHECK(resolve_count == failure_call && layout_count == failure_call);
        else if (mixed_aligned) CHECK(layout_count == 1 && layouts[0].run_count == 2);
        else CHECK(geometry_injected == 1 && layout_count > 0);
        CHECK(strncmp(json, "{\"ok\":false,", 12) == 0 && strstr(json, "\"errorKind\":\"renderer\""));
        CHECK(!strstr(json, "\"ok\":true") && !strstr(json, "\"width\"") && !strstr(json, "\"semanticGraph\""));
        if (mixed_aligned)
            CHECK(strstr(json, "\"error\":\"Mixed fonts on edge-aligned labels are not supported yet.\""));
        absent(svg_path); /* No partial/estimator-fallback SVG can count as managed success. */
    } else {
        CHECK(status == 0 && layout_count >= sizeof(expected) / sizeof(expected[0]));
        double width, height;
        CHECK(sscanf(json, "{\"ok\":true,\"width\":%lf,\"height\":%lf,", &width, &height) == 2);
        CHECK(isfinite(width) && width > 0 && isfinite(height) && height > 0);
        CHECK(strstr(json, "\"semanticGraph\":{\"version\":1,\"status\":\"unavailable\",\"reason\":\"unsupported_diagram\"}"));
        char *image = read_file(svg_path, 12u * 1024 * 1024, &length);
        XML_Parser parser = XML_ParserCreate(NULL); CHECK(parser != NULL); Svg svg = {0};
        XML_SetUserData(parser, &svg); XML_SetElementHandler(parser, svg_start, svg_end); XML_SetCharacterDataHandler(parser, svg_text);
        CHECK(XML_Parse(parser, image, (int)length, XML_TRUE) == XML_STATUS_OK);
        CHECK(svg.current == NULL && svg.seen == (1u << (sizeof(expected) / sizeof(expected[0]))) - 1u);
        CHECK(svg.count == sizeof(expected) / sizeof(expected[0]) + 5); /* Three two-run mixed labels; empty emits none. */
        CHECK(svg.aligned_paths == 1 && svg.path_depth == 0);
        for (unsigned node = 0; node < 3; ++node) {
            const MixedWitness *witness = &svg.mixed[node];
            CHECK(witness->polygons == 1 && witness->texts == 2 && witness->layout);
            for (unsigned earlier = 0; earlier < node; ++earlier)
                CHECK(witness->layout != svg.mixed[earlier].layout);
            const TextLayout *mixed = witness->layout;
            /* Each authored zero-margin box centers the full label. All three
             * original justifications must convert to that same LEFT origin. */
            const double left_origin = (witness->left + witness->right) * .5 - mixed->metrics.advance_width * .5;
            CHECK(mixed->runs[0].byte_start == 0 && mixed->runs[0].byte_length == 6 &&
                  mixed->runs[1].byte_start == 6 && mixed->runs[1].byte_length == 2);
            for (unsigned i = 0; i < 2; ++i)
                CHECK(fabs(witness->x[i] - (left_origin + mixed->runs[i].x)) <= .01);
            CHECK(fabs(witness->y[0] - witness->y[1]) <= .01);
        }
        /* Before the selected HTML-only draw-offset repair, source predicted
         * Tall baseline/top=20 and gap=3. That was not an executed result.
         * Plain must retain its negative draw offset; both now require the
         * supplied ascent17. Complex HTML baseline parity is not asserted. */
        for (unsigned i = 0; i < 2; ++i) {
            const BaselineWitness *witness = &svg.baselines[i];
            CHECK(witness->polygons == 1 && witness->texts == 1);
            const double baseline_from_top = witness->baseline - witness->top;
            const double ascent_gap = baseline_from_top - 17.0;
            printf("BASELINE_WITNESS: %s size=14 ascent=17 descent=3 line=20; "
                   "observed_baseline_from_polygon_top=%.17g observed_ascent_gap=%.17g; "
                   "expected_baseline=17 expected_gap=0; deterministic fake metrics only\n",
                   witness_labels[i], baseline_from_top, ascent_gap);
            fflush(stdout);
            CHECK(isfinite(baseline_from_top) && fabs(baseline_from_top - 17.0) <= .01);
            CHECK(isfinite(ascent_gap) && fabs(ascent_gap) <= .01);
        }
        XML_ParserFree(parser); free(image);
    }
    free(json); remove_owned(input); remove_owned(svg_path); remove_owned(result); absent(raw);
}

static const char outline_corpus[] =
    "digraph Owned { node [shape=box,width=0,height=0,margin=0,fontname=\"Requested Family\",fontsize=14,fontcolor=\"#12345680\"];"
    "outline_center [label=\"\xd7\x90\xd7\x91\"];"
    "outline_left [label=\"\xd7\x90\xd7\x91\\l\"];"
    "outline_right [label=\"\xd7\x90\xd7\x91\\r\"];"
    "outline_zero [label=\"\xe0\xa4\x95\"]; }";
static const char outline_html[] =
    "digraph Owned { a [fontname=\"Requested Family\",fontsize=14,label=<\xd7\x90\xd7\x91>]; }";
static const char outline_aligned[] =
    "digraph Owned { node [label=\"\"]; edge [fontname=\"Requested Family\",fontsize=14];"
    "a -> b [label=\"\xd7\x90\xd7\x91\",labelaligned=true]; }";
static const char *const outline_nodes[] = {"outline_center", "outline_left", "outline_right", "outline_zero"};
typedef struct { unsigned polygons, paths; double left, right, top, x[2], y[2], scale[2]; } OutlineNode;
typedef struct {
    unsigned depth, node_depth, title_depth; char title[32]; size_t title_length;
    OutlineNode nodes[4];
} OutlineSvg;
static void outline_start(void *state, const XML_Char *name, const XML_Char **attrs) {
    OutlineSvg *svg = state; ++svg->depth;
    const char *klass = attribute(attrs, "class");
    if (strcmp(name, "g") == 0 && klass && strcmp(klass, "node") == 0) {
        CHECK(svg->node_depth == 0); svg->node_depth = svg->depth;
        svg->title_length = 0; svg->title[0] = '\0';
    }
    if (svg->node_depth && svg->depth == svg->node_depth + 1 && strcmp(name, "title") == 0)
        svg->title_depth = svg->depth;
    CHECK(strcmp(name, "text") != 0 && strcmp(name, "textPath") != 0); /* No fallback/hidden text. */
    if (!svg->node_depth || (strcmp(name, "polygon") != 0 && strcmp(name, "path") != 0)) return;
    unsigned index = 4;
    for (unsigned i = 0; i < 4; ++i) if (strcmp(svg->title, outline_nodes[i]) == 0) index = i;
    CHECK(index < 4); OutlineNode *node = &svg->nodes[index];
    if (strcmp(name, "polygon") == 0) {
        CHECK(++node->polygons == 1); node->top = polygon_top(attribute(attrs, "points"), &node->left, &node->right);
        return;
    }
    CHECK(index < 3 && node->paths < 2);
    const unsigned glyph = node->paths++;
    const char *d = attribute(attrs, "d"), *transform = attribute(attrs, "transform");
    CHECK(d && strcmp(d, glyph == 0 ? path_a : path_b) == 0 && transform);
    CHECK(attribute(attrs, "stroke") && strcmp(attribute(attrs, "stroke"), "none") == 0);
    const char *fill = attribute(attrs, "fill"); CHECK(fill && strcmp(fill, "#123456") == 0);
    CHECK(fabs(number(attribute(attrs, "fill-opacity")) - 128.0 / 255.0) <= 1e-12);
    int consumed = 0;
    CHECK(sscanf(transform, "translate(%lf %lf) scale(%lf)%n", &node->x[glyph], &node->y[glyph], &node->scale[glyph], &consumed) == 3);
    CHECK(consumed > 0 && transform[consumed] == '\0');
    CHECK(isfinite(node->x[glyph]) && isfinite(node->y[glyph]) && isfinite(node->scale[glyph]));
}
static void outline_text(void *state, const XML_Char *text, int length) {
    OutlineSvg *svg = state;
    if (!svg->title_depth) return;
    CHECK(length >= 0 && svg->title_length + (size_t)length < sizeof(svg->title));
    memcpy(svg->title + svg->title_length, text, (size_t)length);
    svg->title_length += (size_t)length; svg->title[svg->title_length] = '\0';
}
static void outline_end(void *state, const XML_Char *name) {
    (void)name; OutlineSvg *svg = state;
    if (svg->depth == svg->title_depth) svg->title_depth = 0;
    if (svg->depth == svg->node_depth) svg->node_depth = 0;
    CHECK(svg->depth > 0); --svg->depth;
}
static void managed_outline_case(const char *directory, enum OutlineCase mode) {
    reset(0); outline_case_mode = mode;
    char input[1024], svg_path[1024], result[1024], raw[1024];
    fixture_path(input, sizeof(input), directory, "owned.dot"); fixture_path(svg_path, sizeof(svg_path), directory, "layout.svg");
    fixture_path(result, sizeof(result), directory, "result.json"); fixture_path(raw, sizeof(raw), directory, "layout.svg.raw");
    absent(input); absent(svg_path); absent(result); absent(raw);
    const char *source = mode == OUTLINE_HTML ? outline_html : (mode == OUTLINE_ALIGNED ? outline_aligned : outline_corpus);
    FILE *file = fopen(input, "wb"); CHECK(file);
    const size_t source_length = strlen(source);
    CHECK(fwrite(source, 1, source_length, file) == source_length && fclose(file) == 0);
    char *argv[] = {"font-shim-fixture", "--dot", input, svg_path, result, NULL};
    const int status = alldoc_dot_main_with_font_plan(5, argv, plan);
    size_t length; char *json = read_file(result, 65536, &length); CHECK(length);
    absent(raw); released_once(); CHECK(layout_count == 0 && label_count > 0);
    if (mode != OUTLINE_OK) {
        CHECK(status == 2 && strncmp(json, "{\"ok\":false,", 12) == 0 && strstr(json, "\"errorKind\":\"renderer\""));
        CHECK(!strstr(json, "\"ok\":true") && !strstr(json, "\"width\"") && !strstr(json, "\"semanticGraph\""));
        if (mode == OUTLINE_HTML || mode == OUTLINE_ALIGNED)
            CHECK(strstr(json, "\"error\":\"Outline labels with HTML formatting or edge alignment are not supported yet.\""));
        if (mode == OUTLINE_GETTER) CHECK(getter_failures > 0);
        if (mode == OUTLINE_USAGE) CHECK(usage_failures > 0);
        if (mode == OUTLINE_BUDGET) {
            CHECK(budget_failures == 1 && path_resolutions == 2 && label_count == 1);
            CHECK(strstr(json, "\"error\":\"The rendered diagram exceeds the native SVG byte limit.\""));
        }
        absent(svg_path);
    } else {
        CHECK(status == 0 && label_count == 4 && path_resolutions == 4);
        CHECK(strncmp(json, "{\"ok\":true,", 11) == 0);
        char *image = read_file(svg_path, PATH_BUDGET, &length);
        XML_Parser parser = XML_ParserCreate(NULL); CHECK(parser); OutlineSvg svg = {0};
        XML_SetUserData(parser, &svg); XML_SetElementHandler(parser, outline_start, outline_end); XML_SetCharacterDataHandler(parser, outline_text);
        CHECK(XML_Parse(parser, image, (int)length, XML_TRUE) == XML_STATUS_OK);
        CHECK(svg.depth == 0 && svg.node_depth == 0);
        for (unsigned i = 0; i < 4; ++i) {
            const OutlineNode *node = &svg.nodes[i]; CHECK(node->polygons == 1);
            CHECK(fabs((node->right - node->left) - 15.0) <= .01); /* Zero ink keeps its advance. */
            CHECK(node->paths == (i == 3 ? 0 : 2));
            const double left = (node->left + node->right) * .5 - 7.5;
            for (unsigned j = 0; j < node->paths; ++j) {
                CHECK(fabs(node->x[j] - (left + (j == 0 ? 0 : 8))) <= .01);
                CHECK(fabs(node->y[j] - (node->top + 9.8)) <= .01);
                CHECK(fabs(node->scale[j] - .014) <= 1e-15); /* .01 rounding would fail. */
            }
            if (node->paths) CHECK(fabs(node->y[0] - node->y[1]) <= 1e-12);
        }
        CHECK(total_elements == 3 * (path_commands(path_a) + path_commands(path_b)));
        CHECK(remaining_bytes == PATH_BUDGET - 3 * (sizeof(path_a) + sizeof(path_b)) - 1);
        XML_ParserFree(parser); free(image);
    }
    free(json); remove_owned(input); remove_owned(svg_path); remove_owned(result); absent(raw);
}

/* Direct callback supplement only: this does not assert Graphviz cleanup. */
static void poison_free(void *ignored) { (void)ignored; CHECK(0); }
static void direct_ownership_supplement(void) {
    reset(0); CHECK(alldoc_dot_fonts_begin(NULL, PATH_BUDGET) == NULL);
    AlldocDotFontScope *scope = alldoc_dot_fonts_begin(plan, PATH_BUDGET); CHECK(scope != NULL);
    CHECK(alldoc_dot_fonts_begin(plan, PATH_BUDGET) == NULL && alldoc_dot_fonts_status(scope) == 0);
    gvplugin_library_t *library = alldoc_dot_fonts_library(scope); CHECK(library);
    gvtextlayout_engine_t *engine = NULL;
    for (size_t i = 0; library->apis[i].types; ++i)
        if (library->apis[i].api == API_textlayout) engine = library->apis[i].types[0].engine;
    CHECK(engine != NULL);
    textfont_t font = {0}; font.name = "Requested Family"; font.size = 14;
    textspan_t span = {0}; span.str = "Plain"; span.font = &font;
    span.layout = &plan_token; span.free_layout = poison_free;
    CHECK(engine->textlayout(&span, NULL)); span.free_layout(span.layout);
    CHECK(alldoc_dot_fonts_end(scope) == 0); released_once();
    scope = alldoc_dot_fonts_begin(plan, PATH_BUDGET); CHECK(scope != NULL); library = alldoc_dot_fonts_library(scope);
    engine = NULL;
    for (size_t i = 0; library->apis[i].types; ++i)
        if (library->apis[i].api == API_textlayout) engine = library->apis[i].types[0].engine;
    CHECK(engine != NULL && engine->textlayout(&span, NULL));
    CHECK(alldoc_dot_fonts_end(scope) == EXPECTED_SHIM_CLEANUP); released_once();
    /* No use of the freed scope/layout; the next request confirms binding release. */
    scope = alldoc_dot_fonts_begin(plan, PATH_BUDGET); CHECK(scope != NULL && alldoc_dot_fonts_end(scope) == 0);
}
int main(int argc, char **argv) {
    CHECK(argc == 2);
    char directory[1024]; fixture_path(directory, sizeof(directory), argv[1], "alldoc-dot-font-fixture-XXXXXX");
    CHECK(mkdtemp(directory) != NULL);
    managed_case(directory, 0, 0, GEOMETRY_VALID);
    managed_case(directory, 2, 0, GEOMETRY_VALID);
    managed_case(directory, 0, 1, GEOMETRY_VALID);
    managed_case(directory, 0, 0, WRONG_AGGREGATE_WIDTH);
    managed_case(directory, 0, 0, SHIFTED_SECOND_RUN);
    direct_ownership_supplement();
    for (enum OutlineCase mode = OUTLINE_OK; mode <= OUTLINE_BUDGET; ++mode)
        managed_outline_case(directory, mode);
    CHECK(rmdir(directory) == 0);
    puts("PASS: managed Graphviz text/path geometry and ownership with fake fonts; no real shaping or raster parity");
    return EXIT_SUCCESS;
}
