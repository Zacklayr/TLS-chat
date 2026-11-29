param(
    [string]$SourceDir = (Get-Location).Path,
    [string]$OutputDir = (Join-Path (Get-Location).Path "backups"),
    [switch]$UsePostgresDump
)
$ErrorActionPreference = "Stop"
if ([string]::IsNullOrWhiteSpace($env:BACKUP_ENCRYPTION_KEY)) {
    throw "Set BACKUP_ENCRYPTION_KEY to a base64-encoded 32-byte key."
}
if ([Convert]::FromBase64String($env:BACKUP_ENCRYPTION_KEY).Length -ne 32) { throw "Key must contain 32 bytes." }
$SourceDir = (Resolve-Path -LiteralPath $SourceDir).Path
$OutputDir = [IO.Path]::GetFullPath($OutputDir)
if ($env:FILE_STORAGE_DIR -and [IO.Path]::GetFullPath($env:FILE_STORAGE_DIR) -ne (Join-Path $SourceDir 'uploads')) {
    throw "Bundle supports SourceDir/uploads only. Stage custom FILE_STORAGE_DIR content there before backup."
}
Write-Warning "Quiesce application writes for a consistent database + local uploads/photos snapshot. S3 objects are NOT included."
$root = Split-Path -Parent $PSScriptRoot
$classpath = Join-Path $root 'target/classes'
$oldSource = $env:BACKUP_SOURCE_DIR
$oldOutput = $env:BACKUP_OUTPUT_DIR
$dumpDir = $null
try {
    $env:BACKUP_SOURCE_DIR = $SourceDir
    $env:BACKUP_OUTPUT_DIR = $OutputDir
    if ($UsePostgresDump) {
        if ([string]::IsNullOrWhiteSpace($env:DATABASE_URL)) { throw "Set DATABASE_URL (a pg_dump-compatible connection string)." }
        # pg_dump writes binary bytes itself; never route its output through a PowerShell pipeline.
        $dumpDir = Join-Path ([IO.Path]::GetTempPath()) ('tls-chat-dump-' + [Guid]::NewGuid())
        [IO.Directory]::CreateDirectory($dumpDir) | Out-Null
        $dump = Join-Path $dumpDir 'postgres.dump'
        & pg_dump --format=custom --file=$dump --dbname=$env:DATABASE_URL
        if ($LASTEXITCODE -ne 0) { throw "pg_dump failed with exit code $LASTEXITCODE; no backup published." }
        if (!(Test-Path -LiteralPath $dump -PathType Leaf) -or (Get-Item -LiteralPath $dump).Length -eq 0) { throw "pg_dump produced no data." }
        & java -cp $classpath kz.zacklayr.tlschat.EncryptedBackupApp --postgres-dump $dump
    } else {
        & java -cp $classpath kz.zacklayr.tlschat.EncryptedBackupApp
    }
    if ($LASTEXITCODE -ne 0) { throw "Encrypted backup failed with exit code $LASTEXITCODE." }
} finally {
    $env:BACKUP_SOURCE_DIR = $oldSource
    $env:BACKUP_OUTPUT_DIR = $oldOutput
    if ($dumpDir -and (Test-Path -LiteralPath $dumpDir)) {
        # Only the single known dump and its newly created empty directory are removed.
        $dump = Join-Path $dumpDir 'postgres.dump'
        if (Test-Path -LiteralPath $dump) { Remove-Item -LiteralPath $dump -Force }
        [IO.Directory]::Delete($dumpDir)
    }
}
