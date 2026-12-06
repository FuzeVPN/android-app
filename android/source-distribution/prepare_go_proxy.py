"""Prepare an isolated offline Go module proxy from the reviewed source archives."""
from pathlib import Path, PurePosixPath
import argparse
import hashlib
import json
import shutil


def escape(value):
    # Go module proxy protocol: an upper-case letter is written '!' and its lower-case form.
    if '!' in value:
        raise SystemExit('Unsafe module coordinate.')
    return ''.join('!' + character.lower() if character.isupper() else character for character in value)


def coordinate(name, version):
    path = PurePosixPath(name)
    if path.is_absolute() or '..' in path.parts or '\\' in name or ':' in name or any(c in version for c in '/\\:'):
        raise SystemExit('Unsafe module coordinate.')
    return PurePosixPath(escape(name)) / '@v' / escape(version)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('output', type=Path, help='New directory for the offline proxy')
    args = parser.parse_args()
    output = args.output.resolve()
    if output.exists():
        raise SystemExit('The output directory must not exist.')
    root = Path(__file__).resolve().parents[2]
    distribution = root / 'android/source-distribution'
    manifest = json.loads((Path(__file__).parent / 'completeness.manifest.json').read_text(encoding='utf-8'))
    # Modules with a zip hash in go.sum are served whole; the go.mod files that the
    # pruned module graph reads without their source are served alone.
    served = [(component, (('path', 'sha256', '.zip'), ('go_mod_file', 'go_mod_sha256', '.mod'),
                           ('version_info_file', 'version_info_sha256', '.info')))
              for component in manifest['components'] if 'go_sum' in component]
    served += [(component, (('go_mod_file', 'go_mod_sha256', '.mod'),)) for component in manifest.get('go_mod_only', [])]
    files = []
    for component, fields in served:
        base = coordinate(component['name'], component['version'])
        for field, digest, suffix in fields:
            source = (root / component[field]).resolve()
            if not source.is_relative_to(distribution) or not source.is_file():
                raise SystemExit('Source outside reviewed distribution.')
            if hashlib.sha256(source.read_bytes()).hexdigest() != component[digest]:
                raise SystemExit(f'Source hash mismatch: {source.name}')
            target = output / base.parent / (base.name + suffix)
            if target in {item for _, item in files}:
                raise SystemExit(f'Duplicate module file: {base}{suffix}')
            files.append((source, target))
    output.mkdir(parents=True)
    for source, target in files:
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, target)
    print(output.as_uri())


if __name__ == '__main__':
    main()
