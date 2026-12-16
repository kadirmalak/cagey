# Cagey

JetBrains IDE plugin for coding agents that run sandboxed in Docker containers.

Select code and ask a coding agent about it. The agent can be [Antigravity](https://antigravity.google), [Claude Code](https://github.com/anthropics/claude-code) or [Codex](https://github.com/openai/codex), and it runs inside a Docker container, one per project. Answers stream into a side pane, and their `file:line` references open in the editor when clicked.

The agents run with full permissions, but only inside the container, so they see only what you give the container.

## Requirements

- An IntelliJ-based IDE, version 2023.2 or later (IntelliJ IDEA Community or Ultimate, PyCharm, WebStorm, and so on).
- Docker on the machine that runs the IDE.
- A container image that has `python3`, `sh`, `cat`, `wc` and `mv`, plus the agents you want to use. [`examples/container/`](examples/container) has one with Claude Code and Codex.
- An account for each agent you use.

## Install

Build the plugin from source:

```bash
cd plugin
./gradlew buildPlugin
```

Then install `plugin/build/distributions/cagey-<version>.zip` through **Settings → Plugins → ⚙ → Install Plugin from Disk...**.

## Set up the container

Cagey doesn't create containers. You bring your own image and give Cagey a **container start command** for each agent (**Settings → Tools → Cagey**). Cagey runs that command when the project's container isn't running, and then reaches the container with `docker exec`.

When the command finishes, the container must:

- be running, with the name given by `{containerName}`;
- have the project mounted at the workspace path, `{containerWorkspace}` (`/workspace` by default);
- have the agent installed and signed in, and keep its state (`~/.claude`, `~/.codex`) somewhere that survives restarts if you want conversations to continue.

The command can use these placeholders:

| Placeholder | Value |
| --- | --- |
| `{containerName}` | The project's container name: `cagey_<project directory name>`, e.g. `cagey_myproject` for `/Users/me/dev/myproject` |
| `{projectPath}` | The project root on your machine |
| `{containerWorkspace}` | The workspace path inside the container |

For example, a Claude container that reuses your own Claude settings and login (the settings page shows it too):

```text
docker run --rm -i -d --name {containerName} \
  -e CLAUDE_CONFIG_DIR=/home/user/.claude \
  -v "{projectPath}:{containerWorkspace}" \
  -v "~/.claude:/home/user/.claude" \
  container_image /bin/bash
```

The command runs from the project root without a shell, and `~` at the start of an argument is expanded. It can span several lines, with or without a `\` at the end of each line.

## Use

- **Select code** and press a shortcut, or right-click and choose **Cagey**:

  | Shortcut | Action |
  | --- | --- |
  | `Alt+Shift+1` | **Explain Selection (Basic)**: "Explain selected code." |
  | `Alt+Shift+2` | **Explain Selection (Detailed)**: how the selection fits into the codebase |
  | `Alt+Shift+3` | **Explain Selection (Help)**: "Help me understand the selected code." |
  | `Alt+Shift+Q` | **Ask Cagey About Selection...**: attach the selection and type your own question |

- **Choose the agent** in the side pane's **Agent** box. Each project remembers its own choice, and Antigravity (`agy`) is the default. A container runs one agent at a time. Switching agents restarts the container with the new agent's start command, and cancels any request that's still running.
- **Start and stop the container** from the side pane's container menu. Closing the project or the IDE stops its container.
- **Conversations continue.** Each agent keeps one conversation per project, and it carries on after the IDE or the container restarts. **New Conversation** starts a fresh one. Conversations are saved in `.cagey/session.json` in the project, and that folder excludes itself from git.
- **Continue in a terminal.** Each entry in `.cagey/session.json` has a `resumeCommand`. Run it in the container from the workspace path:

  ```bash
  docker exec -it -w /workspace cagey_myproject claude --resume 8f3c…
  ```

## Settings

Find these under **Settings → Tools → Cagey**.

- **Docker executable**: leave it blank to find `docker` on `PATH` or where Docker usually installs it. Set it if Cagey can't find Docker.
- **Container start command**: one per agent (see above). **Test** checks it end to end: it starts a throwaway `test_<container name>` container with the command, asks the agent a short question through the bridge, shows the reply or the error, and removes the container. The project's own container isn't touched.
- **Auto-start the project's container if not running**: starts the container when the side pane opens, after you switch agents, and before each question. It has no effect for an agent with no start command.
- **Container workspace path**: where the project is mounted in the container. The default is `/workspace`.
- **Model** and **Reasoning effort** for each agent. Leave them blank to use the container's defaults. For Claude, you can enter an alias such as `opus`. Changes apply on the next question and keep the conversation.
- **Prompts**: the Basic, Detailed and Help prompts, and the **Prompt Template** that wraps them. The template can use `{user_prompt}` (the chosen prompt or your question), `{location}`, `{relativePath}`, `{lines}`, `{startLine}`, `{endLine}`, `{selection}` and `{unsavedNote}`.

Container environment variables that the agents read are listed in [`bridge/README.md`](bridge/README.md#environment-variables).

## Security

Nobody is there to approve an agent's tool calls, so all three agents run unrestricted: agy and Claude with `--dangerously-skip-permissions`, and Codex with no sandbox and no approvals. **The container is the sandbox.** An agent can read and change everything the container can see, and it can use any credentials you put in it. To limit what an agent can do, limit the container. For example, mount the project read-only, or drop network access.

## Troubleshooting

| Problem | What to do |
| --- | --- |
| "Container start command is not configured" | Set the selected agent's start command in Settings. |
| "Failed to run 'docker …'" | Cagey couldn't find Docker. Set **Docker executable**, for example `/usr/local/bin/docker`. |
| The container doesn't start, or the error shows the start command's output | Run the start command yourself in a terminal from the project root, with the placeholders filled in. |
| `AGENT_NOT_FOUND` | The agent isn't installed in the container, or isn't on `PATH`. Install it, or set `CLAUDE_BIN`, `CODEX_BIN` or `AGY_BIN`. |
| `CODEX_AUTH_REQUIRED`, or Claude asks you to log in | Sign in inside the container as described above. |
| `AGENT_MISMATCH` | The container is already running another agent. Switch agents in the side pane (it restarts the container), or stop the container. |
| A saved conversation can't be resumed | The agent's state isn't there, for example because the start command doesn't mount `~/.claude` or `~/.codex`. Fix the mount, or click **New Conversation**. |

## Development

- `plugin/`: the IntelliJ plugin, in Java 17.
- `bridge/`: `cagey_bridge.py`, a Python 3 script with no dependencies. The plugin copies it into the container and talks to it over `docker exec`. [`bridge/README.md`](bridge/README.md) covers its protocol and options.

Run the tests:

```bash
python3 -m unittest discover -s bridge/tests -v
cd plugin && ./gradlew test
```

`./gradlew verifyPlugin` checks the plugin against the IDE versions listed in `plugin/build.gradle.kts`. It downloads each IDE the first time, over 1 GB in all.

### Releasing

1. Set `version` and `changeNotes` in `plugin/build.gradle.kts` and commit.
2. Push a matching tag, for example `git tag v0.1.3 && git push origin v0.1.3`.

[`.github/workflows/release.yml`](.github/workflows/release.yml) then runs the tests and `verifyPlugin`, and attaches the plugin zip to a GitHub Release. It stops if the tag doesn't match `version`. It uses these repository secrets when they're set:

- `PUBLISH_TOKEN`: a JetBrains Marketplace token. With it, the workflow also publishes to the Marketplace. Upload the first version to the Marketplace by hand before setting it.
- `CERTIFICATE_CHAIN`, `PRIVATE_KEY`, `PRIVATE_KEY_PASSWORD`: the plugin signing certificate and key. With them, the workflow signs the plugin.

## License

Copyright 2026 Kadir Malak. Licensed under the [Apache License 2.0](LICENSE).
