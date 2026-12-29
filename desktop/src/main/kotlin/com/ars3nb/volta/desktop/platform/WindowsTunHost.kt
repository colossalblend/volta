package com.ars3nb.volta.desktop.platform

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Local, read-only checks. No privilege prompt, driver loading or network management.
 * Ship xray.exe, wintun.dll and LICENSE-Wintun. DLL pin is for
 * wintun/bin/amd64/wintun.dll from https://www.wintun.net/builds/wintun-0.14.1.zip
 * (archive SHA256 07c256185d6ee3652e09fa55c0b673e2624b565e02c4b9091c79ca7d2f24ef51).
 * https://github.com/XTLS/Xray-core/releases/download/v26.12.22/Xray-windows-64.zip
 * (GitHub release asset 922437879). Never use a checksum from the install directory.
 */
internal object WindowsTunHost {
    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    internal fun trustedWintun(bytes: ByteArray): Boolean =
        sha256(bytes) == "e5da8447dc2c320edc0fc52fa01885c103de8c118481f683643cacc3220dafce"

    internal fun trustedXray(bytes: ByteArray): Boolean =
        sha256(bytes) == "ae822a90c80378365c4656b6606b3f226d36aa7cd4c1255c37fb8f031fcab3eb"

    fun checkBundle(resources: File) {
        check(WinApi.isWindows && System.getProperty("os.arch").lowercase() in setOf("amd64", "x86_64"))
        check(Files.isDirectory(resources.toPath(), NOFOLLOW_LINKS))
        fun read(name: String, max: Long): ByteArray {
            val file = File(resources, name)
            check(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() in 1..max) { "Missing TUN asset: $name" }
            return file.readBytes()
        }
        check(trustedXray(read("xray.exe", 96L * 1024 * 1024))) { "Xray binary mismatch" }
        check(trustedWintun(read("wintun.dll", 4L * 1024 * 1024))) { "Untrusted Wintun DLL" }
    }

    // Only UUIDs and module constants enter this script. No profile, execution-policy
    // override, user-supplied paths, hostnames or configuration text. No raw output logged.
    fun inspect(id: UUID, phase: String): Boolean {
        require(phase in setOf("preflight", "ready", "stopped"))
        val home = File(checkNotNull(System.getenv("SystemRoot")), "System32/WindowsPowerShell/v1.0")
        val script = $$"""
            $ErrorActionPreference = 'Stop'
            $ProgressPreference = 'SilentlyContinue'
            $env:PSModulePath = $PSHOME + '\Modules'
            $who = [Security.Principal.WindowsIdentity]::GetCurrent()
            $principal = [Security.Principal.WindowsPrincipal]::new($who)
            if (!$principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) { exit 1 }
            if (![Environment]::Is64BitOperatingSystem -or [Environment]::OSVersion.Version.Major -lt 10) { exit 2 }
            $phase = '$$phase'
            $name = '$${WindowsTun.name(id)}'
            $id = [guid]'$$id'
            $adapters = @(Get-NetAdapter -IncludeHidden)
            $ours = @($adapters | Where-Object { $_.Name -eq $name -or ($_.InterfaceGuid -and [guid]$_.InterfaceGuid -eq $id) })
            $addresses = @(Get-NetIPAddress -PolicyStore ActiveStore)
            $routes = @(Get-NetRoute -PolicyStore ActiveStore)
            if (!$adapters.Count -or !$addresses.Count -or !$routes.Count) { exit 3 }
            $ownedAddresses = @($addresses | Where-Object { $_.IPAddress -in '$${WindowsTun.V4}','$${WindowsTun.V6}' })
            if ($phase -ne 'ready') {
                if ($ours.Count -or $ownedAddresses.Count -or @($routes | Where-Object InterfaceAlias -eq $name).Count) { exit 3 }
                if ($phase -eq 'stopped') { 'OK'; exit 0 }
            }
            $other = @($routes | Where-Object InterfaceAlias -ne $name)
            $defaults = @($other | Where-Object { $_.DestinationPrefix -in '0.0.0.0/0','::/0' })
            $links = @($defaults.InterfaceIndex | Sort-Object -Unique)
            if ($links.Count -ne 1) { exit 4 }
            $physical = @($adapters | Where-Object { $_.ifIndex -eq $links[0] -and $_.HardwareInterface -and $_.Status -eq 'Up' })
            if ($physical.Count -ne 1) { exit 5 }
            if (@($adapters | Where-Object { $_.Status -eq 'Up' -and $_.Name -ne $name -and $_.InterfaceDescription -match 'Wintun|WireGuard|TAP-Windows|VPN|TUN Tunnel' }).Count) { exit 6 }
            if (@($other | Where-Object { $_.DestinationPrefix -match '/1$|^198\.(18|19)\.|^fd76:6f6c:7461:' }).Count) { exit 7 }
            $ip = @(Get-NetIPInterface -InterfaceIndex $links[0])
            if (!$ip.Count -or @($ip | Where-Object { $_.Forwarding -eq 'Enabled' -or $_.WeakHostSend -eq 'Enabled' }).Count) { exit 8 }
            if ($phase -eq 'ready') {
                if ($ours.Count -ne 1 -or $ours[0].Name -ne $name -or [guid]$ours[0].InterfaceGuid -ne $id -or $ours[0].Status -ne 'Up') { exit 9 }
                $index = $ours[0].ifIndex
                if ($ownedAddresses.Count -ne 2 -or '$${WindowsTun.V4}' -notin $ownedAddresses.IPAddress -or '$${WindowsTun.V6}' -notin $ownedAddresses.IPAddress) { exit 10 }
                if (@($ownedAddresses | Where-Object { $_.InterfaceIndex -ne $index -or $_.AddressState -ne 'Preferred' }).Count) { exit 10 }
                foreach ($prefix in '0.0.0.0/0','::/0') {
                    $paths = @($routes | Where-Object DestinationPrefix -eq $prefix | Sort-Object { $_.RouteMetric + $_.InterfaceMetric })
                    if (!$paths.Count -or $paths[0].InterfaceIndex -ne $index) { exit 11 }
                    if ($paths.Count -gt 1 -and ($paths[1].RouteMetric + $paths[1].InterfaceMetric) -le ($paths[0].RouteMetric + $paths[0].InterfaceMetric)) { exit 12 }
                }
                $dns = @(Get-DnsClientServerAddress -InterfaceIndex $index | ForEach-Object { $_.ServerAddresses })
                if ($dns.Count -ne 2 -or '$${WindowsTun.DNS4}' -notin $dns -or '$${WindowsTun.DNS6}' -notin $dns) { exit 13 }
            }
            'OK'
        """.trimIndent()
        val builder = ProcessBuilder(File(home, "powershell.exe").absolutePath, "-NoLogo", "-NoProfile",
            "-NonInteractive", "-Command", script).directory(home).redirectError(ProcessBuilder.Redirect.DISCARD)
        builder.environment()["PSModulePath"] = File(home, "Modules").absolutePath
        val process = builder.start()
        try {
            process.outputStream.close()
            if (!process.waitFor(12, TimeUnit.SECONDS) || process.exitValue() != 0) return false
            return process.inputStream.bufferedReader().use { it.readText().trim() == "OK" }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw java.util.concurrent.CancellationException("TUN inspection interrupted")
        } finally {
            if (process.isAlive) process.destroyForcibly()
            process.inputStream.close()
        }
    }
}
