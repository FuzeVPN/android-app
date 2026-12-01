# SPDX-License-Identifier: MPL-2.0
# Destination resolution, OpenVPN 3 Core series export and non-destructive
# publication, shared by the importer and tools/test_build_provenance.ps1.
function Resolve-NativeBundleDestination([string]$ImporterDirectory) {
    return [IO.Path]::GetFullPath((Join-Path (Split-Path -Parent $ImporterDirectory) 'third_party'))
}

function Assert-NativePathHasNoLinks([string]$Path) {
    $cursor = [IO.Path]::GetFullPath($Path)
    while ($cursor) {
        if (Test-Path -LiteralPath $cursor) {
            if ((Get-Item -LiteralPath $cursor -Force).Attributes -band [IO.FileAttributes]::ReparsePoint) {
                throw "Native import refuses linked paths: $cursor"
            }
        }
        $cursor = Split-Path -Parent $cursor
    }
}

# The ordered upstream series applied to the pinned OpenVPN 3 Core
# (patches/openvpn3). `series` gives the order and the reviewed import metadata
# names each patch with its SHA-256: both must agree exactly, so no patch is
# applied that the lock has not recorded and none is skipped.
function Get-OpenVpn3CoreSeries([string]$SeriesDirectory, $Metadata) {
    $recorded = @($Metadata.localPatches)
    $seriesFile = Join-Path $SeriesDirectory 'series'
    $names = @()
    if (Test-Path -LiteralPath $seriesFile) {
        if (-not (Test-Path -LiteralPath $seriesFile -PathType Leaf)) { throw "OpenVPN 3 patch series is not a file: $seriesFile" }
        $names = @([IO.File]::ReadAllLines($seriesFile) | ForEach-Object { $_.Trim() } | Where-Object { $_ })
    }
    if ($names.Count -ne $recorded.Count) {
        throw "The OpenVPN 3 patch series lists $($names.Count) patches; the reviewed metadata records $($recorded.Count)."
    }
    $patches = [Collections.Generic.List[string]]::new()
    for ($index = 0; $index -lt $names.Count; $index++) {
        $name = $names[$index]
        if ($name -notmatch '^[0-9]{4}-[A-Za-z0-9._-]+\.patch$' -or $name.Contains('..')) {
            throw "Unsafe OpenVPN 3 patch name: $name"
        }
        if ($recorded[$index].path -cne "patches/openvpn3/$name") {
            throw "OpenVPN 3 patch $($index + 1) is $name in the series and $($recorded[$index].path) in the reviewed metadata."
        }
        $patch = Join-Path $SeriesDirectory $name
        if (-not (Test-Path -LiteralPath $patch -PathType Leaf)) { throw "OpenVPN 3 patch is missing: $patch" }
        Assert-NativePathHasNoLinks $patch
        $hash = (Get-FileHash -LiteralPath $patch -Algorithm SHA256).Hash.ToLowerInvariant()
        if ($hash -cne $recorded[$index].sha256) { throw "OpenVPN 3 patch differs from its reviewed SHA-256: $name" }
        $patches.Add([IO.Path]::GetFullPath($patch))
    }
    return ,$patches.ToArray()
}

# Applies the series to an index of the pinned commit, kept with any new object
# in a temporary directory: neither the checkout nor its object database
# changes, and replacement objects are ignored. The resulting tree must be the
# reviewed one. `git archive` then exports it with core.autocrlf=true, whatever
# the workstation sets: the locked Core bytes come from such an export (*.hpp
# and *.cpp stay LF through upstream's .gitattributes, other text files are
# CRLF), so the export reproduces them on every machine.
function Export-OpenVpn3CoreTree {
    param(
        [Parameter(Mandatory)][string]$Core,
        [Parameter(Mandatory)][string]$BaseCommit,
        [AllowEmptyCollection()][string[]]$Patches = @(),
        [Parameter(Mandatory)][ValidatePattern('^[0-9a-f]{40}$')][string]$ExpectedTree,
        [Parameter(Mandatory)][string]$Archive
    )
    $common = (& git --no-replace-objects -C $Core rev-parse --path-format=absolute --git-common-dir | Out-String).Trim()
    if ($LASTEXITCODE -ne 0 -or -not $common) { throw "Cannot locate the OpenVPN 3 object database in $Core." }
    $work = Join-Path ([IO.Path]::GetTempPath()) ('fuzevpn-openvpn3-series-' + [guid]::NewGuid().ToString('N'))
    $variables = @('GIT_INDEX_FILE', 'GIT_OBJECT_DIRECTORY', 'GIT_ALTERNATE_OBJECT_DIRECTORIES')
    $saved = @{}
    foreach ($name in $variables) { $saved[$name] = [Environment]::GetEnvironmentVariable($name, 'Process') }
    try {
        New-Item -ItemType Directory -Path (Join-Path $work 'objects') -Force | Out-Null
        [Environment]::SetEnvironmentVariable('GIT_INDEX_FILE', (Join-Path $work 'index'), 'Process')
        [Environment]::SetEnvironmentVariable('GIT_OBJECT_DIRECTORY', (Join-Path $work 'objects'), 'Process')
        [Environment]::SetEnvironmentVariable('GIT_ALTERNATE_OBJECT_DIRECTORIES', (Join-Path $common 'objects'), 'Process')
        & git --no-replace-objects -C $Core read-tree $BaseCommit
        if ($LASTEXITCODE -ne 0) { throw "Cannot read the pinned OpenVPN 3 tree $BaseCommit." }
        foreach ($patch in $Patches) {
            & git --no-replace-objects -C $Core apply --cached --check $patch
            if ($LASTEXITCODE -ne 0) { throw "The OpenVPN 3 patch does not apply cleanly: $patch" }
            & git --no-replace-objects -C $Core apply --cached $patch
            if ($LASTEXITCODE -ne 0) { throw "Unable to apply the OpenVPN 3 patch: $patch" }
        }
        $tree = (& git --no-replace-objects -C $Core write-tree | Out-String).Trim()
        if ($LASTEXITCODE -ne 0 -or $tree -cne $ExpectedTree) {
            throw "The patched OpenVPN 3 tree is '$tree', not the reviewed $ExpectedTree."
        }
        & git --no-replace-objects -C $Core -c core.autocrlf=true archive --format=zip -o $Archive $tree
        if ($LASTEXITCODE -ne 0) { throw 'Cannot export the reviewed OpenVPN source.' }
    } finally {
        # An absent variable must come back absent: PowerShell 7 turns a null
        # value into an empty variable, and git then reads an empty
        # GIT_OBJECT_DIRECTORY and refuses every repository.
        foreach ($name in $variables) {
            if ($null -eq $saved[$name]) { Remove-Item -LiteralPath "Env:$name" -ErrorAction SilentlyContinue }
            else { [Environment]::SetEnvironmentVariable($name, $saved[$name], 'Process') }
        }
        Remove-Item -LiteralPath $work -Recurse -Force -ErrorAction SilentlyContinue
    }
}

function Publish-NativeBundleStage([string]$Stage, [string]$Destination) {
    $stagePath = [IO.Path]::GetFullPath($Stage)
    $destinationPath = [IO.Path]::GetFullPath($Destination)
    $parentPath = Split-Path -Parent $destinationPath
    if ((Split-Path -Parent $stagePath) -ne $parentPath -or
        -not ([IO.Path]::GetFileName($stagePath)).StartsWith('.fuzevpn-native-import-')) {
        throw 'Native import stage must be a verified sibling of its destination.'
    }
    Assert-NativePathHasNoLinks $stagePath
    Assert-NativePathHasNoLinks $destinationPath
    if (Test-Path -LiteralPath $destinationPath) {
        throw "Refusing to replace an existing native bundle: $destinationPath"
    }
    # Same-volume directory rename publishes the complete verified bundle once.
    # An existing destination is never recursively deleted by an import.
    Move-Item -LiteralPath $stagePath -Destination $destinationPath -ErrorAction Stop
}
