#!/usr/bin/env python3
"""Validated JSONC menu edits. Preserve custom source and roll back failed refreshes."""
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import sys
import tempfile

BEGIN = '// lumina:begin (managed by lumina-omarchy; edits here are replaced)'
END = '// lumina:end'


def tokens(source):
    """Return significant JSON tokens and comments with their original source spans."""
    index = 0
    while index < len(source):
        start = index
        char = source[index]
        if char.isspace():
            index += 1
            continue
        if source.startswith('//', index):
            index = source.find('\n', index)
            if index < 0:
                index = len(source)
            yield ('comment', start, index, source[start:index])
            continue
        if source.startswith('/*', index):
            close = source.find('*/', index + 2)
            if close < 0:
                raise ValueError('unterminated menu comment')
            index = close + 2
            yield ('comment', start, index, source[start:index])
            continue
        if char == '"':
            index += 1
            while index < len(source):
                if source[index] == '\\':
                    index += 2
                elif source[index] == '"':
                    index += 1
                    break
                else:
                    index += 1
            yield ('value', start, index, source[start:index])
            continue
        if char in '{}[],:':
            index += 1
        else:
            while index < len(source) and not source[index].isspace() and source[index] not in '{}[],:/':
                index += 1
            if index == start:
                raise ValueError('unexpected character in menu')
        yield ('value', start, index, source[start:index])


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f'duplicate menu key: {key}')
        result[key] = value
    return result


def parse(source):
    significant = [token for token in tokens(source) if token[0] != 'comment']
    normalized = ' '.join(token[3] for i, token in enumerate(significant)
                         if not (token[3] == ',' and i + 1 < len(significant) and significant[i + 1][3] in (']', '}')))
    parsed = json.loads(normalized, object_pairs_hook=unique_object,
                        parse_constant=lambda value: (_ for _ in ()).throw(ValueError(f'invalid JSON value: {value}')))
    if not isinstance(parsed, dict):
        raise ValueError('menu extension must be a JSONC object')
    return parsed, significant


def strip_managed(source):
    markers = [token for token in tokens(source) if token[0] == 'comment' and
               re.fullmatch(r'// lumina:(?:begin(?: .*)?|end)\s*', token[3])]
    if not markers:
        return source
    if len(markers) != 2 or not markers[0][3].startswith('// lumina:begin') or markers[1][3].strip() != END:
        raise ValueError('managed menu markers are incomplete or duplicated; original left intact')
    begin, end = markers
    start = source.rfind('\n', 0, begin[1]) + 1
    if source[start:begin[1]].strip():
        raise ValueError('managed menu markers must occupy their own lines')
    # Install adds exactly one newline before the block. Removing it restores
    # even a one-line customized object without rewriting its formatting.
    if start > 0:
        start -= 1
    stop = end[2]
    if stop < len(source) and source[stop] == '\n':
        stop += 1
    cleaned = source[:start] + source[stop:]
    parse(cleaned)
    return cleaned


def candidate(source, block=None):
    if not source.strip():
        source = '{\n}\n'
    parse(source)  # Refuse to "repair" a user's already malformed file.
    cleaned = strip_managed(source)
    custom, significant = parse(cleaned)
    if block is None:
        return cleaned
    managed, _ = parse('{\n' + block + '\n}')
    if set(custom).intersection(managed):
        raise ValueError('Lumina menu IDs already exist outside the managed block; original left intact')
    close = significant[-1][1]
    separator = ',' if custom and significant[-2][3] != ',' else ''
    addition = '\n  ' + BEGIN + '\n' + (f'  {separator}\n' if separator else '') + block.rstrip() + '\n  ' + END + '\n'
    result = cleaned[:close] + addition + cleaned[close:]
    parsed, _ = parse(result)
    if parsed != dict(custom, **managed):
        raise ValueError('candidate changed customized menu entries')
    return result


def digest(data):
    return hashlib.sha256(data).hexdigest()


def replace(path, data, mode):
    fd, temporary = tempfile.mkstemp(prefix='.lumina-menu-', dir=path.parent)
    try:
        with os.fdopen(fd, 'wb') as output:
            os.fchmod(output.fileno(), mode)
            output.write(data)
            output.flush()
            os.fsync(output.fileno())
        os.replace(temporary, path)
    finally:
        if os.path.exists(temporary):
            os.unlink(temporary)


def prepare(operation, path, block_path=None):
    if path.is_symlink():
        raise ValueError('menu is a symbolic link; edit its target explicitly')
    exists = path.exists()
    original = path.read_bytes() if exists else b''
    source = original.decode('utf-8')
    updated = candidate(source, Path(block_path).read_text(encoding='utf-8') if operation == 'install' else None).encode('utf-8')
    path.parent.mkdir(parents=True, exist_ok=True)
    transaction = Path(tempfile.mkdtemp(prefix='.lumina-menu-backup-', dir=path.parent))
    mode = stat.S_IMODE(path.stat().st_mode) if exists else 0o600
    try:
        (transaction / 'previous').write_bytes(original)
        (transaction / 'state.json').write_text(json.dumps({'path': str(path.resolve()), 'existed': exists, 'mode': mode, 'candidate': digest(updated)}))
        if path.exists() != exists or (exists and path.read_bytes() != original):
            raise ValueError('menu changed during installation; please retry')
        replace(path, updated, mode)
    except Exception:
        shutil.rmtree(transaction)
        raise
    print(transaction)


def finish(operation, path, transaction):
    transaction = Path(transaction)
    state = json.loads((transaction / 'state.json').read_text())
    if state['path'] != str(path.resolve()):
        raise ValueError('backup belongs to a different menu')
    if operation == 'rollback':
        if not path.exists() or digest(path.read_bytes()) != state['candidate']:
            raise ValueError(f'menu changed after installation; recoverable backup kept at {transaction}')
        if state['existed']:
            replace(path, (transaction / 'previous').read_bytes(), state['mode'])
        else:
            path.unlink()
    shutil.rmtree(transaction)


def main():
    operation, target, *args = sys.argv[1:]
    path = Path(target).absolute()
    if operation in ('install', 'remove'):
        prepare(operation, path, args[0] if args else None)
    elif operation in ('finish', 'rollback'):
        finish(operation, path, args[0])
    else:
        raise ValueError('unknown menu operation')


if __name__ == '__main__':
    try:
        main()
    except (ValueError, OSError) as error:
        print(f'Lumina menu: {error}', file=sys.stderr)
        sys.exit(1)
