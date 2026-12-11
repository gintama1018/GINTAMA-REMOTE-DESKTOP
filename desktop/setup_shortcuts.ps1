$ws = New-Object -ComObject WScript.Shell
$sendScript = Join-Path $PSScriptRoot 'send_to_phone.js'
$dropZoneExe = Join-Path $PSScriptRoot 'BridgeDropZone.exe'

# 1. Right-Click Context Menu for all files
$key = [Microsoft.Win32.Registry]::CurrentUser.CreateSubKey('Software\Classes\*\shell\BridgeSendToPhone')
$key.SetValue('', 'Send to Bridge Phone')
$key.SetValue('Icon', 'imageres.dll,-67')
$key.Close()

$cmdKey = [Microsoft.Win32.Registry]::CurrentUser.CreateSubKey('Software\Classes\*\shell\BridgeSendToPhone\command')
$cmdKey.SetValue('', ('"cmd.exe" /c node "' + $sendScript + '" "%1"'))
$cmdKey.Close()

# 2. SendTo shortcut
$sendTo = [Environment]::GetFolderPath('SendTo')
$s1 = $ws.CreateShortcut((Join-Path $sendTo 'Bridge Phone.lnk'))
$s1.TargetPath = 'cmd.exe'
$s1.Arguments = ('/c node "' + $sendScript + '"')
$s1.IconLocation = 'imageres.dll,67'
$s1.WindowStyle = 7
$s1.Save()

# 3. Desktop shortcut
$desk = [Environment]::GetFolderPath('Desktop')
$s2 = $ws.CreateShortcut((Join-Path $desk 'Bridge Phone Drop Zone.lnk'))
$s2.TargetPath = $dropZoneExe
$s2.IconLocation = 'imageres.dll,67'
$s2.Description = 'Drag and drop files to send to your paired phone'
$s2.Save()

Write-Output "Registry Context Menu and Shortcuts created successfully."
