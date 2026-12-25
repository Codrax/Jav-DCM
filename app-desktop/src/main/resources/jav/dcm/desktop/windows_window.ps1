# Jav DCM: window control on Windows (Win32 through Add-Type). Windows PowerShell 5.1 (C# 5) compatible.
# stdin: {"op":"list|focus|close|minimize|maximize|geometry","args":{...}}  stdout: one JSON line {"ok":..,"data"|"error":..}
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

Add-Type -TypeDefinition @"
using System;
using System.Text;
using System.Collections.Generic;
using System.Runtime.InteropServices;

public static class JavWin {
    public delegate bool EnumProc(IntPtr h, IntPtr l);
    [StructLayout(LayoutKind.Sequential)] public struct RECT { public int Left, Top, Right, Bottom; }

    [DllImport("user32.dll")] static extern bool EnumWindows(EnumProc f, IntPtr l);
    [DllImport("user32.dll")] static extern bool IsWindowVisible(IntPtr h);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern int GetWindowText(IntPtr h, StringBuilder s, int n);
    [DllImport("user32.dll")] static extern int GetWindowTextLength(IntPtr h);
    [DllImport("user32.dll")] static extern IntPtr GetWindow(IntPtr h, uint cmd);
    [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr h, out uint pid);
    [DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] static extern bool SetForegroundWindow(IntPtr h);
    [DllImport("user32.dll")] static extern bool BringWindowToTop(IntPtr h);
    [DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr h, int cmd);
    [DllImport("user32.dll")] public static extern bool PostMessage(IntPtr h, uint msg, IntPtr w, IntPtr l);
    [DllImport("user32.dll")] public static extern bool IsIconic(IntPtr h);
    [DllImport("user32.dll")] public static extern bool IsZoomed(IntPtr h);
    [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr h, out RECT r);
    [DllImport("user32.dll")] public static extern bool MoveWindow(IntPtr h, int x, int y, int w, int hh, bool repaint);
    [DllImport("user32.dll")] static extern void keybd_event(byte vk, byte scan, uint flags, UIntPtr extra);
    [DllImport("dwmapi.dll")] static extern int DwmGetWindowAttribute(IntPtr h, int attr, out int v, int size);

    // 0 = visible; 2 = cloaked by the shell (usually: on another virtual desktop); 1/4 = app-cloaked (hidden UWP frames)
    public static int Cloak(IntPtr h) { int c = 0; DwmGetWindowAttribute(h, 14, out c, 4); return c; }

    public static List<IntPtr> TopLevel() {
        List<IntPtr> list = new List<IntPtr>();
        EnumWindows(delegate (IntPtr h, IntPtr l) {
            if (IsWindowVisible(h) && GetWindowTextLength(h) > 0 && GetWindow(h, 4) == IntPtr.Zero) {
                int c = Cloak(h);
                if (c == 0 || c == 2) list.Add(h);
            }
            return true;
        }, IntPtr.Zero);
        return list;
    }

    public static string Title(IntPtr h) {
        StringBuilder sb = new StringBuilder(GetWindowTextLength(h) + 1);
        GetWindowText(h, sb, sb.Capacity);
        return sb.ToString();
    }

    // Windows only lets the foreground process take focus; a synthetic Alt press lifts that lock.
    public static void Focus(IntPtr h) {
        if (IsIconic(h)) ShowWindow(h, 9);
        keybd_event(0x12, 0, 0, UIntPtr.Zero);
        keybd_event(0x12, 0, 2, UIntPtr.Zero);
        BringWindowToTop(h);
        SetForegroundWindow(h);
    }
}
"@

function Info([IntPtr]$h) {
    $procId = [uint32]0
    [void][JavWin]::GetWindowThreadProcessId($h, [ref]$procId)
    $app = ''
    try { $app = (Get-Process -Id $procId).ProcessName } catch {}
    $r = New-Object JavWin+RECT
    [void][JavWin]::GetWindowRect($h, [ref]$r)
    [ordered]@{
        id = [string]$h.ToInt64(); app = $app; title = [JavWin]::Title($h)
        active = ($h -eq [JavWin]::GetForegroundWindow()); minimized = [JavWin]::IsIconic($h); maximized = [JavWin]::IsZoomed($h)
        otherDesktop = ([JavWin]::Cloak($h) -eq 2)
        x = $r.Left; y = $r.Top; width = $r.Right - $r.Left; height = $r.Bottom - $r.Top
    }
}

function Pick($a) {
    $all = [JavWin]::TopLevel()
    if ($a.id) {
        foreach ($h in $all) { if ([string]$h.ToInt64() -eq [string]$a.id) { return $h } }
        throw "no window $($a.id)"
    }
    $m = ([string]$a.match).ToLower()
    if (-not $m) { throw 'give "match" (app or title text) or "id"' }
    foreach ($h in $all) {
        $i = Info $h
        if ($i.app.ToLower().Contains($m) -or $i.title.ToLower().Contains($m)) { return $h }
    }
    throw "no window matches `"$($a.match)`""
}

function On($a) { -not ($a.PSObject.Properties.Name -contains 'on') -or [bool]$a.on }

try {
    $req = [Console]::In.ReadToEnd() | ConvertFrom-Json
    $a = $req.args
    if ($null -eq $a) { $a = New-Object PSObject }
    switch ($req.op) {
        'list' {
            $wins = @(foreach ($h in [JavWin]::TopLevel()) { Info $h })
            $data = [ordered]@{ windows = $wins }
        }
        'focus' { $h = Pick $a; [JavWin]::Focus($h); Start-Sleep -Milliseconds 100; $data = Info $h }
        'close' {
            $m = ([string]$a.match).ToLower()
            if (-not $m) { throw 'give "match" (app or title text)' }
            $hit = @(foreach ($h in [JavWin]::TopLevel()) { $i = Info $h; if ($i.app.ToLower().Contains($m) -or $i.title.ToLower().Contains($m)) { $h } })
            if (-not $hit.Count) { throw "no window matches `"$($a.match)`"" }
            $names = @(foreach ($h in $hit) { (Info $h).title })
            foreach ($h in $hit) { [void][JavWin]::PostMessage($h, 0x0010, [IntPtr]::Zero, [IntPtr]::Zero) }   # WM_CLOSE
            $data = [ordered]@{ closed = $hit.Count; windows = $names }
        }
        'minimize' { $h = Pick $a; [void][JavWin]::ShowWindow($h, $(if (On $a) { 6 } else { 9 })); $data = Info $h }
        'maximize' { $h = Pick $a; [void][JavWin]::ShowWindow($h, $(if (On $a) { 3 } else { 9 })); $data = Info $h }
        'geometry' {
            $h = Pick $a
            if ([JavWin]::IsZoomed($h) -or [JavWin]::IsIconic($h)) { [void][JavWin]::ShowWindow($h, 9) }
            $r = New-Object JavWin+RECT
            [void][JavWin]::GetWindowRect($h, [ref]$r)
            $p = $a.PSObject.Properties.Name
            $x = if ($p -contains 'x') { [int]$a.x } else { $r.Left }
            $y = if ($p -contains 'y') { [int]$a.y } else { $r.Top }
            $w = if ($p -contains 'width') { [int]$a.width } else { $r.Right - $r.Left }
            $hh = if ($p -contains 'height') { [int]$a.height } else { $r.Bottom - $r.Top }
            [void][JavWin]::MoveWindow($h, $x, $y, $w, $hh, $true)
            $data = Info $h
        }
        default { throw "unknown op $($req.op)" }
    }
    [Console]::Out.WriteLine((ConvertTo-Json -InputObject ([ordered]@{ ok = $true; data = $data }) -Depth 5 -Compress))
} catch {
    [Console]::Out.WriteLine((ConvertTo-Json -InputObject ([ordered]@{ ok = $false; error = $_.Exception.Message }) -Compress))
}
