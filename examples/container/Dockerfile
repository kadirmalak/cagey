# Example agent container for Cagey: Claude Code and Codex, plus what the bridge needs.
# Add agy, language toolchains, etc. as your projects require.
FROM node:22-bookworm-slim

# python3 runs the bridge; git helps the agents read history.
RUN apt-get update \
    && apt-get install -y --no-install-recommends python3 git ca-certificates \
    && rm -rf /var/lib/apt/lists/*

RUN npm install -g @anthropic-ai/claude-code @openai/codex

# Rename the image's `node` user to `user`, so its home is /home/user as in Cagey's example start command.
RUN groupmod -n user node \
    && usermod -l user -d /home/user -m node \
    && mkdir -p /home/user/.claude /home/user/.codex \
    && chown -R user:user /home/user

USER user
WORKDIR /workspace

# Stay up so Cagey can `docker exec` into the container.
CMD ["sleep", "infinity"]
