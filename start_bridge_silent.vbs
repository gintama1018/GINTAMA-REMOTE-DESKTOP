Set fso = CreateObject("Scripting.FileSystemObject")
Set WshShell = CreateObject("WScript.Shell")
baseDir = fso.GetParentFolderName(WScript.ScriptFullName)
trayExe = fso.BuildPath(baseDir, "desktop\BridgeTray.exe")
WshShell.CurrentDirectory = baseDir

If fso.FileExists(trayExe) Then
    ' Launch BridgeTray supervisor (spawns agent.js silently with CreateNoWindow & crash auto-restart)
    WshShell.Run Chr(34) & trayExe & Chr(34), 1, False
Else
    ' Fallback if tray binary is not built: run desktop/run_all.js hidden (0 = hide window)
    WshShell.Run "cmd.exe /c node desktop/run_all.js", 0, False
End If

