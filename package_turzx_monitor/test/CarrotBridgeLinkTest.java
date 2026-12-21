package com.hkg.turzxmonitor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

import static com.hkg.turzxmonitor.TurzxMonitorMain.*;

/** Host-only companion to TelemetryCacheTest. Uses no network or Android services. */
public final class CarrotBridgeLinkTest {
    private static final long NOW = 1700000000000L;
    private static final String PACKET = "{\"carrotIndex\":1,\"epochTime\":1700000000,\"nTBTDist\":360,"
            + "\"nTBTTurnType\":13,\"nRoadLimitSpeed\":60,\"nPosSpeed\":47,\"szTBTMainText\":\"서울역\"}";
    private static final String STATUS = "{\"timestampMs\":1700000000000,\"udp7705Ready\":true,"
            + "\"commaTxEnabled\":true,\"commaAlive\":false,\"discoveredCarrotIp\":\"192.168.4.10\","
            + "\"wlanIp\":\"192.168.4.23\",\"targets\":\"[192.168.4.255]\","
            + "\"arpScanMs\":1699999999000,\"arpPeerCount\":0,\"lastPacket\":" + PACKET + "}";

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void write(Path file, String json) throws Exception {
        Files.write(file, json.getBytes(StandardCharsets.UTF_8));
        Files.setLastModifiedTime(file, FileTime.fromMillis(NOW));
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("carrot-link-");
        System.out.println("Fixtures: " + dir);
        Path primary = dir.resolve("status.json"), legacy = dir.resolve("old.json");
        CarrotBridgeFile feed = new CarrotBridgeFile(primary.toString(), legacy.toString());
        TelemetrySnapshot s = new TelemetrySnapshot();
        check(feed.read(NOW) == null && !feed.yieldPrimary(NOW) && !feed.hasEmptyScan(NOW), "standalone");
        CarrotValues udp = feed.decodePacket(PACKET);
        feed.mergeLocalPacket(udp, s);
        write(primary, STATUS);
        CarrotValues status = feed.read(NOW);
        check(status == udp, "UDP then file should reuse the same packet");
        feed.merge(status, s);
        check(s.carrotTbtDistM == 360 && s.carrotSpeedKph == 47 && "서울역".equals(s.carrotTbtRoad)
                && !s.carrotConnected && s.carrotIp.isEmpty(), "local navigation must not simulate Comma");
        check(feed.isLocalSender("192.168.4.23", NOW) && !feed.isLocalSender("192.168.4.10", NOW),
                "station and remote sender");
        check(feed.yieldPrimary(NOW) && feed.hasEmptyScan(NOW + 3999) && !feed.hasEmptyScan(NOW + 4000),
                "ARP age independent of status age");
        CarrotValues newer = feed.decodePacket(PACKET.replace("360", "270").replace("47", "49"));
        check(newer != udp, "same index and epoch but new data");
        feed.mergeLocalPacket(newer, s);
        s.carrotSpeedKph = 0;
        feed.merge(feed.read(NOW + 200), s);
        check(s.carrotTbtDistM == 270 && s.carrotSpeedKph == 49, "unchanged file rolled back 7706");
        check(!feed.yieldPrimary(NOW + 5000) && !feed.yieldPrimary(NOW - 1)
                && !feed.isLocalSender("192.168.4.23", NOW + 5000), "stalled poller / time adjustment");
        check(feed.read(NOW + 5000) == null, "stale embedded timestamp even with recent mtime");

        String live = STATUS.replace("\"commaAlive\":false", "\"commaAlive\":true").replace("360", "180");
        write(primary, live);
        CarrotValues restarted = feed.read(NOW);
        feed.merge(restarted, s);
        check(feed.decodePacket(PACKET.replace("360", "180")) == restarted, "file then UDP");
        check(feed.yieldPrimary(NOW) && "192.168.4.10".equals(feed.sharedIp(NOW))
                && s.carrotTbtDistM == 180 && !s.carrotConnected, "restart");
        for (String bad : new String[]{"", "{}", "{not-json}", live.substring(0, live.length() - 1),
                live.replace("1700000000000", "1699999990000"), live.replace("1700000000000", "1700000001000"),
                live.replace("1700000000000", "1700000000000x"),
                STATUS.replace(PACKET, "null"), STATUS.replace(PACKET, "{}")}) {
            write(primary, bad);
            feed.merge(feed.read(NOW), s);
            check(!feed.yieldPrimary(NOW) && !feed.hasEmptyScan(NOW) && feed.sharedIp(NOW) == null
                    && s.carrotIp.isEmpty(), "bad status blocked independent discovery: " + bad);
        }
        for (String disabled : new String[]{"udp7705Ready", "commaTxEnabled"}) {
            write(primary, live.replace(disabled + "\":true", disabled + "\":false"));
            check(feed.read(NOW) != null && !feed.yieldPrimary(NOW) && !feed.hasEmptyScan(NOW)
                    && feed.sharedIp(NOW) == null, "navigation should survive disabled discovery");
        }
        write(primary, STATUS.replace("\"arpPeerCount\":0", "\"arpPeerCount\":1"));
        check(feed.read(NOW) != null && !feed.hasEmptyScan(NOW), "nonempty ARP must allow fallback");
        for (String invalid : new String[]{STATUS.replace("\"arpPeerCount\":0", "\"arpPeerCount\":0x"),
                STATUS.replace("192.168.4.23", "0.0.0.0"), STATUS.replace("192.168.4.23", "192.168.4.999"),
                STATUS.replace("1699999999000", "1700000000001"),
                STATUS.replace("udp7705Ready\":true", "udp7705Ready\":truex")}) {
            write(primary, invalid);
            feed.read(NOW);
            check(!feed.hasEmptyScan(NOW), "untrusted negative discovery result");
        }
        for (String ip : new String[]{"192.168.4.23", "192.168.4.255", "127.0.0.1", "192.168.4.999", "bad"}) {
            write(primary, live.replace("192.168.4.10", ip));
            check(feed.read(NOW) != null && feed.sharedIp(NOW) == null, "bad peer " + ip);
        }
        write(primary, STATUS.replace("\"arpScanMs\":1699999999000,", ""));
        check(feed.read(NOW) != null && !feed.hasEmptyScan(NOW), "ARP failure is not an empty scan");
        write(legacy, "{\"timestampMs\":1700000000000,\"targets\":\"[192.168.4.25]\",\"lastPacket\":" + PACKET + "}");
        Files.setLastModifiedTime(primary, FileTime.fromMillis(NOW - 12000));
        feed.merge(feed.read(NOW), s);
        check(feed.yieldPrimary(NOW) && !feed.hasEmptyScan(NOW) && "192.168.4.25".equals(s.carrotIp),
                "older producer and legacy path");
        write(primary, live);
        s.carrotConnected = true;
        s.carrotIp = "192.168.4.111";
        feed.merge(feed.read(NOW), s);
        check("192.168.4.111".equals(s.carrotIp), "bridge replaced direct connection");
        // Deliver a local packet while the poller is waiting for the snapshot lock.
        long now = System.currentTimeMillis();
        String recent = STATUS.replace("1700000000000", Long.toString(now - 100));
        write(primary, recent);
        Files.setLastModifiedTime(primary, FileTime.fromMillis(now));
        CarrotValues pending = feed.read(now);
        check(pending != null, "pending file");
        feed.mergeLocalPacket(feed.decodePacket(PACKET.replace("360", "120")), s);
        feed.merge(pending, s);
        check(s.carrotTbtDistM == 120, "delayed file replaced local UDP received while waiting");
        write(primary, "{broken}");
        Files.setLastModifiedTime(primary, FileTime.fromMillis(now));
        feed.merge(feed.read(now), s);
        check(s.carrotConnected && "192.168.4.111".equals(s.carrotIp)
                && s.carrotTbtDistM == 120, "error lost direct connection or latest navigation");
        check(!isClusterMediaEvent("D/ClusterService: NaviCluster.updateTBTTrapInfo()")
                && isClusterMediaEvent("D/ClusterService: updateFilename::")
                && isClusterMediaEvent("I/ClusterService: setCurrentMode = 9")
                && isClusterMediaEvent("D/ClusterService: updateClusterRadioInfo"), "media filter");
        System.out.println("Carrot bridge integration tests passed.");
    }
}
