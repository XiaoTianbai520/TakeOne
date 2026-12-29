param([string]$LockPath, [int]$OwnerId)
$ErrorActionPreference = 'Stop'
$owner = [System.Diagnostics.Process]::GetProcessById($OwnerId)

# The ops timeout can terminate Node and this helper abruptly. Join an unnamed
# Windows job *before* spawning cmd so every descendant inherits membership.
# Only this helper owns the non-inheritable handle. Its exit closes the handle
# and Windows terminates the job, without looking up any process by PID or name.
function Enable-OpsJob {
    Add-Type -TypeDefinition @'
using System;
using System.ComponentModel;
using System.Runtime.InteropServices;

public static class OpsMavenJob {
    [StructLayout(LayoutKind.Sequential)]
    public struct ExtendedLimits {
        public long ProcessTime, JobTime;
        public uint Flags;
        public UIntPtr MinimumWorkingSet, MaximumWorkingSet;
        public uint ActiveProcessLimit;
        public UIntPtr Affinity;
        public uint PriorityClass, SchedulingClass;
        public ulong ReadOps, WriteOps, OtherOps, ReadBytes, WriteBytes, OtherBytes;
        public UIntPtr ProcessMemory, JobMemory, PeakProcessMemory, PeakJobMemory;
    }

    [DllImport("kernel32.dll", SetLastError = true)]
    static extern IntPtr CreateJobObject(IntPtr attributes, string name);
    [DllImport("kernel32.dll", SetLastError = true)]
    static extern bool SetInformationJobObject(IntPtr job, int type, ref ExtendedLimits limits, int size);
    [DllImport("kernel32.dll", SetLastError = true)]
    static extern bool AssignProcessToJobObject(IntPtr job, IntPtr process);

    public static void Join() {
        const int JobObjectExtendedLimitInformation = 9;
        const uint KillOnJobClose = 0x2000;
        var limits = new ExtendedLimits { Flags = KillOnJobClose };
        var job = CreateJobObject(IntPtr.Zero, null);
        if (job == IntPtr.Zero ||
            !SetInformationJobObject(job, JobObjectExtendedLimitInformation, ref limits, Marshal.SizeOf(limits)) ||
            !AssignProcessToJobObject(job, System.Diagnostics.Process.GetCurrentProcess().Handle))
            throw new Win32Exception(Marshal.GetLastWin32Error());
    }
}
'@
    [OpsMavenJob]::Join()
}

$ops = $env:TAKEONE_OPS_MAVEN -eq '1'
if ($ops) {
    Remove-Item Env:TAKEONE_OPS_MAVEN
    Enable-OpsJob
}
$waiting = $false
while ($true) {
    try {
        # Inherit the handle in cmd and Maven so an interrupted wrapper cannot
        # let another build in while Maven is still writing to target.
        $lock = [IO.File]::Open($LockPath, 'OpenOrCreate', 'Write', 'Inheritable')
        break
    } catch [IO.IOException] {
        if (($_.Exception.HResult -band 0xffff) -ne 32) { throw }
        if (!$waiting) {
            [Console]::Error.WriteLine('[maven] waiting for another build in this worktree')
            $waiting = $true
        }
        if ($owner.WaitForExit(200)) { exit 130 }
    }
}
try {
    if ($owner.HasExited) { exit 130 }
    $start = [Diagnostics.ProcessStartInfo]::new('cmd.exe', '/d /v:off /s /c "mvn.cmd %TAKEONE_MAVEN_ARGS%"')
    $start.UseShellExecute = $false
    $maven = [Diagnostics.Process]::Start($start)
    if ($ops) {
        while (!$maven.WaitForExit(200)) {
            if ($owner.HasExited) { exit 130 }
        }
    } else {
        $maven.WaitForExit()
    }
    exit $maven.ExitCode
} finally {
    $lock.Dispose()
}
