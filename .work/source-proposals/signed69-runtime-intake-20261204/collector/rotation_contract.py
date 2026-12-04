"""Pure rotation-specific observation comparisons; no transport, device or file operations."""
import hashlib
import json
import re

CLOCK = 'com.android.deskclock'
COMPONENT = CLOCK + '/.worldclock.CitySelectionActivity'
WINDOW_COMPONENT = CLOCK + '/' + CLOCK + '.worldclock.CitySelectionActivity'
APP = 'app.smallthingz.alldoc'


def need(ok, message):
    if not ok:
        raise ValueError(message)


def one(text, prefix):
    rows = [line.strip()[len(prefix):].strip() for line in text.splitlines() if line.strip().startswith(prefix)]
    need(len(rows) == 1, 'Missing/ambiguous observation: ' + prefix)
    return rows[0]


def activity_state(text, expected_activity, task):
    need(re.fullmatch(r'ActivityRecord\{[0-9a-f]+ u0 ' + re.escape(COMPONENT) + rf' t{task}\}}', expected_activity),
         'Rotation witness is scoped to the admitted Clock route')
    header = '    * Hist  #0: ' + expected_activity
    need(text.splitlines().count(header) == 1, 'Missing/ambiguous caller ActivityRecord block')
    tail = text[text.index(header) + len(header):]
    block = re.split(r'(?m)^(?: {0,7}\* (?:Hist|Task)\b|Display #)', tail, maxsplit=1)[0]
    need(one(block, 'mActivityComponent=') == COMPONENT, 'Caller component differs')
    need('state=RESUMED delayedResume=false finishing=false' in block, 'Caller not resumed')
    config = one(block, 'CurrentConfiguration=')
    sequence = re.findall(r'(?<= )s\.[0-9]+(?= )', config)
    need(len(sequence) == 1, 'Configuration sequence unavailable')
    window = re.fullmatch(r'\[Window\{([0-9a-f]+) u0 ' + re.escape(WINDOW_COMPONENT) + r'\}\]', one(block, 'windows='))
    need(window, 'Caller does not own one exact Window')
    return {'configuration': re.sub(r'(?<= )s\.[0-9]+ ', '', config),
            'windowInfo': one(block, 'mLastReportedActivityWindowInfo='), 'window': window[1]}


def rotation_state(text):
    # Maintained restitution parser contract; neither rotation policy nor history is normalized.
    sections = text.split('\n  DisplayRotation\n')
    need(len(sections) == 2, 'Missing/ambiguous default rotation')
    section = re.split(r'(?m)^  \S', sections[1], maxsplit=1)[0]
    row = re.fullmatch(r'([01]) mDeferredRotationPauseCount=0', one(section, 'mRotation='))
    need(row, 'Rotation is unsupported or deferred')
    _, marker, history = section.partition('\n    RotationHistory\n')
    history, end, _ = history.partition('\n        RotationLockHistory')
    need(marker and end, 'Incomplete rotation history')
    lines = [line.strip() for line in history.splitlines() if line.strip()]
    need(len(lines) >= 3 and len(lines) % 3 == 0, 'Malformed rotation history')
    records = []
    for time, source, mode in zip(lines[::3], lines[1::3], lines[2::3]):
        need(re.fullmatch(r'\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3} ROTATION_\d+ to ROTATION_\d+', time)
             and source.startswith('source=') and mode.startswith('mode='), 'Malformed rotation event')
        records.append([time, source, mode])
    return {'rotation': int(row[1]), 'appOrientation': one(section, 'mCurrentAppOrientation='),
            'userPolicy': one(section, 'mUserRotationMode='), 'fixedPolicy': one(section, 'mFixedToUserRotation='),
            'history': records}


def accessibility_state(text, task):
    global_rows = re.findall(r'(?m)^Global Info \[ Top focused display Id = ([0-9]+)\n'
                             r' +Active Window Id = ([0-9]+)\n +Top Focused Window Id = ([0-9]+)$', text)
    need(len(global_rows) == 1 and global_rows[0][0] == '0' and global_rows[0][1] == global_rows[0][2],
         'Caller accessibility focus is ambiguous')
    window_id = int(global_rows[0][1]); need(window_id > 0, 'Invalid accessibility window ID')
    rows = [line for line in text.splitlines() if line.startswith('A11yWindow[AccessibilityWindowInfo[')
            and 'displayId=0,' in line and ('focused=true,' in line or 'active=true,' in line)]
    need(len(rows) == 1, 'Expected one active/focused application window')
    row = rows[0]
    need(f'displayId=0, id={window_id}, taskId={task}, type=TYPE_APPLICATION,' in row and
         'focused=true, active=true, pictureInPicture=false,' in row and
         'hasParent=false, isAnchored=false, hasChildren=false' in row, 'Caller accessibility owner differs')
    bounds = re.search(r' bounds=Rect\((-?\d+), (-?\d+) - (-?\d+), (-?\d+)\),', row)
    region = re.search(r' region=SkRegion\(\((-?\d+),(-?\d+),(-?\d+),(-?\d+)\)\),', row)
    need(bounds and region and bounds.groups() == region.groups(), 'Accessibility region/bounds incomplete')
    box = list(map(int, bounds.groups()))
    need(0 <= box[0] < box[2] <= 1080 and 0 <= box[1] < box[3] <= 2400, 'Caller accessibility bounds not portrait')
    return {'windowId': window_id, 'bounds': box}


def rotation_scene(read, phase, caller_binding, base_scene, single_window):
    activity, original_window, task = caller_binding
    cache = {}
    def observed(label, *argv):
        key = (label, argv)
        if key not in cache:
            cache[key] = read(label, *argv)
        return cache[key]
    inputs = observed(phase + '-input', 'shell', 'dumpsys', 'input')
    focus = inputs.split('FocusedWindows:', 1)[1].split('FocusRequests:', 1)[0]
    rows = re.findall(r"displayId=(\d+), name='([^']+)'", focus)
    need(len(rows) == 1 and rows[0][0] == '0', 'Caller input focus ambiguous')
    token = rows[0][1].split(maxsplit=1)[0]
    need(re.fullmatch(r'[0-9a-f]+', token), 'Malformed focused Window')
    # The frozen function is unchanged. Before/admission retain exact original token.
    snapshot = base_scene(observed, phase, (activity, token if phase == 'after' else original_window, task))
    single_window(inputs, activity, rows[0][1])
    activities = observed(phase + '-activities', 'shell', 'dumpsys', 'activity', 'activities')
    owner = activity_state(activities, activity, task)
    need(owner['window'] == token, 'ActivityRecord and focused input Window disagree')
    window_rows = re.findall(r'^[ \t]*\d+: name=' + re.escape(rows[0][1]) + r', [^\r\n]*$', inputs, re.M)
    need(len(window_rows) == 1, 'Missing caller input identity')
    identity = {}
    for field in ('ownerPid', 'ownerUid', 'applicationInfo.token', 'inputConfig', 'alpha', 'globalScale'):
        found = re.findall(r', ' + re.escape(field) + r'=([^,]+),', window_rows[0])
        need(len(found) == 1, 'Missing caller process/application identity')
        identity[field] = found[0]
    need(re.fullmatch(r'[1-9][0-9]*', identity['ownerPid']) and re.fullmatch(r'[1-9][0-9]*', identity['ownerUid'])
         and re.fullmatch(r'0x[0-9a-f]+', identity['applicationInfo.token']) and int(identity['applicationInfo.token'],16)>0,
         'Invalid caller process/application identity')
    for key, expected in {'DispatchEnabled:':'true','DispatchFrozen:':'false','InputFilterEnabled:':'false'}.items():
        need(one(inputs,key)==expected, 'Input dispatch state differs')
    snapshot.update(touchModes=touch_mode_per_display(inputs), callerState=owner, callerIdentity=identity, rotation=rotation_state(activities),
                    accessibility=accessibility_state(observed(phase + '-accessibility', 'shell', 'dumpsys', 'accessibility'), task))
    return snapshot


def caller_binding_json(snapshot, nonce, task):
    return json.dumps({'schema': 1, 'nonce': nonce, 'callerActivity': snapshot['activity'], 'callerTask': task,
                       'callerWindow': snapshot['window'], 'windowId': snapshot['accessibility']['windowId'],
                       'windowBounds': snapshot['accessibility']['bounds']}, separators=(',', ':'))


def restored_scene(before, after):
    for key in ('activity', 'recents', 'viewport', 'windowFrame', 'callerIdentity', 'touchModes'):
        need(before[key] == after[key], 'Caller restored scene differs: ' + key)
    for key in ('configuration', 'windowInfo'):
        need(before['callerState'][key] == after['callerState'][key], 'Caller layout/configuration differs')
    for key in ('rotation', 'appOrientation', 'userPolicy', 'fixedPolicy'):
        need(before['rotation'][key] == after['rotation'][key], 'Rotation policy or endpoint differs')
    need(before['accessibility']['bounds'] == after['accessibility']['bounds'], 'Caller accessible window bounds differ')
    return True


def round_trip(before, after, task):
    need(type(task) is int and task > 0, 'Missing exact owned fixture task')
    old, new = before['rotation']['history'], after['rotation']['history']
    need(len(new) >= 3 and old and new[:-2] and len(new[:-2]) <= len(old) and new[:-2] == old[-len(new[:-2]):],
         'Cannot isolate exactly two new owned rotation events')
    fixture = re.escape(APP) + r'/(?:\.ReaderTestActivity|' + re.escape(APP + '.ReaderTestActivity') + ')'
    for row, transition, request in zip(new[-2:], ('ROTATION_0 to ROTATION_90','ROTATION_90 to ROTATION_0'),
                                        ('LANDSCAPE','PORTRAIT')):
        time, source, mode = row
        need(time.endswith(' ' + transition) and re.fullmatch(r'source=ActivityRecord\{[0-9a-f]+ u0 ' + fixture +
             rf' t{task}\}} SCREEN_ORIENTATION_{request}', source), 'Rotation is not attributable to the owned fixture')
        need(mode.startswith('mode=USER_ROTATION_FREE user=ROTATION_0 '), 'Rotation event policy differs')
    return True


def caller_witness(report, before, after, binding_text, nonce):
    need(report['nonce'] == nonce, 'Witness nonce differs')
    witness = report['callerInteractionWitness']
    need(set(witness) == {'scope','hiddenStateQualified','status','bindingSha256','before','after'}, 'Incomplete witness schema')
    need(witness['scope'] == 'exposed-active-window-subtree-v1' and witness['hiddenStateQualified'] is False
         and witness['status'] == 'matched', 'Caller witness not complete/matched')
    need(witness['bindingSha256'] == hashlib.sha256(binding_text.encode()).hexdigest(), 'Caller binding digest differs')
    expected = {'sha256','windowId','rootBounds','nodes','editableNodes','scrollableNodes'}
    first, last = witness['before'], witness['after']
    for sample, scene in ((first,before),(last,after)):
        need(set(sample)==expected and re.fullmatch('[a-f0-9]{64}', sample['sha256']), 'Malformed caller digest')
        need(type(sample['windowId']) is int and sample['windowId'] == scene['accessibility']['windowId'], 'Root/window owner join differs')
        need(type(sample['nodes']) is int and 1 <= sample['nodes'] <= 4096 and
             all(type(sample[k]) is int and 0 <= sample[k] <= sample['nodes'] for k in ('editableNodes','scrollableNodes')),
             'Incomplete caller traversal counts')
        need(isinstance(sample['rootBounds'],str) and re.fullmatch(r'-?\d+ -?\d+ -?\d+ -?\d+',sample['rootBounds']), 'Invalid root bounds')
        l,t,r,b=map(int,sample['rootBounds'].split()); wl,wt,wr,wb=scene['accessibility']['bounds']
        need(0 <= l < r <= 1080 and 0 <= t < b <= 2400 and l<wr and r>wl and t<wb and b>wt, 'Caller root outside matched window')
    need(all(first[k] == last[k] for k in expected-{'windowId'}), 'Exposed caller interaction digest differs')
    return True


def touch_mode_per_display(text):
    starts = list(re.finditer(r"(?m)^( +)TouchModePerDisplay:[ \t]*$", text))
    need(len(starts) == 1, "Expected one TouchModePerDisplay section")
    header = starts[0]
    tail = text[header.end():].splitlines()[1:]
    modes = {}
    for line in tail:
        if not line.strip():
            continue
        if not line.startswith(header[1] + " "):
            need(line == header[1] + "Configuration:", "TouchModePerDisplay terminator missing")
            need(0 in modes, "Touch mode for display 0 is missing")
            return modes
        row = re.fullmatch(re.escape(header[1]) + r"  Display: ([0-9]+) TouchMode: ([01])[ \t]*", line)
        need(row is not None, "Unrecognized TouchModePerDisplay row")
        display_id, mode = map(int, row.groups())
        need(display_id not in modes, "Duplicate display in TouchModePerDisplay")
        modes[display_id] = mode
    raise RuntimeError("TouchModePerDisplay section is incomplete")
