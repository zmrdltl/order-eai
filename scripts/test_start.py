"""개인 설정과 외부 서버를 사용하지 않고 실행 스크립트의 입출력을 검사한다."""
import base64
from contextlib import redirect_stdout
from io import StringIO
import json
import os
from pathlib import Path
import runpy
import shutil
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
XML = (ROOT / "scripts/orders.xml").read_bytes()
TARGETS = """ORDER_EAI_MODE=issued
ORDER_EAI_ORDERS_TARGET=localhost:1521/orders
ORDER_EAI_SHIPPING_TARGET=localhost:1521/shipping
ORDER_EAI_FTP_TARGET=localhost:2121
"""
NAME = "ORDER_EAI_APPLICANT_NAME=가상담당자\n"
PHONE = "ORDER_EAI_APPLICANT_PHONE=sample-input\n"


class StartTest(unittest.TestCase):
    def setUp(self):
        work = TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name).resolve()
        self.local = self.root / "local"
        self.local.mkdir()
        self.home = self.root / "home"
        self.sample = self.home / "Postman/files/order-eai-issued.xml"
        self.response = self.local / "access-response.json"
        self.response.write_text(json.dumps({"SAMPLE_DATA": base64.b64encode(XML).decode()}))
        self.config = self.root / ".env.local"
        self.config.write_text(TARGETS + NAME + PHONE)
        self.config.chmod(0o600)
        script = shutil.copy(ROOT / "start", self.root)
        self.main = runpy.run_path(script)["main"]
        self.addCleanup(os.umask, os.umask(0o077))
        self.addCleanup(os.chdir, Path.cwd())
        self.output = StringIO()

    def launch(self, *args):
        original = self.response.read_bytes() if self.response.exists() else None
        with (
            patch.object(sys, "argv", ["start", *args]),
            redirect_stdout(self.output),
            patch.dict(os.environ, {"ORDER_EAI_APPLICANT_PHONE": "inherited"}, clear=True),
            patch.object(Path, "home", return_value=self.home),
            patch("subprocess.run") as self.build,
            patch("subprocess.Popen") as self.process,
            patch("os.execve", side_effect=SystemExit(0)) as self.embedded,
            patch("signal.signal"),
        ):
            self.build.side_effect = lambda *_, env, **kwargs: self.assertEqual({}, env)
            app = self.process.return_value.__enter__.return_value
            app.returncode = 0
            app.communicate.side_effect = self.on_input
            with self.assertRaises(SystemExit) as stopped:
                self.main()
            if self.process.called:
                app.communicate.assert_called_once_with(bytes([len(b"sample-input")]) + b"sample-input" + original)
            return stopped.exception.code

    def on_input(self, data):
        self.assertEqual(XML, self.sample.read_bytes())
        self.assertEqual(0o600, self.sample.stat().st_mode & 0o777)

    def test_postman_reads_relative_body_only_while_running(self):
        directory = self.sample.parent
        directory.mkdir(parents=True)

        def read_body(data):
            os.chdir(directory)
            self.assertEqual(XML, Path("order-eai-issued.xml").read_bytes())
            self.assertFalse((self.local / self.sample.name).exists())
            self.sample.unlink()
            self.sample.write_bytes(b"replacement")

        self.on_input = read_body
        self.assertEqual(0, self.launch())
        self.assertEqual(b"replacement", self.sample.read_bytes())

    def test_postman_link_cannot_redirect_xml(self):
        self.sample.parent.parent.mkdir(parents=True)
        self.sample.parent.symlink_to(self.local)
        self.assertIn("Postman", self.launch())
        self.process.assert_not_called()
        self.assertFalse(self.sample.exists())

    def test_settings_reach_only_the_app_and_phone_uses_stdin(self):
        self.assertEqual(0, self.launch())
        self.build.assert_called_once()
        command = self.process.call_args.args[0]
        options = self.process.call_args.kwargs
        self.assertEqual("--connect", command[-1])
        self.assertEqual(subprocess.PIPE, options["stdin"])
        self.assertEqual("가상담당자", options["env"]["ORDER_EAI_APPLICANT_NAME"])
        self.assertNotIn("ORDER_EAI_APPLICANT_PHONE", options["env"])
        self.assertNotIn("sample-input", str(command) + self.output.getvalue())
        self.assertFalse(self.sample.exists())

    def test_check_prompts_only_for_missing_phone_and_skips_xml_file(self):
        self.config.unlink()
        self.on_input = lambda data: self.assertFalse(self.sample.exists())
        with (
            patch("sys.stdin.isatty", return_value=True),
            patch("getpass.getpass", return_value="sample-input") as prompt,
        ):
            self.assertEqual(0, self.launch("check"))
        prompt.assert_called_once()
        self.assertEqual("--check-settings", self.process.call_args.args[0][-1])
        self.assertFalse(self.config.exists())

    def test_unpadded_sample_works_in_both_modes(self):
        encoded = base64.b64encode(XML).decode().rstrip("=")
        self.assertNotEqual(0, len(encoded) % 4)
        self.response.write_text(json.dumps({"SAMPLE_DATA": encoded}))
        with patch.object(self, "on_input", lambda data: self.assertFalse(self.sample.exists())):
            self.assertEqual(0, self.launch("check"))
        self.assertEqual(0, self.launch())
        self.assertFalse(self.sample.exists())

    def test_malformed_sample_stops_both_modes_before_build(self):
        for value in ("AQ=", "A", "AAAA=", "A!AA", "", 42):
            self.response.write_text(json.dumps({"SAMPLE_DATA": value}))
            for args in ([], ["check"]):
                with self.subTest(value=value, args=args):
                    self.assertIn("XML", self.launch(*args))
                    self.build.assert_not_called()
                    self.process.assert_not_called()
                    self.assertFalse(self.sample.exists())

    def test_replacing_the_response_during_the_prompt_cannot_mix_inputs(self):
        self.config.write_text(TARGETS + NAME)

        def replace_response(_):
            self.response.write_text(json.dumps({"SAMPLE_DATA": "YQ=="}))
            return "sample-input"

        with patch("sys.stdin.isatty", return_value=True), patch("getpass.getpass", side_effect=replace_response):
            self.assertEqual(0, self.launch())
        self.assertNotIn("ORDER_EAI_RESPONSE_FILE", self.process.call_args.kwargs["env"])
        self.assertFalse(self.sample.exists())

    def test_missing_name_is_prompted_once_and_never_saved(self):
        self.config.write_text(TARGETS + PHONE)
        with (
            patch("sys.stdin.isatty", return_value=True),
            patch("getpass.getpass", return_value="가상담당자") as prompt,
        ):
            self.assertEqual(0, self.launch())
        prompt.assert_called_once()
        self.assertEqual(TARGETS + PHONE, self.config.read_text())

    def test_incomplete_or_unsafe_settings_stop_before_build(self):
        self.config.unlink()
        self.assertIn(".env.local", self.launch())
        self.build.assert_not_called()
        self.config.write_text(TARGETS + PHONE)
        self.config.chmod(0o644)
        self.assertIn("chmod 600", self.launch())
        self.build.assert_not_called()
        self.config.write_text("ORDER_EAI_MODE=issued\n")
        self.assertIn("ORDERS_TARGET", self.launch())
        self.build.assert_not_called()

    def test_interruption_removes_only_the_xml_created_by_this_run(self):
        def interrupt(data):
            self.assertEqual(XML, self.sample.read_bytes())
            raise KeyboardInterrupt

        self.on_input = interrupt
        with self.assertRaises(KeyboardInterrupt):
            self.launch()
        self.assertFalse(self.sample.exists())
        self.sample.write_bytes(b"existing")
        with self.assertRaises(FileExistsError):
            self.launch()
        self.process.assert_not_called()
        self.assertEqual(b"existing", self.sample.read_bytes())

    def test_response_requires_explicit_mode_before_starting(self):
        self.config.write_text("ORDER_EAI_PERIOD=5\n")
        self.assertIn("ORDER_EAI_MODE", str(self.launch()))
        self.build.assert_not_called()
        self.embedded.assert_not_called()
        self.config.write_text("ORDER_EAI_MODE=embedded\n")
        self.assertEqual(0, self.launch())
        self.embedded.assert_called_once()

    def test_clean_checkout_uses_embedded_storage(self):
        self.config.unlink()
        self.response.unlink()
        self.assertEqual(0, self.launch())
        self.embedded.assert_called_once()
        self.process.assert_not_called()


if __name__ == "__main__":
    unittest.main()
