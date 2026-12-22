set -eu
test -s codearts-output/runtime-images.tar
test -s codearts-output/runtime-service.Dockerfile
test -s codearts-output/runtime-web.Dockerfile
find codearts-output -type f ! -name SHA256SUMS -print0 | sort -z | xargs -0 sha256sum > codearts-output/SHA256SUMS
tar -czf codearts-artifacts/pj-build.tar.gz codearts-output
sha256sum codearts-artifacts/pj-build.tar.gz
