#!/usr/bin/env node
'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const test = require('node:test');
const source = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/diagrams/host.js'), 'utf8');
function host() {
  const elements = {canvas: {replaceChildren() {}}, error: {}};
  const window = {};
  const consoleMessages = [];
  const context = vm.createContext({window, consoleMessages, console: {info(message) {
    consoleMessages.push({message, renderAvailable: typeof window.renderDiagram === 'function'});
  }}, document: {
    getElementById(id) { return elements[id]; }, body: {style: {}}
  }});
  vm.runInContext(source, context, {filename: 'diagrams/host.js'});
  return context;
}
test('host readiness is emitted once after the renderer is callable and before any request', () => {
  const context = host();
  assert.equal(context.consoleMessages.length, 1);
  assert.equal(context.consoleMessages[0].message, 'alldoc:diagram:host-ready');
  assert.equal(context.consoleMessages[0].renderAvailable, true);
  assert.equal(context.window.diagramResult, undefined);
});
test('module load is shared and disables automatic rendering before resolving', async () => {
  const context = host();
  const engine = {startOnLoad: true};
  let imports = 0;
  let resolve;
  context.importMermaid = () => { imports++; return new Promise(done => { resolve = done; }); };
  const pending = context.mermaidLibrary();
  assert.equal(context.mermaidLibrary(), pending);
  resolve({default: engine});
  assert.equal(await pending, engine);
  assert.equal(engine.startOnLoad, false);
  assert.equal(imports, 1);
  assert.equal(context.consoleMessages.length, 1);
});
test('failed module load stays a renderer error and is not retried in the same host', async () => {
  const context = host();
  let imports = 0;
  context.importMermaid = async () => { imports++; throw new TypeError('owned missing chunk'); };
  const pending = context.mermaidLibrary();
  await assert.rejects(pending, /renderer could not load/);
  assert.equal(context.mermaidLibrary(), pending);
  assert.equal(imports, 1);
});
test('a superseded request cannot initialize or publish after module resolution', async () => {
  const context = host();
  let resolve;
  context.importMermaid = () => new Promise(done => { resolve = done; });
  const rendered = [];
  const engine = {initialize() {}, async render(id, text) {
    rendered.push(text); throw new Error('owned renderer stop');
  }};
  const first = context.window.renderDiagram({text: 'first', engine: 'mermaid'});
  const second = context.window.renderDiagram({text: 'second', engine: 'mermaid'});
  resolve({default: engine});
  await Promise.all([first, second]);
  assert.deepEqual(rendered, ['second']);
  assert.equal(context.consoleMessages.filter(item => item.message === 'alldoc:diagram:error').length, 1);
});
test('a superseded render cannot overwrite the later request result', async () => {
  const context = host();
  let finishFirst;
  let firstStarted;
  const enteredRender = new Promise(done => { firstStarted = done; });
  context.mermaidLibrary = async () => ({initialize() {}, render(id, text) {
    return text === 'first' ? new Promise(done => { finishFirst = done; firstStarted(); }) : Promise.reject(new Error('second result'));
  }});
  const first = context.window.renderDiagram({text: 'first', engine: 'mermaid'});
  await enteredRender;
  await context.window.renderDiagram({text: 'second', engine: 'mermaid'});
  const published = context.window.diagramResult;
  finishFirst({svg: '<svg/>'});
  await first;
  assert.equal(context.window.diagramResult, published);
  assert.equal(published.error, 'second result');
  assert.equal(context.consoleMessages.filter(item => item.message === 'alldoc:diagram:error').length, 1);
});
function parserError() {
  return Object.assign(new Error('Parse error on line 2'), {hash: {
    text: 'EOF', token: 'EOF', line: 1,
    loc: {first_line: 2, last_line: 2, first_column: 0, last_column: 1}, expected: ['SQE']
  }});
}
test('complete parser record is accepted, including null and numeric tokens', () => {
  const context = host();
  for (const token of ['EOF', null, 1]) {
    const error = parserError(); error.hash.token = token;
    assert.equal(context.isMermaidSourceError(error), true);
  }
});
test('partial, inherited and malformed records remain renderer errors', () => {
  const context = host();
  for (const key of ['text', 'token', 'line', 'loc', 'expected']) {
    const error = parserError(); delete error.hash[key];
    assert.equal(context.isMermaidSourceError(error), false, key);
  }
  for (const key of ['first_line', 'last_line', 'first_column', 'last_column']) {
    const error = parserError(); delete error.hash.loc[key];
    assert.equal(context.isMermaidSourceError(error), false, key);
  }
  for (const change of [e => e.hash.line = -1, e => e.hash.line = 0.5,
    e => e.hash.loc.first_line = '2', e => e.hash.expected = [1],
    e => e.hash.token = NaN, e => e.hash.text = null]) {
    const error = parserError(); change(error);
    assert.equal(context.isMermaidSourceError(error), false);
  }
  assert.equal(context.isMermaidSourceError(Object.create(parserError())), false);
  assert.equal(context.isMermaidSourceError({hash: {text: '', token: null, line: 1}}), false);
});
test('messages, loader names and ordinary errors never imply source errors', () => {
  const context = host();
  for (const error of [new Error('syntax parse lexical'), {name: 'UnknownDiagramError', message: 'No diagram loader'},
    new TypeError('runtime'), null, undefined]) assert.equal(context.isMermaidSourceError(error), false);
});
test('only the Mermaid render catch emits the allowlisted source kind', async () => {
  for (const phase of ['load', 'initialize', 'render', 'sanitize', 'dot']) {
    const context = host();
    const failure = parserError();
    context.mermaidLibrary = async () => { if (phase === 'load') throw failure; return context.mermaid; };
    context.mermaid = {
      initialize() { if (phase === 'initialize') throw failure; },
      async render() { if (phase === 'render') throw failure; return {svg: '<svg/>'}; }
    };
    context.safeSvg = () => { throw failure; };
    context.renderDot = async () => { throw failure; };
    await context.window.renderDiagram({text: 'flowchart LR', engine: phase === 'dot' ? 'dot' : 'mermaid', dark: false});
    assert.equal(context.window.diagramResult.errorKind, phase === 'render' ? 'source' : 'renderer', phase);
    assert.equal(context.window.diagramResult.error, failure.message);
  }
});
test('generic render failures and size admission remain fatal renderer categories', async () => {
  const context = host();
  context.mermaidLibrary = async () => context.mermaid;
  let renders = 0;
  context.mermaid = {initialize() {}, async render() { renders++; throw new Error('renderer unavailable'); }};
  await context.window.renderDiagram({text: 'flowchart LR', engine: 'mermaid'});
  assert.equal(context.window.diagramResult.errorKind, 'renderer');
  await context.window.renderDiagram({text: 'x'.repeat(65537), engine: 'mermaid'});
  assert.equal(context.window.diagramResult.errorKind, 'renderer');
  assert.match(context.window.diagramResult.error, /64 KiB/);
  assert.equal(renders, 1);
});

test('diagnostic clock stays off by default and failures do not change rendering', () => {
  const context = host();
  let reads = 0;
  context.performance = {now() { reads++; throw new Error('owned unavailable clock'); }};
  assert.equal(context.diagnosticTimings(false), null);
  assert.equal(reads, 0);
  assert.equal(context.diagnosticTimings(true), null);
  assert.equal(reads, 1);
  context.performance = {now() { return 100; }};
  const timing = context.diagnosticTimings(true);
  context.performance.now = () => { throw new Error('owned clock failure'); };
  assert.doesNotThrow(() => timing.mark('layout_ready'));
  assert.deepEqual(Object.keys(timing.values), []);
});

test('opt-in render timings contain only phase offsets without source data', async () => {
  for (const enabled of [false, true]) {
    const context = host();
    let clock = 500;
    let reads = 0;
    context.performance = {now() { reads++; return clock += 2; }};
    context.mermaidLibrary = async () => context.mermaid;
    context.mermaid = {initialize() {}, async render() { return {svg: '<svg/>'}; }};
    context.safeSvg = () => ({getAttribute() { return '16'; }});
    context.preserveMermaidWordSpacing = () => {};
    context.semanticGraphFromSvg = () => ({version: 1, status: 'unavailable', reason: 'unsupported_diagram'});
    context.XMLSerializer = class { serializeToString() { return '<svg width="16" height="16"/>'; } };
    await context.window.renderDiagram({text: 'OWNED_SOURCE_MUST_NOT_APPEAR_IN_TIMINGS', engine: 'mermaid', timings: enabled});
    const result = context.window.diagramResult;
    assert.equal(result.error, undefined);
    if (enabled) {
      assert.deepEqual(Object.keys(result.timings), ['library_ready', 'initialized', 'layout_ready', 'sanitized', 'semantics_ready', 'serialized']);
      assert.deepEqual(Object.values(result.timings), [2, 4, 6, 8, 10, 12]);
      assert.equal(JSON.stringify(result.timings).includes('OWNED_SOURCE'), false);
    } else {
      assert.equal(result.timings, undefined);
      assert.equal(reads, 0);
    }
  }
});

// Reuse the real DOM already installed by the ordinary Mermaid source build.
// These cases exercise the packaged sanitizer and host boundary, not browser layout.
function domHost(t) {
  const {JSDOM} = require('../build/native/mermaid/source/node_modules/jsdom');
  const dom = new JSDOM('<!doctype html><div id="canvas"></div><div id="error"></div>', {
    url: 'https://appassets.androidplatform.net/diagrams/index.html', runScripts: 'outside-only'
  });
  t.after(() => dom.window.close());
  dom.window.console.info = () => {};
  const context = dom.getInternalVMContext();
  vm.runInContext(fs.readFileSync(path.join(__dirname, '../app/src/main/assets/diagrams/purify.min.js'), 'utf8'),
    context, {filename: 'diagrams/purify.min.js'});
  vm.runInContext(source, context, {filename: 'diagrams/host.js'});
  return dom.window;
}

const plainSvg = '<svg xmlns="http://www.w3.org/2000/svg" width="80" height="40" viewBox="0 0 80 40">' +
  '<defs><marker id="arrow"><path d="M0 0L4 2L0 4Z"/></marker></defs>' +
  '<path d="M0 20L60 20" marker-end="url(#arrow)"/><text x="2" y="12">Alice &amp; John</text></svg>';

test('real host preserves normal Mermaid and DOT SVG bytes, local markers and dimensions', async t => {
  const window = domHost(t);
  // Only the upstream render result is supplied; the complete host DOM pipeline is real.
  window.mermaidLibrary = async () => ({initialize() {}, async render() { return {svg: plainSvg}; }});
  window.renderDot = async () => plainSvg;
  for (const engine of ['mermaid', 'dot']) {
    await window.renderDiagram({text: 'owned diagram', engine});
    const result = window.diagramResult;
    assert.equal(result.error, undefined);
    assert.equal(result.svg, plainSvg);
    assert.equal(result.width, 80);
    assert.equal(result.height, 40);
    assert.deepEqual(JSON.parse(JSON.stringify(result.semanticGraph)), {
      version: 1, status: 'unavailable', reason: 'unsupported_diagram'
    });
    const canvas = window.document.getElementById('canvas');
    assert.equal(canvas.childElementCount, 1);
    assert.equal(canvas.firstElementChild.ownerDocument, window.document);
    assert.equal(canvas.firstElementChild.namespaceURI, 'http://www.w3.org/2000/svg');
    assert.equal(canvas.querySelector('path[marker-end]').getAttribute('marker-end'), 'url(#arrow)');
  }
});

test('real host preserves word gaps, XML namespace and accessible same-render flow semantics', async t => {
  const window = domHost(t);
  const svg = '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 200 100" aria-labelledby="owned-flow-title">' +
    '<title id="owned-flow-title">A to B</title><defs><marker id="arrow"><path d="M0 0L4 2L0 4Z"/></marker></defs>' +
    '<g id="node-a"><g class="label"><text><tspan class="text-outer-tspan">' +
    '<tspan class="text-inner-tspan">Start</tspan><tspan class="text-inner-tspan"> here</tspan>' +
    '</tspan></text></g></g><g id="node-b"><g class="label"><text>Review</text></g></g>' +
    '<path data-edge="true" data-id="edge-a-b" marker-end="url(#arrow)" d="M0 0L100 0"/></svg>';
  const flowchartSemantics = {version: 1, status: 'available', nodes: [
    {id: 'a', domId: 'node-a', kind: 'node', parentId: null, hasLabel: true},
    {id: 'b', domId: 'node-b', kind: 'node', parentId: null, hasLabel: true}
  ], edges: [{id: 'edge-a-b', start: 'a', end: 'b', startMarker: 'none', endMarker: 'point',
    layoutOnly: false, hasLabel: false}]};
  window.mermaidLibrary = async () => ({initialize() {}, async render() { return {svg, flowchartSemantics}; }});
  await window.renderDiagram({text: 'flowchart LR\n a[Start here] --> b[Review]', engine: 'mermaid'});
  const result = window.diagramResult;
  assert.equal(result.error, undefined);
  assert.equal(result.width, 200);
  assert.equal(result.height, 100);
  assert.deepEqual(JSON.parse(JSON.stringify(result.semanticGraph)), {version: 1, status: 'available',
    title: 'A to B', description: null,
    nodes: [{id: 'a', label: 'Start here', parentId: null, kind: 'node'},
      {id: 'b', label: 'Review', parentId: null, kind: 'node'}],
    edges: [{id: 'edge-a-b', start: 'a', end: 'b', label: '', startMarker: 'none',
      endMarker: 'point', layoutOnly: false}]
  });
  const parsed = new window.DOMParser().parseFromString(result.svg, 'image/svg+xml');
  assert.equal(parsed.querySelector('parsererror'), null);
  const text = parsed.querySelector('#node-a text');
  assert.equal(text.getAttributeNS('http://www.w3.org/XML/1998/namespace', 'space'), 'preserve');
  assert.equal(text.textContent, 'Start here');
  assert.equal(parsed.getElementById('node-a').namespaceURI, 'http://www.w3.org/2000/svg');
  assert.equal(parsed.querySelector('[data-edge]').getAttribute('marker-end'), 'url(#arrow)');
});

test('real SVG sanitizer removes active and external content while retaining local references', t => {
  const window = domHost(t);
  const svg = window.safeSvg('<svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" ' +
    'width="80" height="40" onload="alert(1)" style="background:red">' +
    '<script>alert(1)</script><foreignObject><div>active</div></foreignObject><image href="https://invalid.example/image"/>' +
    '<defs><path id="local" d="M0 0L1 1"/></defs><text><textPath xlink:href="#local">Local</textPath>' +
    '<textPath id="owned-remote" xlink:href="https://invalid.example/asset#local">Remote</textPath></text>' +
    '<path id="styled" onclick="alert(1)" style="fill:url(https://invalid.example/fill);stroke:url(#local)"/>' +
    '<style>@import url(https://invalid.example/style); .owned {fill:url(#local)}</style></svg>');
  assert.equal(svg.ownerDocument, window.document);
  assert.equal(svg.parentElement, null);
  assert.equal(svg.getAttribute('viewBox'), '0 0 80 40');
  assert.equal(svg.hasAttribute('onload'), false);
  assert.equal(svg.hasAttribute('style'), false);
  assert.equal(svg.querySelector('script,foreignObject,image'), null);
  assert.equal(svg.querySelector('textPath').getAttributeNS('http://www.w3.org/1999/xlink', 'href'), '#local');
  assert.equal(svg.querySelector('#owned-remote').hasAttributeNS('http://www.w3.org/1999/xlink', 'href'), false);
  assert.equal(svg.querySelector('#styled').hasAttribute('onclick'), false);
  assert.match(svg.querySelector('#styled').getAttribute('style'), /stroke:url\(#local\)/);
  const serialized = new window.XMLSerializer().serializeToString(svg);
  assert.equal(serialized.includes('invalid.example'), false);
  assert.equal(serialized.includes('@import'), false);
});

test('real invalid SVG remains a renderer error and the next normal result recovers', async t => {
  const window = domHost(t);
  for (const invalid of ['<div>not SVG</div>', '<svg xmlns="http://www.w3.org/2000/svg"/>']) {
    window.renderDot = async () => invalid;
    await window.renderDiagram({text: 'owned invalid renderer output', engine: 'dot'});
    assert.equal(window.diagramResult.errorKind, 'renderer');
    assert.equal(window.document.getElementById('canvas').childElementCount, 0);
    assert.equal(window.document.getElementById('error').hidden, false);
    window.renderDot = async () => plainSvg;
    await window.renderDiagram({text: 'owned recovery', engine: 'dot'});
    assert.equal(window.diagramResult.svg, plainSvg);
    assert.equal(window.document.getElementById('canvas').childElementCount, 1);
    assert.equal(window.document.getElementById('error').hidden, true);
  }
});


// Explicit opt-in: this exercises an already-built worker; it never builds or locates one.
// Reuse the existing DOM dependency for output structure, not Android raster/fidelity credit.
const dotWorkerPath = process.env.ALLDOC_DOT_WORKER;
const dotOutputPath = process.env.ALLDOC_DOT_OUTPUT;
test('native DOT worker preserves authored graph content and typed failures', {
  skip: !dotWorkerPath && !dotOutputPath ? 'Set ALLDOC_DOT_WORKER and a new ALLDOC_DOT_OUTPUT directory' : false
}, async t => {
  assert.ok(dotWorkerPath && dotOutputPath, 'Both explicit native worker and output directory are required');
  const {spawnSync} = require('node:child_process');
  const {createHash} = require('node:crypto');
  const {JSDOM} = require('../build/native/mermaid/source/node_modules/jsdom');
  const worker = fs.realpathSync(path.resolve(dotWorkerPath));
  assert.ok(fs.statSync(worker).isFile());
  const digest = bytes => createHash('sha256').update(bytes).digest('hex');
  const workerHash = digest(fs.readFileSync(worker));
  const output = path.resolve(dotOutputPath);
  fs.mkdirSync(output); // An existing output is evidence, never a fresh worker result.
  const fixtureBytes = fs.readFileSync(path.join(__dirname, 'fixtures/native-dot.json'));
  const corpus = JSON.parse(fixtureBytes);
  assert.equal(corpus.version, 1);
  const dom = new JSDOM();
  t.after(() => dom.window.close());
  t.after(() => assert.equal(digest(fs.readFileSync(worker)), workerHash, 'Worker changed during qualification'));
  const RAW_LIMIT = 12 * 1024 * 1024;
  const UTF16_LIMIT = 4 * 1024 * 1024;
  const META_LIMIT = 64 * 1024;
  function invoke(id, text, expectedExit, check, expectedError) {
    const directory = path.join(output, id);
    fs.mkdirSync(directory);
    const input = path.join(directory, 'input.utf8');
    const svgPath = path.join(directory, 'layout.svg');
    const resultPath = path.join(directory, 'result.json');
    fs.writeFileSync(input, text, {flag: 'wx'});
    let stdout, stderr;
    const failures = [];
    const argv = ['--dot', input, svgPath, resultPath];
    const record = {worker, workerHash, argv, corpusSha256: digest(fixtureBytes),
      inputSha256: digest(Buffer.from(text)), inputBytes: Buffer.byteLength(text),
      started: new Date().toISOString(), passed: false};
    try {
      stdout = fs.openSync(path.join(directory, 'stdout.log'), 'wx');
      stderr = fs.openSync(path.join(directory, 'stderr.log'), 'wx');
      const child = spawnSync(worker, argv, {stdio: ['ignore', stdout, stderr]});
      record.exitCode = child.status; record.signal = child.signal;
      assert.ifError(child.error);
      assert.equal(child.signal, null, 'Signal termination is not a typed renderer outcome');
      assert.equal(child.status, expectedExit);
      const metadataBytes = fs.readFileSync(resultPath);
      assert.ok(metadataBytes.length > 0 && metadataBytes.length <= META_LIMIT);
      record.metadataSha256 = digest(metadataBytes);
      record.metadataBytes = metadataBytes.length;
      const metadata = JSON.parse(new TextDecoder('utf-8', {fatal: true}).decode(metadataBytes));
      if (expectedExit !== 0) {
        assert.equal(metadata.ok, false);
        assert.equal(metadata.errorKind, expectedExit === 1 ? 'source' : 'renderer');
        assert.equal(typeof metadata.error, 'string');
        assert.ok(metadata.error.length > 0 && metadata.error.length <= 2000);
        if (expectedError !== undefined) assert.equal(metadata.error, expectedError);
        assert.equal(fs.existsSync(svgPath), false, 'Known typed failure must remove its partial SVG');
        assert.equal(metadata.svg, undefined);
        if (check) check(metadata);
      } else {
        assert.equal(metadata.ok, true);
        assert.equal(metadata.error, undefined);
        assert.equal(metadata.errorKind, undefined);
        assert.deepEqual(metadata.semanticGraph, {version: 1, status: 'unavailable', reason: 'unsupported_diagram'});
        assert.ok(Number.isFinite(metadata.width) && metadata.width > 0);
        assert.ok(Number.isFinite(metadata.height) && metadata.height > 0);
        const raw = fs.readFileSync(svgPath);
        assert.ok(raw.length > 0 && raw.length <= RAW_LIMIT);
        const text = new TextDecoder('utf-8', {fatal: true}).decode(raw);
        assert.ok(text.length <= UTF16_LIMIT, 'Normal corpus must fit the separate Kotlin SVG admission');
        record.svgSha256 = digest(raw); record.svgBytes = raw.length; record.svgUtf16Units = text.length;
        const document = new dom.window.DOMParser().parseFromString(text, 'image/svg+xml');
        assert.equal(document.querySelector('parsererror'), null);
        const svg = document.documentElement;
        assert.equal(svg.localName, 'svg');
        assert.equal(svg.namespaceURI, 'http://www.w3.org/2000/svg');
        const viewBox = numbers(svg.getAttribute('viewBox'));
        assert.equal(viewBox.length, 4);
        assert.ok(viewBox[2] > 0 && viewBox[3] > 0);
        assert.equal(viewBox[2], metadata.width); assert.equal(viewBox[3], metadata.height);
        assert.equal(Number(svg.getAttribute('width')), metadata.width);
        assert.equal(Number(svg.getAttribute('height')), metadata.height);
        for (const item of svg.querySelectorAll('text')) {
          assert.deepEqual(
            [item.getAttributeNS('http://www.w3.org/XML/1998/namespace', 'space'), item.hasAttribute('id')],
            ['preserve', false], 'Pinned Graphviz text owners retain whitespace without conflicting emitted IDs');
          assert.equal(numbers(item.getAttribute('x')).length, 1, 'Text retains its finite x coordinate');
          assert.equal(numbers(item.getAttribute('y')).length, 1, 'Text retains its finite y coordinate');
        }
        for (const item of svg.querySelectorAll('g.edge path')) pathSegments(item);
        check(svg);
      }
    } catch (failure) {
      failures.push(failure);
    } finally {
      for (const descriptor of [stdout, stderr]) if (descriptor !== undefined) {
        try { fs.closeSync(descriptor); } catch (failure) { failures.push(failure); }
      }
      record.finished = new Date().toISOString();
      record.passed = failures.length === 0;
      if (failures.length) record.failures = failures.map(error => String(error && error.stack || error));
      try {
        fs.writeFileSync(path.join(directory, 'qualification.json'), JSON.stringify(record, null, 2) + '\n', {flag: 'wx'});
      } catch (failure) { failures.push(failure); }
    }
    if (failures.length === 1) throw failures[0];
    if (failures.length > 1) throw new AggregateError(failures, 'DOT qualification failed; cleanup failures retained');
  }
  function numbers(value) {
    assert.equal(typeof value, 'string');
    const tokens = value.trim().split(/[ ,]+/);
    assert.ok(tokens.every(token => /^[-+]?(?:\d*\.\d+|\d+\.?\d*)(?:[eE][-+]?\d+)?$/.test(token)), value);
    const result = tokens.map(Number);
    assert.ok(result.every(Number.isFinite), value);
    return result;
  }
  function polygonBounds(polygon) {
    const values = numbers(polygon.getAttribute('points'));
    assert.equal(values.length % 2, 0);
    const xs = values.filter((_, i) => i % 2 === 0), ys = values.filter((_, i) => i % 2 === 1);
    return [Math.min(...xs), Math.min(...ys), Math.max(...xs), Math.max(...ys)];
  }
  function bounds(group) { return polygonBounds(group.querySelector('polygon')); }
  function center(group) { const b = bounds(group); return [(b[0] + b[2]) / 2, (b[1] + b[3]) / 2]; }
  function pathSegments(element) {
    assert.ok(element, 'Required edge geometry is present');
    const data = element.getAttribute('d');
    assert.equal(typeof data, 'string');
    const tokens = [];
    let consumed = 0;
    for (const match of data.matchAll(/[A-Za-z]|[-+]?(?:\d*\.\d+|\d+\.?\d*)(?:[eE][-+]?\d+)?/g)) {
      assert.match(data.slice(consumed, match.index), /^[\s,]*$/, 'Unparsed edge path characters');
      tokens.push(match[0]);
      consumed = match.index + match[0].length;
    }
    assert.match(data.slice(consumed), /^[\s,]*$/, 'Unparsed edge path suffix');
    assert.ok(tokens.length > 2);
    const segments = [];
    let command;
    for (let i = 0; i < tokens.length;) {
      if (/^[A-Za-z]$/.test(tokens[i])) command = tokens[i++];
      const count = {M: 2, L: 2, C: 6}[command];
      assert.ok(count, 'Expected Graphviz absolute M/L/C edge commands: ' + command);
      const values = tokens.slice(i, i += count).map(Number);
      assert.equal(values.length, count); assert.ok(values.every(Number.isFinite));
      segments.push({command, values});
      if (command === 'M') command = 'L'; // SVG permits omitted repeated command letters.
    }
    assert.equal(segments[0].command, 'M');
    assert.ok(segments.some(item => item.command !== 'M'));
    return segments;
  }
  function straightSegments(element) {
    let previous;
    for (const {command, values} of pathSegments(element)) {
      const end = values.slice(-2);
      if (command === 'C') {
        const dx = end[0] - previous[0], dy = end[1] - previous[1];
        for (let i = 0; i < 4; i += 2) {
          const cross = dx * (values[i + 1] - previous[1]) - dy * (values[i] - previous[0]);
          assert.ok(Math.abs(cross) <= Math.max(1, dx * dx + dy * dy) * 0.001,
            'Polyline/line controls remain collinear despite SVG cubic encoding');
        }
      }
      previous = end;
    }
  }
  for (const fixture of corpus.cases) await t.test(fixture.id, () => invoke(fixture.id, fixture.source, 0, svg => {
    for (const [kind, count] of [['node', fixture.nodes], ['edge', fixture.edges], ['cluster', fixture.clusters]])
      assert.equal(svg.querySelectorAll('g.' + kind).length, count, kind);
    const labels = [...svg.querySelectorAll('text')].map(item => item.textContent);
    for (const label of fixture.texts) assert.ok(labels.includes(label), 'Missing exact authored text: ' + label);
    const element = id => { const found = svg.querySelector('#' + id); assert.ok(found, id); return found; };
    if (fixture.id === 'html-ports') {
      const table = element('table_source');
      const label = [...table.querySelectorAll('text')].find(item => item.textContent === 'A & B');
      assert.equal(label.getAttribute('font-weight'), 'bold');
      const x = Number(label.getAttribute('x')), y = Number(label.getAttribute('y'));
      const cells = [...table.querySelectorAll('polygon')].map(polygonBounds)
        .filter(b => x >= b[0] && x <= b[2] && y >= b[1] && y <= b[3])
        .sort((a, b) => (a[2] - a[0]) * (a[3] - a[1]) - (b[2] - b[0]) * (b[3] - b[1]));
      assert.ok(cells.length >= 2, 'Label retains a bordered cell within the table');
      const cell = cells[0], start = pathSegments(element('port_edge').querySelector('path'))[0].values;
      assert.ok(start[0] >= (cell[0] + cell[2]) / 2);
      assert.ok(Math.abs(start[1] - (cell[1] + cell[3]) / 2) < (cell[3] - cell[1]) / 3,
        'Edge starts at the authored result port, not the whole table center');
    } else if (fixture.id === 'clusters-polyline') {
      const ids = ['read_node', 'check_node', 'write_node', 'done_node'];
      const centers = ids.map(id => center(element(id)));
      for (let i = 1; i < centers.length; i++) assert.ok(centers[i][0] > centers[i - 1][0], 'LR ordering');
      for (const [cluster, members] of [['ingest_cluster', ids.slice(0, 2)], ['publish_cluster', ids.slice(2)]]) {
        const b = bounds(element(cluster));
        for (const id of members) { const c = center(element(id)); assert.ok(c[0] > b[0] && c[0] < b[2] && c[1] > b[1] && c[1] < b[3]); }
      }
      for (const edge of svg.querySelectorAll('g.edge path')) straightSegments(edge);
    } else if (fixture.id === 'unicode-arrows') {
      const vee = element('vee_edge'), both = element('both_edge');
      assert.ok(vee.querySelector('path').getAttribute('stroke-dasharray'));
      const points = numbers(vee.querySelector('polygon').getAttribute('points'));
      assert.ok(new Set(Array.from({length: points.length / 2}, (_, i) => points.slice(i * 2, i * 2 + 2).join(','))).size > 3,
        'Vee is preserved instead of being replaced by a triangle');
      assert.equal(both.querySelectorAll('ellipse').length, 1);
      assert.equal(both.querySelector('ellipse').getAttribute('fill'), 'none');
      assert.equal(both.querySelectorAll('polygon').length, 1);
      const triangle = numbers(both.querySelector('polygon').getAttribute('points'));
      assert.equal(new Set(Array.from({length: triangle.length / 2}, (_, i) => triangle.slice(i * 2, i * 2 + 2).join(','))).size, 3,
        'The authored normal arrowhead retains three distinct vertices');
    } else if (fixture.id === 'undirected') {
      for (const edge of svg.querySelectorAll('g.edge')) {
        assert.equal(edge.querySelectorAll('polygon,ellipse').length, 0, 'Undirected edge has no invented arrows');
        straightSegments(edge.querySelector('path'));
      }
      assert.ok(element('dotted_edge').querySelector('path').getAttribute('stroke-dasharray'));
      const stroke = id => Number(element(id).querySelector('path').getAttribute('stroke-width') || 1);
      assert.ok(stroke('bold_edge') > stroke('shared_edge'));
    }
  }));
  const basic = 'digraph Boundary { a [label="東京"]; }\n//';
  const boundary = basic + 'x'.repeat(65536 - Buffer.byteLength(basic));
  await t.test('exact UTF8 source boundary', () => invoke('source-boundary', boundary, 0, () => {}));
  await t.test('one byte over UTF8 source boundary is a renderer limit', () => invoke('source-limit', boundary + 'x', 2, undefined, 'Diagram exceeds the preview limit.'));
  await t.test('empty source is admission failure, not verified parser error', () => invoke('source-empty', '', 2, undefined, 'Diagram exceeds the preview limit.'));
  await t.test('invalid DOT grammar has typed source failure', () => invoke('invalid-syntax', 'digraph Broken { a -> ; }', 1));
  // The pinned grammar permits one graph name, then requires '{': the second atom is the error token.
  await t.test('Unicode syntax diagnostics retain the unexpected identifier', () =>
    invoke('unicode-syntax', 'digraph Owned 東京 { a -> b; }', 1, result => {
      assert.ok(result.error.includes('東京'), 'The actual parser diagnostic retains its Unicode token');
    }));
  const invalidUtf8 = Buffer.concat([Buffer.from('digraph { a [label="'), Buffer.from([0xc3, 0x28]), Buffer.from('"]; }')]);
  await t.test('invalid UTF8 is a renderer admission failure, not a verified syntax error', () =>
    invoke('invalid-utf8', invalidUtf8, 2, undefined, 'DOT source contains invalid Unicode.'));
  // Ordinary default-label expansion exceeds the output bound without a large source or extra graph edges.
  const expansion = 'digraph Expansion { node [label="' + 'x'.repeat(15000) + '"]; ' +
    Array.from({length: 900}, (_, i) => 'n' + i + ';').join(' ') + ' }';
  assert.ok(Buffer.byteLength(expansion) < 65536);
  await t.test('actual expanded SVG hits bounded writer and removes partial output', () => invoke('svg-limit', expansion, 2, undefined, 'The rendered diagram exceeds the native SVG byte limit.'));
  for (const fixture of corpus.pendingCases) await t.test(fixture.id, {skip: fixture.reason}, () => {});
});
