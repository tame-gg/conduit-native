// SPDX-License-Identifier: GPL-3.0-or-later
package gg.tame.conduit.compat.velocity;

import com.velocitypowered.api.event.command.CommandExecuteEvent;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.connection.LoginEvent;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.event.connection.PostLoginEvent;
import com.velocitypowered.api.event.player.KickedFromServerEvent;
import com.velocitypowered.api.event.player.PlayerChatEvent;
import com.velocitypowered.api.event.player.PlayerChooseInitialServerEvent;
import com.velocitypowered.api.event.player.PlayerClientBrandEvent;
import com.velocitypowered.api.event.player.PlayerSettingsChangedEvent;
import com.velocitypowered.api.event.player.ServerConnectedEvent;
import com.velocitypowered.api.event.player.ServerPostConnectEvent;
import com.velocitypowered.api.event.player.ServerPreConnectEvent;
import com.velocitypowered.api.event.player.ServerResourcePackRemoveEvent;
import com.velocitypowered.api.event.player.ServerResourcePackSendEvent;
import com.velocitypowered.api.event.player.TabCompleteEvent;
import com.velocitypowered.api.event.player.configuration.PlayerConfigurationEvent;
import com.velocitypowered.api.event.player.configuration.PlayerEnterConfigurationEvent;
import com.velocitypowered.api.event.player.configuration.PlayerEnteredConfigurationEvent;
import com.velocitypowered.api.event.player.configuration.PlayerFinishConfigurationEvent;
import com.velocitypowered.api.event.player.configuration.PlayerFinishedConfigurationEvent;
import com.velocitypowered.api.event.proxy.ListenerBoundEvent;
import com.velocitypowered.api.event.proxy.ListenerCloseEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyPingEvent;
import com.velocitypowered.api.event.proxy.ProxyPreShutdownEvent;
import com.velocitypowered.api.event.proxy.ProxyReloadEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.network.HandshakeIntent;
import com.velocitypowered.api.network.ListenerType;
import com.velocitypowered.api.network.ProtocolState;
import com.velocitypowered.api.network.ProtocolVersion;
import com.velocitypowered.api.proxy.InboundConnection;
import com.velocitypowered.api.proxy.messages.ChannelIdentifier;
import com.velocitypowered.api.proxy.player.ResourcePackInfo;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import com.velocitypowered.api.proxy.server.ServerPing;
import com.velocitypowered.api.util.Favicon;
import gg.tame.conduit.api.event.Subscribe;
import gg.tame.conduit.api.event.player.PlayerDisconnectEvent;
import gg.tame.conduit.api.event.player.PlayerInitialServerEvent;
import gg.tame.conduit.api.event.player.PlayerKickedFromServerEvent;
import gg.tame.conduit.api.event.player.PlayerKickedFromServerEvent.KickResult;
import gg.tame.conduit.api.event.player.PlayerLoginEvent;
import gg.tame.conduit.api.event.player.PlayerServerConnectEvent;
import gg.tame.conduit.api.event.player.PlayerServerConnectedEvent;
import gg.tame.conduit.api.event.player.PlayerSetupEvent;
import gg.tame.conduit.api.event.proxy.ProxyStartEvent;
import gg.tame.conduit.api.event.proxy.ServerListPingEvent;
import gg.tame.conduit.api.event.proxy.ServerRegisteredEvent;
import gg.tame.conduit.api.event.proxy.ServerUnregisteredEvent;
import gg.tame.conduit.api.text.Text;
import java.net.InetSocketAddress;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import net.kyori.adventure.text.Component;

/**
 * Conduit's native events, raised again as their Velocity counterparts. Where Velocity plugins can
 * change the outcome (deny a login, cancel or redirect a connection, drop a message) the native
 * thread waits for them and the Velocity result is applied to the native event. Velocity plugin
 * code itself never runs on the native thread.
 */
final class VelocityEventBridge {
  private final VelocityEnvironment environment;
  VelocityEventBridge(VelocityEnvironment environment) { this.environment = environment; }

  private boolean listening(Class<?> type) { return environment.events.listening(type); }

  @Subscribe public void onStart(ProxyStartEvent event) {
    if (listening(ProxyInitializeEvent.class)) environment.fireAndWait(new ProxyInitializeEvent());
    // After initialization, where plugins register their listeners; the accept loop starts next.
    if (listening(ListenerBoundEvent.class)) environment.events.fire(new ListenerBoundEvent(environment.conduit.boundAddress(), ListenerType.MINECRAFT));
  }
  @Subscribe public void onShutdown(gg.tame.conduit.api.event.proxy.ProxyShutdownEvent event) {
    for (var plugin : environment.plugins.getPlugins()) ((VelocityPluginHost.Container) plugin).shutdownDelivered = true;
    if (listening(ProxyShutdownEvent.class)) environment.fireAndWait(new ProxyShutdownEvent());
  }

  /**
   * Authenticated, nothing decided yet: permissions are set up here, before Conduit's maintenance
   * check and LoginEvent ask about them, as Velocity sets them up before LoginEvent.
   */
  @Subscribe public void onSetup(PlayerSetupEvent event) {
    environment.permissions.setUp(environment.player(event.player()));
  }
  /** About to go to a backend; not fired for a player maintenance refused. */
  @Subscribe public void onLogin(PlayerLoginEvent event) {
    if (!event.allowed() || !listening(LoginEvent.class)) return;
    LoginEvent login = new LoginEvent(environment.player(event.player()));
    // Refused rather than let in on a result nobody finished deciding: see onPreLogin.
    if (!environment.await(environment.events.fire(login), "LoginEvent")) {
      environment.log.warning("Refused " + login.getPlayer().getUsername() + ": Velocity plugins did not decide on their login in time");
      event.deny(Texts.toConduit(VelocityEnvironment.LOGIN_UNDECIDED));
      return;
    }
    if (!login.getResult().isAllowed()) {
      event.deny(Texts.toConduit(login.getResult().getReasonComponent().orElse(net.kyori.adventure.text.Component.empty())));
    }
  }
  /**
   * Velocity's PostLoginEvent, then its PlayerChooseInitialServerEvent: the login is decided and no
   * server has been chosen yet. Conduit's own PlayerPostLoginEvent comes only once a server has taken
   * the player, and PostLoginEvent used to follow it -- after the choice it exists to come before, so
   * an auth or queue plugin that set a player up in PostLoginEvent found nothing when asked where to
   * send them. A player no server takes still gets DisconnectEvent with PRE_SERVER_JOIN, which is
   * what Velocity reports for a player who had PostLoginEvent and never joined a server.
   */
  @Subscribe public void onInitialServer(PlayerInitialServerEvent event) {
    com.velocitypowered.api.proxy.Player player = environment.player(event.player());
    if (listening(PostLoginEvent.class)) environment.fireAndWait(new PostLoginEvent(player));
    if (!listening(PlayerChooseInitialServerEvent.class)) return;
    RegisteredServer offered = event.initialServer().map(environment::server).orElse(null);
    PlayerChooseInitialServerEvent choose = environment.fireAndWait(new PlayerChooseInitialServerEvent(player, offered));
    RegisteredServer chosen = choose.getInitialServer().orElse(null);
    if (chosen != null && !chosen.equals(offered)) event.setInitialServer(environment.nativeServer(chosen));
  }
  /**
   * Every player set up gets one, refused logins included, and the adapter lets go of them here. A
   * second login of a connected player is refused before any plugin sees it, so CONFLICTING_LOGIN is
   * only ever a login that a newer one displaced before it finished (kick-existing-players).
   */
  @Subscribe public void onDisconnect(PlayerDisconnectEvent event) {
    try {
      if (listening(DisconnectEvent.class)) {
        environment.fireAndWait(new DisconnectEvent(environment.player(event.player()), switch (event.loginStatus()) {
          case SUCCESSFUL_LOGIN -> DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN;
          case PRE_SERVER_JOIN -> DisconnectEvent.LoginStatus.PRE_SERVER_JOIN;
          case CANCELLED_BY_PROXY -> DisconnectEvent.LoginStatus.CANCELLED_BY_PROXY;
          case CANCELLED_BY_USER -> DisconnectEvent.LoginStatus.CANCELLED_BY_USER_BEFORE_COMPLETE;
          case CONFLICTING_LOGIN -> DisconnectEvent.LoginStatus.CONFLICTING_LOGIN;
        }));
      }
    } finally {
      environment.forget(event.player());
    }
  }

  @Subscribe public void onConnect(PlayerServerConnectEvent event) {
    if (event.cancelled() || !listening(ServerPreConnectEvent.class)) return;
    VelocityRegisteredServer target = environment.server(event.target());
    ServerPreConnectEvent connect = new ServerPreConnectEvent(environment.player(event.player()), target,
        event.source().map(environment::server).orElse(null));
    // Timed out: denied, not read as the default "allowed" (so for chat, commands and plugin messages).
    if (!environment.fireInTime(connect) || !connect.getResult().isAllowed()) {
      event.setCancelled(true);
      return;
    }
    RegisteredServer chosen = connect.getResult().getServer().orElse(target);
    if (!chosen.equals(target)) event.setTarget(environment.nativeServer(chosen));
  }
  @Subscribe public void onConnected(PlayerServerConnectedEvent event) {
    VelocityPlayer player = environment.player(event.player());
    VelocityRegisteredServer previous = event.source().map(environment::server).orElse(null);
    player.previousServer = previous;
    if (listening(ServerConnectedEvent.class)) {
      environment.fireAndWait(new ServerConnectedEvent(player, environment.server(event.target()), previous));
    }
    // After every connection, the first one included (no previous server): plugins such as resource
    // pack senders wait for it to act on a player who just joined. Nothing depends on its outcome.
    if (listening(ServerPostConnectEvent.class)) environment.events.fire(new ServerPostConnectEvent(player, previous));
  }

  /**
   * The Configuration phase, as Velocity's five events. Enter (switches only) and Finish are waited
   * for before the client is asked to enter or finish. Entered, then PlayerConfigurationEvent, run
   * while the phase goes on, and it does not finish before both are done: that is where a plugin
   * sends packs, which go to the client as Configuration packets. Finished is not waited for.
   */
  @Subscribe public void onConfiguration(gg.tame.conduit.api.event.player.PlayerConfigurationEvent event) {
    VelocityPlayer player = environment.player(event.player());
    VelocityRegisteredServer server = environment.server(event.server());
    // On a switch the player is still on the server they are leaving.
    VelocityRegisteredServer on = environment.server(event.player().currentServer().orElse(null));
    var connection = new VelocityServerConnection(server, player, on != null && !on.equals(server) ? on : player.previousServer);
    switch (event.stage()) {
      case ENTERING -> {
        if (listening(PlayerEnterConfigurationEvent.class)) environment.fireAndWait(new PlayerEnterConfigurationEvent(player, connection));
      }
      case ENTERED -> {
        if (!listening(PlayerEnteredConfigurationEvent.class) && !listening(PlayerConfigurationEvent.class)) return;
        event.holdFinish(environment.events.fire(new PlayerEnteredConfigurationEvent(player, connection))
            .thenCompose(entered -> environment.events.fire(new PlayerConfigurationEvent(player, connection)))
            .orTimeout(VelocityEnvironment.waitMillis(), TimeUnit.MILLISECONDS)
            .exceptionally(slow -> {
              // A player who left meanwhile has no configuration left to finish.
              if (player.isActive()) environment.log.warning("Velocity plugins took over " + VelocityEnvironment.waitMillis() + " ms to handle "
                  + player.getUsername() + "'s PlayerConfigurationEvent; finishing the configuration without them");
              return null;
            }));
      }
      case FINISHING -> {
        if (listening(PlayerFinishConfigurationEvent.class)) environment.fireAndWait(new PlayerFinishConfigurationEvent(player, connection));
      }
      case FINISHED -> {
        if (listening(PlayerFinishedConfigurationEvent.class)) environment.events.fire(new PlayerFinishedConfigurationEvent(player, connection));
      }
    }
  }

  /**
   * The native result, as a Velocity one and back. Notify outside a connect is a disconnect with
   * that message on both sides; a redirect without a message shows the kick reason, as the API says.
   */
  @Subscribe public void onKicked(PlayerKickedFromServerEvent event) {
    if (!listening(KickedFromServerEvent.class)) return;
    KickedFromServerEvent.ServerKickResult offered = velocityResult(event.result());
    KickedFromServerEvent kicked = environment.fireAndWait(new KickedFromServerEvent(environment.player(event.player()),
        environment.server(event.server()), event.reason().map(Texts::toAdventure).orElse(null), event.duringConnect(), offered));
    // Left alone, Conduit's own result stands untouched: the backend's reason exactly as it wrote it.
    if (kicked.getResult() == offered) return;
    try {
      switch (kicked.getResult()) {
        case KickedFromServerEvent.DisconnectPlayer disconnect -> event.setResult(new KickResult.Disconnect(Texts.toConduit(disconnect.getReasonComponent())));
        case KickedFromServerEvent.Notify notify -> event.setResult(new KickResult.Notify(Texts.toConduit(notify.getMessageComponent())));
        case KickedFromServerEvent.RedirectPlayer redirect -> {
          Component message = redirect.getMessageComponent();
          Optional<Text> shown = message == null ? event.reason() : Component.empty().equals(message) ? Optional.empty() : Optional.of(Texts.toConduit(message));
          event.setResult(new KickResult.Redirect(environment.nativeServer(redirect.getServer()), shown));
        }
        default -> environment.log.warning("A Velocity plugin gave KickedFromServerEvent a result of its own type; Conduit kept its own");
      }
    } catch (RuntimeException unusable) {
      // A redirect to a server the proxy does not have, say: the player gets what Conduit would do.
      environment.log.log(Level.WARNING, "Velocity KickedFromServerEvent result for " + event.player().username() + " was not usable", unusable);
    }
  }
  private KickedFromServerEvent.ServerKickResult velocityResult(KickResult result) {
    return switch (result) {
      case KickResult.Disconnect disconnect -> KickedFromServerEvent.DisconnectPlayer.create(Texts.toAdventure(disconnect.reason()));
      case KickResult.Notify notify -> KickedFromServerEvent.Notify.create(Texts.toAdventure(notify.message()));
      case KickResult.Redirect redirect -> KickedFromServerEvent.RedirectPlayer.create(environment.server(redirect.server()),
          redirect.message().map(Texts::toAdventure).orElse(Component.empty()));
    };
  }

  /**
   * The server-list answer as a ServerPing, and whatever the plugins leave in it back. A denied
   * result sends no answer, and a ServerPing with no players hides the counts. Mod info a plugin sets
   * is sent as {@code modinfo}, which only 1.7-1.12 Forge clients read.
   */
  @Subscribe public void onPing(ServerListPingEvent event) {
    if (event.cancelled() || !listening(ProxyPingEvent.class)) return;
    ServerPing offered = new ServerPing(new ServerPing.Version(event.versionProtocol(), event.versionName()),
        event.playersHidden() ? null : new ServerPing.Players(event.onlinePlayers(), event.maxPlayers(),
            event.samplePlayers().stream().map(player -> new ServerPing.SamplePlayer(player.name(), player.uniqueId())).toList()),
        Texts.toAdventure(event.description()), event.favicon().map(Favicon::new).orElse(null),
        event.modInfo().map(VelocityEventBridge::toVelocity).orElse(null));
    ProxyPingEvent ping = environment.fireAndWait(new ProxyPingEvent(new PingConnection(event), offered));
    if (!ping.getResult().isAllowed()) {
      event.setCancelled(true);
      return;
    }
    ServerPing answer = ping.getPing();
    if (answer == null) return;
    event.setDescription(Texts.toConduit(answer.getDescriptionComponent()));
    event.setVersionName(answer.getVersion().getName());
    event.setVersionProtocol(answer.getVersion().getProtocol());
    event.setPlayersHidden(answer.getPlayers().isEmpty());
    answer.getPlayers().ifPresent(players -> {
      event.setOnlinePlayers(players.getOnline());
      event.setMaxPlayers(players.getMax());
      event.setSamplePlayers(players.getSample().stream()
          .map(player -> new ServerListPingEvent.SamplePlayer(player.getName(), player.getId())).toList());
    });
    event.setFavicon(answer.getFavicon().map(Favicon::getBase64Url));
    event.setModInfo(answer.getModinfo().map(info -> new gg.tame.conduit.api.server.ModInfo(info.getType(),
        info.getMods().stream().map(mod -> new gg.tame.conduit.api.server.ModInfo.Mod(mod.getId(), mod.getVersion())).toList())));
  }
  static com.velocitypowered.api.util.ModInfo toVelocity(gg.tame.conduit.api.server.ModInfo info) {
    return new com.velocitypowered.api.util.ModInfo(info.type(),
        info.mods().stream().map(mod -> new com.velocitypowered.api.util.ModInfo.Mod(mod.id(), mod.version())).toList());
  }
  /**
   * Who is asking for the server list: a status connection, before any login. A class, not a
   * record, so no public accessor hands a plugin the native event.
   */
  private static final class PingConnection implements InboundConnection {
    private final ServerListPingEvent ping;
    PingConnection(ServerListPingEvent ping) { this.ping = ping; }
    @Override public InetSocketAddress getRemoteAddress() { return ping.remoteAddress(); }
    @Override public Optional<InetSocketAddress> getVirtualHost() {
      return ping.virtualHost().map(host -> InetSocketAddress.createUnresolved(host, ping.virtualPort()));
    }
    @Override public Optional<String> getRawVirtualHost() { return ping.virtualHost(); }
    @Override public boolean isActive() { return true; }
    @Override public ProtocolVersion getProtocolVersion() { return ProtocolVersion.getProtocolVersion(ping.protocolVersion()); }
    @Override public ProtocolState getProtocolState() { return ProtocolState.STATUS; }
    @Override public HandshakeIntent getHandshakeIntent() { return HandshakeIntent.STATUS; }
  }

  /** Told, not asked, as Velocity does not wait for it either: the ping or login goes on at once. */
  @Subscribe public void onHandshake(gg.tame.conduit.api.event.proxy.ConnectionHandshakeEvent event) {
    if (!listening(com.velocitypowered.api.event.connection.ConnectionHandshakeEvent.class)) return;
    HandshakeIntent intent = switch (event.intent()) {
      case STATUS -> HandshakeIntent.STATUS;
      case LOGIN -> HandshakeIntent.LOGIN;
      case TRANSFER -> HandshakeIntent.TRANSFER;
    };
    environment.events.fire(new com.velocitypowered.api.event.connection.ConnectionHandshakeEvent(new HandshakeConnection(event, intent), intent));
  }
  /** A connection that has sent its handshake and nothing else yet. A class, not a record, as PingConnection. */
  private static final class HandshakeConnection implements InboundConnection {
    private final gg.tame.conduit.api.event.proxy.ConnectionHandshakeEvent handshake;
    private final HandshakeIntent intent;
    HandshakeConnection(gg.tame.conduit.api.event.proxy.ConnectionHandshakeEvent handshake, HandshakeIntent intent) {
      this.handshake = handshake; this.intent = intent;
    }
    @Override public InetSocketAddress getRemoteAddress() { return handshake.remoteAddress(); }
    @Override public Optional<InetSocketAddress> getVirtualHost() { return Optional.of(handshake.virtualHost()); }
    @Override public Optional<String> getRawVirtualHost() { return Optional.of(handshake.virtualHost().getHostString()); }
    @Override public boolean isActive() { return true; }
    @Override public ProtocolVersion getProtocolVersion() { return ProtocolVersion.getProtocolVersion(handshake.protocolVersion()); }
    @Override public ProtocolState getProtocolState() { return ProtocolState.HANDSHAKE; }
    @Override public HandshakeIntent getHandshakeIntent() { return intent; }
  }

  // Channels and finished commands: told, not asked, as Velocity does not wait for these either.
  @Subscribe public void onChannelRegister(gg.tame.conduit.api.event.player.PlayerChannelRegisterEvent event) {
    if (listening(com.velocitypowered.api.event.player.PlayerChannelRegisterEvent.class)) {
      environment.events.fire(new com.velocitypowered.api.event.player.PlayerChannelRegisterEvent(environment.player(event.player()), identifiers(event.channels())));
    }
  }
  @Subscribe public void onChannelUnregister(gg.tame.conduit.api.event.player.PlayerChannelUnregisterEvent event) {
    if (listening(com.velocitypowered.api.event.player.PlayerChannelUnregisterEvent.class)) {
      environment.events.fire(new com.velocitypowered.api.event.player.PlayerChannelUnregisterEvent(environment.player(event.player()), identifiers(event.channels())));
    }
  }
  /** A namespaced name as Velocity's Minecraft identifier, any other as a legacy one; a name neither takes is left out. */
  private static java.util.List<ChannelIdentifier> identifiers(java.util.List<String> names) {
    java.util.List<ChannelIdentifier> identifiers = new java.util.ArrayList<>(names.size());
    for (String name : names) {
      try {
        identifiers.add(name.indexOf(':') >= 0
            ? com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier.from(name)
            : new com.velocitypowered.api.proxy.messages.LegacyChannelIdentifier(name));
      } catch (IllegalArgumentException invalid) { }
    }
    return identifiers;
  }
  /**
   * A Velocity plugin's own command is reported by VelocityCommandHost once its body has run, which is
   * usually after Conduit's handler returned; only its forwarding to the backend is reported from here.
   */
  @Subscribe public void onPostCommand(gg.tame.conduit.api.event.command.PostCommandEvent event) {
    if (!listening(com.velocitypowered.api.event.command.PostCommandInvocationEvent.class)) return;
    boolean forwarded = event.result() == gg.tame.conduit.api.event.command.PostCommandEvent.Result.FORWARDED;
    if (!forwarded && environment.commands.owns(event.command())) return;
    com.velocitypowered.api.command.CommandSource source = event.source() instanceof gg.tame.conduit.api.player.Player player
        ? environment.player(player) : environment.console;
    environment.events.fire(new com.velocitypowered.api.event.command.PostCommandInvocationEvent(source, event.command(),
        com.velocitypowered.api.command.CommandResult.valueOf(event.result().name())));
  }

  @Subscribe public void onChat(gg.tame.conduit.api.event.player.PlayerChatEvent event) {
    if (event.cancelled() || !listening(PlayerChatEvent.class)) return;
    PlayerChatEvent chat = new PlayerChatEvent(environment.player(event.player()), event.message());
    if (!environment.fireInTime(chat) || !chat.getResult().isAllowed()) event.setCancelled(true);
    else chat.getResult().getMessage().ifPresent(message -> {
      try { event.setMessage(message); }
      catch (IllegalArgumentException refused) {
        environment.log.warning("A Velocity plugin rewrote a chat message into a command or nothing; it was sent unchanged");
      }
    });
  }
  @Subscribe public void onCommand(gg.tame.conduit.api.event.command.CommandExecuteEvent event) {
    if (event.cancelled() || !listening(CommandExecuteEvent.class)) return;
    var source = event.source() instanceof gg.tame.conduit.api.player.Player player ? environment.player(player) : environment.console;
    CommandExecuteEvent command = new CommandExecuteEvent(source, event.command());
    if (!environment.fireInTime(command)) {
      event.setCancelled(true);
      return;
    }
    CommandExecuteEvent.CommandResult result = command.getResult();
    // A forward is not "allowed" in Velocity's terms (the proxy is not to run it), so it is read first.
    result.getCommand().ifPresent(event::setCommand);
    if (result.isForwardToServer()) event.forwardToServer();
    else if (!result.isAllowed()) event.setCancelled(true);
  }
  @Subscribe public void onPluginMessage(gg.tame.conduit.api.event.messaging.PluginMessageEvent event) {
    ChannelIdentifier channel = environment.channels.find(event.channel());
    if (channel == null || event.cancelled() || !listening(PluginMessageEvent.class)) return;
    VelocityPlayer player = environment.player(event.player());
    var connection = player.getCurrentServer().orElse(null);
    if (connection == null) return;
    boolean fromClient = event.direction() == gg.tame.conduit.api.event.messaging.PluginMessageEvent.Direction.CLIENT_TO_PROXY;
    PluginMessageEvent message = fromClient
        ? new PluginMessageEvent(player, connection, channel, event.data())
        : new PluginMessageEvent(connection, player, channel, event.data());
    if (!environment.fireInTime(message) || !message.getResult().isAllowed()) event.setCancelled(true);
  }

  /**
   * A 1.7-1.12 Forge client's mod list, which it sends the backend on FML|HS (discriminator 2: a
   * VarInt count, then each mod's id and version) as the backend's FML handshake asks. Read in
   * passing, never changed. A 1.13+ client's list comes from its login, as {@link #onModInfo}.
   */
  @Subscribe public void onModList(gg.tame.conduit.api.event.messaging.PluginMessageEvent event) {
    if (event.direction() != gg.tame.conduit.api.event.messaging.PluginMessageEvent.Direction.CLIENT_TO_PROXY
        || !"FML|HS".equals(event.channel())) return;
    com.velocitypowered.api.util.ModInfo mods = modList(event.data());
    if (mods == null) return;
    VelocityPlayer player = environment.player(event.player());
    if (mods.equals(player.modInfo)) return;
    player.modInfo = mods;
    if (listening(com.velocitypowered.api.event.player.PlayerModInfoEvent.class)) {
      environment.events.fire(new com.velocitypowered.api.event.player.PlayerModInfoEvent(player, mods));
    }
  }
  /** A 1.13+ Forge client's mod list, which Conduit read from its answer to the login handshake. */
  @Subscribe public void onModInfo(gg.tame.conduit.api.event.player.PlayerModInfoEvent event) {
    VelocityPlayer player = environment.player(event.player());
    player.modInfo = toVelocity(event.modInfo());
    if (listening(com.velocitypowered.api.event.player.PlayerModInfoEvent.class)) {
      environment.events.fire(new com.velocitypowered.api.event.player.PlayerModInfoEvent(player, player.modInfo));
    }
  }
  /** FML|HS ModList as {@code ModInfo} of type "FML"; null for another FML|HS message or a malformed one. */
  static com.velocitypowered.api.util.ModInfo modList(byte[] data) {
    if (data.length == 0 || data[0] != 2) return null;
    java.nio.ByteBuffer input = java.nio.ByteBuffer.wrap(data, 1, data.length - 1);
    try {
      int count = varInt(input);
      if (count < 0 || count > input.remaining() / 2) return null;
      java.util.List<com.velocitypowered.api.util.ModInfo.Mod> mods = new java.util.ArrayList<>(count);
      for (int index = 0; index < count; index++) mods.add(new com.velocitypowered.api.util.ModInfo.Mod(string(input), string(input)));
      return input.hasRemaining() ? null : new com.velocitypowered.api.util.ModInfo("FML", mods);
    } catch (RuntimeException malformed) {
      return null;
    }
  }
  private static int varInt(java.nio.ByteBuffer input) {
    int value = 0;
    for (int shift = 0; shift < 35; shift += 7) {
      byte next = input.get();
      value |= (next & 0x7F) << shift;
      if (next >= 0) return value;
    }
    throw new IllegalArgumentException("VarInt too long");
  }
  private static String string(java.nio.ByteBuffer input) {
    int length = varInt(input);
    if (length < 0 || length > input.remaining()) throw new IllegalArgumentException("string runs past the message");
    byte[] bytes = new byte[length];
    input.get(bytes);
    return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
  }

  /** A GameSpy 4 stat request: plugins may replace the answer, and the query thread waits for them. */
  @Subscribe public void onQuery(gg.tame.conduit.api.event.proxy.ServerQueryEvent event) {
    if (!listening(com.velocitypowered.api.event.query.ProxyQueryEvent.class)) return;
    var offered = event.response();
    var response = com.velocitypowered.api.proxy.server.QueryResponse.builder()
        .hostname(offered.motd()).gameVersion(offered.gameVersion()).map(offered.map())
        .currentPlayers(offered.onlinePlayers()).maxPlayers(offered.maxPlayers())
        .proxyHost(offered.host()).proxyPort(offered.port()).players(offered.players()).proxyVersion(offered.proxyVersion())
        .plugins(offered.plugins().stream().map(plugin -> com.velocitypowered.api.proxy.server.QueryResponse.PluginInformation.of(plugin.name(), plugin.version())).toList())
        .build();
    var query = environment.fireAndWait(new com.velocitypowered.api.event.query.ProxyQueryEvent(event.full()
        ? com.velocitypowered.api.event.query.ProxyQueryEvent.QueryType.FULL : com.velocitypowered.api.event.query.ProxyQueryEvent.QueryType.BASIC,
        event.querier(), response));
    var answer = query.getResponse();
    event.setResponse(new gg.tame.conduit.api.event.proxy.ServerQueryEvent.Response(answer.getHostname(), answer.getGameVersion(),
        answer.getMap(), answer.getCurrentPlayers(), answer.getMaxPlayers(), answer.getProxyHost(), answer.getProxyPort(),
        java.util.List.copyOf(answer.getPlayers()), answer.getProxyVersion(),
        answer.getPlugins().stream().map(plugin -> new gg.tame.conduit.api.event.proxy.ServerQueryEvent.PluginInfo(plugin.getName(), plugin.getVersion().orElse(null))).toList()));
  }

  // Told, not asked: Velocity does not wait for these either, so neither does the thread that raised them.
  @Subscribe public void onServerRegistered(ServerRegisteredEvent event) {
    if (listening(com.velocitypowered.api.event.proxy.server.ServerRegisteredEvent.class)) {
      environment.events.fire(new com.velocitypowered.api.event.proxy.server.ServerRegisteredEvent(environment.server(event.server())));
    }
  }
  @Subscribe public void onServerUnregistered(ServerUnregisteredEvent event) {
    if (listening(com.velocitypowered.api.event.proxy.server.ServerUnregisteredEvent.class)) {
      environment.events.fire(new com.velocitypowered.api.event.proxy.server.ServerUnregisteredEvent(environment.server(event.server())));
    }
  }
  @Subscribe public void onReload(gg.tame.conduit.api.event.proxy.ProxyReloadEvent event) {
    if (listening(ProxyReloadEvent.class)) environment.events.fire(new ProxyReloadEvent());
  }
  /** The settings the client just sent, as {@code getPlayerSettings} has them. */
  @Subscribe public void onSettings(gg.tame.conduit.api.event.player.PlayerSettingsChangedEvent event) {
    if (!listening(PlayerSettingsChangedEvent.class)) return;
    VelocityPlayer player = environment.player(event.player());
    environment.events.fire(new PlayerSettingsChangedEvent(player, player.getPlayerSettings()));
  }
  @Subscribe public void onBrand(gg.tame.conduit.api.event.player.PlayerClientBrandEvent event) {
    if (listening(PlayerClientBrandEvent.class)) environment.events.fire(new PlayerClientBrandEvent(environment.player(event.player()), event.brand()));
  }
  /**
   * Told, not asked: the answer is to a plugin's own requestCookie, which the backend never made, so it
   * ends at the proxy whatever the result says. A backend's cookie traffic does not raise it.
   */
  @Subscribe public void onCookie(gg.tame.conduit.api.event.player.PlayerCookieReceiveEvent event) {
    if (!listening(com.velocitypowered.api.event.player.CookieReceiveEvent.class)) return;
    environment.events.fire(new com.velocitypowered.api.event.player.CookieReceiveEvent(environment.player(event.player()),
        net.kyori.adventure.key.Key.key(event.key()), event.data()));
  }
  /**
   * The plugins get a copy and their list is read back once they are done. One still running when the
   * wait runs out could be changing it as it is read, so the client then gets the suggestions as they
   * were.
   */
  @Subscribe public void onTabComplete(gg.tame.conduit.api.event.player.PlayerTabCompleteEvent event) {
    if (!listening(TabCompleteEvent.class)) return;
    TabCompleteEvent tab = new TabCompleteEvent(environment.player(event.player()), event.partialMessage(), new java.util.ArrayList<>(event.suggestions()));
    if (!environment.await(environment.events.fire(tab), "TabCompleteEvent")) return;
    java.util.List<String> suggestions = new java.util.ArrayList<>(tab.getSuggestions());
    event.suggestions().clear();
    event.suggestions().addAll(suggestions);
  }
  /**
   * The root plugins get holds one bare literal per top-level command the client will be sent, not
   * the command's own nodes: Conduit never decodes the backend's argument nodes into Brigadier ones.
   * Read back once they are done: a literal taken off hides that command, and a node that is new,
   * replaced or given children of its own is declared as the plugin left it, in place of whatever
   * held that name.
   */
  @Subscribe public void onAvailableCommands(gg.tame.conduit.api.event.player.PlayerAvailableCommandsEvent event) {
    if (!listening(com.velocitypowered.api.event.command.PlayerAvailableCommandsEvent.class)) return;
    var root = new com.mojang.brigadier.tree.RootCommandNode<com.velocitypowered.api.command.CommandSource>();
    var offered = new java.util.HashMap<String, com.mojang.brigadier.tree.CommandNode<com.velocitypowered.api.command.CommandSource>>();
    for (String name : event.commands()) {
      var literal = com.mojang.brigadier.builder.LiteralArgumentBuilder.<com.velocitypowered.api.command.CommandSource>literal(name).build();
      root.addChild(literal);
      offered.put(name, literal);
    }
    var available = new com.velocitypowered.api.event.command.PlayerAvailableCommandsEvent(environment.player(event.player()), root);
    if (!environment.await(environment.events.fire(available), "PlayerAvailableCommandsEvent")) return;
    java.util.List<String> kept = new java.util.ArrayList<>();
    for (var node : java.util.List.copyOf(root.getChildren())) {
      if (offered.get(node.getName()) == node && node.getChildren().isEmpty()) kept.add(node.getName());
      else event.added().put(node.getName(), VelocityCommandSyntax.of(node));
    }
    event.commands().retainAll(kept);
  }
  /**
   * Waited for, as Velocity waits, but for at most {@link VelocityEnvironment#WAIT_MS}: the shutdown
   * thread goes on without a handler that never finishes. The listener has already stopped accepting
   * players, so ListenerCloseEvent comes just after that rather than just before it.
   */
  @Subscribe public void onPreShutdown(gg.tame.conduit.api.event.proxy.ProxyPreShutdownEvent event) {
    if (listening(ListenerCloseEvent.class)) environment.events.fire(new ListenerCloseEvent(environment.conduit.boundAddress(), ListenerType.MINECRAFT));
    if (listening(ProxyPreShutdownEvent.class)) environment.fireAndWait(new ProxyPreShutdownEvent());
  }
  /**
   * Told, not asked: Conduit never kicks over a declined pack, so there is no kick for
   * {@code setOverwriteKick} to overrule. An Adventure callback the pack was sent with hears it too.
   */
  @Subscribe public void onResourcePack(gg.tame.conduit.api.event.player.PlayerResourcePackStatusEvent event) {
    VelocityPlayer player = environment.player(event.player());
    player.resourcePackAnswered(event.pack().id(), event.status());
    if (!listening(com.velocitypowered.api.event.player.PlayerResourcePackStatusEvent.class)) return;
    var status = event.status() == gg.tame.conduit.api.player.ResourcePack.Status.LOADED
        ? com.velocitypowered.api.event.player.PlayerResourcePackStatusEvent.Status.SUCCESSFUL
        : com.velocitypowered.api.event.player.PlayerResourcePackStatusEvent.Status.valueOf(event.status().name());
    environment.events.fire(new com.velocitypowered.api.event.player.PlayerResourcePackStatusEvent(player, event.pack().id(), status,
        VelocityResourcePackInfo.of(event.pack(), event.fromServer())));
  }

  /** A server's pack: denied, the client never sees it; another provided, the client gets that one instead. */
  @Subscribe public void onServerResourcePack(gg.tame.conduit.api.event.player.ServerResourcePackOfferEvent event) {
    if (!listening(ServerResourcePackSendEvent.class)) return;
    VelocityPlayer player = environment.player(event.player());
    ResourcePackInfo received = VelocityResourcePackInfo.of(event.offered(), true);
    ServerResourcePackSendEvent send = environment.fireAndWait(new ServerResourcePackSendEvent(received,
        new VelocityServerConnection(environment.server(event.server()), player, player.previousServer)));
    if (!send.getResult().isAllowed()) event.setCancelled(true);
    else if (send.getProvidedResourcePack() != null && send.getProvidedResourcePack() != received) {
      event.setPack(VelocityResourcePackInfo.toConduit(send.getProvidedResourcePack()));
    }
  }
  /** A server takes a pack, or every pack, away; denied, the client keeps them. */
  @Subscribe public void onServerResourcePackRemove(gg.tame.conduit.api.event.player.ServerResourcePackRemoveEvent event) {
    if (!listening(ServerResourcePackRemoveEvent.class)) return;
    VelocityPlayer player = environment.player(event.player());
    ServerResourcePackRemoveEvent remove = environment.fireAndWait(new ServerResourcePackRemoveEvent(event.id().orElse(null),
        new VelocityServerConnection(environment.server(event.server()), player, player.previousServer)));
    if (!remove.getResult().isAllowed()) event.setCancelled(true);
  }
}
