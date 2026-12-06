param(
    [ValidateSet('All', 'Loader', 'Api')]
    [string] $Project = 'All',
    [ValidateRange(1, 120)]
    [int] $TimeoutMinutes = 20
)

$ErrorActionPreference = 'Stop'

# Windows closes the job handle even if this PowerShell process is terminated.
# Start suspended so Gradle cannot spawn a child before joining the job.
Add-Type -TypeDefinition @'
using System;
using System.ComponentModel;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;

public static class AsyncFabricVerificationJob {
    [StructLayout(LayoutKind.Sequential)]
    struct BasicLimits {
        public long ProcessTime, JobTime;
        public uint Flags;
        public UIntPtr MinWorkingSet, MaxWorkingSet;
        public uint ActiveProcessLimit;
        public UIntPtr Affinity;
        public uint PriorityClass, SchedulingClass;
    }
    [StructLayout(LayoutKind.Sequential)]
    struct IoCounters { public ulong A, B, C, D, E, F; }
    [StructLayout(LayoutKind.Sequential)]
    struct ExtendedLimits {
        public BasicLimits Basic;
        public IoCounters Io;
        public UIntPtr ProcessMemory, JobMemory, PeakProcessMemory, PeakJobMemory;
    }
    [StructLayout(LayoutKind.Sequential)]
    struct Accounting {
        public long UserTime, KernelTime, PeriodUserTime, PeriodKernelTime;
        public uint PageFaults, TotalProcesses, ActiveProcesses, TerminatedProcesses;
    }
    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    struct StartupInfo {
        public uint Size;
        public string Reserved, Desktop, Title;
        public uint X, Y, XSize, YSize, XChars, YChars, Fill, Flags;
        public ushort ShowWindow, ReservedSize;
        public IntPtr ReservedPointer, Input, Output, Error;
    }
    [StructLayout(LayoutKind.Sequential)]
    struct ProcessInfo { public IntPtr Process, Thread; public uint ProcessId, ThreadId; }

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern IntPtr CreateJobObject(IntPtr security, string name);
    [DllImport("kernel32.dll", SetLastError = true)]
    static extern bool SetInformationJobObject(IntPtr job, int kind, ref ExtendedLimits limits, uint size);
    [DllImport("kernel32.dll", SetLastError = true)]
    static extern bool QueryInformationJobObject(IntPtr job, int kind, out Accounting info, uint size, IntPtr returned);
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern bool CreateProcess(string app, StringBuilder command, IntPtr processSecurity,
        IntPtr threadSecurity, bool inherit, uint flags, IntPtr environment, string directory,
        ref StartupInfo startup, out ProcessInfo process);
    [DllImport("kernel32.dll", SetLastError = true)]
    static extern bool AssignProcessToJobObject(IntPtr job, IntPtr process);
    [DllImport("kernel32.dll", SetLastError = true)]
    static extern uint ResumeThread(IntPtr thread);
    [DllImport("kernel32.dll", SetLastError = true)]
    static extern uint WaitForSingleObject(IntPtr handle, uint milliseconds);
    [DllImport("kernel32.dll", SetLastError = true)]
    static extern bool GetExitCodeProcess(IntPtr process, out uint code);
    [DllImport("kernel32.dll", SetLastError = true)]
    static extern bool TerminateJobObject(IntPtr job, uint code);
    [DllImport("kernel32.dll", SetLastError = true)]
    static extern bool TerminateProcess(IntPtr process, uint code);
    [DllImport("kernel32.dll")]
    static extern bool CloseHandle(IntPtr handle);

    static void Check(bool success) {
        if (!success) throw new Win32Exception(Marshal.GetLastWin32Error());
    }

    public static int Run(string executable, string command, string directory, uint timeout) {
        IntPtr job = CreateJobObject(IntPtr.Zero, null);
        if (job == IntPtr.Zero) throw new Win32Exception(Marshal.GetLastWin32Error());
        ProcessInfo process = new ProcessInfo();
        bool assigned = false;
        try {
            ExtendedLimits limits = new ExtendedLimits();
            limits.Basic.Flags = 0x2000; // JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
            Check(SetInformationJobObject(job, 9, ref limits, (uint)Marshal.SizeOf<ExtendedLimits>()));
            StartupInfo startup = new StartupInfo();
            startup.Size = (uint)Marshal.SizeOf<StartupInfo>();
            Check(CreateProcess(executable, new StringBuilder(command), IntPtr.Zero, IntPtr.Zero,
                false, 0x08000004, IntPtr.Zero, directory, ref startup, out process));
            Check(AssignProcessToJobObject(job, process.Process));
            assigned = true;
            if (ResumeThread(process.Thread) == uint.MaxValue)
                throw new Win32Exception(Marshal.GetLastWin32Error());
            uint status = WaitForSingleObject(process.Process, timeout);
            if (status == 258) throw new TimeoutException("Build exceeded its time limit.");
            if (status != 0) throw new Win32Exception(Marshal.GetLastWin32Error());
            uint code;
            Check(GetExitCodeProcess(process.Process, out code));
            return unchecked((int)code);
        } finally {
            try {
                if (assigned) {
                    Check(TerminateJobObject(job, 1));
                    for (int attempt = 0; ; attempt++) {
                        Accounting info;
                        Check(QueryInformationJobObject(job, 1, out info, (uint)Marshal.SizeOf<Accounting>(), IntPtr.Zero));
                        if (info.ActiveProcesses == 0) break;
                        if (attempt == 50) throw new TimeoutException("Build processes did not exit after cleanup.");
                        Thread.Sleep(100);
                    }
                } else if (process.Process != IntPtr.Zero) {
                    Check(TerminateProcess(process.Process, 1));
                }
            } finally {
                if (process.Thread != IntPtr.Zero) CloseHandle(process.Thread);
                if (process.Process != IntPtr.Zero) CloseHandle(process.Process);
                CloseHandle(job);
            }
        }
    }
}
'@

$projectRoot = Split-Path -Parent $PSScriptRoot
$targets = if ($Project -eq 'All') { @('Loader', 'Api') } else { @($Project) }
$previousJavaOptions = $env:JAVA_TOOL_OPTIONS
try {
    $env:JAVA_TOOL_OPTIONS = "$previousJavaOptions -XX:ActiveProcessorCount=2".Trim()
    foreach ($target in $targets) {
        $directory = Join-Path $projectRoot "AsyncFabric$target"
        $logDirectory = Join-Path $directory 'build'
        New-Item -ItemType Directory -Path $logDirectory -Force | Out-Null
        $log = Join-Path $logDirectory ("verification-{0}.log" -f (Get-Date -Format 'yyyyMMdd-HHmmss'))
        $heap = if ($target -eq 'Loader') { '1536M' } else { '3G' }
        $wrapper = Join-Path $directory 'gradlew.bat'
        $stages = [System.Collections.Generic.List[object]]::new()
        if ($target -eq 'Loader') {
            $stages.Add(@{ Tasks = 'build publishToMavenLocal'; Optional = $false })
        } else {
            # Keep this clean-checkout bootstrap aligned with AsyncFabricApi/build-api.sh.
            $stages.Add(@{ Tasks = 'help'; Optional = $false })
            $baseModules = @('asyncfabric-api-base', 'asyncfabric-transitive-access-wideners-v1',
                'asyncfabric-resource-loader-v1', 'asyncfabric-convention-tags-v2',
                'asyncfabric-networking-api-v1', 'asyncfabric-rendering-v1', 'asyncfabric-renderer-api-v1')
            foreach ($module in $baseModules) {
                $stages.Add(@{ Tasks = ":${module}:jar"; Optional = $false })
            }
            foreach ($module in (Get-ChildItem -LiteralPath $directory -Directory -Filter 'asyncfabric-*' | Sort-Object Name)) {
                if ($baseModules -contains $module.Name) { continue }
                $hasTweaker = @('src/main/resources', 'src/client/resources') | Where-Object {
                    $resources = Join-Path $module.FullName $_
                    (Test-Path -LiteralPath $resources) -and
                        (Get-ChildItem -LiteralPath $resources -Filter '*.classtweaker' -File).Count -gt 0
                }
                if ($hasTweaker) {
                    $stages.Add(@{ Tasks = ":$($module.Name):jar"; Optional = $true })
                }
            }
            $stages.Add(@{ Tasks = 'build :build-logic:check'; Optional = $false })
        }
        $elapsed = [System.Diagnostics.Stopwatch]::StartNew()
        Write-Output "${target}: build started; logs: $log"
        for ($stageIndex = 0; $stageIndex -lt $stages.Count; $stageIndex++) {
            $stage = $stages[$stageIndex]
            $stageLog = if ($stages.Count -eq 1) { $log } else {
                $log -replace '\.log$', ("-stage{0:D2}.log" -f ($stageIndex + 1))
            }
            $remaining = $TimeoutMinutes * 60000 - $elapsed.ElapsedMilliseconds
            if ($remaining -le 0) { throw "$target build exceeded its total time limit." }
            $command = '"{0}" /d /s /c ""{1}" {2} -x javadoc --no-daemon --max-workers=2 --no-parallel "-Dorg.gradle.jvmargs=-Xmx{3} -XX:MaxMetaspaceSize=768M -XX:ActiveProcessorCount=2" > "{4}" 2>&1"' -f $env:ComSpec, $wrapper, $stage.Tasks, $heap, $stageLog
            Write-Output "${target}: stage $($stageIndex + 1)/$($stages.Count): $($stage.Tasks)"
            $buildExit = [AsyncFabricVerificationJob]::Run($env:ComSpec, $command, $directory, [uint32]$remaining)
            Get-Content -LiteralPath $stageLog -Tail 24
            if ($buildExit -ne 0) {
                if ($stage.Optional) {
                    Write-Output "Provider bootstrap deferred; the final full build must still pass. Log: $stageLog"
                } else {
                    throw "$target build failed with exit code $buildExit. Log: $stageLog"
                }
            }
        }
        Write-Output "${target}: build passed; process tree closed."
    }
} finally {
    $env:JAVA_TOOL_OPTIONS = $previousJavaOptions
}
