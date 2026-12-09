"""Verify dynamically accessed DocumentActivity members in release DEX; does not run Android."""
import argparse
import re
import subprocess
from pathlib import Path

RECEIVER = 'Lio/smallthingz/nativeui/DocumentActivity'
# JNI symbols are descriptor-sensitive, including the Source.uri instance field.
MEMBERS = {
    ';': {
        'visit': '(J)J', 'offer': '(JJIZLjava/lang/Object;)V', 'retire': '(J)V',
        'lifecycle': '(JZ)V', 'managedDecision': '(JLjava/lang/Object;Z)V',
        'installResumed': '(J)Z', 'forget': '(J)V',
        'newManagedChild': '(Ljava/lang/Object;)Ljava/lang/Object;',
    },
    '$ManagedChild;': {'attachOwned': '()Z', 'current': '()Z', 'removeOwned': '()V',
                       'newReply': '()Ljava/lang/Object;'},
    '$Source;': {'open': '()I', 'uri': 'Landroid/net/Uri;'},
    '$DecisionReply;': {'complete': '(Z)V'},
}
NATIVES = {'visit', 'offer', 'retire', 'lifecycle', 'managedDecision'}


# Selected native-ui loads one of these by name when the first Reader claims Back.
BACK_COMMIT = 'Lio/smallthingz/nativeui/RustBackCommit;'
BACK_ANIMATION = 'Lio/smallthingz/nativeui/RustBackAnimation;'
BACK_INTERFACES = {
    BACK_COMMIT: 'Landroid/window/OnBackInvokedCallback;',
    BACK_ANIMATION: 'Landroid/window/OnBackAnimationCallback;',
}

APP = 'Lapp/smallthingz/alldoc/'
WINDOW = APP + 'ui/DocumentEditWindow'
STATIC, NATIVE = 0x8, 0x100
LOOKUP = re.compile(r'env\.get_(?:method|field)_id\(\s*&?(\w+),\s*jni_str!\("([^"]+)"\),\s*jni_sig!\("([^"]+)"\)\s*\)')


def editor_lookups():
    """Read literal descriptors from the original Rust binders, not an R8 mapping."""
    root = Path(__file__).resolve().parents[2] / 'src/managed_editor'
    window = WINDOW + ';'
    classes = {'mount': {'window': window, 'mount': WINDOW + '$Mount;', 'ticket': WINDOW + '$Mount$LeaveTicket;'},
               'window': {'class': window, 'watch': WINDOW + '$DraftWatch;'},
               'library_page': {'window': window, 'class': APP + 'ui/LibraryPageRead;', 'input': APP + 'ui/IndexedLibraryInput;'},
               'library_search': {'window': window, 'class': APP + 'ui/WindowLibrarySearch;'},
               'library_filters': {'window': window, 'class': APP + 'ui/LibraryFilterBinding;'},
               'drafts': {'window': window, 'prepared': WINDOW + '$PreparedDrafts;'}}
    for prefix in ('Draft', 'Leave', 'Back'):
        classes[prefix.lower() + '_callbacks'] = {'class': APP + 'ui/Document' + prefix + 'Callbacks;'}
    classes['leave_callbacks']['reply'] = RECEIVER + '$DecisionReply;'
    cancel = APP + 'core/NativeFuzzy$Cancellation;'
    required = {
        (APP + 'core/DescriptorFlags;', 'fcntlNative', '(III)I'): STATIC | NATIVE,
        (APP + 'core/NativeFuzzy;', 'matchesNative', '([BLjava/lang/String;' + cancel + ')[B'): STATIC | NATIVE,
        (cancel, 'isCancelled', '()Z'): 0,
    }
    for filename, owners in classes.items():
        code = (root / (filename + '.rs')).read_text()
        hits = LOOKUP.findall(code)
        if (len(hits) != code.count('env.get_method_id(') + code.count('env.get_field_id(')
                or {o for o, _, _ in hits} != owners.keys()):
            raise ValueError(f'unrecognized {filename} JNI lookup; review caller and verifier together')
        for owner, name, desc in hits:
            required[owners[owner], name, desc] = 0
        registered = re.findall(r'NativeMethod::from_raw_parts\(jni_str!\("([^"]+)"\),\s*jni_str!\("([^"]+)"\)', code)
        if len(registered) != code.count('NativeMethod::from_raw_parts('):
            raise ValueError('unrecognized native registration: ' + filename)
        for name, desc in registered:
            key = owners['class'], name, desc
            if key not in required:
                raise ValueError(f'registered but not bound: {key}')
            required[key] = NATIVE
        if filename == 'window':
            static = re.findall(r'env\.call_static_method\(&class, jni_str!\("([^"]+)"\),\s*jni_sig!\("([^"]+)"\)', code)
            if len(static) != 1 or static[0][0] != 'bindInCreate':
                raise ValueError('unrecognized static factory in ' + filename)
            required[window, *static[0]] = STATIC
    return required


PDF_READER = 'Lorg/smallthingz/ui/alldoc/PdfReader;'
PDF_PAGE = 'Landroid/graphics/pdf/PdfRenderer$Page;'


def verify(files, dexdump, editor=False, *, reader_back=False, pdf=False, pdf_page=False, pdf_owned=False):
    needed = {(RECEIVER + c, n, d): NATIVE if c == ';' and n in NATIVES else 0
              for c, members in MEMBERS.items() for n, d in members.items()}
    if editor:
        needed.update(editor_lookups())
    if pdf or pdf_page or pdf_owned:
        needed.update({
            (PDF_READER, 'open', '(I[I)' + PDF_READER): STATIC,
            (PDF_READER, 'pageCount', '()I'): 0,
            (PDF_READER, 'openPage', '(I)' + PDF_PAGE): 0,
            (PDF_READER, 'closePage', '()V'): 0,
            (PDF_READER, 'close', '()V'): 0,
        })
    if pdf_page or pdf_owned:
        needed[PDF_READER, 'draw', '(' + PDF_PAGE + 'IIFFFF)Landroid/graphics/Bitmap;'] = 0
    if pdf_owned:
        holder = APP + 'engine/ManagedPdfInput;'
        needed.update({
            (PDF_READER, 'createOwned', '()' + PDF_READER): STATIC,
            (PDF_READER, 'openOwned', '(I)I'): 0,
            (holder, 'newEmpty', '(Landroid/content/Context;)' + holder): STATIC,
            (holder, 'appearance', '(J)[I'): 0, (holder, 'admit', '(IJ)V'): 0,
            (holder, 'openOriginal', '(J)I'): 0, (holder, 'preparePage', '(IIIIIJ)I'): 0,
            (holder, 'finishCall', '()V'): 0, (holder, 'close', '()V'): 0,
            (APP + 'engine/ManagedPdfInputKt;', 'pdfCallCurrent', '(J)Z'): STATIC | NATIVE,
        })
    interfaces = set()
    if reader_back:
        for owner in BACK_INTERFACES:
            needed[owner, '<init>', '(J)V'] = 0
            needed[owner, 'token', 'J'] = 0
            needed[owner, 'onBackInvoked', '()V'] = NATIVE
        for name in ('onBackStarted', 'onBackProgressed'):
            needed[BACK_ANIMATION, name, '(Landroid/window/BackEvent;)V'] = NATIVE
        needed[BACK_ANIMATION, 'onBackCancelled', '()V'] = NATIVE
    owners = {c for c, _, _ in needed}
    seen_classes, found = set(), set()
    for file in files:
        owner = name = desc = None
        with subprocess.Popen([dexdump, str(file)], stdout=subprocess.PIPE, text=True,
                              errors='replace') as process:
            # Stream the SDK's disassembler: unrelated DEX bodies never accumulate.
            for line in process.stdout:
                if match := re.match(r"  Class descriptor\s+: '([^']+)'", line):
                    owner = match[1] if match[1] in owners else None
                    if owner and owner in seen_classes:
                        raise ValueError('duplicate JNI class: ' + owner)
                    if owner:
                        seen_classes.add(owner)
                    name = desc = None
                elif owner in BACK_INTERFACES and (match := re.fullmatch(r"    #\d+\s+: '([^']+)'", line.rstrip())):
                    if match[1] == BACK_INTERFACES[owner]:
                        interfaces.add(owner)
                elif owner and (match := re.match(r"      name\s+: '([^']+)'", line)):
                    name, desc = match[1], None
                elif owner and (match := re.match(r"      type\s+: '([^']+)'", line)):
                    desc = match[1]
                elif (owner, name, desc) in needed and (match := re.match(r'      access\s+: (0x\w+)', line)):
                    flags = int(match[1], 16)
                    key = owner, name, desc
                    if flags & (STATIC | NATIVE) != needed[key]:
                        raise ValueError(f'wrong static/native flags: {owner} {name}{desc}')
                    found.add(key)
            if process.wait():
                raise ValueError('dexdump failed: ' + str(file))
    if found != needed.keys():
        raise ValueError('missing JNI ABI: ' + ', '.join(c + '->' + n + d for c, n, d in sorted(needed.keys() - found)))
    if reader_back and interfaces != BACK_INTERFACES.keys():
        raise ValueError('missing Android Back interface on: ' + ', '.join(sorted(BACK_INTERFACES.keys() - interfaces)))
    return len(found)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('dex', nargs='+', help='all program DEX files from the same shrinker output')
    parser.add_argument('--dexdump', default='dexdump')
    parser.add_argument('--editor', action='store_true', help='include editor creation, observation, mount, leave, Back and descriptor JNI lookups')
    parser.add_argument('--reader-back', action='store_true', help='include API 33 and 34+ native Reader Back callbacks')
    parser.add_argument('--pdf', choices=('metadata', 'page', 'owned'), help='check SDK reader JNI and, for owned mode, the app input lifecycle')
    args = parser.parse_args()
    try:
        count = verify(args.dex, args.dexdump, args.editor, reader_back=args.reader_back,
                       pdf=bool(args.pdf), pdf_page=args.pdf == 'page', pdf_owned=args.pdf == 'owned')
        print(f'{count} JNI members resolved (DEX only).')
    except (OSError, ValueError) as error:
        parser.exit(1, f'receiver ABI check failed: {error}\n')
