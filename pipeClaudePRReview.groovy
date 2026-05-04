// Claude PR Review Pipeline — Utilities_bitbucket-claude-reviewer
//
// Triggered by claude-webhook-receiver when a Bitbucket PR comment
// starts with "/claude".
//
// Uses the existing my.container-registry.com:48087/claude-code image
// (Claude Code CLI + mcp-atlassian + git + python3 — no custom image build).
//
// Credentials:
//   claude-api-key  — secret text    — ANTHROPIC_API_KEY
//   bitbucket-jenkins     — user + pass    — Bitbucket (git clone + mcp-atlassian)

pipeline { //NOSONAR
    agent {
        kubernetes {
            defaultContainer 'claude-code'
            yamlFile 'agents-pods/claude-reviewer.yaml'  // Custom image using Claude Code
        }
    }

    parameters {
        string(name: 'PR_ID',         defaultValue: '', description: 'Bitbucket PR ID')
        string(name: 'BB_WORKSPACE',  defaultValue: '', description: 'Bitbucket workspace slug')
        string(name: 'REPO_SLUG',     defaultValue: '', description: 'Repository slug')
        string(name: 'SOURCE_BRANCH', defaultValue: '', description: 'Source (feature) branch')
        string(name: 'TARGET_BRANCH', defaultValue: '', description: 'Target branch (e.g. main)')
    }

    environment {
        ANTHROPIC_API_KEY                                    = credentials('claude-api-key')
        CLAUDE_MODEL                                         = 'claude-sonnet-4-6'
        CLAUDE_CODE_ENABLE_TELEMETRY                         = '1'
        OTEL_METRICS_EXPORTER                                = 'otlp'
        OTEL_LOGS_EXPORTER                                   = 'otlp'
        CLAUDE_CODE_ENHANCED_TELEMETRY_BETA                  = '1'
        OTEL_TRACES_EXPORTER                                 = 'otlp'
        OTEL_EXPORTER_OTLP_PROTOCOL                          = 'http/protobuf'
        OTEL_METRIC_EXPORT_INTERVAL                          = '30000'
        OTEL_EXPORTER_OTLP_ENDPOINT                          = 'https://my.otel-collector.com'
        OTEL_EXPORTER_OTLP_METRICS_TEMPORALITY_PREFERENCE    = 'cumulative'
        OTEL_SERVICE_NAME                                    = 'claude-pr-review'
    }

    options {
        timeout(time: 15, unit: 'MINUTES')
        buildDiscarder(logRotator(numToKeepStr: '30'))
        ansiColor('xterm')
    }

    stages {
        stage('Validate') {
            steps {
                script {
                    ['PR_ID', 'BB_WORKSPACE', 'REPO_SLUG', 'SOURCE_BRANCH', 'TARGET_BRANCH'].each { p ->
                        if (!params[p]?.trim()) {
                            error "Missing required parameter: ${p}"
                        }
                    }
                    String prInfo = "${params.BB_WORKSPACE}/${params.REPO_SLUG}" +
                        " (${params.SOURCE_BRANCH} → ${params.TARGET_BRANCH})"
                    echo "Reviewing PR #${params.PR_ID} — ${prInfo}"
                }
            }
        }

        // Init Claude home dirs and write the mcp-atlassian settings.
        //
        // HOME pattern mirrors the development-docs pipeline:
        //   ${WORKSPACE}/.home     → job-scoped HOME (avoids collisions between builds)
        //   /claude-sessions       → CLAUDE_CONFIG_DIR (settings.json lives here)
        //   .home/.claude          → symlink to /claude-sessions
        //
        // Bitbucket credentials are NOT embedded in settings.json — they are passed
        // as environment variables to the 'claude' process (stage 'Claude Review'),
        // which mcp-atlassian inherits automatically from its parent process.
        stage('Setup Claude') {
            steps {
                container('claude-code') {
                    sh """
                        mkdir -p "${WORKSPACE}/.home"
                        mkdir -p "${WORKSPACE}/.claude-sessions/projects"
                        ln -sfn "${WORKSPACE}/.claude-sessions" "${WORKSPACE}/.home/.claude"
                    """
                    writeFile file: "${WORKSPACE}/.claude-sessions/settings.json", text: '''\
{
  "mcpServers": {},
  "permissions": {
    "allow": ["Read"],
    "deny": []
  }
}
'''
                    echo '[INFO] Claude home ready'
                }
            }
        }

        // Shallow clone of the source branch — gives Claude full file content
        // for exploring context beyond what the PR diff shows.
        stage('Clone repository') {
            steps {
                container('claude-code') {
                    withCredentials([
                        usernamePassword(
                            credentialsId: 'bitbucket-jenkins',
                            usernameVariable: 'GIT_USER',
                            passwordVariable: 'GIT_PASS'
                        )
                    ]) {
                        sh """
                            CLONE_URL="https://\${GIT_USER}:\${GIT_PASS}@bitbucket.org"
                            CLONE_URL="\${CLONE_URL}/${params.BB_WORKSPACE}/${params.REPO_SLUG}.git"
                            git clone \\
                              --depth 50 \\
                              --branch "${params.SOURCE_BRANCH}" \\
                              "\${CLONE_URL}" \\
                              "${WORKSPACE}/repo"
                            echo "[INFO] Cloned ${params.BB_WORKSPACE}/${params.REPO_SLUG}@${params.SOURCE_BRANCH}"
                            cd "${WORKSPACE}/repo"
                            git fetch --depth=50 origin "${params.TARGET_BRANCH}"
                            git diff FETCH_HEAD...HEAD > "${WORKSPACE}/pr_diff.txt"
                            echo "[INFO] Diff: \$(wc -l < "${WORKSPACE}/pr_diff.txt") lines"
                        """
                    }
                }
            }
        }

        stage('Claude Review') {
            steps {
                container('claude-code') {
                    script {
                        String repoDir    = "${WORKSPACE}/repo"
                        String promptFile = "${WORKSPACE}/review_prompt.txt"

                        // Groovy interpolation fills in the PR context at build time.
                        writeFile file: promptFile, text: """\
You are performing an automated code review for a Bitbucket pull request.

Context:
  PR ID         : ${params.PR_ID}
  Repository    : ${params.BB_WORKSPACE}/${params.REPO_SLUG}
  Source branch : ${params.SOURCE_BRANCH}
  Target branch : ${params.TARGET_BRANCH}
  Cloned repo   : ${repoDir}

You have access to:
  - Read tool  (read files in ${repoDir} for context)

The PR diff has already been fetched and saved to ${WORKSPACE}/pr_diff.txt.

Steps:

1. Read ${WORKSPACE}/pr_diff.txt — this is the ONLY source of truth for what
   changed in this PR. Every finding MUST be traceable to a + or - line in this diff.

2. If ${repoDir}/CLAUDE.md exists, read it for project-specific conventions and overall context.

3. For context only, you may read files from ${repoDir} that appear in the diff.
   Do NOT report issues in code that is not part of the diff.

4. Review ONLY the added/removed/modified lines in the diff for:
   a. Security vulnerabilities (injections, exposed secrets, auth bypasses)
   b. Bugs and incorrect logic (wrong conditions, missing null checks, edge cases)
   c. Performance issues (inefficient loops, N+1 queries, blocking operations)
   d. Adherence to any conventions found in CLAUDE.md

5. Output ONLY the following JSON — no markdown fences, no explanation,
   no text before or after. This is the entire output:

{
  "risk_level": "LOW|MEDIUM|HIGH",
  "summary": "2-3 sentence overview of changes and main concerns",
  "inline_comments": [
    {"file": "relative/path/to/file", "line": 12, "comment": "problem + fix suggestion"},
    ...
  ]
}

Rules for the JSON:
  - inline_comments MUST only reference files and lines present as + or - lines in pr_diff.txt.
  - Maximum 10 entries in inline_comments, ordered by severity.
  - Each comment: state the problem + suggest a fix (max 3 sentences).
  - Only review changed files.
  - If no issues found, return an empty inline_comments array.
"""

                        withCredentials([
                            usernamePassword(
                                credentialsId: 'jenkins-bitbucket-api-token',
                                usernameVariable: 'BB_USER',
                                passwordVariable: 'BB_PASS'
                            )
                        ]) {
                            sh """
                                export HOME="${WORKSPACE}/.home"
                                export CLAUDE_CONFIG_DIR="${WORKSPACE}/.claude-sessions"
                                export OTEL_RESOURCE_ATTRIBUTES="slug=${params.REPO_SLUG},operation=pr_review"
                                cd "${repoDir}"
                                claude \\
                                  --model "${CLAUDE_MODEL}" \\
                                  --max-turns 50 \\
                                  --output-format text \\
                                  -p "\$(cat ${promptFile})" \\
                                  > "${WORKSPACE}/review_output.json"
                                echo "--- Claude output ---"
                                cat "${WORKSPACE}/review_output.json"
                            """
                            echo '--- Posting to Bitbucket ---'
                            String jsonText = readFile("${WORKSPACE}/review_output.json")
                                .find(/(?s)\{.*\}/) ?: '{}'
                            def review = readJSON text: jsonText
                            String apiUrl = 'https://api.bitbucket.org/2.0/repositories' +
                                "/${params.BB_WORKSPACE}/${params.REPO_SLUG}/pullrequests/${params.PR_ID}/comments"
                            echo 'Posting summary comment...'
                            String commentBody = "**Risk Level: ${review.risk_level}**\n\n${review.summary}"
                            writeJSON file: "${WORKSPACE}/bb_comment.json",
                                      json: [content: [raw: commentBody]]
                            sh """curl -sf -X POST "${apiUrl}" \\
                                  -u "\${BB_USER}:\${BB_PASS}" \\
                                  -H "Content-Type: application/json" \\
                                  -d @"${WORKSPACE}/bb_comment.json" """
                            List inlines = (review.inline_comments ?: []).take(10)
                            inlines.eachWithIndex { c, idx ->
                                echo "Posting inline ${idx + 1}/${inlines.size()} — ${c.file}:${c.line}"
                                writeJSON file: "${WORKSPACE}/bb_inline_${idx}.json",
                                          json: [content: [raw: c.comment], inline: [to: c.line, path: c.file]]
                                sh """curl -sf -X POST "${apiUrl}" \\
                                      -u "\${BB_USER}:\${BB_PASS}" \\
                                      -H "Content-Type: application/json" \\
                                      -d @"${WORKSPACE}/bb_inline_${idx}.json" """
                            }
                            echo "Done — summary + ${inlines.size()} inline comment(s) posted."
                        }
                    }
                }
            }
        }
    }

    post {
        failure {
            container('claude-code') {
                script {
                    String failUrl = 'https://api.bitbucket.org/2.0/repositories' +
                        "/${params.BB_WORKSPACE}/${params.REPO_SLUG}" +
                        "/pullrequests/${params.PR_ID}/comments"
                    String failMsg = ':warning: **Claude review failed.**' +
                        ' Check Jenkins job Utilities_bitbucket-claude-reviewer for details.'
                    writeJSON file: "${WORKSPACE}/bb_fail_comment.json",
                              json: [content: [raw: failMsg]]
                    withCredentials([
                        usernamePassword(
                            credentialsId: 'jenkins-bitbucket-api-token',
                            usernameVariable: 'BB_USER',
                            passwordVariable: 'BB_PASS'
                        )
                    ]) {
                        sh """curl -sf -X POST "${failUrl}" \\
                              -u "\${BB_USER}:\${BB_PASS}" \\
                              -H "Content-Type: application/json" \\
                              -d @"${WORKSPACE}/bb_fail_comment.json" \\
                            || true"""
                    }
                }
            }
        }
        always {
            cleanWs()
        }
    }
}
