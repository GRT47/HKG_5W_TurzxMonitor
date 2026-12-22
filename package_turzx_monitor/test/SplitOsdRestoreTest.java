package com.hkg.turzxmonitor;

import java.nio.file.Files;
import java.nio.file.Path;

import static com.hkg.turzxmonitor.TurzxMonitorMain.*;

/** Host regression for the dashboard and blocker startup path, including the live config copy. */
public final class SplitOsdRestoreTest {
    private static void boot(Path dir, boolean expected) {
        TurzxOverlayController.init(dir.toString());
        SplitOsdBlocker.start(TurzxOverlayController.getConfig().blockSplitOsd);
        int row = TurzxOverlayController.tuningValue(TurzxOverlayController.ROW_BLOCK_SPLIT_OSD);
        if (row != (expected ? 1 : 0) || SplitOsdBlocker.isEnabled() != expected) {
            throw new AssertionError("Expected block_split_osd=" + expected
                    + " after startup, row=" + row + ", blocker=" + SplitOsdBlocker.isEnabled());
        }
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("turzx-osd-");
        Path conf = Files.createDirectory(dir.resolve("config")).resolve("monitor.conf");
        boot(dir, false);
        for (boolean on : new boolean[]{true, false}) {
            TurzxOverlayController.setBlockSplitOsd(on);
            if (!Files.isRegularFile(conf) || loadMonitorConfig(conf.toFile()).blockSplitOsd != on) {
                throw new AssertionError("Dashboard did not save block_split_osd=" + on);
            }
            // Discard the live value so a missing restore cannot pass by keeping the previous switch state.
            TurzxOverlayController.getConfig().blockSplitOsd = !on;
            boot(dir, on);
        }
        System.out.println("Split OSD startup tests passed (default, on, off).");
    }
}
