"""Stdio app-server fixture. Run through the real bridge as CODEX_BIN."""

import json
import os
import sys


assert sys.argv[1:] == ["app-server"]
thread_id = f"thread-{os.getpid()}"
turn_id = ""
turn_number = 0
ignore_interrupt = False


def emit(**frame):
    print(json.dumps(frame), flush=True)


def completed(status="completed"):
    emit(method="turn/completed", params={"threadId": thread_id, "turn": {"id": turn_id, "status": status}})


for line in sys.stdin:
    req = json.loads(line)
    with open(os.environ["FAKE_CODEX_CALLS"], "a", encoding="utf-8") as calls:
        print(json.dumps(req), file=calls)
    method = req["method"]
    if method == "initialized":
        continue
    rpc_id = req["id"]
    params = req["params"]
    if method == "initialize":
        emit(id=rpc_id, result={})
    elif method == "account/read":
        account = None if os.environ.get("FAKE_CODEX_UNAUTHENTICATED") else {"type": "apiKey"}
        emit(id=rpc_id, result={"account": account, "requiresOpenaiAuth": True})
    elif method == "thread/start":
        emit(id=rpc_id, result={"thread": {"id": thread_id}})
    elif method == "thread/resume":
        if params["threadId"] == "missing-thread":
            emit(id=rpc_id, error={"code": -32600, "message": "no rollout found"})
        else:
            thread_id = params["threadId"]
            emit(id=rpc_id, result={"thread": {"id": thread_id}})
    elif method == "turn/start":
        assert params["threadId"] == thread_id
        turn_number += 1
        turn_id = f"turn-{turn_number}"
        prompt = params["input"][0]["text"]
        event_ids = {"threadId": thread_id, "turnId": turn_id}
        # A notification can race the turn/start response.
        emit(method="item/agentMessage/delta", params={**event_ids, "itemId": "reply", "delta": "Hello "})
        emit(id=rpc_id, result={"turn": {"id": turn_id, "status": "inProgress"}})
        if prompt == "crash":
            sys.exit(3)
        if prompt in ("wait", "ignore interrupt"):
            ignore_interrupt = prompt == "ignore interrupt"
            continue
        emit(method="item/agentMessage/delta", params={**event_ids, "itemId": "reply", "delta": "🌍"})
        for item in (
            {"id": "reply", "type": "agentMessage", "text": "Hello 🌍"},
            {"id": "fallback", "type": "agentMessage", "text": "Done"},
            {"id": "edit", "type": "fileChange", "status": "completed", "changes": [
                {"path": "src/Old.java", "kind": {"type": "update", "movePath": "src/New.java"}},
                {"path": os.path.join(os.getcwd(), "src/New.java"), "kind": {"type": "add"}},
                {"path": "../outside.java", "kind": {"type": "delete"}},
            ]},
        ):
            emit(method="item/completed", params={**event_ids, "item": item})
        completed()
    elif method == "turn/interrupt":
        assert params == {"threadId": thread_id, "turnId": turn_id}
        emit(id=rpc_id, result={})
        if not ignore_interrupt:
            completed("interrupted")
    else:
        raise AssertionError(f"Unexpected method {method}")
