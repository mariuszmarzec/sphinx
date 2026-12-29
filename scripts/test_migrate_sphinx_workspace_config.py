import importlib.util
import json
import tempfile
import unittest
from pathlib import Path


SCRIPT = Path(__file__).with_name("migrate-sphinx-workspace-config.py")
SPEC = importlib.util.spec_from_file_location("sphinx_workspace_migrator", SCRIPT)
MIGRATOR = importlib.util.module_from_spec(SPEC)
assert SPEC and SPEC.loader
SPEC.loader.exec_module(MIGRATOR)


class WorkspaceConfigMigrationTest(unittest.TestCase):
    def legacy_config(self):
        return {
            "slack": {
                "workspaceName": "Sphinx Lab",
                "workspaceId": "T0CJ373PAR1",
                "workspaceUrl": "https://app.slack.com/client/T0CJ373PAR1",
                "currentUserId": "U0CJ98TCXPC",
                "profileDirectory": "/tmp/slack-profile",
                "pollIntervalMillis": 60000,
                "headless": True,
                "selectors": {"conversationItems": "BROKEN_SELECTOR"},
                "sendMessagesEnabled": True,
                "includeDirectMessages": False,
                "includeGroupDirectMessages": True,
            },
            "outbound": {
                "allowlistRegex": ["^slack://T0CJ373PAR1/channel/C123$"],
                "slackNameAllowlist": [
                    {"workspaceId": "T0CJ373PAR1", "destinationKind": "USER", "regex": "^MarcuTester$"}
                ],
            },
            "mcp": {"enabled": True, "port": 38700},
            "manul": {"shellExecutable": "zsh"},
        }

    def test_migration_keeps_workspace_and_security_only(self):
        result = MIGRATOR.migrate_document(self.legacy_config())
        self.assertEqual(1, result["schemaVersion"])
        self.assertEqual("T0CJ373PAR1", result["workspace"]["id"])
        self.assertEqual("/tmp/slack-profile", result["workspace"]["browserProfileDirectory"])
        self.assertFalse(result["intake"]["includeDirectMessages"])
        self.assertEqual(
            ["^slack://T0CJ373PAR1/channel/C123$"],
            result["security"]["outboundAllowlistRegex"],
        )
        self.assertEqual(1, len(result["security"]["slackNameAllowlist"]))
        serialized = json.dumps(result)
        for forbidden in ("selectors", "BROKEN_SELECTOR", "pollIntervalMillis", "headless", "sendMessagesEnabled", "mcp", "manul"):
            self.assertNotIn(forbidden, serialized)

    def test_missing_workspace_identity_is_rejected(self):
        legacy = self.legacy_config()
        del legacy["slack"]["currentUserId"]
        with self.assertRaisesRegex(ValueError, "currentUserId"):
            MIGRATOR.migrate_document(legacy)

    def test_apply_does_not_modify_source_and_sets_private_permissions(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / "sphinx.json"
            destination = root / "workspace.json"
            original = json.dumps(self.legacy_config())
            source.write_text(original, encoding="utf-8")

            document = MIGRATOR.migrate_document(json.loads(source.read_text(encoding="utf-8")))
            backup = MIGRATOR.atomic_write(destination, document, force=False)

            self.assertIsNone(backup)
            self.assertEqual(original, source.read_text(encoding="utf-8"))
            self.assertEqual(0o600, destination.stat().st_mode & 0o777)
            self.assertEqual(1, json.loads(destination.read_text(encoding="utf-8"))["schemaVersion"])

    def test_existing_destination_requires_force_and_is_backed_up(self):
        with tempfile.TemporaryDirectory() as directory:
            destination = Path(directory) / "workspace.json"
            destination.write_text('{"old": true}\n', encoding="utf-8")
            document = MIGRATOR.migrate_document(self.legacy_config())

            with self.assertRaises(FileExistsError):
                MIGRATOR.atomic_write(destination, document, force=False)

            backup = MIGRATOR.atomic_write(destination, document, force=True)
            self.assertIsNotNone(backup)
            assert backup is not None
            self.assertEqual('{"old": true}\n', backup.read_text(encoding="utf-8"))
            self.assertEqual(1, json.loads(destination.read_text(encoding="utf-8"))["schemaVersion"])


if __name__ == "__main__":
    unittest.main()
