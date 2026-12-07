param(
    [string]$BuildRoot = $PSScriptRoot,
    [string]$Sdk = $env:ANDROID_HOME,
    [string]$SevenZip = 'C:/Program Files/7-Zip/7z.exe'
)
$ErrorActionPreference = 'Stop'
# Run after assembleRelease. Collapse unused resource names, pack files with Deflate,
# align resources and sign again with the same private keystore.properties.
$BuildRoot = [IO.Path]::GetFullPath($BuildRoot)
$inputApk = Join-Path $BuildRoot 'app/build/outputs/apk/release/app-release.apk'
$outputApk = Join-Path $BuildRoot 'app/build/outputs/apk/release/app-release-compact.apk'
$stage = Join-Path $BuildRoot ('build/compact-' + [Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $stage -Force | Out-Null
# Each run gets independent intermediate files; previous successful APKs are retained.
$unsigned = Join-Path $stage 'unsigned.apk'
$aligned = Join-Path $stage 'aligned.apk'
$files = Join-Path $stage 'files'
New-Item -ItemType Directory -Path $files | Out-Null
$tools = Join-Path $Sdk 'build-tools/36.1.0'
# Resources are referenced by stable numeric IDs; this app never resolves its own resources by name.
# AAPT changes only the table's name metadata, retaining IDs, values and all configurations.
$optimized = Join-Path $stage 'resources.apk'
& (Join-Path $tools 'aapt2.exe') optimize --collapse-resource-names -o $optimized $inputApk
if ($LASTEXITCODE) { throw 'Resource name optimization failed' }
& $SevenZip x $optimized ('-o' + $files) -y -bso0
if ($LASTEXITCODE) { throw 'APK extraction failed' }
# Store files only: ZIP directory records and Gradle provenance are not runtime resources.
$fileList = Join-Path $stage 'input-files.txt'
$names = Get-ChildItem -LiteralPath $files -Recurse -File | ForEach-Object {
    [IO.Path]::GetRelativePath($files, $_.FullName).Replace('\', '/')
} | Where-Object { $_ -notin @('META-INF/com/android/build/gradle/app-metadata.properties', 'META-INF/version-control-info.textproto') }
[IO.File]::WriteAllLines($fileList, $names, [Text.UTF8Encoding]::new($false))
Push-Location $files
try {
    & $SevenZip a -tzip -mx=9 -mm=Deflate -mfb=258 -mpass=15 -mtc=off -scsUTF-8 $unsigned ('@' + $fileList) -bso0
    if ($LASTEXITCODE) { throw 'APK compression failed' }
    # Android 11+ requires resources.arsc to be stored and aligned, not compressed.
    & $SevenZip d -tzip $unsigned resources.arsc -bso0
    if ($LASTEXITCODE) { throw 'Resource replacement failed' }
    & $SevenZip a -tzip -mx=0 -mtc=off $unsigned resources.arsc -bso0
    if ($LASTEXITCODE) { throw 'Resource storage failed' }
} finally { Pop-Location }
& (Join-Path $tools 'zipalign.exe') -f 4 $unsigned $aligned
if ($LASTEXITCODE) { throw 'APK alignment failed' }

function PropertyValue([string]$value) {
    [regex]::Replace($value, '\\(u[0-9a-fA-F]{4}|.)', {
        param($m)
        $s = $m.Groups[1].Value
        if ($s.StartsWith('u')) { return [string][char][Convert]::ToInt32($s.Substring(1),16) }
        switch -CaseSensitive ($s) { 'n' { "`n" } 'r' { "`r" } 't' { "`t" } 'f' { "`f" } default { $s } }
    })
}
$properties = @{}
foreach ($line in [IO.File]::ReadAllLines((Join-Path $BuildRoot 'keystore.properties'))) {
    if ($line -match '^\s*([^#!\s=]+)\s*=\s*(.*)$') { $properties[$Matches[1]] = PropertyValue $Matches[2] }
}
foreach ($key in @('storeFile','keyAlias','storePassword','keyPassword')) {
    if (!$properties.ContainsKey($key)) { throw ('Missing private signing property: '+$key) }
}
$store = $properties.storeFile
if (![IO.Path]::IsPathRooted($store)) { $store = Join-Path (Join-Path $BuildRoot 'app') $store }
try {
    $env:STV_COMPACT_STORE_PASSWORD = $properties.storePassword
    $env:STV_COMPACT_KEY_PASSWORD = $properties.keyPassword
    & (Join-Path $tools 'apksigner.bat') sign --ks $store --ks-key-alias $properties.keyAlias --ks-pass env:STV_COMPACT_STORE_PASSWORD --key-pass env:STV_COMPACT_KEY_PASSWORD --min-sdk-version 24 --v1-signing-enabled false --v2-signing-enabled true --v3-signing-enabled false --out $outputApk $aligned
    if ($LASTEXITCODE) { throw 'APK signing failed' }
} finally {
    Remove-Item Env:STV_COMPACT_STORE_PASSWORD,Env:STV_COMPACT_KEY_PASSWORD -ErrorAction SilentlyContinue
}
& (Join-Path $tools 'apksigner.bat') verify $outputApk
if ($LASTEXITCODE) { throw 'APK signature verification failed' }
& (Join-Path $tools 'zipalign.exe') -c 4 $outputApk
if ($LASTEXITCODE) { throw 'Final APK alignment verification failed' }
$bytes = (Get-Item -LiteralPath $outputApk).Length
if ($bytes -gt 200000) { throw "APK exceeds 200000 bytes: $bytes" }
Write-Output "Verified compact APK: $outputApk ($bytes bytes)"
