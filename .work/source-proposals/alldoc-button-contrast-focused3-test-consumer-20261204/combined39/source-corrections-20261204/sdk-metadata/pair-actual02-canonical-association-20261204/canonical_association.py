"""Exact source319b History canonical-role association; pure receipt/source data only."""
import json

EXPECTED_ASSOCIATION_PIN = {'path': '/workspace/alldoc/.work/source-proposals/alldoc-button-contrast-focused3-test-consumer-20261204/combined39/source-corrections-20261204/sdk-metadata/pair-actual02-canonical-association-20261204/CANONICAL-ASSOCIATION.json', 'bytes': 3800, 'sha256': '104cf61ce84d3843d9797e1231ec40d35fece227cfe49aea2ef1cf4ed85631dd'}
EXPECTED_CANONICAL_ROWS = [{'path': '/workspace/alldoc/app/src/main/java/app/smallthingz/alldoc/ui/NativeReaderPages.kt',
  'bytes': 246492,
  'sha256': 'c79ec9c7b0628e9e18cbefe5b04670f7d85290812f23ed6dd5ce7d9abbabb0da'},
 {'path': '/workspace/alldoc/app/src/androidTest/java/app/smallthingz/alldoc/ui/NativeSelectionEdgeAnchorTest.kt',
  'bytes': 23793,
  'sha256': '361c85df6c9389231b7a270517be1fe67b57196b228cde9e55ebe0eec3edcb95'},
 {'path': '/workspace/alldoc/app/src/main/java/app/smallthingz/alldoc/ui/MarkdownHistoryTextField.kt',
  'bytes': 37254,
  'sha256': '5affc01c3aa19db26c53897ff165ef148df2d62f62f44a576fb0f5df258ed568'},
 {'path': '/workspace/alldoc/app/src/androidTest/java/app/smallthingz/alldoc/ui/MarkdownHistoryTextFieldTest.kt',
  'bytes': 92616,
  'sha256': 'e82a53bf5fc7d3b510417496f49bba8319c6fbd808055ea8b9c830cdab384ba5'}]


def resolve_history_canonical(association, source_pin, source, read, require):
    """Return the sole approved historical/current pair; read(row) verifies exact bytes."""
    def document(row):
        return json.loads(read(row))
    def shape(row):
        return {key: row[key] for key in ('path', 'bytes', 'sha256')}
    require(association == document(EXPECTED_ASSOCIATION_PIN), 'Canonical association anchors differ')
    require(source_pin == association['compiledSource'], 'Compiled source pin differs')
    require(source == document(source_pin), 'Compiled source body differs')
    rows = source['requiredCanonicalPostimages']
    historical = association['historicalCanonical']
    current = association['currentCanonical']
    require(sum(row['path'] == historical['path'] for row in rows) == 1,
            'Historical History row must occur once')
    require(rows == EXPECTED_CANONICAL_ROWS, 'Other historical canonical rows differ')
    require(historical['path'] == current['path'] and historical['bytes'] == 92616 and current['bytes'] == 92628,
            'Canonical History role/path/size differs')
    selected = [row for row in source['selectedSources'] if row['owner'] ==
                'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest']
    require(len(selected) == 1 and shape(selected[0]) == association['compiledPrivatePostimage'],
            'Selected private History postimage differs')
    kotlin = [row for row in source['kotlinSources'] if row['path'] == selected[0]['path']]
    require(len(kotlin) == 1 and shape(kotlin[0]) == association['compiledPrivatePostimage'],
            'Private History source multiplicity differs')
    old = read(association['retainedPreimage'])
    private = read(association['compiledPrivatePostimage'])
    actual = read(current)
    require(old.count(b'fixture.historySettled') == 2 and
            old.replace(b'fixture.historySettled', b'fixture.field.historySettled') == private == actual,
            'Canonical/private History is not the exact two-receiver transformation')
    read(association['reviewedPatch'])
    council = document(association['sourceCouncil'])
    require(council['decision'] == 'ACCEPT' and council['scope'] == 'operations-test39-unsigned-only',
            'Corrected source council differs')
    adoption = document(association['adoption'])
    require(adoption['status'] == 'CANONICAL_HISTORY_EXACT_TWO_RECEIVERS_ADOPTED' and
            adoption['adopted'] is True and adoption['changedCanonicalPaths'] == [historical['path']] and
            shape(adoption['canonicalPreimage']) == historical and
            shape(adoption['canonicalPostimage']) == current and
            adoption['privateCandidate'] == association['compiledPrivatePostimage'] and
            adoption['reviewedPatch'] == association['reviewedPatch'] and
            adoption['sourceCouncil'] == association['sourceCouncil'] and
            adoption['sourceBookends'] == association['bookends'], 'Canonical adoption provenance differs')
    require(all(adoption[key] is True for key in ('atomicNewInode', 'sameDirectoryReplacement',
            'modeUidGidPreserved', 'guardsPreserved', 'mainClassCohortPreserved', 'oldStagedPreimagesPreserved',
            'headIndexPreserved', 'actualApp02PhaseAbsent')) and
            all(adoption[key] is False for key in ('canonicalHelperWritten', 'imageBearingWritten',
                                                   'compilerSdkDeviceGitExecuted')),
            'Canonical adoption guards or scope differ')
    before, after = adoption['canonicalPreimage'], adoption['canonicalPostimage']
    require(before['inode'] != after['inode'] and all(before[key] == after[key] for key in ('mode', 'uid', 'gid')),
            'Canonical atomic inode/attributes differ')
    bookends = document(association['bookends'])
    require(bookends['target'] == historical['path'] and shape(bookends['canonicalBefore']) == historical and
            shape(bookends['canonicalAfter']) == current and bookends['unexpectedGuardChanges'] == [] and
            bookends['mainClassBefore'] == bookends['mainClassAfter'] and
            bookends['guardsBefore'] == bookends['guardsAfter'] and
            len(bookends['guardsBefore']) == adoption['guardCount'], 'Canonical bookend closure differs')
    release = document(association['release'])
    terminal = document(association['terminal'])
    require(release['released'] is True and release['adoption'] == association['adoption'] and
            terminal['exitCode'] == 0 and terminal['adoption'] == association['adoption'] and
            terminal['lockRelease'] == association['release'], 'Canonical terminal/release join differs')
    return {'historical': historical, 'current': current}
