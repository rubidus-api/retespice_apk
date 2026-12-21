#!/usr/bin/env python3
"""Fails when compiled floor classes reference a framework API newer than minSdk.

    scripts/api-check.py <api-versions.xml> <min-sdk> <classes-dir>
"""
import os
import struct
import sys
import xml.etree.ElementTree as ET

CHECKED = ('android/', 'java/', 'javax/', 'org/json/', 'org/xml/', 'org/w3c/', 'dalvik/')


def load_api(path):
    classes = {}
    for c in ET.parse(path).getroot().iter('class'):
        since = int(c.get('since', '1'))
        members = {}
        for m in c:
            if m.tag in ('method', 'field'):
                members[m.get('name')] = int(m.get('since', since))
        supers = [e.get('name') for e in c if e.tag in ('extends', 'implements')]
        classes[c.get('name')] = (since, members, supers)
    return classes


def refs(path):
    """(kind, owner, name, descriptor) from the constant pool."""
    with open(path, 'rb') as f:
        data = f.read()
    count = struct.unpack_from('>H', data, 8)[0]
    pool, i, o = [None] * count, 1, 10
    while i < count:
        tag = data[o]
        if tag == 1:
            n = struct.unpack_from('>H', data, o + 1)[0]
            pool[i] = ('utf8', data[o + 3:o + 3 + n].decode('utf-8', 'replace'))
            o += 3 + n
        elif tag in (3, 4):
            o += 5
        elif tag in (5, 6):
            o += 9
            i += 1
        elif tag in (7, 8, 16, 19, 20):
            pool[i] = (tag, struct.unpack_from('>H', data, o + 1)[0])
            o += 3
        elif tag in (9, 10, 11, 12, 17, 18):
            pool[i] = (tag,) + struct.unpack_from('>HH', data, o + 1)
            o += 5
        elif tag == 15:
            o += 4
        else:
            raise ValueError('constant tag %d in %s' % (tag, path))
        i += 1
    utf = lambda k: pool[k][1]
    out = []
    for e in pool:
        if not e:
            continue
        if e[0] == 7:
            name = utf(e[1]).lstrip('[')
            if name.startswith('L'):
                name = name[1:-1]
            out.append(('class', name, None, None))
        elif e[0] in (9, 10, 11):
            owner = utf(pool[e[1]][1]).lstrip('[')
            if owner.startswith('L'):
                owner = owner[1:-1]
            nt = pool[e[2]]
            out.append(('field' if e[0] == 9 else 'method', owner, utf(nt[1]), utf(nt[2])))
    return out


def member_since(api, owner, key, seen=None):
    seen = seen or set()
    if owner in seen or owner not in api:
        return None
    seen.add(owner)
    since, members, supers = api[owner]
    if key in members:
        return members[key]
    for s in supers:
        r = member_since(api, s, key, seen)
        if r is not None:
            return r
    return None


def main(argv):
    if len(argv) != 4:
        print(__doc__.strip(), file=sys.stderr)
        return 2
    api, min_sdk, root = load_api(argv[1]), int(argv[2]), argv[3]
    problems, checked = set(), 0
    for d, _dirs, files in os.walk(root):
        for f in files:
            if not f.endswith('.class'):
                continue
            src = os.path.relpath(os.path.join(d, f), root)
            for kind, owner, name, desc in refs(os.path.join(d, f)):
                if not owner.startswith(CHECKED):
                    continue
                checked += 1
                if owner not in api:
                    problems.add('%s: %s is not in the Android API' % (src, owner))
                    continue
                if kind == 'class':
                    s = api[owner][0]
                else:
                    key = name + desc if kind == 'method' else name
                    s = member_since(api, owner, key)
                    if s is None:
                        problems.add('%s: %s.%s%s is not in the Android API' % (src, owner, name, desc or ''))
                        continue
                if s > min_sdk:
                    problems.add('%s: %s %s%s needs API %d' % (src, owner, name or '', desc or '', s))
    for p in sorted(problems):
        print('api-check: ' + p)
    print('api-check: %d references checked, %d problems (minSdk %d)' % (checked, len(problems), min_sdk))
    return 1 if problems else 0


if __name__ == '__main__':
    sys.exit(main(sys.argv))
