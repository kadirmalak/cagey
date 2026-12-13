import io
import json
import os
from pathlib import Path
import select
import socket
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch


BRIDGE = Path(__file__).resolve().parents[1] / "cagey_bridge.py"
FAKE_CODEX = Path(__file__).with_name("fake_codex_app_server.py")

sys.path.insert(0, str(BRIDGE.parent))

import cagey_bridge as bridge


class CodexBridgeTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.workspace = self.root / "workspace"
        self.workspace.mkdir()
        self.socket = self.root / "codex.sock"
        self.calls_file = self.root / "calls.jsonl"
        self.fake = self.root / "codex"
        self.fake.write_text(f"#!{sys.executable}\n" + FAKE_CODEX.read_text(), encoding="utf-8")
        self.fake.chmod(0o700)
        self.env = {**os.environ, "CODEX_BIN": str(self.fake), "FAKE_CODEX_CALLS": str(self.calls_file)}
        self.env.pop("FAKE_CODEX_UNAUTHENTICATED", None)
        self.cmd = [sys.executable, str(BRIDGE), "--adapter", "codex", "--socket", str(self.socket)]

    def start_daemon(self):
        proc = subprocess.Popen(
            [*self.cmd, "--daemon"], cwd=self.workspace, env=self.env, stdout=subprocess.DEVNULL,
        )
        self.addCleanup(self.stop_process, proc)
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline and proc.poll() is None:
            with socket.socket(socket.AF_UNIX) as probe:
                try:
                    probe.connect(str(self.socket))
                    return proc
                except (FileNotFoundError, ConnectionRefusedError):
                    time.sleep(0.01)
        self.fail(f"Bridge daemon did not listen on its socket (exit status {proc.poll()}).")

    @staticmethod
    def stop_process(proc):
        if proc.poll() is None:
            proc.terminate()
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait(timeout=5)

    def request(self, prompt, **fields):
        resp = subprocess.run(
            self.cmd, input=json.dumps({"prompt": prompt, **fields}) + "\n", text=True,
            capture_output=True, timeout=8, cwd=self.workspace,
        )
        return resp.returncode, [json.loads(line) for line in resp.stdout.splitlines()]

    def calls(self, method):
        calls = (json.loads(line) for line in self.calls_file.read_text().splitlines())
        return [call.get("params") for call in calls if call["method"] == method]

    def test_first_request_starts_the_daemon(self):
        popen = subprocess.Popen
        launches = []

        def capture_daemon(cmd, **kwargs):
            daemon = popen(cmd, env=self.env, **kwargs)
            self.addCleanup(self.stop_process, daemon)
            launches.append(daemon)
            return daemon

        with patch.object(bridge.subprocess, "Popen", side_effect=capture_daemon):
            for prompt in ("first", "second"):
                stdout = io.StringIO()
                code = bridge.run_via_daemon(
                    io.StringIO(json.dumps({"prompt": prompt}) + "\n"),
                    stdout, str(self.socket), str(BRIDGE), "codex",
                )
                self.assertEqual(code, 0, stdout.getvalue())

        self.assertEqual(len(launches), 1)
        self.assertEqual(len(self.calls("initialize")), 1)
        self.assertEqual(len(self.calls("thread/start")), 1)

    def test_one_thread_streams_every_request(self):
        self.start_daemon()
        origins = []
        # The plugin sends its settings with every request.
        config = {"config": {"model": "model-from-ide", "effort": "high"}}
        for prompt, fields in (
            ("explain selection", {}),
            # The daemon already has a thread, so the plugin's stored ID is not resumed.
            ("follow-up", {"sessionId": "stored-thread"}),
            ("after clear", {}),
            ("retry follow-up", {}),
        ):
            code, events = self.request(prompt, **config, **fields)
            self.assertEqual(code, 0, events)
            self.assertEqual([e["markdown"] for e in events if e["type"] == "delta"], ["Hello ", "🌍", "\n\nDone"])
            self.assertEqual(events[-1]["type"], "done")
            self.assertEqual(events[-1]["modifiedFiles"], ["src/Old.java", "src/New.java"])
            self.assertEqual(events[-2]["type"], "session")
            origins.append(events[-2]["origin"])

        self.assertEqual(len(self.calls("initialize")), 1)
        self.assertEqual(self.calls("thread/start"), [{
            "cwd": str(self.workspace), "ephemeral": False, "sandbox": "danger-full-access",
            "approvalPolicy": "never", "model": "model-from-ide", "config": {"model_reasoning_effort": "high"},
        }])
        turns = self.calls("turn/start")
        self.assertEqual(len({turn["threadId"] for turn in turns}), 1)
        self.assertEqual(origins, ["new", "continued", "continued", "continued"])
        self.assertEqual(self.calls("thread/resume"), [])
        self.assertEqual([turn["input"][0]["text"] for turn in turns],
                         ["explain selection", "follow-up", "after clear", "retry follow-up"])

    def test_changed_settings_resume_the_same_thread(self):
        self.start_daemon()
        _, first = self.request("first", config={"model": "model-a"})

        code, events = self.request("second", config={"model": "model-b", "effort": "low"})

        # Settings apply on the next request, not only after a container restart, and keep the conversation.
        self.assertEqual(code, 0, events)
        thread = first[-2]["sessionId"]
        self.assertEqual(self.calls("thread/resume"), [{
            "cwd": str(self.workspace), "sandbox": "danger-full-access", "approvalPolicy": "never",
            "model": "model-b", "config": {"model_reasoning_effort": "low"}, "threadId": thread,
        }])
        self.assertEqual(events[-2], {"type": "session", "sessionId": thread, "origin": "continued"})

    def test_cancellation_keeps_worker_and_thread(self):
        self.start_daemon()
        with subprocess.Popen(
            [*self.cmd, "--timeout-seconds", "6"], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            cwd=self.workspace, bufsize=0,
        ) as relay:
            try:
                relay.stdin.write(b'{"prompt":"wait"}\n')
                deadline = time.monotonic() + 5
                while select.select([relay.stdout], [], [], max(0, deadline - time.monotonic()))[0]:
                    event = relay.stdout.readline()
                    self.assertTrue(event, "Bridge closed before emitting the streaming delta.")
                    if json.loads(event)["type"] == "delta":
                        break
                else:
                    self.fail("Codex did not emit a delta before cancellation.")
                relay.stdin.close()
                self.assertEqual(relay.wait(timeout=5), 130)
            finally:
                self.stop_process(relay)

        self.assertEqual(self.request("next question")[0], 0)
        turns = self.calls("turn/start")
        self.assertEqual(len(turns), 2)
        self.assertEqual(turns[0]["threadId"], turns[1]["threadId"])
        self.assertEqual(self.calls("turn/interrupt"), [{"threadId": turns[0]["threadId"], "turnId": "turn-1"}])
        self.assertEqual(len(self.calls("initialize")), 1)

    def test_worker_exit_reports_error_and_restarts_on_next_request(self):
        self.start_daemon()
        code, events = self.request("crash")
        self.assertEqual(code, 1)
        self.assertEqual([e.get("code") for e in events if e["type"] == "error"], ["CODEX_DISCONNECTED"])
        self.assertEqual(len(self.calls("turn/start")), 1)

        self.assertEqual(self.request("retry")[0], 0)
        turns = self.calls("turn/start")
        self.assertEqual(len(turns), 2)
        # The new app-server resumes the thread instead of losing the conversation.
        self.assertEqual(turns[0]["threadId"], turns[1]["threadId"])
        self.assertEqual([call["threadId"] for call in self.calls("thread/resume")], [turns[0]["threadId"]])

    def test_timeout_recycles_a_worker_that_cannot_interrupt(self):
        self.start_daemon()
        with subprocess.Popen(
            [*self.cmd, "--timeout-seconds", "1"], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            cwd=self.workspace, bufsize=0,
        ) as relay:
            try:
                relay.stdin.write(b'{"prompt":"ignore interrupt"}\n')
                self.assertEqual(relay.wait(timeout=6), 1)
                events = [json.loads(line) for line in relay.stdout]
                self.assertEqual(events[-1]["code"], "TIMEOUT")
            finally:
                self.stop_process(relay)

        self.assertEqual(self.request("next question")[0], 0)
        turns = self.calls("turn/start")
        self.assertEqual(len(turns), 2)
        self.assertEqual(turns[0]["threadId"], turns[1]["threadId"])
        self.assertEqual(len(self.calls("thread/resume")), 1)
        self.assertEqual(len(self.calls("turn/interrupt")), 1)

    def test_missing_login_has_actionable_error(self):
        self.env["FAKE_CODEX_UNAUTHENTICATED"] = "1"
        self.start_daemon()
        code, events = self.request("question")
        self.assertEqual(code, 1)
        self.assertEqual(events[-1]["code"], "CODEX_AUTH_REQUIRED")
        self.assertIn("codex login", events[-1]["message"])
        self.assertEqual(self.calls("thread/start"), [])

    def test_restart_starts_new_thread_without_stored_id(self):
        daemon = self.start_daemon()
        self.assertEqual(self.request("before restart")[0], 0)
        self.stop_process(daemon)
        self.start_daemon()
        code, events = self.request("after restart")
        self.assertEqual(code, 0)
        turns = self.calls("turn/start")
        self.assertEqual(len(turns), 2)
        self.assertNotEqual(turns[0]["threadId"], turns[1]["threadId"])
        self.assertEqual(events[-2], {"type": "session", "sessionId": turns[1]["threadId"], "origin": "new"})

    def test_restart_resumes_stored_thread(self):
        daemon = self.start_daemon()
        _, events = self.request("before restart")
        stored = events[-2]["sessionId"]
        self.stop_process(daemon)
        self.start_daemon()

        code, events = self.request("after restart", sessionId=stored)

        self.assertEqual(code, 0)
        self.assertEqual([call["threadId"] for call in self.calls("thread/resume")], [stored])
        self.assertEqual(events[-2], {"type": "session", "sessionId": stored, "origin": "resumed"})

    def test_new_conversation_starts_a_fresh_thread(self):
        self.start_daemon()
        _, first = self.request("first")

        code, events = self.request("fresh start", newConversation=True, sessionId=first[-2]["sessionId"])

        self.assertEqual(code, 0)
        self.assertEqual(len(self.calls("thread/start")), 2)
        self.assertEqual(self.calls("thread/resume"), [])
        self.assertEqual(events[-2]["origin"], "new")
        self.assertNotEqual(events[-2]["sessionId"], first[-2]["sessionId"])

    def test_unresumable_stored_thread_fails_until_cleared(self):
        # A deleted rollout must surface as an error rather than silently starting over.
        self.start_daemon()
        code, events = self.request("question", sessionId="missing-thread")
        self.assertEqual(code, 1)
        self.assertEqual(events[-1]["type"], "error")

        self.assertEqual(self.request("question", newConversation=True)[0], 0)
