"""Generate html5ever's immutable named-reference prefix index from pinned web_atoms."""
import argparse
import hashlib
import re
from collections import defaultdict, deque
from pathlib import Path

WEB_ATOMS_ENTITY_SHA256 = '4f1f33f9d1c8777371be06e2fd2987d7721b1229daeb4a0879f3f800d50256c9'
REFERENCE = re.compile(rb'    \("&([A-Za-z0-9]+;?)", (\d+), (\d+)\),')


def references(path):
    data = path.read_bytes()
    if hashlib.sha256(data).hexdigest() != WEB_ATOMS_ENTITY_SHA256:
        raise ValueError('web_atoms 0.3.0 entity source checksum mismatch')
    result = {}
    for line in data.splitlines()[1:-1]:
        match = REFERENCE.fullmatch(line)
        if match is None or match[1] in result:
            raise ValueError(f'invalid or duplicate entity row: {line!r}')
        result[match[1]] = (int(match[2]), int(match[3]))
    if len(result) != 2231 or any(first == 0 for first, _ in result.values()):
        raise ValueError('invalid entity inventory')
    return result


def tables(names):
    alphabet = sorted(set(b''.join(names)))
    if len(alphabet) > 64:
        raise ValueError('named-reference alphabet exceeds u64')
    symbol = {c: i for i, c in enumerate(alphabet)}
    alphabet_ids = [symbol.get(c, 255) for c in range(128)]
    children = defaultdict(set)
    for name in names:
        for i, c in enumerate(name):
            children[name[:i]].add(c)
    outputs = [(0, 0), *sorted(set(names.values()))]
    output_ids = {value: i for i, value in enumerate(outputs)}
    mask_ids = {}
    states = []
    queue = deque([b''])
    # Sorted breadth-first numbering puts each state's children next to each other.
    while queue:
        prefix = queue.popleft()
        edges = sorted(children[prefix])
        first_child = len(states) + len(queue) + 1 if edges else 0
        mask = sum(1 << symbol[c] for c in edges)
        mask_id = mask_ids.setdefault(mask, len(mask_ids))
        output_id = output_ids[names.get(prefix, (0, 0))]
        states.append((first_child, mask_id, output_id))
        queue.extend(prefix + bytes([c]) for c in edges)
    if max(len(states), len(mask_ids), len(outputs)) > 65536:
        raise ValueError('named-reference state index exceeds u16')
    return alphabet_ids, states, list(mask_ids), outputs


def rust_array(name, typ, values):
    text = [f'pub(super) static {name}: [{typ}; {len(values)}] = [']
    for i in range(0, len(values), 8):
        text.append('    ' + ', '.join(str(v) for v in values[i:i + 8]) + ',')
    text.append('];')
    return '\n'.join(text)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('entities', type=Path)
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    alphabet, states, masks, outputs = tables(references(args.entities))
    arrays = [rust_array('SYMBOLS', 'u8', alphabet),
              rust_array('STATES', '(u16, u16, u16)', states),
              rust_array('MASKS', 'u64', masks),
              rust_array('OUTPUTS', '(u32, u32)', outputs)]
    args.output.write_bytes(('// Generated from web_atoms 0.3.0/entities.rs.\n' + '\n\n'.join(arrays) + '\n').encode('ascii'))


if __name__ == '__main__':
    main()
