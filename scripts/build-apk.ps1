# SPDX-License-Identifier: GPL-3.0-or-later
# Builds uDroid APK using Android SDK command-line tools (no Gradle, same style as iDroid).
$ErrorActionPreference = "Stop"

$Root = Split-Path -Parent $PSScriptRoot
$Sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$Jar = Get-ChildItem "$Sdk\platforms\android-*\android.jar" | Sort-Object FullName | Select-Object -Last 1 -ExpandProperty FullName
$BtDir = Get-ChildItem "$Sdk\build-tools" -Directory | Sort-Object Name | Select-Object -Last 1 -ExpandProperty FullName

$Aapt2 = "$BtDir\aapt2.exe"
$D8 = "$BtDir\d8.bat"
$ZipAlign = "$BtDir\zipalign.exe"
$ApkSigner = "$BtDir\apksigner.bat"

$Out = "$Root\build\apk"
if (Test-Path $Out) { Remove-Item -Recurse -Force $Out }
New-Item -ItemType Directory -Force -Path "$Out\classes", "$Out\dex", "$Out\gen" | Out-Null

Write-Host "[1/6] Compiling resources with aapt2..."
& $Aapt2 compile --dir "$Root\app\res" -o "$Out\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }

Write-Host "[2/6] Linking base.apk..."
$AssetArgs = @()
if (Test-Path "$Root\app\assets") {
    $AssetArgs = @("-A", "$Root\app\assets")
}
& $Aapt2 link --debug-mode -o "$Out\base.apk" -I $Jar `
    --manifest "$Root\app\AndroidManifest.xml" `
    --java "$Out\gen" `
    --version-code 4 --version-name "0.2.0" `
    @AssetArgs `
    "$Out\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

Write-Host "[3/6] Compiling Java sources..."
$JavaFiles = @(Get-ChildItem "$Root\app\src", "$Out\gen" -Recurse -Filter "*.java" | Select-Object -ExpandProperty FullName)
$LibJars = @()
if (Test-Path "$Root\app\libs") {
    $LibJars = @(Get-ChildItem "$Root\app\libs" -Filter "*.jar" | Select-Object -ExpandProperty FullName)
}
$ClassPath = (@($Jar) + $LibJars) -join ";"
& javac --release 11 -Xlint:-options -encoding UTF-8 -cp $ClassPath -d "$Out\classes" $JavaFiles
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Host "[4/6] Running d8..."
$ClassFiles = @(Get-ChildItem "$Out\classes" -Recurse -Filter "*.class" | Select-Object -ExpandProperty FullName)
$DexInputs = $ClassFiles + $LibJars
& $D8 --lib $Jar --min-api 26 --output "$Out\dex" @DexInputs
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

Write-Host "[5/6] Packing classes.dex and libchrootng.so into APK..."
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open("$Out\base.apk", [System.IO.Compression.ZipArchiveMode]::Update)
try {
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
        $zip, "$Out\dex\classes.dex", "classes.dex", [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
    # Store native lib uncompressed (Android best practice for page-aligned ELF loading)
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
        $zip, "$Root\app\lib\arm64-v8a\libchrootng.so", "lib/arm64-v8a/libchrootng.so",
        [System.IO.Compression.CompressionLevel]::NoCompression) | Out-Null
} finally {
    $zip.Dispose()
}

Write-Host "[6/6] Aligning and signing APK..."
& $ZipAlign -p -f 4 "$Out\base.apk" "$Out\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

$Keystore = "$Root\build\debug.keystore"
if (-not (Test-Path $Keystore)) {
    & keytool -genkeypair -v -keystore $Keystore -storepass android -alias udroid `
        -keypass android -keyalg RSA -keysize 2048 -validity 10000 `
        -dname "CN=uDroid Debug,O=uDroid,C=CN" | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
}

$FinalApk = "$Out\udroid.apk"
& $ApkSigner sign --ks $Keystore --ks-pass pass:android --key-pass pass:android --out $FinalApk "$Out\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }

$Item = Get-Item $FinalApk
Write-Host "SUCCESS: $($Item.FullName) ($([Math]::Round($Item.Length / 1KB, 1)) KB)"
