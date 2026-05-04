"""
Webhook receiver for Bitbucket PR comment events.

Validates HMAC signature, filters /claude commands, and triggers a
parameterized Jenkins job. Returns 200 immediately in all cases to
prevent Bitbucket retries on logic rejections.
"""

import hashlib
import hmac
import logging
import os

import httpx
from fastapi import FastAPI, BackgroundTasks, Request

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s %(levelname)s %(message)s",
)
logger = logging.getLogger("webhook-receiver")

app = FastAPI(title="Claude Webhook Receiver")

WEBHOOK_SECRET = os.environ["BITBUCKET_WEBHOOK_SECRET"]
JENKINS_URL = os.environ["JENKINS_URL"]
JENKINS_USER = os.environ["JENKINS_USER"]
JENKINS_TOKEN = os.environ["JENKINS_TOKEN"]
JENKINS_JOB = os.environ["JENKINS_JOB_NAME"]
BOT_USERNAME = os.environ["BOT_USERNAME"]


def _verify_signature(secret: str, payload: bytes, sig_header: str) -> bool:
    expected = "sha256=" + hmac.new(
        secret.encode(), payload, hashlib.sha256
    ).hexdigest()
    return hmac.compare_digest(expected, sig_header)


async def _trigger_jenkins(
    pr_id: str, bb_workspace: str, repo_slug: str, source: str, target: str
) -> None:
    try:
        async with httpx.AsyncClient(timeout=10.0) as client:
            crumb_resp = await client.get(
                f"{JENKINS_URL}/crumbIssuer/api/json",
                auth=(JENKINS_USER, JENKINS_TOKEN),
            )
            crumb_resp.raise_for_status()
            crumb = crumb_resp.json()["crumb"]

            resp = await client.post(
                f"{JENKINS_URL}/job/{JENKINS_JOB}/buildWithParameters",
                auth=(JENKINS_USER, JENKINS_TOKEN),
                headers={"Jenkins-Crumb": crumb},
                params={
                    "PR_ID": pr_id,
                    "BB_WORKSPACE": bb_workspace,
                    "REPO_SLUG": repo_slug,
                    "SOURCE_BRANCH": source,
                    "TARGET_BRANCH": target,
                },
            )
            resp.raise_for_status()
            logger.info(
                "Jenkins job triggered: PR #%s in %s/%s", pr_id, bb_workspace, repo_slug
            )
    except Exception as exc:
        logger.error("Failed to trigger Jenkins for PR #%s: %s", pr_id, exc)


@app.get("/health")
async def health():
    return {"status": "ok"}


@app.post("/webhook")
async def webhook(request: Request, background_tasks: BackgroundTasks):
    body = await request.body()

    # --- Validate HMAC-SHA256 signature ---
    sig = request.headers.get("X-Hub-Signature", "")
    if not _verify_signature(WEBHOOK_SECRET, body, sig):
        logger.warning("Rejected request with invalid signature")
        return {"status": "ignored"}

    # --- Filter by event type (header set by Bitbucket Cloud) ---
    event_key = request.headers.get("X-Event-Key", "")
    if event_key != "pullrequest:comment_created":
        return {"status": "ignored"}

    payload = await request.json()

    comment = payload.get("comment", {})
    comment_text = comment.get("content", {}).get("raw", "")
    # Bitbucket Cloud uses "nickname"; Bitbucket Server uses "slug"
    author = (
        comment.get("user", {}).get("nickname")
        or comment.get("author", {}).get("slug", "")
    )

    # --- Only react to /claude command ---
    # Strip markdown inline-code backticks in case the user wrote `/claude ...`
    comment_text = comment_text.strip().strip("`").strip()
    if not comment_text.startswith("/claude"):
        return {"status": "ignored"}

    # --- Anti-loop: skip bot's own comments ---
    if author == BOT_USERNAME:
        logger.debug("Skipping bot comment from %s", author)
        return {"status": "ignored"}

    # --- Extract PR metadata ---
    pr = payload.get("pullrequest", {})
    pr_id = str(pr.get("id", ""))
    dest_repo = pr.get("destination", {}).get("repository", {})
    full_name = dest_repo.get("full_name", "")  # "workspace/repo-slug"
    bb_workspace, _, repo_slug = full_name.partition("/")
    source = pr.get("source", {}).get("branch", {}).get("name", "")
    target = pr.get("destination", {}).get("branch", {}).get("name", "")

    if not all([pr_id, bb_workspace, repo_slug, source, target]):
        logger.error("Incomplete PR metadata — ignoring event")
        return {"status": "ignored"}

    background_tasks.add_task(
        _trigger_jenkins, pr_id, bb_workspace, repo_slug, source, target
    )
    logger.info("Accepted /claude command on PR #%s from %s", pr_id, author)
    return {"status": "accepted"}
