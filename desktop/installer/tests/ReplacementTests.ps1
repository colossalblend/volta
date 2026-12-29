param([Parameter(Mandatory)][string]$Setup)
$ErrorActionPreference = 'Stop'
$type = [Reflection.Assembly]::LoadFrom((Resolve-Path $Setup).Path).GetType('Volta.Setup.Installer', $true)
$replace = $type.GetMethod('ReplaceFiles', [Reflection.BindingFlags]'Static,NonPublic')
if (!$replace) { throw 'Replacement method missing' }
$root = Join-Path ([IO.Path]::GetTempPath()) ([guid]::NewGuid().ToString('N'))
try {
    $live = [IO.Directory]::CreateDirectory((Join-Path $root 'live')).FullName
    $stage = [IO.Directory]::CreateDirectory((Join-Path $root 'stage')).FullName
    $files = New-Object 'System.Collections.Generic.List[string]'
    foreach ($name in 'Volta.exe','app.dll') {
        $files.Add($name)
        [IO.File]::WriteAllText((Join-Path $live $name), 'old')
        [IO.File]::WriteAllText((Join-Path $stage $name), 'new')
    }
    foreach ($dir in $live,$stage) { [IO.File]::WriteAllLines((Join-Path $dir 'install.manifest'), $files.ToArray()) }
    [IO.File]::WriteAllText((Join-Path $live 'notes.txt'), 'foreign')
    # Deny the second move after the first original has already been saved.
    $lock = [IO.File]::OpenRead((Join-Path $live 'app.dll'))
    try {
        $failed = $false
        try { $replace.Invoke($null, @($live,$stage,(Join-Path $root 'backup'),$files)) }
        catch { if ($_.Exception.GetBaseException() -isnot [IO.IOException]) { throw }; $failed = $true }
        if (!$failed) { throw 'Locked replacement unexpectedly succeeded' }
    } finally { $lock.Dispose() }
    foreach ($name in $files) {
        if ([IO.File]::ReadAllText((Join-Path $live $name)) -ne 'old') { throw 'Rollback failed' }
    }
    # Lose a staged file after validation: undo both the first new file and all original moves.
    [IO.File]::Delete((Join-Path $stage 'install.manifest'))
    $failed = $false
    try { $replace.Invoke($null, @($live,$stage,(Join-Path $root 'backup3'),$files)) }
    catch { if ($_.Exception.GetBaseException() -isnot [IO.IOException]) { throw }; $failed = $true }
    if (!$failed) { throw 'Incomplete replacement unexpectedly succeeded' }
    foreach ($name in $files) {
        if ([IO.File]::ReadAllText((Join-Path $live $name)) -ne 'old') { throw 'Partial replacement remained' }
    }
    [IO.File]::WriteAllLines((Join-Path $stage 'install.manifest'), $files.ToArray())
    $files.Add('notes.txt')
    [IO.File]::WriteAllText((Join-Path $stage 'notes.txt'), 'collision')
    $failed = $false
    try { $replace.Invoke($null, @($live,$stage,(Join-Path $root 'backup4'),$files)) }
    catch { if ($_.Exception.GetBaseException() -isnot [IO.IOException]) { throw }; $failed = $true }
    if (!$failed) { throw 'Foreign file collision accepted' }
    [void]$files.Remove('notes.txt')
    $replace.Invoke($null, @($live,$stage,(Join-Path $root 'backup2'),$files))
    foreach ($name in $files) {
        if ([IO.File]::ReadAllText((Join-Path $live $name)) -ne 'new') { throw 'Replacement failed' }
    }
    if ([IO.File]::ReadAllText((Join-Path $live 'notes.txt')) -ne 'foreign') { throw 'Foreign file changed' }
} finally {
    if (Test-Path -LiteralPath $root) { Remove-Item -LiteralPath $root -Recurse -Force }
}
