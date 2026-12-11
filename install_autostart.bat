@echo off
echo ========================================================
echo   Installing Bridge Remote to Windows Silent Startup
echo ========================================================
powershell -NoProfile -Command "$wsh = New-Object -ComObject WScript.Shell; $s = $wsh.CreateShortcut(\"$env:APPDATA\Microsoft\Windows\Start Menu\Programs\Startup\BridgeRemote.lnk\"); $s.TargetPath = 'wscript.exe'; $s.Arguments = '\"%~dp0start_bridge_silent.vbs\"'; $s.WorkingDirectory = '%~dp0'; $s.Description = 'Bridge Remote Tray Supervisor'; $s.Save()"
echo.
echo [SUCCESS] Bridge Remote (BridgeTray supervisor) will now auto-start silently when Windows boots!
echo (Runs in system tray with no command prompt window).
echo.
pause

