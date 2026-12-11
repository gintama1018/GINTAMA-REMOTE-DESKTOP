@echo off
setlocal
set CSC=%WINDIR%\Microsoft.NET\Framework64\v4.0.30319\csc.exe
if not exist "%CSC%" (
  echo [Bridge] .NET Framework 4 csc.exe not found at "%CSC%"
  exit /b 1
)

set DIR=%~dp0
echo [1/4] Building bridge_native.exe...
"%CSC%" /nologo /optimize+ /out:"%DIR%bridge_native.exe" /r:System.Drawing.dll /r:System.Windows.Forms.dll "%DIR%bridge_tools.cs" || exit /b 1

echo [2/4] Building volume_control.exe...
"%CSC%" /nologo /optimize+ /out:"%DIR%volume_control.exe" "%DIR%volume_control.cs" || exit /b 1

echo [3/4] Building BridgeMonitor.exe...
"%CSC%" /nologo /optimize+ /out:"%DIR%BridgeMonitor.exe" /r:System.Windows.Forms.dll /r:%WINDIR%\Microsoft.NET\Framework64\v4.0.30319\System.Runtime.dll /r:%WINDIR%\Microsoft.NET\Framework64\v4.0.30319\System.Runtime.InteropServices.WindowsRuntime.dll /r:%WINDIR%\System32\WinMetadata\Windows.UI.winmd /r:%WINDIR%\System32\WinMetadata\Windows.Foundation.winmd /r:%WINDIR%\System32\WinMetadata\Windows.ApplicationModel.winmd "%DIR%BridgeMonitor.cs" || exit /b 1

echo [4/5] Building BridgeDropZone.exe...
"%CSC%" /nologo /optimize+ /target:winexe /out:"%DIR%BridgeDropZone.exe" /r:System.Drawing.dll /r:System.Windows.Forms.dll "%DIR%BridgeDropZone.cs" || exit /b 1

echo [5/5] Building BridgeTray.exe...
"%CSC%" /nologo /optimize+ /target:winexe /out:"%DIR%BridgeTray.exe" /r:System.Drawing.dll /r:System.Windows.Forms.dll /r:System.Web.Extensions.dll "%DIR%BridgeTray.cs" || exit /b 1

echo [Bridge] All native Windows helpers built successfully.
