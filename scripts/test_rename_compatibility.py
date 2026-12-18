import unittest
from unittest.mock import mock_open, patch
from rename_compatibility import require_current_namespace


class RenameCompatibilityTest(unittest.TestCase):
    def check(self, old, new):
        with patch('rename_compatibility.subprocess.check_output', return_value=old), \
             patch('builtins.open', mock_open(read_data=new)):
            require_current_namespace('frozen-source')

    def test_rejects_old_jni_namespace_even_if_application_id_matches(self):
        with self.assertRaisesRegex(ValueError, 'full current-source build'):
            self.check('namespace = "app.legacyviewer"\napplicationId = "app.grandvisor"',
                       'namespace = "app.grandvisor"\napplicationId = "app.grandvisor"')

    def test_accepts_same_identity(self):
        source = 'namespace = "app.grandvisor"\napplicationId = "app.grandvisor"'
        self.check(source, source)

    def test_rejects_old_app_id_even_if_jni_namespace_matches(self):
        with self.assertRaisesRegex(ValueError, 'cannot be reused'):
            self.check('namespace = "app.grandvisor"\napplicationId = "app.legacyviewer_custom"',
                       'namespace = "app.grandvisor"\napplicationId = "app.grandvisor"')

    def test_rejects_pitlane_identity(self):
        with self.assertRaisesRegex(ValueError, "full current-source build"):
            self.check('namespace = "app.pitlane"\napplicationId = "app.pitlane_custom"',
                       'namespace = "app.grandvisor"\napplicationId = "app.grandvisor"')
