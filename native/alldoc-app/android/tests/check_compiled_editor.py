"""Check the managed Markdown editor in a linked migration resource table, not device pixels."""
import argparse
import re
import subprocess
from pathlib import Path

from check_compiled_theme import ANDROID, decode_resources, effective, expect, xml_tree

BASE = 'style/AllDocMarkdownHistoryTheme'
EDIT = 'style/AllDocMarkdownHistoryEditText'
CARET = 'style/AllDocMarkdownHistoryCaretTheme'
OVERLAY = 'style/AllDocMarkdownHistoryCaretEditText'
MARKER = 'drawable/native_editable_cursor'
LIGHT = 'color/native_default_light_'
PAINT = {LIGHT + 'page': '#fff6f6f6', LIGHT + 'foreground': '#fffcfcfc', LIGHT + 'popup': '#ffffffff'}
BACKGROUND = LIGHT + 'background'


def check(dump):
    ids, table = decode_resources(dump('resources'), {BASE, EDIT, CARET, OVERLAY, MARKER, BACKGROUND, *PAINT})

    def variant(name, api, night):
        return effective(table[name], api, night)

    def reference(value, name):
        return value in ('@' + name, '@' + ids[name])

    for api in range(28, 38):
        for night in (False, True):
            mode = f'API {api} {"night" if night else "day"}'
            # These are shared *light* tokens, not a prediction of runtime dark paint.
            for name, color in PAINT.items():
                expect(variant(name, api, night), color, mode + ' ' + name)
            expect(reference(variant(BACKGROUND, api, night), LIGHT + 'page'), True, mode + ' Reader backdrop')
            variant(MARKER, api, night)  # A v31-only cursor would be absent on API 28.
            base_parent, base = variant(BASE, api, night)
            caret_parent, caret = variant(CARET, api, night)
            edit_parent, edit = variant(EDIT, api, night)
            overlay_parent, overlay = variant(OVERLAY, api, night)
            expect(base_parent, None, mode + ' history theme parent')
            expect(caret_parent, BASE, mode + ' caret theme parent')
            expect(overlay_parent, EDIT, mode + ' caret edit parent')
            expect(edit_parent, '0x01030269' if night else '0x010302aa', mode + ' platform EditText')
            expect(reference(base.get('0x0101006e'), EDIT), True, mode + ' ordinary editTextStyle')
            expect(reference(caret.get('0x0101006e'), OVERLAY), True, mode + ' caret editTextStyle')
            expect(edit.get('0x010104df'), 'false', mode + ' ordinary allowUndo')
            expect((edit | overlay).get('0x010104df'), 'false', mode + ' caret allowUndo')
            expect('0x01010362' in edit, False, mode + ' ordinary cursor must come from platform')
            expect(reference(overlay.get('0x01010362'), MARKER), True, mode + ' cursor marker')

    # A same-name drawable with different contents links but breaks the API-28 marker.
    for config, member in table[MARKER].items():
        match = re.fullmatch(r'\(file\) (\S+) type=XML', member)
        if not match:
            raise ValueError(f'cursor marker ({config}) is not drawable XML')
        shape = xml_tree(dump('xmltree', '--file', match[1]))
        expect((shape.tag, shape.attrib), ('shape', {ANDROID + 'shape': '0'}), 'cursor shape')
        expect([child.tag for child in shape], ['size', 'solid'], 'cursor layers')
        expect(shape[0].attrib, {ANDROID + 'width': '2.000000dp', ANDROID + 'height': '1.000000dp'}, 'cursor size')
        expect(shape[1].attrib, {ANDROID + 'color': '@0x0106000d'}, 'transparent marker')
    return ids


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('package')
    parser.add_argument('--aapt2', default='aapt2')
    parser.add_argument('--r-jar', help='also resolve editor and Reader fields in the linked non-transitive R jar')
    parser.add_argument('--java', default='java', help='JDK source launcher for --r-jar')
    args = parser.parse_args()
    try:
        ids = check(lambda kind, *options: subprocess.check_output(
            [args.aapt2, 'dump', kind, args.package, *options], text=True))
        if args.r_jar:
            fields = [('app.smallthingz.alldoc', name) for name in (BASE, CARET)]
            fields += [('smallthingz.ui', name) for name in (MARKER, BACKGROUND, LIGHT + 'foreground', LIGHT + 'popup')]
            subprocess.run([args.java, str(Path(__file__).with_name('EditorResourceIds.java')), args.r_jar,
                            *(f"{pkg}.R${name.replace('/', '.')}={ids[name]}" for pkg, name in fields)], check=True)
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        parser.exit(1, f'compiled editor check failed: {error}\n')
    print('Verified linked editor styles, caret and shared Reader light tokens (not Android rendering).')
