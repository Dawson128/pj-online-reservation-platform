#!/usr/bin/env bash
set -euo pipefail
node --version
npm --version
node -e 'if (process.versions.node.split(".")[0] !== "24") process.exit(1)'
PJ_GITHUB_GATE_TIMEOUT=${PJ_GITHUB_GATE_TIMEOUT:-1200} node infra/codearts/ci/require-github-gates.mjs
npm ci --no-audit --no-fund
npm run check
npm test
npm run build
mkdir -p codearts-output codearts-artifacts
cp -r apps/web/dist codearts-output/web
cp -r infra db contracts codearts-output/
node --version > codearts-output/node-version.txt
cat > codearts-output/VALIDATION.txt <<'EOF'
CodeArts: exact-commit GitHub required gate, Maven verify, repository and frontend checks.
GitHub required gate includes PostgreSQL, authentication, browser, Compose and deployment-tool tests.
This is a test-environment artifact. Production approval and recovery rehearsal remain separate.
EOF
node infra/codearts/ci/prepare-runtime.js
