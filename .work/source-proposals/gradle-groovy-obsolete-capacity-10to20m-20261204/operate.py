"""One-shot, exact generated Groovy init class retirement; no Gradle execution."""

import sys

sys.dont_write_bytecode = True

import argparse
from contextlib import ExitStack, contextmanager
import fcntl
import hashlib
import json
import os
from pathlib import PurePosixPath
import re
import stat


REPO = "/workspace/alldoc"
CONTROL = "/dev/shm/alldoc-control8a-build-c64cc5a"
PROPOSAL = CONTROL + "/source-proposals/gradle-groovy-obsolete-capacity-10to20m-20261204"
MANIFEST = PROPOSAL + "/MANIFEST.json"
MANIFEST_SHA256 = "09cb3ce5e1b89cb338b547218f8b011a9da90e40c698a6f245dc137829d27e3b"
CACHE = REPO + "/.work/gradle-home/caches"
QUALIFICATION = REPO + "/.work/qualification"
CUSTODY = "gradle-groovy-obsolete-capacity-10to20m-20261204-01"
SCOPE = "obsolete-groovy-init-10to20m-20261204"
LOCK = "alldoc-prod-combined-debug-build.lock"
LOCK_ID = (26, 952175)
REFERENCE_ROOT_BYTES = 4587520  # Descriptive prior bill only; never an entry gate.
CUSTODY_NEW_INODES = 2
INODE_RESERVE = 8
RESERVE = 131072
CUSTODY_LIMIT = 131072
RETIREMENT_HEADROOM = 65536
LEDGER_SIZE = 65536
MANIFEST_LIMIT = 1024 * 1024
CONTENT_LIMIT = 512 * 1024 * 1024
ENTRY_LIMIT = 300000
ROOT_GROUPS = {'9.8.2/groovy-dsl/070352a18f73b69d64740d360b59cf67': (46, 7, 237568),
 '9.8.2/groovy-dsl/0b582426f4c04e70f09b137eddb3717f': (44, 7, 225280),
 '9.8.2/groovy-dsl/0d1485f5c7ed5d3579ae5b4e83c5812f': (66, 7, 315392),
 '9.8.2/groovy-dsl/10e4f784a3348c5b9b87dd6f6280a0fa': (66, 7, 315392),
 '9.8.2/groovy-dsl/14431c45d5b130a372b3c8741c56ea7b': (34, 7, 172032),
 '9.8.2/groovy-dsl/208f8c977579c6425fdbcd69ab782b8c': (90, 7, 450560),
 '9.8.2/groovy-dsl/2e4933f1c16060e84aedf633e131d81d': (46, 7, 237568),
 '9.8.2/groovy-dsl/32d68efac84955bea7246758d7b18ba6': (48, 7, 245760),
 '9.8.2/groovy-dsl/3f3e07dd9b9bf2cf9734395619beb459': (66, 7, 315392),
 '9.8.2/groovy-dsl/53d5ce36d6f37d66e54364a75abc1f30': (46, 7, 237568),
 '9.8.2/groovy-dsl/547c002e042d5e9ac67adba8f8e4fb69': (90, 7, 450560),
 '9.8.2/groovy-dsl/5bac5a4928e47deafdfd9fb62dd7436c': (68, 7, 344064),
 '9.8.2/groovy-dsl/5f39e476a85dfae6371d85aabeed3150': (66, 7, 315392),
 '9.8.2/groovy-dsl/62e1159dec6104e0fd0a74619a828b94': (44, 7, 208896),
 '9.8.2/groovy-dsl/84b25585b90dbfcedb45a7f166583b3f': (84, 7, 462848),
 '9.8.2/groovy-dsl/84b9c0eff61de3cf3eafa1a2c742630f': (46, 7, 237568),
 '9.8.2/groovy-dsl/8c7474320b74a72e1d63e54f8d436ee4': (138, 7, 782336),
 '9.8.2/groovy-dsl/8e9b457de60546bf2993a92088778170': (46, 7, 237568),
 '9.8.2/groovy-dsl/969145166f166e276a9f4855ebe140a0': (34, 7, 172032),
 '9.8.2/groovy-dsl/9905375c1483cfc6cd8e810cb6d0f8fa': (62, 7, 294912),
 '9.8.2/groovy-dsl/a812a588a15070d7ba7cd02ab06e0707': (44, 7, 225280),
 '9.8.2/groovy-dsl/aa0125919dc07b4084a9051dd4f1c5ad': (34, 7, 172032),
 '9.8.2/groovy-dsl/abe71bb0ab7ba82cff7173b1d3e69eb6': (34, 7, 172032),
 '9.8.2/groovy-dsl/bc857c6394ab9bf0b76a94629804e2fe': (84, 7, 462848),
 '9.8.2/groovy-dsl/d88dfa88e1248f6c6fe37751b56ea963': (56, 7, 266240),
 '9.8.2/groovy-dsl/ebbf95cc7b4b037dc970a4759255eb39': (212, 7, 1150976),
 '9.8.2/groovy-dsl/ebf98f1a846023567f5f167ce9a987cd': (40, 7, 192512),
 '9.8.2/groovy-dsl/efd64fd97e9a94bdda05ab5d85c47800': (46, 7, 237568),
 '9.8.2/groovy-dsl/fed3e9ea5988b2842fa1b604906c95fb': (164, 7, 905216)}
SELECTED_ROOTS = {CACHE + "/" + group for group in ROOT_GROUPS}
NEIGHBOR_ROOTS = (CACHE + "/jars-9", CACHE + "/9.8.2/groovy-dsl")
SOURCE_PINS = {'/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/fresh-0fe-all59-test-compile-only-20261204/compile-graph.init.gradle': '6466c99b6269d5da11a1ad0b3629443cfe517930534e1211a681e4ee6e78db14',
 '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/fresh-0fe-all59-test-compile-only-20261204/source-set.init.gradle': '8ecbd4a4f424b7786d25aa3cdec9a00620e8823157f971884c093f955cfdf7d1',
 '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/pdf-r4-app-test-apk-packager-20261204/test-packaging/test-context.init.gradle': '2ef5bf9aa885ef49965e866064b51dd76ca0d94e912b3104c0417e4953aade5d',
 '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/r6-consumer-prep-20261203/assemble-graph.init.gradle': '878175e2212f67b6b621c125a79bfdad35e6affe9c6c9cb849da857f0a45837c',
 '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/selection-return-pdf-focused11-consumer-prep-20261203/assemble-graph.init.gradle': 'a29371eae21e9cc1617b761794e7884976de9fc6ddf30caf880d6c7af732acc1',
 '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/selection-return-pdf-focused11-consumer-prep-20261203/source-set.init.gradle': '6a7a1f86b8b46c783a92257ce0139c9c97dde3199364bf12fcd422ae62a981d4',
 '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/toolbar-r4-current-app-test-apk-packager-20261204/BINDINGS.json': '5e0a7bdde7bae9e417a2b78c5ce308f2a15c11cf1042d6e960b3bd1788a87cc0',
 '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/toolbar-r4-current-app-test-apk-packager-20261204/ORDINARY-COMMAND.json': '4f4749337a790383bb175481e83bf4ec337f02ae54807f6ba461ff294ca25676',
 '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/toolbar-r4-current-app-test-apk-packager-20261204/PINS.json': 'bec6dcc99e300f60ec7b6252306b96ff47f13c5b1275e8ac10851e33210187fd',
 '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/toolbar-r4-current-app-test-apk-packager-20261204/SOURCE.json': '09b2f83b071c27a57c478e272e478f854f6128b6534a57ae18706093b80153a5',
 '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/toolbar-r4-current-app-test-apk-packager-20261204/app-context.init.gradle': 'cf9a096f7e88d703cd5841e5bd79b6565368b2cdf0abfb3151572e8819bf9b24',
 '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/toolbar-r4-current-app-test-apk-packager-20261204/app-packaging/app-unsigned.init.gradle': 'b155446baedd6d6c9ac40970ca65322d83a59119abd69a2151dd4f79db4f39f1',
 '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/toolbar-r4-current-app-test-apk-packager-20261204/app-packaging/app_metadata.py': '785def9c1dd7a984ae3e2e0f9d86598cb8ffa4b2cba1324a15114b3947dd0751',
 '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/toolbar-r4-current-app-test-apk-packager-20261204/assemble-graph.init.gradle': '0edd4ecf646b1128a019cc497a477e97614d86f16b34402b87342d100c8bd470',
 '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/toolbar-r4-current-app-test-apk-packager-20261204/matching_classdata.py': 'ffc1adedfc4c7a244cf35d820026c3749d3a1789a94d4b45d3ebd4485a2b8c68',
 '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/toolbar-r4-current-app-test-apk-packager-20261204/test-packaging/test-context.init.gradle': 'e814ed7ccaf1ac1ac6d5b45bb4abc8941b69853c95d44f881a522d160df025e9',
 '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/toolbar-r4-current-app-test-compile-20261204/BINDINGS.json': '3313df20b63807303ca188c380cbf34bf5116af821f0e4e952506bc1bc47f411',
 '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/toolbar-r4-current-app-test-compile-20261204/ORDINARY-COMMAND.json': 'c25667ceb3acbd10bc62ec1eaced569032b3f1d8415e388e051c067d5cc1cf18',
 '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/toolbar-r4-current-app-test-compile-20261204/PINS.json': 'f4d5c4ddab9e40ba80b1c2adb0ef813ca743f11a6bc6420a723be480c525bf09',
 '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/toolbar-r4-current-app-test-compile-20261204/SOURCE.json': 'dab4c846f76618e0c71eba30af1e9eaf0a0871b194b40553c4087d63fc6b819b',
 '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/toolbar-r4-current-app-test-compile-20261204/app-production/app-production.init.gradle': 'c167c1bf858f90f7cbdf7a82e91bb0288e117f6b0d64a3bb323252f484382444',
 '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/toolbar-r4-current-app-test-compile-20261204/compile-graph.init.gradle': '1eb612c4cda3ced96b84f88824c25c2bd4afae91b138f1a4789be6fd19dd30e9',
 '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/toolbar-r4-current-app-test-compile-20261204/test-consumer/TEST-SOURCE-PINS.json': 'b678b346e8136330e79f22977da4f96d06f8fd3abbda7d7fc4726a2c5bd466fd',
 '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/toolbar-r4-current-app-test-compile-20261204/test-consumer/source-set.init.gradle': 'a2920a483b33e4d9f4a0a740a7f6bf66b4d7fae9b70e4d2de18f88a9c143f082',
 '/dev/shm/alldoc-control8a-build-c64cc5a/app-only-07a92b7/.work/qualification/app-only-07a92b7-focused-test-02-20261203/assemble-graph.init.gradle': '944a1f5e0d1de4d8743b267e74a67d67d4e92ef79afce008056456335690d61c',
 '/dev/shm/alldoc-control8a-build-c64cc5a/app-only-07a92b7/.work/qualification/app-only-07a92b7-focused-test-02-20261203/source-set.init.gradle': 'c34cd7c0cc210bf820075ab2bbba2e4aecd398ebf9b3b2f49e3a3132e6068425',
 '/dev/shm/alldoc-control8a-build-c64cc5a/app-only-07a92b7/.work/qualification/app-only-07a92b7-focused-test-20261203/assemble-graph.init.gradle': '9edbfb3d83b496ca2739fb7023c55819158aaa0037a6efaefb035e9f4ab3e741',
 '/dev/shm/alldoc-control8a-build-c64cc5a/app-only-07a92b7/.work/qualification/app-only-07a92b7-focused-test-20261203/source-set.init.gradle': 'a2eac07c090c7924df7d637f1da194f9fd79be6610f2c06013eb7fcf2b03b33a',
 '/dev/shm/alldoc-control8a-build-c64cc5a/app-only-07a92b7/.work/qualification/app-only-consumer-07a92b7-test-recovery-20261203/assemble-graph.init.gradle': 'a7f52c434d98a51190b9958660367b055257c9e0c657cdd8c2cd654ae4a7bf0f',
 '/dev/shm/alldoc-control8a-build-c64cc5a/app-only-primary-0fe-current-20261204-01/.work/qualification/toolbar-r4-current-app-test-compile-20261204-02/CLASSDATA.json': '746cb74b1782ce23a4daf54d85818da8105995604b29229ccd80cef00580d003',
 '/dev/shm/alldoc-control8a-build-c64cc5a/current69-obsolete-groovy-operator-intake-20261204-01/FAILURE-CLOSURE.json': '2a237b6b8dcb5bd696f05c4bedb1f1f95234b879cf15ddeb2989e449e904cf8a',
 '/dev/shm/alldoc-control8a-build-c64cc5a/source-reviews/gibbs-current71-pipeline-handoff-20261204/OPERATIVE-PACKAGE-HANDOFF-HEAP1024-05.json': 'c4896d8e7e943d439457fa6b68d54c8ad849d8be9b8fc87d24636bfeab7a3d65',
 '/dev/shm/alldoc-control8a-build-c64cc5a/source-reviews/newton-current71-obsolete-cache4-20261204/CONSUMER-COMPARISON.json': '935a3ad549fd32282654f12edb535740f05d62a13a9179f77d7c53a000fae9e6',
 '/dev/shm/alldoc-defb054-sequential-build-qq1hdpmc/package/no-native-compile.init.gradle': 'bf91b1372ce544152f01ad627441bd2ed0b66838d32a501af349b32a77231ff6',
 '/workspace/alldoc/.work/qualification/app-only-consumer-07a92b7-20261203/assemble-graph.init.gradle': '09f8cfd3742c87f94d86112299a97f63dee96362f7e6264028ce4410ad1815a6',
 '/workspace/alldoc/.work/qualification/current69-groovy-premutation-refusal-20261204-01/FAILURE-CLOSURE.json': '2a237b6b8dcb5bd696f05c4bedb1f1f95234b879cf15ddeb2989e449e904cf8a',
 '/workspace/alldoc/.work/qualification/markdown-caret-r4-stable-compile-20261203/compile-graph.init.gradle': '8c15a7048cf13e060c128e76533e772a3a5496f785ea6d2b8914d5af5b45fd44',
 '/workspace/alldoc/.work/qualification/markdown-caret-r4-stable-fullpair-20261203/assemble-graph.init.gradle': '857b4e9f54425d560220583a86d5d1c42a6d28be2b79b098e1e502ec5874ee7a',
 '/workspace/alldoc/.work/qualification/sealed-focus-worksheet-home-pdf-fullpair-20261203/assemble-graph.init.gradle': '339eb4f90d26601e2520f8886fc681b262b02daeea7974796b55b685862a967f',
 '/workspace/alldoc/.work/source-proposals/alldoc-button-contrast-focused3-test-consumer-20261204/combined39/operations-test39-20261204/attempt-03/compiler-graph.init.gradle': 'f0c7b99de04312e7cf3c903a9c20b8221f1980419e33f9e5852d74c07bb87ab3',
 '/workspace/alldoc/.work/source-proposals/alldoc-button-contrast-focused3-test-consumer-20261204/combined39/operations-test39-20261204/attempt-04/compiler-graph.init.gradle': 'c93cd06053d238fdff84d3c0991600be1e02192c911c6bfebd9ee7ae536d1063',
 '/workspace/alldoc/.work/source-proposals/alldoc-button-contrast-focused3-test-consumer-20261204/combined39/operations-test39-20261204/attempt-05/compiler-graph.init.gradle': '69dd9c4e364b9fa3b83ae13e21855fb387333cd48fa669b3cf525606b52cef9a',
 '/workspace/alldoc/.work/source-proposals/alldoc-button-contrast-focused3-test-consumer-20261204/combined39/operations-test39-20261204/attempt-05/source-set.init.gradle': '1a4cd56d577c3aa5a00b982b5390dd23b2aadab509596f179fbedb830f0f9d63',
 '/workspace/alldoc/.work/source-proposals/alldoc-button-contrast-focused3-test-consumer-20261204/combined39/operations-test39-20261204/compiler-graph.init.gradle': '2c555a1fdff1b074f6989f775082c20b7e97d0884765faeae8ad4540f46812d1',
 '/workspace/alldoc/.work/source-proposals/focused11-doubletap-test-consumer-20261203/assemble-graph.init.gradle': 'ff736010ae8d5a6d1f50bab0d8f4722997c8cfac8180dea2c3410367c2bd7e0c',
 '/workspace/alldoc/.work/source-proposals/focused11-doubletap-test-consumer-20261203/source-set.init.gradle': 'aab0048b463a096f6172027ac045bd6b7df358506ac9df4a22420502645e1096',
 '/workspace/alldoc/.work/source-proposals/r7-app9aac-apk-packager-20261204/assemble-graph.init.gradle': '566b46b22d6386dffb5929c2b403710df6f6e51b527110843460b561a5bcecb7',
 '/workspace/alldoc/.work/source-proposals/reader-perf-validation-prep-20261203/timer-only/bound-exec-20261203/r3/focused-source-set.init.gradle': '2dde4811bb6c668b4ecfeb0337a9666f9636181c629cbdbe4a8d5e0e577332bc',
 '/workspace/alldoc/.work/source-proposals/reader-perf-validation-prep-20261203/timer-only/bound-exec-20261203/r4/compiler-graph.init.gradle': 'f53951f266b62d93a00b689247b6ac9114712c179df05d5c562c76c249a8ab9c',
 '/workspace/alldoc/.work/source-proposals/reader-perf-validation-prep-20261203/timer-only/bound-exec-20261203/r4/focused-source-set.init.gradle': '9b7bf49486ea4a71ab17c8add9d26adb2d3230c7faa2ba2a9f4cd0c5a8adef8a',
 '/workspace/alldoc/.work/source-proposals/reader-perf-validation-prep-20261203/timer-only/bound-exec-20261203/r5-control-only/compiler-graph.init.gradle': '6b15482d69f30f2f2ba7ca89bbdedfb090bbf0e4bead2c9fa1c283a05c9d7584',
 '/workspace/alldoc/.work/source-proposals/reader-perf-validation-prep-20261203/timer-only/bound-exec-20261203/r5-control-only/focused-source-set.init.gradle': '287b3653713392880e0761a7d712d88b3aecd67353657e328c088e0669c27a6b',
 '/workspace/alldoc/.work/storage/source109-app-uiqa-build01/uiqa.init.gradle': '41eadbc5a8e8d481a1c9d8a944946f59162a5fab8a72e98578982b270652480f',
 '/workspace/alldoc/app/src/androidTest/java/app/smallthingz/alldoc/ui/MarkdownHistoryTextFieldTest.kt': '73004c890a86f4e562f199a781deea769d045ffaea13e776cc6aec85452f2273',
 '/workspace/alldoc/app/src/androidTest/java/app/smallthingz/alldoc/ui/MarkdownReturnEditsRecoveryTest.kt': 'fe41e53fc9cc11e5c0b28022fd880798674d96d02e20e45119e031d9efc9c184',
 '/workspace/alldoc/app/src/androidTest/java/app/smallthingz/alldoc/ui/NativePageSelectionActionsTest.kt': 'dbac2ea43440dca0a46a2716911f24e51828a466c8fa92f2643c5fba4bdf786a',
 '/workspace/alldoc/app/src/androidTest/java/app/smallthingz/alldoc/ui/NativeSelectionEdgeAnchorTest.kt': '361c85df6c9389231b7a270517be1fe67b57196b228cde9e55ebe0eec3edcb95',
 '/workspace/alldoc/app/src/main/java/app/smallthingz/alldoc/ui/MarkdownHistoryTextField.kt': '5affc01c3aa19db26c53897ff165ef148df2d62f62f44a576fb0f5df258ed568',
 '/workspace/alldoc/app/src/main/java/app/smallthingz/alldoc/ui/NativePageSelectionActions.kt': 'a08528758bd95833e49d43ffe0bff8711697a34715cd154f100a33280268d78d',
 '/workspace/alldoc/app/src/main/java/app/smallthingz/alldoc/ui/NativeReaderPages.kt': 'e9678bd016703f597f2a9191c3eb5cb9ad0705470ad736b013cfb6df911e19e1',
 '/workspace/alldoc/native/render/core/src/tests/word_semantic.rs': '7de14dd3868b898f8e1fed79ba369ede37a94c91299455140a98b7303a473420',
 '/workspace/alldoc/native/render/patches/wordcraft.patch': '5de00180f3e4fa1f71fdf2e8b01b1970a77d18287ca6699562242b488ff95ed8',
 '/workspace/alldoc/native/render/projection.json': 'db8f1bcf815a04220c0e84ac023bb99cf6dc1a26949aad353b19acea386529da',
 '/workspace/alldoc/scripts/native-ui-compile-trace.init.gradle': '9a9491170da03f640912c09f15744a9bcb7012437ceb0b62d89bc331b2a1d079'}
TERMINAL_PINS = (PROPOSAL + "/operate.py", PROPOSAL + "/FEASIBILITY.json")
HEX = re.compile(r"[0-9a-f]{64}\Z")
DIR = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
SCAN = DIR | os.O_NOATIME
READ = os.O_RDONLY | os.O_NOFOLLOW | os.O_NOATIME | os.O_NONBLOCK
CREATE = os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW


class Refusal(Exception):
    """A fixed-scope preflight or retirement refusal."""


def require(condition, reason):
    if not condition:
        raise Refusal(reason)


def encoded(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":"), allow_nan=False).encode("ascii")


def digest(data):
    return hashlib.sha256(data).hexdigest()


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, "duplicate manifest key")
        result[key] = value
    return result


def file_stamp(s):
    return (s.st_dev, s.st_ino, s.st_mode, s.st_uid, s.st_gid, s.st_nlink,
            s.st_size, s.st_mtime_ns, s.st_ctime_ns, s.st_blocks * 512)


def dir_stamp(s):
    return (s.st_dev, s.st_ino, s.st_mode, s.st_uid, s.st_gid)


def canonical(path, *, absolute=False, dot=False):
    require(isinstance(path, str) and 0 < len(path) <= 4096 and "\0" not in path,
            "invalid manifest pathname")
    pure = PurePosixPath(path)
    require(pure.is_absolute() == absolute and str(pure) == path
            and ".." not in pure.parts and (path != "." or dot)
            and (not absolute or pure.anchor == "/" and path != "/"),
            "noncanonical manifest pathname")
    return pure


@contextmanager
def opened(path, flags, parent=None, mode=0o600):
    fd = os.open(path, flags, mode, dir_fd=parent)
    try:
        yield fd
    finally:
        os.close(fd)


@contextmanager
def descend(parent, components):
    with ExitStack() as stack:
        for name in components:
            parent = stack.enter_context(opened(name, DIR, parent))
        yield parent


@contextmanager
def absolute_parent(root, path):
    parts = canonical(path, absolute=True).parts
    with descend(root, parts[1:-1]) as parent:
        yield parent, parts[-1]


def stat_at(parent, name):
    return os.stat(name, dir_fd=parent, follow_symlinks=False)


def absent_at(parent, name):
    try:
        stat_at(parent, name)
    except FileNotFoundError:
        return True
    return False


def under(path, parent):
    return path == parent or path.startswith(parent + "/")


def valid_leaf(relative):
    return relative in {"metadata.bin", "metadata/metadata.bin"} or re.fullmatch(
        r"(?:classes|instrumented)/init/_BuildScript_(?:\$[^/]+)?\.class", relative
    ) is not None


def integer_row(values, count):
    require(isinstance(values, list) and len(values) == count
            and all(type(value) is int for value in values), "invalid manifest identity")
    return tuple(values)


def validate_groups(groups):
    require(isinstance(groups, list) and len(groups) == len(ROOT_GROUPS), "expected exact 29 groups")
    result = {}
    for group in groups:
        path = group["path"]
        relative = path.removeprefix(CACHE + "/") if isinstance(path, str) else None
        require(relative in ROOT_GROUPS and relative not in result, "unexpected cache group")
        nfiles, ndirs, allocation = ROOT_GROUPS[relative]
        files, dirs = {}, {}
        require(len(group["files"]) == nfiles and len(group["directories"]) == ndirs,
                "unexpected compiled group shape")
        for row in group["files"]:
            name = str(canonical(row["relative"]))
            stamp = integer_row(row["identity"], 10)
            mode, uid, links, size, blocks = stamp[2], stamp[3], stamp[5], stamp[6], stamp[9]
            action = "KEEP" if name in {"metadata.bin", "metadata/metadata.bin"} else "UNLINK"
            require(name not in files and valid_leaf(name) and row["action"] == action,
                    "file is outside the exact script-cache layout")
            require(stat.S_ISREG(mode) and uid == os.geteuid() and links == 1
                    and 0 <= size <= MANIFEST_LIMIT and blocks >= 0 and blocks % 512 == 0
                    and isinstance(row["sha256"], str) and HEX.fullmatch(row["sha256"]),
                    "unexpected cache leaf identity or digest")
            files[name] = (stamp, row["sha256"], action)
        for row in group["directories"]:
            name = str(canonical(row["relative"], dot=True))
            stamp = integer_row(row["identity"], 5)
            require(name not in dirs and stat.S_ISDIR(stamp[2]) and stamp[3] == os.geteuid(),
                    "unexpected selected directory")
            dirs[name] = stamp
        require("." in dirs and all(str(PurePosixPath(name).parent) in dirs for name in files),
                "manifest omits an exact parent directory")
        markers = {"metadata.bin", "metadata/metadata.bin"}
        require(markers <= files.keys() and "instrumented/init/_BuildScript_.class" in files,
                "kept metadata or first invalidating class missing")
        require(group["allocatedUnlinkBytes"] == allocation
                and sum(r[0][9] for r in files.values() if r[2] == "UNLINK") == allocation,
                "unexpected allocated retirement charge")
        result[relative] = (dirs, files)
    return result


def path_list(rows):
    require(isinstance(rows, list) and len(rows) <= 20000, "invalid protected path list")
    result = tuple(str(canonical(path, absolute=True)) for path in rows)
    require(len(set(result)) == len(result), "duplicate protected path")
    return result


def validate_manifest(manifest):
    require(manifest["schema"] == 1 and manifest.get("repository", REPO) == REPO
            and manifest["scope"] == SCOPE,
            "incorrect retirement repository or scope")
    require((manifest["descriptiveRootReferenceBytes"], manifest["rootReserveBytes"],
             manifest["custodyBudgetBytes"]) == (REFERENCE_ROOT_BYTES, RESERVE, CUSTODY_LIMIT),
            "incorrect Root reference or reserve")
    require(manifest["retirementHeadroomBytes"] == RETIREMENT_HEADROOM and
            manifest["custodyNewInodes"] == CUSTODY_NEW_INODES and
            manifest["rootInodeReserve"] == INODE_RESERVE,
            "incorrect retirement or inode reserve")
    require(isinstance(manifest["recovery"], dict) and manifest["recovery"],
            "missing source regeneration evidence")
    groups = validate_groups(manifest["groups"])
    protected = manifest["protectedContentPins"]
    require(isinstance(protected, list) and 0 < len(protected) <= 4096,
            "empty or oversized protected content set")
    pins = {}
    for row in protected:
        path = str(canonical(row["path"], absolute=True))
        size, sha = row["bytes"], row["sha256"]
        require(path not in pins and type(size) is int and 0 <= size <= CONTENT_LIMIT
                and isinstance(sha, str) and HEX.fullmatch(sha), "invalid protected content pin")
        pins[path] = (size, sha)
    for path, sha in SOURCE_PINS.items():
        if path in pins:
            require(pins[path][1] == sha, "reviewed source digest differs from manifest")
        else:
            pins[path] = (None, sha)
    stat_paths = path_list(manifest["protectedStatPaths"])
    roots = path_list(manifest["protectedCacheRoots"])
    implicit = path_list(manifest["implicitInitPathsAbsent"])
    require(stat_paths and roots and implicit, "missing protected state or implicit-init witnesses")
    require(all(not any(under(path, group) for group in SELECTED_ROOTS)
                for path in (*pins, *stat_paths, *roots, *implicit, *TERMINAL_PINS)),
            "protected path overlaps an exact retirement group")
    return groups, pins, stat_paths, roots, implicit


def hash_fd(fd, stamp):
    sha = hashlib.sha256()
    remaining = stamp[6]
    while remaining:
        block = os.read(fd, min(remaining, 1024 * 1024))
        require(block, "file shortened while hashing")
        sha.update(block)
        remaining -= len(block)
    require(not os.read(fd, 1) and file_stamp(os.fstat(fd)) == stamp,
            "file changed while hashing")
    return sha.hexdigest()


def checked_file(parent, name, expected=None):
    with opened(name, READ, parent) as fd:
        stamp = file_stamp(os.fstat(fd))
        require(stat.S_ISREG(stamp[2]) and 0 <= stamp[6] <= CONTENT_LIMIT,
                "expected bounded regular file")
        if expected is not None:
            require(stamp == expected, "cache descriptor identity changed")
        sha = hash_fd(fd, stamp)
        require(file_stamp(stat_at(parent, name)) == stamp, "file pathname changed")
        return stamp, sha


def read_manifest(root, expected):
    with absolute_parent(root, MANIFEST) as (parent, name), opened(name, READ, parent) as fd:
        stamp = file_stamp(os.fstat(fd))
        require(stat.S_ISREG(stamp[2]) and stamp[5] == 1 and 0 < stamp[6] <= MANIFEST_LIMIT,
                "invalid sibling manifest file")
        with os.fdopen(os.dup(fd), "rb") as stream:
            data = stream.read(MANIFEST_LIMIT + 1)
        require(len(data) == stamp[6] and file_stamp(os.fstat(fd)) == stamp
                and file_stamp(stat_at(parent, name)) == stamp and digest(data) == expected,
                "sibling manifest digest or identity changed")
    return data


def names(fd, limit=ENTRY_LIMIT):
    with opened(".", SCAN, fd) as scan, os.scandir(scan) as listing:
        result = []
        for entry in listing:
            require(len(result) < limit, "directory inventory bound exceeded")
            result.append(entry.name)
    return sorted(result)


def snapshot_tree(fd, path, excluded, budget, emit, *, depth=0):
    require(depth <= 24 and budget[0] > 0, "cache snapshot bound exceeded")
    budget[0] -= 1
    emit(path, os.fstat(fd))
    for name in names(fd, max(1, budget[0])):
        child = path + "/" + name
        if child in excluded:
            continue
        value = stat_at(fd, name)
        if stat.S_ISDIR(value.st_mode):
            with opened(name, DIR, fd) as child_fd:
                require(dir_stamp(os.fstat(child_fd)) == dir_stamp(value),
                        "cache directory changed while inventorying")
                snapshot_tree(child_fd, child, excluded, budget, emit, depth=depth + 1)
        else:
            require(budget[0] > 0, "cache entry bound exceeded")
            budget[0] -= 1
            emit(child, value)


def group_state(cache_fd, group, evidence, *, after=False):
    directories, files = evidence
    observed_dirs, observed_files = {}, {}
    base = CACHE + "/" + group

    def collect(path, value):
        relative = path[len(base) + 1:] if path != base else "."
        if stat.S_ISDIR(value.st_mode):
            observed_dirs[relative] = dir_stamp(value)
        else:
            observed_files[relative] = file_stamp(value)

    with descend(cache_fd, PurePosixPath(group).parts) as fd:
        snapshot_tree(fd, base, (), [512], collect)
        wanted = {name: row for name, row in files.items() if not after or row[2] == "KEEP"}
        require(observed_dirs == directories and
                observed_files == {name: row[0] for name, row in wanted.items()},
                "selected cache membership or physical identity changed")
        for name, (stamp, sha, _) in wanted.items():
            relative = PurePosixPath(name)
            with descend(fd, relative.parts[:-1]) as parent:
                require(checked_file(parent, relative.name, stamp)[1] == sha,
                        "selected cache leaf digest changed")


def bookends(root, pins, stat_paths, protected_roots, implicit):
    with descend(root, ("workspace", "tools", "gradle-9.8.2", "init.d")) as init_dir:
        for name in names(init_dir):
            if name.endswith((".gradle", ".gradle.kts")):
                mode = stat_at(init_dir, name).st_mode
                require(not (stat.S_ISREG(mode) or stat.S_ISLNK(mode)),
                        "unexpected implicit Gradle distribution init script")
    rows = {}
    content_total = 0
    for path in sorted(set(pins) | set(TERMINAL_PINS) | {REPO + "/.git/HEAD", REPO + "/.git/index"}):
        with absolute_parent(root, path) as (parent, name):
            here = stat_at(parent, name)
            content_total += here.st_size
            require(content_total <= CONTENT_LIMIT, "protected content read budget exceeded")
            stamp, sha = checked_file(parent, name, file_stamp(here))
        if path in pins:
            size, expected = pins[path]
            require((size is None or stamp[6] == size) and sha == expected,
                    "protected content pin changed")
        rows[path] = (stamp, sha)
    for path in stat_paths:
        with absolute_parent(root, path) as (parent, name):
            value = stat_at(parent, name)
            require(stat.S_ISREG(value.st_mode), "protected stat file is not regular")
            if path in rows:
                require(rows[path][0] == file_stamp(value), "protected file changed within bookend")
            else:
                rows[path] = (file_stamp(value), None)
    for path in implicit:
        try:
            with absolute_parent(root, path) as (parent, name):
                require(absent_at(parent, name), "unexpected implicit Gradle init input")
        except FileNotFoundError:
            continue

    snapshot = hashlib.sha256()
    budget = [ENTRY_LIMIT]

    def record(path, value):
        snapshot.update(encoded((path, file_stamp(value))) + b"\n")

    for path in sorted(set(NEIGHBOR_ROOTS) | set(protected_roots)):
        with absolute_parent(root, path) as (parent, name), opened(name, DIR, parent) as fd:
            snapshot_tree(fd, path, SELECTED_ROOTS, budget, record)
    return {"content_and_stat": digest(encoded(rows)), "cache_neighbors": snapshot.hexdigest(),
            "cache_entries": ENTRY_LIMIT - budget[0]}


def lock_current(shm_fd, lock_fd):
    attached = os.fstat(lock_fd)
    visible = stat_at(shm_fd, LOCK)
    require(stat.S_ISREG(attached.st_mode) and attached.st_nlink == 1
            and (attached.st_dev, attached.st_ino) == LOCK_ID
            and file_stamp(visible) == file_stamp(attached), "shared EXNB generation changed")


def anchors_current(root, paths):
    for path, fd in paths:
        with absolute_parent(root, path) as (parent, name):
            require(dir_stamp(stat_at(parent, name)) == dir_stamp(os.fstat(fd)),
                    "a retained directory anchor changed")


def proven_defunct(proc):
    """Exempt the own-JVM name check only after an anchored two-read kernel proof."""
    def kernel_stamp(parent):
        with opened("stat", os.O_RDONLY | os.O_NOFOLLOW, parent) as fd:
            with os.fdopen(os.dup(fd), "rb") as stream:
                raw = stream.read(16385)
        prefix = proc.name.encode("ascii") + b" ("
        closing = raw.rfind(b") ")
        if len(raw) > 16384 or not raw.startswith(prefix) or closing < len(prefix):
            return None
        fields = raw[closing + 2:].split()
        if (len(fields) < 20 or len(fields[0]) != 1 or not fields[19].isdigit()
                or int(fields[19]) <= 0):
            return None
        # /proc/PID/stat field 3 is state and field 22 is starttime.
        return int(proc.name), int(fields[19]), fields[0]

    try:
        with opened(proc.path, DIR) as process:
            stamp = dir_stamp(os.fstat(process))
            if stamp[3] != os.geteuid():
                return False
            first = kernel_stamp(process)
            if first is None or first[2] != b"Z":
                return False
            second = kernel_stamp(process)
            return (first == second
                    and dir_stamp(os.fstat(process)) == stamp
                    and dir_stamp(os.stat(proc.path, follow_symlinks=False)) == stamp)
    except OSError:
        return False


def visible_readers():
    scope = [os.fsencode(path) for path in sorted(SELECTED_ROOTS)]
    unreadable = 0
    map_limit = 8 * 1024 * 1024
    remaining_maps = 128 * 1024 * 1024

    def selected(target):
        target = target.removesuffix(b" (deleted)")
        return any(target == path or target.startswith(path + b"/") for path in scope)

    with os.scandir("/proc") as procs:
        for count, proc in enumerate(procs, 1):
            require(count <= 16384, "process visibility bound exceeded")
            if not proc.name.isdecimal() or int(proc.name) == os.getpid():
                continue
            try:
                owner = proc.stat(follow_symlinks=False).st_uid
                if owner == os.geteuid() and not proven_defunct(proc):
                    with open(proc.path + "/comm", "rb") as stream:
                        comm = stream.read(64).strip()
                    require(comm not in {b"java", b"javac", b"javaw"}, "active own JVM observed")
                    try:
                        executable = os.readlink(proc.path + "/exe").removesuffix(" (deleted)")
                    except OSError:
                        executable = ""
                    require(os.path.basename(executable) not in {"java", "javac", "javaw"},
                            "active own JVM observed")
                try:
                    cwd = os.readlink(proc.path + "/cwd")
                    require(not selected(os.fsencode(cwd)), "selected cache process cwd observed")
                except OSError:
                    pass
                with os.scandir(proc.path + "/fd") as descriptors:
                    for count_fd, entry in enumerate(descriptors, 1):
                        require(count_fd <= 16384, "descriptor visibility bound exceeded")
                        try:
                            target = os.fsencode(os.readlink(entry.path))
                        except FileNotFoundError:
                            continue
                        require(not selected(target), "selected cache reader fd observed")
                with open(proc.path + "/maps", "rb") as stream:
                    maps = stream.read(min(map_limit, remaining_maps) + 1)
                require(len(maps) <= min(map_limit, remaining_maps),
                        "mapping visibility bound exceeded")
                remaining_maps -= len(maps)
                for line in maps.splitlines():
                    fields = line.split(None, 5)
                    require(len(fields) < 6 or not selected(fields[5]),
                            "selected cache reader mapping observed")
            except FileNotFoundError:
                continue
            except (PermissionError, ProcessLookupError):
                unreadable += 1
    return unreadable


def free_root(fd):
    fs = os.fstatvfs(fd)
    require(fs.f_frsize > 0, "invalid Root fragment size")
    return fs.f_bavail * fs.f_frsize, fs.f_frsize, fs.f_favail


class Ledger:
    def __init__(self, fd):
        self.fd = fd
        self.used = 0

    def append(self, record):
        data = memoryview(encoded(record) + b"\n")
        require(self.used + len(data) <= LEDGER_SIZE, "compact custody ledger overflow")
        self.used += len(data)
        while data:
            wrote = os.write(self.fd, data)
            require(wrote > 0, "short custody write")
            data = data[wrote:]
        os.fsync(self.fd)


def custody_allocated(qualification, custody, ledger, original_parent):
    parent_growth = max(0, os.fstat(qualification).st_blocks * 512 - original_parent)
    own = (os.fstat(custody).st_blocks + os.fstat(ledger).st_blocks) * 512
    return own + parent_growth


def unlink_proved(cache, group, name, dirs, row, retired, counters):
    split = PurePosixPath(name)
    with descend(cache, PurePosixPath(group).parts) as group_fd:
        require(dir_stamp(os.fstat(group_fd)) == dirs["."], "selected group identity changed")
        with ExitStack() as stack:
            parent = group_fd
            for depth, part in enumerate(split.parts[:-1], 1):
                parent = stack.enter_context(opened(part, DIR, parent))
                key = "/".join(split.parts[:depth])
                require(dir_stamp(os.fstat(parent)) == dirs[key], "selected parent identity changed")
            stamp, sha, _ = row
            with opened(split.name, READ, parent) as fd:
                require(file_stamp(os.fstat(fd)) == stamp and hash_fd(fd, stamp) == sha
                        and file_stamp(stat_at(parent, split.name)) == stamp,
                        "immediate compiled-cache leaf proof failed")
                os.unlink(split.name, dir_fd=parent)
                retired.append((group, name))
                counters["allocatedUnlinkedBytes"] += stamp[9]
            os.fsync(parent)
            counters["syncedUnlinks"] += 1


def finish_retirement(root, repo, cache, shm, lock, qualification, custody, ledger, groups,
                      guards, initial, original_parent, outcome, retired):
    require(guards(), "protected state changed before retirement")
    before = free_root(repo)[0]
    own = custody_allocated(qualification, custody, ledger.fd, original_parent)
    observed = initial - before
    require(own <= observed <= CUSTODY_LIMIT and before >= RESERVE + RETIREMENT_HEADROOM,
            "observed custody charge conflicts with the allocated cap or reserve")
    outcome.update(rootBeforeUnlinks=before, custodyAllocatedBytes=own,
                   rootCustodyChargeBeforeUnlinks=observed)
    outcome["unreadableProcessViews"] = visible_readers()
    anchors = ((REPO, repo), (CACHE, cache), (QUALIFICATION, qualification),
               (QUALIFICATION + "/" + CUSTODY, custody), ("/dev/shm", shm))
    floor = max(RESERVE, initial - CUSTODY_LIMIT - RETIREMENT_HEADROOM)
    expected_count = 1886
    for group, evidence in groups.items():
        group_state(cache, group, evidence)
        directories, files = evidence
        rows = sorted(name for name, row in files.items() if row[2] == "UNLINK")
        first = "instrumented/init/_BuildScript_.class"
        require(first in rows, "first invalidating class absent")
        rows.remove(first)
        rows.insert(0, first)
        group_before = free_root(repo)[0]
        group_start = len(retired)
        for name in rows:
            ordinal = len(retired)
            if ordinal % 32 == 0:
                anchors_current(root, anchors)
                outcome["unreadableProcessViews"] = max(outcome["unreadableProcessViews"],
                                                         visible_readers())
            lock_current(shm, lock)
            available, fragment, inodes = free_root(repo)
            require(fragment > 0 and available >= floor + RETIREMENT_HEADROOM and
                    inodes >= INODE_RESERVE,
                    "Root retirement headroom or inode allowance exhausted")
            require(custody_allocated(qualification, custody, ledger.fd, original_parent) <= CUSTODY_LIMIT,
                    "Root custody allocation cap exceeded")
            # The first unlink is an instrumented output and its parent is synced before any
            # other class of this family is touched. Kept metadata then detects a cache miss.
            unlink_proved(cache, group, name, directories, files[name], retired, outcome)
            available, _, inodes = free_root(repo)
            require(available >= floor and inodes >= INODE_RESERVE,
                    "observed Root reserve, inode reserve or charge floor crossed")
        group_state(cache, group, evidence, after=True)
        anchors_current(root, anchors)
        lock_current(shm, lock)
        require(guards(), "protected state changed after family retirement")
        sample = free_root(repo)[0]
        ledger.append({"event": "family-synced", "group": group,
                       "unlinked": len(retired) - group_start,
                       "rootBefore": group_before, "rootBeforeRecord": sample})
        group_after = free_root(repo)[0]
        require(group_after >= floor and group_after > group_before,
                "family produced no positive observed Root gain; stop")
    require(len(retired) == outcome["syncedUnlinks"] == expected_count and
            outcome["allocatedUnlinkedBytes"] == 10043392, "retirement totals differ")
    require(guards(), "protected state changed")
    after = free_root(repo)[0]
    require(after > initial, "retirement produced no positive observed net Root gain")
    outcome.update(status="VERIFIED_UNLINKS_AWAITING_CLOSURE", rootAfterUnlinks=after,
                   observedRootNetBeforeClosure=after - initial,
                   descriptiveRootReferenceObservedBeforeClosure=after >= REFERENCE_ROOT_BYTES)


def apply(expected, outcome, retired):
    with ExitStack() as stack:
        root = stack.enter_context(opened("/", DIR))
        shm = stack.enter_context(descend(root, ("dev", "shm")))
        lock = stack.enter_context(opened(LOCK, READ, shm))
        lock_current(shm, lock)
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise Refusal("shared EXNB already held") from None
        lock_current(shm, lock)
        repo = stack.enter_context(descend(root, ("workspace", "alldoc")))
        cache = stack.enter_context(descend(repo, (".work", "gradle-home", "caches")))
        qualification = stack.enter_context(descend(repo, (".work", "qualification")))
        require(os.fstat(repo).st_dev == os.fstat(cache).st_dev == os.fstat(qualification).st_dev
                and os.fstat(shm).st_dev != os.fstat(repo).st_dev, "unexpected Root and SHM layout")
        require(absent_at(qualification, CUSTODY), "existing custody requires reconciliation")
        raw = read_manifest(root, expected)
        manifest = json.loads(raw, object_pairs_hook=unique_object)
        groups, pins, stat_paths, roots, implicit = validate_manifest(manifest)
        outcome["unreadableProcessViews"] = visible_readers()
        for group, evidence in groups.items():
            group_state(cache, group, evidence)
        baseline = bookends(root, pins, stat_paths, roots, implicit)

        def guards():
            return (read_manifest(root, expected) == raw
                    and bookends(root, pins, stat_paths, roots, implicit) == baseline)

        outcome["unreadableProcessViews"] = max(outcome["unreadableProcessViews"], visible_readers())
        lock_current(shm, lock)
        anchors_current(root, ((REPO, repo), (CACHE, cache), (QUALIFICATION, qualification),
                                ("/dev/shm", shm)))
        initial, _, inodes = free_root(repo)
        require(initial >= RESERVE + CUSTODY_LIMIT + RETIREMENT_HEADROOM and
                inodes >= INODE_RESERVE + CUSTODY_NEW_INODES, "Root custody cannot fit")
        original_parent = os.fstat(qualification).st_blocks * 512
        outcome["rootBeforeCustody"] = initial
        os.mkdir(CUSTODY, mode=0o700, dir_fd=qualification)
        os.fsync(qualification)
        custody = stack.enter_context(opened(CUSTODY, DIR, qualification))
        ledger_fd = stack.enter_context(opened("LEDGER.jsonl", CREATE, custody))
        os.posix_fallocate(ledger_fd, 0, LEDGER_SIZE)
        ledger = Ledger(ledger_fd)
        ledger.append({
            "event": "prepared", "scope": SCOPE, "manifest": MANIFEST,
            "manifestSha256": expected, "recoveryField": "recovery",
            "recoverySha256": digest(encoded(manifest["recovery"])), "sources": SOURCE_PINS,
            "plannedUnlinks": 1886, "plannedAllocatedBytes": 10043392,
            "oldRoutesRetained": True, "guards": baseline, "rootBeforeCustody": initial,
            "rootReserveBytes": RESERVE, "custodyBudgetBytes": CUSTODY_LIMIT,
            "retirementHeadroomBytes": RETIREMENT_HEADROOM,
            "newCustodyInodes": CUSTODY_NEW_INODES, "unusedInodeReserve": INODE_RESERVE,
        })
        os.fsync(custody)
        try:
            finish_retirement(root, repo, cache, shm, lock, qualification, custody, ledger,
                              groups, guards, initial, original_parent, outcome, retired)
            ledger.append({"event": "closure-sample", "unlinked": len(retired), **outcome})
            after = free_root(repo)[0]
            require(custody_allocated(qualification, custody, ledger_fd, original_parent)
                    <= CUSTODY_LIMIT and after >= max(RESERVE, initial - CUSTODY_LIMIT - RETIREMENT_HEADROOM),
                    "final Root charge exceeded")
            outcome.update(status="EXACT_OBSOLETE_GROOVY_CLASS_RETIREMENT_CLOSED",
                           rootBeforeClosureRecord=after)
            ledger.append({"event": "closed", "unlinked": len(retired), **outcome})
            after = free_root(repo)[0]
            outcome.update(rootAfterCustody=after, observedRootNetAfterCustody=after - initial,
                           descriptiveRootReferenceObserved=after >= REFERENCE_ROOT_BYTES)
            require(custody_allocated(qualification, custody, ledger_fd, original_parent)
                    <= CUSTODY_LIMIT and after >= max(RESERVE, initial - CUSTODY_LIMIT - RETIREMENT_HEADROOM)
                    and after > initial, "post-closure Root charge or positive-net gate failed")
        except (OSError, Refusal, KeyboardInterrupt):
            outcome["status"] = "INTERRUPTED_RECONCILE_CUSTODY"
            try:
                ledger.append({"event": "interrupted", "unlinked": len(retired), **outcome})
            except (OSError, Refusal):
                pass
            raise


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apply", action="store_true", required=True)
    parser.add_argument("--manifest-sha256", required=True)
    args = parser.parse_args()
    if args.manifest_sha256 != MANIFEST_SHA256:
        parser.error("the exact frozen manifest SHA-256 is required")
    outcome = {"status": "PREFLIGHT_REFUSED", "manifestSha256": args.manifest_sha256,
               "custody": QUALIFICATION + "/" + CUSTODY, "syncedUnlinks": 0,
               "allocatedUnlinkedBytes": 0, "descriptiveRootReferenceBytes": REFERENCE_ROOT_BYTES}
    retired = []
    try:
        require(os.path.abspath(__file__) == PROPOSAL + "/operate.py", "unexpected operator location")
        apply(args.manifest_sha256, outcome, retired)
    except (OSError, Refusal, ValueError, KeyError, TypeError, KeyboardInterrupt) as error:
        reason = str(error) if isinstance(error, Refusal) else type(error).__name__
        outcome.update(status="STOPPED_RECONCILE_IF_CUSTODY_EXISTS", reason=reason,
                       errno=getattr(error, "errno", None), unlinked=len(retired))
        print(encoded(outcome).decode("ascii"), flush=True)
        return 1
    outcome["unlinked"] = len(retired)
    print(encoded(outcome).decode("ascii"), flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
