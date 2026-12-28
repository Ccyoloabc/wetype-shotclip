<#
.SYNOPSIS
    Deploy shotclip_lan.conf to a connected Android phone via ADB with 0600 permissions
    and restart com.tencent.wetype:hld so ShotClip v5 loads it immediately.
#>
[CmdletBinding()]
param(
    [string]$Serial = "",
    [string]$LanIp = "",
    [string]$TailscaleIp = "",
    [switch]$AlwaysSetPhoneClipboard
)

$ErrorActionPreference = "Stop"

$ConfigPath = Join-Path $env:USERPROFILE ".shotclip\config.json"
if (-not (Test-Path $ConfigPath)) {
    throw "G15 config not found: $ConfigPath. Run setup_g15.ps1 first."
}

$cfg = Get-Content -Raw -Encoding UTF8 $ConfigPath | ConvertFrom-Json
$token = [string]$cfg.token
$port = if ($cfg.port) { [int]$cfg.port } else { 18932 }
if ([string]::IsNullOrWhiteSpace($token) -or $token.Length -lt 32) {
    throw "Invalid token in $ConfigPath"
}

if ([string]::IsNullOrWhiteSpace($LanIp)) {
    $wlanAddr = Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue |
        Where-Object {
            $_.InterfaceAlias -match "WLAN|Wi-Fi" -and
            $_.IPAddress -match "^(10\.|172\.(1[6-9]|2[0-9]|3[01])\.|192\.168\.)"
        } | Select-Object -First 1
    if ($wlanAddr) {
        $LanIp = $wlanAddr.IPAddress
    } else {
        throw "Could not auto-detect WLAN IPv4. Pass -LanIp explicitly."
    }
}
$lanSubnet = ($LanIp.Split(".")[0..2] -join ".")

if ([string]::IsNullOrWhiteSpace($TailscaleIp)) {
    $tsAddr = Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue |
        Where-Object { $_.InterfaceAlias -match "Tailscale" -or $_.IPAddress -match "^100\.(6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7])\." } |
        Select-Object -First 1
    $TailscaleIp = if ($tsAddr) { $tsAddr.IPAddress } else { "100.125.234.6" }
}

$adbArgs = @()
if (-not [string]::IsNullOrWhiteSpace($Serial)) {
    $adbArgs += @("-s", $Serial)
}

# Verify device connected
$devOut = & adb @adbArgs get-state 2>&1
if ($LASTEXITCODE -ne 0 -or ($devOut -join "").Trim() -ne "device") {
    throw "ADB device not ready ($devOut). Connect phone or pass -Serial."
}

# Default strictly false per user decision (avoid 5s WeType cloud ghost-overwrite on G15)
$alwaysClipVal = if ($AlwaysSetPhoneClipboard) { "true" } else { "false" }

$confContent = @(
    "enabled=true"
    "lan_ip=$LanIp"
    "lan_subnet=$lanSubnet"
    "tailscale_ip=$TailscaleIp"
    "port=$port"
    "token=$token"
    "always_set_phone_clipboard=$alwaysClipVal"
) -join "`n"
$confContent += "`n"

$localTmp = Join-Path $env:TEMP ("shotclip_lan_" + [Guid]::NewGuid().ToString("N") + ".conf")
$remoteTmp = "/data/local/tmp/shotclip_lan.conf"
$targetPath = "/data/user/0/com.tencent.wetype/files/shotclip_lan.conf"

try {
    [System.IO.File]::WriteAllText($localTmp, $confContent, (New-Object System.Text.UTF8Encoding($false)))
    & adb @adbArgs push $localTmp $remoteTmp | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "adb push failed" }

    # Prefer root (su) -> fallback run-as -> fallback app-specific external files staging (non-root Android 10 & 14)
    $installed = $false
    $installMode = ""
    $uidOut = (& adb @adbArgs shell "stat -c %u:%g /data/user/0/com.tencent.wetype/files 2>/dev/null || true") -join ""
    $uidTrim = $uidOut.Trim()

    try { & adb @adbArgs shell "su -c 'mkdir -p /data/user/0/com.tencent.wetype/files && cp $remoteTmp $targetPath && chmod 600 $targetPath'" 2>$null } catch { }
    if ($LASTEXITCODE -eq 0) {
        if ($uidTrim -match "^\d+:\d+$") {
            & adb @adbArgs shell "su -c 'chown $uidTrim $targetPath'" 2>$null
        }
        $installed = $true
        $installMode = "su"
    }

    if (-not $installed) {
        try { & adb @adbArgs shell "run-as com.tencent.wetype sh -c 'cat $remoteTmp > files/shotclip_lan.conf && chmod 600 files/shotclip_lan.conf'" 2>$null } catch { }
        if ($LASTEXITCODE -eq 0) {
            $installed = $true
            $installMode = "run-as"
        }
    }

    $extDir = "/sdcard/Android/data/com.tencent.wetype/files"
    $extPath = "$extDir/shotclip_lan.conf"
    if (-not $installed) {
        & adb @adbArgs shell "mkdir -p $extDir" 2>$null
        & adb @adbArgs push $localTmp $extPath | Out-Null
        if ($LASTEXITCODE -eq 0) {
            $installed = $true
            $installMode = "external-app-files"
        }
    }

    if (-not $installed) {
        throw "Could not write $targetPath or stage $extPath via ADB."
    }

    # Verify readable (masked check: confirm non-secret keys without printing token)
    if ($installMode -eq "external-app-files") {
        $verifyOut = (& adb @adbArgs shell "grep -E '^(enabled|lan_ip|lan_subnet|tailscale_ip|port|always_set_phone_clipboard)=' $extPath") -join "`n"
        Write-Host "[OK] Staged $extPath (mode=$installMode; ShotClip v5.1 will validate, import to $targetPath 0600, and delete staging file on :hld startup or next screenshot):"
        Write-Host $verifyOut
    } else {
        $verifyOut = (& adb @adbArgs shell "su -c 'grep -E \"^(enabled|lan_ip|lan_subnet|tailscale_ip|port|always_set_phone_clipboard)=\" $targetPath' 2>/dev/null || run-as com.tencent.wetype grep -E '^(enabled|lan_ip|lan_subnet|tailscale_ip|port|always_set_phone_clipboard)=' files/shotclip_lan.conf") -join "`n"
        Write-Host "[OK] Deployed $targetPath (0600, mode=$installMode):"
        Write-Host $verifyOut
    }

    # Restart com.tencent.wetype (:hld imports and loads config on next start)
    & adb @adbArgs shell "am force-stop com.tencent.wetype" | Out-Null
    Write-Host "[OK] Restarted com.tencent.wetype (:hld will import/load shotclip_lan.conf on next startup)."

    # force-stop flips the default IME to Sogou (system rebinds while the package is stopped);
    # restore wetype as default right away so the next keyboard open still uses it.
    # Wrapped in try/catch: under $ErrorActionPreference="Stop" adb stderr becomes a
    # terminating NativeCommandError, same trap as the su/run-as fallbacks above.
    # mId is the short form from `adb shell ime list` (leading dot): the fully expanded
    # class name is rejected as "Unknown input method ... cannot be selected for user #0".
    $imeId = "com.tencent.wetype/.plugin.hld.WxHldService"
    try { & adb @adbArgs shell "ime enable $imeId" 2>$null | Out-Null } catch { }
    try { & adb @adbArgs shell "ime set $imeId" 2>$null | Out-Null } catch { }
    $defaultIme = ((& adb @adbArgs shell "settings get secure default_input_method" 2>$null) -join "").Trim()
    if ($defaultIme -eq $imeId) {
        Write-Host "[OK] Default IME restored to wetype."
    } else {
        Write-Host "[WARN] Default IME is '$defaultIme', not wetype - restore manually: adb shell ime enable $imeId; adb shell ime set $imeId"
    }

    # Read-only battery whitelist check (non-root guidance if system throttles :hld in background)
    $wlOut = ((& adb @adbArgs shell "dumpsys deviceidle whitelist" 2>$null) -join "`n")
    if ($wlOut -match "com\.tencent\.wetype") {
        Write-Host "[OK] com.tencent.wetype is in deviceidle whitelist."
    } else {
        Write-Host "[WARN] com.tencent.wetype is NOT in deviceidle whitelist - please set Battery Saver policy manually to 'No restrictions' if background screenshots lag."
    }
} finally {
    if (Test-Path $localTmp) { Remove-Item $localTmp -Force -ErrorAction SilentlyContinue }
    try { & adb @adbArgs shell "rm -f $remoteTmp" 2>$null | Out-Null } catch { }
}
