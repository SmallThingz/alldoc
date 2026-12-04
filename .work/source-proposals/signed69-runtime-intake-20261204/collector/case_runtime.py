"""Finite signed69 grammar/evidence helpers. No transport or file operations at import."""
import hashlib
import re
from recipes import verify_png, MAX_CAPTURE_PIXELS, MAX_PNG_BYTES, PNG_SIGNATURE, strict_json

APP = 'app.smallthingz.alldoc'
TESTS = APP + '.test'
RETRY = APP + '.ui.MountedReaderRetryTest#malformedPdfRetryRecoversTheSameUriInTheMountedReader'
GUTTER = APP + '.ui.NativeReaderTextViewTest#horizontalGutterRetainsForegroundGrainAcrossDocumentPaperInWindow'
PDF_RTL = APP + '.pdf.PdfDocumentTest#hebrewStopKeepsNativePayloadAndRecordsRawDirection'
RETRY_FIXTURE_SHA = '15f4faf3ae859672ad85d598d9a745a9ff8e06f123cd412f4305d8be172e9c95'
GUTTER_SOURCE = '```text\nGutterWitness ' + 'gy_descenders_' * 16 + '\n```'


def need(ok, message):
    if not ok:
        raise ValueError(message)


def sha(value):
    return hashlib.sha256(value).hexdigest()


def is_hash(value):
    return isinstance(value, str) and re.fullmatch(r'[0-9a-f]{64}', value) is not None


def parse_typed_junit(text, selector, route, nonce):
    """Same ordered singleton, with only this exact case's declared diagnostic fields."""
    test_class, method = selector.split('#')
    expected = dict(class_=test_class, test=method, numtests='1', current='1', id='AndroidJUnitRunner')
    expected['class'] = expected.pop('class_')
    bundle, extras, diagnostics = {}, {}, []
    codes = ('1', '0')
    result_lines = (r'INSTRUMENTATION_RESULT: stream=', r'Time: [0-9]+(?:[.,][0-9]+)?',
                    r'OK \(1 test\)', r'INSTRUMENTATION_CODE: -1')
    step = result_step = 0
    header = False
    diagnostic_pending = None
    try:
        for line in text.replace('\r\n', '\n').split('\n'):
            if header:
                need(line == test_class + ':', 'Wrong singleton class header')
                header = False
                continue
            if not line.strip():
                continue
            if diagnostic_pending is not None:
                need(line == 'INSTRUMENTATION_STATUS_CODE: 2', 'PDF diagnostic must be its own status2 bundle')
                diagnostics.append(diagnostic_pending)
                diagnostic_pending = None
                continue
            if route == 'pdf_rtl_diagnostic' and step == 1 and not bundle and line.startswith('INSTRUMENTATION_STATUS: stream=[pdf-hebrew-stop] '):
                need(selector == PDF_RTL and not diagnostics, 'Unexpected or duplicate PDF diagnostic')
                value = line.removeprefix('INSTRUMENTATION_STATUS: stream=')
                point = r'(?:null|Point\(-?[0-9]+, -?[0-9]+\))'
                pattern = r'\[pdf-hebrew-stop\] rawStart=(true|false)/(-?[0-9]+)/(' + point + r') rawStop=(true|false)/(-?[0-9]+)/(' + point + r') semanticStart=true semanticStop=true'
                match = re.fullmatch(pattern, value)
                need(match is not None, 'Unexpected PDF Hebrew diagnostic grammar')
                diagnostic_pending = dict(key='stream', statusCode=2, raw=value,
                    rawStartRtl=match[1], rawStartIndex=int(match[2]), rawStopRtl=match[4], rawStopIndex=int(match[5]))
                continue
            if step == len(codes):
                if line.startswith('INSTRUMENTATION_RESULT: ') and line != 'INSTRUMENTATION_RESULT: stream=':
                    need(route == 'mounted_retry' and selector == RETRY and result_step < len(result_lines), 'Undeclared result diagnostic')
                    field = re.fullmatch(r'INSTRUMENTATION_RESULT: ([^=]+)=(.*)', line)
                    need(field is not None and field[1] == 'alldoc.retry.receipt' and field[1] not in extras,
                         'Unexpected or duplicate Retry result key')
                    need(field[2] == 'cache/reader-retry-' + nonce + '/receipt.json', 'Retry result path/nonce differs')
                    extras[field[1]] = field[2]
                    continue
                need(result_step < len(result_lines) and re.fullmatch(result_lines[result_step], line) is not None,
                     'Unexpected terminal singleton grammar')
                result_step += 1
            elif line.startswith('INSTRUMENTATION_STATUS:'):
                field = re.fullmatch(r'INSTRUMENTATION_STATUS: ([^=]+)=(.*)', line)
                need(field is not None and field[1] not in bundle and field[1] in (*expected, 'stream'), 'Unexpected singleton status key')
                bundle[field[1]] = field[2]
                if step == 0 and field[1] == 'stream':
                    header = True
            elif line.startswith('INSTRUMENTATION_STATUS_CODE:'):
                need(line == 'INSTRUMENTATION_STATUS_CODE: ' + codes[step]
                     and bundle == {**expected, 'stream': '' if step == 0 else '.'}, 'Unexpected singleton status/code')
                bundle = {}
                step += 1
            else:
                raise ValueError('Undeclared stdout line')
        need(not bundle and not header and diagnostic_pending is None and step == 2 and result_step == 4,
             'Incomplete singleton run')
        need((route != 'pdf_rtl_diagnostic' or len(diagnostics) == 1)
             and (route != 'mounted_retry' or set(extras) == {'alldoc.retry.receipt'}), 'Required typed diagnostic absent')
        return dict(passed=True, resultFields=extras, diagnostics=diagnostics, errors=[])
    except (ValueError, KeyError, TypeError, IndexError) as error:
        return dict(passed=False, resultFields=extras, diagnostics=diagnostics, errors=[str(error)])


def rectangle(value):
    need(isinstance(value, str) and re.fullmatch(r'-?[0-9]+ -?[0-9]+ -?[0-9]+ -?[0-9]+', value), 'Exact flattened rectangle required')
    rect = tuple(map(int, value.split()))
    need(rect[0] < rect[2] and rect[1] < rect[3], 'Empty rectangle')
    return rect


def inside(outer, inner):
    return outer[0] <= inner[0] < inner[2] <= outer[2] and outer[1] <= inner[1] < inner[3] <= outer[3]


def retry_report(report, nonce):
    need(type(report.get('schema')) is int and report['schema'] == 1 and report.get('selector') == RETRY
         and report.get('nonce') == nonce and report.get('captureStatus') == 'captured', 'Exact Retry captured receipt required')
    need(not any(key.startswith('failure') for key in report), 'Retry failure retained, never PASS')
    need(report.get('fixtureSha256') == RETRY_FIXTURE_SHA, 'Authored fixture hash differs')
    for key in ('fixtureBytesPreserved', 'visibleErrorAndAccessibleRetry', 'malformedBytesPreservedUntilRepair', 'retryAccessibilityClickAccepted'):
        need(report.get(key) is True, 'Retry source assertion absent: ' + key)
    rows = report['captures']
    need(isinstance(rows, list) and len(rows) == 2, 'Exactly two Retry captures required')
    expected = [('terminal-error','reader-error-dialog'), ('recovered-page','reader-activity')]
    for row, (phase, role) in zip(rows, expected):
        need(row['phase'] == phase and row['png'] == phase + '.png' and row['windowRole'] == role
             and row['method'] == 'frame-commit/pixel-copy' and type(row['orientation']) is int and row['orientation'] == 1,
             'Retry ordered phase/name/window/method/portrait differs')
        need(type(row['documentEpoch']) is int and row['documentEpoch'] >= 0
             and type(row['width']) is int and type(row['height']) is int
             and row['width'] > 0 and row['height'] > 0 and row['width'] * row['height'] <= MAX_CAPTURE_PIXELS
             and type(row['bytes']) is int and 0 < row['bytes'] <= MAX_PNG_BYTES and is_hash(row['sha256']),
             'Retry capture declaration malformed')
    need(rows[1]['documentEpoch'] > rows[0]['documentEpoch'], 'Recovered document epoch did not advance')
    return {row['png']: dict(dimensions=(row['width'],row['height']), bytes=row['bytes'], sha256=row['sha256']) for row in rows}


def gutter_report(report, nonce, packages):
    need(type(report.get('schema')) is int and report['schema'] == 1 and report.get('nonce') == nonce
         and report.get('status') == 'passed' and 'error' not in report, 'Exact native gutter success report required')
    need(report['appTheme'] == 'LIGHT' and report['appPaper'] is False and report['appTint'] is False
         and report['documentMode'] == 'ADAPTIVE_LIGHT' and report['documentTint'] is False
         and report['roughness'] == 100 and report['thumbInk'] == 0xff202020 - (1 << 32)
         and report['appForegroundHasGrain'] is True and report['sourceSha256'] == sha(GUTTER_SOURCE.encode()),
         'Gutter ink/source/app/document appearance differs')
    need(is_hash(packages[APP][1]) and is_hash(packages[TESTS][1])
         and report['targetApkSha256'] == packages[APP][1] and report['testApkSha256'] == packages[TESTS][1],
         'Gutter actual installed target/test pair differs')
    rows = report['phases']
    need(isinstance(rows,list) and len(rows) == 3 and [row['phase'] for row in rows] == ['paper-off','paper-on','paper-off-again']
         and all(type(row['paper']) is bool for row in rows) and [row['paper'] for row in rows] == [False,True,False], 'Exact paper off/on/off sequence required')
    first = rows[0]
    result = {}
    for row in rows:
        phase = row['phase']
        need(row['status'] == 'passed' and row['png'] == phase + '.png' and is_hash(row['pngSha256']), 'Gutter phase or PNG declaration failed')
        need(type(row['scrollX']) is int and row['scrollX'] > 0 and type(row['contentWidth']) is int
             and row['contentWidth'] > row['scrollX'] and type(row['thumbRedSpan']) is int and 3 <= row['thumbRedSpan'] <= 255,
             'Gutter nonzero pan/content/grain declaration missing')
        for field in ('scrollX','contentWidth','gutter','paneInWindow','paperSample','thumbInterior','uncoveredGutterSample'):
            need(row[field] == first[field], 'Gutter placement changed across paper states: ' + field)
        pane, gutter, paper = (rectangle(row[key]) for key in ('paneInWindow','gutter','paperSample'))
        width, height = pane[2]-pane[0], pane[3]-pane[1]
        need(0 < width*height <= MAX_CAPTURE_PIXELS and inside((0,0,width,height),gutter)
             and inside((0,0,width,height),paper), 'Gutter/paper capture geometry malformed')
        bounds, interior, exposed = (rectangle(row[key]) for key in ('thumbInkBounds','thumbInterior','uncoveredGutterSample'))
        need(inside(gutter,bounds) and inside(bounds,interior) and interior[2]-interior[0] >= 8
             and interior[3]-interior[1] == 1 and inside(gutter,exposed)
             and exposed[0] >= bounds[2]+4 and exposed[2]-exposed[0] == 16
             and exposed[3]-exposed[1] == 1, 'Gutter native thumb/exposed sampling geometry differs')
        initial_bounds = rectangle(first['thumbInkBounds'])
        need(abs(bounds[0]-initial_bounds[0]) <= 1 and abs(bounds[2]-initial_bounds[2]) <= 1
             and bounds[1] == initial_bounds[1] and bounds[3] == initial_bounds[3], 'Thumb moved across document paper')
        need(type(row['paperLevels']) is int and (4 <= row['paperLevels'] <= 256 if row['paper'] else 1 <= row['paperLevels'] <= 3),
             'Native document paper readiness fields differ')
        result[row['png']] = dict(dimensions=(width,height), bytes=None, sha256=row['pngSha256'])
    return result


def collect_evidence(command, selector, route, nonce, packages):
    need(re.fullmatch(r'[0-9a-f]{32}', nonce) is not None, 'Fresh nonce required')
    retry = route == 'mounted_retry'
    need((retry and selector == RETRY) or (route == 'native_gutter' and selector == GUTTER), 'Exact typed case only')
    directory = 'cache/' + ('reader-retry-' if retry else 'reader-gutter-') + nonce
    report_name = 'receipt.json' if retry else 'report.json'
    pngs = ['terminal-error.png','recovered-page.png'] if retry else ['paper-off.png','paper-on.png','paper-off-again.png']
    result = dict(reportPass=False, artifactsVerified=False, artifacts={}, errors=[], sourceBoundSelector=selector)
    declarations = {}
    for filename in [report_name] + pngs:
        path = directory + '/' + filename
        item = result['artifacts'][filename] = dict(devicePath=path, verified=False)
        try:
            code, raw, err = command('evidence-'+filename, 'exec-out','run-as',APP,'cat',path,output_name=filename)
            need(code == 0 and not err and raw, 'Typed artifact unreadable')
            need(len(raw) <= (1048576 if filename == report_name else MAX_PNG_BYTES), 'Typed artifact exceeds finite bound')
            digest = sha(raw)
            item.update(path=filename,bytes=len(raw),sha256=digest)
            code, actual, err = command('evidence-hash-'+filename,'exec-out','run-as',APP,'sha256sum',path)
            need(code == 0 and not err and actual.split() == [digest.encode(),path.encode()], 'Remote artifact hash differs')
            if filename == report_name:
                report = strict_json(raw)
                declarations = retry_report(report,nonce) if retry else gutter_report(report,nonce,packages)
                result['reportPass'] = True
            else:
                row = declarations[filename]
                need(len(raw) >= 8 and raw[:8] == PNG_SIGNATURE and digest == row['sha256'], 'PNG raw header or native SHA differs')
                need(row['bytes'] is None or len(raw) == row['bytes'], 'PNG native byte count differs')
                verify_png(raw,row['dimensions'])  # Existing maintained parser, no new decoder.
            item['verified'] = True
        except Exception as error:
            item['reason'] = str(error)
            result['errors'].append(filename+': '+str(error))
    result['artifactsVerified'] = all(row['verified'] for row in result['artifacts'].values())
    if not retry and not result['reportPass']:
        # Native publication retains this exact partial report on failure; it is never PASS evidence.
        filename = 'report.json.part'
        path = directory + '/' + filename
        item = dict(devicePath=path, failureOnly=True, retained=False)
        result['failureArtifacts'] = {filename:item}
        try:
            code, raw, err = command('failure-evidence-'+filename, 'exec-out','run-as',APP,'cat',path,output_name=filename)
            need(code == 0 and not err and 0 < len(raw) <= 1048576, 'Partial native report absent/unreadable/oversized')
            digest = sha(raw)
            item.update(path=filename,bytes=len(raw),sha256=digest)
            code, actual, err = command('failure-evidence-hash-'+filename,'exec-out','run-as',APP,'sha256sum',path)
            need(code == 0 and not err and actual.split() == [digest.encode(),path.encode()], 'Partial report remote hash differs')
            item['retained'] = True
        except Exception as error:
            item['reason'] = str(error)
    return result
