# Cagey Bridge (`cagey_bridge.py`)

Lightweight Python 3 (stdlib-only) bridge for Antigravity (`agy`), Claude Code, and Codex. The IntelliJ plugin invokes it via `docker exec -i` and exchanges v1 NDJSON messages over `stdin`/`stdout`.

## Container Setup

The IntelliJ plugin bundles this script. Before each request it copies the script into the container when missing, at `/tmp/cagey-bridge-<version>.py` (`<version>` from the script's SHA-256), and runs it:

```text
python3 /tmp/cagey-bridge-<version>.py --adapter <agy|claude|codex>
```

The container needs no copy of its own. To run the bridge by hand, copy it anywhere and run it with `python3`.

### One Agent per Container

All adapters share one daemon socket, `/tmp/cagey-<uid>/bridge-<version>.sock`, in a directory only the bridge user can access. `<version>` comes from the script's SHA-256, so an updated script starts its own daemon instead of talking to one running older code. The old daemon stays idle until the container stops. The first request starts the daemon for its adapter. Requests for any other adapter fail with `AGENT_MISMATCH`. To switch agents, restart the container.

### Warm agy Session

The bridge keeps one agy conversation per container. On the first `agy` request, `cagey_bridge.py` transparently starts a lightweight background daemon inside the container that keeps one warm `agy --input-format stream-json --output-format stream-json` process alive. The daemon runs until the container stops.

- Subsequent prompts skip the ~2–3s `agy` startup, reuse prompt cache, and continue the same conversation.
- When option changes, cancellation, or a crash restarts the process, the bridge resumes the same conversation with `--resume`.
- To spawn a fresh `agy` per turn, pass `--no-daemon` or set `CAGEY_NO_DAEMON=1`. That mode does not keep a container conversation.

### Warm Claude Session

`--adapter claude` works the same way as agy. Its daemon keeps a warm `claude -p --input-format stream-json --output-format stream-json` process. `--no-daemon` / `CAGEY_NO_DAEMON=1` spawn a fresh `claude -p` per turn, and that mode does not keep a container conversation. Log Claude Code in as the bridge user, or set `ANTHROPIC_API_KEY`.

### Warm Codex Session

Install `codex` in each project container and authenticate it as the bridge user. Run the bridge with `--adapter codex` from the mounted project directory. The first request starts a local bridge daemon, an app-server, and a conversation. Later requests reuse that conversation until the container stops. Codex saves it to its home directory. A restarted app-server resumes it, and `codex resume <thread id>` can continue it from a terminal. Codex runs with full permissions inside the container.

The bridge sets `model` and `config.model_reasoning_effort` in the Codex app-server's `thread/start` request. These are the thread settings corresponding to the CLI's `--model` and `-c model_reasoning_effort=...` options. Blank IntelliJ settings inherit the container’s Codex configuration. When a request brings different settings, the bridge restarts the app-server and resumes the same thread with them. With `--timeout-seconds`, the bridge treats stdin closure after the request as cancellation. For a one-line shell input, omit that option.

### Resuming Conversations

Each daemon keeps one conversation. After every turn the bridge emits `{"type":"session","sessionId":"…","origin":"new|resumed|continued"}` just before `done`. The plugin stores that ID.

- `sessionId` in a request is resumed only when the daemon has no conversation yet, for example after the container restarted. Claude and agy get `--resume`, and Codex gets `thread/resume`. Otherwise the daemon continues its own conversation.
- `"newConversation": true` drops the current conversation, and the request starts a fresh one.
- If a stored ID can't be resumed, the request fails rather than silently starting over.

## Environment Variables

When the IntelliJ plugin sets **Model** or **Reasoning effort** under **Settings → Tools → Cagey**, those values are sent in the request `config` object and take precedence over container env vars. Leave any field blank in the plugin to fall back to the env vars below (or `agy`'s own settings).

agy and Claude always run with `--dangerously-skip-permissions`, and Codex with no sandbox and no approvals: the bridge runs headless, so nobody could approve a tool call, and the container is the sandbox. To restrict an agent, restrict the container, e.g. mount the project read-only. Extra flags such as `--mode` or `--permission-mode` go in `AGY_EXTRA_ARGS` or `CLAUDE_EXTRA_ARGS`.

| Variable | Default | Description |
| --- | --- | --- |
| `CAGEY_ADAPTER` | `agy` | Standalone bridge adapter (`agy`, `claude`, `codex`, or `mock`) |
| `CAGEY_SOCKET` | `/tmp/cagey-<uid>/bridge-<version>.sock` | Unix socket path for the bridge daemon (all adapters) |
| `CAGEY_NO_DAEMON` | *(unset)* | Set to `1` to disable warm daemon mode |
| `AGY_BIN` | `agy` | Path to the `agy` executable inside the container |
| `AGY_MODEL` | *(unset)* | Optional `--model` passed to `agy` |
| `AGY_EFFORT` | *(unset)* | Optional `--effort` passed to `agy` |
| `AGY_EXTRA_ARGS` | *(unset)* | Extra shell-quoted flags appended before `-p` |
| `CLAUDE_BIN` | `claude` | Path to Claude Code inside the container |
| `CLAUDE_MODEL` | *(unset)* | Optional `--model` passed to `claude` |
| `CLAUDE_EFFORT` | *(unset)* | Optional `--effort` passed to `claude` |
| `CLAUDE_EXTRA_ARGS` | *(unset)* | Extra shell-quoted flags appended to the `claude` command |
| `CODEX_BIN` | `codex` | Path to Codex inside the container |

## Smoke Test

```bash
echo '{"version":1,"requestId":"1","tool":"explain_selection","prompt":"Reply OK","question":"Reply OK","context":{"relativePath":"README.md","containerWorkspacePath":"/workspace","startLine":1,"endLine":5,"language":"Markdown","selection":"hello"}}' \
  | python3 bridge/cagey_bridge.py --adapter mock
```
