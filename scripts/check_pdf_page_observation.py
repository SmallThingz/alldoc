"""Offline check: python3 check_pdf_page_observation.py PLAN.json FIXTURE.pdf RECEIPT.json ...

Freeze a plan per build, fixture, window geometry, clock, conditioning and observer.
Plan keys: buildSha256, fixtureSha256, conditionsSha256 (frozen protocol/environment),
captureSize [w,h], pageRect [l,t,r,b], pageRgbaSha256 [page0,page1] (independent
goldens at that geometry), sessions (ordered run IDs). Receipt: planSha256, session,
clock "elapsedRealtimeNanos", events from one fresh reader: open, next, previous.
Each event: action, dispatchNs, samples in acquisition order. Each sample:
startNs, returnNs, png (relative path), sha256. Retain the negatives, stop at first
match. Times, accepted actions, installed build/window and capture provenance
are producer-reported, not verified runtime facts. The producer must bind them in one
continuous session; this offline verifier cannot attest those facts from PNGs.
An open is not OS-cold. A revisit is not necessarily a resident bitmap hit. No
display-present timestamp, frame interval or raster duration is derived here.
"""
from io import BytesIO
import hashlib
import json
import os
import re
import sys
from pathlib import Path
from statistics import median

from PIL import Image


def require(ok, message):
    if not ok:
        raise ValueError(message)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def integer(n):
    return type(n) is int and n >= 0


# Screenshots only. A PNG decoder can otherwise select a poster or first frame
# from an animation. Walk chunk boundaries, not arbitrary payload substrings.
MAX_PNG_BYTES = 64 << 20


def rgba_digest(raw, size, rect):
    require(raw.startswith(b'\x89PNG\r\n\x1a\n'), 'not a PNG capture')
    pos = 8
    while pos + 12 <= len(raw):
        length = int.from_bytes(raw[pos:pos+4], 'big')
        kind = raw[pos+4:pos+8]
        pos += 12 + length
        require(pos <= len(raw), 'truncated PNG chunk')
        require(kind not in (b'acTL', b'fcTL', b'fdAT'), 'animated PNG capture')
        if kind == b'IEND':
            require(length == 0 and pos == len(raw), 'trailing or concatenated PNG data')
            break
    else:
        raise ValueError('missing PNG end')
    with Image.open(BytesIO(raw)) as image:
        require(image.format == 'PNG' and image.n_frames == 1 and list(image.size) == size,
                'wrong capture format, frame count or size')
        return sha(image.crop(rect).convert('RGBA').tobytes())


def observe(event, golden, base, size, rect):
    start = event['dispatchNs']
    require(integer(start), 'missing monotonic dispatch time')
    prior = start
    samples = event['samples']
    for i, s in enumerate(samples):
        a, b = s['startNs'], s['returnNs']
        require(integer(a) and integer(b) and prior <= a <= b, 'overlapping or reversed captures')
        prior = b
        path = (base / s['png']).resolve()
        require(path.is_relative_to(base) and path.is_file(), 'missing local frame')
        with path.open('rb') as f:
            n = os.fstat(f.fileno()).st_size
            require(0 < n <= MAX_PNG_BYTES, 'empty or oversize capture')
            raw = f.read(n + 1)
        require(len(raw) == n and sha(raw) == s['sha256'], 'changed capture')
        if rgba_digest(raw, size, rect) == golden:
            require(i + 1 == len(samples), 'first matching frame was not used')
            return {'sampleIndex': i, 'pngSha256': s['sha256'], 'captureStartNs': a, 'captureReturnNs': b}
    raise ValueError('no observed frame matching the target page')


def measure(plan_path, fixture, receipts):
    raw = plan_path.read_bytes()
    plan = json.loads(raw)
    ids, size, rect, gold = (plan[k] for k in ('sessions', 'captureSize', 'pageRect', 'pageRgbaSha256'))
    require(ids and len(ids) == len(set(ids)) == len(receipts), 'incomplete or duplicate sessions')
    require(len(size) == 2 and len(rect) == 4 and all(map(integer, [*size, *rect]))
            and size[0] * size[1] <= 16_777_216
            and 0 <= rect[0] < rect[2] <= size[0] and 0 <= rect[1] < rect[3] <= size[1],
            'invalid reference geometry')
    require(len(gold) == 2 and gold[0] != gold[1] and all(re.fullmatch('[a-f0-9]{64}', s)
            for s in [*gold, plan['conditionsSha256'], plan['buildSha256']]), 'invalid reference binding')
    with fixture.open('rb') as f:
        require(hashlib.file_digest(f, 'sha256').hexdigest() == plan['fixtureSha256'], 'fixture changed')
    opens, returns, observations = [], [], []
    plan_sha = sha(raw)
    for session, path in zip(ids, receipts):
        receipt = path.read_bytes()
        r = json.loads(receipt)
        require(r['session'] == session and r['planSha256'] == plan_sha
                and r['clock'] == 'elapsedRealtimeNanos', 'session, plan or clock mismatch')
        events = r['events']
        require([e['action'] for e in events] == ['open', 'next', 'previous'], 'wrong operation history')
        end = 0
        measures = []
        for i, (e, target) in enumerate(zip(events, [0, 1, 0])):
            require(integer(e['dispatchNs']) and e['dispatchNs'] > end, 'overlapping operations')
            match = observe(e, gold[target], path.resolve().parent, size, rect)
            end = match['captureReturnNs']
            ns = end - e['dispatchNs']
            measures.append(dict(eventIndex=i, action=e['action'], targetPage=target,
                                 dispatchNs=e['dispatchNs'], packetDeltaNs=ns, **match))
            if i == 0:
                opens.append(ns)
            elif i == 2:
                returns.append(ns)
        observations.append({'session': session, 'receiptSha256': sha(receipt), 'events': measures,
                             'openAndRevisitPngIdentical': measures[0]['pngSha256'] == measures[2]['pngSha256']})
    return {'scope': 'offline submitted packet; not physical QA', 'planSha256': plan_sha,
            'fixtureSha256': plan['fixtureSha256'], 'plannedBuildSha256': plan['buildSha256'],
            'plannedConditionsSha256': plan['conditionsSha256'],
            'verified': 'fixture and submitted PNG hashes, static decoded crop matches; packet order and arithmetic',
            'producerReported': {
                'clock': 'elapsedRealtimeNanos', 'acceptedActionsAndCaptureProvenance': 'not independently verified',
                'endpoint': 'reported dispatch to return of first submitted matching capture; conditional upper bound',
                'nSessions': len(ids), 'observations': observations,
                'openPacketMedianMs': median(opens) / 1e6, 'sameSessionRevisitPacketMedianMs': median(returns) / 1e6},
            'runtimeVerifiedDispatchToCaptureMedianMs': None, 'presentTimeNs': None, 'rasterDurationNs': None}



if __name__ == '__main__':
    if len(sys.argv) < 4:
        sys.exit(__doc__)
    try:
        print(json.dumps(measure(Path(sys.argv[1]), Path(sys.argv[2]), list(map(Path, sys.argv[3:])))))
    except (OSError, ValueError, KeyError, TypeError) as error:
        sys.exit(f'Invalid observation: {error}')
