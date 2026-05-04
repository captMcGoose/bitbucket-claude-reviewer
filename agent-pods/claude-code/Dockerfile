# Claude Code image for the Jenkins Kubernetes agent
#
# Two roles in the same image (see agent-pods/claude-reviewer.yaml):
#   init container  — runs as root, copies /root/.local/bin/claude to the shared emptyDir volume
#   main container  — runs as UID 1000, executes claude from the shared volume + uses git/curl
#
# Build:
#   docker build -t my.container-registry.com:48087/claude-code:<tag> agent-pods/claude-code/
#   docker push my.container-registry.com:48087/claude-code:<tag>

FROM node:22-slim

# ── System dependencies ───────────────────────────────────────────────────────
RUN apt-get update && apt-get install -y --no-install-recommends \
        git \
        curl \
        ca-certificates \
        python3 \
        python3-pip \
        python3-venv \
    && rm -rf /var/lib/apt/lists/*

# ── Claude Code CLI ───────────────────────────────────────────────────────────
# Set npm global prefix to /root/.local so the binary lands at
# /root/.local/bin/claude — the path the init container copies from.
RUN npm config set prefix /root/.local \
    && npm install -g @anthropic-ai/claude-code \
    && /root/.local/bin/claude --version

ENV PATH="/root/.local/bin:$PATH"

# ── mcp-atlassian ─────────────────────────────────────────────────────────────
# Installed in an isolated venv; the executable is symlinked into /usr/local/bin
# so it remains on PATH for the non-root main container (UID 1000).
RUN python3 -m venv /opt/mcp-atlassian \
    && /opt/mcp-atlassian/bin/pip install --no-cache-dir mcp-atlassian \
    && ln -sf /opt/mcp-atlassian/bin/mcp-atlassian /usr/local/bin/mcp-atlassian

# ── Non-root user ─────────────────────────────────────────────────────────────
# UID/GID must match the pod securityContext (runAsUser: 1000, runAsGroup: 1000).
RUN useradd --uid 1000 --gid 1000 --create-home --shell /bin/bash appuser
