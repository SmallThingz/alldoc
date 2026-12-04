"""Read-only focused category controls; never load the generator module."""
import ast
import copy
import hashlib
import json
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parent.parent
SOURCE_SHA = '0fb1f753cafbcb4ccb6db9b49e8831b2358036362480363e95eaec2a35762427'
COUNCIL_SHA = '3d060f7615dbcd3fb8c0b7aebcca1597afc84c90a71754093d0d3222c6512b5a'
CHANGED = {'odg', 'otg', 'fodg', 'numbers', 'key'}


def require(value, message):
    if not value:
        raise AssertionError(message)


def pin(path):
    path = Path(path)
    data = path.read_bytes()
    return {'path': str(path), 'bytes': len(data), 'sha256': hashlib.sha256(data).hexdigest()}


def verify(row):
    require(pin(row['path']) == row, 'Input changed: ' + row['path'])


def record_call(nodes):
    calls = [node for parent in nodes for node in ast.walk(parent)
             if isinstance(node, ast.Call) and isinstance(node.func, ast.Name)
             and node.func.id == 'record']
    require(len(calls) == 1 and len(calls[0].args) >= 4, 'Unrecognized record call')
    return calls[0]


def slots(tree):
    functions = {node.name: node for node in tree.body if isinstance(node, ast.FunctionDef)}
    main = functions['main']
    families = [node for node in main.body if isinstance(node, ast.Assign)
                and len(node.targets) == 1 and isinstance(node.targets[0], ast.Name)
                and node.targets[0].id == 'families']
    require(len(families) == 1, 'Unrecognized ODF families')
    packaged = [(ext, {'ext': ext, 'kind': kind})
                for kind, extensions in ast.literal_eval(families[0].value)
                for ext, suffix in extensions]
    expressions = {'packaged': record_call(functions['odf'].body)}
    contexts = {'packaged': packaged}
    for label, names in [('flat', ['ext', 'kind']), ('iwork', ['ext', 'name', 'mime'])]:
        loops = [node for node in main.body if isinstance(node, ast.For)
                 and isinstance(node.target, ast.Tuple)
                 and all(isinstance(x, ast.Name) for x in node.target.elts)
                 and [x.id for x in node.target.elts] == names]
        require(len(loops) == 1, 'Unrecognized static loop: ' + label)
        rows = ast.literal_eval(loops[0].iter)
        require(all(isinstance(row, tuple) and len(row) == len(names)
                    and all(isinstance(value, str) for value in row) for row in rows),
                'Nonliteral loop context')
        contexts[label] = [(row[0], {key: value for key, value in zip(names, row)
                                    if key in ('kind', 'ext')}) for row in rows]
        expressions[label] = record_call(loops[0].body)
    require([len(contexts[key]) for key in ('packaged', 'flat', 'iwork')] == [10, 4, 3],
            'Unexpected category context count')
    return expressions, contexts


def categories(tree):
    expressions, contexts = slots(tree)
    allowed = (ast.Name, ast.Constant, ast.IfExp, ast.Compare, ast.Eq,
               ast.In, ast.Tuple, ast.Load)
    values = {}
    for label, call in expressions.items():
        expression = call.args[3]
        for node in ast.walk(expression):
            require(isinstance(node, allowed), 'Forbidden category expression syntax')
            if isinstance(node, ast.Name):
                require(node.id in ('kind', 'ext'), 'Unbound category variable')
            if isinstance(node, ast.Constant):
                require(type(node.value) is str, 'Nonstring category constant')
        code = compile(ast.Expression(body=copy.deepcopy(expression)), '<category-only>', 'eval')
        for extension, context in contexts[label]:
            require(extension not in values, 'Duplicate extension context')
            values[extension] = eval(code, {'__builtins__': {}}, context)
    return values, contexts


def masked(tree):
    tree = copy.deepcopy(tree)
    expressions, unused = slots(tree)
    for call in expressions.values():
        call.args[3] = ast.Constant(value='CATEGORY_EXPRESSION_ONLY')
    return ast.dump(tree, include_attributes=False)


def main():
    source_path = ROOT / 'SOURCE-PINS.json'
    council_path = ROOT / 'review/COUNCIL-MAXWELL.json'
    require(pin(source_path)['sha256'] == SOURCE_SHA, 'Source cut differs')
    require(pin(council_path)['sha256'] == COUNCIL_SHA, 'Source council differs')
    source = json.loads(source_path.read_bytes())
    council = json.loads(council_path.read_bytes())
    require(council['decision'] == 'ACCEPT' and council['findings'] == []
            and council['sourceManifest'] == pin(source_path), 'Source council association differs')
    inputs = json.loads((ROOT / 'INPUTS.json').read_bytes())['inputs']
    rows = source['bundle'] + inputs + [pin(source_path), pin(council_path)]
    for row in rows:
        verify(row)
    before = ast.parse(Path(source['target']['preimage']['path']).read_bytes())
    candidate = ast.parse(Path(source['target']['candidate']['path']).read_bytes())
    require(masked(before) == masked(candidate), 'Generator changed outside three category arguments')
    old, old_contexts = categories(before)
    new, new_contexts = categories(candidate)
    require(old_contexts == new_contexts and len(new) == 17, 'Static contexts changed')
    files = {Path(row['path']).name: Path(row['path']) for row in inputs}
    office = json.loads(files['examples-office.json'].read_bytes())['examples']
    shipped = json.loads(files['manifest.json'].read_bytes())['examples']
    require(len(office) == 39 and len(shipped) == 47, 'Catalog membership differs')
    office_by_id = {row['id']: row for row in office}
    shipped_by_id = {row['id']: row for row in shipped}
    require(len(office_by_id) == 39 and len(shipped_by_id) == 47, 'Duplicate catalog id')
    formats = files['DocumentFormats.kt'].read_text()
    families = {ext: family for family, extensions in
                re.findall(r'format\("([^"]+)", "([^"]+)"', formats)
                for ext in extensions.split()}
    library = files['LibraryDocument.kt'].read_text()
    require('else -> DOCUMENTS' in library, 'Library default changed')
    overrides = re.findall(r'(PRESENTATIONS|SPREADSHEETS) to "([^"]+)"', library)
    require(len(overrides) == 2, 'Unrecognized Library overrides')
    labels = {'PRESENTATIONS': 'Presentations', 'SPREADSHEETS': 'Spreadsheets'}
    registry = {ext: labels[label] for label, extensions in overrides for ext in extensions.split()}
    expected = {}
    for ext in new:
        require(families.get(ext) in ('opendocument', 'iwork'), 'Unrecognized independent format family')
        row = office_by_id['office-' + ext]
        shipped_row = shipped_by_id['office-' + ext]
        require(row['extension'] == ext and shipped_row['extension'] == ext, 'Catalog extension join differs')
        expected[ext] = row['category']
        require(expected[ext] == shipped_row['category'] == registry.get(ext, 'Documents'),
                'Independent catalog/Library oracle mismatch')
    old_mismatch = {ext for ext in old if old[ext] != expected[ext]}
    new_mismatch = {ext for ext in new if new[ext] != expected[ext]}
    require(old_mismatch == CHANGED, 'Old source did not expose exactly the five known errors')
    require(not new_mismatch, 'Candidate category differs from independent oracle')
    require({ext for ext in new if old[ext] != new[ext]} == CHANGED,
            'Unexpected changed category result')
    require(all(old[ext] == new[ext] for ext in set(new) - CHANGED), 'Unaffected category changed')
    for row in rows:
        verify(row)
    print(json.dumps({'status': 'PASS', 'evaluatedRows': 17, 'oldMismatchExtensions': sorted(old_mismatch),
                      'candidateMismatches': 0, 'unaffectedEvaluatedRows': 12,
                      'otherOfficeRowsNotEvaluated': 22, 'officeCatalogRowsBytePreserved': 39,
                      'shippedCatalogRowsBytePreserved': 47, 'fullAstEqualExceptThreeCategoryArgs': True,
                      'staticLoopContextsEqual': True, 'inputPinsBeforeAfter': len(rows),
                      'generatorModuleLoaded': False, 'generatorHelpersExecuted': False,
                      'fixturesRegenerated': False}, sort_keys=True))


if __name__ == '__main__':
    main()
