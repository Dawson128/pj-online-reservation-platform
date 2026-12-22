const fs = require("node:fs");
const commit = fs.readFileSync("codearts-output/source-commit.txt", "utf8").trim();
if (!/^[0-9a-f]{40}$/.test(commit)) throw new Error("Invalid tested source commit");
const lf = String.fromCharCode(10);
const images = JSON.parse(fs.readFileSync("infra/images.lock.json", "utf8"));
for (const key of ["java", "nginx"]) {
  if (!/@sha256:[0-9a-f]{64}$/.test(images[key])) throw new Error("Runtime base image must be pinned: " + key);
}
for (const service of ["reservation", "approval", "maintenance"]) {
  const jars = fs.readdirSync("codearts-output/services").filter(n => n.startsWith(service + "-service-") && n.endsWith(".jar"));
  if (jars.length !== 1) throw new Error("Expected exactly one tested JAR: " + service);
}
if (!fs.existsSync("codearts-output/web/index.html")) throw new Error("Missing tested web build");
fs.writeFileSync("codearts-output/runtime-service.Dockerfile", [
  "FROM " + images.java,
  "ARG SERVICE",
  'LABEL org.opencontainers.image.revision="' + commit + '"',
  "WORKDIR /app",
  'COPY --chown=10001:10001 services/$' + '{SERVICE}-service-*.jar /app/service.jar',
  "USER 10001:10001",
  'ENTRYPOINT ["java", "-XX:MaxRAMPercentage=65", "-jar", "/app/service.jar"]'
].join(lf) + lf);
fs.writeFileSync("codearts-output/runtime-web.Dockerfile", [
  "FROM " + images.nginx,
  'LABEL org.opencontainers.image.revision="' + commit + '"',
  "COPY infra/nginx/proxy_params_campus /etc/nginx/proxy_params_campus",
  "COPY infra/nginx/default.conf /etc/nginx/conf.d/default.conf",
  "COPY web/ /usr/share/nginx/html/"
].join(lf) + lf);
console.log("Prepared runtime images from tested artifacts: " + commit);
