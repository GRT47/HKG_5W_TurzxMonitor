package com.hkg.turzxmonitor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;

import static com.hkg.turzxmonitor.TurzxMonitorMain.*;

/**
 * Host-only regression tests. From package_turzx_monitor after compiling src_java and src_stubs:
 * javac --release 8 -encoding UTF-8 -cp build/classes -d build/test test/TelemetryCacheTest.java
 * java -cp "build/classes;build/test" com.hkg.turzxmonitor.TelemetryCacheTest
 */
public final class TelemetryCacheTest {
    private static final long NOW = 1700000000000L;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void write(Path path, String json) throws Exception {
        Files.write(path, json.getBytes(StandardCharsets.UTF_8));
        Files.setLastModifiedTime(path, FileTime.fromMillis(NOW));
    }

    private static void testSysMonitor(Path dir) throws Exception {
        Path primary = dir.resolve("state.json"), legacy = dir.resolve("legacy-state.json");
        SysMonitorFile file = new SysMonitorFile(primary.toString(), legacy.toString());
        TelemetrySnapshot s = new TelemetrySnapshot();
        check(file.read(NOW) == null, "no shared state must allow standalone polling");
        write(legacy, "{\"ok\":true,\"soc\":48}");
        String json = "{\"ok\":true,\"soc\":81,\"packA\":-2.5,\"frontDefog\":false,\"battTempC\":0}";
        write(primary, json);
        SysMonitorValues first = file.read(NOW);
        check(first != null && first == file.read(NOW + 100), "unchanged state was reparsed");
        s.hvacFrontDefog = true;
        s.dteKm = 345;
        first.apply(s);
        check(s.displaySocPct == 81 && s.packCurrA == -2.5 && s.hasPackCurrent && !s.hvacFrontDefog
                && s.battMinTempC == 0 && s.dteKm == 345, "merge only fields supplied by the primary");
        s.displaySocPct = 64;
        file.read(NOW + 200).apply(s);
        check(s.displaySocPct == 81, "cached values must still participate in the next poll");
        write(primary, json.replace("81", "82"));
        file.read(NOW + 300).apply(s);
        check(s.displaySocPct == 82, "same length and mtime rewrite missed");
        write(primary, "{\"ok\":true,\"soc\":99");
        file.read(NOW + 400).apply(s);
        check(s.displaySocPct == 48, "truncated primary should fall back to legacy");
        write(primary, "{\"ok\":false}");
        Files.setLastModifiedTime(legacy, FileTime.fromMillis(NOW - 5000));
        check(file.read(NOW) == null, "invalid state must allow UDS fallback");
        char[] padding = new char[12000];
        Arrays.fill(padding, 'x');
        write(primary, "{\"ok\":true,\"padding\":\"" + new String(padding) + "\",\"soc\":73}");
        SysMonitorValues large = file.read(NOW);
        large.apply(s);
        check(s.displaySocPct == 73 && large == file.read(NOW + 4999), "read past 8 KiB and reuse");
        check(file.read(NOW + 5000) == null, "expired state returned from cache");
        write(primary, json);
        check(file.read(NOW) != first, "returning feed should be read again");
    }

    private static void testBridge(Path dir) throws Exception {
        Path primary = dir.resolve("bridge.json"), legacy = dir.resolve("legacy-bridge.json");
        CarrotBridgeFile file = new CarrotBridgeFile(primary.toString(), legacy.toString());
        TelemetrySnapshot s = new TelemetrySnapshot();
        String json = "{\"discoveredCarrotIp\":null,\"targets\":\"[192.168.0.1,192.168.0.103]\","
                + "\"lastPacket\":{\"nPosSpeed\":35,\"nSdiType\":4,\"nSdiBlockSpeed\":80,"
                + "\"nSdiBlockDist\":1800,\"nTBTTurnType\":13,\"nTBTDist\":420,\"szTBTMainText\":\"양재IC\"}}";
        write(primary, json);
        CarrotValues first = file.read(NOW);
        file.merge(first, s);
        check(!s.carrotConnected && "192.168.0.103".equals(s.carrotIp) && s.carrotSpeedKph == 35
                && s.carrotSdiType == 4 && s.carrotSdiSpeedLimit == 80 && s.carrotSdiDistM == 1800
                && s.carrotTbtDistM == 420 && "양재IC".equals(s.carrotTbtRoad), "bridge SDI/TBT fallback");
        long turnMs = s.carrotTbtTurnTypeMs;
        s.carrotSpeedKph = 10;
        file.merge(file.read(NOW + 100), s);
        check(s.carrotSpeedKph == 35 && s.carrotTbtTurnTypeMs == turnMs, "fallback without a new turn timestamp");
        check(parseCarrotManJson("{\"vEgo\":52,\"tbt_dist\":315,\"active\":false,\"vCruise\":90}", s),
                "direct packet not recognized");
        CarrotValues cached = file.read(NOW + 200);
        file.merge(cached, s);
        check(first == cached && s.carrotConnected && s.carrotSpeedKph == 52 && s.carrotCruiseKph == 0
                && s.carrotTbtDistM == 315, "cached bridge overwrote direct data");
        write(primary, json.replace("420", "280"));
        file.merge(file.read(NOW + 300), s);
        check(s.carrotTbtDistM == 280 && s.carrotSpeedKph == 52, "new TBT with live speed");
        s.carrotConnected = false;
        file.merge(file.read(NOW + 11999), s);
        check(s.carrotSpeedKph == 35 && !s.carrotConnected, "disconnected speed fallback");
        check(file.read(NOW + 12000) == null, "expired bridge");
        write(legacy, "{\"discoveredCarrotIp\":\"192.168.0.104\",\"nTBTDist\":0}");
        Files.setLastModifiedTime(primary, FileTime.fromMillis(NOW - 12000));
        file.merge(file.read(NOW), s);
        check("192.168.0.104".equals(s.carrotIp) && s.carrotTbtTurnType == -1, "legacy bridge after expiry");
    }

    private static void testArpAndPreview() {
        class FakeArp extends TelemetryCollector.CarrotArpDiscovery {
            int scans;
            @Override String scan() { return ++scans == 4 ? "192.168.0.104" : ""; }
        }
        FakeArp arp = new FakeArp();
        for (long t = 0; t < 8000; t += 100) {
            check(arp.lookup(t).isEmpty(), "unexpected IP");
            if (t % 2500 == 0) arp.lookup(t);
        }
        check(arp.scans == 3, "poll and WS should share misses at 0, 1 and 3 seconds");
        check("192.168.0.104".equals(arp.lookup(8000)) && arp.lookup(8500).equals("192.168.0.104")
                && arp.scans == 4, "positive result shared");
        check(arp.lookup(9000).isEmpty() && arp.scans == 5, "retry interval after discovery");
        check(!TurzxUsbDriver.hasPreviewDemand(NOW, 0)
                && TurzxUsbDriver.hasPreviewDemand(NOW + 4999, NOW)
                && !TurzxUsbDriver.hasPreviewDemand(NOW + 5000, NOW), "web preview demand window");
    }

    public static void main(String[] args) throws Exception {
        TelemetrySnapshot traffic = new TelemetrySnapshot();
        CarrotValues report = new CarrotValues("{\"traffic_state\":1,\"xState\":3}", false);
        check(report.apply(traffic, true) && traffic.carrotTrafficState == 1
                && traffic.carrotXState == 3, "1.5.25 traffic and stop state");
        traffic.carrotTrafficMs++;
        traffic.carrotTrafficState = 2;
        report.apply(traffic, true);
        check(traffic.carrotTrafficState == 2, "cached traffic overrode newer live state");
        Path dir = Files.createTempDirectory("turzx-cache-");
        System.out.println("Fixtures: " + dir);
        testSysMonitor(dir);
        testBridge(dir);
        testArpAndPreview();
        System.out.println("Telemetry cache tests passed.");
    }
}
