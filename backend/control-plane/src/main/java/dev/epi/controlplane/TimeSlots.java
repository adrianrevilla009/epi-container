package dev.epi.controlplane;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * The hours or days that a graph shows, until now.
 *
 * @param limits where each slot begins, and where the last one ends
 * @param zone where a day begins for the person
 */
record TimeSlots(List<Instant> limits, ChronoUnit unit, String zone) {

    /** @param days 1 for the last 24 hours, one by one, and otherwise whole days */
    static TimeSlots last(int days, String zone) {
        if (days < 1 || days > 90) {
            throw new BadRequestException("'days' is between 1 and 90");
        }
        ChronoUnit unit = days == 1 ? ChronoUnit.HOURS : ChronoUnit.DAYS;
        ZonedDateTime current;
        try {
            current = ZonedDateTime.now(ZoneId.of(zone)).truncatedTo(unit);
        } catch (DateTimeException e) {
            throw new BadRequestException("There is no time zone '" + zone + "'");
        }
        List<Instant> limits = new ArrayList<>();
        for (int i = (days == 1 ? 24 : days) - 1; i >= -1; i--) {
            limits.add(current.minus(i, unit).toInstant());
        }
        return new TimeSlots(List.copyOf(limits), unit, zone);
    }

    int count() {
        return limits.size() - 1;
    }

    Instant from(int slot) {
        return limits.get(slot);
    }

    Instant to(int slot) {
        return limits.get(slot + 1);
    }

    OffsetDateTime since() {
        return limits.getFirst().atOffset(ZoneOffset.UTC);
    }

    /** @return the slot, or -1 if the time is not in one */
    int of(Instant time) {
        int slot = count();
        while (slot >= 0 && time.isBefore(limits.get(slot))) {
            slot--;
        }
        return slot == count() ? -1 : slot;
    }
}
