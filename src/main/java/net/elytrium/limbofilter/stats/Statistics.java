/*
 * Copyright (C) 2021 - 2025 Elytrium
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package net.elytrium.limbofilter.stats;

import com.velocitypowered.api.scheduler.ScheduledTask;
import com.velocitypowered.api.scheduler.Scheduler;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import net.elytrium.limbofilter.LimboFilter;
import net.elytrium.limbofilter.Settings;

public class Statistics {

  private static final int MAX_TRACKED_PING_IPS = 65_536;

  private final LongAdder blockedConnections = new LongAdder();
  private final LongAdder connections = new LongAdder();
  private final LongAdder pings = new LongAdder();
  private final AtomicLong interpolatedCpsBefore = new AtomicLong();
  private final AtomicLong interpolatedPpsBefore = new AtomicLong();
  private final List<ScheduledTask> scheduledTaskList = new ArrayList<>(4);
  private final Map<InetAddress, Integer> pingMap = new ConcurrentHashMap<>();

  public void addBlockedConnection() {
    this.blockedConnections.increment();
  }

  public void addConnection() {
    long unit = Math.max(1, Settings.IMP.MAIN.UNIT_OF_TIME_CPS);
    this.connections.add(unit * 2L);
  }

  public void addPing() {
    long unit = Math.max(1, Settings.IMP.MAIN.UNIT_OF_TIME_PPS);
    this.pings.add(unit * 2L);
  }

  public long getBlockedConnections() {
    return this.blockedConnections.sum();
  }

  public long getConnections() {
    long unit = Math.max(1, Settings.IMP.MAIN.UNIT_OF_TIME_CPS);
    return Math.max(0L, this.connections.sum() / (unit * 2L));
  }

  public long getPings() {
    long unit = Math.max(1, Settings.IMP.MAIN.UNIT_OF_TIME_PPS);
    return Math.max(0L, this.pings.sum() / (unit * 2L));
  }

  public long getTotalConnection() {
    return this.getPings() + this.getConnections();
  }

  public void restartUpdateTasks(LimboFilter plugin, Scheduler scheduler) {
    synchronized (this.scheduledTaskList) {
      this.scheduledTaskList.forEach(ScheduledTask::cancel);
      this.scheduledTaskList.clear();

      this.startUpdatingCounter(plugin, scheduler, Math.max(1, Settings.IMP.MAIN.UNIT_OF_TIME_CPS), this.connections, this.interpolatedCpsBefore);
      this.startUpdatingCounter(plugin, scheduler, Math.max(1, Settings.IMP.MAIN.UNIT_OF_TIME_PPS), this.pings, this.interpolatedPpsBefore);
    }
  }

  private void startUpdatingCounter(LimboFilter plugin, Scheduler scheduler, long unitSeconds, LongAdder counter, AtomicLong stepDelta) {
    long windowMillis = unitSeconds * 1000L;
    long divisor = unitSeconds * 2L;
    long tickDelay = Math.max(50L, windowMillis / divisor);

    this.scheduledTaskList.add(scheduler
        .buildTask(plugin, () -> stepDelta.set(Math.max(0L, counter.sum() / divisor)))
        .delay(windowMillis, TimeUnit.MILLISECONDS)
        .repeat(windowMillis, TimeUnit.MILLISECONDS)
        .schedule());

    this.scheduledTaskList.add(scheduler
        .buildTask(plugin, () -> {
          long decay = stepDelta.get();
          if (decay > 0L && counter.sum() >= decay) {
            counter.add(-decay);
          }
        })
        .delay(tickDelay, TimeUnit.MILLISECONDS)
        .repeat(tickDelay, TimeUnit.MILLISECONDS)
        .schedule());
  }

  public void updatePing(InetAddress address, int currentPing) {
    if (address == null) {
      return;
    }
    if (this.pingMap.size() >= MAX_TRACKED_PING_IPS && !this.pingMap.containsKey(address)) {
      return;
    }
    this.pingMap.merge(address, currentPing, (previousPing, newPing) -> (previousPing * 3 + newPing) >>> 2);
  }

  public int getPing(InetAddress address) {
    if (address == null) {
      return -1;
    }
    return this.pingMap.getOrDefault(address, -1);
  }

  public void removeAddress(InetAddress address) {
    if (address != null) {
      this.pingMap.remove(address);
    }
  }
}
