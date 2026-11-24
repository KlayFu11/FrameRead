package com.example.server.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

/** 可控时钟：按显式时间验证逐条到期，不依赖真实等待。 */
final class MutableTestClock extends Clock {

    private Instant now;

    MutableTestClock(Instant now) {
        this.now = now;
    }

    void advance(Duration duration) {
        now = now.plus(duration);
    }

    @Override public ZoneId getZone() { return ZoneOffset.UTC; }
    @Override public Clock withZone(ZoneId zone) { return this; }
    @Override public Instant instant() { return now; }
    @Override public long millis() { return now.toEpochMilli(); }
}
