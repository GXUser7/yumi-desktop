param(
    [string]$GoExe = 'go',
    [string]$InnoCompiler = '',
    [switch]$SkipTests,
    [switch]$Portable,
    [switch]$IncludePortable,
    [switch]$InstallerOnly,
    [switch]$Offline
)
$ErrorActionPreference = 'Stop'
if ($Portable -and $InstallerOnly) {
    throw 'Cannot combine -Portable and -InstallerOnly.'
}
$buildInstaller = -not $Portable -or $IncludePortable
$buildPortable = -not $InstallerOnly

function Write-Sha256File([string]$FilePath) {
    $item = Get-Item -LiteralPath $FilePath
    $hash = (Get-FileHash -LiteralPath $item.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
    $line = "$hash  $($item.Name)"
    [System.IO.File]::WriteAllText("$($item.FullName).sha256", "$line`n", [System.Text.Encoding]::ASCII)
    Write-Output $line
}

function New-PortableZip([string]$SourceDir, [string]$RootEntryName, [string]$ZipPath) {
    Add-Type -AssemblyName System.IO.Compression
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    if (Test-Path -LiteralPath $ZipPath) {
        Remove-Item -LiteralPath $ZipPath -Force
    }
    $resolvedSource = (Resolve-Path -LiteralPath $SourceDir).Path.TrimEnd('\', '/')
    $prefixLength = $resolvedSource.Length + 1
    $files = @(Get-ChildItem -LiteralPath $resolvedSource -File -Recurse | Sort-Object FullName)
    if ($files.Count -eq 0) {
        throw "Portable staging directory is empty: $SourceDir"
    }
    $archive = [System.IO.Compression.ZipFile]::Open($ZipPath, [System.IO.Compression.ZipArchiveMode]::Create)
    try {
        foreach ($file in $files) {
            $relative = $file.FullName.Substring($prefixLength).Replace('\', '/')
            $entryName = "$RootEntryName/$relative"
            [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
                $archive,
                $file.FullName,
                $entryName,
                [System.IO.Compression.CompressionLevel]::Optimal
            ) | Out-Null
        }
    } finally {
        $archive.Dispose()
    }
}

$projectRoot = Split-Path -Parent $PSScriptRoot
Push-Location $projectRoot
try {
    if (-not $env:JAVA_HOME -or -not (Test-Path -LiteralPath (Join-Path $env:JAVA_HOME 'bin/java.exe'))) {
        throw "Set JAVA_HOME to a valid JDK 21 installation (current: '$env:JAVA_HOME')."
    }
    $env:GOTOOLCHAIN = 'local'
    # Four places say which version this is, and an installer whose title disagrees with its
    # About line is the kind of thing nobody notices until a bug report quotes the wrong one.
    # desktop/build.gradle.kts holds it as `releaseVersion`; the macOS bundle spells it without
    # the leading zero (jpackage refuses one), so the raw packageVersion is not the gate there.
    $versions = @{
        'build.gradle.kts' = [regex]::Match((Get-Content -Raw build.gradle.kts), 'version = "([^"]+)"').Groups[1].Value
        'desktop/build.gradle.kts' = [regex]::Match((Get-Content -Raw desktop/build.gradle.kts), 'releaseVersion = "([^"]+)"').Groups[1].Value
        'installer/Yumi.iss' = [regex]::Match((Get-Content -Raw installer/Yumi.iss), '#define AppVersion "([^"]+)"').Groups[1].Value
        'BuildInfo.kt' = [regex]::Match((Get-Content -Raw desktop/src/main/kotlin/com/yumi/desktop/BuildInfo.kt), 'AppVersion = "([^"]+)"').Groups[1].Value
    }
    $uniqueVersions = @($versions.Values | Where-Object { -not [string]::IsNullOrWhiteSpace($_) } | Sort-Object -Unique)
    if ($uniqueVersions.Count -ne 1 -or ($versions.Values | Where-Object { [string]::IsNullOrWhiteSpace($_) }).Count -gt 0) {
        throw ('Version mismatch: ' + (($versions.GetEnumerator() | ForEach-Object { "$($_.Key)=$($_.Value)" }) -join ', '))
    }
    $version = $uniqueVersions[0]

    $gradleArgs = @('--console=plain')
    if ($Offline) { $gradleArgs += '--offline' }

    New-Item -ItemType Directory -Force -Path runtime/licenses,dist | Out-Null
    if (-not $SkipTests) {
        & ./gradlew.bat :logic:test :platform:test :desktop:test --rerun-tasks @gradleArgs
        if ($LASTEXITCODE -ne 0) { throw 'JVM tests failed.' }
        & $GoExe -C service test ./... -count=1
        if ($LASTEXITCODE -ne 0) { throw 'Service tests failed.' }
    }
    & $GoExe -C service build -trimpath -ldflags '-s -w' -o ../runtime/yumi-service.exe .
    if ($LASTEXITCODE -ne 0) { throw 'Service build failed.' }
    $composeBinaries = Join-Path $projectRoot 'desktop/build/compose/binaries/main'
    if (Test-Path -LiteralPath $composeBinaries) { Remove-Item -LiteralPath $composeBinaries -Recurse -Force }
    & ./gradlew.bat :desktop:createDistributable @gradleArgs
    if ($LASTEXITCODE -ne 0) { throw 'Desktop build failed.' }
    $appImage = Join-Path $composeBinaries 'app/Yumi'
    if (-not (Test-Path -LiteralPath (Join-Path $appImage 'Yumi.exe'))) {
        throw "Expected jpackage app image not found at $appImage"
    }
    if (-not (Test-Path -LiteralPath (Join-Path $projectRoot 'runtime/wintun.dll'))) {
        throw 'Run tools/bootstrap.ps1 to obtain the verified Wintun runtime.'
    }
    & $PSScriptRoot/collect-licenses.ps1 -GoExe $GoExe

    if ($buildInstaller) {
        if (-not $InnoCompiler) { $InnoCompiler = Join-Path $projectRoot '.local/tools/inno/ISCC.exe' }
        if (-not (Test-Path -LiteralPath $InnoCompiler)) {
            throw "Inno Setup compiler not found at $InnoCompiler. Run tools/bootstrap.ps1 or pass -Portable."
        }
        $installerPath = Join-Path $projectRoot "dist/Yumi-Desktop-$version-windows-x64-setup.exe"
        Remove-Item -LiteralPath $installerPath,"$installerPath.sha256" -Force -ErrorAction SilentlyContinue
        & $InnoCompiler installer/Yumi.iss
        if ($LASTEXITCODE -ne 0) { throw 'Installer build failed.' }
        if (-not (Test-Path -LiteralPath $installerPath)) { throw "Expected installer not found: $installerPath" }
        Write-Sha256File $installerPath
    }

    if ($buildPortable) {
        $portableName = "Yumi-Desktop-$version-windows-x64-portable"
        $portableStageRoot = Join-Path $projectRoot 'desktop/build/portable'
        $portableDir = Join-Path $portableStageRoot $portableName
        $portableZip = Join-Path $projectRoot "dist/$portableName.zip"
        if (Test-Path -LiteralPath $portableDir) {
            Remove-Item -LiteralPath $portableDir -Recurse -Force
        }
        Remove-Item -LiteralPath $portableZip,"$portableZip.sha256" -Force -ErrorAction SilentlyContinue
        New-Item -ItemType Directory -Force -Path $portableDir,(Join-Path $portableDir 'service'),(Join-Path $portableDir 'licenses') | Out-Null

        Get-ChildItem -LiteralPath $appImage -Force | ForEach-Object {
            Copy-Item -LiteralPath $_.FullName -Destination $portableDir -Recurse -Force
        }

        # Keep a single Windows service copy side-by-side with wintun.dll in service\.
        $dupService = Join-Path $portableDir 'app/resources/service/yumi-service.exe'
        if (Test-Path -LiteralPath $dupService) {
            Remove-Item -LiteralPath $dupService -Force
            $dupServiceDir = Split-Path -Parent $dupService
            if ((Test-Path -LiteralPath $dupServiceDir) -and @(Get-ChildItem -LiteralPath $dupServiceDir -Force).Count -eq 0) {
                Remove-Item -LiteralPath $dupServiceDir -Force
            }
        }
        $uninstaller = Join-Path $portableDir 'unins000.exe'
        if (Test-Path -LiteralPath $uninstaller) {
            Remove-Item -LiteralPath $uninstaller -Force
        }

        Copy-Item -LiteralPath (Join-Path $projectRoot 'runtime/yumi-service.exe') -Destination (Join-Path $portableDir 'service/yumi-service.exe') -Force
        Copy-Item -LiteralPath (Join-Path $projectRoot 'runtime/wintun.dll') -Destination (Join-Path $portableDir 'service/wintun.dll') -Force
        Get-ChildItem -LiteralPath (Join-Path $projectRoot 'runtime/licenses') -Force | ForEach-Object {
            Copy-Item -LiteralPath $_.FullName -Destination (Join-Path $portableDir 'licenses') -Recurse -Force
        }
        Copy-Item -LiteralPath (Join-Path $projectRoot 'LICENSE') -Destination (Join-Path $portableDir 'LICENSE') -Force
        Copy-Item -LiteralPath (Join-Path $projectRoot 'README.md') -Destination (Join-Path $portableDir 'README.md') -Force

        $markerText = "Yumi Desktop Portable Mode marker.`nKeep this file next to Yumi to store settings, subscriptions, and runtime data in ./data.`n"
        [System.IO.File]::WriteAllText((Join-Path $portableDir 'yumi.portable'), $markerText, [System.Text.UTF8Encoding]::new($false))

        foreach ($required in @('Yumi.exe', 'app', 'runtime', 'service/yumi-service.exe', 'service/wintun.dll', 'licenses', 'LICENSE', 'README.md', 'yumi.portable')) {
            if (-not (Test-Path -LiteralPath (Join-Path $portableDir $required))) {
                throw "Portable layout missing required entry: $required"
            }
        }
        if (Test-Path -LiteralPath (Join-Path $portableDir 'unins000.exe')) {
            throw 'Portable layout must not contain unins000.exe.'
        }

        New-PortableZip -SourceDir $portableDir -RootEntryName $portableName -ZipPath $portableZip
        Write-Output "Portable directory: $portableDir"
        Write-Sha256File $portableZip
    }
} finally { Pop-Location }
