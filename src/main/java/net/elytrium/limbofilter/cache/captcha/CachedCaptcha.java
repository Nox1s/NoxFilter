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

package net.elytrium.limbofilter.cache.captcha;

import com.velocitypowered.api.network.ProtocolVersion;
import com.velocitypowered.proxy.protocol.MinecraftPacket;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.BiFunction;
import java.util.function.Function;
import net.elytrium.limboapi.api.LimboFactory;
import net.elytrium.limboapi.api.protocol.PreparedPacket;
import net.elytrium.limboapi.api.protocol.packets.data.MapPalette;
import net.elytrium.limbofilter.LimboFilter;
import net.elytrium.limbofilter.Settings;
import net.elytrium.limbofilter.captcha.CaptchaHolder;

public class CachedCaptcha {

  private final LimboFilter plugin;
  private final AtomicReferenceArray<CaptchaHolder> slots;
  private final AtomicInteger populatedCount = new AtomicInteger(0);
  private volatile boolean disposed;

  public CachedCaptcha(LimboFilter plugin, int capacity) {
    this.plugin = plugin;
    this.slots = new AtomicReferenceArray<>(Math.max(1, capacity));
  }

  public CaptchaHolder buildHolder(
      String answer,
      MinecraftPacket[] mapDataPackets17,
      int tileCount,
      BiFunction<Integer, MapPalette.MapVersion, MinecraftPacket> scratchTileBuilder,
      Function<MapPalette.MapVersion, MinecraftPacket[]> heapTilesBuilder
  ) {
    if (this.disposed) {
      return null;
    }

    LimboFactory limboFactory = this.plugin.getLimboFactory();
    ProtocolVersion prepareMinVersion = limboFactory.getPrepareMinVersion();
    ProtocolVersion prepareMaxVersion = limboFactory.getPrepareMaxVersion();

    if (Settings.IMP.MAIN.CAPTCHA_GENERATOR.PREPARE_CAPTCHA_PACKETS) {
      PreparedPacket prepared = limboFactory.createPreparedPacket();
      for (int i = 0; i < tileCount; i++) {
        final int tileIndex = i;
        prepared.prepare(version -> {
          MapPalette.MapVersion mapVersion = MapPalette.MapVersion.fromProtocolVersion(version);
          if (mapVersion == null) {
            mapVersion = MapPalette.MapVersion.MAXIMUM_VERSION;
          }
          return scratchTileBuilder.apply(tileIndex, mapVersion);
        }, ProtocolVersion.MINECRAFT_1_8);
      }
      if (mapDataPackets17.length > 0) {
        prepared.prepare(mapDataPackets17, ProtocolVersion.MINECRAFT_1_7_2, ProtocolVersion.MINECRAFT_1_7_6);
      }
      return new CaptchaHolder(answer, prepared.build());
    }

    MapPalette.MapVersion[] allVersions = MapPalette.MapVersion.values();
    MinecraftPacket[][] palettePackets = new MinecraftPacket[allVersions.length][];
    for (MapPalette.MapVersion mapVersion : allVersions) {
      if (mapVersion == MapPalette.MapVersion.MINIMUM_VERSION) {
        continue;
      }
      for (ProtocolVersion protocolVersion : mapVersion.getVersions()) {
        if (prepareMinVersion.compareTo(protocolVersion) <= 0 && prepareMaxVersion.compareTo(protocolVersion) >= 0) {
          palettePackets[mapVersion.ordinal()] = heapTilesBuilder.apply(mapVersion);
          break;
        }
      }
    }
    return new CaptchaHolder(answer, mapDataPackets17, palettePackets);
  }

  public CaptchaHolder putSlot(int index, CaptchaHolder newHolder) {
    if (newHolder == null) {
      return null;
    }
    if (this.disposed) {
      newHolder.release();
      return null;
    }

    CaptchaHolder previous = this.slots.getAndSet(index, newHolder);
    if (this.disposed) {
      CaptchaHolder current = this.slots.getAndSet(index, null);
      if (current != null) {
        current.release();
      }
      if (previous != null && previous != current) {
        previous.release();
      }
      return null;
    }

    int targetReady = index + 1;
    int currentReady = this.populatedCount.get();
    while (targetReady > currentReady && !this.populatedCount.compareAndSet(currentReady, targetReady)) {
      currentReady = this.populatedCount.get();
    }
    return previous;
  }

  public CaptchaHolder getNextCaptcha() {
    if (this.disposed) {
      return null;
    }
    int ready = Math.min(this.populatedCount.get(), this.slots.length());
    if (ready <= 0) {
      return null;
    }
    int startIdx = ThreadLocalRandom.current().nextInt(ready);
    CaptchaHolder holder = this.slots.get(startIdx);
    if (holder != null) {
      return holder;
    }
    for (int i = 0; i < ready; i++) {
      CaptchaHolder candidate = this.slots.get((startIdx + i) % ready);
      if (candidate != null) {
        return candidate;
      }
    }
    return null;
  }

  public int capacity() {
    return this.slots.length();
  }

  public boolean isDisposed() {
    return this.disposed;
  }

  public void dispose() {
    this.disposed = true;
    this.populatedCount.set(0);
    int length = this.slots.length();
    for (int i = 0; i < length; i++) {
      CaptchaHolder holder = this.slots.getAndSet(i, null);
      if (holder != null) {
        holder.release();
      }
    }
  }
}
