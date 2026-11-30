"use strict";
importScripts("viz-global.js");
self.onmessage = async ({data}) => {
  try {
    if (typeof data.text !== "string" || data.text.length > 65536) throw new Error("Diagram exceeds the preview limit.");
    const viz = await Viz.instance();
    const color = data.dark ? "#e8ebef" : "#20232a";
    const attrs = {fontname: "sans-serif", color, fontcolor: color};
    const result = viz.render(data.text, {format: "svg", engine: "dot", graphAttributes: {...attrs, bgcolor: "transparent"}, nodeAttributes: attrs, edgeAttributes: attrs});
    if (result.status !== "success") throw new Error(result.errors.map(e => e.message).join("\n"));
    if (result.output.length > 4 * 1024 * 1024) throw new Error("The rendered diagram is too large.");
    self.postMessage({svg: result.output});
  } catch (failure) {
    self.postMessage({error: String(failure && failure.message || failure).slice(0, 2000)});
  }
  self.close();
};
