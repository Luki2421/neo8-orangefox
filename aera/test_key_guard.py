#!/usr/bin/env python3
"""Checks that the KeyMint key-deletion switch is enforced."""
from pathlib import Path
import stat
import tempfile

import key_guard as kg

ON = kg.PROPERTY + '=true'
OFF = kg.PROPERTY + '=false'


def expect(exception, callable_, text):
    try:
        callable_()
    except exception as error:
        assert text in str(error), error
        return
    raise AssertionError('expected %s: %s' % (exception.__name__, text))


def main():
    with tempfile.TemporaryDirectory() as tmp:
        prop = Path(tmp) / 'system.prop'
        prop.write_text('ro.a=1\n%s\nro.b=2\n' % ON)
        assert kg.disable_key_deletion(prop)[kg.PROPERTY] == 'false'
        assert prop.read_text() == 'ro.a=1\n%s\nro.b=2\n' % OFF
        # Already off, missing, repeated: the donor changed, stop the build.
        expect(RuntimeError, lambda: kg.disable_key_deletion(prop), 'expected exactly one')
        prop.write_text('ro.a=1\n')
        expect(RuntimeError, lambda: kg.disable_key_deletion(prop), 'expected exactly one')
        prop.write_text('%s\n%s\n' % (ON, ON))
        expect(RuntimeError, lambda: kg.disable_key_deletion(prop), 'expected exactly one')

    def entry(text, mode=stat.S_IFREG | 0o644):
        return {'data': text.encode(), 'mode': mode}

    good = {'prop.default': entry('ro.x=1\n%s\n' % OFF),
            'plat_property_contexts': entry(kg.PROPERTY + ' u:object_r:vold_config_prop:s0 exact bool\n')}
    assert kg.validate_key_deletion_image(good) == {'prop.default': 'false'}
    expect(ValueError, lambda: kg.validate_key_deletion_image(
        {'plat_property_contexts': good['plat_property_contexts']}), 'does not set')
    expect(ValueError, lambda: kg.validate_key_deletion_image(
        dict(good, **{'vendor/build.prop': entry('%s\n' % ON)})), 'does not keep')
    expect(ValueError, lambda: kg.validate_key_deletion_image(
        {'prop.default': entry('%s\n%s\n' % (OFF, ON))}), 'does not keep')
    print('key deletion guard checks passed')


if __name__ == '__main__':
    main()
