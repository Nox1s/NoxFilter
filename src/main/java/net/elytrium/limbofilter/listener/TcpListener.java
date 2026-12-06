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

package net.elytrium.limbofilter.listener;

import com.velocitypowered.proxy.config.VelocityConfiguration;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import net.elytrium.limbofilter.LimboFilter;
import net.elytrium.limbofilter.Settings;
import net.elytrium.pcap.Pcap;
import net.elytrium.pcap.PcapException;
import net.elytrium.pcap.data.PcapAddress;
import net.elytrium.pcap.data.PcapDevice;
import net.elytrium.pcap.data.PcapError;
import net.elytrium.pcap.handle.BpfProgram;
import net.elytrium.pcap.handle.PcapHandle;
import net.elytrium.pcap.layer.IP;
import net.elytrium.pcap.layer.Layer;
import net.elytrium.pcap.layer.Packet;
import net.elytrium.pcap.layer.TCP;
import net.elytrium.pcap.layer.data.LinkType;
import net.elytrium.pcap.layer.exception.LayerDecodeException;
import org.checkerframework.checker.nullness.qual.MonotonicNonNull;

public class TcpListener {

  private static final int MAX_AWAITING_IPS = 65_536;
  private static final AtomicBoolean PCAP_INITIALIZED = new AtomicBoolean(false);

  private final LimboFilter plugin;
  private final Map<InetAddress, TcpAwaitingPacket> tempPingTimestamp = new ConcurrentHashMap<>();
  @MonotonicNonNull
  private volatile PcapHandle handle;

  public TcpListener(LimboFilter plugin) {
    this.plugin = plugin;
  }

  private static synchronized void ensurePcapInitialized() throws PcapException {
    if (!PCAP_INITIALIZED.get()) {
      Pcap.init();
      PCAP_INITIALIZED.set(true);
    }
  }

  public void start() throws PcapException {
    ensurePcapInitialized();

    PcapHandle liveHandle = Pcap.openLive(
        Settings.IMP.MAIN.TCP_LISTENER.INTERFACE_NAME,
        Settings.IMP.MAIN.TCP_LISTENER.SNAPLEN,
        1,
        Settings.IMP.MAIN.TCP_LISTENER.TIMEOUT
    );
    this.handle = liveHandle;

    int port = ((VelocityConfiguration) this.plugin.getServer().getConfiguration()).getBind().getPort();
    BpfProgram filter = liveHandle.compile("tcp and (dst port " + port + " or src port " + port + ")", 1);
    liveHandle.setFilter(filter);
    filter.free();

    Set<InetAddress> localAddresses = Pcap.findAllDevs().stream()
        .map(PcapDevice::getAddresses)
        .flatMap(Collection::stream)
        .map(PcapAddress::getAddress)
        .filter(Objects::nonNull)
        .map(InetSocketAddress::getAddress)
        .collect(Collectors.toSet());

    LinkType datalink = liveHandle.datalink();
    Thread captureThread = new Thread(() -> {
      Thread.currentThread().setContextClassLoader(LimboFilter.class.getClassLoader());
      long listenDelay = Settings.IMP.MAIN.TCP_LISTENER.LISTEN_DELAY;
      Packet reusablePacket = new Packet();

      try {
        liveHandle.loop(-1, (packetHeader, rawPacket) -> {
          try {
            reusablePacket.getLayers().clear();
            reusablePacket.decode(rawPacket, datalink);
            List<Layer> layers = reusablePacket.getLayers();
            if (layers.size() < 3 || !(layers.get(1) instanceof IP ipPacket) || !(layers.get(2) instanceof TCP tcpPacket)) {
              return;
            }

            if (localAddresses.contains(ipPacket.getSrcAddress()) && tcpPacket.isPsh() && tcpPacket.isAck()) {
              TcpAwaitingPacket previousPacket = this.tempPingTimestamp.get(ipPacket.getDstAddress());
              if (previousPacket != null) {
                long currentTime = System.currentTimeMillis();
                if (previousPacket.time + listenDelay <= currentTime) {
                  previousPacket.seq = tcpPacket.getAckSn();
                  previousPacket.time = currentTime;
                }
              }
            }

            if (localAddresses.contains(ipPacket.getDstAddress()) && tcpPacket.isAck()) {
              TcpAwaitingPacket awaitingPacket = this.tempPingTimestamp.get(ipPacket.getSrcAddress());
              if (awaitingPacket != null && awaitingPacket.seq == tcpPacket.getSequence()) {
                int pingDiff = (int) (System.currentTimeMillis() - awaitingPacket.time);
                if (pingDiff > 2) {
                  this.plugin.getStatistics().updatePing(ipPacket.getSrcAddress(), pingDiff);
                }
              }
            }
          } catch (LayerDecodeException ignored) {
            // Ignore malformed L2/L3/L4 frames during flood.
          }
        });
      } catch (PcapException e) {
        if (e.getError() != PcapError.ERROR_BREAK) {
          LimboFilter.getLogger().warn("TCP listener stopped unexpectedly", e);
        }
      }
    }, "NoxFilter-TcpCapture");
    captureThread.setDaemon(true);
    captureThread.start();
  }

  public void registerAddress(InetAddress address) {
    if (address != null && this.tempPingTimestamp.size() < MAX_AWAITING_IPS) {
      this.tempPingTimestamp.put(address, new TcpAwaitingPacket(Integer.MIN_VALUE, 0L));
    }
  }

  public void removeAddress(InetAddress address) {
    if (address != null) {
      this.tempPingTimestamp.remove(address);
    }
  }

  public void stop() {
    this.tempPingTimestamp.clear();
    PcapHandle currentHandle = this.handle;
    if (currentHandle != null) {
      currentHandle.breakLoop();
      currentHandle.close();
    }
  }

  private static final class TcpAwaitingPacket {

    private volatile int seq;
    private volatile long time;

    private TcpAwaitingPacket(int seq, long time) {
      this.seq = seq;
      this.time = time;
    }
  }
}
