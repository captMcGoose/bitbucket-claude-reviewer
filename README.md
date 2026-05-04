# bitbucket-claude-reviewer

Trigger an AI code review on any Bitbucket pull request by posting `/claude` as a comment. A lightweight webhook receiver dispatches a Jenkins pipeline that runs Claude Code CLI, then posts a risk summary and up to ten inline comments directly back to the PR.

## How it works

```
Bitbucket PR comment "/claude"
        |
        v  HMAC-verified webhook
+-----------------------------+
|  bitbucket-claude-reviewer  |  (FastAPI, port 8080)
|  service                    |
+-------------+---------------+
              |  buildWithParameters
              v
+-----------------------------+
|  Jenkins pipeline           |  pipeClaudePRReview.groovy
|  (Kubernetes pod)           |
+-------------+---------------+
              |  git clone + claude CLI
              v
+-----------------------------+
|  Claude Code CLI            |  reviews diff, outputs JSON
+-------------+---------------+
              |  POST /2.0/.../comments
              v
         Bitbucket PR
   (risk level + inline comments)
```

1. A reviewer posts `/claude` as a comment on a Bitbucket PR.
2. Bitbucket delivers a `pullrequest:comment_created` webhook to the service.
3. The service verifies the HMAC-SHA256 signature, ignores non-`/claude` comments and its own bot account, then fires a parameterised Jenkins build.
4. Jenkins clones the source branch, computes the diff against the target branch, and passes it to Claude Code CLI.
5. Claude returns a JSON object with a `risk_level`, a `summary`, and up to 10 `inline_comments`.
6. The pipeline posts the summary and each inline comment back to the PR via the Bitbucket Cloud API.

## Repository layout

```
.
+-- app/
|   +-- main.py                       # FastAPI webhook receiver
+-- agent-pods/
|   +-- claude-code/
|   |   +-- Dockerfile                # Image with Claude Code CLI + mcp-atlassian + git
|   +-- claude-reviewer.yaml          # Kubernetes pod template for the Jenkins agent
+-- pipeClaudePRReview.groovy         # Jenkins declarative pipeline
+-- Dockerfile                        # Image for the webhook receiver service
+-- requirements.txt
+-- version.yml
```

---

## 1 -- Bitbucket webhook

In your Bitbucket repository go to **Settings > Webhooks > Add webhook**.

| Field | Value |
|---|---|
| URL | `https://<your-service-host>/webhook` |
| Secret | the value you will put in `BITBUCKET_WEBHOOK_SECRET` |
| Triggers | **Pull Request > Comment created** |

Leave all other triggers unchecked.

---

## 2 -- claude-code image

The Jenkins pipeline runs inside a Kubernetes pod that uses a custom image
(`my.container-registry.com:48087/claude-code`) containing Claude Code CLI, mcp-atlassian,
git, curl, and Python 3.

### Build and push

```bash
TAG=$(date +%Y%m%d%H%M%S)

docker build \
  -t my.container-registry.com:48087/claude-code:${TAG} \
  agent-pods/claude-code/

docker push my.container-registry.com:48087/claude-code:${TAG}
```

Then update the image tag in `agent-pods/claude-reviewer.yaml` (both `initContainers`
and `containers` entries).

### What is in the image

| Component | Purpose |
|---|---|
| Claude Code CLI (`@anthropic-ai/claude-code`) | AI review engine; installed at `/root/.local/bin/claude` |
| mcp-atlassian | Atlassian MCP server; linked into `/usr/local/bin/` |
| git | Cloning the PR branch inside the pipeline |
| curl | Posting comments to the Bitbucket Cloud REST API |
| Python 3 | Runtime for mcp-atlassian |

### Why the init container pattern

The image installs the `claude` binary as root (`/root/.local/bin/claude`).
The main Jenkins agent container runs as UID 1000 and cannot read root's home.
The init container (same image, runs as root) copies the binary to a shared
`emptyDir` volume at `/shared/bin/claude` before the main container starts.

### Registry credentials

The pod spec references an `imagePullSecret` named `nexus-registry-secret`.
Create it in the namespace Jenkins uses for agents:

```bash
kubectl create secret docker-registry nexus-registry-secret \
  --docker-server=my.container-registry.com:48087 \
  --docker-username=<user> \
  --docker-password=<password> \
  --namespace=<jenkins-agent-namespace>
```

---

## 3 -- Webhook receiver service

### Environment variables (all required)

| Variable | Description |
|---|---|
| `BITBUCKET_WEBHOOK_SECRET` | HMAC-SHA256 secret -- must match the secret set on the Bitbucket webhook |
| `JENKINS_URL` | Base URL of Jenkins, e.g. `http://jenkins.example.com:8080` |
| `JENKINS_USER` | Jenkins API username |
| `JENKINS_TOKEN` | Jenkins API token for that user |
| `JENKINS_JOB_NAME` | Exact job name to trigger, e.g. `Utilities_bitbucket-claude-reviewer` |
| `BOT_USERNAME` | Bitbucket **nickname** of the bot account -- prevents the service from re-triggering on its own posted comments |

### Port

The service listens on **8080/TCP**. It must be reachable from Bitbucket's servers (or your Bitbucket instance's IP range) for the webhook to arrive.

### Build the image

```bash
docker build -t bitbucket-claude-reviewer:latest .
```

### Run locally

```bash
docker run --rm \
  -e BITBUCKET_WEBHOOK_SECRET=changeme \
  -e JENKINS_URL=http://jenkins.example.com:8080 \
  -e JENKINS_USER=admin \
  -e JENKINS_TOKEN=<token> \
  -e JENKINS_JOB_NAME=Utilities_bitbucket-claude-reviewer \
  -e BOT_USERNAME=my-bot-account \
  -p 8080:8080 \
  bitbucket-claude-reviewer:latest
```

Health check: `GET /health` returns `{"status":"ok"}`.

---

## 4 -- Jenkins setup

### Pipeline job

Create a **Pipeline** job in Jenkins. Under **Pipeline > Definition** choose
*Pipeline script from SCM*, point it at this repository, and set the
**Script Path** to `pipeClaudePRReview.groovy`.

The job must accept the following string parameters (the webhook receiver passes them automatically):

| Parameter | Description |
|---|---|
| `PR_ID` | Bitbucket PR number |
| `BB_WORKSPACE` | Bitbucket workspace slug |
| `REPO_SLUG` | Repository slug |
| `SOURCE_BRANCH` | Source (feature) branch |
| `TARGET_BRANCH` | Target branch (e.g. `main`) |

### Jenkins credentials

Register these three credentials in **Manage Jenkins > Credentials**:

| Credential ID | Kind | Purpose |
|---|---|---|
| `claude-api-key` | Secret text | `ANTHROPIC_API_KEY` passed to Claude Code CLI |
| `bitbucket-jenkins` | Username + password | `git clone` from Bitbucket Cloud |
| `jenkins-bitbucket-api-token` | Username + password | Posting review comments via the Bitbucket Cloud REST API |

### Kubernetes cloud

The pipeline runs inside a Kubernetes pod defined in
`agent-pods/claude-reviewer.yaml`. Jenkins needs:

- A **Kubernetes cloud** configured under *Manage Jenkins > Clouds*.
- The `nexus-registry-secret` `imagePullSecret` present in the agent namespace (see section 2).
- Nodes labelled `node-d2as: "true"` -- the pod spec uses a `nodeSelector` and a
  matching `NoSchedule` toleration. Remove or replace these if your cluster has
  a different topology.

### Pipeline timeout

The pipeline times out after **15 minutes**. Adjust the `timeout` option in
`pipeClaudePRReview.groovy` if your reviews consistently take longer.

---

## 5 -- Kubernetes deployment (optional)

If you run the webhook receiver inside Kubernetes you will need at minimum a
`Deployment`, a `Service`, and an ingress of some kind.

### Service (ClusterIP)

```yaml
apiVersion: v1
kind: Service
metadata:
  name: bitbucket-claude-reviewer
spec:
  selector:
    app: bitbucket-claude-reviewer
  ports:
    - name: http
      port: 80
      targetPort: 8080
```

### HTTPRoute via Envoy Gateway

```yaml
apiVersion: gateway.networking.k8s.io/v1
kind: HTTPRoute
metadata:
  name: bitbucket-claude-reviewer
spec:
  parentRefs:
    - name: <your-envoy-gateway>
      namespace: <gateway-namespace>
  hostnames:
    - "your-service-host.example.com"
  rules:
    - matches:
        - path:
            type: PathPrefix
            value: /
      backendRefs:
        - name: bitbucket-claude-reviewer
          port: 80
```

Bitbucket requires HTTPS for webhook delivery. Terminate TLS at the gateway.

### Secret for environment variables

```yaml
apiVersion: v1
kind: Secret
metadata:
  name: bitbucket-claude-reviewer
type: Opaque
stringData:
  BITBUCKET_WEBHOOK_SECRET: "changeme"
  JENKINS_URL: "http://jenkins.example.com:8080"
  JENKINS_USER: "admin"
  JENKINS_TOKEN: "<token>"
  JENKINS_JOB_NAME: "Utilities_bitbucket-claude-reviewer"
  BOT_USERNAME: "my-bot-account"
```

Reference it from the Deployment via `envFrom.secretRef`.

---

## 6 -- OpenTelemetry (optional)

The pipeline ships traces, metrics, and logs to an OTEL collector.
The endpoint is hardcoded in `pipeClaudePRReview.groovy`:

```groovy
OTEL_EXPORTER_OTLP_ENDPOINT = 'https://my.otel-collector.com'
```

Replace that URL with your own collector, or remove the `OTEL_*` environment
variables from the `environment` block entirely if you do not have one.

---

## Quick-start checklist

- [ ] Build and push the `claude-code` image (`agent-pods/claude-code/Dockerfile`), update the tag in `agent-pods/claude-reviewer.yaml`.
- [ ] Create the `nexus-registry-secret` imagePullSecret in the Jenkins agent namespace.
- [ ] Build and push (or deploy) the webhook receiver service image (`Dockerfile` at repo root).
- [ ] Set the six required environment variables and start the service.
- [ ] Create the Bitbucket webhook pointing at `https://<host>/webhook` with the matching secret and the *Comment created* trigger.
- [ ] Create the three Jenkins credentials (`claude-api-key`, `bitbucket-jenkins`, `jenkins-bitbucket-api-token`).
- [ ] Create the Jenkins Pipeline job with the five string parameters pointing at `pipeClaudePRReview.groovy`.
- [ ] Verify the Kubernetes cloud is configured and nodes are labelled `node-d2as: "true"` (or update the pod spec).
- [ ] Update the OTEL endpoint in `pipeClaudePRReview.groovy` (or remove the `OTEL_*` env vars).
- [ ] Open a PR, post `/claude` as a comment, and watch the review appear.