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
package org.openremote.model.gateway;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.time.Duration;
import java.util.Optional;
import org.openremote.model.attribute.Attribute;
import org.openremote.model.query.AssetQuery;
import org.openremote.model.util.TextUtil;
import org.openremote.model.util.TimeUtil;

/**
 * A filter for limiting when {@link org.openremote.model.attribute.AttributeEvent}s are sent to the
 * central instance. Consists of an {@link AssetQuery} and various options for limiting the
 * frequency of sending matched events. The options are OR'ed except for {@link #skipAlways}. A null
 * {@link #matcher} indicates a match all. If {@link #delta}, {@link #duration}, {@link
 * #valueChange} and {@link #skipAlways} are all null then any event that matches will not be
 * filtered. This facilitates an allow exclusion for one or more attributes provided the allow
 * filter is before any other filter that would also match the event.
 *
 * <p>None of the options, including {@link #skipAlways}, hold back the result of an attribute write
 * made by the central instance: the first agent update with the written value that follows the
 * write within five seconds is always sent.
 */
public class GatewayAttributeFilter {
  private static final long DAY_MILLIS = Duration.ofDays(1).toMillis();

  /** How the values received during {@link #duration} are reduced to a single value */
  public enum Aggregation {
    AVG,
    MIN,
    MAX
  }

  /**
   * The {@link AssetQuery} used to determine if an {@link
   * org.openremote.model.attribute.AttributeEvent} matches this filter
   */
  protected AssetQuery matcher;

  /** ISO8601 duration expression (e.g. PT1H) */
  protected String duration;

  /**
   * Send one aggregated value per {@link #duration} instead of the first value. Buckets are aligned
   * to the clock and the value is timestamped at the start of its bucket, so {@link #duration} must
   * divide evenly into a day. Attributes that aren't numeric send the last value of the bucket.
   * Cannot be combined with {@link #delta} or {@link #valueChange}, as the individual values they
   * send are newer than the start of the bucket.
   */
  protected Aggregation aggregation;

  /**
   * A delta change required only applicable when {@link Attribute#getTypeClass()} is assignable
   * from {@link Number}
   */
  protected Double delta;

  /** Send whenever the value changes in accordance with {@link Object#equals} */
  protected Boolean valueChange;

  /**
   * Do not send any updates for matching attributes, except the result of a write made by the
   * central instance
   */
  protected Boolean skipAlways;

  @JsonIgnore
  @SuppressWarnings("OptionalUsedAsFieldOrParameterType")
  protected Optional<Long> durationParsedMillis;

  public AssetQuery getMatcher() {
    return matcher;
  }

  public GatewayAttributeFilter setMatcher(AssetQuery matcher) {
    this.matcher = matcher;
    return this;
  }

  public String getDuration() {
    return duration;
  }

  public Optional<Long> getDurationParsed() {
    if (durationParsedMillis == null) {
      durationParsedMillis = Optional.empty();
      try {
        durationParsedMillis = Optional.of(TimeUtil.parseTimeDuration(duration));
      } catch (RuntimeException e) {
        durationParsedMillis = Optional.empty();
      }
    }
    return durationParsedMillis;
  }

  public GatewayAttributeFilter setDuration(String duration) {
    this.duration = duration;
    return this;
  }

  public Aggregation getAggregation() {
    return aggregation;
  }

  public GatewayAttributeFilter setAggregation(Aggregation aggregation) {
    this.aggregation = aggregation;
    return this;
  }

  /** The bucket size in milliseconds, or empty when aggregation is not configured or not valid */
  @JsonIgnore
  public Optional<Long> getAggregationInterval() {
    if (aggregation == null || delta != null || Boolean.TRUE.equals(valueChange)) {
      return Optional.empty();
    }
    return getDurationParsed().filter(millis -> millis > 0 && DAY_MILLIS % millis == 0);
  }

  public Double getDelta() {
    return delta;
  }

  public GatewayAttributeFilter setDelta(Double delta) {
    this.delta = delta;
    return this;
  }

  public Boolean getValueChange() {
    return valueChange;
  }

  public GatewayAttributeFilter setValueChange(Boolean valueChange) {
    this.valueChange = valueChange;
    return this;
  }

  public Boolean getSkipAlways() {
    return skipAlways;
  }

  public GatewayAttributeFilter setSkipAlways(Boolean skipAlways) {
    this.skipAlways = skipAlways;
    return this;
  }

  public boolean isAllow() {
    return (skipAlways == null || !skipAlways)
        && (valueChange == null || !valueChange)
        && delta == null
        && TextUtil.isNullOrEmpty(duration);
  }

  @Override
  public String toString() {
    return getClass().getSimpleName()
        + "{"
        + "matcher="
        + matcher
        + ", duration='"
        + duration
        + '\''
        + ", aggregation="
        + aggregation
        + ", delta="
        + delta
        + ", valueChange="
        + valueChange
        + ", skipAlways="
        + skipAlways
        + '}';
  }
}
