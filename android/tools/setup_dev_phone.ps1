# Prepares a development phone for the micro_lens viewer. Safe to run again.
#
# Before running (on the phone, by hand):
#   1. Settings > About phone > Software information > tap "Build number" 7 times.
#   2. Settings > Developer options > turn on "USB debugging".
#   3. Connect the phone DIRECTLY to the PC with a data cable (not through the hub)
#      and accept the "Allow USB debugging?" prompt with "Always allow".
#
# Usage:
#   powershell -File setup_dev_phone.ps1                  # apply settings
#   powershell -File setup_dev_phone.ps1 -Install         # also install the debug APK
#   powershell -File setup_dev_phone.ps1 -Wifi            # also switch to Wi-Fi debugging
#   powershell -File setup_dev_phone.ps1 -Undo            # re-enable everything disabled here
#   Add -Serial <id> when more than one device is attached.
#
# Every change made to the phone is listed in $DisabledPackages below, with the reason.

param(
    [string]$Serial = "",
    [switch]$Install,
    [switch]$Wifi,
    [switch]$Undo,
    [string]$Adb = "C:\Users\sidsid84\Android\Sdk\platform-tools\adb.exe",
    [string]$Apk = "$PSScriptRoot\..\app\build\outputs\apk\debug\app-debug.apk",
    [string]$Package = "com.microlens.viewer"
)

# System apps switched off on a development phone. Disabled, not removed:
# "pm enable <package>" (or -Undo) brings each one back.
$DisabledPackages = [ordered]@{
    # Samsung DeX takes over the HDMI display, so the viewer cannot draw on it.
    "com.sec.android.desktopmode.uiservice" = "Samsung DeX: takes over the HDMI display"
    "com.sec.android.app.desktoplauncher"   = "Samsung DeX launcher"
    # Background app updates load the CPU for minutes and heat the phone
    # (measured: 43 C -> 56 C, thermal status 3, while the viewer was running).
    "com.android.vending"                   = "Google Play Store: background app updates"
    "com.sec.android.app.samsungapps"       = "Galaxy Store: background app updates"
}

function Invoke-Adb {
    if ($Serial) { & $Adb -s $Serial @args } else { & $Adb @args }
}

$state = (Invoke-Adb get-state 2>$null)
if ($state -ne "device") {
    Write-Host "No phone found over adb. Check the cable and the USB debugging prompt."
    exit 1
}
"Phone: " + (Invoke-Adb shell getprop ro.product.model) + ", Android " + (Invoke-Adb shell getprop ro.build.version.release)

$installed = Invoke-Adb shell pm list packages
foreach ($name in $DisabledPackages.Keys) {
    if ($installed -notcontains "package:$name") {
        "skip     $name (not on this phone)"
        continue
    }
    if ($Undo) {
        Invoke-Adb shell pm enable $name | Out-Null
        "enabled  $name"
    } else {
        Invoke-Adb shell pm disable-user --user 0 $name | Out-Null
        "disabled $name  -  $($DisabledPackages[$name])"
    }
}
if ($Undo) { exit 0 }

if ($Install) {
    if (-not (Test-Path $Apk)) {
        Write-Host "APK not found: $Apk  (build it first with gradlew.bat assembleDebug)"
        exit 1
    }
    Invoke-Adb install -r $Apk
}

if ((Invoke-Adb shell pm list packages) -contains "package:$Package") {
    # On Android 10+ the USB permission for the microscope is only granted to
    # apps that hold CAMERA. Granting it here skips the in-app prompt.
    Invoke-Adb shell pm grant $Package android.permission.CAMERA
    "granted  CAMERA to $Package"
} else {
    "note     $Package is not installed yet; run again with -Install"
}

if ($Wifi) {
    # The phone must already be on a network this PC can reach, e.g. the PC's
    # mobile hotspot. Lasts until the phone reboots.
    $ip = (Invoke-Adb shell "ip -f inet addr show wlan0 | grep inet") -replace '.*inet (\d+\.\d+\.\d+\.\d+).*', '$1'
    if ($ip -notmatch '^\d+\.\d+\.\d+\.\d+$') {
        Write-Host "The phone has no Wi-Fi address. Connect it to the PC hotspot first."
        exit 1
    }
    Invoke-Adb tcpip 5555 | Out-Null
    Start-Sleep -Seconds 4
    & $Adb connect "${ip}:5555"
    "wifi     use -Serial ${ip}:5555 from now on; the cable can be unplugged"
}
