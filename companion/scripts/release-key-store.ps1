# Functions that release.ps1 and release-key.ps1 share. The release key is held in memory and in Windows Credential
# Manager. It goes to other programs over stdin only: never a file, a command line or the screen.
$OutputEncoding = New-Object Text.ASCIIEncoding
$releaseKeyName = 'dittoSPACE companion release key'

function Add-CredentialType {
    if ('ReleaseKeyStore' -as [type]) { return }
    Add-Type -TypeDefinition @'
using System;
using System.ComponentModel;
using System.Runtime.InteropServices;
using System.Text;

public static class ReleaseKeyStore {
    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct Credential {
        public uint Flags;
        public uint Type;
        public string TargetName;
        public string Comment;
        public long LastWritten;
        public uint BlobSize;
        public IntPtr Blob;
        public uint Persist;
        public uint AttributeCount;
        public IntPtr Attributes;
        public string TargetAlias;
        public string UserName;
    }

    [DllImport("advapi32.dll", EntryPoint = "CredReadW", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern bool CredRead(string target, uint type, uint flags, out IntPtr credential);
    [DllImport("advapi32.dll", EntryPoint = "CredWriteW", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern bool CredWrite(ref Credential credential, uint flags);
    [DllImport("advapi32.dll")]
    private static extern void CredFree(IntPtr credential);

    private const uint Generic = 1;
    private const uint LocalMachine = 2;
    private const int NotFound = 1168;

    public static string Read(string target) {
        IntPtr found;
        if (!CredRead(target, Generic, 0, out found)) {
            int error = Marshal.GetLastWin32Error();
            if (error == NotFound) return null;
            throw new Win32Exception(error);
        }
        try {
            Credential credential = (Credential)Marshal.PtrToStructure(found, typeof(Credential));
            byte[] bytes = new byte[credential.BlobSize];
            Marshal.Copy(credential.Blob, bytes, 0, bytes.Length);
            return Encoding.ASCII.GetString(bytes);
        } finally {
            CredFree(found);
        }
    }

    public static void Write(string target, string secret) {
        byte[] bytes = Encoding.ASCII.GetBytes(secret);
        IntPtr blob = Marshal.AllocHGlobal(bytes.Length);
        try {
            Marshal.Copy(bytes, 0, blob, bytes.Length);
            Credential credential = new Credential();
            credential.Type = Generic;
            credential.TargetName = target;
            credential.UserName = "release";
            credential.BlobSize = (uint)bytes.Length;
            credential.Blob = blob;
            credential.Persist = LocalMachine;
            if (!CredWrite(ref credential, 0)) throw new Win32Exception(Marshal.GetLastWin32Error());
        } finally {
            Marshal.Copy(new byte[bytes.Length], 0, blob, bytes.Length);
            Marshal.FreeHGlobal(blob);
        }
    }
}
'@
}

function Find-ReleaseKey {
    Add-CredentialType
    [ReleaseKeyStore]::Read($releaseKeyName)
}

function Read-ReleaseKey {
    $key = Find-ReleaseKey
    if (-not $key) { throw 'this PC has no release key; see release-key.ps1' }
    $key
}

function Save-ReleaseKey([string]$Key) {
    Add-CredentialType
    [ReleaseKeyStore]::Write($releaseKeyName, $Key)
}

# Runs tools/release-sign with the key on stdin.
function Invoke-ReleaseSign([string]$Key, [Parameter(ValueFromRemainingArguments)][string[]]$Arguments) {
    $java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/java' } else { 'java' }
    $source = Join-Path $PSScriptRoot '../../tools/release-sign/ReleaseSign.java'
    $output = $Key | & $java $source @Arguments
    if ($LASTEXITCODE -ne 0) { throw "release-sign $($Arguments[0]) failed" }
    $output
}

function Get-ReleasePublicKey([string]$Key) {
    "$(Invoke-ReleaseSign $Key public)".Trim()
}
