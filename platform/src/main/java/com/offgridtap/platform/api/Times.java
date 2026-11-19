package com.offgridtap.platform.api;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * Instants as SQL parameters. Always pass {@link OffsetDateTime} in UTC: a
 * {@code java.sql.Timestamp} is sent without a time zone and read in the database session's
 * zone, which silently shifts every time by the server's offset.
 */
public final class Times {

    private Times() {
    }

    public static OffsetDateTime sql(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
