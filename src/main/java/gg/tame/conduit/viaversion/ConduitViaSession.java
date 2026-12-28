// SPDX-License-Identifier: GPL-3.0-or-later
package gg.tame.conduit.viaversion;

import com.viaversion.viaversion.api.connection.UserConnection;
import com.viaversion.viaversion.api.protocol.packet.State;
import com.viaversion.viaversion.api.protocol.version.ProtocolVersion;
import com.viaversion.viaversion.connection.UserConnectionImpl;
import com.viaversion.viaversion.exception.CancelDecoderException;
import com.viaversion.viaversion.exception.CancelEncoderException;
import com.viaversion.viaversion.protocol.ProtocolPipelineImpl;
import gg.tame.conduit.protocol.ConnectionState;
import gg.tame.conduit.protocol.Handshake;
import gg.tame.conduit.protocol.translate.TranslationException;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.CodecException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * One Via {@link UserConnection} bound to a Conduit player translation context.
 *
 * <p>Conduit I/O remains stream-based. This session uses an {@link EmbeddedChannel} only so Via's
 * public {@code sendRawPacket*} paths have named encoder/decoder handlers to target when a
 * transform emits extra packets.
 */
public final class ConduitViaSession implements AutoCloseable {
  /**
   * Handler names Via looks the pipeline up by. They must agree with what
   * {@link ConduitViaInjector} reports, which is how Via finds the two ends of this session.
   */
  static final String HEAD_HANDLER = "conduit-head";
  static final String DECODER_HANDLER = ConduitViaInjector.DECODER_NAME;
  static final String ENCODER_HANDLER = ConduitViaInjector.ENCODER_NAME;

  private final EmbeddedChannel channel;
  private final UserConnection connection;
  private final ConcurrentLinkedQueue<byte[]> extrasToClient = new ConcurrentLinkedQueue<>();
  /**
   * Clientbound packets Via wrote while a clientbound packet was being transformed. In a real
   * pipeline those reach the wire before the packet being handled; held with the other extras they
   * were written after it, and a 1.21.8 client was handed eleven registries after Finish
   * Configuration and refused them all.
   */
  private final ConcurrentLinkedQueue<byte[]> aheadOfResult = new ConcurrentLinkedQueue<>();
  private volatile boolean transformingClientbound;
  private final ConcurrentLinkedQueue<byte[]> extrasToBackend = new ConcurrentLinkedQueue<>();
  /**
   * The same for the other direction: what Via sent the backend while a serverbound packet was being
   * transformed. A 26.4 backend is owed a list of the client's mods, which Via sends for an older
   * client on its Finish Configuration; written after that packet, it reached the backend in Play.
   */
  private final ConcurrentLinkedQueue<byte[]> aheadOfServerbound = new ConcurrentLinkedQueue<>();
  private volatile boolean transformingServerbound;
  private final int clientProtocol;
  private volatile int backendProtocol;

  private ConduitViaSession(EmbeddedChannel channel, UserConnection connection, int clientProtocol, int backendProtocol) {
    this.channel = channel;
    this.connection = connection;
    this.clientProtocol = clientProtocol;
    this.backendProtocol = backendProtocol;
  }

  public static ConduitViaSession open(int clientProtocol, int backendProtocol, String host, int port)
      throws TranslationException {
    if (!ConduitViaBootstrap.available()) {
      throw new TranslationException("ViaVersion is not available");
    }
    ProtocolVersion client = ProtocolVersion.getProtocol(clientProtocol);
    ProtocolVersion backend = ProtocolVersion.getProtocol(backendProtocol);
    if (client == null || backend == null || !client.isKnown() || !backend.isKnown()) {
      throw new TranslationException("ViaVersion does not know protocol pair "
          + clientProtocol + " → " + backendProtocol);
    }

    EmbeddedChannel channel = new EmbeddedChannel();
    // Via addresses the serverbound side by asking its injector for the decoder's handler name and
    // then firing a read at whatever sits *before* it. A pipeline whose first entry is the decoder
    // has nothing before it, and the lookup fails, so this anchor exists purely to be that
    // predecessor. It carries no behaviour of its own.
    channel.pipeline().addLast(HEAD_HANDLER, new ChannelInboundHandlerAdapter());
    channel.pipeline().addLast(DECODER_HANDLER, new ChannelInboundHandlerAdapter() {
      @Override
      public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (msg instanceof ByteBuf buf) {
          try {
            Object holder = ctx.channel().attr(ConduitViaSessionHolder.KEY).get();
            if (holder instanceof ConduitViaSession via) {
              // Extra serverbound packets arrive carrying Via's passthrough marker, which says
              // "already in the backend's dialect, do not translate again". Handing the buffer
              // back to Via is what consumes that marker and leaves the packet body behind;
              // stripping it here by hand would both duplicate Via's framing and leak the
              // one-shot token it just issued.
              via.connection.transformServerbound(buf, CancelDecoderException::generate);
              if (buf.isReadable()) {
                byte[] copy = new byte[buf.readableBytes()];
                buf.getBytes(buf.readerIndex(), copy);
                (via.transformingServerbound ? via.aheadOfServerbound : via.extrasToBackend).offer(copy);
              }
            }
          } catch (Exception cancelledOrFailed) {
            // A cancelled extra is simply not forwarded.
          } finally {
            buf.release();
          }
          return;
        }
        ctx.fireChannelRead(msg);
      }
    });
    channel.pipeline().addLast(ENCODER_HANDLER, new ChannelOutboundHandlerAdapter() {
      @Override
      public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
        if (msg instanceof ByteBuf buf) {
          try {
            byte[] copy = new byte[buf.readableBytes()];
            buf.getBytes(buf.readerIndex(), copy);
            Object session = ctx.channel().attr(ConduitViaSessionHolder.KEY).get();
            if (session instanceof ConduitViaSession via) {
              (via.transformingClientbound ? via.aheadOfResult : via.extrasToClient).offer(copy);
            }
            promise.setSuccess();
          } finally {
            buf.release();
          }
          return;
        }
        ctx.write(msg, promise);
      }
    });

    // Frontend (player-facing) connection: clientSide=false.
    UserConnection connection = new UserConnectionImpl(channel, false);
    new ProtocolPipelineImpl(connection);
    connection.put(new ConduitViaBackendTarget(backend));

    ConduitViaSession session = new ConduitViaSession(channel, connection, clientProtocol, backendProtocol);
    channel.attr(ConduitViaSessionHolder.KEY).set(session);

    // Prime Via's base protocol using a synthetic login handshake. Conduit already consumed the
    // real client handshake and writes its own backend handshake separately.
    try {
      byte[] handshake = new Handshake(clientProtocol, host == null ? "conduit" : host, port <= 0 ? 25565 : port, 2).encode();
      // Growable, because Via rewrites this packet in place and the rewrite is not always the
      // same length. The protocol number is a varint, so a 1.8 client's 47 becomes a 1.20.4
      // backend's 765 and the packet gains a byte it has nowhere to put: a wrapped array's
      // capacity is its length and cannot grow, and the priming failed with a buffer overflow
      // for every pair whose two protocol numbers need a different number of varint bytes.
      ByteBuf buf = Unpooled.buffer(handshake.length + 8);
      buf.writeBytes(handshake);
      try {
        connection.getProtocolInfo().setClientState(State.HANDSHAKE);
        connection.getProtocolInfo().setServerState(State.HANDSHAKE);
        connection.transformServerbound(buf, CancelDecoderException::generate);
      } finally {
        buf.release();
      }
      connection.getProtocolInfo().setClientState(State.LOGIN);
      connection.getProtocolInfo().setServerState(State.LOGIN);
      // Discard any extras produced while priming.
      session.extrasToClient.clear();
      session.aheadOfResult.clear();
      session.extrasToBackend.clear();
      session.aheadOfServerbound.clear();
      while (channel.readOutbound() != null) {
        // drain
      }
    } catch (CodecException cancelled) {
      throw new TranslationException("ViaVersion cancelled handshake priming for "
          + clientProtocol + " → " + backendProtocol, cancelled);
    } catch (Exception failure) {
      channel.close();
      throw new TranslationException("ViaVersion failed to prime "
          + clientProtocol + " → " + backendProtocol + ": " + failure.getMessage(), failure);
    }

    if (!connection.shouldTransformPacket() && clientProtocol != backendProtocol) {
      channel.close();
      throw new TranslationException("ViaVersion has no active translation pipe for "
          + clientProtocol + " → " + backendProtocol);
    }
    return session;
  }

  /**
   * Aligns Via's view of the client-facing state with Conduit's, but only until Via has one of
   * its own.
   *
   * <p>Neither half of the state belongs to Conduit once login is over. Via moves the client
   * between LOGIN, CONFIGURATION and PLAY as it writes the packets that cause those transitions —
   * it is the thing that produced the client's Login Success — and it moves the backend the same
   * way. Conduit's own view is a single connection state owned by whichever thread last touched
   * it, and forcing it onto Via breaks both halves in turn: it collapses the split the 1.20.2
   * boundary is built around (old client in Play, modern backend still in Configuration), and it
   * loses races. A 1.13 backend answers Login Success with Join Game immediately, on the backend
   * reader thread, while the client's own Login Acknowledged is still in flight to the client
   * reader; Conduit still reads LOGIN, Via is told LOGIN, and the one Join Game of the session is
   * decoded in the wrong state and dropped. The client then waits forever for a Finish
   * Configuration that the packet it was buffered behind would have produced.
   *
   * <p>So this only primes: it seeds the client state while Via is still in the handshake it was
   * opened with, and says nothing after that.
   */
  public void syncClientState(ConnectionState state) {
    if (connection.getProtocolInfo().getClientState() != State.HANDSHAKE) {
      return;
    }
    connection.getProtocolInfo().setClientState(ConduitViaStates.toVia(state));
  }

  /**
   * Tells Via that the backend half moved on without it.
   *
   * <p>Via normally learns the backend state from the packets that cause the transition, but
   * Conduit owns the backend login: it writes Login Acknowledged itself, from the backend's own
   * protocol definition, and that packet never reaches Via. Without this, Via keeps decoding the
   * backend as if it were still in Login and mis-reads the first Configuration packet it is given.
   */
  public void setServerState(ConnectionState state) {
    connection.getProtocolInfo().setServerState(ConduitViaStates.toVia(state));
  }

  /**
   * Tells Via the client half moved on without it.
   *
   * <p>The mirror of {@link #setServerState}, and needed for the same reason: Via learns a state
   * from the packet that causes the transition, and on a server switch some of those packets do not
   * exist. A client with no Configuration phase leaves Login when it is handed a Join Game, and on a
   * switch it was handed one by the <em>previous</em> backend, through a session that has since been
   * replaced. Nothing the new session will ever see says the client is in Play, so it keeps
   * transforming the client's Play packets as if they were Login and passes them through with the
   * client's own ids -- which is how a 1.8 client's Client Information reached a 1.13 backend as
   * id 0x15, a play id that release does not have.
   *
   * <p>This is only correct where there is no Configuration phase to build. A client that has one
   * must reach Configuration through the login exchange Via watches for, because that exchange is
   * also what arms the phase; being told the state instead skips the arming and produces Play
   * packets in a Configuration phase.
   */
  public void adoptClientState(ConnectionState state) {
    connection.getProtocolInfo().setClientState(ConduitViaStates.toVia(state));
  }

  /** Handler names on this session's channel, in pipeline order. */
  public List<String> pipelineHandlerNames() {
    return new ArrayList<>(channel.pipeline().names());
  }

  /** Via's own view of the connection, as {@code client/server}. Diagnostics only. */
  public String stateDescription() {
    return connection.getProtocolInfo().getClientState() + "/" + connection.getProtocolInfo().getServerState();
  }

  public byte[] transformClientToBackend(ConnectionState state, byte[] packet) {
    syncClientState(state);
    return transform(packet, true);
  }

  public byte[] transformBackendToClient(ConnectionState state, byte[] packet) {
    syncClientState(state);
    return transform(packet, false);
  }

  private byte[] transform(byte[] packet, boolean serverbound) {
    if (packet == null) return null;
    ByteBuf buf = Unpooled.buffer(packet.length);
    try {
      buf.writeBytes(packet);
      if (serverbound) {
        // Sends Via schedules instead run in drainEmbeddedOutbound, after this, and follow the result.
        transformingServerbound = true;
        try {
          connection.transformServerbound(buf, CancelDecoderException::generate);
        } finally {
          transformingServerbound = false;
        }
      } else {
        transformingClientbound = true;
        try {
          connection.transformClientbound(buf, CancelEncoderException::generate);
        } finally {
          transformingClientbound = false;
          captureAheadOfResult();
        }
      }
      byte[] out = new byte[buf.readableBytes()];
      buf.readBytes(out);
      drainEmbeddedOutbound();
      return out;
    } catch (CodecException cancelled) {
      drainEmbeddedOutbound();
      return null;
    } catch (RuntimeException failure) {
      throw failure;
    } catch (Exception failure) {
      throw new TranslationException("ViaVersion transform failed: " + failure.getMessage(), failure);
    } finally {
      buf.release();
    }
  }

  /**
   * Moves what Via wrote to the channel during a clientbound transform ahead of that packet. Via
   * writes from the encoder's own context, which skips the capture handler and lands in the outbound
   * buffer; read before the event loop's queue runs, it is exactly what a real pipeline would already
   * have put on the wire. Scheduled sends are left for {@link #drainEmbeddedOutbound}.
   */
  private void captureAheadOfResult() {
    Object outbound;
    while ((outbound = channel.readOutbound()) != null) {
      if (outbound instanceof ByteBuf out) {
        try {
          byte[] copy = new byte[out.readableBytes()];
          out.getBytes(out.readerIndex(), copy);
          aheadOfResult.offer(copy);
        } finally {
          out.release();
        }
      }
    }
  }

  private void drainEmbeddedOutbound() {
    // Via does not always emit an extra packet inline: some paths hand it to the channel's event
    // loop instead. An EmbeddedChannel runs that queue only when asked, so without this the packet
    // sits there until some unrelated later operation happens to drain it, and Conduit forwards it
    // in a state where its id means something else entirely — a Login Acknowledged arriving after
    // the backend reached Play reads as a packet with a body and kills the connection.
    try {
      channel.runPendingTasks();
    } catch (RuntimeException ignored) {
      // A failed extra must not take the packet that produced it down with it.
    }
    Object outbound;
    while ((outbound = channel.readOutbound()) != null) {
      if (outbound instanceof ByteBuf buf) {
        try {
          byte[] copy = new byte[buf.readableBytes()];
          buf.getBytes(buf.readerIndex(), copy);
          extrasToClient.offer(copy);
        } finally {
          buf.release();
        }
      }
    }
  }

  /** Everything still queued for the client, what Via sent ahead of a result first. */
  public List<byte[]> drainToClient() {
    List<byte[]> packets = drain(aheadOfResult);
    packets.addAll(drain(extrasToClient));
    return packets;
  }

  /** Clientbound packets Via wrote while transforming the last clientbound packet; they precede it. */
  public List<byte[]> drainAheadOfResult() {
    return drain(aheadOfResult);
  }

  /** Everything still queued for the backend, what Via sent ahead of a result first. */
  public List<byte[]> drainToBackend() {
    List<byte[]> packets = drain(aheadOfServerbound);
    packets.addAll(drain(extrasToBackend));
    return packets;
  }

  /** Serverbound packets Via sent while transforming the last serverbound packet; they precede it. */
  public List<byte[]> drainAheadOfServerbound() {
    return drain(aheadOfServerbound);
  }

  private static List<byte[]> drain(ConcurrentLinkedQueue<byte[]> queue) {
    List<byte[]> packets = new ArrayList<>();
    byte[] next;
    while ((next = queue.poll()) != null) {
      packets.add(next);
    }
    return packets;
  }

  public int clientProtocol() {
    return clientProtocol;
  }

  public int backendProtocol() {
    return backendProtocol;
  }

  public UserConnection connection() {
    return connection;
  }

  /**
   * Takes this connection out of Via's player registry while it keeps translating.
   *
   * <p>A switch logs the player in to the next backend through a second session while this one
   * still carries them, and Via registers that second one under the same UUID when its login
   * completes, logging "Duplicate UUID on frontend connection" for every translated switch. Via's
   * disconnect cannot be used for that: it also queues {@code clearStoredObjects} on this channel,
   * which wiped the entity trackers of a session still relaying the old backend, and its next
   * chunk failed with a null tracker. So the entry is taken out of the registry alone.
   *
   * @return whether this connection was the registered one, so {@link #restoreRegistration} is owed
   */
  public boolean releaseRegistration() {
    java.util.UUID id = connection.getProtocolInfo().getUuid();
    if (id == null) return false;
    var connections = com.viaversion.viaversion.api.Via.getManager().getConnectionManager();
    if (connections.getServerConnection(id) != connection) return false;
    // ponytail: Via has no public unregister-without-cleanup; reads ConnectionManagerImpl's fields.
    // If they move, the duplicate-UUID warning comes back and nothing else changes.
    try {
      Class<?> impl = com.viaversion.viaversion.connection.ConnectionManagerImpl.class;
      var servers = impl.getDeclaredField("serverConnections");
      var all = impl.getDeclaredField("connections");
      servers.setAccessible(true);
      all.setAccessible(true);
      ((java.util.Map<?, ?>) servers.get(connections)).remove(id, connection);
      ((java.util.Set<?>) all.get(connections)).remove(connection);
      return true;
    } catch (ReflectiveOperationException | RuntimeException unavailable) {
      return false;
    }
  }

  /** Registers this connection with Via again after a switch that did not happen. */
  public void restoreRegistration() {
    java.util.UUID id = connection.getProtocolInfo().getUuid();
    if (id == null || !channel.isOpen()) return;
    var connections = com.viaversion.viaversion.api.Via.getManager().getConnectionManager();
    if (!connections.hasServerConnection(id)) connections.onLoginSuccess(connection);
  }

  /**
   * Rebuilds Via state for a new backend protocol after a server switch.
   * Client protocol remains unchanged.
   */
  public ConduitViaSession rebindBackend(int newBackendProtocol, String host, int port) throws TranslationException {
    close();
    return open(clientProtocol, newBackendProtocol, host, port);
  }

  @Override
  public void close() {
    try {
      connection.clearStoredObjects();
    } catch (RuntimeException ignored) {
    }
    try {
      channel.finishAndReleaseAll();
    } catch (RuntimeException ignored) {
    }
    try {
      if (channel.isOpen()) {
        channel.close();
      }
    } catch (RuntimeException ignored) {
    }
  }
}
