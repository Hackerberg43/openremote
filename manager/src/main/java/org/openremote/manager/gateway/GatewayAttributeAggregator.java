/*
 * Copyright 2026, OpenRemote Inc.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.openremote.manager.gateway;

import java.math.BigInteger;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.openremote.model.attribute.AttributeEvent;
import org.openremote.model.attribute.AttributeRef;
import org.openremote.model.gateway.GatewayAttributeFilter;
import org.openremote.model.util.ValueUtil;

/**
 * Reduces the attribute events of each clock-aligned bucket to a single event, timestamped at the
 * start of the bucket like TimescaleDB's {@code time_bucket}. A bucket is sent when it ends, or
 * earlier when an event for a later bucket arrives. Buckets are only held in memory, so open ones
 * are lost on {@link #close}.
 */
class GatewayAttributeAggregator implements AutoCloseable {

  private final ScheduledExecutorService scheduler;
  private final Consumer<AttributeEvent> sender;
  private final Map<AttributeRef, Series> seriesMap = new ConcurrentHashMap<>();
  private volatile boolean closed;

  GatewayAttributeAggregator(ScheduledExecutorService scheduler, Consumer<AttributeEvent> sender) {
    this.scheduler = scheduler;
    this.sender = sender;
  }

  void add(AttributeEvent event, GatewayAttributeFilter.Aggregation aggregation, long interval) {
    if (event.isDeleted()) {
      Series removed = seriesMap.remove(event.getRef());
      if (removed != null) {
        removed.discard();
      }
      return;
    }
    // Asset changes republish unchanged attributes with the timestamp they already had
    if (closed || !event.valueChanged()) {
      return;
    }
    AttributeEvent completed =
        seriesMap
            .computeIfAbsent(event.getRef(), ref -> new Series())
            .add(event, aggregation, interval);
    if (completed != null) {
      sender.accept(completed);
    }
  }

  @Override
  public void close() {
    closed = true;
    seriesMap.values().forEach(Series::discard);
    seriesMap.clear();
  }

  static long getBucketStart(long timestamp, long interval) {
    // Datapoints are stored in local time, so that is what time_bucket aligns to
    long offset =
        ZoneId.systemDefault()
                .getRules()
                .getOffset(Instant.ofEpochMilli(timestamp))
                .getTotalSeconds()
            * 1000L;
    return timestamp - Math.floorMod(timestamp + offset, interval);
  }

  private class Series {
    private long bucketStart = Long.MIN_VALUE;
    private GatewayAttributeFilter.Aggregation aggregation;
    private AttributeEvent last;
    private Object min;
    private Object max;
    private double minNumber;
    private double maxNumber;
    private double sum;
    private long count;
    private ScheduledFuture<?> flushFuture;

    synchronized AttributeEvent add(
        AttributeEvent event, GatewayAttributeFilter.Aggregation aggregation, long interval) {
      long start = getBucketStart(event.getTimestamp(), interval);

      // A second partial aggregate would replace the one already sent for this bucket
      if (start < bucketStart || (start == bucketStart && last == null)) {
        return null;
      }

      AttributeEvent completed = null;
      if (start > bucketStart) {
        completed = complete();
        bucketStart = start;
        this.aggregation = aggregation;
        // Relative to the event rather than the system clock, as devices can supply timestamps
        long remaining = start + interval - event.getTimestamp();
        flushFuture = scheduler.schedule(() -> flush(start), remaining, TimeUnit.MILLISECONDS);
      }

      // Events are published concurrently, so they can arrive out of order
      if (last == null || event.getTimestamp() >= last.getTimestamp()) {
        last = event;
      }
      if (Number.class.isAssignableFrom(event.getTypeClass())) {
        event.getValue(Double.class).ifPresent(number -> include(event, number));
      }
      return completed;
    }

    private void include(AttributeEvent event, double number) {
      Object value = event.getValue().orElse(null);
      if (count == 0 || number < minNumber) {
        min = value;
        minNumber = number;
      }
      if (count == 0 || number > maxNumber) {
        max = value;
        maxNumber = number;
      }
      sum += number;
      count++;
    }

    private void flush(long start) {
      AttributeEvent completed;
      synchronized (this) {
        completed = start == bucketStart ? complete() : null;
      }
      if (completed != null) {
        sender.accept(completed);
      }
    }

    private AttributeEvent complete() {
      if (last == null) {
        return null;
      }
      // The buffered event is shared with other subscribers, so don't modify it
      AttributeEvent result = ValueUtil.clone(last);
      result.setMeta(ValueUtil.clone(last.getMeta()));
      result.setTimestamp(bucketStart);
      if (count > 0) {
        result.setValue(
            switch (aggregation) {
              case AVG -> average(last.getTypeClass());
              case MIN -> min;
              case MAX -> max;
            });
      }
      discard();
      return result;
    }

    private Object average(Class<?> type) {
      double average = sum / count;
      boolean integral =
          type == Integer.class
              || type == Long.class
              || type == Short.class
              || type == BigInteger.class;
      Object value = integral ? (Object) Math.round(average) : (Object) average;
      return ValueUtil.getValueCoerced(value, type).map(Object.class::cast).orElse(value);
    }

    private synchronized void discard() {
      if (flushFuture != null) {
        flushFuture.cancel(false);
        flushFuture = null;
      }
      last = null;
      min = null;
      max = null;
      sum = 0;
      count = 0;
    }
  }
}
