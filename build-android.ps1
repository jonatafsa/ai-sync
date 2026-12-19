# Compila o app Android (AI Sync APK) e executa testes criptográficos Kotlin
$ErrorActionPreference = "Stop"
$jdk = (Get-ChildItem "C:\Program Files\Microsoft\jdk-17*" -Directory | Select-Object -First 1).FullName
$gradleBin = (Get-ChildItem "D:\DevTools\Gradle" -Directory | Where-Object { $_.Name -like "gradle-*" } | Select-Object -First 1).FullName + "\bin"
$env:JAVA_HOME = $jdk
$env:ANDROID_HOME = "D:\DevTools\Android\Sdk"
$env:ANDROID_SDK_ROOT = "D:\DevTools\Android\Sdk"
$env:GRADLE_USER_HOME = "D:\DevTools\GradleHome"
$env:PATH = "$jdk\bin;$gradleBin;$env:PATH"

Push-Location "$PSScriptRoot\android"
try {
    Write-Host "==> Executando testes unitários Kotlin (criptografia)..." -ForegroundColor Cyan
    & "$gradleBin\gradle.bat" testDebugUnitTest --no-daemon --max-workers=2

    Write-Host "==> Compilando APK Debug..." -ForegroundColor Cyan
    & "$gradleBin\gradle.bat" assembleDebug --no-daemon --max-workers=2
    Write-Host "==> Concluído! APK em: $PSScriptRoot\android\app\build\outputs\apk\debug\app-debug.apk" -ForegroundColor Green
} finally {
    Pop-Location
}
