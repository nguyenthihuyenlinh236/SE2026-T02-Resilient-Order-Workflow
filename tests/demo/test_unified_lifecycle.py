"""Local tests for the timeout and cleanup boundary, without Docker."""
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch
import hp1


class RecoveryLifecycle(unittest.TestCase):
    def test_worker_session_and_timeout(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            (folder / 'queue.json').write_text('[2,3,4,0,1,5]')
            with patch.object(hp1, 'UNIFIED', True), patch.object(
                    hp1.subprocess, 'Popen') as launch:
                launch.return_value.poll.return_value = None
                result = hp1.monitor(folder, Mock(poll=lambda: None), None, {}, runtime=-1)
                self.assertEqual(result, 'RUNTIME_TIMEOUT')
                self.assertEqual(launch.call_args.kwargs['cwd'], hp1.ROOT)
                self.assertTrue(launch.call_args.kwargs['start_new_session'])
                self.assertFalse((folder / 'worker-exit.txt').exists())

    def test_timeout_does_not_skip_process_drain(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            (folder / 'login.json').write_text('{}')
            with patch.object(hp1, 'monitor', return_value='RUNTIME_TIMEOUT'), \
                    patch.object(hp1.subprocess, 'Popen') as launch, \
                    patch.object(hp1.life, 'identity', return_value=(1, 2)), \
                    patch.object(hp1.life, 'drain') as drain:
                facts = hp1.execute(folder, ['test'], None)
                drain.assert_called_once_with(launch.return_value)
                self.assertEqual(facts['lifecycle'], 'RUNTIME_TIMEOUT')
                self.assertNotEqual(facts['cleanup'], 'PASS')
                self.assertFalse((folder / 'login.json').exists())
