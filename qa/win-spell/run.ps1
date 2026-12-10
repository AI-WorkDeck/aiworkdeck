# Q-only harness (branch q/win-spell, never merged). dev-board#1941 A3: does the installed CLEAN build download
# the Chromium/Hunspell spellcheck dictionary (or anything else) on first launch + typing? Disposable runner only.
param([Parameter(Mandatory=$true)][string]$Installer, [Parameter(Mandatory=$true)][string]$Out, [string]$Docx)
$ErrorActionPreference = 'Stop'
if ($env:GITHUB_ACTIONS -ne 'true') { throw 'GitHub-hosted runner only' }
New-Item -ItemType Directory -Force -Path $Out | Out-Null
$cdp = Join-Path $PSScriptRoot 'cdp.mjs'
function Log($m) { $l = "$([DateTime]::UtcNow.ToString('o')) $m"; Add-Content "$Out\timeline.log" $l; Write-Host $l }
function QRend([string]$e) { $r = & node $cdp renderer 19190 $e 2>&1; Log "renderer: $e => $r"; return $r }
function QMain([string]$e) { $r = & node $cdp main 19191 $e 2>&1; Log "main: $e => $r"; return $r }
function Snap([string]$tag) {
  Get-DnsClientCache | Select-Object Entry,Data | Sort-Object Entry -Unique | ConvertTo-Json | Set-Content "$Out\dns-$tag.json"
  Get-ChildItem "$env:APPDATA" -Recurse -ErrorAction SilentlyContinue | Where-Object { $_.FullName -match 'AI WorkDeck|aiworkdeck' -and $_.Name -match 'Dictionar|\.bdic$' } |
    Select-Object FullName,Length,LastWriteTimeUtc | ConvertTo-Json | Set-Content "$Out\dict-$tag.json"
  Log "snap $tag"
}
$install = 'C:\awd-spell\app'
Log "install $Installer"
$p = Start-Process $Installer -ArgumentList "/S /D=$install" -PassThru
if (-not $p.WaitForExit(600000)) { throw 'install timeout' }
$exe = "$install\AI WorkDeck.exe"; if (-not (Test-Path $exe)) { throw "missing $exe" }
Clear-DnsClientCache; Snap 'before'
# TCP sampler: every remote peer of any process running from the install dir (Electron + JRE backend + sidecars).
$sampler = Start-Job -ArgumentList $install, "$Out\tcp.log" -ScriptBlock { param($dir, $log)
  $seen = @{}
  while ($true) {
    $pids = @(Get-Process | Where-Object { $_.Path -and $_.Path.StartsWith($dir) } | ForEach-Object Id)
    foreach ($c in @(Get-NetTCPConnection -ErrorAction SilentlyContinue | Where-Object { $pids -contains $_.OwningProcess -and $_.RemoteAddress -notmatch '^(127\.|::1|0\.0\.0\.0|::$)' })) {
      $k = "$($c.OwningProcess) $($c.RemoteAddress):$($c.RemotePort)"
      if (-not $seen[$k]) { $seen[$k] = 1; $n = (Get-Process -Id $c.OwningProcess -ErrorAction SilentlyContinue).Name; Add-Content $log "$([DateTime]::UtcNow.ToString('o')) $n $k $($c.State)" }
    }
    Start-Sleep -Milliseconds 500
  } }
$appArgs = @('--remote-debugging-port=19190', '--inspect=127.0.0.1:19191', "--log-net-log=`"$Out\netlog.json`"", '--net-log-capture-mode=Default')
if ($Docx) { $appArgs += "`"$Docx`"" }
Log 'launch (first launch, signed out)'
$app = Start-Process $exe -ArgumentList $appArgs -PassThru
$deadline = (Get-Date).AddSeconds(240); $ready = $false
while ((Get-Date) -lt $deadline -and -not $ready) { Start-Sleep 5; try { $ready = ((& node $cdp renderer 19190 'document.readyState==="complete" && document.body.innerText.length>50') -eq 'true') } catch {} }
Log "renderer ready=$ready"
QMain 'process.mainModule.require("electron").app.getVersion()'
QMain '(()=>{const s=process.mainModule.require("electron").session.defaultSession; return {enabled:s.isSpellCheckerEnabled(), langs:s.getSpellCheckerLanguages()}})()'
QMain 'process.mainModule.require("electron").app.getLocale()'
Log 'idle 120 s (startup window)'; Start-Sleep 120; Snap 'after-startup'
QRend 'location.href'
QRend 'Array.from(document.querySelectorAll("textarea,[contenteditable=true],input[type=text]")).map(e=>({tag:e.tagName,sc:e.spellcheck,cls:String(e.className).slice(0,60),ph:e.placeholder||""}))'
Log 'type misspelled English + Chinese into the first editable fields'
QRend 'TYPE:textarea|teh quick brwon fox recieve the contarct 合同条款'  # no textarea in AWD 0.94 (chat input is contenteditable); kept for other builds
Start-Sleep 5
QRend 'TYPE:[contenteditable=true]|teh quick brwon fox recieve'
Log 'idle 120 s (typing window)'; Start-Sleep 120; Snap 'after-typing'
QMain '(()=>{const s=process.mainModule.require("electron").session.defaultSession; return {enabled:s.isSpellCheckerEnabled(), langs:s.getSpellCheckerLanguages(), available:s.availableSpellCheckerLanguages.length}})()'
# PROOF THE CHECKER RUNS: right-click the misspelled first word "teh" in the chat input; the context-menu params
# carry misspelledWord + suggestions only if a spellchecker (native or Hunspell) actually checked the text.
QMain '(()=>{const {webContents}=process.mainModule.require("electron"); globalThis.__qcm=[]; for (const w of webContents.getAllWebContents()) w.on("context-menu",(e,p)=>globalThis.__qcm.push({url:w.getURL().slice(0,60),word:p.misspelledWord,sugg:p.dictionarySuggestions})); return webContents.getAllWebContents().length})()'
$rect = QRend '(()=>{const e=document.querySelector("[contenteditable=true]"); const r=e.getBoundingClientRect(); return Math.round(r.left+8)+","+Math.round(r.top+12)})()'
$xy = ($rect -replace '"','').Split(',')
QMain "(()=>{const w=process.mainModule.require('electron').BrowserWindow.getAllWindows()[0].webContents; for (const t of ['mouseDown','mouseUp']) w.sendInputEvent({type:t,x:$($xy[0]),y:$($xy[1]),button:'right',clickCount:1}); return 'right-clicked'})()"
Start-Sleep 3
QMain 'JSON.stringify(globalThis.__qcm)'
QRend 'document.dispatchEvent(new KeyboardEvent("keydown",{key:"Escape",bubbles:true}))'
# POSITIVE CONTROL (after the measurement, labelled): point the Hunspell download URL at a local logger and ask for
# fr-FR (de-DE was used just before with the build URL). If this platform's checker downloads dictionaries, the logger sees a GET for a .bdic; if it uses the
# Windows native checker, no request arrives. Nothing leaves the runner in this step.
Log 'BUILD-OWN URL: languages [de-DE] with the build''s own dictionary URL (no override): any non-local .bdic host in the net log is the build''s real fallback destination'
QMain '(()=>{const s=process.mainModule.require("electron").session.defaultSession; s.setSpellCheckerLanguages(["de-DE"]); return s.getSpellCheckerLanguages()})()'
QRend 'TYPE:[contenteditable=true]| Vertrag Schadensersaz'
Start-Sleep 45; Snap 'after-own-url'
$listener = Start-Job -ArgumentList "$Out\control-http.log" -ScriptBlock { param($log)
  $l = [System.Net.HttpListener]::new(); $l.Prefixes.Add('http://127.0.0.1:19199/'); $l.Start()
  while ($true) { $c = $l.GetContext(); Add-Content $log "$([DateTime]::UtcNow.ToString('o')) $($c.Request.HttpMethod) $($c.Request.Url)"; $c.Response.StatusCode = 404; $c.Response.Close() } }
Start-Sleep 2
Log 'CONTROL: setSpellCheckerDictionaryDownloadURL(local logger) + languages [fr-FR]'
QMain '(()=>{const s=process.mainModule.require("electron").session.defaultSession; s.setSpellCheckerDictionaryDownloadURL("http://127.0.0.1:19199/"); s.setSpellCheckerLanguages(["fr-FR"]); return s.getSpellCheckerLanguages()})()'
QRend 'TYPE:[contenteditable=true]| Vertrag Schadensersaz'
Start-Sleep 60; Snap 'after-control'
Log "control-http.log: $(Get-Content "$Out\control-http.log" -Raw -ErrorAction SilentlyContinue)"
Stop-Job $listener
Log 'quit'
try { QMain 'process.mainModule.require("electron").app.exit(0)' } catch {}
Start-Sleep 10; Stop-Job $sampler
Get-Process | Where-Object { $_.Path -and $_.Path.StartsWith($install) } | Stop-Process -Force -ErrorAction SilentlyContinue
$net = Get-Content "$Out\netlog.json" -Raw -ErrorAction SilentlyContinue
$hosts = if ($net) { [regex]::Matches($net, 'https?://([a-zA-Z0-9.-]+)') | ForEach-Object { $_.Groups[1].Value } | Sort-Object -Unique } else { @('NO NETLOG') }
$hosts | Set-Content "$Out\netlog-hosts.txt"
$dictUrls = if ($net) { [regex]::Matches($net, 'https?://[^"\s]*(bdic|hunspell|dictionar)[^"\s]*') | ForEach-Object Value | Sort-Object -Unique } else { @() }
$dictUrls | Set-Content "$Out\netlog-dictionary-urls.txt"
Log "netlog hosts: $($hosts -join ', ')"
Log "netlog dictionary urls: $($dictUrls -join ', ')"
Log "dict files after-typing: $(Get-Content "$Out\dict-after-typing.json" -Raw)"
Log "dict files after-control: $(Get-Content "$Out\dict-after-control.json" -Raw)"
