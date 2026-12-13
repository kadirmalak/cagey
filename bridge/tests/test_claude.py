import io
import json
import pathlib
import queue
import sys
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

import cagey_bridge as bridge


def _text_delta(text: str, parent: str | None = None) -> dict[str, object]:
    return {
        "type": "stream_event",
        "session_id": "sess-1",
        "parent_tool_use_id": parent,
        "event": {"type": "content_block_delta", "index": 0, "delta": {"type": "text_delta", "text": text}},
    }


def _block_start(block: dict[str, object]) -> dict[str, object]:
    return {
        "type": "stream_event",
        "session_id": "sess-1",
        "parent_tool_use_id": None,
        "event": {"type": "content_block_start", "index": 0, "content_block": block},
    }


# A trimmed copy of real `claude -p --output-format stream-json --include-partial-messages` output.
TURN_WITH_TOOL = [
    {"type": "system", "subtype": "init", "session_id": "sess-1", "tools": ["Read"]},
    {"type": "system", "subtype": "status", "status": "requesting", "session_id": "sess-1"},
    _block_start({"type": "text", "text": ""}),
    _text_delta("Let me look."),
    _block_start({"type": "tool_use", "id": "tu-1", "name": "Read", "input": {}}),
    {"type": "assistant", "session_id": "sess-1", "message": {"content": [{"type": "text", "text": "Let me look."}]}},
    # Subagent output must not leak into the main answer.
    _text_delta("subagent chatter", parent="tu-9"),
    _block_start({"type": "text", "text": ""}),
    _text_delta("It parses requests."),
    {"type": "rate_limit_event", "rate_limit_info": {"status": "allowed"}},
    {
        "type": "result",
        "subtype": "success",
        "is_error": False,
        "result": "It parses requests.",
        "session_id": "sess-1",
        "duration_ms": 1234,
    },
]


class FakePersistentClaudeProcess:
    """Fake warm `claude` that, like the real CLI, writes nothing until it receives a user message."""

    def __init__(self, session_id: str) -> None:
        self._session_id = session_id
        self._out: queue.Queue[str | None] = queue.Queue()
        self.received_frames: list[dict[str, object]] = []
        self.terminated = False
        self.stderr = io.StringIO("")
        self.stdin = self._Stdin(self)
        self.stdout = iter(self._out.get, None)

    class _Stdin:
        def __init__(self, parent: "FakePersistentClaudeProcess") -> None:
            self._parent = parent

        def write(self, data: str) -> int:
            parent = self._parent
            parent.received_frames.append(json.loads(data))
            turn = len(parent.received_frames)
            for frame in (
                {"type": "system", "subtype": "init", "session_id": parent._session_id},
                {**_text_delta(f"reply-{turn}"), "session_id": parent._session_id},
                {"type": "result", "subtype": "success", "is_error": False, "result": f"reply-{turn}",
                 "session_id": parent._session_id, "duration_ms": 5},
            ):
                parent._out.put(json.dumps(frame) + "\n")
            return len(data)

        def flush(self) -> None:
            pass

    def poll(self) -> int | None:
        return 0 if self.terminated else None

    def wait(self, timeout: float | None = None) -> int:
        return 0

    def terminate(self) -> None:
        self.terminated = True
        self._out.put(None)

    def kill(self) -> None:
        self.terminate()


class ClaudeBridgeTests(unittest.TestCase):
    def test_command_request_config_overrides_env(self) -> None:
        env = {
            "CLAUDE_BIN": "/opt/claude",
            "CLAUDE_MODEL": "env-model",
            "CLAUDE_EFFORT": "low",
            "CLAUDE_EXTRA_ARGS": "--env-flag",
        }
        config = bridge.AgentConfig(model="opus", effort="high")

        cmd = bridge.build_claude_command("-explain", env=env, config=config)

        self.assertEqual(cmd, [
            "/opt/claude", "-p", "--output-format", "stream-json", "--verbose", "--include-partial-messages",
            "--disable-slash-commands", "--dangerously-skip-permissions", "--model", "opus", "--effort", "high",
            "--env-flag", "--", "-explain",
        ])
        self.assertEqual(
            bridge.build_claude_persistent_command(conversation_id="sess-1", env={}, config=bridge.AgentConfig())[-4:],
            ["--resume", "sess-1", "--input-format", "stream-json"],
        )

    def test_parses_resume_fields(self) -> None:
        req = bridge.parse_request(json.dumps({"prompt": "hi", "sessionId": " sess-9 ", "newConversation": True}))

        self.assertEqual((req.session_id, req.new_conversation), ("sess-9", True))

    def test_translates_stream_with_tool_call(self) -> None:
        state = bridge.StreamState()
        events = [ev for raw in TURN_WITH_TOOL for ev in bridge.translate_claude_event(raw, state)]

        self.assertEqual(events, [
            {"type": "status", "message": "Connected to Claude..."},
            {"type": "delta", "markdown": "Let me look."},
            {"type": "status", "message": "Running Read..."},
            {"type": "delta", "markdown": "\n\n"},
            {"type": "delta", "markdown": "It parses requests."},
            {"type": "done", "durationMs": 1234, "modifiedFiles": []},
        ])

    def test_translates_error_result(self) -> None:
        events = bridge.translate_claude_event(
            {"type": "result", "subtype": "error_during_execution", "is_error": True,
             "errors": ["model not found"], "session_id": "sess-1"},
            bridge.StreamState(),
        )

        self.assertEqual(events, [{"type": "error", "code": "AGENT_FAILED", "message": "model not found"}])

    def test_one_shot_adapter_falls_back_to_result_text(self) -> None:
        # Without partial messages the final `result` text is the only answer.
        lines = [
            json.dumps({"type": "system", "subtype": "init", "session_id": "sess-2"}) + "\n",
            json.dumps({"type": "result", "subtype": "success", "is_error": False, "result": "Done.",
                        "session_id": "sess-2", "duration_ms": 7}) + "\n",
        ]

        class FakeOneShotProcess:
            stdout = io.StringIO("".join(lines))
            stderr = io.StringIO("")

            def wait(self, timeout: float | None = None) -> int:
                return 0

            def poll(self) -> int:
                return 0

        adapter = bridge.ClaudeAdapter(env={}, popen_factory=lambda _cmd, **_kw: FakeOneShotProcess())  # type: ignore[arg-type]
        req = bridge.BridgeRequest(1, "r1", "explain_selection", "Explain", "", None)

        self.assertEqual(list(adapter.stream(req)), [
            {"type": "status", "message": "Starting Claude..."},
            {"type": "status", "message": "Connected to Claude..."},
            {"type": "delta", "markdown": "Done."},
            {"type": "done", "durationMs": 7, "modifiedFiles": []},
        ])

    def test_persistent_worker_reuses_process_without_waiting_for_init(self) -> None:
        # Regression guard: waiting for an init frame at startup, as agy does, would hang Claude forever.
        spawned: list[FakePersistentClaudeProcess] = []

        def fake_popen(_cmd: list[str], **_kwargs: object) -> FakePersistentClaudeProcess:
            spawned.append(FakePersistentClaudeProcess(session_id=f"sess-{len(spawned) + 1}"))
            return spawned[-1]

        worker = bridge.PersistentClaudeWorker(env={}, popen_factory=fake_popen)  # type: ignore[arg-type]
        try:
            req1 = bridge.BridgeRequest(1, "r1", "explain_selection", "First", "", None)
            events1 = list(worker.stream_turn(req1))
            req2 = bridge.BridgeRequest(1, "r2", "explain_selection", "Second", "", None)
            events2 = list(worker.stream_turn(req2))
        finally:
            worker.close()

        self.assertEqual(len(spawned), 1)
        self.assertEqual(spawned[0].received_frames, [
            {"type": "user", "message": {"role": "user", "content": "First"}},
            {"type": "user", "message": {"role": "user", "content": "Second"}},
        ])
        self.assertEqual(events1[0], {"type": "status", "message": "Starting warm Claude session..."})
        self.assertEqual(events2[0], {"type": "status", "message": "Sending to warm Claude session..."})
        self.assertIn({"type": "delta", "markdown": "reply-2"}, events2)
        self.assertEqual(events1[-2], {"type": "session", "sessionId": "sess-1", "origin": "new"})
        self.assertEqual(events2[-2], {"type": "session", "sessionId": "sess-1", "origin": "continued"})

    def test_fresh_worker_resumes_stored_session_and_new_conversation_drops_it(self) -> None:
        commands: list[list[str]] = []

        def fake_popen(cmd: list[str], **_kwargs: object) -> FakePersistentClaudeProcess:
            commands.append(cmd)
            # Like the real CLI, a resumed process keeps the resumed session ID.
            resumed = cmd[cmd.index("--resume") + 1] if "--resume" in cmd else None
            return FakePersistentClaudeProcess(session_id=resumed or f"sess-{len(commands)}")

        worker = bridge.PersistentClaudeWorker(env={}, popen_factory=fake_popen)  # type: ignore[arg-type]
        try:
            resumed = list(worker.stream_turn(bridge.BridgeRequest(
                1, "r1", "explain_selection", "Again", "", None, session_id="stored",
            )))
            fresh = list(worker.stream_turn(bridge.BridgeRequest(
                1, "r2", "explain_selection", "Start over", "", None, session_id="stored", new_conversation=True,
            )))
        finally:
            worker.close()

        self.assertIn("--resume", commands[0])
        self.assertEqual(commands[0][commands[0].index("--resume") + 1], "stored")
        self.assertEqual(resumed[-2], {"type": "session", "sessionId": "stored", "origin": "resumed"})
        self.assertNotIn("--resume", commands[1])
        self.assertEqual(fresh[-2], {"type": "session", "sessionId": "sess-2", "origin": "new"})


if __name__ == "__main__":
    unittest.main()
