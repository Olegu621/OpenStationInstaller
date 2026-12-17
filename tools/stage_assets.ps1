#requires -Version 7.0
param(
    [string]$RepoRoot = 'C:\Users\admin\.gemini\antigravity\scratch\OPENSTATION',
    [string]$AliceBridgeApk = 'C:\Users\admin\Desktop\AliceBridge-1.0.21 (1).apk'
)
$ErrorActionPreference = 'Stop'

$proj = Split-Path -Parent $PSScriptRoot
$assets = Join-Path $proj 'app\src\main\assets'
$fw = Join-Path $assets 'firmware'
$alice = Join-Path $assets 'alice'
$exploit = Join-Path $assets 'exploit'

foreach ($d in @($assets, $fw, (Join-Path $alice 'lib'), (Join-Path $alice 'models\ru-vosk-small'), $exploit)) {
    New-Item -ItemType Directory -Force $d | Out-Null
}

function Get-Sha([string]$Path) {
    (Get-FileHash -Path $Path -Algorithm SHA256).Hash.ToLowerInvariant()
}

function Copy-Checked([string]$Src, [string]$Dst, [string]$ExpectedSha = '') {
    if (-not (Test-Path $Src)) { throw "MISSING: $Src" }
    Copy-Item -Force $Src $Dst
    $sha = Get-Sha $Dst
    if ($ExpectedSha -and $sha -ne $ExpectedSha) {
        throw "HASH MISMATCH: $Src`n  expected $ExpectedSha`n  actual   $sha"
    }
    $len = (Get-Item $Dst).Length
    Write-Host ("  {0,-40} {1,12:N0} B  {2}" -f (Split-Path -Leaf $Dst), $len, $sha)
    return $sha
}

Write-Host '[1/4] Проверка исходников OpenStation 2.0.3'
$manifestPath = Join-Path $RepoRoot 'firmware\manifest.json'
$manifest = Get-Content -Raw $manifestPath | ConvertFrom-Json
if ($manifest.version -ne '2.0.3') { throw "Неожиданная версия прошивки: $($manifest.version)" }

Write-Host '[2/4] Копирование прошивки и моделей'
$daemonSha = Copy-Checked (Join-Path $RepoRoot 'firmware\openstationd') (Join-Path $fw 'openstationd') $manifest.files.daemon.sha256
$launcherSha = Copy-Checked (Join-Path $RepoRoot 'firmware\OpenStationLauncher.apk') (Join-Path $fw 'OpenStationLauncher.apk') $manifest.files.launcher.sha256
$imeSha = Copy-Checked (Join-Path $RepoRoot 'firmware\OpenStationIME.apk') (Join-Path $fw 'OpenStationIME.apk') $manifest.files.ime.sha256
$daemonSize = (Get-Item (Join-Path $fw 'openstationd')).Length
$launcherSize = (Get-Item (Join-Path $fw 'OpenStationLauncher.apk')).Length
$imeSize = (Get-Item (Join-Path $fw 'OpenStationIME.apk')).Length

Copy-Checked (Join-Path $RepoRoot 'assets\alice\lib\arm64-v8a\libonnxruntime.so') (Join-Path $alice 'lib\libonnxruntime.so') | Out-Null
Copy-Checked (Join-Path $RepoRoot 'assets\alice\lib\arm64-v8a\libsherpa-onnx-c-api.so') (Join-Path $alice 'lib\libsherpa-onnx-c-api.so') | Out-Null
Copy-Checked (Join-Path $RepoRoot 'assets\alice\models\silero_vad.int8.onnx') (Join-Path $alice 'models\silero_vad.int8.onnx') | Out-Null
Copy-Checked (Join-Path $RepoRoot 'assets\alice\models\ru-vosk-small\encoder.int8.onnx') (Join-Path $alice 'models\ru-vosk-small\encoder.int8.onnx') | Out-Null
Copy-Checked (Join-Path $RepoRoot 'assets\alice\models\ru-vosk-small\decoder.onnx') (Join-Path $alice 'models\ru-vosk-small\decoder.onnx') | Out-Null
Copy-Checked (Join-Path $RepoRoot 'assets\alice\models\ru-vosk-small\joiner.int8.onnx') (Join-Path $alice 'models\ru-vosk-small\joiner.int8.onnx') | Out-Null
Copy-Checked (Join-Path $RepoRoot 'assets\alice\models\ru-vosk-small\tokens.txt') (Join-Path $alice 'models\ru-vosk-small\tokens.txt') | Out-Null
Copy-Checked (Join-Path $RepoRoot 'assets\alice\cacert.pem') (Join-Path $alice 'cacert.pem') | Out-Null
# NOTE: aapt2 strips the .gz suffix and stores gzip assets uncompressed under a
# renamed entry (ym_app.tar). Keep the archive as .bin so the raw gzip bytes survive.
$ymSha = Copy-Checked (Join-Path $RepoRoot 'assets\ym_app.tar.gz') (Join-Path $assets 'ym_app.bin')

Write-Host '[3/4] Генерация манифеста установщика'
$installManifest = [ordered]@{
    name         = 'OpenStation Max'
    device       = 'yandexstation_2'
    version      = '2.0.3'
    autonomous   = $true
    changelog    = [string]$manifest.changelog
    buildTimeUtc = [string]$manifest.buildTimeUtc
    files        = [ordered]@{
        daemon   = [ordered]@{ fileName = 'openstationd'; size = $daemonSize; sha256 = $daemonSha }
        launcher = [ordered]@{ fileName = 'OpenStationLauncher.apk'; size = $launcherSize; sha256 = $launcherSha }
        ime      = [ordered]@{ fileName = 'OpenStationIME.apk'; size = $imeSize; sha256 = $imeSha }
    }
} | ConvertTo-Json -Depth 6
[IO.File]::WriteAllText((Join-Path $fw 'manifest.json'), $installManifest + "`n", [Text.UTF8Encoding]::new($false))
Write-Host ('  firmware\manifest.json (daemon/launcher/ime, ym_app sha256={0})' -f $ymSha)

Write-Host '[4/4] Извлечение эксплойта из AliceBridge APK'
if (-not (Test-Path $AliceBridgeApk)) { throw "MISSING: $AliceBridgeApk" }
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [IO.Compression.ZipFile]::OpenRead($AliceBridgeApk)
try {
    foreach ($entryName in @('assets/max/root-bridge', 'assets/max/permissive')) {
        $entry = $zip.Entries | Where-Object { $_.FullName -eq $entryName }
        if (-not $entry) { $entry = $zip.Entries | Where-Object { $_.FullName -eq "max/$($entryName.Split('/')[-1])" } }
        if (-not $entry) { throw "В APK не найден $entryName" }
        $dst = Join-Path $exploit (Split-Path -Leaf $entryName)
        $inStream = $entry.Open()
        try {
            $outStream = [IO.File]::Create($dst)
            try { $inStream.CopyTo($outStream) } finally { $outStream.Dispose() }
        } finally { $inStream.Dispose() }
        $sha = Get-Sha $dst
        Write-Host ("  {0,-40} {1,12:N0} B  {2}" -f (Split-Path -Leaf $dst), (Get-Item $dst).Length, $sha)
    }
} finally { $zip.Dispose() }

$expectedRb = 'f53c3e127a95b8f78b0934ccea73382964d35fd7b3dd21b8b0ce258f50704474'
$expectedPm = '53d9aa327156066c994ae18e842619adbf9072e14b7ab12b8deb2c9e3b7baa74'
if ((Get-Sha (Join-Path $exploit 'root-bridge')) -ne $expectedRb) { throw 'root-bridge hash mismatch' }
if ((Get-Sha (Join-Path $exploit 'permissive')) -ne $expectedPm) { throw 'permissive hash mismatch' }

$total = (Get-ChildItem $assets -Recurse -File | Measure-Object Length -Sum).Sum
Write-Host ''
Write-Host ("ИТОГО assets: {0:N0} Б ({1:N1} МБ)" -f $total, ($total / 1MB))
