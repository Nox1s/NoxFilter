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

package net.elytrium.limbofilter.captcha;

import com.velocitypowered.api.network.ProtocolVersion;
import com.velocitypowered.proxy.protocol.MinecraftPacket;
import net.elytrium.limboapi.api.player.LimboPlayer;
import net.elytrium.limboapi.api.protocol.PreparedPacket;
import net.elytrium.limboapi.api.protocol.packets.data.MapPalette;

public final class CaptchaHolder {

  private final String answer;
  private final PreparedPacket preparedPacket;
  private final MinecraftPacket[] mapDataPackets17;
  private final MinecraftPacket[][] palettePackets;

  public CaptchaHolder(String answer, PreparedPacket preparedPacket) {
    this.answer = answer;
    this.preparedPacket = preparedPacket;
    this.mapDataPackets17 = null;
    this.palettePackets = null;
  }

  public CaptchaHolder(String answer, MinecraftPacket[] mapDataPackets17, MinecraftPacket[][] palettePackets) {
    this.answer = answer;
    this.preparedPacket = null;
    this.mapDataPackets17 = mapDataPackets17;
    this.palettePackets = palettePackets;
  }

  public void writePackets(LimboPlayer player, ProtocolVersion version) {
    if (this.preparedPacket != null) {
      player.writePacket(this.preparedPacket);
      return;
    }

    if (version.lessThan(ProtocolVersion.MINECRAFT_1_8)) {
      if (this.mapDataPackets17 != null) {
        for (MinecraftPacket packet : this.mapDataPackets17) {
          player.writePacket(packet);
        }
      }
      return;
    }

    if (this.palettePackets != null) {
      MapPalette.MapVersion mapVersion = MapPalette.MapVersion.fromProtocolVersion(version);
      if (mapVersion != null) {
        MinecraftPacket[] packets = this.palettePackets[mapVersion.ordinal()];
        if (packets != null) {
          for (MinecraftPacket packet : packets) {
            player.writePacket(packet);
          }
        }
      }
    }
  }

  public String getAnswer() {
    return this.answer;
  }

  public void release() {
    if (this.preparedPacket != null) {
      this.preparedPacket.release();
    }
  }
}
