// Offside Graphviz 16.1 worker candidate. No APK installation is selected by this file.
#define _GNU_SOURCE 1
#include <gvc.h>
#include <cgraph.h>
#include <expat.h>
#include <algorithm>
#include <cerrno>
#include <cctype>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <iterator>
#include <limits>
#include <memory>
#include <stdexcept>
#include <string>
#include <string_view>
#include <sys/stat.h>
#include <unistd.h>
#include <utility>
#include <vector>

extern "C" gvplugin_library_t alldoc_svg_library;
extern "C" gvplugin_library_t gvplugin_dot_layout_LTX_library;
extern "C" int alldoc_read_dot(const char *source, Agraph_t **result);

struct AlldocDiagramFontPlan;
struct AlldocDotSelectionObserver;
#ifdef ALLDOC_DOT_MANAGED_FONTS
#include "alldoc_dot_selection.h"
// The combined producer must link the selected Rust font ABI and this shim.
// The retained standalone evaluation build deliberately does not enable it.
struct AlldocDotFontScope;
extern "C" AlldocDotFontScope *alldoc_dot_fonts_begin(const AlldocDiagramFontPlan *, size_t);
extern "C" gvplugin_library_t *alldoc_dot_fonts_library(AlldocDotFontScope *);
extern "C" int alldoc_dot_fonts_status(const AlldocDotFontScope *);
extern "C" const char *alldoc_dot_fonts_error(const AlldocDotFontScope *);
extern "C" int alldoc_dot_fonts_end(AlldocDotFontScope *);
#endif

// Graphviz receives source bytes and an explicit output FILE. Document-provided
// image/shapefile names must not gain the Android filesystem access absent in
// the previous WASM worker. Managed font bytes use a separate explicit owner.
extern "C" FILE *__wrap_gv_fopen(const char *, const char *) {
    errno = EACCES;
    return nullptr;
}

namespace {
constexpr size_t SOURCE_LIMIT = 65536;
constexpr size_t SVG_LIMIT = 12u * 1024 * 1024;
constexpr size_t MESSAGE_LIMIT = 2000;
std::string diagnostics;

struct Failure : std::runtime_error {
    const bool source;
    Failure(const char *message, bool source_error = false) : std::runtime_error(message), source(source_error) {}
};
struct FileCloser {
    void operator()(FILE *file) const noexcept { (void)fclose(file); }
};
int collect_error(char *message) {
    try {
        if (message && diagnostics.size() < MESSAGE_LIMIT)
            diagnostics.append(message, std::min(strlen(message), MESSAGE_LIMIT - diagnostics.size()));
    } catch (...) { }
    return 0;
}
size_t utf8_span(std::string_view input, size_t at) {
    const auto byte = [&](size_t i) { return static_cast<unsigned char>(input[i]); };
    const unsigned char first = byte(at);
    if (first < 0x80) return 1;
    const size_t count = first >= 0xc2 && first <= 0xdf ? 2 :
        first >= 0xe0 && first <= 0xef ? 3 : first >= 0xf0 && first <= 0xf4 ? 4 : 0;
    if (!count || count > input.size() - at) return 0;
    for (size_t i = 1; i < count; ++i)
        if ((byte(at + i) & 0xc0) != 0x80) return 0;
    const unsigned char second = byte(at + 1);
    if ((first == 0xe0 && second < 0xa0) || (first == 0xed && second >= 0xa0) ||
        (first == 0xf0 && second < 0x90) || (first == 0xf4 && second >= 0x90)) return 0;
    return count;
}
std::string escaped(std::string_view input, bool json) {
    std::string output;
    for (size_t at = 0; at < input.size(); ++at) {
        const unsigned char byte = static_cast<unsigned char>(input[at]);
        if (json) {
            if (byte >= 0x80) {
                const size_t count = utf8_span(input, at);
                if (!count) output += "\\ufffd";
                else { output.append(input.substr(at, count)); at += count - 1; }
                continue;
            }
            switch (byte) {
                case '"': output += "\\\""; break;
                case '\\': output += "\\\\"; break;
                case '\n': output += "\\n"; break;
                case '\r': output += "\\r"; break;
                case '\t': output += "\\t"; break;
                default:
                    if (byte < 0x20) {
                        char code[7];
                        snprintf(code, sizeof(code), "\\u%04x", static_cast<unsigned>(byte));
                        output += code;
                    } else output += static_cast<char>(byte);
            }
        } else {
            switch (byte) {
                case '&': output += "&amp;"; break;
                case '<': output += "&lt;"; break;
                case '>': output += "&gt;"; break;
                case '"': output += "&quot;"; break;
                default: output += static_cast<char>(byte);
            }
        }
    }
    return output;
}
class BoundedOutput {
    int fd_ = -1;
    size_t count_ = 0;
    size_t limit_;
    // Graphviz needs synchronous cookie callbacks for selection offsets. Keep
    // the logical cursor synchronous while batching writes below the cookie.
    char pending_[8192];
    size_t pending_size_ = 0;
    bool flush_pending() {
        size_t done = 0;
        while (done < pending_size_) {
            const ssize_t result = write(fd_, pending_ + done, pending_size_ - done);
            if (result < 0 && errno == EINTR) continue;
            if (result <= 0) { failed = true; return false; }
            done += static_cast<size_t>(result);
        }
        pending_size_ = 0;
        return true;
    }
public:
    bool failed = false;
    bool limit_exceeded = false;
    BoundedOutput(const std::string &path, size_t limit) : limit_(limit) {
        fd_ = open(path.c_str(), O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW, 0600);
        if (fd_ < 0) throw Failure("Could not create the owned diagram output.");
    }
    ~BoundedOutput() { if (fd_ >= 0) close(fd_); }
    bool write_bytes(const char *bytes, size_t size) {
        if (size > limit_ - count_) { limit_exceeded = true; failed = true; errno = EFBIG; return false; }
        if (failed) return false;
        size_t offset = 0;
        while (offset < size) {
            const size_t chunk = std::min(size - offset, sizeof(pending_) - pending_size_);
            std::memcpy(pending_ + pending_size_, bytes + offset, chunk);
            pending_size_ += chunk;
            offset += chunk;
            if (pending_size_ == sizeof(pending_) && !flush_pending()) return false;
        }
        count_ += size;
        return true;
    }
    bool write_text(std::string_view text) { return write_bytes(text.data(), text.size()); }
    size_t size() const { return count_; }
    bool finish() {
        if (fd_ < 0) return !failed;
        if (!failed) flush_pending();
        if (close(fd_) != 0) failed = true;
        fd_ = -1;
        return !failed;
    }
};
#ifdef __ANDROID__
int write_cookie(void *owner, const char *bytes, int size) {
    // Graphviz exits the process on a short write. Retain the failure, discard
    // further bytes, and let the owned worker publish its typed bounded error.
    auto &output = *static_cast<BoundedOutput *>(owner);
    if (!output.failed) output.write_bytes(bytes, static_cast<size_t>(size));
    return size;
}
FILE *output_stream(BoundedOutput &output) { return funopen(&output, nullptr, write_cookie, nullptr, nullptr); }
#else
ssize_t write_cookie(void *owner, const char *bytes, size_t size) {
    auto &output = *static_cast<BoundedOutput *>(owner);
    if (!output.failed) output.write_bytes(bytes, size);
    return static_cast<ssize_t>(size);
}
FILE *output_stream(BoundedOutput &output) {
    cookie_io_functions_t operations{};
    operations.write = write_cookie;
    return fopencookie(&output, "w", operations);
}
#endif
std::string read_source(const char *path) {
    const int descriptor = open(path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (descriptor < 0) throw Failure("Could not read the owned DOT source.");
    const auto close_fd = [](int *fd) { close(*fd); delete fd; };
    std::unique_ptr<int, decltype(close_fd)> owned(new int(descriptor), close_fd);
    struct stat metadata{};
    if (fstat(descriptor, &metadata) || !S_ISREG(metadata.st_mode) || metadata.st_size < 1 ||
        static_cast<uint64_t>(metadata.st_size) > SOURCE_LIMIT) throw Failure("Diagram exceeds the preview limit.");
    std::string source(static_cast<size_t>(metadata.st_size), '\0');
    size_t at = 0;
    while (at < source.size()) {
        const ssize_t size = read(descriptor, source.data() + at, source.size() - at);
        if (size < 0 && errno == EINTR) continue;
        if (size <= 0) throw Failure("DOT source changed while being read.");
        at += static_cast<size_t>(size);
    }
    char extra;
    if (read(descriptor, &extra, 1) != 0 || source.find('\0') != std::string::npos)
        throw Failure("DOT source changed or contains an invalid byte.");
    for (size_t at = 0; at < source.size();) {
        const size_t count = utf8_span(source, at);
        if (!count) throw Failure("DOT source contains invalid Unicode.");
        at += count;
    }
    return source;
}
// Inspect cgraph's source attribute symbols before installing any fallback.
// Even an explicit empty value or a value matching the fallback is authored.
bool plain_source_value(const char *value) {
    return !value || !aghtmlstr(value);
}
bool stock_reader_paint(Agraph_t *graph) {
    if (agfstsubg(graph) || agnnodes(graph) < 1 || agnnodes(graph) > 64 || agnedges(graph) > 96) return false;
    Agsym_t *node_label = nullptr, *edge_label = nullptr;
    for (int kind : {AGRAPH, AGNODE, AGEDGE}) {
        for (Agsym_t *symbol = agnxtattr(graph, kind, nullptr); symbol;
             symbol = agnxtattr(graph, kind, symbol)) {
            if (!plain_source_value(symbol->defval)) return false;
            if (strcmp(symbol->name, "label") == 0) {
                if (kind == AGNODE) node_label = symbol;
                else if (kind == AGEDGE) edge_label = symbol;
                else if (!plain_source_value(agxget(graph, symbol))) return false;
            } else if (kind == AGRAPH && strcmp(symbol->name, "rankdir") == 0) {
                const char *value = agxget(graph, symbol);
                if (!plain_source_value(value)) return false;
                const std::string_view rank = value ? value : "";
                if (!rank.empty() && rank != "TB" && rank != "BT" && rank != "LR" && rank != "RL") return false;
            } else {
                return false;
            }
        }
    }
    // Anonymous object names may live in Graphviz's static name buffer.
    // A pool lookup is safe there, unlike aghtmlstr's refstr-header lookup.
    const char *const graph_name = agnameof(graph);
    if (graph_name && agstrbind_html(graph, graph_name)) return false;
    for (Agnode_t *node = agfstnode(graph); node; node = agnxtnode(graph, node)) {
        const char *const node_name = agnameof(node);
        if ((node_name && agstrbind_html(graph, node_name)) ||
            (node_label && !plain_source_value(agxget(node, node_label)))) return false;
        if (edge_label) {
            for (Agedge_t *edge = agfstout(graph, node); edge; edge = agnxtout(graph, edge))
                if (!plain_source_value(agxget(edge, edge_label))) return false;
        }
    }
    return true;
}
void fallback(void *object, const char *name, const char *value) {
    const char *current = agget(object, const_cast<char *>(name));
    if (!current || !*current)
        agsafeset(object, const_cast<char *>(name), const_cast<char *>(value), const_cast<char *>(value));
}
void default_appearance(Agraph_t *graph) {
    const auto apply = [](void *object) {
        fallback(object, "fontname", "sans-serif");
        fallback(object, "color", "#20232a");
        fallback(object, "fontcolor", "#20232a");
    };
    apply(graph);
    fallback(graph, "bgcolor", "transparent");
    for (Agnode_t *node = agfstnode(graph); node; node = agnxtnode(graph, node)) {
        apply(node);
        for (Agedge_t *edge = agfstout(graph, node); edge; edge = agnxtout(graph, edge)) apply(edge);
    }
}
std::string local_name(std::string_view name) {
    const size_t colon = name.rfind(':');
    return std::string(colon == std::string_view::npos ? name : name.substr(colon + 1));
}
bool local_urls(std::string_view value) {
    std::string lower(value);
    std::transform(lower.begin(), lower.end(), lower.begin(), [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
    size_t at = 0;
    while ((at = lower.find("url", at)) != std::string::npos) {
        size_t start = at + 3;
        while (start < lower.size() && std::isspace(static_cast<unsigned char>(lower[start]))) ++start;
        if (start == lower.size() || lower[start] != '(') { at += 3; continue; }
        ++start;
        while (start < lower.size() && std::isspace(static_cast<unsigned char>(lower[start]))) ++start;
        if (start < lower.size() && (lower[start] == '\'' || lower[start] == '"')) ++start;
        if (start == lower.size() || lower[start] != '#') return false;
        const size_t end = lower.find(')', start);
        if (end == std::string::npos) return false;
        at = end + 1;
    }
    return true;
}
bool supported_element(std::string_view name) {
    // Exact SVG emitter vocabulary in pinned Graphviz 16.1, recognized by our
    // AndroidSVG parser. Unknown output is an error, never a silently blank row.
    constexpr std::string_view names[] = {"svg", "g", "title", "text", "textPath", "tspan",
        "defs", "linearGradient", "radialGradient", "stop", "ellipse", "path", "polygon", "polyline"};
    return std::find(std::begin(names), std::end(names), name) != std::end(names);
}
struct SvgNormalizer {
    XML_Parser parser;
    BoundedOutput &output;
    AlldocDotSelectionObserver *selection;
    std::vector<std::string> emitted;
    size_t skip_depth = 0;
    double width = 0, height = 0;
    bool root = false, failed = false;
    SvgNormalizer(BoundedOutput &out, AlldocDotSelectionObserver *observer) : parser(XML_ParserCreate("UTF-8")), output(out), selection(observer) {
        if (!parser) throw Failure("Not enough memory to read the diagram.");
        XML_SetUserData(parser, this);
        XML_SetElementHandler(parser, start, end);
        XML_SetCharacterDataHandler(parser, text);
        XML_SetParamEntityParsing(parser, XML_PARAM_ENTITY_PARSING_NEVER);
        XML_SetExternalEntityRefHandler(parser, [](XML_Parser, const XML_Char *, const XML_Char *, const XML_Char *, const XML_Char *) -> int { return XML_STATUS_ERROR; });
        XML_SetEntityDeclHandler(parser, [](void *self, const XML_Char *, int, const XML_Char *, int, const XML_Char *, const XML_Char *, const XML_Char *, const XML_Char *) {
            static_cast<SvgNormalizer *>(self)->fail();
        });
    }
    ~SvgNormalizer() { XML_ParserFree(parser); }
    void fail() { failed = true; XML_StopParser(parser, XML_FALSE); }
    void emit(std::string_view value) { if (!output.write_text(value)) fail(); }
    void bounds(const XML_Char **attributes) {
        const char *box = nullptr;
        for (size_t i = 0; attributes[i]; i += 2) if (strcmp(attributes[i], "viewBox") == 0) box = attributes[i + 1];
        if (!box) throw Failure("The diagram has no usable image bounds.");
        double values[4]{};
        for (double &value : values) {
            while (*box && (std::isspace(static_cast<unsigned char>(*box)) || *box == ',')) ++box;
            char *next = nullptr; errno = 0; value = strtod(box, &next);
            if (next == box || errno || !std::isfinite(value)) throw Failure("The diagram has invalid image bounds.");
            box = next;
        }
        while (*box && std::isspace(static_cast<unsigned char>(*box))) ++box;
        if (*box || values[2] <= 0 || values[3] <= 0 || values[2] > std::numeric_limits<float>::max() || values[3] > std::numeric_limits<float>::max())
            throw Failure("The diagram has invalid image bounds.");
        width = values[2]; height = values[3];
    }
    static void start(void *self, const XML_Char *name, const XML_Char **attributes) {
        auto &s = *static_cast<SvgNormalizer *>(self);
        try {
            const std::string local = local_name(name);
            if (!s.root) {
                if (local != "svg") throw Failure("The diagram renderer returned invalid SVG.");
                s.bounds(attributes); s.root = true;
            }
            if (s.skip_depth || local == "image" || local == "foreignObject" || local == "script") {
                ++s.skip_depth; s.emitted.emplace_back(); return;
            }
            if (local == "a") { s.emitted.emplace_back(); return; }
            if (!supported_element(local)) throw Failure("The diagram contains unsupported SVG output.");
#ifdef ALLDOC_DOT_MANAGED_FONTS
            const bool capture = s.selection && (local == "text" || local == "path");
            const size_t normalized_start = capture ? s.output.size() : 0;
#endif
            s.emitted.emplace_back(name);
            s.emit("<"); s.emit(name);
            for (size_t i = 0; attributes[i]; i += 2) {
                const std::string key = local_name(attributes[i]);
                std::string value(attributes[i + 1]);
                if (s.emitted.size() == 1 && (key == "width" || key == "height" || key == "style")) continue;
                if (key.rfind("on", 0) == 0 || ((key == "href" || key == "src") && (value.empty() || value[0] != '#'))) continue;
                if (!local_urls(value)) value = "none";
                s.emit(" "); s.emit(attributes[i]); s.emit("=\""); s.emit(escaped(value, false)); s.emit("\"");
            }
            if (s.emitted.size() == 1) {
                char size[160];
                snprintf(size, sizeof(size), " width=\"%.17g\" height=\"%.17g\"", s.width, s.height);
                s.emit(size);
            }
            s.emit(">");
#ifdef ALLDOC_DOT_MANAGED_FONTS
            if (capture && !s.failed) {
                const XML_Index at = XML_GetCurrentByteIndex(s.parser);
                if (at < 0) s.selection->omit(s.selection->state, "stream_positions_unavailable");
                else s.selection->element(s.selection->state, static_cast<size_t>(at), normalized_start);
            }
#endif
        } catch (...) { s.fail(); }
    }
    static void end(void *self, const XML_Char *) {
        auto &s = *static_cast<SvgNormalizer *>(self);
        if (s.emitted.empty()) { s.fail(); return; }
        if (s.skip_depth) --s.skip_depth;
        else if (!s.emitted.back().empty()) { s.emit("</"); s.emit(s.emitted.back()); s.emit(">"); }
        s.emitted.pop_back();
    }
    static void text(void *self, const XML_Char *text, int length) {
        auto &s = *static_cast<SvgNormalizer *>(self);
        try { if (!s.skip_depth) s.emit(escaped(std::string_view(text, static_cast<size_t>(length)), false)); }
        catch (...) { s.fail(); }
    }
};
std::pair<double, double> normalize(const std::string &input, const std::string &output, AlldocDotSelectionObserver *selection) {
    std::unique_ptr<FILE, FileCloser> stream(fopen(input.c_str(), "rb"));
    if (!stream) throw Failure("The diagram SVG is unavailable.");
    BoundedOutput destination(output, SVG_LIMIT);
    SvgNormalizer xml(destination, selection);
    char buffer[8192];
    size_t total = 0;
    for (;;) {
        const size_t count = fread(buffer, 1, sizeof(buffer), stream.get());
        total += count;
        if (ferror(stream.get()) || total > SVG_LIMIT || XML_Parse(xml.parser, buffer, static_cast<int>(count), count == 0) == XML_STATUS_ERROR)
            throw Failure("The diagram renderer returned invalid or oversized SVG.");
        if (!count) break;
    }
    if (!xml.root || xml.failed || !xml.emitted.empty() || !destination.finish()) throw Failure("The diagram SVG could not be published.");
    return {xml.width, xml.height};
}
void write_result(const std::string &path, std::string_view json) {
    BoundedOutput output(path, 65536);
    if (!output.write_text(json) || !output.finish()) throw Failure("Could not publish the diagram result.");
}
} // namespace

static int dot_main(int argc, char **argv, const AlldocDiagramFontPlan *font_plan, bool managed_fonts, AlldocDotSelectionObserver *selection) {
#ifndef ALLDOC_DOT_MANAGED_FONTS
    (void)font_plan; (void)managed_fonts;
#endif
    if (argc != 5 || strcmp(argv[1], "--dot") != 0) return 64;
    const std::string svg_path(argv[3]), result_path(argv[4]), raw_path = svg_path + ".raw";
    Agraph_t *graph = nullptr;
    GVC_t *context = nullptr;
    bool laid_out = false;
#ifdef ALLDOC_DOT_MANAGED_FONTS
    AlldocDotFontScope *font_scope = nullptr;
    int font_failure = 0;
#endif
    auto cleanup = [&] {
        if (laid_out) { gvFreeLayout(context, graph); laid_out = false; }
        if (graph) { agclose(graph); graph = nullptr; }
        if (context) { gvFreeContext(context); context = nullptr; }
#ifdef ALLDOC_DOT_MANAGED_FONTS
        if (font_scope) {
            font_failure = alldoc_dot_fonts_end(font_scope);
            font_scope = nullptr;
        }
#endif
        unlink(raw_path.c_str());
    };
    try {
#ifdef ALLDOC_DOT_MANAGED_FONTS
        if (managed_fonts) {
            if (!font_plan) throw Failure("An admitted diagram font plan is required.");
            font_scope = alldoc_dot_fonts_begin(font_plan, SVG_LIMIT);
            if (!font_scope) throw Failure("The managed diagram font scope is unavailable.");
            if (selection) alldoc_dot_fonts_observe_layout(font_scope, selection);
        }
#endif
        diagnostics.clear();
        agseterrf(collect_error);
        const std::string source = read_source(argv[2]);
        const int parsed = alldoc_read_dot(source.c_str(), &graph);
        if (parsed == 1) throw Failure("Could not parse this DOT source.", true);
        if (parsed != 0 || !graph) throw Failure("The DOT parser could not produce a graph.");
        // This flag is private to the managed dispatcher. No renderer paint,
        // layout options, or source bytes depend on an opt-in paint request.
        const bool stock_reader_defaults = managed_fonts && std::getenv("ALLDOC_DIAGRAM_READER_PAINT") &&
            stock_reader_paint(graph);
        default_appearance(graph);
        gvplugin_library_t *core_library = &alldoc_svg_library;
#ifdef ALLDOC_DOT_MANAGED_FONTS
        if (font_scope) core_library = alldoc_dot_fonts_library(font_scope);
#endif
        const lt_symlist_t plugins[] = {
            {"gvplugin_core_LTX_library", core_library},
            {"gvplugin_dot_layout_LTX_library", &gvplugin_dot_layout_LTX_library},
            {nullptr, nullptr}
        };
        context = gvContextPlugins(plugins, 0);
        if (!context) throw Failure("The native diagram context is unavailable.");
        if (gvLayout(context, graph, "dot") != 0) throw Failure("Could not lay out this DOT diagram.");
        laid_out = true;
#ifdef ALLDOC_DOT_MANAGED_FONTS
        // A false callback lets Graphviz estimate metrics. That is never managed success.
        if (font_scope && alldoc_dot_fonts_status(font_scope)) {
            const char *detail = alldoc_dot_fonts_error(font_scope);
            throw Failure(detail ? detail : "The admitted font plan could not lay out this diagram.");
        }
#endif
        {
            BoundedOutput raw(raw_path, SVG_LIMIT);
            std::unique_ptr<FILE, FileCloser> stream(output_stream(raw));
            if (!stream) throw Failure("The bounded SVG writer is unavailable.");
            const int buffering = setvbuf(stream.get(), nullptr, _IONBF, 0);
#ifdef ALLDOC_DOT_MANAGED_FONTS
            if (selection) {
                if (buffering) selection->omit(selection->state, "stream_positions_unavailable");
                else alldoc_dot_fonts_observe_stream(font_scope, &raw, [](void *stream_owner) -> size_t {
                    const auto &out = *static_cast<BoundedOutput *>(stream_owner);
                    return out.failed ? SIZE_MAX : out.size();
                });
            }
#else
            (void)buffering;
#endif
            const int rendered = gvRender(context, graph, "svg", stream.get());
#ifdef ALLDOC_DOT_MANAGED_FONTS
            if (selection) alldoc_dot_fonts_observe_stream(font_scope, nullptr, nullptr);
#endif
            const bool failed = fflush(stream.get()) != 0 || ferror(stream.get()) || raw.failed;
            stream.reset();
            if (raw.limit_exceeded) throw Failure("The rendered diagram exceeds the native SVG byte limit.");
            if (rendered || failed || !raw.finish()) throw Failure("Could not render this bounded DOT diagram.");
#ifdef ALLDOC_DOT_MANAGED_FONTS
            if (font_scope && alldoc_dot_fonts_status(font_scope)) {
                const char *detail = alldoc_dot_fonts_error(font_scope);
                throw Failure(detail ? detail : "The admitted font plan could not emit this diagram.");
            }
#endif
        }
        const auto [width, height] = normalize(raw_path, svg_path, selection);
#ifdef ALLDOC_DOT_MANAGED_FONTS
        if (managed_fonts) {
            // Borrowed plan and owned span faces outlive all three Graphviz cleanup calls.
            cleanup();
            if (font_failure) throw Failure("The managed diagram font cleanup did not complete.");
        }
#endif
        char result[384];
        snprintf(result, sizeof(result),
            "{\"ok\":true,\"width\":%.17g,\"height\":%.17g,\"semanticGraph\":{\"version\":1,\"status\":\"unavailable\",\"reason\":\"unsupported_diagram\"}%s}\n",
            width, height, stock_reader_defaults ? ",\"dotStockReaderPaint\":true" : "");
        write_result(result_path, result);
        cleanup();
        return 0;
    } catch (const Failure &error) {
        cleanup(); unlink(svg_path.c_str());
        try {
            const std::string detail = error.source && !diagnostics.empty() ? diagnostics : error.what();
            write_result(result_path, std::string("{\"ok\":false,\"errorKind\":\"") + (error.source ? "source" : "renderer") +
                "\",\"error\":\"" + escaped(detail, true) + "\"}\n");
        } catch (...) { return 74; }
        return error.source ? 1 : 2;
    } catch (...) {
        cleanup(); unlink(svg_path.c_str());
        try { write_result(result_path, "{\"ok\":false,\"errorKind\":\"renderer\",\"error\":\"The native diagram renderer failed.\"}\n"); }
        catch (...) { return 74; }
        return 2;
    }
}
// Historical standalone evaluation only: estimated font metrics are not font-qualified.
extern "C" int alldoc_dot_main(int argc, char **argv) { return dot_main(argc, argv, nullptr, false, nullptr); }
#ifdef ALLDOC_DOT_MANAGED_FONTS
// The integrated app dispatcher must use this entry; a missing plan is an error.
extern "C" int alldoc_dot_main_with_font_plan(int argc, char **argv, const AlldocDiagramFontPlan *plan) {
    return dot_main(argc, argv, plan, true, nullptr);
}
extern "C" int alldoc_dot_main_with_selection(int argc, char **argv, const AlldocDiagramFontPlan *plan,
                                            AlldocDotSelectionObserver *selection) {
    if (!selection || !selection->resolve || !selection->usage || !selection->occurrence ||
        !selection->element || !selection->omit) return 64;
    return dot_main(argc, argv, plan, true, selection);
}
#endif
#ifdef ALLDOC_DOT_STANDALONE
int main(int argc, char **argv) { return alldoc_dot_main(argc, argv); }
#endif
