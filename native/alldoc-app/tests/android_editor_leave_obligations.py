#!/usr/bin/env python3
"""Check emitted app refusal gates, not Android lifecycle/IME or leave acceptance."""
import argparse
import itertools
import re
import subprocess

MOUNT = 'app.smallthingz.alldoc.ui.DocumentEditWindow$Mount'
ROUTE = 'app.smallthingz.alldoc.ui.NativeReaderEditRoute'


def code(text, method):
    lines = text.splitlines()
    start = next(i for i, line in enumerate(lines) if re.search(r'\b' + re.escape(method) + r'(?:\$[\w$]+)?\(', line))
    result = []
    for line in lines[start + 1:]:
        if re.match(r'  (?:public|private|protected)', line) or 'Exception table:' in line:
            break
        match = re.match(r'\s*(\d+):\s+(\w+)\s*(.*)', line)
        if match:
            result.append((int(match[1]), match[2], match[3]))
    assert result, method
    return result


def refusal(items, branch, true=True, null=True):
    i = branch
    offset, op, arg = items[i]
    assert op in ('ifeq', 'ifne', 'if_acmpne', 'ifnonnull'), items[i]
    taken = op != 'ifeq'
    target = int(arg.split()[0]) if taken == true else items[i + 1][0]
    at = next(j for j, entry in enumerate(items) if entry[0] == target)
    assert items[at][1] == ('aconst_null' if null else 'invokedynamic'), items[at]
    assert items[at + 1][1] == 'areturn', items[at + 1]


def local(entry):
    _, op, arg = entry
    return int(op.rsplit('_', 1)[1]) if '_' in op else int(arg.split()[0])


def getter(items, flags):
    # Interpret only the emitted pure three-field getter, not a model/editor.
    positions = {offset: i for i, (offset, _, _) in enumerate(items)}
    stack, at = [], 0
    for _ in range(len(items) * 2):
        _, op, arg = items[at]
        target = None
        if op == 'aload_0':
            stack.append(flags)
        elif op == 'getfield':
            name = arg.split('Field ', 1)[1].split(':', 1)[0]
            stack.append(stack.pop()[name])
        elif op in ('ifeq', 'ifne', 'ifnull', 'ifnonnull'):
            value = stack.pop()
            taken = not value if op in ('ifeq', 'ifnull') else bool(value)
            if taken:
                target = positions[int(arg.split()[0])]
        elif op == 'goto':
            target = positions[int(arg.split()[0])]
        elif op in ('iconst_0', 'iconst_1'):
            stack.append(op == 'iconst_1')
        elif op == 'ireturn':
            return stack.pop()
        else:
            raise AssertionError(('unexpected getter instruction', items[at]))
        at = at + 1 if target is None else target
    raise AssertionError('getter did not terminate')


def verify(mount, route):
    for method, count, null in [('requestLeave', 2, True), ('captureBackOwner', 1, False)]:
        items = code(mount, method)
        clear = next(i for i, (_, op, arg) in enumerate(items) if op == 'putfield' and 'Field back:' in arg)
        prefix = items[:clear]
        commitments = [i for i, (_, op, arg) in enumerate(prefix) if op == 'invokevirtual' and '.getHasLeaveCommitment$' in arg]
        assert len(commitments) == count, (method, 'missing commitment fence')
        for i in commitments:
            refusal(items, i + 1, null=null)
        current = next(i for i, (_, op, arg) in enumerate(prefix) if op == 'invokevirtual' and '$BackTicket.current:' in arg)
        refusal(items, current + 1, null=null)
        # After that caller predicate, compare the still-owned Back pointer before mutation.
        compare = next(i for i in range(current + 1, clear) if items[i][1] == 'getfield' and 'Field back:' in items[i][2])
        saved = next(i for i, (_, op, arg) in enumerate(prefix) if op == 'getfield' and 'Field back:' in arg) + 1
        assert items[saved][1].startswith('astore')
        assert items[compare + 1][1].startswith('aload') and local(items[compare + 1]) == local(items[saved])
        assert items[compare + 2][1] == 'if_acmpne'
        refusal(items, compare + 2, null=null)
        leave = next(i for i in range(compare + 3, clear) if items[i][1] == 'getfield' and 'Field leave:' in items[i][2])
        refusal(items, leave + 1, null=null)
        assert any('Method routeIfCurrent:' in arg for _, _, arg in items[compare:clear])
        if null:
            assert items[clear - 1][1] == 'aconst_null'
            assert commitments[0] < current < compare < commitments[1] < clear
            reserved = next(i for i in range(clear + 1, len(items)) if items[i][1] == 'putfield' and 'Field leave:' in items[i][2])
            hold = next(i for i in range(reserved + 1, len(items)) if '.holdManagedLeave$' in items[i][2])
            assert clear < reserved < hold
    fence = code(route, 'getHasLeaveCommitment')
    fields = [arg.split('Field ', 1)[1].split(':', 1)[0] for _, op, arg in fence if op == 'getfield']
    assert fields == ['leaving', 'managedLeave', 'allowPop'], fields
    assert all(op != 'putfield' and not op.startswith('invoke') for _, op, _ in fence)
    for flags in itertools.product((False, True), repeat=3):
        assert getter(fence, dict(zip(fields, flags))) == any(flags), flags


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--javap', required=True)
    parser.add_argument('--classpath', required=True)
    parser.add_argument('--predecessor-classpath', required=True)
    args = parser.parse_args()
    def read(cp, name):
        return subprocess.check_output([args.javap, '-p', '-c', '-classpath', cp, name], text=True)
    mount, route = read(args.classpath, MOUNT), read(args.classpath, ROUTE)
    verify(mount, route)
    controls = [(read(args.predecessor_classpath, MOUNT), route)]
    controls += [(mount.replace('.getHasLeaveCommitment$', '.missingFence$'), route),
                 (mount.replace('$BackTicket.current:', '$BackTicket.notCurrent:'), route),
                 (mount.replace('if_acmpne', 'if_acmpeq'), route),
                 (mount, route.replace('Field allowPop:', 'Field wrongFlag:')),
                 (mount.replace('ifne ', 'ifeq '), route),
                 (mount, route.replace('iconst_1', 'iconst_0'))]
    for altered, peer in controls:
        try:
            verify(altered, peer)
        except (AssertionError, StopIteration):
            continue
        raise AssertionError('counterfactual was not rejected')
    print('PASS two actual emitted Window gates and refusal-only Route getter; predecessor plus six mutations rejected; all eight getter states checked')
    print('Scope: compiled control flow only, not Android execution or incoming document acceptance')


if __name__ == '__main__':
    main()
