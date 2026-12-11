@echo off
cd /d "%~dp0"
echo Stopping Bridge Background Agent...
for /f "tokens=5" %%a in ('netstat -aon ^| findstr ":48484" ^| findstr "LISTENING"') do (
    echo Killing Bridge Agent PID %%a...
    taskkill /F /PID %%a >nul 2>&1
)
taskkill /F /IM BridgeDropZone.exe >nul 2>&1
taskkill /F /IM BridgeMonitor.exe >nul 2>&1
taskkill /F /IM BridgeTray.exe >nul 2>&1
echo Bridge stopped successfully.
pause
