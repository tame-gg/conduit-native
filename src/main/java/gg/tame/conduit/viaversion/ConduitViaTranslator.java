// SPDX-License-Identifier: GPL-3.0-or-later
package gg.tame.conduit.viaversion;

import gg.tame.conduit.protocol.ConnectionState;
import gg.tame.conduit.protocol.ProtocolTranslator;
import gg.tame.conduit.protocol.translate.TranslationException;
import java.util.List;

/** {@link ProtocolTranslator} backed by the ViaVersion ecosystem. */
public final class ConduitViaTranslator implements ProtocolTranslator, AutoCloseable {
  private volatile ConduitViaSession session;

  private ConduitViaTranslator(ConduitViaSession session) {
    this.session = session;
  }

  public static ConduitViaTranslator create(int clientProtocol, int backendProtocol, String host, int port) {
    return new ConduitViaTranslator(ConduitViaSession.open(clientProtocol, backendProtocol, host, port));
  }

  public String engineName() {
    return "ViaVersion";
  }

  /** Announces a backend state transition Conduit performed itself. */
  public void backendEntered(ConnectionState state) {
    session.setServerState(state);
  }

  /** Announces a client state transition Conduit performed on the client's behalf. */
  public void adoptClientState(ConnectionState state) {
    session.adoptClientState(state);
  }

  /** Handler names on this session's channel, in pipeline order. */
  public java.util.List<String> pipelineHandlerNames() {
    return session.pipelineHandlerNames();
  }

  /** Via's own client/server state pair, for diagnostics and traces. */
  public String stateDescription() {
    return session.stateDescription();
  }

  /** See {@link ConduitViaSession#releaseRegistration}. */
  public boolean releaseRegistration() {
    return session.releaseRegistration();
  }

  /** See {@link ConduitViaSession#restoreRegistration}. */
  public void restoreRegistration() {
    session.restoreRegistration();
  }

  public void rebindBackend(int backendProtocol, String host, int port) {
    this.session = session.rebindBackend(backendProtocol, host, port);
  }

  @Override
  public byte[] clientToBackend(ConnectionState state, byte[] packet) {
    try {
      return session.transformClientToBackend(state, packet);
    } catch (TranslationException exception) {
      gg.tame.conduit.metrics.ConduitMetrics.current().translationFailed();
      throw exception;
    } catch (RuntimeException exception) {
      gg.tame.conduit.metrics.ConduitMetrics.current().translationFailed();
      throw new TranslationException("Via client→backend failed: " + exception.getMessage(), exception);
    }
  }

  @Override
  public byte[] backendToClient(ConnectionState state, byte[] packet) {
    try {
      return session.transformBackendToClient(state, packet);
    } catch (TranslationException exception) {
      gg.tame.conduit.metrics.ConduitMetrics.current().translationFailed();
      throw exception;
    } catch (RuntimeException exception) {
      gg.tame.conduit.metrics.ConduitMetrics.current().translationFailed();
      throw new TranslationException("Via backend→client failed: " + exception.getMessage(), exception);
    }
  }

  @Override
  public List<byte[]> drainToClient() {
    return session.drainToClient();
  }

  /** Clientbound packets Via sent while handling the last clientbound packet, which go before it. */
  public List<byte[]> drainAheadOfResult() {
    return session.drainAheadOfResult();
  }

  /** Serverbound packets Via sent while handling the last serverbound packet, which go before it. */
  public List<byte[]> drainAheadOfServerbound() {
    return session.drainAheadOfServerbound();
  }

  @Override
  public List<byte[]> drainToBackend() {
    return session.drainToBackend();
  }

  @Override
  public void close() {
    session.close();
  }
}
