$env:VCPKG_DEFAULT_TRIPLET = "x64-windows"
$env:VCPKG_ROOT            = Join-Path $PSScriptRoot "vcpkg"
$env:VCPKG_INSTALLED_DIR   = Join-Path $PSScriptRoot "vcpkg_installed"

Write-Host "VCPKG_ROOT: $env:VCPKG_ROOT" -ForegroundColor DarkGray
Write-Host "VCPKG_INSTALLED_DIR: $env:VCPKG_INSTALLED_DIR" -ForegroundColor DarkGray

$tripletDir = Join-Path $env:VCPKG_INSTALLED_DIR $env:VCPKG_DEFAULT_TRIPLET
if (-not $env:SCALANATIVE_INCLUDE_DIRS) { $env:SCALANATIVE_INCLUDE_DIRS = Join-Path $tripletDir "include" }
if (-not $env:SCALANATIVE_LIB_DIRS) { $env:SCALANATIVE_LIB_DIRS = Join-Path $tripletDir "lib" }
if (-not $env:OPENSSL_MODULES) { $env:OPENSSL_MODULES = Join-Path $tripletDir "bin" }

$llvmBin = Join-Path $env:ProgramFiles "LLVM\bin"
if ($llvmBin -notin ($env:PATH -split ';')) { $env:PATH += ";$llvmBin" }

Write-Host "SCALANATIVE_INCLUDE_DIRS: $env:SCALANATIVE_INCLUDE_DIRS" -ForegroundColor DarkGray
Write-Host "SCALANATIVE_LIB_DIRS: $env:SCALANATIVE_LIB_DIRS" -ForegroundColor DarkGray

# & "$($env:VCPKG_ROOT)\vcpkg.exe" install

if ($args.Count -gt 0) {
    $exe  = $args[0]
    $cmdArgs = $args[1..($args.Count - 1)]

    Write-Host "Executing: $exe $cmdArgs" -ForegroundColor Yellow

    & $exe @cmdArgs

    exit $LASTEXITCODE
} else {
    Write-Warning "No command provided. Environment is set for the current session only."
}

# Usage:
# .\run-env.ps1 .\vcpkg\vcpkg.exe install
# .\run-env.ps1 "$env:VCPKG_ROOT\vcpkg.exe" install
