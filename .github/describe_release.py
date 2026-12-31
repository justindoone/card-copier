"""Writes the two descriptions of a release: latest.json for the app and notes.md for the release page.

Card Copier reads latest.json to see whether there's a newer version than the one on the phone (Release.java).

Usage: describe_release.py <apk> <versionCode> <versionName> <CHANGELOG.md> [<latest.json of the last release>]
"""
import hashlib
import json
import os
import re
import sys

apk, code, name, changelog = sys.argv[1:5]
code = int(code)
previous = sys.argv[5] if len(sys.argv) > 5 else None

if previous and os.path.exists(previous):
    with open(previous, encoding='utf-8') as f:
        last = json.load(f)
    if code <= last['versionCode']:
        sys.exit(f"::error::versionCode is {code}, but {last['versionName']} already has {last['versionCode']}. Phones "
                 'only install a higher number: raise versionCode in app/build.gradle.')

with open(changelog, encoding='utf-8') as f:
    section = re.search(r'^## ' + re.escape(name) + r'(?=\s)[^\n]*\n(.*?)(?=^## |\Z)', f.read(), re.S | re.M)
if not section or not section.group(1).strip():
    sys.exit(f'::error::CHANGELOG.md has no section for {name}')
notes = section.group(1).strip()

# The app shows plain text, one line per point.
points = [' '.join(p.split()) for p in re.findall(r'^- (.*?)(?=^- |\Z)', notes, re.S | re.M)]
points = [re.sub(r'\[([^\]]*)\]\([^)]*\)', r'\1', p).replace('`', '').replace('**', '') for p in points]

with open(apk, 'rb') as f:
    data = f.read()
with open('latest.json', 'w', encoding='utf-8') as f:
    json.dump({'app': 'home.cardcopier', 'versionCode': code, 'versionName': name, 'size': len(data),
               'sha256': hashlib.sha256(data).hexdigest(), 'notes': points}, f, indent=2, ensure_ascii=False)
    f.write('\n')
with open('notes.md', 'w', encoding='utf-8') as f:
    f.write(notes + '\n')
