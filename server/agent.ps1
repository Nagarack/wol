# WOL_AGENT
# Agent : extinction + Chroniques (lancer / arreter / etat). Lance au demarrage, en SYSTEM.
$cfg    = Get-Content "C:\wol\config.json" -Raw | ConvertFrom-Json
$agentVersion = 46

# --- Script d'auto-login au démarrage : l'agent le tient à jour (journal dans C:\wol\boot.log) ---
$bootScript = @'
# Lance au demarrage (SYSTEM). Auto-login UNIQUEMENT si le reveil vient de l'appli. Journal : C:\wol\boot.log
$log = "C:\wol\boot.log"
function Log($m) {
    try {
        if ((Test-Path $log) -and (Get-Item $log).Length -gt 200KB) { Remove-Item $log -Force }
        Add-Content -Path $log -Value ("{0} {1}" -f (Get-Date -Format "yyyy-MM-dd HH:mm:ss"), $m)
    } catch { }
}
$cfg = Get-Content "C:\wol\config.json" -Raw | ConvertFrom-Json
$key = "HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion\Winlogon"
Log "demarrage du PC"
$pending = $false; $reached = $false
for ($i = 0; $i -lt 90; $i++) {          # attend le reseau et la tablette (~4 min max)
    try {
        $r = Invoke-RestMethod -Uri "http://$($cfg.server):8080/consume-wake" -Headers @{ "X-Secret" = $cfg.secret } -TimeoutSec 3
        $pending = [bool]$r.pending; $reached = $true
        break
    } catch { Start-Sleep -Seconds 2 }
}
$w = Get-ItemProperty $key -ErrorAction SilentlyContinue
$hasPwd = $false
try { $hasPwd = Test-Path "HKLM:\SECURITY\Policy\Secrets\DefaultPassword" } catch { }
$pl = $null
try { $pl = (Get-ItemProperty "HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion\PasswordLess\Device" -ErrorAction Stop).DevicePasswordLessBuildVersion } catch { }
Log ("tablette joignable=$reached reveil_demande=$pending utilisateur=$($w.DefaultUserName) mot_de_passe_autologon=$hasPwd passwordless=$pl")
if (-not $reached) { Log "tablette injoignable : pas d'auto-login (reseau ou adresse de la tablette ?)" }
if ($pending) {
    if (@(Get-Process explorer -ErrorAction SilentlyContinue).Count -gt 0) {
        Log "session deja ouverte : pas de redemarrage"
    } else {
        Set-ItemProperty -Path $key -Name AutoAdminLogon -Value "1"
        Log "auto-login arme, redemarrage"
        shutdown /r /t 0                  # redemarre une fois : la session s'ouvre toute seule
        exit
    }
}
Start-Sleep -Seconds 60                   # laisse Windows finir un eventuel auto-login
Set-ItemProperty -Path $key -Name AutoAdminLogon -Value "0"
Log ("auto-login desarme ; session ouverte=" + (@(Get-Process explorer -ErrorAction SilentlyContinue).Count -gt 0))
'@

$clickScript = @'
param($Exe, $ArgLine, $X, $Y, $Wait)
$log = "C:\wol\run.log"
function L($m) { Add-Content -Path $log -Value ((Get-Date -Format "yyyy-MM-dd HH:mm:ss") + " " + $m) }
Add-Type @"
using System;
using System.Collections.Generic;
using System.Runtime.InteropServices;
public class WolWin {
  [StructLayout(LayoutKind.Sequential)] public struct RECT { public int Left, Top, Right, Bottom; }
  public delegate bool EnumProc(IntPtr h, IntPtr l);
  [DllImport("user32.dll")] public static extern bool EnumWindows(EnumProc p, IntPtr l);
  [DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr h);
  [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr h, out int pid);
  [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr h, out RECT r);
  [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr h);
  [DllImport("user32.dll")] public static extern bool SetCursorPos(int x, int y);
  [DllImport("user32.dll")] public static extern void mouse_event(int f, int dx, int dy, int d, int e);
  [DllImport("user32.dll")] public static extern bool SetProcessDPIAware();
  public static List<long[]> All() {
    List<long[]> list = new List<long[]>();
    EnumWindows(delegate(IntPtr h, IntPtr l) {
      if (IsWindowVisible(h)) {
        RECT r; int pid;
        GetWindowRect(h, out r); GetWindowThreadProcessId(h, out pid);
        list.Add(new long[] { (long)h, pid, r.Left, r.Top, r.Right, r.Bottom });
      }
      return true;
    }, IntPtr.Zero);
    return list;
  }
}
"@
[void][WolWin]::SetProcessDPIAware()
try {
    if ($ArgLine) { Start-Process -FilePath $Exe -ArgumentList $ArgLine -WorkingDirectory (Split-Path -Parent $Exe) }
    else { Start-Process -FilePath $Exe -WorkingDirectory (Split-Path -Parent $Exe) }
    $name = [IO.Path]::GetFileNameWithoutExtension($Exe)
    $dir = (Split-Path -Parent $Exe).ToLower()
    $end = (Get-Date).AddSeconds([int]$Wait)
    $best = $null
    $stable = 0
    while ((Get-Date) -lt $end -and $stable -lt 6) {
        Start-Sleep -Milliseconds 700
        $best = $null
        foreach ($w in [WolWin]::All()) {
            $wd = $w[4] - $w[2]; $ht = $w[5] - $w[3]
            if ($wd -lt 300 -or $ht -lt 200) { continue }
            $pp = Get-Process -Id ([int]$w[1]) -ErrorAction SilentlyContinue
            if (-not $pp) { continue }
            $path = ""
            try { $path = [string]$pp.Path } catch { }
            if ($pp.ProcessName -eq $name -or $path.ToLower().StartsWith($dir)) {
                if (-not $best -or ($wd * $ht) -gt (($best[4] - $best[2]) * ($best[5] - $best[3]))) { $best = $w }
            }
        }
        if ($best) { $stable++ } else { $stable = 0 }
    }
    if (-not $best) {
        $cand = ([WolWin]::All() | Where-Object { ($_[4] - $_[2]) -ge 300 } | ForEach-Object { ((Get-Process -Id ([int]$_[1]) -ErrorAction SilentlyContinue).ProcessName) + ":" + ($_[2..5] -join ",") }) -join " | "
        L ("fenetre introuvable (" + $name + ") ; visibles : " + $cand)
        exit
    }
    Start-Sleep -Seconds 2
    $h = [IntPtr]([long]$best[0])
    $r = New-Object WolWin+RECT
    [void][WolWin]::GetWindowRect($h, [ref]$r)
    if (($r.Right - $r.Left) -lt 300) { L "fenetre invalide"; exit }
    [void][WolWin]::SetForegroundWindow($h)
    Start-Sleep -Milliseconds 400
    $cx = [int]($r.Left + ($r.Right - $r.Left) * [double]$X / 100)
    $cy = [int]($r.Top + ($r.Bottom - $r.Top) * [double]$Y / 100)
    [void][WolWin]::SetCursorPos($cx - 3, $cy - 2)
    Start-Sleep -Milliseconds 300
    [void][WolWin]::SetCursorPos($cx, $cy)
    Start-Sleep -Milliseconds 300
    [WolWin]::mouse_event(2, 0, 0, 0, 0)
    Start-Sleep -Milliseconds 80
    [WolWin]::mouse_event(4, 0, 0, 0, 0)
    L ("clic en " + $cx + "," + $cy + " (fenetre " + $r.Left + "," + $r.Top + "," + $r.Right + "," + $r.Bottom + ")")
} catch { L ("erreur : " + $_.Exception.Message) }
'@
try {
    $bootPath = "C:\wol\boot.ps1"
    $cur = if (Test-Path $bootPath) { Get-Content $bootPath -Raw } else { "" }
    if ($cur.Trim() -ne $bootScript.Trim()) { Set-Content -Path $bootPath -Value $bootScript -Encoding ASCII }
} catch { }
$task   = "WOL Chroniques"
$folder = "C:\Users\Baka\Desktop\Chroniques"
# Programmes ouverts "sur" le dossier mais qui ne sont pas le serveur : ignores
$docker = "C:\Program Files\Docker\Docker\resources\bin\docker.exe"
if (-not (Test-Path $docker)) { $docker = "docker" }
$dstatus = "C:\wol\docker_status.json"
$mstatus = "C:\wol\music.json"
$ignore = @("explorer.exe","code.exe","notepad.exe","notepad++.exe","msedge.exe","chrome.exe","firefox.exe","conhost.exe","git.exe")

function Get-GameProcs {
    $all = @(Get-CimInstance Win32_Process)
    $set = @{}
    foreach ($p in $all) {
        if ($p.CommandLine -and $p.CommandLine -like "*$folder*" -and ($ignore -notcontains $p.Name.ToLower())) {
            $set[[int]$p.ProcessId] = $p
        }
    }
    do {   # ajoute les processus enfants
        $added = $false
        foreach ($p in $all) {
            if (-not $set.ContainsKey([int]$p.ProcessId) -and $set.ContainsKey([int]$p.ParentProcessId) -and $p.Name.ToLower() -ne "conhost.exe") {
                $set[[int]$p.ProcessId] = $p; $added = $true
            }
        }
    } while ($added)
    return @($set.Values)
}
function Test-GameRunning {
    if ((Get-GameProcs).Count -gt 0) { return $true }
    $t = Get-ScheduledTask -TaskName $task -ErrorAction SilentlyContinue
    return [bool]($t -and $t.State -eq "Running")
}

# Appel a docker avec delai maximal : si le moteur est fige, on tue le processus au lieu de bloquer l'agent
function Invoke-DockerT([string]$argLine, [int]$sec = 8) {
    $res = @{ ok = $false; timeout = $false; out = "" }
    try {
        $psi = New-Object Diagnostics.ProcessStartInfo
        $psi.FileName = $docker; $psi.Arguments = $argLine
        $psi.RedirectStandardOutput = $true; $psi.RedirectStandardError = $true
        $psi.UseShellExecute = $false; $psi.CreateNoWindow = $true
        $p = [Diagnostics.Process]::Start($psi)
        $so = $p.StandardOutput.ReadToEndAsync(); $null = $p.StandardError.ReadToEndAsync()
        if (-not $p.WaitForExit($sec * 1000)) {
            try { & taskkill.exe /F /T /PID $p.Id 2>&1 | Out-Null } catch { }
            $res.timeout = $true
            return $res
        }
        [void]$so.Wait(2000)
        $res.ok = ($p.ExitCode -eq 0)
        if ($so.IsCompleted) { $res.out = [string]$so.Result }
    } catch { }
    return $res
}

function Get-DockerDir {
    $r = Invoke-DockerT "ps -q" 6
    if (-not $r.ok) { return $null }
    foreach ($id in @($r.out -split "\r?\n" | Where-Object { $_ })) {
        $q = Invoke-DockerT "inspect $id" 6
        if (-not $q.ok) { continue }
        try { $i = ($q.out | ConvertFrom-Json)[0] } catch { continue }
        $d = $i.Config.Labels.'com.docker.compose.project.working_dir'
        if ($d) { return $d }
    }
    return $null
}
# Mise a jour des conteneurs : pull + up -d, etat ecrit dans un fichier (lu via /docker/status)
$dockerJob = {
    param($docker, $dir, $statusFile)
    function St($s, $u, $m) { (@{ state = $s; updated = @($u); msg = $m } | ConvertTo-Json -Compress) | Set-Content $statusFile -Encoding UTF8 }
    function Imgs { $h = @{}; foreach ($id in @(& $docker ps -q)) { $i = (& $docker inspect $id | ConvertFrom-Json)[0]; $h[$i.Name.TrimStart('/')] = $i.Image }; return $h }
    try {
        Set-Location $dir
        St "running" @() "Telechargement des images"
        $before = Imgs
        & $docker compose pull 2>&1 | Out-Null
        St "running" @() "Redemarrage des conteneurs"
        & $docker compose up -d 2>&1 | Out-Null
        $after = Imgs
        $upd = @(); foreach ($n in $after.Keys) { if ($before.ContainsKey($n) -and $before[$n] -ne $after[$n]) { $upd += $n } }
        St "done" $upd ""
    } catch { St "error" @() $_.Exception.Message }
}

# Installation de la musique : Navidrome (lecture) + Lidarr (telechargement) via un fichier docker-compose.override.yml
$musicJob = {
    param($docker, $dir, $file)
    function M($s, $m) { (@{ state = $s; msg = $m } | ConvertTo-Json -Compress) | Set-Content $file -Encoding UTF8 }
    try {
        Set-Location $dir
        $music = "D:/Musique"
        if (-not (Test-Path "D:\Musique")) { New-Item -ItemType Directory -Path "D:\Musique" | Out-Null }
        $ov = Join-Path $dir "docker-compose.override.yml"
        if ((Test-Path $ov) -and -not ((Get-Content $ov -Raw) -match "WOL-MUSIC")) { M "error" "Un fichier docker-compose.override.yml existe deja : rien n'a ete modifie"; return }
        M "running" "Recherche du dossier de telechargement"
        $dl = "D:/Downloads/Torrents"; $dlt = "/downloads"; $qsvc = ""
        $i = $null
        foreach ($cn in @(& $docker ps -a --format "{{.Names}}")) {
            if ($cn -match "init") { continue }
            $ci = (& $docker inspect $cn | ConvertFrom-Json)[0]
            if ([string]$ci.Config.Image -match "qbittorrent") { $i = $ci; break }
        }
        if ($i) {
            $qsvc = [string]$i.Config.Labels.'com.docker.compose.service'
            $cands = @($i.Mounts | Where-Object { $_.Type -eq "bind" -and $_.Destination -ne "/config" })
            $pick = $cands | Where-Object { $_.Destination -match 'torrent|download' } | Select-Object -First 1
            if (-not $pick) { $pick = $cands | Where-Object { $_.Source -match 'torrent|download' } | Select-Object -First 1 }
            if (-not $pick) { $pick = $cands | Select-Object -First 1 }
            if ($pick) {
                $src = [string]$pick.Source
                if ($src -match '^/(?:run/desktop/mnt/host|host_mnt|mnt)/([a-zA-Z])/(.*)$') { $src = $Matches[1].ToUpper() + ":/" + $Matches[2] }
                $dl = $src; $dlt = [string]$pick.Destination
            }
        }
        $yml = @"
# WOL-MUSIC : ajoute par l'appli Mon PC (supprime ce fichier pour retirer la musique)
services:
  navidrome:
    image: deluan/navidrome:latest
    container_name: navidrome
    restart: unless-stopped
    ports:
      - "4533:4533"
    environment:
      ND_SCANSCHEDULE: 1h
      ND_LOGLEVEL: info
      ND_SESSIONTIMEOUT: 720h
    volumes:
      - ./config/navidrome:/data
      - type: bind
        source: $music
        target: /music
        read_only: true
  lidarr:
    image: lscr.io/linuxserver/lidarr:latest
    container_name: lidarr
    restart: unless-stopped
    ports:
      - "8686:8686"
    environment:
      PUID: "1000"
      PGID: "1000"
      TZ: Europe/Paris
    volumes:
      - ./config/lidarr:/config
      - type: bind
        source: $music
        target: /music
      - type: bind
        source: $dl
        target: $dlt
"@
        if ($qsvc) {
            $yml += @"

  ${qsvc}:
    volumes:
      - type: bind
        source: $music
        target: /music
"@
        }
        [IO.File]::WriteAllText($ov, $yml, (New-Object Text.UTF8Encoding $false))
        M "running" "Telechargement des images (quelques minutes)"
        & $docker compose pull navidrome lidarr 2>&1 | Out-Null
        M "running" "Demarrage des conteneurs"
        $targets = @("navidrome", "lidarr"); if ($qsvc) { $targets += $qsvc }
        $o = (& $docker compose up -d @targets 2>&1 | Out-String)
        $names = @(& $docker ps --format "{{.Names}}")
        if (($names -contains "navidrome") -and ($names -contains "lidarr")) { M "done" ("Navidrome (4533) et Lidarr (8686) sont lances" + $(if ($qsvc) { " ; qBittorrent voit D:\Musique ; telechargements : " + $dl + " -> " + $dlt } else { "" })) }
        else { M "error" ("Demarrage incomplet : " + $o.Trim().Substring(0, [Math]::Min(200, $o.Trim().Length))) }
    } catch { M "error" $_.Exception.Message }
}

# ---- Controle de Docker depuis le telephone : pause / reprise / redemarrage de la pile, redemarrage du moteur ----
$dctl = "C:\wol\docker_ctl.json"
function Get-ComposeDir {
    $f = "C:\wol\dockerdir.txt"
    if (Test-Path $f) { $d = (Get-Content $f -Raw).Trim(); if ($d -and (Test-Path $d)) { return $d } }
    $d = $null
    if (Test-Path "D:\Downloads\media-stack") { $d = "D:\Downloads\media-stack" }
    if (-not $d) { $d = Get-DockerDir }
    if ($d) { Set-Content -Path $f -Value $d -Encoding ASCII }
    return $d
}
$ctlJob = {
    param($docker, $dir, $action, $file)
    function C($s, $m) { (@{ state = $s; action = $action; msg = $m; ts = [int]((Get-Date -UFormat %s) -replace '[.,].*$','') } | ConvertTo-Json -Compress) | Set-Content $file -Encoding UTF8 }
    try {
        Set-Location $dir
        C "running" ""
        if ($action -eq "pause") { & $docker compose stop 2>&1 | Out-Null }
        elseif ($action -eq "resume") { & $docker compose up -d 2>&1 | Out-Null }
        elseif ($action -eq "restart") { & $docker compose stop 2>&1 | Out-Null; & $docker compose up -d 2>&1 | Out-Null }
        C "done" ""
    } catch { C "error" $_.Exception.Message }
}
$dockerFix = @'
param($Dir, $Mode = "engine", $Mem = 8)
$log = "C:\wol\docker_ctl.json"
function C($s, $m) { (@{ state = $s; action = $Mode; msg = $m; ts = [int]((Get-Date -UFormat %s) -replace '[.,].*$','') } | ConvertTo-Json -Compress) | Set-Content $log -Encoding UTF8 }
$docker = "C:\Program Files\Docker\Docker\resources\bin\docker.exe"
function Stop-DockerEngine {
    Get-Process -Name "Docker Desktop","com.docker.backend","com.docker.proxy","com.docker.build","docker-agent" -ErrorAction SilentlyContinue | Stop-Process -Force
    & wsl.exe --shutdown
    Start-Sleep -Seconds 4
}
function Start-DockerEngine {
    Start-Process "C:\Program Files\Docker\Docker\Docker Desktop.exe"
    $end = (Get-Date).AddMinutes(4); $ok = $false
    while ((Get-Date) -lt $end -and -not $ok) { Start-Sleep -Seconds 5; $null = & $docker info 2>$null; if ($LASTEXITCODE -eq 0) { $ok = $true } }
    return $ok
}
try {
    if ($Mode -eq "engine") {
        C "running" "Arret de Docker"; Stop-DockerEngine
        C "running" "Demarrage de Docker"
        if (-not (Start-DockerEngine)) { C "error" "Docker n'a pas redemarre"; exit }
        C "running" "Demarrage des conteneurs"; Set-Location $Dir; & $docker compose up -d 2>&1 | Out-Null
        C "done" ""
    }
    elseif ($Mode -eq "deeppause") {
        C "running" "Arret des conteneurs"
        $j = Start-Job -ScriptBlock { param($d, $dir) Set-Location $dir; & $d compose stop 2>&1 | Out-Null } -ArgumentList $docker, $Dir
        $null = Wait-Job $j -Timeout 90
        Stop-Job $j -ErrorAction SilentlyContinue; Remove-Job $j -Force -ErrorAction SilentlyContinue
        C "running" "Arret de Docker et liberation de la memoire"; Stop-DockerEngine
        C "done" ""
    }
    elseif ($Mode -eq "deepresume") {
        C "running" "Demarrage de Docker"
        if (-not (Start-DockerEngine)) { C "error" "Docker n'a pas demarre"; exit }
        C "running" "Demarrage des conteneurs"; Set-Location $Dir; & $docker compose up -d 2>&1 | Out-Null
        C "done" ""
    }
    elseif ($Mode -eq "wslconfig") {
        $f = Join-Path $env:USERPROFILE ".wslconfig"
        $cfg = [ordered]@{}; $sec = ""
        if (Test-Path $f) {
            Copy-Item $f ($f + ".bak") -Force
            foreach ($ln in (Get-Content $f)) {
                $t = $ln.Trim()
                if ($t -match '^\[(.+)\]$') { $sec = $matches[1]; if (-not $cfg.Contains($sec)) { $cfg[$sec] = [ordered]@{} } }
                elseif ($sec -and $t -match '^([^#;=\s][^=]*)=(.*)$') { $cfg[$sec][$matches[1].Trim()] = $matches[2].Trim() }
            }
        }
        if (-not $cfg.Contains("wsl2")) { $cfg["wsl2"] = [ordered]@{} }
        if (-not $cfg.Contains("experimental")) { $cfg["experimental"] = [ordered]@{} }
        $cfg["wsl2"]["memory"] = "$($Mem)GB"
        $cfg["experimental"]["autoMemoryReclaim"] = "gradual"
        $out = foreach ($sn in $cfg.Keys) { "[$sn]"; foreach ($k in $cfg[$sn].Keys) { "$k=" + $cfg[$sn][$k] }; "" }
        Set-Content -Path $f -Value $out -Encoding ASCII
        C "done" "Memoire limitee a $($Mem) Go, appliquee au prochain demarrage de Docker"
    }
} catch { C "error" $_.Exception.Message }
'@

$sweepScript = @'
param([int]$Dry = 0)
# Nettoyage : supprime du dossier torrent les videos DEJA presentes a l'identique dans la bibliotheque (meme taille + meme contenu echantillonne)
$tor = "D:\Downloads\Torrents"
$e = [char]0xE9
$libs = @(("D:\Vid" + $e + "os\Films"), ("D:\Vid" + $e + "os\S" + $e + "ries"))
$log = "C:\wol\sweep.json"
$recentF = "C:\wol\sweep_recent.json"
$vidExt = @(".mkv", ".mp4", ".avi", ".m4v", ".mov", ".wmv", ".ts", ".mpg", ".mpeg")
$minSize = 30MB
$res = [ordered]@{ ts = [int]((Get-Date -UFormat %s) -replace '[.,].*$', ''); dry = [bool]$Dry; state = "running"; files = 0; dirs = 0; bytes = [long]0; errors = 0; msg = ""; items = @(); tops = @() }
function W { ($res | ConvertTo-Json -Compress -Depth 4) | Set-Content $log -Encoding UTF8 }
function Same($a, $b) {
    try {
        $fa = [IO.File]::Open($a, 'Open', 'Read', 'ReadWrite'); $fb = [IO.File]::Open($b, 'Open', 'Read', 'ReadWrite')
        try {
            $len = $fa.Length
            if ($len -ne $fb.Length) { return $false }
            $n = 65536; $ba = New-Object byte[] $n; $bb = New-Object byte[] $n
            $mid = [long][Math]::Max(0, [Math]::Floor($len / 2) - 32768)
            $end = [long][Math]::Max(0, $len - $n)
            foreach ($pos in @([long]0, $mid, $end)) {
                $fa.Position = $pos; $fb.Position = $pos
                $ra = $fa.Read($ba, 0, $n); $rb = $fb.Read($bb, 0, $n)
                if ($ra -ne $rb) { return $false }
                if ([Convert]::ToBase64String($ba, 0, $ra) -ne [Convert]::ToBase64String($bb, 0, $rb)) { return $false }
            }
            return $true
        } finally { $fa.Close(); $fb.Close() }
    } catch { return $false }
}
try {
    if (-not (Test-Path -LiteralPath $tor)) { $res.state = "error"; $res.msg = "Dossier torrent introuvable"; W; exit }
    foreach ($l in $libs) { if (-not (Test-Path -LiteralPath $l)) { $res.state = "error"; $res.msg = "Bibliotheque introuvable : $l"; W; exit } }
    W
    $idx = @{}
    foreach ($l in $libs) {
        Get-ChildItem -LiteralPath $l -Recurse -File -ErrorAction SilentlyContinue | Where-Object { ($vidExt -contains $_.Extension.ToLower()) -and $_.Length -ge $minSize } | ForEach-Object {
            $k = [string]$_.Length
            if (-not $idx.ContainsKey($k)) { $idx[$k] = New-Object System.Collections.ArrayList }
            [void]$idx[$k].Add($_.FullName)
        }
    }
    $torFull = (Get-Item -LiteralPath $tor).FullName.TrimEnd('\') + '\'
    $now = Get-Date
    $touched = @{}; $matched = @{}
    foreach ($f in @(Get-ChildItem -LiteralPath $tor -Recurse -File -Force -ErrorAction SilentlyContinue)) {
        if (-not $f.FullName.StartsWith($torFull, [StringComparison]::OrdinalIgnoreCase)) { continue }
        if (($vidExt -notcontains $f.Extension.ToLower()) -or $f.Length -lt $minSize) { continue }
        if (($now - $f.LastWriteTime).TotalSeconds -lt 120) { continue }
        $k = [string]$f.Length
        if (-not $idx.ContainsKey($k)) { continue }
        $ok = $false
        foreach ($c in $idx[$k]) { if (Same $f.FullName $c) { $ok = $true; break } }
        if (-not $ok) { continue }
        $top = $f.FullName.Substring($torFull.Length).Split('\')[0]
        if (-not $Dry) { try { Remove-Item -LiteralPath $f.FullName -Force -ErrorAction Stop } catch { $res.errors++; continue } }
        $touched[$top] = $true; $matched[$f.FullName] = $true
        $res.files++; $res.bytes += [long]$f.Length
        if ($res.items.Count -lt 30) { $res.items += $f.Name }
    }
    foreach ($top in @($touched.Keys)) {
        $p = Join-Path $tor $top
        if (-not (Test-Path -LiteralPath $p -PathType Container)) {
            $res.tops += $top   # fichier video a la racine, supprime
            continue
        }
        $keep = @(Get-ChildItem -LiteralPath $p -Recurse -File -Force -ErrorAction SilentlyContinue | Where-Object {
            (-not $matched.ContainsKey($_.FullName)) -and ((($vidExt -contains $_.Extension.ToLower()) -and $_.Length -ge $minSize) -or $_.Name -like '*.!qB' -or $_.Name -like '*.part')
        })
        if ($keep.Count -gt 0) { continue }
        $pf = (Get-Item -LiteralPath $p).FullName
        if (-not $pf.StartsWith($torFull, [StringComparison]::OrdinalIgnoreCase) -or $pf.TrimEnd('\') -eq $torFull.TrimEnd('\')) { continue }
        if (-not $Dry) { try { Remove-Item -LiteralPath $pf -Recurse -Force -ErrorAction Stop } catch { $res.errors++; continue } }
        $res.dirs++; $res.tops += $top
    }
    if (-not $Dry -and $res.tops.Count -gt 0) {
        $rec = @()
        if (Test-Path $recentF) { try { $rec = @(Get-Content $recentF -Raw | ConvertFrom-Json) } catch { } }
        $rec = @($rec + $res.tops) | Select-Object -Last 100
        ConvertTo-Json -InputObject @($rec) -Compress | Set-Content $recentF -Encoding UTF8
    }
    $res.state = "done"; W
} catch { $res.state = "error"; $res.msg = $_.Exception.Message; W }
'@

$l = New-Object System.Net.HttpListener
$l.Prefixes.Add("http://+:$($cfg.port)/")
$l.Start()
while ($l.IsListening) {
    $doShutdown = $false
    $doRestart = $false
    $doSelfRestart = $false
    try {
        $c = $l.GetContext()
        $path = $c.Request.Url.AbsolutePath
        $code = 200; $text = "ok"
        if ($c.Request.HttpMethod -eq "GET" -and $path -eq "/version") {
            $text = (@{ version = $agentVersion } | ConvertTo-Json -Compress)
        }
        elseif ($c.Request.HttpMethod -eq "GET" -and $path -eq "/game/status") {
            $text = (@{ running = (Test-GameRunning) } | ConvertTo-Json -Compress)
        }
        elseif ($c.Request.HttpMethod -eq "GET" -and $path -eq "/docker/status") {
            if (Test-Path $dstatus) { $text = Get-Content $dstatus -Raw } else { $text = '{"state":"idle"}' }
        }
        elseif ($c.Request.HttpMethod -eq "GET" -and $path -eq "/music/status") {
            if (Test-Path $mstatus) { $text = Get-Content $mstatus -Raw } else { $text = '{"state":"idle"}' }
        }
        elseif ($c.Request.HttpMethod -eq "GET" -and $path -eq "/music/debug") {
            $o = @{ override = ""; qbit = @(); lidarr = @() }
            try {
                $dir = Get-ComposeDir
                $ovf = Join-Path $dir "docker-compose.override.yml"
                if (Test-Path $ovf) { $o.override = (Get-Content $ovf -Raw) }
                foreach ($nm in @("qbit", "lidarr")) {
                    $cn = @(& $docker ps -a --format "{{.Names}}") | Where-Object { $_ -match $nm } | Select-Object -First 1
                    if ($cn) {
                        $ii = (& $docker inspect $cn | ConvertFrom-Json)[0]
                        $o[$(if ($nm -eq "qbit") { "qbit" } else { "lidarr" })] = @($ii.Mounts | ForEach-Object { [string]$_.Type + " | " + [string]$_.Source + " -> " + [string]$_.Destination })
                    }
                }
            } catch { $o.error = $_.Exception.Message }
            $text = ($o | ConvertTo-Json -Compress -Depth 4)
        }
        elseif ($c.Request.HttpMethod -eq "GET" -and $path -eq "/docker/stack") {
            $eng = "hung"; $tot = 0; $run = 0; $down = @()
            $r = Invoke-DockerT 'ps -a --format "{{.Names}}|{{.State}}"' 8
            if (-not $r.timeout) {
                if (-not $r.ok) { $eng = "off" }
                else {
                    $eng = "ok"
                    foreach ($ln in @($r.out -split "\r?\n" | Where-Object { $_ })) {
                        $tot++
                        $pp = "$ln".Split("|")
                        if ($pp.Count -ge 2 -and $pp[1] -eq "running") { $run++ } elseif ($pp.Count -ge 1) { $down += $pp[0] }
                    }
                }
            }
            $ctl = $null
            if (Test-Path $dctl) { try { $ctl = Get-Content $dctl -Raw | ConvertFrom-Json } catch { } }
            if ($ctl -and $ctl.state -eq "running" -and ([int]((Get-Date -UFormat %s) -replace '[.,].*$','') - [int]$ctl.ts) -ge 600) { $ctl = [pscustomobject]@{ state = "error"; action = $ctl.action; msg = "Action interrompue (sans reponse), reessaie"; ts = $ctl.ts } }
            $text = (@{ engine = $eng; total = $tot; running = $run; down = @($down); ctl = $ctl } | ConvertTo-Json -Compress -Depth 4)
        }
        elseif ($c.Request.HttpMethod -eq "GET" -and $path -eq "/torrents/status") {
            $sw = $null; $rc = @()
            if (Test-Path "C:\wol\sweep.json") { try { $sw = Get-Content "C:\wol\sweep.json" -Raw | ConvertFrom-Json } catch { } }
            if (Test-Path "C:\wol\sweep_recent.json") { try { $rc = @(Get-Content "C:\wol\sweep_recent.json" -Raw | ConvertFrom-Json) } catch { } }
            $auto = [bool](Get-ScheduledTask -TaskName "WOL Nettoyage Torrents" -ErrorAction SilentlyContinue)
            $text = (@{ auto = $auto; sweep = $sw; recent = @($rc); now = [int]((Get-Date -UFormat %s) -replace '[.,].*$', '') } | ConvertTo-Json -Compress -Depth 5)
        }
        elseif ($c.Request.HttpMethod -eq "POST") {
            if ($c.Request.Headers["X-Secret"] -ne $cfg.secret) { $code = 403; $text = "interdit" }
            elseif ($path -eq "/shutdown") { $text = "extinction"; $doShutdown = $true }
            elseif ($path -eq "/restart") { $text = "redemarrage"; $doRestart = $true }
            elseif ($path -eq "/self-update") {
                try {
                    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
                    $new = (Invoke-WebRequest -UseBasicParsing "https://raw.githubusercontent.com/Nagarack/wol/main/server/agent.ps1?t=$([int]((Get-Date -UFormat %s) -replace '[.,].*$',''))" -TimeoutSec 30).Content
                    $tmp = "C:\wol\agent.ps1.new"
                    Set-Content -Path $tmp -Value $new -Encoding UTF8
                    $perr = $null
                    [void][System.Management.Automation.Language.Parser]::ParseFile($tmp, [ref]$null, [ref]$perr)
                    if ($perr.Count -gt 0 -or $new -notmatch "WOL_AGENT") { Remove-Item $tmp -Force; $text = '{"result":"invalid"}' }
                    else {
                        Copy-Item "C:\wol\agent.ps1" "C:\wol\agent.ps1.bak" -Force
                        Move-Item $tmp "C:\wol\agent.ps1" -Force
                        $doSelfRestart = $true
                        $text = '{"result":"updated"}'
                    }
                } catch { $text = '{"result":"error"}' }
            }
            elseif ($path -eq "/screens/off") {
                if (Get-ScheduledTask -TaskName "WOL Ecrans" -ErrorAction SilentlyContinue) { Start-ScheduledTask -TaskName "WOL Ecrans"; $text = '{"result":"started"}' }
                else { $text = '{"result":"notask"}' }
            }
            elseif ($path -eq "/torrents/sweep") {
                $body = $null
                try { $body = (New-Object IO.StreamReader($c.Request.InputStream, [Text.Encoding]::UTF8)).ReadToEnd() | ConvertFrom-Json } catch { }
                $dry = 0
                if ($body -and $body.dry) { $dry = 1 }
                $cur = $null
                if (Test-Path "C:\wol\sweep.json") { try { $cur = Get-Content "C:\wol\sweep.json" -Raw | ConvertFrom-Json } catch { } }
                if ($cur -and $cur.state -eq "running" -and ([int]((Get-Date -UFormat %s) -replace '[.,].*$', '') - [int]$cur.ts) -lt 1200) { $text = '{"result":"busy"}' }
                else {
                    if (-not (Test-Path "C:\wol")) { New-Item -ItemType Directory -Path "C:\wol" | Out-Null }
                    Set-Content -Path "C:\wol\sweep.ps1" -Value $sweepScript -Encoding UTF8
                    Start-Process -WindowStyle Hidden -FilePath "powershell.exe" -ArgumentList @("-NoProfile", "-ExecutionPolicy", "Bypass", "-File", "C:\wol\sweep.ps1", "-Dry", "$dry")
                    $text = '{"result":"started"}'
                }
            }
            elseif ($path -eq "/torrents/auto") {
                $body = $null
                try { $body = (New-Object IO.StreamReader($c.Request.InputStream, [Text.Encoding]::UTF8)).ReadToEnd() | ConvertFrom-Json } catch { }
                Unregister-ScheduledTask -TaskName "WOL Nettoyage Torrents" -Confirm:$false -ErrorAction SilentlyContinue
                if ($body -and $body.on) {
                    if (-not (Test-Path "C:\wol")) { New-Item -ItemType Directory -Path "C:\wol" | Out-Null }
                    Set-Content -Path "C:\wol\sweep.ps1" -Value $sweepScript -Encoding UTF8
                    $ta = New-ScheduledTaskAction -Execute "powershell.exe" -Argument '-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File "C:\wol\sweep.ps1"'
                    $tt = New-ScheduledTaskTrigger -Once -At (Get-Date).AddMinutes(1) -RepetitionInterval (New-TimeSpan -Minutes 10) -RepetitionDuration (New-TimeSpan -Days 3650)
                    $tp = New-ScheduledTaskPrincipal -UserId "SYSTEM" -LogonType ServiceAccount -RunLevel Highest
                    $ts = New-ScheduledTaskSettingsSet -StartWhenAvailable -MultipleInstances IgnoreNew -ExecutionTimeLimit (New-TimeSpan -Minutes 30)
                    Register-ScheduledTask -TaskName "WOL Nettoyage Torrents" -Action $ta -Trigger $tt -Principal $tp -Settings $ts | Out-Null
                    $text = '{"result":"on"}'
                } else { $text = '{"result":"off"}' }
            }
            elseif ($path -eq "/docker/ctl") {
                $body = $null
                try { $body = (New-Object IO.StreamReader($c.Request.InputStream, [Text.Encoding]::UTF8)).ReadToEnd() | ConvertFrom-Json } catch { }
                $act = if ($body) { [string]$body.action } else { "" }
                $cur = $null
                if (Test-Path $dctl) { try { $cur = Get-Content $dctl -Raw | ConvertFrom-Json } catch { } }
                $stale = $cur -and $cur.state -eq "running" -and ([int]((Get-Date -UFormat %s) -replace '[.,].*$','') - [int]$cur.ts) -lt 600
                if ($act -notin @("pause","resume","restart","engine","deeppause","deepresume","wslconfig")) { $text = '{"result":"bad"}' }
                elseif ($stale) { $text = '{"result":"busy"}' }
                else {
                    $dir = Get-ComposeDir
                    if (-not $dir) { $text = '{"result":"nodir"}' }
                    elseif ($act -in @("engine","deeppause","deepresume","wslconfig")) {
                        $mem = 8
                        if ($body -and $body.mem) { $mem = [Math]::Max(2, [Math]::Min(28, [int]$body.mem)) }
                        $user = (Get-CimInstance Win32_ComputerSystem).UserName
                        if (-not $user) { $text = '{"result":"nosession"}' }
                        else {
                            if (-not (Test-Path "C:\wol")) { New-Item -ItemType Directory -Path "C:\wol" | Out-Null }
                            Set-Content -Path "C:\wol\dockerfix.ps1" -Value $dockerFix -Encoding UTF8
                            Unregister-ScheduledTask -TaskName "WOL Docker" -Confirm:$false -ErrorAction SilentlyContinue
                            $a2 = New-ScheduledTaskAction -Execute "powershell.exe" -Argument ('-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File "C:\wol\dockerfix.ps1" -Dir "' + $dir + '" -Mode ' + $act + ' -Mem ' + $mem)
                            $p2 = New-ScheduledTaskPrincipal -UserId $user -LogonType Interactive -RunLevel Highest
                            $s2 = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -ExecutionTimeLimit ([TimeSpan]::FromMinutes(15))
                            Register-ScheduledTask -TaskName "WOL Docker" -Action $a2 -Principal $p2 -Settings $s2 | Out-Null
                            (@{ state = "running"; action = $act; msg = "Lancement"; ts = [int]((Get-Date -UFormat %s) -replace '[.,].*$','') } | ConvertTo-Json -Compress) | Set-Content $dctl -Encoding UTF8
                            Start-ScheduledTask -TaskName "WOL Docker"
                            $text = '{"result":"started"}'
                        }
                    }
                    else {
                        Get-Job | Remove-Job -Force -ErrorAction SilentlyContinue
                        Start-Job -ScriptBlock $ctlJob -ArgumentList $docker, $dir, $act, $dctl | Out-Null
                        $text = '{"result":"started"}'
                    }
                }
            }
            elseif ($path -eq "/music/install") {
                if (Get-Job -State Running -ErrorAction SilentlyContinue) { $text = '{"result":"busy"}' }
                else {
                    $dir = Get-ComposeDir
                    if (-not $dir) { $text = '{"result":"nodir"}' }
                    else {
                        Get-Job | Remove-Job -Force -ErrorAction SilentlyContinue
                        Start-Job -ScriptBlock $musicJob -ArgumentList $docker, $dir, $mstatus | Out-Null
                        $text = '{"result":"started"}'
                    }
                }
            }
            elseif ($path -eq "/docker/update") {
                if (Get-Job -State Running -ErrorAction SilentlyContinue) { $text = '{"result":"busy"}' }
                else {
                    Get-Job | Remove-Job -Force -ErrorAction SilentlyContinue
                    $dir = Get-DockerDir
                    if (-not $dir) { $text = '{"result":"nodir"}' }
                    else { Start-Job -ScriptBlock $dockerJob -ArgumentList $docker, $dir, $dstatus | Out-Null; $text = '{"result":"started"}' }
                }
            }
            elseif ($path -eq "/run") {
                # Lance un programme dans la session ouverte de l'utilisateur (une tache SYSTEM serait invisible)
                $body = $null
                try { $body = (New-Object IO.StreamReader($c.Request.InputStream, [Text.Encoding]::UTF8)).ReadToEnd() | ConvertFrom-Json } catch { }
                $exe = if ($body) { [string]$body.path } else { "" }
                $argLine = if ($body) { [string]$body.args } else { "" }
                $user = (Get-CimInstance Win32_ComputerSystem).UserName
                $isUrl = $exe -match '^[a-zA-Z][a-zA-Z0-9+.-]*://'
                $admin = [bool]($body -and $body.admin)
                $clickX = if ($body -and $body.clickx) { [double]$body.clickx } else { 0 }
                $clickY = if ($body -and $body.clicky) { [double]$body.clicky } else { 0 }
                $doClick = ($clickX -gt 0 -and $clickY -gt 0 -and -not $isUrl)
                if (-not $exe) { $r = "nopath" }
                elseif (-not $user) { $r = "nosession" }
                elseif (-not $isUrl -and -not (Test-Path -LiteralPath $exe)) { $r = "notfound" }
                else {
                    $tn = "WOL Run"
                    Unregister-ScheduledTask -TaskName $tn -Confirm:$false -ErrorAction SilentlyContinue
                    if ($doClick) {
                        if (-not (Test-Path "C:\wol")) { New-Item -ItemType Directory -Path "C:\wol" | Out-Null }
                        Set-Content -Path "C:\wol\runclick.ps1" -Value $clickScript -Encoding UTF8
                        $ca = '-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File "C:\wol\runclick.ps1" -Exe "' + $exe + '" -ArgLine "' + ($argLine -replace '"','') + '" -X ' + $clickX + ' -Y ' + $clickY + ' -Wait 60'
                        $act = New-ScheduledTaskAction -Execute "powershell.exe" -Argument $ca
                    }
                    elseif ($isUrl) { $act = New-ScheduledTaskAction -Execute "explorer.exe" -Argument $exe }
                    elseif ($exe -match '\.exe$') {
                        if ($argLine) { $act = New-ScheduledTaskAction -Execute $exe -Argument $argLine -WorkingDirectory (Split-Path -Parent $exe) }
                        else { $act = New-ScheduledTaskAction -Execute $exe -WorkingDirectory (Split-Path -Parent $exe) }
                    }
                    else { $act = New-ScheduledTaskAction -Execute "cmd.exe" -Argument ('/c start "" "' + $exe + '" ' + $argLine) }
                    $prin = New-ScheduledTaskPrincipal -UserId $user -LogonType Interactive -RunLevel $(if ($admin -or $doClick) { "Highest" } else { "Limited" })
                    $set = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -ExecutionTimeLimit ([TimeSpan]::Zero)
                    Register-ScheduledTask -TaskName $tn -Action $act -Principal $prin -Settings $set | Out-Null
                    Start-ScheduledTask -TaskName $tn
                    $r = "started"
                }
                $text = (@{ result = $r } | ConvertTo-Json -Compress)
            }
            elseif ($path -eq "/game/start") {
                if (Test-GameRunning) { $r = "already" }
                else { Start-ScheduledTask -TaskName $task; $r = "started" }
                $text = (@{ result = $r } | ConvertTo-Json -Compress)
            }
            elseif ($path -eq "/game/stop") {
                if (Test-GameRunning) {
                    Stop-ScheduledTask -TaskName $task -ErrorAction SilentlyContinue
                    foreach ($p in (Get-GameProcs)) { & taskkill /PID $p.ProcessId /T /F 2>$null | Out-Null }
                    $r = "stopped"
                } else { $r = "nothing" }
                $text = (@{ result = $r } | ConvertTo-Json -Compress)
            }
            else { $code = 404; $text = "inconnu" }
        }
        $buf = [Text.Encoding]::UTF8.GetBytes($text)
        $c.Response.StatusCode = $code
        $c.Response.OutputStream.Write($buf, 0, $buf.Length)
        $c.Response.Close()
    } catch { }
    if ($doShutdown) { Start-Process shutdown -ArgumentList "/s","/t","5" }
    if ($doSelfRestart) {
        # processus independant (hors de la tache) : arrete puis relance la tache de l'agent
        Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{ CommandLine = 'powershell.exe -NoProfile -ExecutionPolicy Bypass -Command "Start-Sleep 3; Stop-ScheduledTask -TaskName ''WOL agent''; Start-Sleep 2; Start-ScheduledTask -TaskName ''WOL agent''"' } | Out-Null
    }
    if ($doRestart) { Start-Process shutdown -ArgumentList "/r","/t","5" }
}
