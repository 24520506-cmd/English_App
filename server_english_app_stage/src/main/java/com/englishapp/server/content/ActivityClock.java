package com.englishapp.server.content;

import java.time.Instant;
import java.time.LocalDate;

record ActivityClock(String timezoneId, int utcOffsetSeconds, LocalDate localDate, Instant occurredAt) { }
