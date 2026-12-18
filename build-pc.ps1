# Compila o app Windows (AI Sync PC) usando o toolchain Rust GNU em D:\DevTools
$ErrorActionPreference = "Stop"
$mingwBin = (Get-ChildItem "D:\DevTools\mingw" -Directory | Select-Object -First 1).FullName + "\bin"
$env:RUSTUP_HOME = "D:\DevTools\Rustup"
$env:CARGO_HOME = "D:\DevTools\Cargo"
$env:CARGO_TARGET_DIR = "D:\DevTools\cargo-target"
$env:PATH = "$mingwBin;D:\DevTools\Rustup\toolchains\stable-x86_64-pc-windows-gnullvm\bin;$env:PATH"

Push-Location "$PSScriptRoot\pc"
try {
    Write-Host "==> Compilando interface React/TypeScript..." -ForegroundColor Cyan
    npm.cmd run build

    Write-Host "==> Executando testes unitários Rust..." -ForegroundColor Cyan
    Set-Location "$PSScriptRoot\pc\src-tauri"
    cargo test --lib -j 2 -- --nocapture

    Write-Host "==> Compilando binário Release Windows..." -ForegroundColor Cyan
    cargo build --release -j 2
    Copy-Item "D:\DevTools\cargo-target\release\ai-sync-pc.exe" "$PSScriptRoot\pc\ai-sync-pc.exe" -Force
    $wv2 = Get-ChildItem "D:\DevTools\cargo-target\release\build" -Recurse -Filter "WebView2Loader.dll" -ErrorAction SilentlyContinue | Where-Object { $_.FullName -match "x64" } | Select-Object -First 1
    if ($wv2) { Copy-Item $wv2.FullName "$PSScriptRoot\pc\WebView2Loader.dll" -Force }
    Write-Host "==> Concluído! Executável em: $PSScriptRoot\pc\ai-sync-pc.exe" -ForegroundColor Green
} finally {
    Pop-Location
}
