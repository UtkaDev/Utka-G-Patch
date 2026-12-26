import unittest
from pathlib import Path

class GooglePlayServicesScopeTest(unittest.TestCase):
    def test_google_play_services_not_in_hook_scope(self):
        main = Path(__file__).resolve().parents[1] / "app/src/main"
        scope = (main / "resources/META-INF/xposed/scope.list").read_text().splitlines()
        self.assertNotIn("com.google.android.gms", scope)
        self.assertFalse((main / "java/dev/utkats/QuickShare.java").exists())
        self.assertNotIn("com.google.android.gms.settings.SHARING", (main / "AndroidManifest.xml").read_text())
