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
package org.openremote.manager.gateway

import org.openremote.agent.protocol.http.HTTPAgentLink
import org.openremote.agent.protocol.websocket.WebsocketIOClient
import org.openremote.container.timer.TimerService
import org.openremote.manager.agent.AgentService
import org.openremote.manager.asset.AssetProcessingService
import org.openremote.model.asset.impl.ThingAsset
import org.openremote.model.attribute.Attribute
import org.openremote.model.attribute.AttributeEvent
import org.openremote.model.attribute.MetaItem
import org.openremote.model.event.shared.SharedEvent
import org.openremote.model.gateway.GatewayAssetSyncRule
import org.openremote.model.gateway.GatewayAttributeFilter
import org.openremote.model.gateway.GatewayAttributeFilter.Aggregation
import org.openremote.model.gateway.GatewayConnection
import org.openremote.model.util.ValueUtil
import org.openremote.model.value.ValueDescriptor
import spock.lang.Specification

import java.time.Instant
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

import static org.openremote.model.gateway.GatewayAttributeFilter.Aggregation.*
import static org.openremote.model.value.MetaItemType.AGENT_LINK
import static org.openremote.model.value.ValueType.*

class GatewayAggregationTest extends Specification {

  private static final String ASSET_ID = "Ab23456789ABCDEFGHIJKL"
  private static final long START = Instant.parse("2026-01-01T10:00:00Z").toEpochMilli()
  private static final long MINUTE = 60000

  private TimeZone originalTimeZone
  private long now = START
  private List<Map> scheduled = []
  private ScheduledExecutorService scheduler = Stub(ScheduledExecutorService) {
    schedule(_ as Runnable, _ as Long, _ as TimeUnit) >> { Runnable task, long delay, TimeUnit unit ->
      def entry = [task: task, delay: delay, cancelled: false]
      scheduled << entry
      Stub(ScheduledFuture) {
        cancel(_) >> { entry.cancelled = true }
      }
    }
  }

  def setupSpec() {
    ValueUtil.initialise(null)
  }

  def setup() {
    originalTimeZone = TimeZone.default
    TimeZone.default = TimeZone.getTimeZone("UTC")
  }

  def cleanup() {
    TimeZone.default = originalTimeZone
  }

  def "values in a bucket are sent as one #aggregation when the bucket ends"() {
    given:
    def connector = connector(aggregate(aggregation))

    when:
    [[5000, 1], [20000, 6], [59999, 2]].each { offset, value ->
      assert receive(connector, type, value, START + offset) == null
    }

    then:
    connector.sent.isEmpty()
    scheduled*.delay == [55000]

    when:
    scheduled[0].task.run()

    then:
    connector.sent*.timestamp == [START]
    connector.sent[0].ref.name == "level"
    connector.sent[0].value.get() == expected
    connector.sent[0].value.get().class == expected.class

    where:
    aggregation | type    | expected
    AVG         | NUMBER  | 3.0d
    MIN         | NUMBER  | 1.0d
    MAX         | NUMBER  | 6.0d
    AVG         | INTEGER | 3
    MIN         | INTEGER | 1
    MAX         | INTEGER | 6
  }

  def "the average of an integer attribute is rounded"() {
    given:
    def connector = connector(aggregate(AVG))

    when:
    [2, 3, 3].eachWithIndex { value, i -> receive(connector, INTEGER, value, START + i) }
    scheduled[0].task.run()

    then:
    connector.sent*.value*.get() == [3]
  }

  def "a value for the next bucket sends the previous one, once"() {
    given:
    def connector = connector(aggregate(MAX))

    when:
    receive(connector, NUMBER, 4, START + 10)
    receive(connector, NUMBER, 9, START + MINUTE)

    then:
    connector.sent.collect { [it.timestamp, it.value.get()] } == [[START, 4d]]
    scheduled*.cancelled == [true, false]

    when: "the flush of the first bucket was already running"
    scheduled[0].task.run()

    then:
    connector.sent.size() == 1

    when:
    scheduled[1].task.run()

    then:
    connector.sent.collect { [it.timestamp, it.value.get()] } == [[START, 4d], [START + MINUTE, 9d]]
  }

  def "a late value does not replace the aggregate already sent for its bucket"() {
    given:
    def connector = connector(aggregate(MAX))

    when:
    receive(connector, NUMBER, 4, START + 10)
    scheduled[0].task.run()
    receive(connector, NUMBER, 1, START + 20)

    then:
    scheduled.size() == 1
    connector.sent*.value*.get() == [4d]
  }

  def "a non-numeric attribute sends its last value"() {
    given:
    def connector = connector(aggregate(AVG))

    when:
    receive(connector, TEXT, "a", START + 1)
    receive(connector, TEXT, "c", START + 3)
    receive(connector, TEXT, "b", START + 2)
    scheduled[0].task.run()

    then:
    connector.sent.collect { [it.timestamp, it.value.get()] } == [[START, "c"]]
  }

  def "null values are left out of the aggregate"() {
    given:
    def connector = connector(aggregate(AVG))

    when:
    values.eachWithIndex { value, i -> receive(connector, NUMBER, value, START + i) }
    scheduled[0].task.run()

    then:
    connector.sent*.value*.orElse(null) == [expected]

    where:
    values       | expected
    [2, null, 4] | 3d
    [null]       | null
  }

  def "an attribute republished by an asset change is not counted again"() {
    given:
    def connector = connector(aggregate(AVG))

    when:
    receive(connector, NUMBER, 8, START - MINUTE, START - MINUTE)

    then:
    scheduled.isEmpty()

    when:
    receive(connector, NUMBER, 1, START)
    receive(connector, NUMBER, 5, START + 1)
    receive(connector, NUMBER, 5, START + 1, START + 1)
    scheduled[0].task.run()

    then:
    connector.sent*.value*.get() == [3d]
  }

  def "a write result is sent immediately and included in the aggregate"() {
    given:
    def connector = connector(aggregate(MAX))
    receive(connector, INTEGER, 1, now)

    when:
    connector.onCentralManagerMessage(TestConnector.messageToString(
            SharedEvent.MESSAGE_PREFIX, new AttributeEvent(ASSET_ID, "level", 5)))
    def result = receive(connector, INTEGER, 5, now + 1)

    then:
    result.value.get() == 5
    result.timestamp == now + 1

    when:
    scheduled[0].task.run()

    then:
    connector.sent.collect { [it.timestamp, it.value.get()] } == [[START, 5]]
  }

  def "deleting the attribute or closing the connection drops the open bucket"() {
    given:
    def connector = connector(aggregate(MAX))
    receive(connector, NUMBER, 1, START)

    when:
    action(connector)
    scheduled[0].task.run()

    then:
    scheduled[0].cancelled
    connector.sent.isEmpty()

    where:
    action << [
      { it.close() },
      { it.filter.apply(event(NUMBER, null, START + 1, 0).setDeleted(true)) }
    ]
  }

  def "sync rules and skipAlways keep values out of the aggregate"() {
    given:
    def connector = connector(filter, syncRules)

    expect:
    receive(connector, NUMBER, 1, START) == null
    scheduled.isEmpty()

    where:
    filter                              | syncRules
    aggregate(AVG).setSkipAlways(true)  | null
    aggregate(AVG)                      | ["*": new GatewayAssetSyncRule(excludeAttributes: ["level"])]
  }

  def "the filter behaves as before when aggregation is absent or invalid"() {
    given:
    def connector = connector(filter)

    expect:
    receive(connector, NUMBER, 1, START) != null
    receive(connector, NUMBER, 2, START + 1) == null
    scheduled.isEmpty()

    where:
    filter << [
      new GatewayAttributeFilter().setDuration("PT1M"),
      aggregate(AVG).setDuration("PT1M42S")
    ]
  }

  def "buckets align to local time like time_bucket"() {
    given:
    TimeZone.default = TimeZone.getTimeZone(zone)

    expect:
    GatewayAttributeAggregator.getBucketStart(Instant.parse(time).toEpochMilli(), interval * MINUTE) ==
            Instant.parse(expected).toEpochMilli()

    where:
    zone               | time                   | interval | expected
    "UTC"              | "2026-01-01T10:14:59Z" | 15       | "2026-01-01T10:00:00Z"
    "Europe/Amsterdam" | "2026-01-01T10:14:59Z" | 1440     | "2025-12-31T23:00:00Z"
    "Europe/Amsterdam" | "2026-07-01T10:14:59Z" | 1440     | "2026-06-30T22:00:00Z"
    "Asia/Kolkata"     | "2026-01-01T10:14:59Z" | 60       | "2026-01-01T09:30:00Z"
  }

  private static GatewayAttributeFilter aggregate(Aggregation aggregation) {
    new GatewayAttributeFilter().setDuration("PT1M").setAggregation(aggregation)
  }

  private TestConnector connector(GatewayAttributeFilter filter, Map<String, GatewayAssetSyncRule> syncRules = null) {
    def timerService = Stub(TimerService) {
      getCurrentTimeMillis() >> { now }
    }
    def connection = new GatewayConnection("edge", "localhost", null, "central", "client", "secret", false,
            [filter], syncRules, false)
    TestConnector.scheduler = scheduler
    new TestConnector(connection, timerService, Stub(AssetProcessingService))
  }

  private static AttributeEvent receive(TestConnector connector, ValueDescriptor<?> type, Object value, long timestamp, long oldTimestamp = 0) {
    connector.filter.apply(event(type, value, timestamp, oldTimestamp))
  }

  private static AttributeEvent event(ValueDescriptor<?> type, Object value, long timestamp, long oldTimestamp) {
    def attribute = new Attribute<>("level", type).addOrReplaceMeta(new MetaItem<>(AGENT_LINK, new HTTPAgentLink(ASSET_ID)))
    def asset = new ThingAsset("Device").setId(ASSET_ID).setRealm("edge")
    new AttributeEvent(asset, attribute, AgentService.simpleName,
            ValueUtil.getValueCoerced(value, type.type).orElse(null), timestamp, null, oldTimestamp)
  }

  private static class TestConnector extends GatewayClientConnector {
    // Static because the superclass constructor needs it
    static ScheduledExecutorService scheduler
    final List<AttributeEvent> sent = []
    final filter = getOutboundAttributeEventFilter()

    TestConnector(GatewayConnection connection, TimerService timerService, AssetProcessingService assetProcessingService) {
      super(connection, null, null, timerService, null, assetProcessingService)
    }

    @Override
    protected ScheduledExecutorService getScheduledExecutor() {
      scheduler
    }

    @Override
    protected WebsocketIOClient<String> createClient() {
      null
    }

    @Override
    protected void sendCentralManagerMessage(SharedEvent event) {
      sent << event
    }
  }
}
