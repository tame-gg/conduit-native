# Fetch ViaVersion ecosystem + runtime libraries into lib/via
# Third-party artifacts, downloaded from upstream and never committed (lib/via is gitignored).
# Licenses: THIRD-PARTY-NOTICES and docs/LICENSING_VIA.md.

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$lib = Join-Path $root "lib\via"
New-Item -ItemType Directory -Force -Path $lib | Out-Null

# Downloads name Conduit's development scripts and nothing else: no user, machine or path.
$userAgent = "Conduit-Development/1.0.4-SNAPSHOT"
$viaRepo = "https://repo.viaversion.com/everything"
$maven = "https://repo1.maven.org/maven2"

# SHA-256 of every jar this script fetches, by file name. These are what Conduit was built and
# tested against: a repository that served something else, or a proxy or mirror in the way that
# rewrote it, is caught here rather than at the far end of a build. Bumping a version means
# fetching the new jar, checking it, and putting its hash here -- the hash follows the version.
$sha256 = @{
  "viaversion-api-5.12.1-20261004.065714-26.jar"      = "3053a3fd7a754f183a7873550980d9222a75f695299a354f4015de28428b4e9a"
  "viaversion-common-5.12.1-20261004.065714-26.jar"   = "71a80c5e27389e249e60b062a55358213a060d6d7f2e37be4ee69554d95adc3d"
  "viabackwards-common-5.12.1-20261001.164013-18.jar" = "b6fc7c633575b08cdf8bc0025d08c89d7e95fb36f5c37b91be9c5a677fe9e70a"
  "viarewind-common-4.2.1-20260928.154815-1.jar"     = "5b36197451867ac2006269cc6921f783c8e7f374b8e17581ec3b447b75902518"
  "ViaLegacy-3.1.0.jar"           = "92ae9376c93aee611c891ba576576a0f501dd8d9c94b3b08f2a2e16a2d9c8e27"
  "netty-common-4.1.125.Final.jar"    = "370e82fb7a020b1d6286148b453c7a5e210259b5616feac7440ff6b7089d3b34"
  "netty-buffer-4.1.125.Final.jar"    = "d2915bf091552d823cbba91e22349dcea21c8d5cc9f2f9308bf9a9f378ab7c95"
  "netty-transport-4.1.125.Final.jar" = "808df173a36c6cb715c23276871b28c559e2e66b528ff71de074527dc5d5883f"
  "netty-codec-4.1.125.Final.jar"     = "78301327e5355c03746abd0af1d59965b6bf23e1c9ac54362adeb64e0ad5263c"
  "netty-handler-4.1.125.Final.jar"   = "fb88c7a6824ea43401d3f058e98ee317fa74996f985dccc1b80d26e24d81c97f"
  "netty-resolver-4.1.125.Final.jar"  = "fd051f7c8e7b36aa15ad9ce6017d278137f68675115d8a94a52caeebe534d60b"
  "guava-33.3.1-jre.jar"           = "4bf0e2c5af8e4525c96e8fde17a4f7307f97f8478f11c4c8e35a0e3298ae4e90"
  "failureaccess-1.0.2.jar"        = "8a8f81cf9b359e3f6dfa691a1e776985c061ef2f223c9b2c80753e1b458e8064"
  "fastutil-8.5.15.jar"            = "cffeb6673bdf1e6e4377d684df2f55ac359cf5cf6df613e05e62deeea500936a"
}

# A jar whose contents are not the ones pinned above is deleted rather than left for the build to
# pick up: a half-written download from an interrupted run looks exactly like this too.
function Confirm-Artifact([string]$path) {
  $name = Split-Path $path -Leaf
  $want = $sha256[$name]
  if (-not $want) { throw "no pinned SHA-256 for $name; add one to fetch-via.ps1 before using it" }
  $got = (Get-FileHash -Algorithm SHA256 -LiteralPath $path).Hash.ToLowerInvariant()
  if ($got -eq $want) { return }
  Remove-Item $path -Force -ErrorAction SilentlyContinue
  throw "$name is not the jar Conduit pins: expected $want, got $got. The file has been removed."
}

function Get-Artifact([string]$url, [string]$out) {
  if (Test-Path $out) {
    Confirm-Artifact $out
    Write-Host "exists $(Split-Path $out -Leaf)"
    return
  }
  Write-Host "GET $url"
  Invoke-WebRequest -Uri $url -OutFile $out -UseBasicParsing -UserAgent $userAgent
  Confirm-Artifact $out
  Write-Host "OK $(Split-Path $out -Leaf) $((Get-Item $out).Length)"
}

# Snapshot builds: the repository directory is the -SNAPSHOT line, the file carries the build stamp.
$viaVersion = "5.12.1-20261004.065714-26"
$viaBackwards = "5.12.1-20261001.164013-18"
$viaRewind = "4.2.1-20260928.154815-1"
$viaLegacy = "3.1.0"
$netty = "4.1.125.Final"
# One Guava for the whole jar: the Velocity-compatibility layer (fetch-velocity-compat.ps1) and its
# plugins use this copy too, so it is the newer of the two those sets asked for. Via runs on it.
$guava = "33.3.1-jre"
$fastutil = "8.5.15"

Get-Artifact "$viaRepo/com/viaversion/viaversion-api/5.12.1-SNAPSHOT/viaversion-api-$viaVersion.jar" (Join-Path $lib "viaversion-api-$viaVersion.jar")
Get-Artifact "$viaRepo/com/viaversion/viaversion-common/5.12.1-SNAPSHOT/viaversion-common-$viaVersion.jar" (Join-Path $lib "viaversion-common-$viaVersion.jar")
Get-Artifact "$viaRepo/com/viaversion/viabackwards-common/5.12.1-SNAPSHOT/viabackwards-common-$viaBackwards.jar" (Join-Path $lib "viabackwards-common-$viaBackwards.jar")
Get-Artifact "$viaRepo/com/viaversion/viarewind-common/4.2.1-SNAPSHOT/viarewind-common-$viaRewind.jar" (Join-Path $lib "viarewind-common-$viaRewind.jar")
Get-Artifact "$viaRepo/net/raphimc/ViaLegacy/$viaLegacy/ViaLegacy-$viaLegacy.jar" (Join-Path $lib "ViaLegacy-$viaLegacy.jar")

foreach ($artifact in @(
  "io/netty/netty-common/$netty/netty-common-$netty.jar",
  "io/netty/netty-buffer/$netty/netty-buffer-$netty.jar",
  "io/netty/netty-transport/$netty/netty-transport-$netty.jar",
  "io/netty/netty-codec/$netty/netty-codec-$netty.jar",
  "io/netty/netty-handler/$netty/netty-handler-$netty.jar",
  "io/netty/netty-resolver/$netty/netty-resolver-$netty.jar",
  "com/google/guava/guava/$guava/guava-$guava.jar",
  "com/google/guava/failureaccess/1.0.2/failureaccess-1.0.2.jar",
  "it/unimi/dsi/fastutil/$fastutil/fastutil-$fastutil.jar"
)) {
  $name = Split-Path $artifact -Leaf
  Get-Artifact "$maven/$artifact" (Join-Path $lib $name)
}

# A jar this script used to pin, left behind after a version bump, would sit on the class path
# beside its replacement: test.ps1 and build-jar.ps1 take every jar at the top of lib/via. Anything
# not pinned above is moved into superseded/, the way the runtime updater (boot/ViaUpdater) parks
# an old set: out of the class path, one copy back, and never deleted. Source jars are not class
# path and are left alone.
$superseded = Join-Path $lib "superseded"
Get-ChildItem $lib -Filter *.jar -File | Where-Object { $_.Name -notlike "*-sources.jar" -and -not $sha256.ContainsKey($_.Name) } | ForEach-Object {
  Write-Host "supersede $($_.Name)"
  New-Item -ItemType Directory -Force -Path $superseded | Out-Null
  try { Move-Item -LiteralPath $_.FullName -Destination (Join-Path $superseded $_.Name) -Force }
  catch { throw "cannot move superseded $($_.Name): a running JVM still has it open. Stop it and rerun." }
}

Write-Host "Via dependency fetch complete: $lib"
