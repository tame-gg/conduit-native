// SPDX-License-Identifier: GPL-3.0-or-later
package gg.tame.conduit.tests;

import gg.tame.conduit.command.CommandSource;
import gg.tame.conduit.command.CoreCommands;
import gg.tame.conduit.command.Permissions;
import gg.tame.conduit.config.ConfigurationLoader;
import gg.tame.conduit.config.SecuritySettings;
import gg.tame.conduit.runtime.ConduitRuntime;
import gg.tame.conduit.security.BotFilter;
import gg.tame.conduit.security.ChannelGuard;
import gg.tame.conduit.security.ConnectionThrottle;
import gg.tame.conduit.security.SourceKey;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Phase 12 — Security: throttle, bot filter, channel guard, attack mode. */
public final class Phase12SecurityTests {
  private Phase12SecurityTests() {}

  public static void run() throws Exception {
    sourceKeyGrouping();
    connectionThrottle();
    botFilter();
    channelGuard();
    attackModeCommands();
    reviewHardening();
    reviewFollowUps();
    System.out.println("Phase12SecurityTests passed.");
  }

  /** The review items whose fixes are checked without a running proxy. */
  private static void reviewFollowUps() throws Exception {
    // A blocked source outlives a flood of fresh ones: eviction passes it by while its block lasts.
    BotFilter filter = new BotFilter(new SecuritySettings.BotFilterSettings(true, 1, 500, 60_000, 60_000));
    InetAddress blocked = InetAddress.getByName("198.51.100.9");
    filter.recordSuspicious(blocked, "idle");
    require(filter.isBlocked(blocked), "blocked");
    for (int i = 0; i < 9_000; i++) {
      filter.recordStatusPing(InetAddress.getByAddress(new byte[] {10, (byte) (i >> 16), (byte) (i >> 8), (byte) i}));
      filter.recordSuspicious(InetAddress.getByAddress(new byte[] {11, (byte) (i >> 16), (byte) (i >> 8), (byte) i}), "flood");
    }
    require(filter.isBlocked(blocked), "still blocked after 9000 fresh sources");

    // The netty on the class path is the patched one.
    Class<?> version = Class.forName("io.netty.util.Version");
    @SuppressWarnings("unchecked")
    var versions = (Map<String, ?>) version.getMethod("identify").invoke(null);
    var common = versions.get("netty-common");
    require(common != null && version.getMethod("artifactVersion").invoke(common).equals("4.1.125.Final"),
        "netty-common is 4.1.125.Final, got " + versions.keySet() + " " + common);

    // Named operators are what the offline-mode warning counts.
    require(gg.tame.conduit.config.PermissionSettings.names(java.util.List.of("steve", "069a79f4-44e9-4726-a5be-fca90e38aaf5")) == 1,
        "one name, one UUID");

    // The handshake cache gives back a family, never a marker the client did not send.
    var classifier = new gg.tame.conduit.modded.HandshakeClassifier();
    classifier.observeHandshakeHost("play.example");
    classifier.restore(gg.tame.conduit.modded.ModLoaderFamily.FORGE, gg.tame.conduit.modded.FmlAddressMarkers.MarkerKind.FML2);
    require(classifier.marker() == gg.tame.conduit.modded.FmlAddressMarkers.MarkerKind.NONE, "no marker restored onto a vanilla handshake");

    // A switch's handshake carries the host the client asked for, its marker kept, not the backend's address.
    try (java.net.ServerSocket backend = new java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      var server = new gg.tame.conduit.config.BackendServer("lobby", new java.net.InetSocketAddress("127.0.0.1", backend.getLocalPort()));
      Thread dialler = Thread.ofPlatform().daemon().start(() -> {
        try (java.net.Socket socket = new java.net.Socket("127.0.0.1", backend.getLocalPort())) {
          gg.tame.conduit.session.BackendConnection.handshake(socket,
              new gg.tame.conduit.protocol.Handshake(47, "play.example" + gg.tame.conduit.modded.FmlAddressMarkers.FML2, 25565, 2),
              server, new gg.tame.conduit.login.PlayerProfile(new java.util.UUID(1, 2), "playr", java.util.List.of(), false),
              gg.tame.conduit.modded.FmlAddressMarkers.MarkerKind.FML2, gg.tame.conduit.modded.ModLoaderFamily.FORGE);
        } catch (Exception closed) { }
      });
      try (java.net.Socket accepted = backend.accept()) {
        var sent = gg.tame.conduit.protocol.Handshake.decode(gg.tame.conduit.protocol.MinecraftFrames.read(accepted.getInputStream(), 4096));
        require(sent.requestedHost().equals("play.example" + gg.tame.conduit.modded.FmlAddressMarkers.FML2),
            "the backend saw the client's host, got " + sent.requestedHost().replace((char) 0, '|'));
      }
      dialler.join(5_000);
    }

    // The 1.13-to-1.14 translator's entity maps are bounded.
    var translator = gg.tame.conduit.protocol.translate.Protocol404To477Translator.class;
    var instance = allocate(translator);
    var living = translator.getDeclaredField("livingEntities");
    var names = translator.getDeclaredField("entityNames");
    living.setAccessible(true);
    names.setAccessible(true);
    var livingSet = new java.util.HashSet<Integer>();
    var nameMap = new java.util.HashMap<Integer, String>();
    for (int i = 0; i <= 8192; i++) { livingSet.add(i); nameMap.put(i, "x"); }
    living.set(instance, livingSet);
    names.set(instance, nameMap);
    var bound = translator.getDeclaredMethod("boundEntities");
    bound.setAccessible(true);
    bound.invoke(instance);
    require(livingSet.isEmpty() && nameMap.isEmpty(), "both maps cleared past 8192");
  }

  /** An instance without running its constructor; only its fields are used. */
  private static Object allocate(Class<?> type) throws Exception {
    var field = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
    field.setAccessible(true);
    var unsafe = field.get(null);
    return unsafe.getClass().getMethod("allocateInstance", Class.class).invoke(unsafe, type);
  }

  /** The smaller review findings: session URLs, PROXY v1 literals, JSON escapes, Via metadata, alts file. */
  private static void reviewHardening() throws Exception {
    var online = gg.tame.conduit.config.AuthenticationMode.ONLINE;
    require(new gg.tame.conduit.config.AuthenticationSettings(online, "https://sessionserver.mojang.com", 5_000).sessionUrlSecure(), "https");
    require(new gg.tame.conduit.config.AuthenticationSettings(online, "http://localhost:8080/session", 5_000).sessionUrlSecure(), "loopback http");
    for (String bad : java.util.List.of("http://localhost.evil.example", "http://127.0.0.1.evil.example", "http://127.0.0.1@evil.example", "ftp://x")) {
      try {
        new gg.tame.conduit.config.AuthenticationSettings(online, bad, 5_000);
        throw new AssertionError("accepted " + bad);
      } catch (IllegalArgumentException refused) { }
    }

    for (String header : java.util.List.of("TCP4 cafe 10.0.0.1 1 2", "TCP4 1.2.3.999 10.0.0.1 1 2", "TCP4 1.2.3.4 10.0.0.1 70000 2")) {
      try {
        gg.tame.conduit.network.ProxyProtocol.read(new java.io.ByteArrayInputStream(("PROXY " + header + "\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
        throw new AssertionError("PROXY v1 accepted " + header);
      } catch (java.io.IOException refused) { }
    }
    var client = gg.tame.conduit.network.ProxyProtocol.read(new java.io.ByteArrayInputStream(
        "PROXY TCP4 1.2.3.4 10.0.0.1 25565 2\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII))).orElseThrow();
    require(client.getAddress().getHostAddress().equals("1.2.3.4") && client.getPort() == 25565, "a good v1 header still parses");

    // The JSON escapes are written with a doubled backslash, so javac leaves them for the parser.
    var parsed = gg.tame.conduit.auth.HasJoinedResponse.parse(
        "{\"id\":\"069a79f444e94726a5befca90e38aaf5\",\"name\":\"N\\u006fch\"}");
    require(parsed.username().equals("Noch"), "unicode escapes decode, got " + parsed.username());

    require(gg.tame.conduit.boot.ViaUpdater.element("<release>5.1.0</release>", "release").equals("5.1.0"), "a version reads");
    require(gg.tame.conduit.boot.ViaUpdater.element("<release>../../x</release>", "release") == null, "a path does not");

    java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("alts");
    var history = new gg.tame.conduit.ops.AddressHistory(dir);
    java.util.UUID one = new java.util.UUID(1, 1);
    history.record(one, "One", "10.0.0.1");
    history.record(one, "One", "10.0.0.2");
    require(java.nio.file.Files.readAllLines(dir.resolve("addresses.txt")).size() == 3, "header and two appended lines");
    require(new gg.tame.conduit.ops.AddressHistory(dir).addressesOf("One", null).size() == 2, "appended lines load back");
  }

  private static void sourceKeyGrouping() throws Exception {
    InetAddress a = InetAddress.getByName("203.0.113.10");
    InetAddress b = InetAddress.getByName("203.0.113.11");
    require(SourceKey.of(a, 32, 64).equals(SourceKey.of(a, 32, 64)), "same ipv4 host");
    require(!SourceKey.of(a, 32, 64).equals(SourceKey.of(b, 32, 64)), "distinct /32");
    require(SourceKey.of(a, 24, 64).equals(SourceKey.of(b, 24, 64)), "same /24");
    InetAddress v6a = InetAddress.getByName("2001:db8:1:2::1");
    InetAddress v6b = InetAddress.getByName("2001:db8:1:2::99");
    InetAddress v6c = InetAddress.getByName("2001:db8:1:3::1");
    require(SourceKey.of(v6a, 32, 64).equals(SourceKey.of(v6b, 32, 64)), "ipv6 /64 groups");
    require(!SourceKey.of(v6a, 32, 64).equals(SourceKey.of(v6c, 32, 64)), "ipv6 different /64");
  }

  private static void connectionThrottle() throws Exception {
    ConnectionThrottle throttle = new ConnectionThrottle(new SecuritySettings.ThrottleSettings(true, 3, 1_000, 8, 32, 64, 5_000));
    InetAddress source = InetAddress.getByName("198.51.100.7");
    ConnectionThrottle.LeaseHolder holder = new ConnectionThrottle.LeaseHolder();
    require(throttle.tryAdmit(source, holder) == ConnectionThrottle.Decision.ALLOW, "admit 1");
    throttle.release(holder.lease);
    require(throttle.tryAdmit(source, holder) == ConnectionThrottle.Decision.ALLOW, "admit 2");
    throttle.release(holder.lease);
    require(throttle.tryAdmit(source, holder) == ConnectionThrottle.Decision.ALLOW, "admit 3");
    throttle.release(holder.lease);
    require(throttle.tryAdmit(source, holder) == ConnectionThrottle.Decision.THROTTLED, "admit 4 blocked");
    ConnectionThrottle disabled = new ConnectionThrottle(new SecuritySettings.ThrottleSettings(false, 1, 1_000, 1, 32, 64, 5_000));
    require(disabled.tryAdmit(source, holder) == ConnectionThrottle.Decision.DISABLED, "disabled admits");
  }

  private static void botFilter() throws Exception {
    BotFilter filter = new BotFilter(new SecuritySettings.BotFilterSettings(true, 3, 500, 2_000, 60_000));
    InetAddress source = InetAddress.getByName("198.51.100.8");
    require(!filter.isBlocked(source), "start clean");
    filter.recordStatusPing(source);
    require(!filter.isBlocked(source), "status is legitimate");
    filter.recordSuspicious(source, "idle");
    filter.recordSuspicious(source, "idle");
    require(!filter.isBlocked(source), "below threshold");
    filter.recordSuspicious(source, "idle");
    require(filter.isBlocked(source), "blocked after threshold");
    filter.unblock(source);
    require(!filter.isBlocked(source), "manual unblock");
  }

  private static void channelGuard() {
    Map<String, SecuritySettings.ChannelAction> rules = new LinkedHashMap<>();
    rules.put("wdl:init", SecuritySettings.ChannelAction.DROP);
    rules.put("evil:kick", SecuritySettings.ChannelAction.KICK);
    rules.put("noise:log", SecuritySettings.ChannelAction.LOG);
    ChannelGuard guard = new ChannelGuard(new SecuritySettings.ChannelGuardSettings(true, SecuritySettings.ChannelAction.LOG, rules));
    require(guard.inspect("minecraft:brand", "Kyle") == ChannelGuard.Outcome.ALLOW, "brand allowed");
    require(guard.inspect("unknown:channel", "Kyle") == ChannelGuard.Outcome.ALLOW, "unknown allowed");
    require(guard.inspect("WDL:Init", "Kyle") == ChannelGuard.Outcome.DROP, "normalized drop");
    require(guard.inspect("evil:kick", "Kyle") == ChannelGuard.Outcome.KICK, "kick");
    require(guard.inspect("noise:log", "Kyle") == ChannelGuard.Outcome.ALLOW, "log still allows");
    ChannelGuard strict = new ChannelGuard(new SecuritySettings.ChannelGuardSettings(true, SecuritySettings.ChannelAction.DROP, rules));
    require(strict.inspect("unknown:channel", "Kyle") == ChannelGuard.Outcome.DROP, "default-action applies to unlisted channels");
    require(strict.inspect("noise:log", "Kyle") == ChannelGuard.Outcome.ALLOW, "a listed channel keeps its own action");
    ChannelGuard off = new ChannelGuard(new SecuritySettings.ChannelGuardSettings(false, SecuritySettings.ChannelAction.DROP, rules));
    require(off.inspect("wdl:init", "Kyle") == ChannelGuard.Outcome.ALLOW, "disabled allows");
  }

  private static void attackModeCommands() throws Exception {
    Path config = TempFiles.file("conduit-sec", ".toml");
    Files.writeString(config, """
        [listener]
        host="127.0.0.1"
        port=25565
        max-frame-bytes=64
        [forwarding]
        mode="none"
        [servers.lobby]
        host="127.0.0.1"
        port=1
        [routing]
        initial=["lobby"]
        fallback=["lobby"]
        [security.attack-mode]
        auto-trip-per-second=5
        """);
    var loaded = ConfigurationLoader.load(config);
    Path plugins = TempFiles.dir("conduit-plugins-sec");
    ConduitRuntime runtime = new ConduitRuntime(loaded, plugins, config.getParent());
    runtime.bindConfigPath(config);
    CoreCommands.register(runtime);
    AdminSource admin = new AdminSource("Op", "lobby", Set.of(
        Permissions.ATTACK, Permissions.CONDUIT_ADMIN, Permissions.INFO,
        Permissions.DIAGNOSTICS, Permissions.DOCTOR));
    require(runtime.security().throttle().effectiveMaxAttempts() == 40, "normal throttle");
    runtime.commandManager().dispatch(admin, "/conduit attack on");
    require(runtime.security().attackMode().isActive(), "attack on");
    require(runtime.security().throttle().effectiveMaxAttempts() == 8, "attack throttle");
    require(runtime.security().botFilter().effectiveThreshold() == 3, "attack bot threshold");
    admin.messages.clear();
    runtime.commandManager().dispatch(admin, "/conduit attack status");
    require(admin.messages.stream().anyMatch(line -> line.contains("ON") && line.contains("by command")), "status on, by command " + admin.messages);
    runtime.commandManager().dispatch(admin, "/conduit attack off");
    require(!runtime.security().attackMode().isActive(), "attack off");
    for (int i = 0; i < 6; i++) runtime.security().attackMode().recordConnection(i);
    admin.messages.clear();
    runtime.commandManager().dispatch(admin, "/conduit attack status");
    require(admin.messages.stream().anyMatch(line -> line.contains("ON") && line.contains("automatically")), "status says automatic " + admin.messages);
    runtime.commandManager().dispatch(admin, "/conduit attack off");
    require(runtime.security().throttle().effectiveMaxAttempts() == 40, "restored throttle");
    admin.messages.clear();
    runtime.commandManager().dispatch(admin, "/conduit doctor");
    require(admin.messages.stream().anyMatch(line -> line.contains("Connection throttle")), "doctor security");
    require(admin.messages.stream().noneMatch(line -> line.toLowerCase().contains("secret")), "no secrets");
    runtime.close();
  }

  private static void require(boolean condition, String message) {
    if (!condition) throw new AssertionError(message);
  }

  private static final class AdminSource implements CommandSource {
    private final String username;
    private final String backend;
    private final Set<String> permissions;
    private final List<String> messages = new ArrayList<>();
    private AdminSource(String username, String backend, Set<String> permissions) {
      this.username = username; this.backend = backend; this.permissions = permissions;
    }
    @Override public String username() { return username; }
    @Override public boolean hasPermission(String permission) { return permissions.contains(permission); }
    @Override public void sendMessage(String message) { messages.add(message); }
    @Override public String currentBackend() { return backend; }
  }
}
