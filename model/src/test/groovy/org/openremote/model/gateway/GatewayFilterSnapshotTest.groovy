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
package org.openremote.model.gateway

import org.openremote.model.query.AssetQuery
import org.openremote.model.util.ValueUtil
import spock.lang.Specification

class GatewayFilterSnapshotTest extends Specification {
  def "a filter keeps its JSON after it caches its duration"() {
    given:
    def filter = new GatewayAttributeFilter().setMatcher(new AssetQuery().names("Microphone 2")).setDuration("PT1M")
    def snapshot = ValueUtil.JSON.writeValueAsString(filter)

    when:
    filter.getDurationParsed()

    then: "the cached duration is neither returned nor stored"
    ValueUtil.JSON.writeValueAsString(filter) == snapshot
  }

  def "aggregation is stored in JSON but its derived interval is not"() {
    given:
    def filter = new GatewayAttributeFilter().setDuration("PT15M").setAggregation(GatewayAttributeFilter.Aggregation.AVG)

    when:
    def json = ValueUtil.JSON.writeValueAsString(filter)

    then:
    ValueUtil.JSON.readValue(json, Map) == [duration: "PT15M", aggregation: "AVG"]
    ValueUtil.JSON.readValue(json, GatewayAttributeFilter).aggregationInterval.get() == 900000
  }

  def "aggregation is only valid with a duration that divides evenly into a day and no other option"() {
    expect:
    filter.setAggregation(GatewayAttributeFilter.Aggregation.MAX).aggregationInterval.isPresent() == valid

    where:
    filter                                                          | valid
    new GatewayAttributeFilter().setDuration("PT1M")                | true
    new GatewayAttributeFilter().setDuration("P1D")                 | true
    new GatewayAttributeFilter()                                    | false
    new GatewayAttributeFilter().setDuration("PT1M42S")             | false
    new GatewayAttributeFilter().setDuration("P2D")                 | false
    new GatewayAttributeFilter().setDuration("PT0S")                | false
    new GatewayAttributeFilter().setDuration("-PT1M")               | false
    new GatewayAttributeFilter().setDuration("PT1M").setDelta(1d)   | false
    new GatewayAttributeFilter().setDuration("PT1M").setValueChange(true) | false
  }
}
