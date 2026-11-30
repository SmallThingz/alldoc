/* Offside Graphviz 16.1 adapter. Managed entry only; no font lookup or renderer fallback here. */
#include "alldoc_dot_selection.h"
#include <gvplugin_render.h>
#include <gvplugin_textlayout.h>
#include <gvio.h>
#include <math.h>
#include <stdint.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

extern gvplugin_installed_t gvdevice_svg_types[];
extern gvplugin_installed_t gvrender_svg_types[];

typedef struct SpanOwner SpanOwner;
struct SpanOwner {
    SpanOwner *next;
    const AlldocDiagramLabel *label;
    const AlldocDiagramTextLayout *text; /* Borrowed from label for TEXT only. */
    int kind;
    size_t runs;
    size_t glyphs;
    double advance;
};

enum { OWNER_BUCKETS = 1024, SHIM_STATE = 100, SHIM_ALLOCATION = 101,
       SHIM_ALIAS = 102, SHIM_CLEANUP = 103, SHIM_MIXED_EDGE = 104,
       SHIM_OUTLINE_REPRESENTATION = 105, SHIM_PAINT = 106, SHIM_OUTPUT = 107 };
struct AlldocDotFontScope {
    const AlldocDiagramFontPlan *plan; /* Caller retains it through end(). */
    int failure;
    size_t live;
    size_t path_bytes_remaining;
    AlldocDotSelectionObserver *selection;
    void *stream;
    size_t (*offset)(void *);
    SpanOwner *owners[OWNER_BUCKETS];
    gvrender_engine_t render;
    void (*original_textspan)(GVJ_t *, pointf, textspan_t *);
    void (*original_begin_label)(GVJ_t *, label_type);
    void (*original_end_label)(GVJ_t *);
    label_type label;
    bool label_active;
    gvtextlayout_engine_t textlayout;
    gvplugin_installed_t render_types[3];
    gvplugin_installed_t text_types[2];
    gvplugin_api_t apis[4];
    gvplugin_library_t library;
};

/* Graphviz callbacks lack a context argument. One isolated request owns this
 * thread-local binding; it is not a claim that Graphviz itself is thread-safe. */
static _Thread_local AlldocDotFontScope *active_scope;
static atomic_flag scope_admitted = ATOMIC_FLAG_INIT;

static void latch(AlldocDotFontScope *scope, int failure) {
    if (scope && !scope->failure) scope->failure = failure ? failure : SHIM_STATE;
}
static size_t bucket(const void *pointer) {
    return ((uintptr_t)pointer >> 4) % OWNER_BUCKETS;
}
static size_t bounded_length(const char *text, size_t limit) {
    size_t length = 0;
    while (length < limit && text[length]) ++length;
    return length;
}
static SpanOwner **find_owner(AlldocDotFontScope *scope, const void *pointer) {
    if (!scope || !pointer) return NULL;
    SpanOwner **slot = &scope->owners[bucket(pointer)];
    /* Only traverse our allocated list, with a live-owner upper bound. Never
     * dereference the supplied layout until its address is found in that list. */
    size_t remaining = scope->live;
    while (*slot && remaining) {
        if (*slot == pointer) return slot;
        slot = &(*slot)->next;
        --remaining;
    }
    return NULL;
}
static void release_layout(void *layout) {
    AlldocDotFontScope *scope = active_scope;
    SpanOwner **slot = find_owner(scope, layout);
    if (!slot) { latch(scope, SHIM_STATE); return; }
    SpanOwner *owner = *slot;
    *slot = owner->next;
    --scope->live;
    alldoc_diagram_release_label(owner->label);
    free(owner);
}
static int valid_alias(const char *alias) {
    static const char prefix[] = "alldoc-font-";
    if (!alias || strncmp(alias, prefix, sizeof(prefix) - 1) != 0) return 0;
    size_t i = sizeof(prefix) - 1;
    for (size_t end = i + 64; i < end; ++i)
        if (!((alias[i] >= '0' && alias[i] <= '9') || (alias[i] >= 'a' && alias[i] <= 'f'))) return 0;
    return alias[i] == '\0';
}
static uint32_t requested_weight(const textfont_t *font) {
    if (font->flags & HTML_BF) return 700;
    const PostscriptAlias *alias = font->postscript_alias;
    const char *weight = alias ? alias->weight : NULL;
    if (!weight || strcmp(weight, "book") == 0 || strcmp(weight, "roman") == 0) return 400;
    if (strcmp(weight, "light") == 0) return 300;
    if (strcmp(weight, "medium") == 0) return 500;
    if (strcmp(weight, "demi") == 0) return 600;
    if (strcmp(weight, "bold") == 0) return 700;
    return 0; /* A new upstream alias needs an explicit semantic mapping. */
}
static uint8_t requested_italic(const textfont_t *font) {
    if (font->flags & HTML_IF) return 1;
    const PostscriptAlias *alias = font->postscript_alias;
    return alias && alias->style &&
        (strcmp(alias->style, "italic") == 0 || strcmp(alias->style, "oblique") == 0);
}
static bool valid_metrics(const AlldocDiagramTextMetrics *metrics) {
    return isfinite(metrics->advance_width) && metrics->advance_width >= 0.0 &&
        isfinite(metrics->ascent) && metrics->ascent >= 0.0 &&
        isfinite(metrics->descent) && metrics->descent >= 0.0 &&
        isfinite(metrics->line_height) && metrics->line_height > 0.0;
}
static int selected_style(const AlldocExactDiagramFace *face,
                          const char **alias, uint32_t *weight, uint8_t *italic) {
    if (!face) return ALLDOC_DIAGRAM_MEASURE_INVALID_METRICS;
    const int status = alldoc_diagram_face_style(face, weight, italic);
    if (status) return status;
    *alias = alldoc_diagram_face_alias(face);
    return valid_alias(*alias) && *weight >= 1 && *weight <= 1000 && *italic <= 1
        ? 0 : ALLDOC_DIAGRAM_MEASURE_INVALID_METRICS;
}
static int validate_runs(const AlldocDiagramTextLayout *text, const char *source,
                         size_t length, const AlldocDiagramTextMetrics *aggregate,
                         size_t *out_count) {
    if (!text) return ALLDOC_DIAGRAM_MEASURE_INVALID_METRICS;
    const size_t count = alldoc_diagram_text_run_count(text);
    /* Each nonempty run consumes at least one original byte. The unchanged
     * empty-span fast path owns exactly one zero-length run and real metrics. */
    if (!count || count > (length ? length : 1)) return ALLDOC_DIAGRAM_MEASURE_INVALID_METRICS;
    size_t consumed = 0;
    /* The native LTR contract publishes contiguous prefix sums, not discretionary
     * gaps. Validate those same additions and the extents used by Graphviz. */
    double expected_x = 0.0;
    for (size_t i = 0; i < count; ++i) {
        AlldocDiagramTextRun run = {0};
        int status = alldoc_diagram_text_run_at(text, i, &run);
        if (status) return status;
        if (run.byte_start != consumed || run.byte_length > length - consumed ||
            (!run.byte_length && (length || count != 1)) || !run.text ||
            bounded_length(run.text, run.byte_length + 1) != run.byte_length ||
            memcmp(run.text, source + consumed, run.byte_length) != 0 ||
            !valid_metrics(&run.metrics) || !isfinite(run.x) || run.x != expected_x ||
            (!length && run.metrics.advance_width != 0.0) ||
            run.metrics.ascent > aggregate->ascent || run.metrics.descent > aggregate->descent ||
            !isfinite(run.x + run.metrics.advance_width))
            return ALLDOC_DIAGRAM_MEASURE_INVALID_METRICS;
        const char *alias = NULL;
        uint32_t weight = 0; uint8_t italic = 0;
        status = selected_style(run.face, &alias, &weight, &italic);
        if (status) return status;
        expected_x += run.metrics.advance_width;
        consumed += run.byte_length;
    }
    if (consumed != length || expected_x != aggregate->advance_width)
        return ALLDOC_DIAGRAM_MEASURE_INVALID_METRICS;
    *out_count = count;
    return 0;
}
static bool source_range(const char *source, size_t length, size_t start, size_t count) {
    if (!count || start >= length || count > length - start) return false;
    /* Native validates UTF-8; these constant-time checks preserve scalar edges. */
    return ((unsigned char)source[start] & 0xc0) != 0x80 &&
        (start + count == length || ((unsigned char)source[start + count] & 0xc0) != 0x80);
}
static int validate_paths(AlldocDotFontScope *scope, const AlldocDiagramLabel *label,
                          const char *source, size_t length,
                          const AlldocDiagramTextMetrics *aggregate, size_t *out_glyphs,
                          size_t *out_bytes) {
    size_t elements = 0, bytes = 0;
    int status = alldoc_diagram_label_path_usage(label, &elements, &bytes);
    if (status) return status;
    if (elements > scope->path_bytes_remaining || bytes > scope->path_bytes_remaining)
        return ALLDOC_LABEL_PATH_LIMIT;
    const size_t glyphs = alldoc_diagram_label_glyph_count(label);
    const size_t clusters = alldoc_diagram_label_cluster_count(label);
    /* Every glyph owns a CString (even zero ink). Each logical cluster consumes
     * at least one source byte; glyph ranges may repeat and ink may overhang. */
    if (!length || !clusters || clusters > length || glyphs > bytes || elements > bytes)
        return ALLDOC_LABEL_INVALID_GEOMETRY;
    size_t consumed = 0;
    double expected_x = 0.0;
    for (size_t i = 0; i < clusters; ++i) {
        AlldocDiagramCluster cluster = {0};
        status = alldoc_diagram_label_cluster_at(label, i, &cluster);
        if (status) return status;
        if (!source_range(source, length, cluster.byte_start, cluster.byte_length) ||
            cluster.byte_length > length - consumed || !isfinite(cluster.x) ||
            cluster.x != expected_x || !isfinite(cluster.advance) || cluster.advance < 0.0 ||
            !isfinite(cluster.ascent) || cluster.ascent < 0.0 || cluster.ascent > aggregate->ascent ||
            !isfinite(cluster.descent) || cluster.descent < 0.0 || cluster.descent > aggregate->descent ||
            !isfinite(expected_x + cluster.advance)) return ALLDOC_LABEL_INVALID_CLUSTERS;
        consumed += cluster.byte_length;
        expected_x += cluster.advance;
    }
    if (consumed != length || expected_x != aggregate->advance_width)
        return ALLDOC_LABEL_INVALID_CLUSTERS;
    size_t actual_bytes = 0, actual_elements = 0;
    for (size_t i = 0; i < glyphs; ++i) {
        AlldocDiagramGlyph glyph = {0};
        status = alldoc_diagram_label_glyph_at(label, i, &glyph);
        if (status) return status;
        if (!source_range(source, length, glyph.byte_start, glyph.byte_length) ||
            !isfinite(glyph.x) || !isfinite(glyph.y) || !isfinite(glyph.scale) || glyph.scale <= 0.0 ||
            !glyph.path_d || actual_bytes >= bytes || glyph.path_bytes >= bytes - actual_bytes ||
            bounded_length(glyph.path_d, glyph.path_bytes + 1) != glyph.path_bytes)
            return ALLDOC_LABEL_INVALID_GEOMETRY;
        const char *alias = NULL;
        uint32_t weight = 0; uint8_t italic = 0;
        status = selected_style(glyph.face, &alias, &weight, &italic);
        if (status) return status;
        for (size_t j = 0; j < glyph.path_bytes; ++j) {
            const unsigned char c = (unsigned char)glyph.path_d[j];
            if (c == 'M' || c == 'L' || c == 'Q' || c == 'C' || c == 'Z') ++actual_elements;
            else if (!((c >= '0' && c <= '9') || c == ' ' || c == ',' ||
                       c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E'))
                return ALLDOC_LABEL_INVALID_GEOMETRY;
        }
        actual_bytes += glyph.path_bytes + 1;
    }
    if (actual_bytes != bytes || actual_elements != elements)
        return ALLDOC_LABEL_INVALID_GEOMETRY;
    *out_glyphs = glyphs; *out_bytes = bytes;
    return 0;
}
static bool layout_span(textspan_t *span, char **fontpath) {
    AlldocDotFontScope *scope = active_scope;
    if (!scope || scope->failure) return false;
    if (!span || !span->font || !span->font->name || !span->str ||
        !isfinite(span->font->size) || span->font->size <= 0.0) {
        latch(scope, ALLDOC_DIAGRAM_MEASURE_INVALID_ARGUMENT); return false;
    }
    /* HTML reuses an uninitialized stack span. Its previous layout has already
     * moved to an HTML item; never inspect or release that incoming value. */
    const size_t family_length = bounded_length(span->font->name, 513);
    const size_t text_length = bounded_length(span->str, 65537);
    const uint32_t weight = requested_weight(span->font);
    if (!weight || family_length > 512 || text_length > 65536) {
        latch(scope, ALLDOC_DIAGRAM_MEASURE_INVALID_ARGUMENT); return false;
    }
    const AlldocDiagramLabel *label = NULL;
    AlldocDiagramTextMetrics metrics = {0};
    int status;
    AlldocDotSelectionObserver *observer = scope->selection;
    if (observer) {
        status = observer->resolve(scope->plan, (const uint8_t *)span->font->name, family_length,
            weight, requested_italic(span->font), (const uint8_t *)span->str, text_length,
            span->font->size, 0, scope->path_bytes_remaining, scope->path_bytes_remaining,
            observer->remaining_clusters, observer->remaining_glyphs, &label, &metrics);
    } else {
        status = alldoc_diagram_resolve_label(scope->plan,
        (const unsigned char *)span->font->name, family_length, weight, requested_italic(span->font),
        (const unsigned char *)span->str, text_length, span->font->size, 0,
        scope->path_bytes_remaining, scope->path_bytes_remaining, &label, &metrics);
    }
    if (status) { latch(scope, status); return false; }
    const unsigned char *logical = NULL;
    size_t logical_length = 0, runs = 0, glyphs = 0, bytes = 0;
    const int kind = label ? alldoc_diagram_label_kind(label) : 0;
    const AlldocDiagramTextLayout *text = NULL;
    status = label ? alldoc_diagram_label_logical(label, &logical, &logical_length)
                   : ALLDOC_DIAGRAM_MEASURE_INVALID_METRICS;
    if (!status && (!valid_metrics(&metrics) || logical_length != text_length ||
                    (text_length && (!logical || memcmp(logical, span->str, text_length) != 0))))
        status = ALLDOC_DIAGRAM_MEASURE_INVALID_METRICS;
    if (!status) {
        if (kind == ALLDOC_LABEL_TEXT) {
            text = alldoc_diagram_label_text(label);
            status = validate_runs(text, span->str, text_length, &metrics, &runs);
        } else if (kind == ALLDOC_LABEL_PATHS) {
            status = validate_paths(scope, label, span->str, text_length, &metrics,
                                    &glyphs, &bytes);
        } else status = ALLDOC_DIAGRAM_MEASURE_INVALID_METRICS;
    }
    if (status) {
        if (label) alldoc_diagram_release_label(label);
        latch(scope, status); return false;
    }
    SpanOwner *owner = calloc(1, sizeof(*owner));
    if (!owner) { alldoc_diagram_release_label(label); latch(scope, SHIM_ALLOCATION); return false; }
    if (observer) {
        size_t clusters_used = 0, glyphs_used = 0;
        if (observer->usage(label, &clusters_used, &glyphs_used) ||
            clusters_used > observer->remaining_clusters || glyphs_used > observer->remaining_glyphs) {
            observer->omit(observer->state, "invalid_shape_usage");
            observer->remaining_clusters = observer->remaining_glyphs = 0;
        } else {
            observer->remaining_clusters -= clusters_used;
            observer->remaining_glyphs -= glyphs_used;
        }
    }
    owner->label = label; owner->text = text; owner->kind = kind;
    owner->runs = runs; owner->glyphs = glyphs; owner->advance = metrics.advance_width;
    /* Debit once per acquired Label. A repeated draw never renews its capacity;
     * the worker's final raw-SVG bound separately counts markup and repeated ink. */
    scope->path_bytes_remaining -= bytes;
    const size_t index = bucket(owner);
    owner->next = scope->owners[index]; scope->owners[index] = owner; ++scope->live;
    span->layout = owner;
    span->free_layout = release_layout;
    span->size.x = metrics.advance_width;
    span->size.y = metrics.line_height;
    span->yoffset_layout = metrics.ascent;
    /* All merged runs share this aggregate baseline. Plain labels start at
     * top-point_size; HTML uses its separately reconciled draw convention. */
    span->yoffset_centerline = span->font->size - metrics.ascent;
    if (fontpath) {
        const AlldocExactDiagramFace *face = NULL;
        if (kind == ALLDOC_LABEL_TEXT) {
            AlldocDiagramTextRun first = {0};
            status = alldoc_diagram_text_run_at(text, 0, &first);
            face = first.face;
        } else if (glyphs) {
            AlldocDiagramGlyph first = {0};
            status = alldoc_diagram_label_glyph_at(label, 0, &first);
            face = first.face;
        }
        if (status) {
            release_layout(owner); span->layout = NULL; span->free_layout = NULL;
            latch(scope, status); return false;
        }
        *fontpath = face ? (char *)alldoc_diagram_face_alias(face) : NULL;
    }
    return true;
}
static void svg_begin_label(GVJ_t *job, label_type type) {
    AlldocDotFontScope *scope = active_scope;
    if (!scope || scope->failure) return;
    if (scope->label_active || (type != LABEL_PLAIN && type != LABEL_HTML)) {
        latch(scope, SHIM_STATE); return;
    }
    scope->label = type;
    scope->label_active = true;
    if (scope->original_begin_label) scope->original_begin_label(job, type);
}
static void svg_end_label(GVJ_t *job) {
    AlldocDotFontScope *scope = active_scope;
    if (!scope) return;
    if (!scope->label_active) { latch(scope, SHIM_STATE); return; }
    if (scope->original_end_label) scope->original_end_label(job);
    scope->label_active = false;
}
static void svg_run(AlldocDotFontScope *scope, GVJ_t *job, pointf point,
                    const textspan_t *span, const AlldocDiagramTextRun *run, bool mixed) {
    const char *selected_alias = NULL;
    uint32_t actual_weight = 0; uint8_t actual_italic = 0;
    int status = selected_style(run->face, &selected_alias, &actual_weight, &actual_italic);
    if (status) { latch(scope, status); return; }
    char weight[5];
    const int written = snprintf(weight, sizeof(weight), "%u", (unsigned)actual_weight);
    if (written < 1 || (size_t)written >= sizeof(weight)) { latch(scope, SHIM_STATE); return; }
    char *alias = (char *)selected_alias;
    char *style = actual_italic ? "italic" : "normal";
    /* Exact alias/style remain authoritative in all Graphviz fontnames modes;
     * requested B/I cannot synthesize style after real-face substitution. */
    PostscriptAlias selected = {0};
    selected.name = alias; selected.family = alias; selected.svg_font_family = alias;
    selected.weight = weight; selected.svg_font_weight = weight;
    selected.style = style; selected.svg_font_style = style;
    textfont_t font = {0};
    font.name = alias; font.color = span->font->color; font.size = span->font->size;
    font.flags = span->font->flags & ~(HTML_BF | HTML_IF);
    font.postscript_alias = &selected;
    /* HTML leaves free_layout uninitialized on this borrowed draw span. Run
     * strings and faces borrow the one text owner; no per-draw allocation. */
    textspan_t rendered = {0};
    rendered.str = (char *)run->text; rendered.font = &font; rendered.layout = span->layout;
    rendered.yoffset_layout = span->yoffset_layout; rendered.yoffset_centerline = span->yoffset_centerline;
    rendered.size = span->size; rendered.just = mixed ? 'l' : span->just;
    if (mixed) rendered.size.x = run->metrics.advance_width;
    /* Simple HTML's layout already clamps its aggregate correction at zero.
     * Plain negative offsets and complex HTML's positive offset remain intact. */
    if (scope->label == LABEL_HTML && rendered.yoffset_centerline < 0.0)
        rendered.yoffset_centerline = 0.0;
    scope->original_textspan(job, point, &rendered);
}
static bool svg_write(AlldocDotFontScope *scope, GVJ_t *job, const char *text) {
    if (scope->failure) return false;
    if (gvputs(job, text) == EOF) { latch(scope, SHIM_OUTPUT); return false; }
    return true;
}
static bool svg_number(AlldocDotFontScope *scope, GVJ_t *job, double value) {
    char number[64];
    if (!isfinite(value)) { latch(scope, ALLDOC_LABEL_INVALID_GEOMETRY); return false; }
    const int count = snprintf(number, sizeof(number), "%.17g", value == 0.0 ? 0.0 : value);
    if (count <= 0 || (size_t)count >= sizeof(number)) { latch(scope, SHIM_OUTPUT); return false; }
    /* Never publish a locale decimal separator as SVG syntax. The isolated
     * worker normally uses the C locale; do not mutate process locale here. */
    for (int i = 0; i < count; ++i)
        if (!((number[i] >= '0' && number[i] <= '9') || number[i] == '-' ||
              number[i] == '+' || number[i] == '.' || number[i] == 'e' || number[i] == 'E')) {
            latch(scope, SHIM_OUTPUT); return false;
        }
    return svg_write(scope, job, number);
}
static bool svg_label_paint(AlldocDotFontScope *scope, GVJ_t *job) {
    const gvcolor_t color = job->obj->pencolor;
    if (color.type == COLOR_STRING) {
        if (!color.u.string) { latch(scope, SHIM_PAINT); return false; }
        if (!svg_write(scope, job, " fill=\"")) return false;
        if (gvputs_xml(job, color.u.string) == EOF) { latch(scope, SHIM_OUTPUT); return false; }
        return svg_write(scope, job, "\"");
    }
    if (color.type == RGBA_BYTE) {
        char rgb[8];
        const int written = snprintf(rgb, sizeof(rgb), "#%02x%02x%02x",
            (unsigned)color.u.rgba[0], (unsigned)color.u.rgba[1], (unsigned)color.u.rgba[2]);
        if (written != 7) { latch(scope, SHIM_PAINT); return false; }
        if (!svg_write(scope, job, " fill=\"") || !svg_write(scope, job, rgb) ||
            !svg_write(scope, job, "\"")) return false;
        if (color.u.rgba[3] < 255 &&
            (!svg_write(scope, job, " fill-opacity=\"") ||
             !svg_number(scope, job, (double)color.u.rgba[3] / 255.0) ||
             !svg_write(scope, job, "\""))) return false;
        return true;
    }
    latch(scope, SHIM_PAINT); return false;
}
static double span_left(double x, char just, double advance) {
    if (just == 'r') return x - advance;
    if (just == 'l') return x;
    return x - advance / 2.0;
}
static void svg_paths(AlldocDotFontScope *scope, GVJ_t *job, pointf point,
                      const textspan_t *span, const SpanOwner *owner) {
    if (scope->label != LABEL_PLAIN || job->obj->labeledgealigned ||
        (span->font->flags & ~(HTML_BF | HTML_IF))) {
        latch(scope, SHIM_OUTLINE_REPRESENTATION); return;
    }
    const double left = span_left(point.x, span->just, owner->advance);
    /* Match the original SVG text emitter's baseline before adding native
     * y-down glyph positions. The native path is already y-down: no second flip. */
    const double baseline = -(point.y + span->yoffset_centerline);
    if (!isfinite(left) || !isfinite(baseline)) { latch(scope, ALLDOC_LABEL_INVALID_GEOMETRY); return; }
    for (size_t i = 0; i < owner->glyphs && !scope->failure; ++i) {
        AlldocDiagramGlyph glyph = {0};
        const int status = alldoc_diagram_label_glyph_at(owner->label, i, &glyph);
        if (status) { latch(scope, status); return; }
        if (!glyph.path_bytes) continue; /* Spacing still owns its advance. */
        const double x = left + glyph.x, y = baseline + glyph.y;
        if (!isfinite(x) || !isfinite(y)) { latch(scope, ALLDOC_LABEL_INVALID_GEOMETRY); return; }
        if (!svg_write(scope, job, "<path") || !svg_label_paint(scope, job) ||
            !svg_write(scope, job, " stroke=\"none\" transform=\"translate(") ||
            !svg_number(scope, job, x) || !svg_write(scope, job, " ") ||
            !svg_number(scope, job, y) || !svg_write(scope, job, ") scale(") ||
            !svg_number(scope, job, glyph.scale) || !svg_write(scope, job, ")\" d=\"")) return;
        /* One path keeps all contours together, preserving nonzero-winding counters. */
        if (gvwrite(job, glyph.path_d, glyph.path_bytes) != glyph.path_bytes) {
            latch(scope, SHIM_OUTPUT); return;
        }
        if (!svg_write(scope, job, "\"/>\n")) return;
    }
}
static void svg_span(GVJ_t *job, pointf point, textspan_t *span) {
    AlldocDotFontScope *scope = active_scope;
    if (!scope || scope->failure) return;
    if (!scope->label_active || !job || !job->obj || !span || !span->font) {
        latch(scope, SHIM_STATE); return;
    }
    SpanOwner **slot = find_owner(scope, span->layout);
    if (!slot) { latch(scope, SHIM_STATE); return; }
    const SpanOwner *owner = *slot;
    if (owner->kind == ALLDOC_LABEL_PATHS) { svg_paths(scope, job, point, span, owner); return; }
    const bool mixed = owner->runs > 1;
    /* The original textPath emitter ignores point.x and uses a fixed path
     * origin. Repeated calls would overlap runs; do not discard edge alignment. */
    if (mixed && job->obj->labeledgealigned) { latch(scope, SHIM_MIXED_EDGE); return; }
    const double left = mixed ? span_left(point.x, span->just, owner->advance) : point.x;
    for (size_t i = 0; i < owner->runs && !scope->failure; ++i) {
        AlldocDiagramTextRun run = {0};
        const int status = alldoc_diagram_text_run_at(owner->text, i, &run);
        if (status) { latch(scope, status); return; }
        pointf at = point;
        if (mixed) at.x = left + run.x;
        if (!isfinite(at.x) || !isfinite(at.y)) { latch(scope, SHIM_STATE); return; }
        svg_run(scope, job, at, span, &run, mixed);
    }
}

static void svg_span_watched(GVJ_t *job, pointf point, textspan_t *span) {
    AlldocDotFontScope *scope = active_scope;
    if (!scope || scope->failure) return;
    const size_t first = scope->offset(scope->stream);
    svg_span(job, point, span);
    if (scope->failure) return;
    const size_t end = scope->offset(scope->stream);
    SpanOwner **slot = find_owner(scope, span->layout);
    if (!slot || first == SIZE_MAX || end == SIZE_MAX || end < first) {
        scope->selection->omit(scope->selection->state, "stream_positions_unavailable");
        return;
    }
    const SpanOwner *owner = *slot;
    const uint8_t plain = scope->label == LABEL_PLAIN && !job->obj->labeledgealigned &&
                          !(span->font->flags & ~(HTML_BF | HTML_IF));
    scope->selection->occurrence(scope->selection->state, owner->label, first, end,
        owner->runs, span_left(point.x, span->just, owner->advance),
        -(point.y + span->yoffset_centerline), span->font->size, plain);
}
void alldoc_dot_fonts_observe_layout(AlldocDotFontScope *scope, AlldocDotSelectionObserver *observer) {
    if (scope && scope == active_scope) scope->selection = observer;
}
void alldoc_dot_fonts_observe_stream(AlldocDotFontScope *scope, void *stream, size_t (*offset)(void *)) {
    if (!scope || scope != active_scope || !scope->selection) return;
    scope->stream = stream;
    scope->offset = offset;
    scope->render.textspan = stream && offset ? svg_span_watched : svg_span;
}
AlldocDotFontScope *alldoc_dot_fonts_begin(const AlldocDiagramFontPlan *plan, size_t path_byte_budget) {
    if (!plan || active_scope) return NULL;
    /* This pinned emitter exports exactly svg and svg_inline plus its terminator. */
    if (!gvrender_svg_types[0].type || strcmp(gvrender_svg_types[0].type, "svg") != 0 ||
        !gvrender_svg_types[1].type || strcmp(gvrender_svg_types[1].type, "svg_inline") != 0 ||
        gvrender_svg_types[2].type || !gvrender_svg_types[0].engine ||
        gvrender_svg_types[1].engine != gvrender_svg_types[0].engine) return NULL;
    const gvrender_engine_t *original = gvrender_svg_types[0].engine;
    if (!original->textspan) return NULL;
    if (atomic_flag_test_and_set_explicit(&scope_admitted, memory_order_acquire)) return NULL;
    AlldocDotFontScope *scope = calloc(1, sizeof(*scope));
    if (!scope) {
        atomic_flag_clear_explicit(&scope_admitted, memory_order_release);
        return NULL;
    }
    scope->plan = plan;
    /* Kurbo writes an explicit command byte per element, so this same existing
     * byte allowance is also a conservative element allowance. */
    scope->path_bytes_remaining = path_byte_budget;
    scope->render = *original;
    scope->original_textspan = original->textspan;
    scope->original_begin_label = original->begin_label;
    scope->original_end_label = original->end_label;
    scope->render.begin_label = svg_begin_label;
    scope->render.end_label = svg_end_label;
    scope->render.textspan = svg_span;
    scope->textlayout.textlayout = layout_span;
    for (size_t i = 0; i < 2; ++i) {
        scope->render_types[i] = gvrender_svg_types[i];
        scope->render_types[i].engine = &scope->render;
    }
    scope->text_types[0] = (gvplugin_installed_t){0, "textlayout", 100, &scope->textlayout, NULL};
    scope->apis[0] = (gvplugin_api_t){API_device, gvdevice_svg_types};
    scope->apis[1] = (gvplugin_api_t){API_render, scope->render_types};
    scope->apis[2] = (gvplugin_api_t){API_textlayout, scope->text_types};
    scope->library = (gvplugin_library_t){"core", scope->apis};
    active_scope = scope;
    return scope;
}
gvplugin_library_t *alldoc_dot_fonts_library(AlldocDotFontScope *scope) {
    if (!scope || scope != active_scope) return NULL;
    return &scope->library;
}
int alldoc_dot_fonts_status(const AlldocDotFontScope *scope) {
    return scope && scope == active_scope ? scope->failure : SHIM_STATE;
}
const char *alldoc_dot_fonts_error(const AlldocDotFontScope *scope) {
    if (!scope || scope != active_scope) return NULL;
    switch (scope->failure) {
    case SHIM_MIXED_EDGE: return "Mixed fonts on edge-aligned labels are not supported yet.";
    case SHIM_OUTLINE_REPRESENTATION:
        return "Outline labels with HTML formatting or edge alignment are not supported yet.";
    case ALLDOC_LABEL_PATH_LIMIT: return "The rendered diagram exceeds the native SVG byte limit.";
    case SHIM_PAINT: return "The diagram label color is not supported.";
    default: return NULL;
    }
}
int alldoc_dot_fonts_end(AlldocDotFontScope *scope) {
    if (!scope || scope != active_scope) return SHIM_STATE;
    /* Call only after gvFreeLayout, agclose and gvFreeContext. Leftover owners
     * are reclaimed, but cannot count as a successful complete cleanup. */
    if (scope->live || scope->label_active) latch(scope, SHIM_CLEANUP);
    for (size_t i = 0; i < OWNER_BUCKETS; ++i) {
        SpanOwner *owner = scope->owners[i];
        while (owner) {
            SpanOwner *next = owner->next;
            alldoc_diagram_release_label(owner->label);
            free(owner); owner = next;
        }
    }
    const int failure = scope->failure;
    active_scope = NULL;
    free(scope);
    atomic_flag_clear_explicit(&scope_admitted, memory_order_release);
    return failure;
}
