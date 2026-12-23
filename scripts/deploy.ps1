# SPDX-License-Identifier: GPL-3.0-or-later
# Builds uDroid APK and installs it onto the connected ADB device.
$ErrorActionPreference = "Stop"

& "$PSScriptRoot\build-apk.ps1"
$Root = Split-Path -Parent $PSScriptRoot
& adb install -r "$Root\build\apk\udroid.apk"
if ($LASTEXITCODE -ne 0) { throw "adb install failed" }
& adb shell "pm grant dev.udroid.panel android.permission.POST_NOTIFICATIONS 2>/dev/null || true"
Write-Host "Installed dev.udroid.panel on connected device."
