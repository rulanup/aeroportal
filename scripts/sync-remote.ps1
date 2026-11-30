param(
    [string]$Remote = "guili@192.168.1.8",
    [string]$RemoteDir = "MCDev/aeroportal",
    [string]$Local = "D:\mc-mod\aeroportal"
)
$ErrorActionPreference = "Stop"
$tgz = Join-Path $env:TEMP "aeroportal-sync.tgz"
if (Test-Path $tgz) { Remove-Item $tgz -Force }
Push-Location $Local
try {
    tar -czf $tgz --exclude=.git --exclude=build --exclude=.gradle --exclude=run .
} finally { Pop-Location }
ssh $Remote "mkdir -p ~/$RemoteDir"
scp -q $tgz "${Remote}:~/$RemoteDir/src.tgz"
ssh $Remote "cd ~/$RemoteDir && rm -rf src scripts docs gradle build.gradle settings.gradle gradle.properties README.md .gitignore && tar -xzf src.tgz && rm -f src.tgz && chmod +x gradlew && echo '--- synced ---' && ls"