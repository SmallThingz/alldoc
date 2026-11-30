#!/usr/bin/env python3
"""Report generated artifact storage without deleting retained work.

All runs are retained; cleanup requires explicit owner reconciliation. Interrupted
unclosed runs remain protected; never guess daemon exit. Managed-path and lease
checks remain in place, without a size or run-count admission quota. Native/build
and managed dependency caches are reported separately and are never pruned here.
"""
import argparse
import fcntl
import os
import pwd
import shlex
from pathlib import Path
import subprocess
import sys

ALLOWED = {'.log', '.json', '.apk', '.txt', '.xml', '.png', '.text'}

def size_tree(path):
    total = 0
    if path.is_symlink():
        raise RuntimeError(f'symlink is not permitted in temporary storage: {path}')
    if not path.exists():
        return 0
    for root, dirs, files in os.walk(path, followlinks=False):
        for name in dirs + files:
            item = Path(root) / name
            if item.is_symlink():
                raise RuntimeError(f'symlink is not permitted in temporary storage: {item}')
            if item.is_file():
                total += item.stat().st_size
    return total

def guard(root, report_cache=False):
    root = Path(root).resolve()
    (root / 'build').mkdir(exist_ok=True)
    with (root / 'build/.workspace-storage.lock').open('a+') as mutex:
        fcntl.flock(mutex, fcntl.LOCK_EX)
        return _guard_locked(root, report_cache)

def _guard_locked(root, report_cache):
    forbidden = [root / 'docs/recovery']
    forbidden += [p for p in root.iterdir() if p.name.startswith('recovery-')]
    docs = root / 'docs'
    if docs.is_dir():
        forbidden += [p for p in docs.iterdir() if p.name.startswith('recovery-')]
    if any(p.exists() or p.is_symlink() for p in forbidden):
        raise RuntimeError('recovery-* and docs/recovery are not permitted in the workspace')
    tmp = root / '.tmp'
    total = size_tree(tmp)
    runs = tmp / 'runs'
    if runs.exists():
        if runs.is_symlink() or not runs.is_dir():
            raise RuntimeError('temporary run directory must be a real directory')
        closed = []
        for run in runs.iterdir():
            if run.is_symlink() or not run.is_dir():
                raise RuntimeError(f'unknown entry in managed runs: {run}')
            marker, lock = run / '.closed', run / '.lock'
            if marker.is_file() and not marker.is_symlink():
                closed.append((run, lock))
        for run, lock in closed:
            if not lock.is_file() or lock.is_symlink():
                raise RuntimeError(f'closed run lacks a regular lock: {run}')
            with lock.open('r+') as lease:
                try:
                    fcntl.flock(lease, fcntl.LOCK_EX | fcntl.LOCK_NB)
                except BlockingIOError:
                    continue
                for entry in run.rglob('*'):
                    if entry.is_symlink() or (entry.is_file() and entry.name not in ('.lock', '.closed') and not (entry.parent == run and entry.name in ('exit-code', 'evidence.tar')) and entry.suffix not in ALLOWED):
                        raise RuntimeError(f'unknown content in managed run: {entry}')
    cache = root / 'build/native'
    cache_text = 'build/native cache not scanned (use --report-cache)'
    if report_cache:
        cache_bytes = 0
        if cache.exists() and not cache.is_symlink():
            for directory, _, files in os.walk(cache, followlinks=False):
                for name in files:
                    item = Path(directory) / name
                    if not item.is_symlink():
                        cache_bytes += item.stat().st_size
        cache_text = f'build/native cache {cache_bytes} bytes (not pruned)'
    print(f'workspace storage: .tmp {total} bytes; {cache_text}; all runs retained')

def system_properties(arguments, gradle_cli=False):
    """Last occurrence wins, as in JVM options/Gradle's -D property converter."""
    properties = {}
    args = list(arguments)
    index = 0
    while index < len(args):
        value = args[index]
        index += 1
        if value == '--':
            break
        setting = None
        if value == '-D' or (gradle_cli and value == '--system-prop'):
            if index < len(args):
                setting = args[index]
                index += 1
        elif value.startswith('-D'):
            setting = value[2:]
        elif gradle_cli and value.startswith('--system-prop='):
            setting = value.split('=', 1)[1]
        if setting is not None:
            key, separator, content = setting.partition('=')
            properties[key] = content if separator else ''
    return properties


def option_words(value, wrapper=False):
    # The POSIX wrappers parse quoted JAVA_OPTS/GRADLE_OPTS through xargs; neither
    # the wrapper nor this check expands shell variables/executes their contents.
    try:
        if wrapper:
            if not value.strip():
                return []
            result = subprocess.run(['xargs', '-n1', 'printf', '%s\\0'], input=value, text=True,
                                    stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=False)
            if result.returncode != 0:
                raise ValueError('Invalid wrapper JVM options')
            return result.stdout.rstrip('\0').split('\0')
        return shlex.split(value, comments=False, posix=True)
    except ValueError as error:
        raise RuntimeError('Cannot parse quoted JVM options for Gradle user home') from error


def check_gradle_home(arguments):
    args = list(arguments)
    if args and args[0] == '--':  # argparse's separator, supplied by the wrapper hook
        args.pop(0)
    # Verified against Gradle9.8.2 BuildLayoutConverter/BuildLayoutParameters and
    # the installed HotSpot option order. CLI -g overrides CLI -D regardless of
    # position; CLI -D overrides JVM properties, which override GRADLE_USER_HOME.
    properties = {}
    for options, wrapper in (
        (os.environ.get('JAVA_TOOL_OPTIONS', ''), False),
        (os.environ.get('JDK_JAVA_OPTIONS', ''), False),
        (os.environ.get('JAVA_OPTS', '') + ' ' + os.environ.get('GRADLE_OPTS', ''), True),
        (os.environ.get('_JAVA_OPTIONS', ''), False),
    ):
        properties.update(system_properties(option_words(options, wrapper=wrapper)))
    properties.update(system_properties(args, gradle_cli=True))
    selected = properties.get('gradle.user.home', os.environ.get('GRADLE_USER_HOME'))
    if selected is None:
        # Java's default user.home comes from the account database, not shell HOME.
        selected = str(Path(properties.get('user.home', pwd.getpwuid(os.getuid()).pw_dir)) / '.gradle')
    index = 0
    while index < len(args):
        value = args[index]
        index += 1
        if value == '--':
            break
        if value in ('--gradle-user-home', '-g') and index < len(args):
            selected = args[index]
            index += 1
        elif value.startswith('--gradle-user-home='):
            selected = value.split('=', 1)[1]
        elif value.startswith('-g='):
            selected = value[3:]
        elif value.startswith('-g') and len(value) > 2:
            selected = value[2:]
    # Quotes and '~' passed literally to Gradle are not shell-expanded here.
    if '.tmp' in Path(selected).resolve().parts:
        raise RuntimeError('Gradle user home cannot be under .tmp; use /mnt/downloads/dev/ai/build-cache/gradle or another persistent cache')

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, default=Path(__file__).resolve().parent.parent)
    parser.add_argument('--report-cache', action='store_true', help='measure the separate build/native cache')
    parser.add_argument('--gradle-check', action='store_true', help='check effective Gradle user home in supplied arguments')
    parser.add_argument('--run', help='fresh run name; hold its lease while the command executes')
    parser.add_argument('command', nargs=argparse.REMAINDER)
    args = parser.parse_args()
    try:
        if args.gradle_check:
            check_gradle_home(args.command)
            return 0
        guard(args.root, report_cache=args.report_cache)
        if args.run:
            if not args.run.replace('-', '').replace('_', '').isalnum() or not args.command:
                raise RuntimeError('run requires a simple name and a command')
            run = args.root / '.tmp/runs' / args.run
            run.mkdir(parents=True, exist_ok=False)
            with (run / '.lock').open('x+') as lease:
                fcntl.flock(lease, fcntl.LOCK_EX)
                command = args.command[1:] if args.command[0] == '--' else args.command
                if not command:
                    raise RuntimeError('run requires a command')
                result = subprocess.run(command, pass_fds=(lease.fileno(),),
                    env={**os.environ, 'WORKSPACE_RUN_DIR': str(run.resolve())}).returncode
                # A returned child status is known completion; interrupted or failed
                # observation leaves this run unclosed for owner reconciliation.
                (run / '.closed').touch()
            guard(args.root)
            return result
        if args.command:
            raise RuntimeError('command requires --run')
    except (OSError, RuntimeError) as error:
        print(f'workspace storage: {error}', file=sys.stderr)
        return 1
    return 0

if __name__ == '__main__':
    sys.exit(main())
