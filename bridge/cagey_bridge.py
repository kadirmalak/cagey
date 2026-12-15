#!/usr/bin/env python3
"""NDJSON bridge between the IntelliJ Cagey plugin and agents inside Docker.

Reads one v1 JSON request from stdin and streams normalized v1 NDJSON events
(`status`, `delta`, `done`, `error`) to stdout.

The `agy`, `claude` and `codex` adapters reuse a warm process through a local Unix socket.
"""

from __future__ import annotations

import abc
import argparse
from collections import deque
from contextlib import closing
from dataclasses import dataclass, field
import fcntl
import hashlib
import json
import os
import select
import shlex
import signal
import socket
import stat
import subprocess
import sys
import threading
import time
from typing import Any, BinaryIO, Callable, Iterable, Iterator, TextIO

PROTOCOL_VERSION = 1
DEFAULT_CODEX_TIMEOUT_SECONDS = 180
CODEX_INTERRUPT_GRACE_SECONDS = 2
STDERR_TAIL_LINES = 50
# After the agent exits, give the drain thread a moment to read the last stderr lines.
STDERR_TAIL_WAIT_SECONDS = 1.0


@dataclass(frozen=True)
class CodeContext:
    relative_path: str
    container_workspace_path: str
    start_line: int
    end_line: int
    language: str
    selection: str
    has_unsaved_changes: bool = False


@dataclass(frozen=True)
class AgentConfig:
    model: str = ""
    effort: str = ""


@dataclass(frozen=True)
class BridgeRequest:
    version: int
    request_id: str
    tool: str
    prompt: str
    question: str
    context: CodeContext | None
    config: AgentConfig = field(default_factory=AgentConfig)
    # The plugin's stored conversation for this agent. Resumed only when the daemon has no conversation yet.
    session_id: str = ""
    # Drop the current conversation and start a fresh one with this request.
    new_conversation: bool = False


@dataclass
class StreamState:
    # The agent's own session ID. The bridge resumes it after a restart and reports it to the plugin.
    conversation_id: str | None = None
    emitted_text: bool = False
    started_at: float = field(default_factory=time.monotonic)


def session_event(session_id: str, origin: str) -> dict[str, Any]:
    """Tell the plugin which conversation answered: `new`, `resumed` from its stored ID, or `continued`."""
    return {"type": "session", "sessionId": session_id, "origin": origin}


class BridgeError(Exception):
    def __init__(self, code: str, message: str) -> None:
        super().__init__(message)
        self.code = code
        self.message = message


def parse_request(raw_line: str) -> BridgeRequest:
    if not raw_line or not raw_line.strip():
        raise BridgeError("INVALID_REQUEST", "Empty request on stdin.")

    try:
        payload = json.loads(raw_line)
    except json.JSONDecodeError as ex:
        raise BridgeError("INVALID_REQUEST", f"Malformed JSON request: {ex}") from ex

    if not isinstance(payload, dict):
        raise BridgeError("INVALID_REQUEST", "Request must be a JSON object.")

    version = payload.get("version", PROTOCOL_VERSION)
    if version != PROTOCOL_VERSION:
        raise BridgeError(
            "UNSUPPORTED_VERSION",
            f"Unsupported protocol version {version}; expected {PROTOCOL_VERSION}.",
        )

    tool = str(payload.get("tool") or "explain_selection").strip()
    request_id = str(payload.get("requestId") or "")
    prompt = str(payload.get("prompt") or "").strip()
    question = str(payload.get("question") or "").strip()

    ctx: CodeContext | None = None
    raw_ctx = payload.get("context")
    if isinstance(raw_ctx, dict):
        ctx = CodeContext(
            relative_path=str(raw_ctx.get("relativePath") or ""),
            container_workspace_path=str(raw_ctx.get("containerWorkspacePath") or "/workspace"),
            start_line=int(raw_ctx.get("startLine") or 1),
            end_line=int(raw_ctx.get("endLine") or 1),
            language=str(raw_ctx.get("language") or ""),
            selection=str(raw_ctx.get("selection") or ""),
            has_unsaved_changes=bool(raw_ctx.get("hasUnsavedChanges", False)),
        )

    if not prompt and not question:
        raise BridgeError("INVALID_REQUEST", "Request must include 'prompt' (or 'question').")

    config = AgentConfig()
    raw_cfg = payload.get("config")
    if isinstance(raw_cfg, dict):
        config = AgentConfig(
            model=str(raw_cfg.get("model") or "").strip(),
            effort=str(raw_cfg.get("effort") or "").strip(),
        )

    return BridgeRequest(
        version=version,
        request_id=request_id,
        tool=tool,
        prompt=prompt,
        question=question,
        context=ctx,
        config=config,
        session_id=str(payload.get("sessionId") or "").strip(),
        new_conversation=payload.get("newConversation") is True,
    )


def build_prompt(req: BridgeRequest) -> str:
    # Finalized prompt is built in the IntelliJ plugin so the bridge stays prompt-agnostic.
    if req.prompt:
        return req.prompt
    if req.question:
        return req.question
    raise BridgeError("INVALID_REQUEST", "Request must include 'prompt' (or 'question').")


def build_agy_command(
    prompt: str,
    env: dict[str, str] | None = None,
    config: AgentConfig | None = None,
) -> list[str]:
    cmd = _build_agy_base_flags(env=env, config=config, conversation_id=None)
    # Attach the prompt directly to -p at the end so agy never mistakes another flag for the prompt.
    cmd.extend(["-p", prompt])
    return cmd


def build_agy_persistent_command(
    conversation_id: str | None = None,
    env: dict[str, str] | None = None,
    config: AgentConfig | None = None,
) -> list[str]:
    cmd = _build_agy_base_flags(env=env, config=config, conversation_id=conversation_id)
    cmd.extend(["--input-format", "stream-json", "-p", ""])
    return cmd


def _build_agy_base_flags(
    env: dict[str, str] | None,
    config: AgentConfig | None,
    conversation_id: str | None,
) -> list[str]:
    cfg = env if env is not None else os.environ
    req_cfg = config if config is not None else AgentConfig()
    agy_bin = cfg.get("AGY_BIN", "agy").strip() or "agy"
    cmd = [
        agy_bin,
        "--output-format",
        "stream-json",
        "--disable-slash-commands",
        # Headless: nobody can approve a tool call. The container is the sandbox.
        "--dangerously-skip-permissions",
    ]

    # Explicit request config from plugin settings overrides container env vars.
    model = req_cfg.model or cfg.get("AGY_MODEL", "").strip()
    if model:
        cmd.extend(["--model", model])

    effort = req_cfg.effort or cfg.get("AGY_EFFORT", "").strip()
    if effort:
        cmd.extend(["--effort", effort])

    if conversation_id:
        cmd.extend(["--resume", conversation_id])

    extra_args = cfg.get("AGY_EXTRA_ARGS", "").strip()
    if extra_args:
        cmd.extend(shlex.split(extra_args))

    return cmd


def _format_step_status(step: dict[str, Any]) -> str | None:
    step_type = str(step.get("step_type") or "").strip()
    if not step_type or step_type in ("user_input", "agent_response"):
        return None
    tool_name = str(step.get("tool_name") or step_type).strip()
    state = str(step.get("state") or "").upper()
    # Emit progress once when a step starts; skip redundant DONE status updates.
    if state == "DONE":
        return None
    return f"Running {tool_name}..."


def translate_agy_event(
    raw_event: dict[str, Any],
    state: StreamState,
    use_elapsed_duration: bool = False,
) -> list[dict[str, Any]]:
    event_kind = raw_event.get("event")

    if event_kind == "init":
        conv_id = raw_event.get("conversation_id")
        if conv_id:
            state.conversation_id = str(conv_id)
        return [{"type": "status", "message": "Connected to Antigravity..."}]

    if event_kind == "step_update":
        step = raw_event.get("step_update")
        if not isinstance(step, dict):
            return []

        conv_id = step.get("conversation_id")
        if conv_id:
            state.conversation_id = str(conv_id)

        step_type = step.get("step_type")
        if step_type == "agent_response":
            delta = step.get("text_delta")
            if isinstance(delta, str) and delta:
                state.emitted_text = True
                return [{"type": "delta", "markdown": delta}]
            return []

        status_msg = _format_step_status(step)
        if status_msg:
            return [{"type": "status", "message": status_msg}]
        return []

    if event_kind == "result":
        res = raw_event.get("result")
        if not isinstance(res, dict):
            return []

        conv_id = res.get("conversation_id")
        if conv_id:
            state.conversation_id = str(conv_id)
        status = str(res.get("status") or "").upper()
        if status and status != "SUCCESS":
            err_msg = str(res.get("error") or f"Antigravity finished with status {status}")
            return [{"type": "error", "code": "AGENT_FAILED", "message": err_msg}]

        events: list[dict[str, Any]] = []
        final_response = res.get("response")
        if not state.emitted_text and isinstance(final_response, str) and final_response:
            state.emitted_text = True
            events.append({"type": "delta", "markdown": final_response})

        # In persistent stream-json sessions, agy reports cumulative duration_seconds across turns,
        # so measure per-turn elapsed time locally instead.
        duration_sec = res.get("duration_seconds")
        if not use_elapsed_duration and isinstance(duration_sec, (int, float)):
            duration_ms = int(duration_sec * 1000)
        else:
            duration_ms = int((time.monotonic() - state.started_at) * 1000)

        events.append({"type": "done", "durationMs": duration_ms, "modifiedFiles": []})
        return events

    return []


def build_claude_command(
    prompt: str,
    env: dict[str, str] | None = None,
    config: AgentConfig | None = None,
) -> list[str]:
    cmd = _build_claude_base_flags(env=env, config=config, conversation_id=None)
    # `--` keeps a prompt that starts with a dash from being parsed as a flag.
    cmd.extend(["--", prompt])
    return cmd


def build_claude_persistent_command(
    conversation_id: str | None = None,
    env: dict[str, str] | None = None,
    config: AgentConfig | None = None,
) -> list[str]:
    cmd = _build_claude_base_flags(env=env, config=config, conversation_id=conversation_id)
    cmd.extend(["--input-format", "stream-json"])
    return cmd


def _build_claude_base_flags(
    env: dict[str, str] | None,
    config: AgentConfig | None,
    conversation_id: str | None,
) -> list[str]:
    cfg = env if env is not None else os.environ
    req_cfg = config if config is not None else AgentConfig()
    claude_bin = cfg.get("CLAUDE_BIN", "claude").strip() or "claude"
    # stream-json output requires --verbose in print mode; partial messages give token-level deltas.
    cmd = [
        claude_bin,
        "-p",
        "--output-format",
        "stream-json",
        "--verbose",
        "--include-partial-messages",
        "--disable-slash-commands",
        # Headless: nobody can approve a tool call. The container is the sandbox.
        "--dangerously-skip-permissions",
    ]

    # Explicit request config from plugin settings overrides container env vars.
    model = req_cfg.model or cfg.get("CLAUDE_MODEL", "").strip()
    if model:
        cmd.extend(["--model", model])

    effort = req_cfg.effort or cfg.get("CLAUDE_EFFORT", "").strip()
    if effort:
        cmd.extend(["--effort", effort])

    if conversation_id:
        cmd.extend(["--resume", conversation_id])

    extra_args = cfg.get("CLAUDE_EXTRA_ARGS", "").strip()
    if extra_args:
        cmd.extend(shlex.split(extra_args))

    return cmd


def translate_claude_event(
    raw_event: dict[str, Any],
    state: StreamState,
    use_elapsed_duration: bool = False,
) -> list[dict[str, Any]]:
    session_id = raw_event.get("session_id")
    if session_id:
        state.conversation_id = str(session_id)
    # Subagent output carries a parent tool ID; only the main conversation is shown.
    if raw_event.get("parent_tool_use_id"):
        return []

    event_kind = raw_event.get("type")
    if event_kind == "system" and raw_event.get("subtype") == "init":
        return [{"type": "status", "message": "Connected to Claude..."}]

    if event_kind == "stream_event":
        event = raw_event.get("event")
        if not isinstance(event, dict):
            return []
        if event.get("type") == "content_block_start":
            block = event.get("content_block") or {}
            if block.get("type") == "tool_use":
                return [{"type": "status", "message": f"Running {block.get('name') or 'tool'}..."}]
            if block.get("type") == "text" and state.emitted_text:
                # Text blocks around tool calls are separate paragraphs; keep them apart in Markdown.
                return [{"type": "delta", "markdown": "\n\n"}]
            return []
        if event.get("type") == "content_block_delta":
            delta = event.get("delta") or {}
            text = delta.get("text")
            if delta.get("type") == "text_delta" and isinstance(text, str) and text:
                state.emitted_text = True
                return [{"type": "delta", "markdown": text}]
        return []

    if event_kind == "result":
        if raw_event.get("is_error") or raw_event.get("subtype") != "success":
            errors = raw_event.get("errors")
            detail = raw_event.get("result") or (
                "; ".join(str(e) for e in errors) if isinstance(errors, list) and errors else ""
            )
            message = str(detail or f"Claude finished with {raw_event.get('subtype') or 'an error'}")
            return [{"type": "error", "code": "AGENT_FAILED", "message": message}]

        events: list[dict[str, Any]] = []
        final_response = raw_event.get("result")
        if not state.emitted_text and isinstance(final_response, str) and final_response:
            state.emitted_text = True
            events.append({"type": "delta", "markdown": final_response})

        duration_ms_raw = raw_event.get("duration_ms")
        if not use_elapsed_duration and isinstance(duration_ms_raw, (int, float)):
            duration_ms = int(duration_ms_raw)
        else:
            duration_ms = int((time.monotonic() - state.started_at) * 1000)

        events.append({"type": "done", "durationMs": duration_ms, "modifiedFiles": []})
        return events

    return []


class AgentAdapter(abc.ABC):
    @abc.abstractmethod
    def stream(self, req: BridgeRequest) -> Iterator[dict[str, Any]]:
        """Yield normalized v1 bridge events for the given request."""


class StreamJsonCliAdapter(AgentAdapter):
    """One-shot adapter for a CLI that prints stream-json events: spawns a fresh process per turn.

    Subclasses supply the agent's command line and event translation.
    """

    label: str

    def __init__(
        self,
        env: dict[str, str] | None = None,
        popen_factory: Callable[..., subprocess.Popen[str]] = subprocess.Popen,
    ) -> None:
        self._env = env
        self._popen_factory = popen_factory

    def stream(self, req: BridgeRequest) -> Iterator[dict[str, Any]]:
        prompt = build_prompt(req)
        cmd = self._build_command(prompt, req)
        cwd = _resolve_cwd(req)

        yield {"type": "status", "message": f"Starting {self.label}..."}

        try:
            proc = self._popen_factory(
                cmd,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                bufsize=1,
                cwd=cwd,
            )
        except FileNotFoundError as ex:
            raise BridgeError(
                "AGENT_NOT_FOUND",
                f"Could not find {self.label} executable '{cmd[0]}': {ex}",
            ) from ex
        except OSError as ex:
            raise BridgeError("AGENT_LAUNCH_FAILED", f"Failed to launch {self.label}: {ex}") from ex

        stderr_tail = StreamTail(proc.stderr)
        state = StreamState()
        emitted_terminal = False
        try:
            assert proc.stdout is not None
            for raw_line in proc.stdout:
                line = raw_line.strip()
                if not line:
                    continue
                try:
                    parsed = json.loads(line)
                except json.JSONDecodeError:
                    state.emitted_text = True
                    yield {"type": "delta", "markdown": raw_line}
                    continue

                if not isinstance(parsed, dict):
                    continue

                for ev in self._translate(parsed, state):
                    if ev.get("type") in ("done", "error"):
                        emitted_terminal = True
                    yield ev

            exit_code = proc.wait()

            if not emitted_terminal:
                if exit_code != 0:
                    detail = (
                        stderr_tail.text(STDERR_TAIL_WAIT_SECONDS)
                        or f"{self.label} exited with status {exit_code}"
                    )
                    yield {"type": "error", "code": "AGENT_FAILED", "message": detail}
                else:
                    duration_ms = int((time.monotonic() - state.started_at) * 1000)
                    yield {"type": "done", "durationMs": duration_ms, "modifiedFiles": []}
        finally:
            _terminate_process(proc)

    @abc.abstractmethod
    def _build_command(self, prompt: str, req: BridgeRequest) -> list[str]:
        """Return the command that answers `prompt` and exits."""

    @abc.abstractmethod
    def _translate(self, raw_event: dict[str, Any], state: StreamState) -> list[dict[str, Any]]:
        """Translate one CLI event into normalized bridge events."""


class PersistentStreamJsonWorker(abc.ABC):
    """Keeps one conversation for the container, served by a warm stream-json CLI process.

    The container's daemon owns the conversation. A fresh daemon resumes the request's stored session ID,
    and `newConversation` drops the current one. When the process is restarted (config change,
    cancellation, crash) it resumes the same session.
    Subclasses supply the agent's command line, user message frame, and event translation.
    """

    label: str

    def __init__(
        self,
        env: dict[str, str] | None = None,
        popen_factory: Callable[..., subprocess.Popen[str]] = subprocess.Popen,
    ) -> None:
        self._env = env
        self._popen_factory = popen_factory
        self._lock = threading.Lock()
        self._proc: subprocess.Popen[str] | None = None
        self._stderr_tail = StreamTail(None)
        self._session_key: tuple[str | None, AgentConfig] | None = None
        self._conversation_id: str | None = None
        # Outlives the process so a restarted worker continues the container's conversation.
        self._session_id: str | None = None

    def close(self) -> None:
        with self._lock:
            self._stop_locked()

    def stream_turn(self, req: BridgeRequest) -> Iterator[dict[str, Any]]:
        with self._lock:
            req_cwd = _resolve_cwd(req)
            # Follow-up requests omit `context`; preserve the running worker's cwd so we don't restart unnecessarily.
            effective_cwd = (
                req_cwd
                if req_cwd is not None
                else (self._session_key[0] if self._session_key is not None else os.getcwd())
            )
            desired_key = (effective_cwd, req.config)
            needs_restart = (
                self._proc is None
                or self._proc.poll() is not None
                or self._session_key != desired_key
            )
            if req.new_conversation:
                self._stop_locked()
                self._session_id = None
                origin = "new"
                needs_restart = True
            elif self._session_id or self._conversation_id:
                origin = "continued"
            elif req.session_id:
                # Only the plugin's stored conversation exists, e.g. after the container restarted.
                self._stop_locked()
                self._session_id = req.session_id
                origin = "resumed"
                needs_restart = True
            else:
                origin = "new"

            if needs_restart:
                # Stopping records the running session, so the new process resumes it.
                self._stop_locked()
                yield {"type": "status", "message": f"Starting warm {self.label} session..."}
                init_events = self._start_locked(
                    cwd=effective_cwd,
                    config=req.config,
                    conversation_id=self._session_id,
                )
                for ev in init_events:
                    yield ev
            else:
                yield {"type": "status", "message": f"Sending to warm {self.label} session..."}

            proc = self._proc
            if proc is None or proc.stdin is None or proc.stdout is None:
                raise BridgeError("AGENT_UNAVAILABLE", f"Warm {self.label} process is not available.")

            user_frame = self._user_frame(build_prompt(req))
            turn_state = StreamState(conversation_id=self._conversation_id)
            turn_completed = False
            # Errors from this turn should show only its own stderr, not earlier turns' noise.
            self._stderr_tail.clear()

            try:
                proc.stdin.write(json.dumps(user_frame, ensure_ascii=False) + "\n")
                proc.stdin.flush()

                for raw_line in proc.stdout:
                    line = raw_line.strip()
                    if not line:
                        continue
                    try:
                        parsed = json.loads(line)
                    except json.JSONDecodeError:
                        turn_state.emitted_text = True
                        yield {"type": "delta", "markdown": raw_line}
                        continue

                    if not isinstance(parsed, dict):
                        continue

                    events = self._translate(parsed, turn_state)
                    if turn_state.conversation_id:
                        self._conversation_id = turn_state.conversation_id
                    for ev in events:
                        if ev.get("type") in ("done", "error"):
                            turn_completed = True
                        if ev.get("type") == "done" and turn_state.conversation_id:
                            yield session_event(turn_state.conversation_id, origin)
                        yield ev

                    if self._is_result(parsed):
                        break

                if not turn_completed:
                    rc = proc.poll()
                    detail = (
                        self._stderr_tail.text(STDERR_TAIL_WAIT_SECONDS)
                        or f"{self.label} stream ended unexpectedly (code={rc})"
                    )
                    self._stop_locked()
                    yield {"type": "error", "code": "AGENT_FAILED", "message": detail}
            except BaseException:
                # If client disconnects or cancels mid-turn, recycle the worker so the next turn starts clean.
                self._stop_locked()
                raise
            finally:
                if not turn_completed:
                    self._stop_locked()

    def _start_locked(
        self,
        cwd: str | None,
        config: AgentConfig,
        conversation_id: str | None,
    ) -> list[dict[str, Any]]:
        cmd = self._build_command(conversation_id, config)
        try:
            proc = self._popen_factory(
                cmd,
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                bufsize=1,
                cwd=cwd,
            )
        except FileNotFoundError as ex:
            raise BridgeError(
                "AGENT_NOT_FOUND",
                f"Could not find {self.label} executable '{cmd[0]}': {ex}",
            ) from ex
        except OSError as ex:
            raise BridgeError("AGENT_LAUNCH_FAILED", f"Failed to launch {self.label}: {ex}") from ex

        self._proc = proc
        self._session_key = (cwd, config)
        self._conversation_id = conversation_id
        self._stderr_tail = StreamTail(proc.stderr)
        return self._await_ready(proc, conversation_id)

    @abc.abstractmethod
    def _build_command(self, conversation_id: str | None, config: AgentConfig) -> list[str]:
        """Return the command for a warm process that reads stream-json user messages from stdin."""

    @abc.abstractmethod
    def _user_frame(self, prompt: str) -> dict[str, Any]:
        """Return the stdin message that sends `prompt` as the next user turn."""

    @abc.abstractmethod
    def _translate(self, raw_event: dict[str, Any], state: StreamState) -> list[dict[str, Any]]:
        """Translate one CLI event into normalized bridge events."""

    @abc.abstractmethod
    def _is_result(self, raw_event: dict[str, Any]) -> bool:
        """Return whether `raw_event` ends the current turn."""

    def _await_ready(self, proc: subprocess.Popen[str], conversation_id: str | None) -> list[dict[str, Any]]:
        """Wait until a freshly started process can take a user turn; return events to show meanwhile."""
        return []

    def _stop_locked(self) -> None:
        if self._conversation_id:
            self._session_id = self._conversation_id
        proc = self._proc
        self._proc = None
        self._session_key = None
        self._conversation_id = None
        if proc is not None:
            _terminate_process(proc)


class AgyAdapter(StreamJsonCliAdapter):
    """One-shot agy invocation adapter (spawns a fresh agy process per turn)."""

    label = "Antigravity"

    def _build_command(self, prompt: str, req: BridgeRequest) -> list[str]:
        return build_agy_command(prompt, env=self._env, config=req.config)

    def _translate(self, raw_event: dict[str, Any], state: StreamState) -> list[dict[str, Any]]:
        return translate_agy_event(raw_event, state)


class PersistentAgyWorker(PersistentStreamJsonWorker):
    """Keeps one agy conversation for the container, served by a warm `agy --input-format stream-json` process."""

    label = "Antigravity"

    def _build_command(self, conversation_id: str | None, config: AgentConfig) -> list[str]:
        return build_agy_persistent_command(conversation_id=conversation_id, env=self._env, config=config)

    def _user_frame(self, prompt: str) -> dict[str, Any]:
        return {"event": "user", "message": {"role": "user", "content": prompt}}

    def _translate(self, raw_event: dict[str, Any], state: StreamState) -> list[dict[str, Any]]:
        return translate_agy_event(raw_event, state, use_elapsed_duration=True)

    def _is_result(self, raw_event: dict[str, Any]) -> bool:
        return raw_event.get("event") == "result"

    def _await_ready(self, proc: subprocess.Popen[str], conversation_id: str | None) -> list[dict[str, Any]]:
        # Consume up to the `init` frame so the worker is confirmed warm before sending the user turn.
        init_state = StreamState(conversation_id=conversation_id)
        emitted: list[dict[str, Any]] = []
        assert proc.stdout is not None
        for raw_line in proc.stdout:
            line = raw_line.strip()
            if not line:
                continue
            try:
                parsed = json.loads(line)
            except json.JSONDecodeError:
                continue
            if not isinstance(parsed, dict):
                continue

            events = self._translate(parsed, init_state)
            if init_state.conversation_id:
                self._conversation_id = init_state.conversation_id
            emitted.extend(events)

            event_kind = parsed.get("event")
            if event_kind == "init":
                return emitted
            if event_kind == "result":
                # agy failed before init (e.g. bad --model / --effort flag).
                self._stop_locked()
                for ev in events:
                    if ev.get("type") == "error":
                        raise BridgeError(str(ev.get("code") or "AGENT_FAILED"), str(ev.get("message") or ""))
                raise BridgeError("AGENT_FAILED", "Antigravity exited before initialization completed.")

        rc = proc.wait()
        detail = self._stderr_tail.text(STDERR_TAIL_WAIT_SECONDS) or f"Antigravity exited during startup with code {rc}"
        self._stop_locked()
        raise BridgeError("AGENT_FAILED", detail)


class ClaudeAdapter(StreamJsonCliAdapter):
    """One-shot Claude Code invocation adapter (spawns a fresh `claude -p` process per turn)."""

    label = "Claude"

    def _build_command(self, prompt: str, req: BridgeRequest) -> list[str]:
        return build_claude_command(prompt, env=self._env, config=req.config)

    def _translate(self, raw_event: dict[str, Any], state: StreamState) -> list[dict[str, Any]]:
        return translate_claude_event(raw_event, state)


class PersistentClaudeWorker(PersistentStreamJsonWorker):
    """Keeps one Claude conversation for the container, served by a warm `claude -p` process.

    Claude writes nothing until it receives the first user message, so it keeps the default
    `_await_ready`, which does not wait for an init frame.
    """

    label = "Claude"

    def _build_command(self, conversation_id: str | None, config: AgentConfig) -> list[str]:
        return build_claude_persistent_command(conversation_id=conversation_id, env=self._env, config=config)

    def _user_frame(self, prompt: str) -> dict[str, Any]:
        return {"type": "user", "message": {"role": "user", "content": prompt}}

    def _translate(self, raw_event: dict[str, Any], state: StreamState) -> list[dict[str, Any]]:
        return translate_claude_event(raw_event, state, use_elapsed_duration=True)

    def _is_result(self, raw_event: dict[str, Any]) -> bool:
        return raw_event.get("type") == "result"


class CodexTurnStopped(BridgeError):
    """The request deadline expired or its client disconnected."""


def _wait_for_codex_io(
    deadline: float,
    client: socket.socket | TextIO | None,
    reader: BinaryIO | socket.socket | None = None,
    writer: BinaryIO | socket.socket | None = None,
) -> None:
    readers = [stream for stream in (client, reader) if stream is not None]
    ready, writable, _ = select.select(
        readers, [writer] if writer is not None else [], [], max(0, deadline - time.monotonic()),
    )
    if client is not None and client in ready:
        # The request is already complete on the wire. Readability now means cancellation.
        raise CodexTurnStopped("CANCELLED", "Codex request cancelled.")
    if not (ready or writable) or time.monotonic() >= deadline:
        raise CodexTurnStopped("TIMEOUT", "Codex request timed out.")


class PersistentCodexWorker:
    """One app-server connection and one thread for the container's workspace.

    The thread is saved to the Codex home, so `codex resume` can continue it after the container stops.
    """

    def __init__(self) -> None:
        self._proc: subprocess.Popen[bytes] | None = None
        self._output = bytearray()
        self._next_id = 0
        self._thread_id: str | None = None
        self._workspace: str | None = None
        # The model and effort the thread was started or resumed with.
        self._config: AgentConfig | None = None
        # Outlives the app-server so a restarted one resumes the container's thread.
        self._last_thread_id: str | None = None

    def close(self) -> None:
        proc = self._proc
        self._proc = None
        self._output.clear()
        self._thread_id = None
        self._workspace = None
        self._config = None
        if proc is not None:
            _terminate_process(proc)
            if proc.stdin is not None:
                proc.stdin.close()
            if proc.stdout is not None:
                proc.stdout.close()

    def stream_turn(
        self,
        req: BridgeRequest,
        workspace: str,
        client: socket.socket,
        timeout_seconds: int,
    ) -> Iterator[dict[str, Any]]:
        started = time.monotonic()
        deadline = started + timeout_seconds
        turn_id: str | None = None
        turn_sent = False
        try:
            # A queued or aborted client must not start a turn after disconnecting.
            if select.select([client], [], [], 0)[0]:
                return
            if self._proc is not None and self._proc.poll() is not None:
                self.close()
            if self._proc is not None and req.config != self._config:
                # Codex takes the model and effort when a thread starts or resumes, so restart the
                # app-server and resume the same thread with the changed settings.
                self.close()
            if req.new_conversation:
                self.close()
                self._last_thread_id = None
                origin = "new"
            elif self._last_thread_id:
                origin = "continued"
            else:
                origin = "resumed" if req.session_id else "new"
            if self._proc is None:
                yield {"type": "status", "message": "Starting Codex..."}
                resume_id = self._last_thread_id or (req.session_id if origin == "resumed" else None)
                self._start(req.config, workspace, deadline, client, resume_id)
            if workspace != self._workspace:
                raise BridgeError("INVALID_CONFIG", "Restart the container to change the Codex workspace.")

            yield {"type": "status", "message": "Waiting for Codex..."}
            pending: list[dict[str, Any]] = []
            turn_sent = True
            result = self._call(
                "turn/start",
                {"threadId": self._thread_id, "input": [{"type": "text", "text": build_prompt(req)}]},
                deadline, client, pending,
            )
            turn_id = (result.get("turn") or {}).get("id")
            if not isinstance(turn_id, str) or not turn_id:
                raise BridgeError("CODEX_PROTOCOL_ERROR", "Codex did not return a turn ID.")
            for event in self._stream_events(turn_id, workspace, started, deadline, client, pending):
                if event["type"] == "done":
                    turn_sent = False
                    yield session_event(self._last_thread_id or "", origin)
                yield event
        except (CodexTurnStopped, GeneratorExit):
            # The relay can disconnect while a streamed event is being written.
            if self._thread_id is None or (turn_sent and (turn_id is None or not self._interrupt(turn_id))):
                self.close()
            raise
        except BridgeError as ex:
            if self._thread_id is None:
                # The thread could not be started or resumed; retrying the same one would fail again.
                self._last_thread_id = None
            if self._thread_id is None or ex.code in ("CODEX_DISCONNECTED", "CODEX_PROTOCOL_ERROR"):
                self.close()
            raise
        except OSError as ex:
            self.close()
            raise BridgeError("CODEX_DISCONNECTED", "The Codex app-server connection closed.") from ex

    def _start(
        self, config: AgentConfig, workspace: str, deadline: float, client: socket.socket,
        resume_id: str | None = None,
    ) -> None:
        codex_bin = os.environ.get("CODEX_BIN", "").strip() or "codex"
        try:
            self._proc = subprocess.Popen(
                [codex_bin, "app-server"],
                cwd=workspace,
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                bufsize=0,
            )
        except FileNotFoundError as ex:
            raise BridgeError("AGENT_NOT_FOUND", "Install Codex in the container or set CODEX_BIN.") from ex
        except OSError as ex:
            raise BridgeError("AGENT_LAUNCH_FAILED", "Could not start Codex in the container.") from ex

        assert self._proc.stdin is not None
        os.set_blocking(self._proc.stdin.fileno(), False)
        self._call("initialize", {
            "clientInfo": {"name": "cagey", "title": "Cagey", "version": _script_version()},
        }, deadline, client)
        self._send({"method": "initialized"}, deadline, client)
        account = self._call("account/read", {"refreshToken": False}, deadline, client)
        if account.get("requiresOpenaiAuth") and account.get("account") is None:
            raise BridgeError("CODEX_AUTH_REQUIRED", "Authenticate Codex as the container user with codex login.")

        params: dict[str, Any] = {
            "cwd": workspace,
            "sandbox": "danger-full-access",
            "approvalPolicy": "never",
        }
        if config.model:
            params["model"] = config.model
        if config.effort:
            params["config"] = {"model_reasoning_effort": config.effort}
        if resume_id:
            result = self._call("thread/resume", {**params, "threadId": resume_id}, deadline, client)
        else:
            result = self._call("thread/start", {**params, "ephemeral": False}, deadline, client)
        thread_id = (result.get("thread") or {}).get("id")
        if not isinstance(thread_id, str) or not thread_id:
            raise BridgeError("CODEX_PROTOCOL_ERROR", "Codex did not return a thread ID.")
        self._thread_id = thread_id
        self._last_thread_id = thread_id
        self._workspace = workspace
        self._config = config

    def _stream_events(
        self,
        turn_id: str,
        workspace: str,
        started: float,
        deadline: float,
        client: socket.socket,
        pending: list[dict[str, Any]],
    ) -> Iterator[dict[str, Any]]:
        shown_items = set()
        modified: dict[str, None] = {}
        pending_iter = iter(pending)
        while True:
            frame = next(pending_iter, None)
            if frame is None:
                frame = self._receive(deadline, client)
            if self._reject_server_request(frame, deadline, client):
                continue
            method = frame.get("method")
            params = frame.get("params") or {}
            if params.get("threadId") != self._thread_id:
                continue
            if method == "turn/completed":
                turn = params.get("turn") or {}
                if turn.get("id") != turn_id:
                    continue
                if turn.get("status") != "completed":
                    raise _codex_error(turn.get("error"), "Codex could not complete the turn.")
                yield {
                    "type": "done",
                    "durationMs": int((time.monotonic() - started) * 1000),
                    "modifiedFiles": list(modified),
                }
                return
            if params.get("turnId") != turn_id:
                continue
            text = None
            item_id = None
            if method == "item/agentMessage/delta":
                item_id = params.get("itemId")
                text = params.get("delta")
            elif method == "item/completed":
                item = params.get("item") or {}
                item_id = item.get("id")
                if item.get("type") == "agentMessage" and item_id not in shown_items:
                    text = item.get("text")
                if item.get("type") == "fileChange" and item.get("status") == "completed":
                    for path in _codex_modified_paths(workspace, item.get("changes") or []):
                        modified[path] = None
            if isinstance(item_id, str) and isinstance(text, str) and text:
                # Codex sends commentary and final output as distinct Markdown messages.
                prefix = "\n\n" if shown_items and item_id not in shown_items else ""
                shown_items.add(item_id)
                yield {"type": "delta", "markdown": prefix + text}

    def _interrupt(self, turn_id: str) -> bool:
        deadline = time.monotonic() + CODEX_INTERRUPT_GRACE_SECONDS
        try:
            self._next_id += 1
            self._send({
                "id": self._next_id,
                "method": "turn/interrupt",
                "params": {"threadId": self._thread_id, "turnId": turn_id},
            }, deadline, None)
            while True:
                frame = self._receive(deadline, None)
                if self._reject_server_request(frame, deadline, None):
                    continue
                params = frame.get("params") or {}
                if (frame.get("method") == "turn/completed" and params.get("threadId") == self._thread_id
                        and (params.get("turn") or {}).get("id") == turn_id):
                    return True
        except (BridgeError, OSError):
            return False

    def _call(
        self,
        method: str,
        params: dict[str, Any],
        deadline: float,
        client: socket.socket | None,
        pending: list[dict[str, Any]] | None = None,
    ) -> dict[str, Any]:
        self._next_id += 1
        request_id = self._next_id
        self._send({"id": request_id, "method": method, "params": params}, deadline, client)
        while True:
            frame = self._receive(deadline, client)
            if self._reject_server_request(frame, deadline, client):
                continue
            if frame.get("id") == request_id:
                if "error" in frame:
                    raise _codex_error(frame["error"], f"Codex rejected {method}. Check its container configuration.")
                if isinstance(frame.get("result"), dict):
                    return frame["result"]
                raise BridgeError("CODEX_PROTOCOL_ERROR", f"Invalid Codex response to {method}.")
            if pending is not None:
                pending.append(frame)

    def _reject_server_request(
        self, frame: dict[str, Any], deadline: float, client: socket.socket | None,
    ) -> bool:
        if "id" not in frame or "method" not in frame:
            return False
        self._send({
            "id": frame["id"],
            "error": {"code": -32601, "message": "Interactive client requests are unsupported."},
        }, deadline, client)
        return True

    def _send(self, frame: dict[str, Any], deadline: float, client: socket.socket | None) -> None:
        assert self._proc is not None and self._proc.stdin is not None
        stream = self._proc.stdin
        data = memoryview((json.dumps(frame, ensure_ascii=False) + "\n").encode())
        while data:
            _wait_for_codex_io(deadline, client, writer=stream)
            data = data[os.write(stream.fileno(), data):]

    def _receive(self, deadline: float, client: socket.socket | None) -> dict[str, Any]:
        assert self._proc is not None and self._proc.stdout is not None
        stream = self._proc.stdout
        while (line_end := self._output.find(b"\n")) == -1:
            _wait_for_codex_io(deadline, client, reader=stream)
            chunk = os.read(stream.fileno(), 65536)
            if not chunk:
                raise BridgeError("CODEX_DISCONNECTED", "The Codex app-server exited before the turn ended.")
            self._output.extend(chunk)
        if client is not None and select.select([client], [], [], 0)[0]:
            raise CodexTurnStopped("CANCELLED", "Codex request cancelled.")
        if time.monotonic() >= deadline:
            raise CodexTurnStopped("TIMEOUT", "Codex request timed out.")
        line = bytes(self._output[:line_end])
        del self._output[:line_end + 1]
        try:
            frame = json.loads(line)
        except (ValueError, UnicodeError) as ex:
            raise BridgeError("CODEX_PROTOCOL_ERROR", "Codex sent an invalid JSON message.") from ex
        if not isinstance(frame, dict):
            raise BridgeError("CODEX_PROTOCOL_ERROR", "Codex sent an invalid JSON message.")
        return frame


def _codex_error(error: Any, message: str) -> BridgeError:
    if isinstance(error, dict):
        info = error.get("codexErrorInfo")
        data = error.get("data") or {}
        if info == "unauthorized" or error.get("code") == 401 or (
                isinstance(data, dict) and data.get("codexErrorInfo") == "unauthorized"):
            return BridgeError("CODEX_AUTH_REQUIRED", "Authenticate Codex as the container user with codex login.")
    return BridgeError("AGENT_FAILED", message)


def _codex_modified_paths(workspace: str, changes: list[dict[str, Any]]) -> Iterator[str]:
    for change in changes:
        kind = change.get("kind") or {}
        for path in (change.get("path"), kind.get("movePath")):
            if not isinstance(path, str) or not path:
                continue
            absolute = os.path.realpath(os.path.join(workspace, path))
            if absolute != workspace and os.path.commonpath([workspace, absolute]) == workspace:
                yield os.path.relpath(absolute, workspace)


class MockAdapter(AgentAdapter):
    """Deterministic adapter for offline UI testing and integration tests."""

    def stream(self, req: BridgeRequest) -> Iterator[dict[str, Any]]:
        loc = (
            f"{req.context.relative_path}:{req.context.start_line}-{req.context.end_line}"
            if req.context and req.context.relative_path
            else "selection"
        )
        yield {"type": "status", "message": f"Inspecting {loc}..."}
        yield {
            "type": "delta",
            "markdown": f"### Summary for `{loc}`\n\n",
        }
        if req.question:
            yield {
                "type": "delta",
                "markdown": f"Question: _{req.question}_\n\n",
            }
        yield {
            "type": "delta",
            "markdown": (
                f"- Tool: `{req.tool}`\n"
                f"- Reference: `{loc}`\n"
                "- This is a mock response from `cagey_bridge.py --adapter mock`.\n"
            ),
        }
        yield {
            "type": "done",
            "durationMs": 5,
            "modifiedFiles": [],
        }


def _resolve_cwd(req: BridgeRequest) -> str | None:
    workdir = (
        req.context.container_workspace_path
        if req.context and req.context.container_workspace_path
        else None
    )
    return workdir if (workdir and os.path.isdir(workdir)) else None


class StreamTail:
    """Drains a text stream on a background thread, keeping only its last lines.

    Reading a child's stderr concurrently keeps the child from blocking on a full pipe
    while the caller is still reading its stdout.
    """

    def __init__(self, stream: Iterable[str] | None, max_lines: int = STDERR_TAIL_LINES) -> None:
        # A bounded deque keeps the end of the output, where the fatal error usually is.
        self._lines: deque[str] = deque(maxlen=max_lines)
        self._lock = threading.Lock()
        self._thread: threading.Thread | None = None
        if stream is not None:
            self._thread = threading.Thread(target=self._drain, args=(stream,), daemon=True, name="stream-tail")
            self._thread.start()

    def _drain(self, stream: Iterable[str]) -> None:
        try:
            for line in stream:
                with self._lock:
                    self._lines.append(line.rstrip())
        except Exception:
            pass

    def clear(self) -> None:
        with self._lock:
            self._lines.clear()

    def text(self, wait_seconds: float = 0.0) -> str:
        if self._thread is not None and wait_seconds > 0:
            self._thread.join(wait_seconds)
        with self._lock:
            return "\n".join(self._lines).strip()


def _terminate_process(proc: subprocess.Popen[Any]) -> None:
    if proc.poll() is not None:
        return
    try:
        proc.terminate()
        proc.wait(timeout=3)
    except Exception:
        try:
            proc.kill()
            proc.wait(timeout=2)
        except Exception:
            pass


def write_event(out: TextIO, event: dict[str, Any]) -> None:
    out.write(json.dumps(event, ensure_ascii=False) + "\n")
    out.flush()


def run_bridge(stdin: TextIO, stdout: TextIO, adapter: AgentAdapter) -> int:
    try:
        raw_line = stdin.readline()
        req = parse_request(raw_line)
        had_error = False
        for event in adapter.stream(req):
            if event.get("type") == "error":
                had_error = True
            write_event(stdout, event)
        return 1 if had_error else 0
    except BridgeError as ex:
        write_event(stdout, {"type": "error", "code": ex.code, "message": ex.message})
        return 1
    except BrokenPipeError:
        return 0
    except KeyboardInterrupt:
        write_event(stdout, {"type": "error", "code": "CANCELLED", "message": "Request cancelled."})
        return 130


def run_daemon(socket_path: str, adapter: str = "agy") -> int:
    """Serve the container's single agent conversation until the container stops.

    There is no idle timeout: exiting would lose the conversation.
    """
    lock_fd = os.open(socket_path + ".lock", os.O_CREAT | os.O_NOFOLLOW | os.O_RDWR, 0o600)
    with os.fdopen(lock_fd, "rb") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            # Another daemon owns the socket. The client will connect to it once it binds.
            return 0
        return _serve_daemon(socket_path, adapter)


def _serve_daemon(socket_path: str, adapter: str) -> int:
    if os.path.lexists(socket_path):
        os.unlink(socket_path)

    active_worker: PersistentStreamJsonWorker | PersistentCodexWorker
    if adapter == "codex":
        active_worker = PersistentCodexWorker()
    elif adapter == "claude":
        active_worker = PersistentClaudeWorker()
    else:
        active_worker = PersistentAgyWorker()
    stop_event = threading.Event()

    def _stop(_signum: int, _frame: Any) -> None:
        if adapter == "codex":
            raise KeyboardInterrupt()
        stop_event.set()

    signal.signal(signal.SIGTERM, _stop)
    signal.signal(signal.SIGINT, _stop)

    server = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    try:
        server.bind(socket_path)
        os.chmod(socket_path, 0o600)
        server.listen(8)
        server.setblocking(False)

        while not stop_event.is_set():
            # Poll so a SIGTERM-set stop_event is noticed between clients.
            readable, _, _ = select.select([server], [], [], 1.0)
            if not readable:
                continue

            conn, _ = server.accept()
            _handle_daemon_client(conn, active_worker, adapter)
    except KeyboardInterrupt:
        return 0
    finally:
        active_worker.close()
        try:
            server.close()
        except OSError:
            pass
        if os.path.exists(socket_path):
            try:
                os.unlink(socket_path)
            except OSError:
                pass
    return 0


def _handle_daemon_client(
    conn: socket.socket, worker: PersistentStreamJsonWorker | PersistentCodexWorker, adapter: str,
) -> None:
    try:
        conn.setblocking(True)
        with conn:
            rfile = conn.makefile("r", encoding="utf-8")
            wfile = conn.makefile("w", encoding="utf-8")
            try:
                raw_line = rfile.readline()
                if not raw_line:
                    return
                envelope = json.loads(raw_line)
                requested = envelope["adapter"]
                if requested != adapter:
                    # One container runs one agent; switching agents means restarting the container.
                    raise BridgeError(
                        "AGENT_MISMATCH",
                        f"This container is running {adapter}, not {requested}. "
                        "Restart the container to switch agents.",
                    )
                req = parse_request(envelope["request"])
                if isinstance(worker, PersistentCodexWorker):
                    turns = worker.stream_turn(
                        req, envelope["workspace"], conn, envelope["timeoutSeconds"],
                    )
                else:
                    turns = worker.stream_turn(req)
                with closing(turns):
                    for ev in turns:
                        write_event(wfile, ev)
            except BridgeError as ex:
                write_event(wfile, {"type": "error", "code": ex.code, "message": ex.message})
            except (ValueError, KeyError, TypeError):
                write_event(wfile, {"type": "error", "code": "INVALID_REQUEST", "message": "Invalid bridge request."})
            except (BrokenPipeError, ConnectionResetError):
                pass
            finally:
                try:
                    wfile.close()
                except OSError:
                    pass
                try:
                    rfile.close()
                except OSError:
                    pass
    except OSError:
        pass


def _connect_or_start_daemon(socket_path: str, script_path: str, adapter: str) -> socket.socket:
    sock = _try_connect_unix(socket_path)
    if sock is not None:
        return sock

    cmd = [
        sys.executable,
        script_path,
        "--daemon",
        "--adapter",
        adapter,
        "--socket",
        socket_path,
    ]
    subprocess.Popen(
        cmd,
        stdin=subprocess.DEVNULL,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
        start_new_session=True,
        close_fds=True,
    )

    deadline = time.monotonic() + 5.0
    while time.monotonic() < deadline:
        sock = _try_connect_unix(socket_path)
        if sock is not None:
            return sock
        time.sleep(0.05)

    raise BridgeError("DAEMON_START_FAILED", f"Timed out waiting for bridge daemon at {socket_path}.")


def _try_connect_unix(socket_path: str) -> socket.socket | None:
    if not os.path.exists(socket_path):
        return None
    sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    try:
        sock.settimeout(0.2)
        sock.connect(socket_path)
        sock.settimeout(None)
        return sock
    except OSError:
        sock.close()
        return None


def run_via_daemon(
    stdin: TextIO,
    stdout: TextIO,
    socket_path: str,
    script_path: str,
    adapter: str = "agy",
    timeout_seconds: int | None = None,
) -> int:
    raw_line = stdin.readline()
    if not raw_line or not raw_line.strip():
        write_event(stdout, {"type": "error", "code": "INVALID_REQUEST", "message": "Empty request on stdin."})
        return 1

    try:
        sock = _connect_or_start_daemon(socket_path, script_path, adapter)
    except BridgeError as ex:
        write_event(stdout, {"type": "error", "code": ex.code, "message": ex.message})
        return 1

    had_error = False
    try:
        with sock:
            if adapter == "codex":
                return _relay_codex(sock, stdin, stdout, raw_line, timeout_seconds)
            wfile = sock.makefile("w", encoding="utf-8")
            rfile = sock.makefile("r", encoding="utf-8")
            wfile.write(json.dumps({"adapter": adapter, "request": raw_line}) + "\n")
            wfile.flush()
            for resp_line in rfile:
                stdout.write(resp_line)
                stdout.flush()
                try:
                    parsed = json.loads(resp_line)
                    if isinstance(parsed, dict) and parsed.get("type") == "error":
                        had_error = True
                except json.JSONDecodeError:
                    pass
    except BrokenPipeError:
        return 0
    except KeyboardInterrupt:
        return 130
    except OSError as ex:
        write_event(stdout, {"type": "error", "code": "DAEMON_IO_ERROR", "message": str(ex)})
        return 1

    return 1 if had_error else 0


def _relay_codex(
    sock: socket.socket, stdin: TextIO, stdout: TextIO, raw_line: str, timeout_seconds: int | None,
) -> int:
    timeout = timeout_seconds or DEFAULT_CODEX_TIMEOUT_SECONDS
    envelope = {"adapter": "codex", "request": raw_line, "workspace": os.getcwd(), "timeoutSeconds": timeout}
    request = memoryview((json.dumps(envelope) + "\n").encode())
    deadline = time.monotonic() + timeout + CODEX_INTERRUPT_GRACE_SECONDS
    client = stdin if timeout_seconds is not None else None
    sock.setblocking(False)
    output = bytearray()
    try:
        while request:
            _wait_for_codex_io(deadline, client, writer=sock)
            request = request[sock.send(request):]
        while True:
            _wait_for_codex_io(deadline, client, reader=sock)
            chunk = sock.recv(65536)
            if not chunk:
                raise BridgeError("CODEX_DISCONNECTED", "The Codex bridge disconnected before the turn ended.")
            output.extend(chunk)
            while (line_end := output.find(b"\n")) != -1:
                line = output[:line_end + 1]
                del output[:line_end + 1]
                stdout.write(line.decode())
                stdout.flush()
                event_type = json.loads(line).get("type")
                if event_type in ("done", "error"):
                    return int(event_type == "error")
    except CodexTurnStopped as ex:
        if ex.code == "CANCELLED":
            # Closing the socket tells the daemon to interrupt the turn.
            return 130
        raise


def _daemon_socket_path() -> str:
    """The container's daemon socket, shared by every adapter so only one agent can run.

    Named after this script's content: a newer script must not talk to a daemon still running older code.
    """
    directory = f"/tmp/cagey-{os.getuid()}"
    os.makedirs(directory, mode=0o700, exist_ok=True)
    info = os.stat(directory, follow_symlinks=False)
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid() or info.st_mode & 0o077:
        raise BridgeError("INVALID_CONFIG", "The bridge needs a private runtime directory for its socket.")
    return os.path.join(directory, f"bridge-{_script_version()}.sock")


def _script_version() -> str:
    """This script's version: the start of its SHA-256, the same one the plugin names the container copy after."""
    with open(__file__, "rb") as script:
        return hashlib.sha256(script.read()).hexdigest()[:12]


def _create_adapter(name: str) -> AgentAdapter:
    if name == "agy":
        return AgyAdapter()
    if name == "claude":
        return ClaudeAdapter()
    if name == "mock":
        return MockAdapter()
    raise BridgeError("INVALID_ADAPTER", f"Unknown adapter '{name}'. Expected 'agy', 'claude' or 'mock'.")


def main(argv: Iterable[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Cagey NDJSON bridge for IntelliJ.")
    parser.add_argument(
        "--adapter",
        default=os.environ.get("CAGEY_ADAPTER", "agy"),
        choices=["agy", "claude", "codex", "mock"],
        help="Agent backend adapter (default: agy, or CAGEY_ADAPTER env var).",
    )
    parser.add_argument(
        "--daemon",
        action="store_true",
        help="Run as a persistent Unix-socket daemon keeping the agent warm.",
    )
    parser.add_argument(
        "--no-daemon",
        action="store_true",
        help="Disable the persistent warm daemon and spawn a fresh agy or Claude process per turn.",
    )
    parser.add_argument(
        "--socket",
        help="Override the local Unix socket path for the selected adapter.",
    )
    parser.add_argument(
        "--timeout-seconds",
        type=int,
        help="Codex request timeout. When set, closing stdin cancels the request.",
    )
    args = parser.parse_args(list(argv) if argv is not None else None)

    def _handle_sigterm(_signum: int, _frame: Any) -> None:
        raise KeyboardInterrupt()

    signal.signal(signal.SIGTERM, _handle_sigterm)
    if args.timeout_seconds is not None and args.timeout_seconds <= 0:
        parser.error("--timeout-seconds must be positive")

    # Codex always runs through the daemon; agy and Claude can opt out with --no-daemon.
    uses_daemon = args.daemon or args.adapter == "codex" or (
        args.adapter in ("agy", "claude") and not args.no_daemon
        and os.environ.get("CAGEY_NO_DAEMON", "") != "1"
    )
    if not uses_daemon:
        return run_bridge(sys.stdin, sys.stdout, _create_adapter(args.adapter))
    try:
        socket_path = args.socket or os.environ.get("CAGEY_SOCKET") or _daemon_socket_path()
        if args.daemon:
            return run_daemon(socket_path, args.adapter)
        return run_via_daemon(
            sys.stdin, sys.stdout, socket_path, os.path.abspath(__file__), args.adapter, args.timeout_seconds,
        )
    except BridgeError as ex:
        write_event(sys.stdout, {"type": "error", "code": ex.code, "message": ex.message})
        return 1
    except OSError:
        write_event(sys.stdout, {
            "type": "error", "code": "DAEMON_IO_ERROR", "message": "Could not access the agent bridge daemon.",
        })
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
