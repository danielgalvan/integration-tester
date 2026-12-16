@echo off
setlocal
cd /d "%~dp0" || exit /b 1
echo Iniciando Integration Tester...
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0run-procedure-runner.ps1" -OpenBrowser
if errorlevel 1 (
    echo Falha ao iniciar o servidor. Confira a mensagem acima.
    pause
    exit /b 1
)
