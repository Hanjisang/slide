@echo off
setlocal
cd /d "%~dp0"
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\deploy-company.ps1" %*
set "EXIT_CODE=%ERRORLEVEL%"
echo.
if not "%EXIT_CODE%"=="0" (
  echo Deployment failed with exit code %EXIT_CODE%.
) else (
  echo Deployment and slide cache mount verification succeeded.
)
pause
exit /b %EXIT_CODE%
