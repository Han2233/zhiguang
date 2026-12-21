package com.tongji.llm.observe;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Objects;

/** Single-process daily budget for all model attempts, including incomplete usage records. */
final class AiLedger {
    private static final ZoneId BILLING_ZONE = ZoneId.of("Asia/Shanghai");

    record Status(BigDecimal reservedCny, BigDecimal spentCny, BigDecimal dailyCny, long unknown) {}
    private record Day(LocalDate date, BigDecimal reserved, BigDecimal spent, long unknown, long pending) {}

    private final Path path;
    private final BigDecimal daily;
    private final Clock clock;
    private Day day;
    private boolean unavailable;

    AiLedger(Path path, BigDecimal daily, Clock clock) {
        this.path = path == null ? null : path.toAbsolutePath();
        this.daily = Objects.requireNonNull(daily);
        this.clock = Objects.requireNonNull(clock);
        if (daily.signum() < 0) throw new IllegalArgumentException("Negative AI budget");
        day = empty(today());
        if (this.path == null) return;
        try {
            var saved = read();
            if (saved.date().isAfter(day.date())) throw new IOException("AI budget date is ahead of clock");
            if (saved.date().equals(day.date())) {
                day = saved;
                if (saved.reserved().signum() > 0) {
                    // After restart no completion callback can settle these reservations.
                    save(new Day(day.date(), BigDecimal.ZERO, saved.spent().add(saved.reserved()),
                            Math.addExact(saved.unknown(), saved.pending()), 0));
                }
            }
        } catch (NoSuchFileException absent) {
            // First start. Reserve writes the initial file before sending any model request.
        } catch (IOException | RuntimeException invalid) {
            unavailable = true;
        }
    }

    synchronized Ticket reserve(BigDecimal estimate) {
        if (unavailable || estimate == null || estimate.signum() <= 0 || !rollDay()) return null;
        var reserved = day.reserved().add(estimate);
        if (day.pending() == Long.MAX_VALUE || day.spent().add(reserved).compareTo(daily) > 0) return null;
        if (!save(new Day(day.date(), reserved, day.spent(), day.unknown(), day.pending() + 1))) return null;
        return new Ticket(day.date(), estimate);
    }

    synchronized Status status() {
        if (!unavailable) rollDay();
        return new Status(day.reserved(), day.spent(), daily, day.unknown());
    }

    final class Ticket {
        private final LocalDate date;
        private final BigDecimal estimate;
        private boolean settled;

        private Ticket(LocalDate date, BigDecimal estimate) {
            this.date = date;
            this.estimate = estimate;
        }

        void settle(BigDecimal actual) {
            synchronized (AiLedger.this) {
                if (settled) return;
                settled = true;
                if (unavailable || !rollDay() || !date.equals(day.date())) return;

                boolean unknown = actual == null || actual.signum() < 0;
                if (unknown && day.unknown() == Long.MAX_VALUE) {
                    unavailable = true;
                    return;
                }
                save(new Day(date, day.reserved().subtract(estimate),
                        day.spent().add(unknown ? estimate : actual), day.unknown() + (unknown ? 1 : 0), day.pending() - 1));
            }
        }
    }

    private LocalDate today() { return LocalDate.ofInstant(clock.instant(), BILLING_ZONE); }

    private static Day empty(LocalDate date) { return new Day(date, BigDecimal.ZERO, BigDecimal.ZERO, 0, 0); }

    private boolean rollDay() {
        var date = today();
        if (date.isBefore(day.date())) {
            unavailable = true;
            return false;
        }
        return date.equals(day.date()) || save(empty(date));
    }

    private Day read() throws IOException {
        if (Files.size(path) > 4096) throw new IOException("AI budget file too large");
        var fields = Files.readAllLines(path, StandardCharsets.UTF_8);
        if (fields.size() != 6 || !fields.getFirst().equals("1")) throw new IOException("Invalid AI budget format");
        var saved = new Day(LocalDate.parse(fields.get(1)), new BigDecimal(fields.get(2)),
                new BigDecimal(fields.get(3)), Long.parseLong(fields.get(4)), Long.parseLong(fields.get(5)));
        if (saved.reserved().signum() < 0 || saved.spent().signum() < 0 || saved.unknown() < 0
                || saved.pending() < 0 || (saved.pending() == 0) != (saved.reserved().signum() == 0)) {
            throw new IOException("Invalid AI budget balance");
        }
        return saved;
    }

    private boolean save(Day updated) {
        if (path != null) {
            Path temporary = null;
            try {
                Files.createDirectories(path.getParent());
                temporary = Files.createTempFile(path.getParent(), ".ai-budget-", ".tmp");
                var text = String.join("\n", "1", updated.date().toString(), updated.reserved().toString(),
                        updated.spent().toString(), Long.toString(updated.unknown()), Long.toString(updated.pending())) + "\n";
                try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                    var bytes = ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
                    while (bytes.hasRemaining()) channel.write(bytes);
                    channel.force(true);
                }
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException | RuntimeException invalid) {
                unavailable = true;
                if (temporary != null) {
                    try {
                        Files.deleteIfExists(temporary);
                    } catch (IOException | SecurityException ignored) {
                        // Failure leaves the previous ledger in place and rejects future reservations.
                    }
                }
                return false;
            }
        }
        day = updated;
        return true;
    }
}
