"""Bounded .class data reader. Never loads APP classes or invokes JVM/native code."""
import hashlib
import struct
from pathlib import Path


class Reader:
    def __init__(self, data):
        self.data, self.at = data, 0

    def take(self, n):
        if n < 0 or self.at + n > len(self.data):
            raise ValueError('Truncated class data')
        value = self.data[self.at:self.at + n]
        self.at += n
        return value

    def u1(self): return self.take(1)[0]
    def u2(self): return struct.unpack('>H', self.take(2))[0]
    def u4(self): return struct.unpack('>I', self.take(4))[0]


def parse(path):
    data = Path(path).read_bytes()
    if len(data) > 8 * 1024 * 1024:
        raise ValueError('Unexpected class size')
    r = Reader(data)
    if r.u4() != 0xCAFEBABE:
        raise ValueError('Not a class file')
    minor, major = r.u2(), r.u2()
    pool = [None] * r.u2()
    i = 1
    while i < len(pool):
        tag = r.u1()
        if tag == 1: pool[i] = (tag, r.take(r.u2()).decode('utf-8', errors='replace'))
        elif tag in (3, 4): pool[i] = (tag, r.take(4))
        elif tag in (5, 6): pool[i] = (tag, r.take(8)); i += 1
        elif tag in (7, 8, 16, 19, 20): pool[i] = (tag, r.u2())
        elif tag in (9, 10, 11, 12, 17, 18): pool[i] = (tag, r.u2(), r.u2())
        elif tag == 15: pool[i] = (tag, r.u1(), r.u2())
        else: raise ValueError('Unknown constant-pool tag')
        i += 1
    def utf(index):
        if pool[index][0] != 1: raise ValueError('Expected UTF constant')
        return pool[index][1]
    def owner(index): return utf(pool[index][1])
    access, this, parent = r.u2(), r.u2(), r.u2()
    interfaces = [owner(r.u2()) for _ in range(r.u2())]
    def element(a, depth=0):
        if depth > 32: raise ValueError('Annotation nesting exceeds bound')
        tag = chr(a.u1())
        if tag in 'BCDFIJSZsc': a.u2()
        elif tag == 'e': a.u2(); a.u2()
        elif tag == '@': annotation(a, depth + 1)
        elif tag == '[':
            for _ in range(a.u2()): element(a, depth + 1)
        else: raise ValueError('Unknown annotation value')
    def annotation(a, depth=0):
        name = utf(a.u2())
        for _ in range(a.u2()): a.u2(); element(a, depth + 1)
        return name
    def attributes():
        annotations = []
        for _ in range(r.u2()):
            name, body = utf(r.u2()), r.take(r.u4())
            if name == 'RuntimeVisibleAnnotations':
                a = Reader(body)
                annotations += [annotation(a) for _ in range(a.u2())]
                if a.at != len(body): raise ValueError('Annotation trailing data')
        return annotations
    def members():
        values = []
        for _ in range(r.u2()):
            flags, name, descriptor = r.u2(), utf(r.u2()), utf(r.u2())
            values.append(dict(name=name, descriptor=descriptor, access=flags, annotations=attributes()))
        return values
    fields, methods = members(), members()
    attributes()
    if r.at != len(data): raise ValueError('Class trailing data')
    references = []
    for value in pool:
        if value and value[0] in (9, 10, 11):
            nt = pool[value[2]]
            references.append(dict(kind=value[0], owner=owner(value[1]), name=utf(nt[1]), descriptor=utf(nt[2])))
    return dict(path=str(path), bytes=len(data), sha256=hashlib.sha256(data).hexdigest(),
                name=owner(this), parent=owner(parent) if parent else None, access=access,
                major=major, minor=minor, interfaces=interfaces, fields=fields, methods=methods, references=references)


def inventory(directory):
    directory = Path(directory)
    paths = sorted(directory.rglob('*.class'))
    if not paths or len(paths) > 50000: raise ValueError('Missing/excessive class output')
    rows = [parse(p) for p in paths]
    if len({r['name'] for r in rows}) != len(rows): raise ValueError('Duplicate class owner')
    return {r['name']: r for r in rows}


def resolve(classes, owner, name, descriptor, field=False, seen=None):
    seen = set() if seen is None else seen
    if owner in seen or owner not in classes: return None
    seen.add(owner)
    row = classes[owner]
    for member in row['fields' if field else 'methods']:
        if (member['name'], member['descriptor']) == (name, descriptor): return owner, member
    for parent in [row['parent']] + row['interfaces']:
        found = resolve(classes, parent, name, descriptor, field, seen)
        if found: return found
    return None


def verify_pair(candidate_dir, control_dir, tests_dir, expected_methods):
    candidate, control, tests = inventory(candidate_dir), inventory(control_dir), inventory(tests_dir)
    page = 'app/smallthingz/alldoc/ui/NativeReaderPages'
    timer = 'app/smallthingz/alldoc/ui/NativeReaderDetailTimer'
    prefix = '(Landroid/content/Context;Lapp/smallthingz/alldoc/ui/NativeReaderPagesCallbacks;'
    constructors = [prefix + ')V', prefix + 'Lapp/smallthingz/alldoc/ui/NativeReaderDetailTimer;)V']
    for classes in [candidate, control]:
        for desc in constructors:
            found = resolve(classes, page, '<init>', desc)
            if not found or not found[1]['access'] & 1: raise ValueError('Required public Pages constructor absent')
        if timer not in classes or not classes[timer]['access'] & 0x200: raise ValueError('Timer interface absent')
        for name, desc in [('post','(Ljava/lang/Runnable;J)Z'),('remove','(Ljava/lang/Runnable;)V')]:
            found = resolve(classes, timer, name, desc)
            if not found or not found[1]['access'] & 1: raise ValueError('Timer interface method absent')
    test = tests['app/smallthingz/alldoc/ui/NativeReaderDetailTimerTest']
    actual = [m for m in test['methods'] if 'Lorg/junit/Test;' in m['annotations']]
    if sorted(m['name'] for m in actual) != sorted(expected_methods): raise ValueError('JUnit selectors differ')
    if any(m['descriptor'] != '()V' or not m['access'] & 1 or m['access'] & 8 for m in actual):
        raise ValueError('JUnit method must be public nonstatic ()V')
    linked, external = [], []
    for row in tests.values():
        for ref in row['references']:
            owner = ref['owner']
            if not owner.startswith('app/smallthingz/alldoc/') or owner in tests: continue
            if owner not in candidate or owner not in control: raise ValueError('APP class missing in one arm: ' + owner)
            a = resolve(candidate, owner, ref['name'], ref['descriptor'], ref['kind'] == 9)
            b = resolve(control, owner, ref['name'], ref['descriptor'], ref['kind'] == 9)
            if bool(a) != bool(b): raise ValueError('APP member differs between arms: ' + str(ref))
            if a:
                if a[1]['access'] != b[1]['access']: raise ValueError('APP member access differs')
                linked.append(ref)
            else:
                if candidate[owner]['parent'] != control[owner]['parent']:
                    raise ValueError('External inherited owner differs')
                external.append(ref)
    return dict(status='CLASS_DATA_ABI_MATCH_NOT_RUNTIME', constructors=constructors,
                junitMethods=actual, checkedAppReferences=linked, inheritedExternalReferences=external,
                classCounts=dict(candidate=len(candidate), control=len(control), tests=len(tests)))
