"""Unexecuted D8 profile Source option; no IO, launch, admission, or RSS-cap grant.

Callers must authenticate each exact raw buffer before decode. All decode and
accounting remains in the existing 512 MiB Python-only preflight/postflight.
These limits bound accepted metadata, not CPython/native allocator RSS.
"""
import json
import sys


LIMITS = {
    'uniqueDocuments': 64,
    'perDocumentEncodedBytes': 8 * 1024 * 1024,
    'uniqueEncodedBytes': 16 * 1024 * 1024,
    'totalReadEncodedBytes': 64 * 1024 * 1024,
    'readCalls': 128,
    'reachableBytes': 64 * 1024 * 1024,
    'nodes': 200000,
    'depth': 32,
    'stringCharacters': 1024 * 1024,
    'collectorBytes': 16 * 1024 * 1024,
}


def need(ok, message):
    if not ok:
        raise ValueError(message)


class ExactMetadataLedger:
    """Finite, pinned allowlist; duplicates still charge parser/read work.

    Current B/C/admission/operator records cannot be back-pinned by a profile
    which B pins. They require separate fixed bounded envelopes in the caller;
    this helper does not silently exempt them or constitute full integration.
    """
    def __init__(self, rows):
        need(type(rows) is list and 0 < len(rows) <= LIMITS['uniqueDocuments'],
             'Finite nonempty exact document profile required')
        self.rows = {}
        self.bytes_read = 0
        self.loads = 0
        for row in rows:
            need(set(row) == {'path', 'bytes', 'sha256'} and type(row['path']) is str,
                 'Exact pin shape required')
            need(type(row['bytes']) is int and 0 < row['bytes'] <= LIMITS['perDocumentEncodedBytes'],
                 'Per-document profile cap')
            need(type(row['sha256']) is str and len(row['sha256']) == 64
                 and all(c in '0123456789abcdef' for c in row['sha256']), 'Exact SHA256')
            need(row['path'] not in self.rows, 'Duplicate metadata path')
            self.rows[row['path']] = dict(row)
        need(sum(x['bytes'] for x in self.rows.values()) <= LIMITS['uniqueEncodedBytes'],
             'Aggregate exact metadata cap')

    def decode_authenticated(self, row, raw):
        # Authentication must consume this same buffer; independently checked
        # again here so no hash-then-reopen or a claimed-authentication bypass.
        import hashlib
        need(self.rows.get(row['path']) == row, 'Unprofiled or foreign document generation')
        need(type(raw) is bytes and len(raw) == row['bytes']
             and hashlib.sha256(raw).hexdigest() == row['sha256'], 'Exact authenticated buffer')
        self.bytes_read += len(raw)
        self.loads += 1
        need(self.bytes_read <= LIMITS['totalReadEncodedBytes'], 'Aggregate repeated-read cap')
        need(self.loads <= LIMITS['readCalls'], 'Finite metadata read-call cap')
        value = json.loads(raw)
        need(type(value) is dict, 'Profiled object document required')
        return value


def reachable_stats(roots):
    """Measure JSON object reachability, not RSS or a parser peak.

    A depth-first iterator stack avoids a width-sized worklist. The identity set
    and iterator stack are themselves counted. Use after raw parse buffers and
    transient validation views have left scope; all activity is before the JVM.
    """
    need(type(roots) is list and len(roots) <= LIMITS['uniqueDocuments'], 'Finite root set')
    seen = set()
    frames = [iter(roots)]
    size = 0
    maximum_depth = 0
    seen_id_bytes = 0
    collector_peak = 0
    counts = {}
    while frames:
        maximum_depth = max(maximum_depth, len(frames))
        need(maximum_depth <= LIMITS['depth'], 'Metadata depth cap')
        try:
            value = next(frames[-1])
        except StopIteration:
            frames.pop()
            continue
        ident = id(value)
        if ident in seen:
            continue
        seen.add(ident)
        seen_id_bytes += sys.getsizeof(ident)
        need(len(seen) <= LIMITS['nodes'], 'Metadata node cap')
        kind = type(value)
        need(kind in (dict, list, str, int, float, bool, type(None)), 'Non-JSON live object')
        counts[kind.__name__] = counts.get(kind.__name__, 0) + 1
        size += sys.getsizeof(value)
        need(size <= LIMITS['reachableBytes'], 'Reachable metadata cap')
        if kind is str:
            need(len(value) <= LIMITS['stringCharacters'], 'Scalar string cap')
        elif kind is dict:
            need(all(type(k) is str for k in value), 'JSON keys must be strings')
            frames.append(iter(_dict_values(value)))
        elif kind is list:
            frames.append(iter(value))
        collector = sys.getsizeof(seen) + seen_id_bytes + sys.getsizeof(frames) + sys.getsizeof(roots)
        collector += sum(sys.getsizeof(frame) for frame in frames)
        collector += sys.getsizeof(counts) + sum(sys.getsizeof(k) + sys.getsizeof(v) for k,v in counts.items())
        collector_peak = max(collector_peak, collector)
        need(collector <= LIMITS['collectorBytes'], 'Measurement collector cap')
    return dict(reachableBytes=size, nodes=len(seen), counts=counts,
                maximumDepth=maximum_depth, collectorPeakBytes=collector_peak,
                notRss=True, notParserPeak=True, notBudgetApproval=True)


def _dict_values(value):
    for key, item in value.items():
        yield key
        yield item


def gross_rss_candidate(jvm, candidate_overlap_python_bytes):
    """Candidate arithmetic only; a lower number is never an admission result."""
    keys = ('heapBytes', 'metaspaceBytes', 'codeCacheBytes', 'directBytes', 'vmStackAndNativeBytes')
    need(set(jvm) == set(keys) and all(type(jvm[k]) is int and jvm[k] >= 0 for k in keys),
         'Full unchanged JVM component map')
    need(candidate_overlap_python_bytes == 256 * 1024 * 1024, 'Only the explicitly proposed overlap option')
    return dict(preflightPythonBytes=512 * 1024 * 1024,
                childOverlapPythonCandidateBytes=candidate_overlap_python_bytes,
                grossRssCandidateBytes=max(512 * 1024 * 1024,
                    candidate_overlap_python_bytes + sum(jvm.values())),
                executablePythonFloorBytes=512 * 1024 * 1024,
                candidateEligible=False, actualEvidence=None)
