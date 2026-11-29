param(
    [Parameter(Mandatory = $true)][string]$BackupFile,
    [Parameter(Mandatory = $true)][string]$Destination
)
$ErrorActionPreference = "Stop"
if ([string]::IsNullOrWhiteSpace($env:BACKUP_ENCRYPTION_KEY)) { throw "Set BACKUP_ENCRYPTION_KEY to the original base64-encoded 32-byte key." }
$BackupFile = (Resolve-Path -LiteralPath $BackupFile).Path
$Destination = [IO.Path]::GetFullPath($Destination)
if (Test-Path -LiteralPath $Destination) { throw "Destination must be NEW and must not exist, even if empty." }
$root = Split-Path -Parent $PSScriptRoot
$classpath = Join-Path $root 'target/classes'
& java -cp $classpath kz.zacklayr.tlschat.EncryptedBackupApp --restore $BackupFile $Destination
if ($LASTEXITCODE -ne 0) { throw "Restore failed with exit code $LASTEXITCODE. No successful restore was reported." }
Write-Host "Authenticated bundle extracted to $Destination. Database import/cutover is a separate manual operation. S3 objects are not restored."
