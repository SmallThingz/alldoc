from io import BytesIO
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from PIL import Image
from check_pdf_page_observation import measure, observe, rgba_digest, sha


class Observations(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        d = self.d = Path(tmp.name)
        self.pdf = d / 'fixture'
        self.pdf.write_bytes(b'test fixture only')
        gold = []
        frames = []
        for name in ('red', 'blue'):
            with Image.new('RGBA', (2, 3), name) as im:
                gold.append(sha(im.tobytes()))
                path = d / (name + '.png')
                im.save(path)
                frames.append(dict(png=path.name, sha256=sha(path.read_bytes())))
        self.plan = d / 'plan'
        self.plan.write_text(json.dumps(dict(sessions=['a', 'b', 'c'], captureSize=[2, 3],
            pageRect=[0, 0, 2, 3], pageRgbaSha256=gold, fixtureSha256=sha(self.pdf.read_bytes()),
            buildSha256='a'*64, conditionsSha256='b'*64)))
        self.paths = [d / x for x in ('a', 'b', 'c')]
        # Skew and stagger so median(delta) differs from mean(delta) and median(end)-median(start).
        millis = ((2, 49, 31), (31, 31, 4), (4, 17, 8))
        for n, p in enumerate(self.paths):
            events = []
            for i, action in enumerate(('open','next','previous')):
                start = n*1_000_000_000 + (i + 1)*100_000_000
                ok = start + millis[n][i]*1_000_000
                events.append(dict(action=action, dispatchNs=start, samples=[
                    dict(**frames[1-(i%2)], startNs=start+1, returnNs=start+2),
                    dict(**frames[i%2], startNs=start+3, returnNs=ok)]))
            p.write_text(json.dumps(dict(session=p.name, clock='elapsedRealtimeNanos',
                planSha256=sha(self.plan.read_bytes()), events=events)))

    def check(self):
        return measure(self.plan, self.pdf, self.paths)

    def test_medians_of_deltas_not_samples_or_setup(self):
        r = self.check()
        reported = r['producerReported']
        self.assertEqual((reported['openPacketMedianMs'], reported['sameSessionRevisitPacketMedianMs']), (4, 8))
        self.assertIsNone(r['runtimeVerifiedDispatchToCaptureMedianMs'])
        self.assertIsNone(r['presentTimeNs'])
        self.assertIsNone(r['rasterDurationNs'])
        for o, path in zip(reported['observations'], self.paths, strict=True):
            a, setup, b = o['events']
            self.assertEqual(o['receiptSha256'], sha(path.read_bytes()))
            self.assertTrue(o['openAndRevisitPngIdentical'])
            self.assertEqual(a['pngSha256'], b['pngSha256'])
            self.assertEqual([e['action'] for e in (a, setup, b)], ['open', 'next', 'previous'])
            self.assertLess(a['captureReturnNs'], b['dispatchNs'])
            self.assertNotEqual(a['packetDeltaNs'], b['packetDeltaNs'])

    def test_offset_crop_not_chrome_or_origin(self):
        plan = json.loads(self.plan.read_bytes())
        plan.update(captureSize=[7, 6], pageRect=[2, 3, 6, 5],
                    pageRgbaSha256=[sha(bytes(c)*8) for c in ((255, 0, 0, 255), (0, 0, 255, 255))])
        self.plan.write_text(json.dumps(plan))
        def rebind():
            for p in self.paths:
                r = json.loads(p.read_bytes())
                r['planSha256'] = sha(self.plan.read_bytes())
                for e in r['events']:
                    for sample in e['samples']:
                        sample['sha256'] = sha((self.d / sample['png']).read_bytes())
                p.write_text(json.dumps(r))
        for color in ('red', 'blue'):
            with Image.new('RGBA', (7, 6), 'black') as im:
                im.paste(color, (2, 3, 6, 5))
                for pt in [(1, 3), (2, 2), (6, 4), (5, 5)]:
                    im.putpixel(pt, (1, 2, 3, 255))
                im.save(self.d / (color + '.png'))
        rebind()
        self.check()  # All four outside-edge changes are excluded by the plan.
        path = self.d / 'red.png'
        with Image.open(path) as source:
            modified = source.copy()
        modified.putpixel((5, 4), (1, 2, 3, 255))
        modified.save(path)
        rebind()  # Not a file hash failure: only the inside pixel is now wrong.
        with self.assertRaisesRegex(ValueError, 'no observed frame matching'):
            self.check()

    def test_no_animation_default_poster_or_concatenated_png(self):
        import struct
        from zlib import crc32
        regular = (self.d / 'red.png').read_bytes()
        with Image.new('RGBA', (2, 3), 'red') as first, Image.new('RGBA', (2, 3), 'blue') as second:
            for poster in (False, True):
                buf = BytesIO()
                first.save(buf, format='PNG', save_all=True, default_image=poster, append_images=[second])
                with self.assertRaisesRegex(ValueError, 'animated'):
                    rgba_digest(buf.getvalue(), [2, 3], (0, 0, 2, 3))
        # APNG may declare just one animation frame. An n_frames-only check misses it.
        def chunk(kind, data):
            return struct.pack('>I', len(data)) + kind + data + struct.pack('>I', crc32(kind + data))
        ctl = chunk(b'acTL', struct.pack('>II', 1, 0))
        ctl += chunk(b'fcTL', struct.pack('>IIIIIHHBB', 0, 2, 3, 0, 0, 1, 1, 0, 0))
        with self.assertRaisesRegex(ValueError, 'animated'):
            rgba_digest(regular[:33] + ctl + regular[33:], [2, 3], (0, 0, 2, 3))
        with self.assertRaisesRegex(ValueError, 'trailing'):
            rgba_digest(regular + regular, [2, 3], (0, 0, 2, 3))

    def test_decode_the_hashed_snapshot_even_if_file_changes(self):
        red, blue = self.d / 'red.png', self.d / 'blue.png'
        before, after = red.read_bytes(), blue.read_bytes()
        event = dict(dispatchNs=1, samples=[dict(png=red.name, sha256=sha(before), startNs=2, returnNs=3)])
        def replace_after_hash(data):
            digest = sha(data)
            if data == before:
                red.write_bytes(after)
            return digest
        with patch('check_pdf_page_observation.sha', side_effect=replace_after_hash):
            found = observe(event, sha(bytes([255, 0, 0, 255]) * 6), self.d, [2, 3], (0, 0, 2, 3))
        self.assertEqual(found['pngSha256'], sha(before))
        self.assertEqual(red.read_bytes(), after)

    def test_rejects_stale_missing_late_or_misattributed_pixels(self):
        path = self.paths[1]
        raw = path.read_text()
        for fault in ('queue only', 'wrong page', 'prior action', 'later capture', 'hash', 'missing setup'):
            with self.subTest(fault=fault):
                r = json.loads(raw)
                e = r['events'][-1]
                if fault == 'queue only': e['samples'] = []
                elif fault == 'wrong page': e['samples'].pop()
                elif fault == 'prior action': e['samples'][0]['startNs'] = 0
                elif fault == 'later capture':
                    last = e['samples'][-1]
                    e['samples'].append(dict(last, startNs=last['returnNs']+1, returnNs=last['returnNs']+2))
                elif fault == 'hash': e['samples'][-1]['sha256'] = '0'*64
                else: r['events'].pop(1)
                path.write_text(json.dumps(r))
                msg = 'first matching frame was not used' if fault == 'later capture' else '.'
                with self.assertRaisesRegex(ValueError, msg):
                    self.check()

    def test_no_partial_or_mixed_series(self):
        self.paths.reverse()
        with self.assertRaises(ValueError): self.check()
        self.paths.reverse()
        self.paths.pop()
        with self.assertRaisesRegex(ValueError, 'incomplete'): self.check()


if __name__ == '__main__':
    unittest.main()
