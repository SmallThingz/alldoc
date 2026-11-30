"use strict";
// Adapted from the ZFM offline diagram host for AllDoc's SVG page pipeline.
let generation = 0;
let mermaidPromise;
// The entry and every reachable chunk are pinned local assets, never document input.
function importMermaid() { return import("./mermaid/mermaid.esm.tiny.min.mjs"); }
function mermaidLibrary() {
  if (!mermaidPromise) mermaidPromise = importMermaid().then(module => {
    const engine = module.default;
    // Early host-ready dispatch may load the module before the page load event.
    engine.startOnLoad = false;
    return engine;
  }, () => { throw new Error("The diagram renderer could not load."); });
  return mermaidPromise;
}
function safeSvg(value) {
  if (value.length > 4 * 1024 * 1024) throw new Error("The rendered diagram is too large.");
  const clean = DOMPurify.sanitize(value, {USE_PROFILES: {svg: true, svgFilters: true}, FORBID_TAGS: ["foreignObject", "image", "a"], KEEP_CONTENT: true});
  const parsed = new DOMParser().parseFromString(clean, "image/svg+xml");
  if (parsed.querySelector("parsererror") || parsed.documentElement.localName !== "svg") throw new Error("The renderer returned an invalid diagram.");
  const svg = parsed.documentElement;
  const localUrlsOnly = value => value.replace(/url\s*\(([^)]*)\)/gi, (whole, target) =>
    target.trim().replace(/^["']|["']$/g, "").startsWith("#") ? whole : "none");
  for (const node of [svg, ...svg.querySelectorAll("*")]) {
    for (const attribute of [...node.attributes]) {
      const name = attribute.localName.toLowerCase();
      const content = attribute.value.trim();
      if ((name === "href" || name === "src") && !content.startsWith("#")) node.removeAttributeNode(attribute);
      else if (/url\s*\(/i.test(content)) attribute.value = localUrlsOnly(content);
    }
    if (node.localName === "style") node.textContent = localUrlsOnly(node.textContent.replace(/@import\b[^;]*;?/gi, ""));
  }
  // AndroidSVG needs fixed intrinsic bounds, independent of the headless viewport.
  let bounds = (svg.getAttribute("viewBox") || "").trim().split(/[\s,]+/).map(Number);
  if (bounds.length !== 4 || bounds.some(value => !Number.isFinite(value)) || bounds[2] <= 0 || bounds[3] <= 0) {
    const width = parseFloat(svg.getAttribute("width"));
    const height = parseFloat(svg.getAttribute("height"));
    if (!Number.isFinite(width) || !Number.isFinite(height) || width <= 0 || height <= 0) throw new Error("The diagram has no usable image bounds.");
    bounds = [0, 0, width, height];
    svg.setAttribute("viewBox", bounds.join(" "));
  }
  svg.setAttribute("width", String(bounds[2]));
  svg.setAttribute("height", String(bounds[3]));
  svg.removeAttribute("style");
  return document.adoptNode(svg);
}
function renderDot(request) {
  return new Promise((resolve, reject) => {
    const worker = new Worker("dot-worker.js");
    const stop = () => { clearTimeout(timeout); worker.terminate(); };
    const timeout = setTimeout(() => { stop(); reject(new Error("This diagram took too long to render.")); }, 12000);
    worker.onmessage = ({data}) => { stop(); data.error ? reject(new Error(data.error)) : resolve(data.svg); };
    worker.onerror = () => { stop(); reject(new Error("Could not render this diagram.")); };
    worker.postMessage(request);
  });
}
function preserveMermaidWordSpacing(svg) {
  const xml = "http://www.w3.org/XML/1998/namespace";
  for (const text of svg.querySelectorAll("text")) {
    if (!text.querySelector("tspan.text-inner-tspan")) continue;
    // Mermaid starts each later word's tspan with its separating space.
    // AndroidSVG otherwise trims each nested tspan as a separate text run.
    // Preserve on Text/an enclosing group: its tspan path ignores xml:space.
    let owner = text;
    while (owner && (owner.hasAttribute("id") || owner.hasAttributeNS(xml, "id"))) owner = owner.parentElement;
    // AndroidSVG stops reading core attributes after id OR xml:space. Keep IDs
    // intact rather than fixing spacing by making an ID invisible to the parser.
    if (!owner || !["text", "g", "svg"].includes(owner.localName)) throw new Error("The diagram contains unsupported text spacing.");
    owner.setAttributeNS(xml, "xml:space", "preserve");
  }
}
// Only the pinned parser's complete source-position record establishes a source error.
// Short lexical hashes and UnknownDiagramError also occur for internal/loader faults.
function isMermaidSourceError(failure) {
  const own = (value, key) => value != null && Object.prototype.hasOwnProperty.call(value, key);
  if (!own(failure, "hash")) return false;
  const hash = failure.hash;
  if (!hash || typeof hash !== "object" ||
      !["text", "token", "line", "loc", "expected"].every(key => own(hash, key))) return false;
  const nonnegative = value => Number.isInteger(value) && value >= 0;
  const token = hash.token;
  const loc = hash.loc;
  return typeof hash.text === "string" &&
    (token === null || typeof token === "string" || (typeof token === "number" && Number.isFinite(token))) &&
    nonnegative(hash.line) && loc != null && typeof loc === "object" &&
    ["first_line", "last_line", "first_column", "last_column"].every(key => own(loc, key) && nonnegative(loc[key])) &&
    Array.isArray(hash.expected) && hash.expected.every(value => typeof value === "string");
}
// Resolve meaning from explicit same-render graph metadata and already-sanitized SVG text.
// Never infer endpoints from IDs or parse Mermaid/Markdown a second time.
function semanticGraphFromSvg(svg, semantics, engine) {
  const reasons = new Set(["unsupported_diagram", "unsupported_layout", "unsupported_node", "invalid_graph", "limit_exceeded", "label_unavailable"]);
  const unavailable = reason => ({version: 1, status: "unavailable", reason});
  if (engine !== "mermaid" || semantics == null) return unavailable("unsupported_diagram");
  if (semantics.version !== 1) return unavailable("invalid_graph");
  if (semantics.status === "unavailable") return unavailable(reasons.has(semantics.reason) ? semantics.reason : "invalid_graph");
  if (semantics.status !== "available" || !Array.isArray(semantics.nodes) || !Array.isArray(semantics.edges)) return unavailable("invalid_graph");
  if (semantics.nodes.length > 256 || semantics.edges.length > 500) return unavailable("limit_exceeded");
  const limit = 32768;
  let characters = "available".length;
  let failure = null;
  const take = value => {
    if (typeof value !== "string") { failure = "invalid_graph"; return false; }
    characters += value.length;
    if (characters > limit) { failure = "limit_exceeded"; return false; }
    return true;
  };
  const identifier = value => typeof value === "string" && value.length > 0 && value.length <= limit;
  const nodeIds = new Set();
  const domIds = new Set();
  const edgeIds = new Set();
  const kinds = new Set(["node", "group", "collapsed-group"]);
  const markers = new Set(["none", "point", "circle", "cross"]);
  for (const node of semantics.nodes) {
    if (!node || !identifier(node.id) || !identifier(node.domId) || nodeIds.has(node.id) || domIds.has(node.domId) ||
        !(node.parentId === null || identifier(node.parentId)) || !kinds.has(node.kind) || typeof node.hasLabel !== "boolean") return unavailable("invalid_graph");
    nodeIds.add(node.id); domIds.add(node.domId);
  }
  const byId = new Map(semantics.nodes.map(node => [node.id, node]));
  for (const node of semantics.nodes) {
    const seen = new Set([node.id]);
    let parentId = node.parentId;
    while (parentId !== null) {
      const parent = byId.get(parentId);
      if (!parent || parent.kind !== "group" || seen.has(parentId)) return unavailable("invalid_graph");
      seen.add(parentId); parentId = parent.parentId;
    }
  }
  for (const edge of semantics.edges) {
    if (!edge || !identifier(edge.id) || edgeIds.has(edge.id) || !nodeIds.has(edge.start) || !nodeIds.has(edge.end) ||
        !markers.has(edge.startMarker) || !markers.has(edge.endMarker) || typeof edge.layoutOnly !== "boolean" || typeof edge.hasLabel !== "boolean") return unavailable("invalid_graph");
    edgeIds.add(edge.id);
  }
  const ids = new Map();
  const neededIds = new Set(domIds);
  const authoredIds = [];
  for (const [attribute, tag] of [["aria-labelledby", "title"], ["aria-describedby", "desc"]]) {
    const value = svg.getAttribute(attribute);
    if (value == null || value.trim() === "") { authoredIds.push(null); continue; }
    const parts = value.trim().split(/\s+/);
    if (parts.length !== 1 || !identifier(parts[0])) return unavailable("label_unavailable");
    neededIds.add(parts[0]); authoredIds.push({id: parts[0], tag});
  }
  for (const element of svg.querySelectorAll("[id]")) {
    const id = element.getAttribute("id");
    if (neededIds.has(id)) {
      if (!ids.has(id)) ids.set(id, []);
      ids.get(id).push(element);
    }
  }
  // Read DOM text nodes with an allocation bound. This is not an HTML/Markdown parser.
  const textOf = element => {
    const walker = document.createTreeWalker(element, NodeFilter.SHOW_TEXT);
    const pieces = [];
    let rawCharacters = 0;
    for (let text = walker.nextNode(); text; text = walker.nextNode()) {
      rawCharacters += text.nodeValue.length;
      if (rawCharacters > limit) { failure = "limit_exceeded"; return null; }
      pieces.push(text.nodeValue);
    }
    return pieces.join("").replace(/\s+/g, " ").trim();
  };
  const renderedLabel = (region, hasLabel) => {
    const texts = [...region.querySelectorAll("text")];
    if (texts.length === 0) return hasLabel ? null : "";
    const lines = [];
    let rawCharacters = 0;
    for (const text of texts) {
      const children = [...text.children];
      const lineSpans = children.filter(child => child.localName === "tspan" && child.classList.contains("text-outer-tspan"));
      // Other direct tspan layouts have no qualified line-boundary contract here.
      if (children.length && (lineSpans.length !== children.length ||
          [...text.childNodes].some(child => child.nodeType === Node.TEXT_NODE && child.nodeValue.trim() !== ""))) return null;
      for (const line of lineSpans.length ? lineSpans : [text]) {
        const value = textOf(line);
        if (value === null) return null;
        rawCharacters += value.length;
        if (rawCharacters > limit) { failure = "limit_exceeded"; return null; }
        lines.push(value);
      }
    }
    const value = lines.join("\n");
    return hasLabel && value.trim() === "" ? null : value;
  };
  const authoredText = reference => {
    if (reference === null) return null;
    const found = ids.get(reference.id) || [];
    if (found.length !== 1 || found[0].localName !== reference.tag || found[0].parentElement !== svg) { failure = "label_unavailable"; return null; }
    const value = textOf(found[0]);
    if (value !== null && !take(value)) return null;
    return value;
  };
  const title = authoredText(authoredIds[0]);
  const description = authoredText(authoredIds[1]);
  if (failure) return unavailable(failure);
  const nodes = [];
  for (const node of semantics.nodes) {
    const found = ids.get(node.domId) || [];
    if (found.length !== 1 || found[0].localName !== "g") return unavailable("label_unavailable");
    const className = node.kind === "group" ? "cluster-label" : "label";
    const regions = [...found[0].children].filter(child => child.localName === "g" && child.classList.contains(className));
    if (regions.length !== 1) return unavailable("label_unavailable");
    const label = renderedLabel(regions[0], node.hasLabel);
    if (label === null) return unavailable(failure || "label_unavailable");
    if (![node.id, label, node.kind].every(take) || (node.parentId !== null && !take(node.parentId))) return unavailable(failure);
    nodes.push({id: node.id, label, parentId: node.parentId, kind: node.kind});
  }
  const paths = new Map();
  for (const path of svg.querySelectorAll("path[data-edge]")) {
    const id = path.getAttribute("data-id");
    if (!edgeIds.has(id)) return unavailable("label_unavailable");
    if (!paths.has(id)) paths.set(id, []);
    paths.get(id).push(path);
  }
  const labels = new Map();
  for (const label of svg.querySelectorAll("g.label[data-id]")) {
    if (!label.parentElement || !label.parentElement.classList.contains("edgeLabel")) continue;
    const id = label.getAttribute("data-id");
    if (!edgeIds.has(id)) return unavailable("label_unavailable");
    if (!labels.has(id)) labels.set(id, []);
    labels.get(id).push(label);
  }
  const edges = [];
  for (const edge of semantics.edges) {
    const renderedPaths = paths.get(edge.id) || [];
    if ((!edge.layoutOnly && renderedPaths.length !== 1) || renderedPaths.length > 1) return unavailable("label_unavailable");
    if (renderedPaths.length === 1) {
      for (const [attribute, marker] of [["marker-start", edge.startMarker], ["marker-end", edge.endMarker]]) {
        const actual = renderedPaths[0].getAttribute(attribute);
        if (marker === "none" ? actual != null && actual !== "none" : actual == null || !/^url\(\s*["']?#/.test(actual)) return unavailable("label_unavailable");
      }
    }
    const regions = labels.get(edge.id) || [];
    if (regions.length > 1 || (edge.hasLabel && regions.length !== 1)) return unavailable("label_unavailable");
    const label = regions.length ? renderedLabel(regions[0], edge.hasLabel) : "";
    if (label === null) return unavailable(failure || "label_unavailable");
    if (![edge.id, edge.start, edge.end, label, edge.startMarker, edge.endMarker].every(take)) return unavailable(failure);
    edges.push({id: edge.id, start: edge.start, end: edge.end, label, startMarker: edge.startMarker, endMarker: edge.endMarker, layoutOnly: edge.layoutOnly});
  }
  return {version: 1, status: "available", title, description, nodes, edges};
}

// Opt-in owned QA only. Fixed call-site phases contain no document data and use
// this JavaScript runtime's monotonic clock, not Android's clock origin.
function diagnosticTimings(enabled) {
  if (!enabled) return null;
  try {
    const started = performance.now();
    const values = {};
    return {values, mark(phase) {
      try {
        const elapsed = performance.now() - started;
        if (Number.isFinite(elapsed) && elapsed >= 0) values[phase] = elapsed;
      } catch { /* Optional measurement cannot turn a render into a failure. */ }
    }};
  } catch { return null; }
}

window.renderDiagram = async function (request) {
  const mine = ++generation;
  const timing = diagnosticTimings(request.timings === true);
  const canvas = document.getElementById("canvas");
  const error = document.getElementById("error");
  error.hidden = true;
  canvas.hidden = false;
  canvas.replaceChildren();
  window.diagramResult = null;
  document.body.style.color = request.dark ? "#e8ebef" : "#20232a";
  let sourceError = false;
  try {
    if (typeof request.text !== "string" || request.text.length > 65536) throw new Error("The diagram exceeds the 64 KiB reading limit.");
    let svg;
    let flowchartSemantics;
    if (request.engine === "dot") {
      svg = await renderDot(request);
    } else if (request.engine === "mermaid") {
      const mermaid = await mermaidLibrary();
      if (timing) timing.mark("library_ready");
      if (mine !== generation) return;
      mermaid.initialize({startOnLoad: false, securityLevel: "strict", theme: request.dark ? "dark" : "default", fontFamily: "sans-serif", maxTextSize: 65536, maxEdges: 500,
        htmlLabels: false, flowchart: {htmlLabels: false}, suppressErrorRendering: true, secure: ["securityLevel", "startOnLoad", "maxTextSize", "maxEdges", "htmlLabels", "suppressErrorRendering"]});
      if (timing) timing.mark("initialized");
      try {
        const rendered = await mermaid.render("alldoc-diagram-" + mine, request.text);
        svg = rendered.svg;
        flowchartSemantics = rendered.flowchartSemantics;
      } catch (failure) {
        sourceError = isMermaidSourceError(failure);
        throw failure;
      }
    } else throw new Error("Unsupported diagram language.");
    if (mine !== generation) return;
    if (timing) timing.mark("layout_ready");
    const sanitized = safeSvg(svg);
    if (request.engine === "mermaid") preserveMermaidWordSpacing(sanitized);
    if (timing) timing.mark("sanitized");
    let semanticGraph;
    try {
      semanticGraph = semanticGraphFromSvg(sanitized, flowchartSemantics, request.engine);
    } catch {
      // Optional descriptions must not turn a successfully rendered diagram into an error.
      semanticGraph = {version: 1, status: "unavailable", reason: "label_unavailable"};
    }
    if (timing) timing.mark("semantics_ready");
    canvas.replaceChildren(sanitized);
    window.diagramResult = {svg: new XMLSerializer().serializeToString(sanitized),
      width: Number(sanitized.getAttribute("width")), height: Number(sanitized.getAttribute("height")), semanticGraph};
    if (timing) { timing.mark("serialized"); window.diagramResult.timings = timing.values; }
    console.info("alldoc:diagram:ready");
  } catch (failure) {
    if (mine !== generation) return;
    canvas.replaceChildren();
    canvas.hidden = true;
    error.textContent = (failure && failure.message ? failure.message : "Could not render this diagram.").slice(0, 2000);
    error.hidden = false;
    window.diagramResult = {error: error.textContent, errorKind: sourceError ? "source" : "renderer"};
    if (timing) window.diagramResult.timings = timing.values;
    console.info("alldoc:diagram:error");
  }
};
// DOMPurify and the empty canvas already exist; no document content is in HTML.
// Android keeps onPageFinished as the once-only dispatch fallback.
console.info("alldoc:diagram:host-ready");
