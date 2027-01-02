package net.notenoughminecraft.fastdfu.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class ProgressLoggerTest {
    @Test
    void formatBytesUnits() {
        assertEquals("?", ProgressLogger.formatBytes(-1));
        assertEquals("0 B", ProgressLogger.formatBytes(0));
        assertEquals("512 B", ProgressLogger.formatBytes(512));
        assertEquals("2.0 KiB", ProgressLogger.formatBytes(2048));
        assertEquals("1.5 MiB", ProgressLogger.formatBytes(1536L * 1024L));
        assertEquals("1.50 GiB", ProgressLogger.formatBytes(1536L * 1024L * 1024L));
    }

    @Test
    void formatDurationRanges() {
        assertEquals("--", ProgressLogger.formatDuration(-1.0));
        assertEquals("--", ProgressLogger.formatDuration(Double.NaN));
        assertEquals("0.42s", ProgressLogger.formatDuration(0.42));
        assertEquals("3.5s", ProgressLogger.formatDuration(3.5));
        assertEquals("45s", ProgressLogger.formatDuration(45.2));
        assertEquals("1m05s", ProgressLogger.formatDuration(65.0));
        assertEquals("1h02m03s", ProgressLogger.formatDuration(3723.0));
    }

    @Test
    void formatEtaEdgeCases() {
        assertEquals("--", ProgressLogger.formatEta(0, 100, 1.0));
        assertEquals("--", ProgressLogger.formatEta(50, 0, 1.0));
        assertEquals("--", ProgressLogger.formatEta(50, 100, 0.01));
        assertEquals("0s", ProgressLogger.formatEta(100, 100, 2.0));
        assertEquals("<1s", ProgressLogger.formatEta(95, 100, 1.0));
        assertEquals("10s", ProgressLogger.formatEta(50, 100, 10.0));
        assertEquals("2m00s", ProgressLogger.formatEta(20, 100, 30.0));
    }
}
