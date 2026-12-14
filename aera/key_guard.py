#!/usr/bin/env python3
"""Keep vold from deleting every KeyMint key in recovery.

With ro.crypto.metadata_init_delete_all_keys.enabled=true, vold calls
deleteAllKeys on KeyMint when it initialises metadata encryption. The donor's
system.prop enables it; the Neo8 build must switch it off. The switch is
checked when the device tree is prepared and again in the packed image, so a
changed donor cannot silently bring the deletion back.
"""
from pathlib import Path
import stat

PROPERTY = 'ro.crypto.metadata_init_delete_all_keys.enabled'


def _values(text):
    return [line.strip().split('=', 1)[1].strip() for line in text.splitlines()
            if line.strip().startswith(PROPERTY + '=')]


def disable_key_deletion(prop_path):
    prop_path = Path(prop_path)
    text = prop_path.read_text()
    if _values(text) != ['true']:
        raise RuntimeError('%s: expected exactly one %s=true, found %r'
                           % (prop_path, PROPERTY, _values(text)))
    text = text.replace(PROPERTY + '=true', PROPERTY + '=false')
    if _values(text) != ['false']:
        raise RuntimeError('%s: could not switch %s off' % (prop_path, PROPERTY))
    prop_path.write_text(text)
    return {'file': prop_path.name, PROPERTY: 'false'}


def _property_file(path):
    name = path.rsplit('/', 1)[-1]
    return name.endswith('.prop') or name in ('prop.default', 'default.prop')


def validate_key_deletion_image(entries):
    found = {}
    for path, entry in entries.items():
        if not stat.S_ISREG(entry['mode']) or not _property_file(path):
            continue
        values = _values(entry['data'].decode(errors='replace'))
        if values:
            found[path] = values
    if not found:
        raise ValueError('Packed image does not set %s=false' % PROPERTY)
    enabled = {path: values for path, values in found.items() if values != ['false']}
    if enabled:
        raise ValueError('Packed image does not keep %s off: %r' % (PROPERTY, enabled))
    return {path: 'false' for path in sorted(found)}
