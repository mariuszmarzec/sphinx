import contextlib
import importlib.util
import io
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

    def test_mock_legacy_config_preserves_fixture_without_slack_team_identity(self):
        legacy = self.legacy_config()
        legacy["slack"].pop("workspaceId")
        legacy["slack"]["workspaceName"] = "Mock workspace"
        legacy["slack"]["workspaceUrl"] = "https://mock.invalid/client/T-MOCK"
        legacy["slack"]["mockFixturePath"] = "./fixtures/mock.html"
        legacy["slack"]["workspaceId"] = "T-MOCK"
        result = MIGRATOR.migrate_document(legacy)
        self.assertEqual("mock", result["workspace"]["provider"])
        self.assertEqual("./fixtures/mock.html", result["workspace"]["fixturePath"])
        self.assertNotIn("id", result["workspace"])

    def test_malformed_legacy_intake_boolean_is_rejected(self):
        legacy = self.legacy_config()
        legacy["slack"]["includeDirectMessages"] = "false"
        with self.assertRaisesRegex(ValueError, "includeDirectMessages"):
            MIGRATOR.migrate_document(legacy)

    def test_malformed_legacy_workspace_preference_type_is_rejected(self):
        legacy = self.legacy_config()
        legacy["slack"]["leaveUnseenMessagesUnreadPreferenceConfirmed"] = "true"
        with self.assertRaisesRegex(ValueError, "leaveUnseenMessagesUnreadPreferenceConfirmed"):
            MIGRATOR.migrate_document(legacy)

    def test_workspace_id_is_extracted_from_workspace_url_when_legacy_field_is_missing(self):
        legacy = self.legacy_config()
        del legacy["slack"]["workspaceId"]
        result = MIGRATOR.migrate_document(legacy)
        self.assertEqual("T0CJ373PAR1", result["workspace"]["id"])

    def test_pruning_removes_only_legacy_slack_and_workspace_security(self):
        legacy = self.legacy_config()
        legacy["outbound"]["automation"] = {"automaticMessages": {"enabled": False}}
        pruned = MIGRATOR.prune_legacy_source(legacy)
        self.assertNotIn("slack", pruned)
        self.assertNotIn("allowlistRegex", pruned["outbound"])
        self.assertNotIn("slackNameAllowlist", pruned["outbound"])
        self.assertEqual({"automaticMessages": {"enabled": False}}, pruned["outbound"]["automation"])
        self.assertEqual(legacy["mcp"], pruned["mcp"])
        self.assertEqual(legacy["manul"], pruned["manul"])

    def test_pruning_backup_preserves_original_source(self):
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory) / "sphinx.json"
            original = self.legacy_config()
            source.write_text(json.dumps(original), encoding="utf-8")
            backup = MIGRATOR.atomic_write(source, MIGRATOR.prune_legacy_source(original), force=True)
            self.assertIsNotNone(backup)
            assert backup is not None
            self.assertEqual(original, json.loads(backup.read_text(encoding="utf-8")))
            updated = json.loads(source.read_text(encoding="utf-8"))
            self.assertNotIn("slack", updated)
            self.assertIn("mcp", updated)

    def test_prune_source_only_requires_matching_existing_workspace(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / "sphinx.json"
            destination = root / "workspace.json"
            legacy = self.legacy_config()
            source.write_text(json.dumps(legacy), encoding="utf-8")
            destination.write_text(json.dumps(MIGRATOR.migrate_document(legacy)), encoding="utf-8")

            output = io.StringIO()
            with contextlib.redirect_stdout(output):
                result = MIGRATOR.main([
                    "--source", str(source),
                    "--output", str(destination),
                    "--apply",
                    "--prune-source-only",
                ])
            self.assertEqual(0, result)
            app_config = json.loads(source.read_text(encoding="utf-8"))
            self.assertNotIn("slack", app_config)
            self.assertIn("mcp", app_config)
            backups = list(root.glob("sphinx.json.bak.*"))
            self.assertEqual(1, len(backups))
            self.assertEqual(0o600, backups[0].stat().st_mode & 0o777)

    def test_prune_source_only_refuses_mismatched_workspace_and_keeps_source(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / "sphinx.json"
            destination = root / "workspace.json"
            legacy = self.legacy_config()
            source.write_text(json.dumps(legacy), encoding="utf-8")
            destination.write_text('{"schemaVersion": 1, "workspace": {}, "intake": {}, "security": {}}', encoding="utf-8")

            output = io.StringIO()
            error_output = io.StringIO()
            with contextlib.redirect_stdout(output), contextlib.redirect_stderr(error_output):
                result = MIGRATOR.main([
                    "--source", str(source),
                    "--output", str(destination),
                    "--apply",
                    "--prune-source-only",
                ])
            self.assertEqual(2, result)
            self.assertEqual(legacy, json.loads(source.read_text(encoding="utf-8")))
            self.assertEqual([], list(root.glob("sphinx.json.bak.*")))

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
            self.assertEqual(0o600, backup.stat().st_mode & 0o777)
            self.assertEqual(1, json.loads(destination.read_text(encoding="utf-8"))["schemaVersion"])


if __name__ == "__main__":
    unittest.main()
