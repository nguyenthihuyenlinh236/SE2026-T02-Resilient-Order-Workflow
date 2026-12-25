import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import hp1


class DispatchTests(unittest.TestCase):
    def test_default(self):
        self.assertEqual(hp1.dispatch_config(False, True, 'default')['dispatch_seconds'], 20)

    def test_opt_in(self):
        self.assertEqual(hp1.dispatch_config(True, True, 'fast')['dispatch_seconds'], 2)

    def test_mismatch(self):
        for args in [(True, False, 'fast'), (False, True, 'fast'),
                     (True, True, 'default'), (False, True, 'FAST')]:
            with self.subTest(args=args), self.assertRaises(RuntimeError):
                hp1.dispatch_config(*args)

    def test_stale_or_modified(self):
        actual = dict(profile='interactive-d01', commit='new', **hp1.dispatch_config(True, True, 'fast'))
        with tempfile.TemporaryDirectory() as root:
            path = Path(root) / 'manifest.json'
            with patch.object(hp1, 'INTERACTIVE', True), patch.object(hp1, 'MANIFEST', path), \
                    patch.object(hp1, 'inventory', return_value=actual):
                for changes in [dict(commit='old'), dict(dispatch_seconds=1), dict(dispatch_mode='default')]:
                    path.write_text(json.dumps(dict(actual, **changes)))
                    with self.assertRaisesRegex(RuntimeError, 'stale or modified'):
                        hp1.verify()
