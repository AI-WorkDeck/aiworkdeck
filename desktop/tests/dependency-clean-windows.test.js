// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const root = path.resolve(__dirname, '../..')
const read = file => fs.readFileSync(path.join(root, file), 'utf8')
// Execution remains a Windows integration job. These guards catch privilege/publishing
// regressions in the acceptance harness itself; they do not claim OS behavior was tested.
test('verified MSI downloads precede the live probe but installation follows missing evidence', () => {
  const script = read('desktop/scripts/dependency-clean-windows/run.ps1')
  const start = script.indexOf('$child = Start-Process')
  const missing = script.indexOf('while (-not (Test-Path "$root\\before.json"))')
  const install = script.indexOf('$denied = Start-Process $msiexec')
  const ready = script.indexOf('New-Item "$root\\installed.ready"')
  for (const name of ['node', 'lo']) {
    const download = script.indexOf(`$${name} = Download `)
    assert.ok(download >= 0 && download < start, `${name} download and verification must finish before the live probe starts`)
  }
  assert.ok(start < missing && missing < install && install < ready,
    'real installation must remain between the missing-dependency evidence and installed.ready')
  assert.match(read('desktop/scripts/dependency-clean-windows/DependencyProbe.java'), /TimeUnit\.MINUTES\.toNanos\(25\)/)
})
test('one LibreOffice site being down does not fail the acceptance', () => {
  const script = read('desktop/scripts/dependency-clean-windows/run.ps1')
  const block = script.slice(script.indexOf('$lo = Download '), script.indexOf("'libreoffice.msi'"))
  const hosts = [...block.matchAll(/https:\/\/([^/]+)\//g)].map(m => m[1])
  assert.equal(new Set(hosts).size, 2, `two different hosts, got ${hosts}`)
  assert.match(script, /foreach \(\$candidate in \$Urls\)[\s\S]*?Get-FileHash \$path/, 'the hash check follows whichever source answered')
})
test('both probes download plugin packs from the international mirror only', () => {
  for (const name of ['DependencyProbe', 'RuntimeInstallProbe']) {
    assert.match(read(`desktop/scripts/dependency-clean-windows/${name}.java`),
      /props\.setBaseUrls\(List\.of\("https:\/\/www\.workdeck\.ai\/plugin-packs"\)\);/, name)
  }
})
test('isolated acceptance cannot receive release credentials or publish installers', () => {
  const workflow = read('.github/workflows/dependency-clean-windows.yml')
  assert.match(workflow, /workflow_call:/)
  assert.match(workflow, /runs-on: windows-2022/)
  assert.doesNotMatch(workflow, /secrets:|secrets\.|id-token:|contents: write|softprops|release-action/)
  assert.match(workflow, /persist-credentials: false/)
  assert.match(workflow, /if: always\(\)/)
})
test('harness refuses user machines and rejects elevated acceptance identity', () => {
  const script = read('desktop/scripts/dependency-clean-windows/run.ps1')
  assert.match(script, /RUNNER_ENVIRONMENT -ne 'github-hosted'/)
  assert.match(script, /IsInRole\(\[Security.Principal.WindowsBuiltInRole\]::Administrator\)/)
  assert.match(script, /Remove-Item Env:PSModulePath/)
  assert.match(script, /Get-AuthenticodeSignature/)
  assert.match(script, /SHA256 mismatch/)
  assert.doesNotMatch(script, /Set-ExecutionPolicy|Enable-WindowsOptionalFeature|Disable-WindowsOptionalFeature/)
  assert.match(script, /\.Extension -in @\('\.json','\.log','\.txt','\.png','\.pdf','\.docx','\.dot','\.svg'\)/)
})
test('expensive acceptance is gated by changes instead of all PRs or a branch name', () => {
  const workflow = read('.github/workflows/desktop-build.yml')
  assert.match(workflow, /git diff --name-only "\$BASE_SHA" "\$HEAD_SHA"/)
  assert.match(workflow, /needs\.dependency-scope\.outputs\.required == 'true'/)
  assert.doesNotMatch(workflow, /startsWith\(github\.head_ref, 'codex\/clean-windows/)
  const yaml = require('js-yaml').load(workflow)
  const acceptance = yaml.jobs['clean-windows-dependencies']
  assert.match(acceptance.if, /always\(\)/, 'PR skip of tag-only patch gate must not propagate to acceptance')
  assert.match(acceptance.if, /needs\.build\.result == 'success'/, 'failed builds still cannot be accepted')
  assert.match(acceptance.if, /!cancelled\(\)/)
})
test('DPIA runtime and backend edits reach both workflow and acceptance gates', () => {
  const workflow = require('js-yaml').load(read('.github/workflows/desktop-build.yml'))
  const paths = workflow.on.pull_request.paths
  const script = workflow.jobs['dependency-scope'].steps.find(step => step.id === 'scope').run
  const scope = new RegExp(script.match(/grep -Eq '([^']+)'/)[1])
  for (const file of [
    'official-plugins/dpia-workbench/runtime/render.py',
    'official-plugins/dpia-workbench/backend/src/main/java/com/aiworkdeck/plugins/dpia/DpiaEnvironment.java'
  ]) {
    assert.ok(paths.some(pattern => pattern === file || (pattern.endsWith('/**') && file.startsWith(pattern.slice(0, -2)))),
      `${file} must start Desktop Build before dependency-scope can run`)
    assert.ok(scope.test(file), `${file} must request real dependency acceptance`)
  }
  assert.equal(scope.test('official-plugins/unrelated-plugin/runtime/app.py'), false)
})
