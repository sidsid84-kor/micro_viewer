# Logs phone temperature, throttling and viewer load to a CSV over adb.
#
# Usage:
#   powershell -File thermal_log.ps1 -Serial 192.168.137.157:5555 -OutFile ..\..\logs\thermal.csv
#
# One row is written every -IntervalSeconds. The script reconnects when the
# Wi-Fi adb link drops and stops by itself after -MaxHours.

param(
    [Parameter(Mandatory = $true)][string]$Serial,
    [Parameter(Mandatory = $true)][string]$OutFile,
    [int]$IntervalSeconds = 30,
    [double]$MaxHours = 5,
    [string]$Adb = "C:\Users\sidsid84\Android\Sdk\platform-tools\adb.exe",
    [string]$Package = "com.microlens.viewer"
)

# Single-quoted here-string: the $ expressions below are for the phone's shell,
# not PowerShell. The phone-side script must not contain double quotes, because
# Windows PowerShell drops them when passing arguments to adb.exe.
$remote = @'
echo '##thermal'; dumpsys thermalservice
echo '##battery'; dumpsys battery
echo '##freq'; for f in cpu0/cpufreq/scaling_cur_freq cpu4/cpufreq/scaling_max_freq cpu4/cpufreq/scaling_cur_freq; do cat /sys/devices/system/cpu/$f 2>/dev/null || echo 0; done
echo '##proc'; p=$(pidof PACKAGE); echo pid=$p; if [ $p ]; then cat /proc/$p/stat; fi
echo '##displays'; dumpsys display | grep -c 'DisplayDeviceInfo{'
'@.Replace("PACKAGE", $Package).Replace("`r", "")

$columns = "time,elapsed_min,connected,cpu_c,battery_c,usb_port_c,pa_c,thermal_status," +
    "cool_cpu,cool_gpu,cool_battery,battery_level,battery_ma," +
    "little_cur_khz,big_max_khz,big_cur_khz,app_pid,app_cpu_pct,displays"
New-Item -ItemType Directory -Force (Split-Path -Parent $OutFile) | Out-Null
if (-not (Test-Path $OutFile)) { $columns | Out-File -Encoding ascii $OutFile }

function Get-Section([string]$text, [string]$name) {
    if ($text -match "(?s)##$name\r?\n(.*?)(?=\r?\n##|\z)") { return $Matches[1] }
    return ""
}

function Get-Value([string]$text, [string]$pattern) {
    if ($text -match $pattern) { return $Matches[1] }
    return ""
}

$start = Get-Date
$lastTicks = $null
$lastTickTime = $null
$lastPid = ""

while (((Get-Date) - $start).TotalHours -lt $MaxHours) {
    $now = Get-Date
    $raw = (& $Adb -s $Serial shell $remote 2>$null) -join "`n"

    if (-not $raw -or $raw -notmatch "##thermal") {
        # Link is down: note the gap and try to bring it back.
        "{0},{1:F1},0,,,,,,,,,,,,,,,," -f $now.ToString("yyyy-MM-dd HH:mm:ss"), ($now - $start).TotalMinutes |
            Out-File -Encoding ascii -Append $OutFile
        & $Adb connect $Serial 2>$null | Out-Null
        $lastTicks = $null
        Start-Sleep -Seconds $IntervalSeconds
        continue
    }

    $thermal = Get-Section $raw "thermal"
    # The service prints cached values first; the HAL block holds the live ones.
    $hal = $thermal
    if ($thermal -match "(?s)Current temperatures from HAL:(.*)") { $hal = $Matches[1] }
    $battery = Get-Section $raw "battery"
    $freq = (Get-Section $raw "freq") -split "\r?\n" | Where-Object { $_ -match "^\d+$" }
    $proc = Get-Section $raw "proc"

    $appPid = Get-Value $proc "pid=(\d+)"
    $cpuPct = ""
    $statLine = ($proc -split "\r?\n" | Where-Object { $_ -match "^\d+ \(" } | Select-Object -First 1)
    if ($statLine) {
        # Fields after the ") " that closes the process name: utime and stime are the 12th and 13th.
        $fields = ($statLine -replace "^.*\) ", "") -split " "
        $ticks = [long]$fields[11] + [long]$fields[12]
        if ($lastTicks -ne $null -and $appPid -eq $lastPid) {
            $seconds = ($now - $lastTickTime).TotalSeconds
            # 100 clock ticks per second; 100% means one full core.
            if ($seconds -gt 0) { $cpuPct = "{0:F0}" -f (($ticks - $lastTicks) / $seconds) }
        }
        $lastTicks = $ticks
        $lastTickTime = $now
        $lastPid = $appPid
    } else {
        $lastTicks = $null
    }

    $row = @(
        $now.ToString("yyyy-MM-dd HH:mm:ss"),
        ("{0:F1}" -f ($now - $start).TotalMinutes),
        1,
        (Get-Value $hal "mValue=([-\d.]+), mType=\d+, mName=TYPE_CPU"),
        (Get-Value $hal "mValue=([-\d.]+), mType=\d+, mName=TYPE_BATTERY"),
        (Get-Value $hal "mValue=([-\d.]+), mType=\d+, mName=TYPE_USB_PORT"),
        (Get-Value $hal "mValue=([-\d.]+), mType=\d+, mName=TYPE_POWER_AMPLIFIER"),
        (Get-Value $thermal "Thermal Status: (\d+)"),
        (Get-Value $hal "CoolingDevice\{mValue=(\d+), mType=\d+, mName=TYPE_CPU"),
        (Get-Value $hal "CoolingDevice\{mValue=(\d+), mType=\d+, mName=TYPE_GPU"),
        (Get-Value $hal "CoolingDevice\{mValue=(\d+), mType=\d+, mName=TYPE_BATTERY"),
        (Get-Value $battery "level: (\d+)"),
        (Get-Value $battery "current now: (-?\d+)"),
        # big_max_khz below 2704000 means the big cores are being capped.
        $freq[0], $freq[1], $freq[2],
        $appPid,
        $cpuPct,
        ((Get-Section $raw "displays").Trim())
    )
    ($row -join ",") | Out-File -Encoding ascii -Append $OutFile

    Start-Sleep -Seconds $IntervalSeconds
}
