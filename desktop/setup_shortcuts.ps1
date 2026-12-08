$ws = New-Object -ComObject WScript.Shell
$sendScript = Join-Path $PSScriptRoot 'send_to_phone.js'
$dropZoneExe = Join-Path $PSScriptRoot 'BridgeDropZone.exe'

# 1. Right-Click Context Menu for all files (using .NET Registry API avoids '*' wildcard bug)
$key = [Microsoft.Win32.Registry]::CurrentUser.CreateSubKey('Software\Classes\*\shell\BridgeSendToPhone')
$key.SetValue('', 'Send to POCO M6 Pro 5G')
$key.SetValue('Icon', 'imageres.dll,-67')
$key.Close()

$cmdKey = [Microsoft.Win32.Registry]::CurrentUser.CreateSubKey('Software\Classes\*\shell\BridgeSendToPhone\command')
$cmdKey.SetValue('', ('"cmd.exe" /c node "' + $sendScript + '" "%1"'))
$cmdKey.Close()

# 2. SendTo shortcut
$sendTo = [Environment]::GetFolderPath('SendTo')
$s1 = $ws.CreateShortcut((Join-Path $sendTo 'POCO M6 Pro 5G.lnk'))
$s1.TargetPath = 'cmd.exe'
$s1.Arguments = ('/c node "' + $sendScript + '"')
$s1.IconLocation = 'imageres.dll,67'
$s1.WindowStyle = 7
$s1.Save()

# 3. Desktop shortcut
$desk = [Environment]::GetFolderPath('Desktop')
$s2 = $ws.CreateShortcut((Join-Path $desk 'POCO M6 Pro 5G Drop Zone.lnk'))
$s2.TargetPath = $dropZoneExe
$s2.IconLocation = 'imageres.dll,67'
$s2.Description = 'Drag and drop files to send to POCO M6 Pro 5G'
$s2.Save()

Write-Output "Registry Context Menu and Shortcuts created successfully."
