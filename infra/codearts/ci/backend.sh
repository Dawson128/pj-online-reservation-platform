#!/usr/bin/env bash
set -euo pipefail
test -f pom.xml
java -version
mvn --version
mvn -B -ntp verify
mkdir -p codearts-output/services codearts-output/reports
cp services/reservation/target/reservation-service-*.jar codearts-output/services/
cp services/approval/target/approval-service-*.jar codearts-output/services/
cp services/maintenance/target/maintenance-service-*.jar codearts-output/services/
cp -r services/reservation/target/surefire-reports codearts-output/reports/reservation
cp -r services/approval/target/surefire-reports codearts-output/reports/approval
cp -r services/maintenance/target/surefire-reports codearts-output/reports/maintenance
git rev-parse HEAD > codearts-output/source-commit.txt
sha256sum codearts-output/services/*.jar > codearts-output/backend-sha256.txt
