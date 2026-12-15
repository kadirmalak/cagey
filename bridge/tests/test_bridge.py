import io
import json
import pathlib
import queue
import socket
import subprocess
import sys
import tempfile
import threading
import time
from typing import Iterator
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

import cagey_bridge as bridge


class FakeStdoutProcess:
    """Fake subprocess.Popen implementation for testing AgyAdapter without spawning agy."""

    def __init__(self, stdout_lines: list[str], stderr_text: str = "", returncode: int = 0) -> None:
        self.stdout = io.StringIO("".join(stdout_lines))
        self.stderr = io.StringIO(stderr_text)
        self._returncode = returncode
        self.terminated = False

    def wait(self, timeout: float | None = None) -> int:
        return self._returncode

    def poll(self) -> int | None:
        return self._returncode

    def terminate(self) -> None:
        self.terminated = True

    def kill(self) -> None:
        self.terminated = True


class FakeFullStderrPipeProcess:
    """Fake agy that, like a child blocked on a full stderr pipe, writes no stdout until stderr is read."""

    def __init__(self, stderr_lines: list[str], returncode: int) -> None:
        self._stderr_drained = threading.Event()
        self.stderr = self._Stderr(stderr_lines, self._stderr_drained)
        self.stdout = self._Stdout(self._stderr_drained)
        self._returncode = returncode

    class _Stderr:
        def __init__(self, lines: list[str], drained: threading.Event) -> None:
            self._lines = lines
            self._drained = drained

        def __iter__(self) -> Iterator[str]:
            yield from self._lines
            self._drained.set()

    class _Stdout:
        def __init__(self, stderr_drained: threading.Event) -> None:
            self._stderr_drained = stderr_drained

        def __iter__(self) -> Iterator[str]:
            # Timeout instead of hanging forever so a regression fails the test.
            if not self._stderr_drained.wait(timeout=5):
                raise AssertionError("deadlock: stdout read while stderr was never drained")
            return iter([])

    def wait(self, timeout: float | None = None) -> int:
        return self._returncode

    def poll(self) -> int | None:
        return self._returncode

    def terminate(self) -> None:
        pass

    def kill(self) -> None:
        pass


class FakePersistentAgyProcess:
    """Fake bidirectional subprocess.Popen for testing PersistentAgyWorker across multiple turns."""

    def __init__(self, conv_id: str = "conv-warm-1") -> None:
        self._conv_id = conv_id
        self._out_queue: queue.Queue[str | None] = queue.Queue()
        self.received_frames: list[dict[str, object]] = []
        self.terminated = False
        self._returncode: int | None = None
        self.stderr = io.StringIO("")
        self.stdin = self._FakeStdin(self)
        self.stdout = self._FakeStdout(self._out_queue)
        self._out_queue.put(json.dumps({"event": "init", "conversation_id": conv_id}) + "\n")

    class _FakeStdin:
        def __init__(self, parent: "FakePersistentAgyProcess") -> None:
            self._parent = parent

        def write(self, data: str) -> int:
            for line in data.splitlines():
                if not line.strip():
                    continue
                frame = json.loads(line)
                self._parent.received_frames.append(frame)
                turn_idx = len(self._parent.received_frames)
                self._parent._out_queue.put(
                    json.dumps(
                        {
                            "event": "step_update",
                            "step_update": {
                                "conversation_id": self._parent._conv_id,
                                "step_type": "agent_response",
                                "text_delta": f"reply-{turn_idx}",
                            },
                        }
                    )
                    + "\n"
                )
                self._parent._out_queue.put(
                    json.dumps(
                        {
                            "event": "result",
                            "result": {
                                "conversation_id": self._parent._conv_id,
                                "status": "SUCCESS",
                                "response": f"reply-{turn_idx}",
                                "duration_seconds": turn_idx * 10.0,
                            },
                        }
                    )
                    + "\n"
                )
            return len(data)

        def flush(self) -> None:
            pass

    class _FakeStdout:
        def __init__(self, q: "queue.Queue[str | None]") -> None:
            self._q = q

        def __iter__(self) -> "FakePersistentAgyProcess._FakeStdout":
            return self

        def __next__(self) -> str:
            item = self._q.get()
            if item is None:
                raise StopIteration
            return item

    def poll(self) -> int | None:
        return self._returncode

    def wait(self, timeout: float | None = None) -> int:
        return 0 if self._returncode is None else self._returncode

    def terminate(self) -> None:
        self.terminated = True
        self._returncode = 0
        self._out_queue.put(None)

    def kill(self) -> None:
        self.terminate()


class FakeStderrAgyProcess(FakePersistentAgyProcess):
    """Warm agy fake: turn 1 succeeds but writes stderr noise; turn 2 writes a stderr error and dies."""

    def __init__(self) -> None:
        super().__init__()
        self._err_queue: queue.Queue[str | None] = queue.Queue()
        self.stderr = FakePersistentAgyProcess._FakeStdout(self._err_queue)
        self.stdin = self._Stdin(self, self.stdin)

    class _Stdin:
        def __init__(self, parent: "FakeStderrAgyProcess", inner: FakePersistentAgyProcess._FakeStdin) -> None:
            self._parent = parent
            self._inner = inner

        def write(self, data: str) -> int:
            parent = self._parent
            if not parent.received_frames:
                parent._err_queue.put("turn-1 noise\n")
                return self._inner.write(data)
            parent.received_frames.append(json.loads(data))
            parent._err_queue.put("turn-2 failure\n")
            # Closing stderr lets the drain thread finish; closing stdout without a result fails the turn.
            parent._err_queue.put(None)
            parent._out_queue.put(None)
            return len(data)

        def flush(self) -> None:
            pass


class BridgeUnitTests(unittest.TestCase):
    def test_parse_request_full(self) -> None:
        raw = json.dumps(
            {
                "version": 1,
                "requestId": "req-1",
                "tool": "explain_selection",
                "prompt": "Full finalized prompt from plugin",
                "question": "Why is this synchronized?",
                "config": {
                    "model": "pro",
                    "effort": "high",
                },
                "context": {
                    "relativePath": "src/App.kt",
                    "containerWorkspacePath": "/workspace",
                    "startLine": 10,
                    "endLine": 25,
                    "language": "Kotlin",
                    "selection": "fun run() = Unit",
                    "hasUnsavedChanges": True,
                },
            }
        )
        req = bridge.parse_request(raw)
        self.assertEqual(
            req,
            bridge.BridgeRequest(
                version=1,
                request_id="req-1",
                tool="explain_selection",
                prompt="Full finalized prompt from plugin",
                question="Why is this synchronized?",
                context=bridge.CodeContext(
                    relative_path="src/App.kt",
                    container_workspace_path="/workspace",
                    start_line=10,
                    end_line=25,
                    language="Kotlin",
                    selection="fun run() = Unit",
                    has_unsaved_changes=True,
                ),
                config=bridge.AgentConfig(
                    model="pro",
                    effort="high",
                ),
            ),
        )

    def test_parse_request_rejects_bad_version(self) -> None:
        with self.assertRaises(bridge.BridgeError) as ctx:
            bridge.parse_request(json.dumps({"version": 99, "question": "hi"}))
        self.assertEqual(ctx.exception.code, "UNSUPPORTED_VERSION")

    def test_build_prompt_uses_finalized_prompt_or_question_fallback(self) -> None:
        with_prompt = bridge.BridgeRequest(
            version=1,
            request_id="r1",
            tool="explain_selection",
            prompt="Finalized prompt text from plugin",
            question="raw question",
            context=None,
        )
        self.assertEqual(bridge.build_prompt(with_prompt), "Finalized prompt text from plugin")

        question_only = bridge.BridgeRequest(
            version=1,
            request_id="r2",
            tool="explain_selection",
            prompt="",
            question="What happens if validation throws?",
            context=None,
        )
        self.assertEqual(bridge.build_prompt(question_only), "What happens if validation throws?")

    def test_build_agy_command_keeps_prompt_bound_to_p_flag(self) -> None:
        # Regression check: agy fails if another flag immediately follows -p instead of the prompt.
        cmd = bridge.build_agy_command(
            prompt="Explain this",
            env={
                "AGY_BIN": "/usr/local/bin/agy",
                "AGY_MODEL": "flash",
                "AGY_EFFORT": "medium",
                "AGY_EXTRA_ARGS": "--mode auto",
            },
        )
        self.assertEqual(
            cmd,
            [
                "/usr/local/bin/agy",
                "--output-format",
                "stream-json",
                "--disable-slash-commands",
                "--dangerously-skip-permissions",
                "--model",
                "flash",
                "--effort",
                "medium",
                "--mode",
                "auto",
                "-p",
                "Explain this",
            ],
        )

    def test_build_agy_command_request_config_overrides_env(self) -> None:
        cmd = bridge.build_agy_command(
            prompt="Explain",
            env={
                "AGY_MODEL": "flash",
                "AGY_EFFORT": "low",
                "AGY_EXTRA_ARGS": "--sandbox",
            },
            config=bridge.AgentConfig(
                model="pro",
                effort="high",
            ),
        )
        self.assertEqual(
            cmd,
            [
                "agy",
                "--output-format",
                "stream-json",
                "--disable-slash-commands",
                "--dangerously-skip-permissions",
                "--model",
                "pro",
                "--effort",
                "high",
                "--sandbox",
                "-p",
                "Explain",
            ],
        )

    def test_agy_adapter_translates_real_stream_json_fixture(self) -> None:
        # Fixtures mirror actual `agy --output-format stream-json` NDJSON output.
        agy_lines = [
            json.dumps({"event": "init", "conversation_id": "conv-abc", "init": {"cwd": "/workspace"}}) + "\n",
            json.dumps(
                {
                    "event": "step_update",
                    "step_update": {
                        "conversation_id": "conv-abc",
                        "step_index": 0,
                        "state": "DONE",
                        "step_type": "user_input",
                    },
                }
            )
            + "\n",
            json.dumps(
                {
                    "event": "step_update",
                    "step_update": {
                        "conversation_id": "conv-abc",
                        "step_index": 1,
                        "state": "ACTIVE",
                        "step_type": "grep_search",
                    },
                }
            )
            + "\n",
            json.dumps(
                {
                    "event": "step_update",
                    "step_update": {
                        "conversation_id": "conv-abc",
                        "step_index": 2,
                        "state": "ACTIVE",
                        "step_type": "agent_response",
                        "text_delta": "Hello ",
                    },
                }
            )
            + "\n",
            json.dumps(
                {
                    "event": "step_update",
                    "step_update": {
                        "conversation_id": "conv-abc",
                        "step_index": 2,
                        "state": "DONE",
                        "step_type": "agent_response",
                        "text_delta": "world",
                    },
                }
            )
            + "\n",
            json.dumps(
                {
                    "event": "result",
                    "result": {
                        "conversation_id": "conv-abc",
                        "status": "SUCCESS",
                        "response": "Hello world",
                        "duration_seconds": 1.25,
                    },
                }
            )
            + "\n",
        ]

        captured_cmd: list[str] = []

        def fake_popen(cmd: list[str], **_kwargs: object) -> FakeStdoutProcess:
            captured_cmd.extend(cmd)
            return FakeStdoutProcess(agy_lines)

        adapter = bridge.AgyAdapter(env={}, popen_factory=fake_popen)  # type: ignore[arg-type]
        req = bridge.BridgeRequest(
            version=1,
            request_id="r1",
            tool="explain_selection",
            prompt="Explain",
            question="Explain",
            context=None,
        )
        events = list(adapter.stream(req))
        self.assertEqual(
            events,
            [
                {"type": "status", "message": "Starting Antigravity..."},
                {"type": "status", "message": "Connected to Antigravity..."},
                {"type": "status", "message": "Running grep_search..."},
                {"type": "delta", "markdown": "Hello "},
                {"type": "delta", "markdown": "world"},
                {"type": "done", "durationMs": 1250, "modifiedFiles": []},
            ],
        )
        self.assertEqual(captured_cmd[-2:], ["-p", "Explain"])

    def test_agy_adapter_emits_error_from_result_event(self) -> None:
        agy_lines = [
            json.dumps(
                {
                    "event": "result",
                    "result": {
                        "conversation_id": "",
                        "status": "ERROR",
                        "error": "invalid model selection",
                        "duration_seconds": 0,
                    },
                }
            )
            + "\n"
        ]
        adapter = bridge.AgyAdapter(
            env={},
            popen_factory=lambda _cmd, **_kw: FakeStdoutProcess(agy_lines, returncode=1),  # type: ignore[arg-type]
        )
        req = bridge.BridgeRequest(1, "r2", "explain_selection", "Hi", "Hi", None)
        events = list(adapter.stream(req))
        self.assertEqual(
            events[-1],
            {"type": "error", "code": "AGENT_FAILED", "message": "invalid model selection"},
        )

    def test_agy_adapter_drains_stderr_while_reading_stdout(self) -> None:
        # Regression: stderr was read only after stdout closed, so >64 KiB of stderr deadlocked agy and the bridge.
        stderr_lines = [f"warning {i}\n" for i in range(200)]
        adapter = bridge.AgyAdapter(
            env={},
            popen_factory=lambda _cmd, **_kw: FakeFullStderrPipeProcess(stderr_lines, returncode=1),  # type: ignore[arg-type]
        )
        req = bridge.BridgeRequest(1, "r3", "explain_selection", "Hi", "Hi", None)
        events = list(adapter.stream(req))
        # The error keeps the tail of stderr, where the fatal message usually is.
        expected_detail = "\n".join(f"warning {i}" for i in range(150, 200))
        self.assertEqual(
            events[-1],
            {"type": "error", "code": "AGENT_FAILED", "message": expected_detail},
        )

    def test_run_bridge_with_mock_adapter(self) -> None:
        stdin = io.StringIO(
            json.dumps(
                {
                    "version": 1,
                    "requestId": "req-mock",
                    "tool": "explain_selection",
                    "prompt": "Explain Main.kt",
                    "question": "",
                    "context": {
                        "relativePath": "src/Main.kt",
                        "containerWorkspacePath": "/workspace",
                        "startLine": 1,
                        "endLine": 5,
                        "language": "Kotlin",
                        "selection": "fun main() {}",
                    },
                }
            )
            + "\n"
        )
        stdout = io.StringIO()
        code = bridge.run_bridge(stdin, stdout, bridge.MockAdapter())
        self.assertEqual(code, 0)
        events = [json.loads(line) for line in stdout.getvalue().splitlines()]
        self.assertEqual(events[0]["type"], "status")
        self.assertEqual(events[-1]["type"], "done")

    def test_persistent_worker_error_shows_only_current_turn_stderr(self) -> None:
        # Regression: the stderr buffer lived as long as the process, so a failed turn reported older turns' noise.
        worker = bridge.PersistentAgyWorker(
            env={},
            popen_factory=lambda _cmd, **_kw: FakeStderrAgyProcess(),  # type: ignore[arg-type]
        )
        try:
            req1 = bridge.BridgeRequest(1, "r1", "explain_selection", "First", "First", None)
            list(worker.stream_turn(req1))

            # stderr is drained on another thread; make sure turn 1's noise is buffered before turn 2 starts.
            deadline = time.monotonic() + 5
            while worker._stderr_tail.text() != "turn-1 noise":
                if time.monotonic() > deadline:
                    self.fail("turn-1 stderr was never drained")
                time.sleep(0.01)

            req2 = bridge.BridgeRequest(1, "r2", "explain_selection", "Second", "Second", None)
            events = list(worker.stream_turn(req2))
            self.assertEqual(
                events[-1],
                {"type": "error", "code": "AGENT_FAILED", "message": "turn-2 failure"},
            )
        finally:
            worker.close()

    def test_persistent_worker_keeps_one_container_conversation(self) -> None:
        # The container owns the conversation: one warm process serves every request, and a
        # restarted process (here after a config change) resumes the same session.
        spawned: list[FakePersistentAgyProcess] = []
        cmds: list[list[str]] = []

        def fake_popen(cmd: list[str], **_kwargs: object) -> FakePersistentAgyProcess:
            cmds.append(cmd)
            spawned.append(FakePersistentAgyProcess(conv_id="conv-1"))
            return spawned[-1]

        worker = bridge.PersistentAgyWorker(env={}, popen_factory=fake_popen)  # type: ignore[arg-type]
        try:
            ctx = bridge.CodeContext("README.md", "/workspace", 1, 1, "Markdown", "hi")
            req1 = bridge.BridgeRequest(1, "r1", "explain_selection", "First", "First", ctx)
            events1 = list(worker.stream_turn(req1))
            self.assertIn("--input-format", cmds[0])
            self.assertNotIn("--resume", cmds[0])
            self.assertEqual(cmds[0][-2:], ["-p", ""])
            self.assertTrue(any(ev.get("type") == "delta" and ev.get("markdown") == "reply-1" for ev in events1))

            # Follow-ups omit `context` and must still reuse the warm worker.
            req2 = bridge.BridgeRequest(1, "r2", "explain_selection", "Second", "Second", None)
            events2 = list(worker.stream_turn(req2))
            self.assertEqual(len(spawned), 1)
            self.assertEqual(len(spawned[0].received_frames), 2)
            self.assertTrue(
                any(ev.get("type") == "status" and "Sending to warm Antigravity" in str(ev.get("message")) for ev in events2)
            )

            req3 = bridge.BridgeRequest(
                1, "r3", "explain_selection", "Third", "Third", None, config=bridge.AgentConfig(model="flash"),
            )
            list(worker.stream_turn(req3))
            self.assertEqual(len(spawned), 2)
            self.assertTrue(spawned[0].terminated)
            self.assertEqual(cmds[1][cmds[1].index("--resume") + 1], "conv-1")
        finally:
            worker.close()

class DaemonSocketTests(unittest.TestCase):
    def test_daemon_rejects_requests_for_another_agent(self) -> None:
        # One container runs one agent: every adapter shares the socket, and a daemon must not
        # silently answer for a different agent after the plugin's agent setting changes.
        with tempfile.TemporaryDirectory() as root:
            sock_path = str(pathlib.Path(root) / "bridge.sock")
            script = str(pathlib.Path(bridge.__file__).resolve())
            daemon = subprocess.Popen(
                [sys.executable, script, "--daemon", "--adapter", "agy", "--socket", sock_path],
                stdout=subprocess.DEVNULL,
            )
            try:
                deadline = time.monotonic() + 5
                while True:
                    with socket.socket(socket.AF_UNIX) as probe:
                        try:
                            probe.connect(sock_path)
                            break
                        except (FileNotFoundError, ConnectionRefusedError):
                            if time.monotonic() > deadline:
                                self.fail("agy daemon did not listen on its socket")
                            time.sleep(0.01)

                for adapter in ("claude", "codex"):
                    resp = subprocess.run(
                        [sys.executable, script, "--adapter", adapter, "--socket", sock_path],
                        input=json.dumps({"version": 1, "prompt": "hi"}) + "\n",
                        capture_output=True, text=True, timeout=10,
                    )
                    self.assertEqual(resp.returncode, 1, resp.stdout)
                    self.assertEqual(json.loads(resp.stdout), {
                        "type": "error",
                        "code": "AGENT_MISMATCH",
                        "message": f"This container is running agy, not {adapter}. "
                                   "Restart the container to switch agents.",
                    })
            finally:
                daemon.terminate()
                daemon.wait(timeout=5)


if __name__ == "__main__":
    unittest.main()
