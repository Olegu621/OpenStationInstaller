param(
    [string]$Ndk = $env:ANDROID_NDK_HOME,
    [string]$Source = "tools\os_boot.c",
    [string]$Output = "work\os-boot"
)
$ErrorActionPreference = "Stop"
if (-not $Ndk) {
    throw "ANDROID_NDK_HOME is not set; pass -Ndk <path to Android NDK>."
}
$bin = Join-Path $Ndk "toolchains\llvm\prebuilt\windows-x86_64\bin"
$clang = Join-Path $bin "aarch64-linux-android28-clang.cmd"
$readelf = Join-Path $bin "llvm-readelf.exe"
if (-not (Test-Path $clang) -or -not (Test-Path $readelf)) {
    throw "NDK LLVM toolchain not found under $bin"
}
New-Item -ItemType Directory -Force -Path (Split-Path -Parent $Output) | Out-Null
# -fno-emulated-tls is required so the 64-byte aligned anchor in os_boot.c
# lands in a native PT_TLS segment; Android 9 ARM64 Bionic aborts at startup
# when PT_TLS p_align < 64 (gate-57 hardware run, os-boot --check).
& $clang -Os -static -fno-emulated-tls -Wall -Wextra -Werror -s -o $Output $Source
if ($LASTEXITCODE -ne 0) {
    exit $LASTEXITCODE
}
$headers = (& $readelf -l $Output) -join "`n"
$headers = $headers -replace "`e\[[0-9;]*m", ""
if ($headers -notmatch "(?m)^\s*TLS\s+\S+\s+\S+\s+\S+\s+\S+\s+\S+\s+\S+\s+(0x[0-9a-fA-F]+)\s*$") {
    Write-Error "PT_TLS program header not found in $Output"
    exit 1
}
$tlsAlign = [Convert]::ToInt64($Matches[1].Substring(2), 16)
if ($tlsAlign -lt 64) {
    Write-Error "PT_TLS p_align=$tlsAlign < 64: Android 9 ARM64 Bionic rejects this binary (missing -fno-emulated-tls?)"
    exit 1
}
$item = Get-Item $Output
$sha = (Get-FileHash $Output -Algorithm SHA256).Hash.ToLowerInvariant()
Write-Output "PT_TLS p_align=$tlsAlign (OK)"
Write-Output "SIZE=$($item.Length)"
Write-Output "SHA256=$sha"
