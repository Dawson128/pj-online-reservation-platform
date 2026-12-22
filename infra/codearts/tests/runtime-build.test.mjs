import test from 'node:test'
import assert from 'node:assert/strict'
import { mkdtempSync, mkdirSync, writeFileSync, readFileSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { spawnSync } from 'node:child_process'

const script = fileURLToPath(new URL('../ci/prepare-runtime.js', import.meta.url))
const imageLock = readFileSync(new URL('../../images.lock.json', import.meta.url), 'utf8')
function fixture(run) {
  const root = mkdtempSync(join(tmpdir(), 'pj-runtime-build-'))
  try {
    mkdirSync(join(root, 'infra'))
    writeFileSync(join(root, 'infra/images.lock.json'), imageLock)
    mkdirSync(join(root, 'codearts-output/services'), { recursive: true })
    mkdirSync(join(root, 'codearts-output/web'))
    writeFileSync(join(root, 'codearts-output/source-commit.txt'), 'a'.repeat(40))
    writeFileSync(join(root, 'codearts-output/web/index.html'), '<html>fixture</html>')
    for (const service of ['reservation', 'approval', 'maintenance']) {
      writeFileSync(join(root, `codearts-output/services/${service}-service-fixture.jar`), 'tested fixture')
    }
    run(root)
  } finally { rmSync(root, { recursive: true, force: true }) }
}
const prepare = root => spawnSync(process.execPath, [script], { cwd: root, encoding: 'utf8' })
test('runtime images consume tested outputs and the existing pinned base lock', () => fixture(root => {
  const result = prepare(root)
  assert.equal(result.status, 0, result.stderr)
  const images = JSON.parse(imageLock)
  const service = readFileSync(join(root, 'codearts-output/runtime-service.Dockerfile'), 'utf8')
  const web = readFileSync(join(root, 'codearts-output/runtime-web.Dockerfile'), 'utf8')
  assert.ok(service.includes(`FROM ${images.java}`))
  assert.ok(web.includes(`FROM ${images.nginx}`))
  assert.ok(service.includes('services/${SERVICE}-service-*.jar'))
  assert.ok(service.includes('USER 10001:10001'))
  assert.ok(service.includes('org.opencontainers.image.revision="'+'a'.repeat(40)+'"'))
  assert.ok(!service.includes('mvn ') && !web.includes('npm '))
}))
test('missing tested JAR blocks runtime packaging', () => fixture(root => {
  rmSync(join(root, 'codearts-output/services/approval-service-fixture.jar'))
  assert.notEqual(prepare(root).status, 0)
}))
test('ambiguous tested JARs block runtime packaging', () => fixture(root => {
  writeFileSync(join(root, 'codearts-output/services/approval-service-duplicate.jar'), 'ambiguous')
  assert.notEqual(prepare(root).status, 0)
}))
test('invalid source identity blocks runtime packaging', () => fixture(root => {
  writeFileSync(join(root, 'codearts-output/source-commit.txt'), 'main')
  assert.notEqual(prepare(root).status, 0)
}))
test('documented Docker dependency parameters match the pinned image lock', () => {
  const commands = readFileSync(new URL('../ci/docker-commands.txt', import.meta.url), 'utf8')
  const images = JSON.parse(imageLock)
  assert.ok(commands.includes(images.postgres))
  assert.ok(commands.includes(images.mailpit))
})
