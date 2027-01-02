package net.notenoughminecraft.fastdfu.cli;

import java.util.Locale;

/**
 * Lightweight stderr progress and ETA formatting helpers shared by the launcher and CLI.
 *
 * <p>Has zero Mojang/third-party dependencies so it can be loaded safely before Minecraft jars
 * are resolved.
 */
public final class ProgressLogger {
    private static final long TTY_INTERVAL_NANOS = 500_000_000L;
    private static final long LOG_INTERVAL_NANOS = 1_000_000_000L;

    private ProgressLogger() {
    }

    public static void log(String message) {
        System.err.println("[FastDFU] " + message);
    }

    public static String formatBytes(long bytes) {
        if (bytes < 0) {
            return "?";
        }
        if (bytes < 1024L) {
            return bytes + " B";
        }
        double kib = bytes / 1024.0;
        if (kib < 1024.0) {
            return String.format(Locale.ROOT, "%.1f KiB", kib);
        }
        double mib = kib / 1024.0;
        if (mib < 1024.0) {
            return String.format(Locale.ROOT, "%.1f MiB", mib);
        }
        return String.format(Locale.ROOT, "%.2f GiB", mib / 1024.0);
    }

    public static String formatDuration(double seconds) {
        if (!Double.isFinite(seconds) || seconds < 0) {
            return "--";
        }
        if (seconds < 1.0) {
            return String.format(Locale.ROOT, "%.2fs", seconds);
        }
        if (seconds < 10.0) {
            return String.format(Locale.ROOT, "%.1fs", seconds);
        }
        long totalSec = Math.round(seconds);
        long hours = totalSec / 3600L;
        long mins = (totalSec % 3600L) / 60L;
        long secs = totalSec % 60L;
        if (hours > 0) {
            return String.format(Locale.ROOT, "%dh%02dm%02ds", hours, mins, secs);
        }
        if (mins > 0) {
            return String.format(Locale.ROOT, "%dm%02ds", mins, secs);
        }
        return secs + "s";
    }

    public static String formatEta(double done, double total, double elapsedSec) {
        if (total <= 0.0 || done <= 0.0 || elapsedSec < 0.05) {
            return "--";
        }
        if (done >= total) {
            return "0s";
        }
        double remainingSec = (total - done) * (elapsedSec / done);
        if (remainingSec < 1.0) {
            return "<1s";
        }
        return formatDuration(remainingSec);
    }

    /**
     * Thread-safe stderr progress line writer that updates in place on interactive terminals
     * and emits throttled newline-terminated lines when redirected.
     */
    public static final class LiveLine {
        private final boolean interactive;
        private final long minIntervalNanos;
        private long lastPrintNanos;
        private int lastLineLength;
        private boolean activeLine;

        public LiveLine() {
            this(System.console() != null);
        }

        LiveLine(boolean interactive) {
            this.interactive = interactive;
            this.minIntervalNanos = interactive ? TTY_INTERVAL_NANOS : LOG_INTERVAL_NANOS;
        }

        public synchronized void resetTimer() {
            this.lastPrintNanos = System.nanoTime();
        }

        public synchronized void update(String message, boolean force) {
            long now = System.nanoTime();
            if (!force && lastPrintNanos != 0L && (now - lastPrintNanos) < minIntervalNanos) {
                return;
            }
            lastPrintNanos = now;
            String line = "[FastDFU] " + message;
            if (interactive) {
                String padded = padTo(line, lastLineLength);
                System.err.print('\r' + padded);
                System.err.flush();
                lastLineLength = line.length();
                activeLine = true;
            } else {
                System.err.println(line);
            }
        }

        public synchronized void finish(String message) {
            String line = "[FastDFU] " + message;
            if (interactive && activeLine) {
                System.err.println('\r' + padTo(line, lastLineLength));
            } else {
                System.err.println(line);
            }
            lastPrintNanos = 0L;
            lastLineLength = 0;
            activeLine = false;
        }

        public synchronized void logMessage(String rawLine) {
            if (interactive && activeLine) {
                System.err.println('\r' + padTo("", lastLineLength));
                lastLineLength = 0;
                activeLine = false;
            }
            System.err.println(rawLine);
        }

        private static String padTo(String s, int targetLength) {
            if (s.length() >= targetLength) {
                return s;
            }
            return s + " ".repeat(targetLength - s.length());
        }
    }
}
