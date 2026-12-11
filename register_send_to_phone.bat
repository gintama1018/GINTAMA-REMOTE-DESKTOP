@echo off
echo ========================================================
echo   Setting up "Send to Paired Phone" Windows Integration
echo ========================================================

powershell -ExecutionPolicy Bypass -File "%~dp0desktop\setup_shortcuts.ps1"

echo.
echo [OK] Integration Complete!
echo You can now:
echo  1. Drag and drop any file(s) onto the floating Bridge Drop Zone.
echo  2. Right-click ANY file in File Explorer and click "Send to Paired Phone".
echo  3. Right-click ANY file(s) -^> Send to -^> "Paired Phone".
echo ========================================================
pause
