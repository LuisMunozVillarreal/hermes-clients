"""Stage a standalone plugin directory without client tests, local state or build tools."""
import argparse
from pathlib import Path
import shutil

APP = Path(__file__).resolve().parents[1]


def package(destination: Path):
    destination.mkdir(mode=0o700, parents=True, exist_ok=False)
    for file in ('__init__.py', 'plugin.yaml', 'dashboard/manifest.json',
                 'dashboard/index.js', 'dashboard/plugin_api.py',
                 'manage.py', 'coordinator/__init__.py', 'coordinator/digest.py',
                 'skills/coordinator-mode/SKILL.md'):
        (destination / file).parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(APP / 'plugin' / file, destination / file)
    for directory, patterns in [('companion', ['*.py']), ('web', ['*.js', '*.css', '*.html',
                                                                    'vendor/*.js', 'vendor/NOTICES.txt'])]:
        for pattern in patterns:
            for source in (APP / directory).glob(pattern):
                if not source.name.startswith('test_') and '.test.' not in source.name:
                    target = destination / source.relative_to(APP)
                    target.parent.mkdir(parents=True, exist_ok=True)
                    shutil.copyfile(source, target)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('destination', type=Path, help='New directory named hermes-clients')
    package(parser.parse_args().destination)
