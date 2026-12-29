#if PROXY_RECOVERY_TESTS
// Separate entry point for VoltaSetup.csproj: DefineConstants=PROXY_RECOVERY_TESTS,
// StartupObject=Volta.Setup.InstallerProxyRecoveryTest. Never calls the real Windows API.
using System;
using Snapshot = Volta.Setup.Proxy.Snapshot;

namespace Volta.Setup
{
    internal static class InstallerProxyRecoveryTest
    {
        private const string Server = "127.0.0.1:10809";
        private const string Legacy = "{\"previous\":{\"proxyEnable\":0,\"flags\":1},\"applied\":\"127.0.0.1:10809\"}";
        private const string Original = "{\"proxyEnable\":null,\"proxyServer\":null,\"proxyOverride\":null,\"autoConfigUrl\":null,\"flags\":1}";
        private const string Bypass = "example.test;*.example.test;" + Proxy.DefaultBypass;
        private const string Current = "{\"previous\":" + Original + ",\"applied\":\"127.0.0.1:10809\",\"bypass\":\"" + Bypass + "\",\"replacing\":null}";

        private static void Check(bool ok, string detail)
        {
            if (!ok) throw new Exception(detail);
        }

        private static void Main()
        {
            var mine = new Snapshot(1, Server, Bypass, null, 3);
            var standard = new Snapshot(1, Server, Proxy.DefaultBypass, null, 3);
            var now = mine;
            int writes = 0;
            Func<Snapshot, bool> write = value => { writes++; now = value; return true; };
            foreach (var edited in new[] {
                new Snapshot(1, null, Bypass, null, 3), new Snapshot(1, "", Bypass, null, 3),
                new Snapshot(1, "other:3128", Bypass, null, 3), new Snapshot(0, Server, Bypass, null, 3),
                new Snapshot(1, Server, Bypass, null, 11), new Snapshot(1, Server, Bypass, "https://example.test/a.pac", 3),
                new Snapshot(1, Server, "new;" + Bypass, null, 3), standard
            })
            {
                now = edited;
                Check(Proxy.Restore(Current, () => now, write) && writes == 0, "manual settings overwritten");
            }
            now = mine;
            Check(Proxy.Restore(Legacy, () => now, write) && writes == 0, "guessed legacy bypass");
            now = standard;
            foreach (string invalid in new[] { "{}", "null", Legacy + "!", Legacy.Substring(0, Legacy.Length - 1),
                Legacy.Replace("10809", "99999"), Legacy.Replace("\"proxyEnable\":0", "\"proxyEnable\":\"0\""),
                Legacy.Replace("\"previous\"", "\"missing\""), Current.Replace("\"flags\":1", "\"flags\":-1") })
                Check(!Proxy.Restore(invalid, () => now, write) && writes == 0, "invalid backup accepted");
            Check(Proxy.Restore(Legacy, () => now, write) && now.Enable == 0 && now.Flags == 1 && writes == 1, "legacy recovery");
            now = mine;
            Check(!Proxy.Restore(Current, () => now, value => false), "refused write consumed backup");
            Check(!Proxy.Restore(Current, () => now, value => true), "missing readback");
            Check(Proxy.Restore(Current, () => now, write) && now.Enable == null && now.Server == null && writes == 2, "absent values");
            Check(Proxy.Restore(Current, () => now, write) && writes == 2, "unnecessary retry");
            var pending = Current.Replace("\"replacing\":null", "\"replacing\":{\"proxyEnable\":1,\"proxyServer\":\"127.0.0.1:20809\"," +
                "\"proxyOverride\":\"" + Proxy.DefaultBypass + "\",\"autoConfigUrl\":null,\"flags\":3}");
            now = standard;
            Check(!Proxy.Restore(pending, () => now, write) && writes == 2, "ambiguous write consumed backup");
            now = new Snapshot(1, "127.0.0.1:20809", Proxy.DefaultBypass, null, 3);
            Check(Proxy.Restore(pending, () => now, write) && writes == 3 && now.Enable == null, "port change recovery");
        }
    }
}
#endif
