$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot

if (-not (Get-Command node -ErrorAction SilentlyContinue)) {
  Write-Host "Node.js 20+ is required. Install Node.js, then run this script again." -ForegroundColor Red
  exit 1
}
if (-not (Get-Command codex -ErrorAction SilentlyContinue) -and -not (Get-Command codex.exe -ErrorAction SilentlyContinue)) {
  Write-Host "Codex CLI was not found in PATH. Install/sign in to Codex CLI first." -ForegroundColor Red
  exit 1
}

Write-Host "Starting GPT Gateway PC Bridge on loopback only." -ForegroundColor Green
Write-Host "Do not expose this port publicly. Stop with Ctrl+C." -ForegroundColor Yellow
node .\server.mjs
