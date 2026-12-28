# drone_probe.ps1
# Finds out how a WiFi toy drone talks, so a new app can be written for it.
# Run on a Windows PC that is joined to the drone's WiFi network.
# It only looks and says hello. It never sends takeoff or stick commands.
# Result: drone_probe_report.txt next to this script.

param(
    [string]$Target = '',
    [string]$AppName = '',
    [switch]$Yes,
    [switch]$Quick
)

$ErrorActionPreference = 'Continue'
$reportPath = Join-Path $PSScriptRoot 'drone_probe_report.txt'
$script:lines = New-Object System.Collections.Generic.List[string]

function Add-Line($text) {
    $script:lines.Add([string]$text)
    Write-Host $text
}

function Save-Report {
    [System.IO.File]::WriteAllLines($reportPath, $script:lines)
}

function Format-Bytes([byte[]]$b, [int]$n) {
    if ($null -eq $b -or $n -le 0) { return '(no data)' }
    $m = [Math]::Min($n, 200)
    $part = $b[0..($m - 1)]
    $hex = ($part | ForEach-Object { $_.ToString('x2') }) -join ' '
    $asc = -join ($part | ForEach-Object { if ($_ -ge 32 -and $_ -lt 127) { [char]$_ } else { '.' } })
    return "len=$n`r`n      hex  : $hex`r`n      ascii: $asc"
}

function Test-TcpPorts([string]$ip, [int[]]$ports, [int]$timeoutMs) {
    $open = @()
    $items = @()
    foreach ($p in $ports) {
        $c = New-Object System.Net.Sockets.TcpClient
        try {
            $t = $c.ConnectAsync($ip, $p)
            $items += , @($p, $c, $t)
        } catch {
            $c.Close()
        }
    }
    $tasks = @($items | ForEach-Object { $_[2] })
    if ($tasks.Count -gt 0) {
        try { [void][System.Threading.Tasks.Task]::WaitAll([System.Threading.Tasks.Task[]]$tasks, $timeoutMs) } catch { }
    }
    foreach ($it in $items) {
        $ok = $false
        try { $ok = ($it[2].Status -eq 'RanToCompletion') -and $it[1].Connected } catch { }
        if ($ok) { $open += $it[0] }
        try { $it[1].Close() } catch { }
    }
    return $open
}

function Invoke-TcpExchange([string]$ip, [int]$port, [byte[]]$send, [int]$waitMs) {
    $c = New-Object System.Net.Sockets.TcpClient
    try {
        $t = $c.ConnectAsync($ip, $port)
        if (-not $t.Wait(1500)) { return $null }
        $s = $c.GetStream()
        $s.ReadTimeout = $waitMs
        if ($null -ne $send -and $send.Length -gt 0) { $s.Write($send, 0, $send.Length) }
        $buf = New-Object byte[] 4096
        $total = 0
        try {
            while ($total -lt 4096) {
                $n = $s.Read($buf, $total, 4096 - $total)
                if ($n -le 0) { break }
                $total += $n
            }
        } catch { }
        return @{ Buf = $buf; N = $total }
    } catch {
        return $null
    } finally {
        try { $c.Close() } catch { }
    }
}

function Get-Ascii([string]$s) { return [System.Text.Encoding]::ASCII.GetBytes($s) }

# ---------------------------------------------------------------- start
Add-Line '=== DRONE PROBE REPORT ==='
Add-Line ("Time: " + (Get-Date).ToString('yyyy-MM-dd HH:mm:ss'))

if ($AppName -eq '' -and -not $Yes) {
    $AppName = Read-Host 'Type the stock app name from the printed card (or press Enter to skip)'
}
Add-Line "Stock app name (typed by user): $AppName"

# ---------------------------------------------------------------- 1. WiFi
Add-Line ''
Add-Line '--- 1. WiFi link ---'
$ssid = ''
try {
    $wl = netsh wlan show interfaces
    foreach ($l in $wl) {
        if ($l -match '^\s*(SSID|BSSID|Radio type|Authentication|Channel|Signal|State)\s*:') { Add-Line $l.Trim() }
        if ($l -match '^\s*SSID\s*:\s*(.+)$') { $ssid = $Matches[1].Trim() }
    }
} catch { Add-Line "netsh failed: $_" }

$myIp = ''
$gw = ''
$dhcp = ''
try {
    $wifi = Get-NetAdapter -Physical -ErrorAction SilentlyContinue |
        Where-Object { $_.Status -eq 'Up' -and ($_.PhysicalMediaType -match '802\.11' -or $_.Name -match 'Wi-?Fi|Wireless|WLAN') } |
        Select-Object -First 1
    if ($null -ne $wifi) {
        $cfg = Get-CimInstance Win32_NetworkAdapterConfiguration -Filter "InterfaceIndex=$($wifi.ifIndex)"
        if ($null -ne $cfg) {
            $myIp = @($cfg.IPAddress | Where-Object { $_ -match '^\d+\.\d+\.\d+\.\d+$' })[0]
            if ($null -ne $cfg.DefaultIPGateway) { $gw = @($cfg.DefaultIPGateway)[0] }
            $dhcp = $cfg.DHCPServer
            Add-Line "Adapter       : $($wifi.Name) / $($wifi.InterfaceDescription)"
            Add-Line "My IP         : $myIp"
            Add-Line "Subnet mask   : $(@($cfg.IPSubnet)[0])"
            Add-Line "Gateway       : $gw"
            Add-Line "DHCP server   : $dhcp"
        }
    } else {
        Add-Line 'No connected WiFi adapter found.'
    }
} catch { Add-Line "Adapter lookup failed: $_" }

if ($Target -eq '') {
    if ($gw) { $Target = $gw }
    elseif ($dhcp) { $Target = $dhcp }
    elseif ($myIp) { $Target = ($myIp -replace '\.\d+$', '.1') }
}
if ($Target -eq '') {
    Add-Line 'STOP: no drone address found. Join the drone WiFi first, then run this again.'
    Save-Report
    exit 1
}
Add-Line "Drone address used for the probe: $Target"

if (-not $Yes) {
    Write-Host ''
    Write-Host "WiFi network: '$ssid'   Drone address: $Target"
    $a = Read-Host 'Is this the drone WiFi network? Type Y to go on'
    if ($a -notmatch '^[Yy]') {
        Add-Line 'Stopped by user: wrong network.'
        Save-Report
        exit 1
    }
}

# ---------------------------------------------------------------- 2. ping + MAC
Add-Line ''
Add-Line '--- 2. Ping and hardware address ---'
try {
    $ping = ping -n 3 -w 1000 $Target
    foreach ($l in $ping) { if ($l -match 'TTL=|Lost|Average|unreachable|timed out') { Add-Line $l.Trim() } }
} catch { Add-Line "ping failed: $_" }
try {
    $arp = arp -a
    foreach ($l in $arp) { if ($l -match [regex]::Escape($Target) + '\s') { Add-Line ("ARP: " + $l.Trim()) } }
} catch { }

# ---------------------------------------------------------------- 3. listen first
Add-Line ''
Add-Line '--- 3. Listening 5 seconds for packets the drone sends by itself ---'
$listenPorts = @(1234, 5000, 5555, 5600, 6666, 7070, 7099, 8000, 8080, 8800, 8801, 8888, 8889, 8890, 8895, 9000, 10000, 19798, 40000, 50000)
$listeners = @()
foreach ($p in $listenPorts) {
    try {
        $u = New-Object System.Net.Sockets.UdpClient
        $u.Client.SetSocketOption([System.Net.Sockets.SocketOptionLevel]::Socket, [System.Net.Sockets.SocketOptionName]::ReuseAddress, $true)
        $u.Client.Bind((New-Object System.Net.IPEndPoint([System.Net.IPAddress]::Any, $p)))
        $listeners += , @($p, $u)
    } catch { }
}
$heard = 0
$deadline = (Get-Date).AddSeconds(5)
while ((Get-Date) -lt $deadline) {
    foreach ($it in $listeners) {
        $u = $it[1]
        $count = 0
        while ($u.Available -gt 0 -and $count -lt 3) {
            $count++
            try {
                $ep = New-Object System.Net.IPEndPoint([System.Net.IPAddress]::Any, 0)
                $d = $u.Receive([ref]$ep)
                if ($heard -lt 20) {
                    Add-Line "  heard on my UDP port $($it[0]) from $($ep.Address):$($ep.Port)  $(Format-Bytes $d $d.Length)"
                }
                $heard++
            } catch { break }
        }
    }
    Start-Sleep -Milliseconds 100
}
foreach ($it in $listeners) { try { $it[1].Close() } catch { } }
Add-Line "  packets heard: $heard"

# ---------------------------------------------------------------- 4. TCP scan
Add-Line ''
Add-Line '--- 4. TCP ports ---'
$common = @(21, 22, 23, 53, 80, 81, 443, 554, 1234, 1935, 2000, 2001, 3333, 4646, 5000, 5001, 5555, 5600, 6666, 7000, 7060, 7070, 7080, 7099, 7777, 8000, 8001, 8060, 8080, 8081, 8088, 8090, 8554, 8800, 8801, 8888, 8889, 8890, 8895, 9000, 9060, 9090, 10000, 12345, 19798, 20000, 23456, 40000, 50000, 60000)
$open = @(Test-TcpPorts $Target $common 1500)
Add-Line ("Common ports open: " + (($open | Sort-Object) -join ', '))

if (-not $Quick) {
    Write-Host 'Full sweep of all 65535 TCP ports. This takes 2 to 4 minutes...'
    $batch = 250
    for ($start = 1; $start -le 65535; $start += $batch) {
        $end = [Math]::Min($start + $batch - 1, 65535)
        $found = @(Test-TcpPorts $Target ($start..$end) 400)
        foreach ($f in $found) { if ($open -notcontains $f) { $open += $f } }
        if (($start - 1) % 5000 -eq 0) { Write-Host "  ...port $start" }
    }
    Add-Line ("All TCP ports open: " + (($open | Sort-Object) -join ', '))
} else {
    Add-Line '(Quick mode: full sweep skipped)'
}
$open = @($open | Sort-Object)
if ($open.Count -eq 0) { Add-Line 'No open TCP ports found.' }
Save-Report

# ---------------------------------------------------------------- 5. talk to TCP ports
Add-Line ''
Add-Line '--- 5. What each open TCP port says ---'
$rtspPaths = @('/', '/webcam', '/0', '/1', '/live', '/stream', '/video', '/11', '/live/ch00_0', '/cam1/h264', '/h264')
foreach ($p in $open) {
    Add-Line "[TCP $p]"
    $r = Invoke-TcpExchange $Target $p $null 1500
    if ($null -eq $r) { Add-Line '  connect failed on second try'; continue }
    Add-Line "  says on connect: $(Format-Bytes $r.Buf $r.N)"

    $http = Get-Ascii ("GET / HTTP/1.0`r`nHost: $Target`r`n`r`n")
    $r = Invoke-TcpExchange $Target $p $http 1500
    if ($null -ne $r) { Add-Line "  answer to HTTP GET: $(Format-Bytes $r.Buf $r.N)" }

    $opt = Get-Ascii ("OPTIONS rtsp://${Target}:$p/ RTSP/1.0`r`nCSeq: 1`r`nUser-Agent: probe`r`n`r`n")
    $r = Invoke-TcpExchange $Target $p $opt 1500
    $isRtsp = $false
    if ($null -ne $r -and $r.N -gt 0) {
        $txt = [System.Text.Encoding]::ASCII.GetString($r.Buf, 0, $r.N)
        if ($txt -match '^RTSP/') { $isRtsp = $true }
        Add-Line "  answer to RTSP OPTIONS: $(Format-Bytes $r.Buf $r.N)"
    }
    if ($isRtsp) {
        foreach ($path in $rtspPaths) {
            $desc = Get-Ascii ("DESCRIBE rtsp://${Target}:$p$path RTSP/1.0`r`nCSeq: 2`r`nAccept: application/sdp`r`nUser-Agent: probe`r`n`r`n")
            $r = Invoke-TcpExchange $Target $p $desc 1500
            if ($null -ne $r -and $r.N -gt 0) {
                $txt = [System.Text.Encoding]::ASCII.GetString($r.Buf, 0, $r.N)
                $first = ($txt -split "`r`n")[0]
                Add-Line "  RTSP DESCRIBE $path -> $first"
                if ($first -match ' 200 ') { Add-Line ("    " + ($txt -replace "`r`n", "`r`n    ")) }
            }
        }
    }
    Save-Report
}

# ---------------------------------------------------------------- 6. UDP hello
Add-Line ''
Add-Line '--- 6. UDP hello packets (no flight commands) ---'
$lewei = New-Object byte[] 46
$lw = Get-Ascii 'lewei_cmd'
[Array]::Copy($lw, $lewei, $lw.Length)
$hellos = @(
    @{ Name = 'one zero byte';  Data = [byte[]](0x00) },
    @{ Name = 'ef 00 04 00';    Data = [byte[]](0xef, 0x00, 0x04, 0x00) },
    @{ Name = '01 01';          Data = [byte[]](0x01, 0x01) },
    @{ Name = '63 63 01 00..';  Data = [byte[]](0x63, 0x63, 0x01, 0x00, 0x00, 0x00, 0x00) },
    @{ Name = 'lewei_cmd';      Data = $lewei },
    @{ Name = '42 76';          Data = [byte[]](0x42, 0x76) },
    @{ Name = '28';             Data = [byte[]](0x28) }
)
$udpPorts = @(1234, 2000, 2001, 3333, 4646, 5000, 5010, 5555, 5600, 6000, 6666, 7070, 7080, 7099, 7777, 8000, 8001, 8080, 8090, 8800, 8801, 8888, 8889, 8890, 8895, 9000, 9090, 10000, 12345, 19798, 20000, 23456, 25000, 40000, 50000, 60000)
$targetIp = [System.Net.IPAddress]::Parse($Target)
foreach ($p in $udpPorts) {
    $u = New-Object System.Net.Sockets.UdpClient
    $replies = 0
    $closed = $false
    try {
        $u.Client.Bind((New-Object System.Net.IPEndPoint([System.Net.IPAddress]::Any, 0)))
        $dest = New-Object System.Net.IPEndPoint($targetIp, $p)
        foreach ($h in $hellos) {
            try { [void]$u.Send($h.Data, $h.Data.Length, $dest) } catch { }
            $until = (Get-Date).AddMilliseconds(220)
            while ((Get-Date) -lt $until) {
                try {
                    if ($u.Available -gt 0) {
                        $ep = New-Object System.Net.IPEndPoint([System.Net.IPAddress]::Any, 0)
                        $d = $u.Receive([ref]$ep)
                        $replies++
                        if ($replies -le 4) {
                            Add-Line "[UDP $p] reply after '$($h.Name)' from $($ep.Address):$($ep.Port)  $(Format-Bytes $d $d.Length)"
                        }
                    } else {
                        Start-Sleep -Milliseconds 20
                    }
                } catch {
                    $closed = $true
                    break
                }
            }
            if ($closed) { break }
        }
    } catch { }
    try { $u.Close() } catch { }
    if ($replies -gt 4) { Add-Line "[UDP $p] total replies: $replies" }
    elseif ($replies -eq 0 -and $closed) { Add-Line "[UDP $p] closed" }
    elseif ($replies -eq 0) { Add-Line "[UDP $p] no reply (open or silent)" }
}

Add-Line ''
Add-Line '=== END OF REPORT ==='
Save-Report
Write-Host ''
Write-Host "Done. Report saved to: $reportPath"
