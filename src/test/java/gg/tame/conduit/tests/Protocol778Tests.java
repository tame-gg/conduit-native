// SPDX-License-Identifier: GPL-3.0-or-later
package gg.tame.conduit.tests;

import static gg.tame.conduit.tests.NativeApiTests.packet;
import static gg.tame.conduit.tests.NativeApiTests.waitFor;

import gg.tame.conduit.auth.PlayerAuthenticator;
import gg.tame.conduit.command.CommandGraphs;
import gg.tame.conduit.config.AuthenticationMode;
import gg.tame.conduit.config.AuthenticationSettings;
import gg.tame.conduit.config.BackendServer;
import gg.tame.conduit.config.ForwardingMode;
import gg.tame.conduit.crypto.KeyAgreement;
import gg.tame.conduit.login.PlayerProfile;
import gg.tame.conduit.modded.FmlAddressMarkers;
import gg.tame.conduit.network.PacketTransport;
import gg.tame.conduit.protocol.CodecStatus;
import gg.tame.conduit.protocol.CompatibilityRegistry;
import gg.tame.conduit.protocol.ConnectionState;
import gg.tame.conduit.protocol.Handshake;
import gg.tame.conduit.protocol.JoinGame;
import gg.tame.conduit.protocol.MinecraftFrames;
import gg.tame.conduit.protocol.MinecraftInput;
import gg.tame.conduit.protocol.MinecraftOutput;
import gg.tame.conduit.protocol.PacketDirection;
import gg.tame.conduit.protocol.PacketKind;
import gg.tame.conduit.protocol.PlayPackets;
import gg.tame.conduit.protocol.ProtocolCatalog;
import gg.tame.conduit.protocol.ProtocolDefinition;
import gg.tame.conduit.protocol.ProtocolFamily;
import gg.tame.conduit.protocol.TranslationSupport;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.zip.Inflater;
import javax.crypto.Cipher;

/**
 * Minecraft 26.4 (protocol 778) and 26.4.1 (779), native.
 *
 * <p>The ids are from Mojang's own packet reports, and the key exchange is held to a vector made with
 * the 26.4 server's own classes, not with Conduit's. The mock client and backend do their compression
 * with their own framing code, so that neither shares an assumption with the proxy about when it starts.
 */
public final class Protocol778Tests {
  private static final ConnectionState LOGIN = ConnectionState.LOGIN;
  private static final ConnectionState CONFIG = ConnectionState.CONFIGURATION;
  private static final ConnectionState PLAY = ConnectionState.PLAY;
  private static final PacketDirection TO_CLIENT = PacketDirection.SERVER_TO_CLIENT;
  private static final PacketDirection TO_SERVER = PacketDirection.CLIENT_TO_SERVER;
  private static final HexFormat HEX = HexFormat.of();

  private Protocol778Tests() {}

  public static void main(String[] args) throws Exception {
    run();
  }

  public static void run() throws Exception {
    for (int number : new int[] {778, 779}) {
      identity(number);
      ids(ProtocolDefinition.forVersion(number));
      joinGame(ProtocolDefinition.forVersion(number));
      commandTree(ProtocolDefinition.forVersion(number));
      login(number, true, 256, 256);
      login(number, false, 256, -1);
      login(number, true, -1, 64);
    }
    keysMatchMojangs();
    aForgedSignatureIsRefusedInPlaintext();
    transferProperties();
    handshakeProperties();
    System.out.println("Protocol778Tests passed.");
  }

  private static void identity(int number) {
    require(ProtocolCatalog.findRelease(number == 778 ? "26.4" : "26.4.1").orElseThrow().protocol() == number, "release " + number);
    require(ProtocolFamily.ofProtocol(number) == ProtocolFamily.V26, number + " is in the 26 family");
    require(ProtocolDefinition.hasCodec(number), number + " has a packet table");
    require(ProtocolDefinition.codecStatus(number) == CodecStatus.DECLARED, number + "'s table is declared from the report");
    var direct = CompatibilityRegistry.resolve(number, number);
    require(direct.support() == TranslationSupport.DIRECT && direct.selectable(), number + " to itself is DIRECT");
  }

  private static void ids(ProtocolDefinition protocol) {
    // Login: what the encryption and compression packets carry changed, their ids did not.
    id(protocol, LOGIN, TO_CLIENT, PacketKind.LOGIN_ENCRYPTION_REQUEST, 0x01);
    id(protocol, LOGIN, TO_SERVER, PacketKind.LOGIN_ENCRYPTION_RESPONSE, 0x01);
    id(protocol, LOGIN, TO_CLIENT, PacketKind.LOGIN_SET_COMPRESSION, 0x03);
    id(protocol, LOGIN, TO_CLIENT, PacketKind.LOGIN_APPLY_OPTIONS, 0x06);
    id(protocol, LOGIN, TO_SERVER, PacketKind.LOGIN_OPTIONS_APPLIED, 0x05);
    id(protocol, LOGIN, TO_SERVER, PacketKind.LOGIN_ACKNOWLEDGED, 0x03);
    // Configuration kept every id Conduit reads.
    id(protocol, CONFIG, TO_CLIENT, PacketKind.CONFIGURATION_TRANSFER, 0x0C);
    id(protocol, CONFIG, TO_CLIENT, PacketKind.CONFIGURATION_KNOWN_PACKS, 0x0F);
    // Play, clientbound: add_entity_motion went in at 0x02.
    id(protocol, PLAY, TO_CLIENT, PacketKind.PLAY_BOSS_BAR, 0x0A);
    id(protocol, PLAY, TO_CLIENT, PacketKind.PLAY_DECLARE_COMMANDS, 0x11);
    id(protocol, PLAY, TO_CLIENT, PacketKind.PLAY_PLUGIN_MESSAGE, 0x19);
    id(protocol, PLAY, TO_CLIENT, PacketKind.PLAY_DELETE_MESSAGE, 0x20);
    id(protocol, PLAY, TO_CLIENT, PacketKind.PLAY_DISCONNECT, 0x21);
    id(protocol, PLAY, TO_CLIENT, PacketKind.PLAY_KEEP_ALIVE, 0x2E);
    id(protocol, PLAY, TO_CLIENT, PacketKind.PLAY_LOGIN, 0x33);
    id(protocol, PLAY, TO_CLIENT, PacketKind.PLAY_PLAYER_CHAT, 0x43);
    id(protocol, PLAY, TO_CLIENT, PacketKind.PLAY_PLAYER_INFO_UPDATE, 0x48);
    id(protocol, PLAY, TO_CLIENT, PacketKind.PLAY_START_CONFIGURATION, 0x79);
    id(protocol, PLAY, TO_CLIENT, PacketKind.PLAY_SYSTEM_CHAT, 0x7D);
    id(protocol, PLAY, TO_CLIENT, PacketKind.PLAY_TRANSFER, 0x85);
    id(protocol, PLAY, TO_CLIENT, PacketKind.PLAY_CLEAR_DIALOG, 0x8F);
    // Play, serverbound, did not move.
    id(protocol, PLAY, TO_SERVER, PacketKind.PLAY_KEEP_ALIVE, 0x1C);
    id(protocol, PLAY, TO_SERVER, PacketKind.PLAY_CHAT_COMMAND, 0x07);
    id(protocol, PLAY, TO_SERVER, PacketKind.PLAY_CONFIGURATION_ACKNOWLEDGED, 0x10);
  }

  /** 26.4 took the seed and the debug flag out of Join Game; the two flags at its end stayed there. */
  private static void joinGame(ProtocolDefinition protocol) throws IOException {
    PlayerProfile authenticated = new PlayerProfile(UUID.randomUUID(), "Joiner", List.of(), true);
    byte[] marked = JoinGame.markOnlineMode(protocol, PlayPackets.withId(0x33, new byte[] {0, 0, 0, 1, 0, 0}), authenticated);
    require(marked[marked.length - 2] == 1 && marked[marked.length - 1] == 0, "Join Game gets online mode");
  }

  /** Every shape of argument properties and suggestions 26.4 has, walked and merged into. */
  private static void commandTree(ProtocolDefinition protocol) throws Exception {
    byte[] none = {};
    byte[] flags = {0x01};
    Map<Integer, byte[]> arguments = new java.util.LinkedHashMap<>();
    arguments.put(4, none);                                                        // bool
    arguments.put(11, HEX.parseHex("01" + "3ff0000000000000"));                    // double, a minimum
    arguments.put(15, HEX.parseHex("03" + "3f800000" + "40000000"));               // float, both
    arguments.put(24, HEX.parseHex("02" + "7fffffff"));                            // integer, a maximum
    arguments.put(29, HEX.parseHex("03" + "0000000000000001" + "00000000000000ff")); // long, both
    arguments.put(58, HEX.parseHex("03" + "00000000" + "000000ff"));               // time, which used to have no maximum
    arguments.put(12, flags);                                                      // entity
    arguments.put(48, flags);                                                      // score_holder
    arguments.put(60, flags);                                                      // vec2
    arguments.put(61, flags);                                                      // vec3
    arguments.put(43, HEX.parseHex("03" + "613a62"));                              // resource, "a:b"
    arguments.put(32, new byte[] {(byte) 0x81, 0x01});                             // loot_table, a two-byte index
    arguments.put(41, HEX.parseHex("02" + "5c64" + "01" + "08" + "0002" + "6e6f")); // pattern "\d", message "no"
    arguments.put(20, none);                                                       // greedy string
    arguments.put(42, none);                                                       // quoted string
    arguments.put(62, none);                                                       // word
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    DataOutputStream out = new DataOutputStream(bytes);
    MinecraftOutput.varInt(out, protocol.id(PLAY, TO_CLIENT, PacketKind.PLAY_DECLARE_COMMANDS));
    int count = arguments.size() + 3;
    MinecraftOutput.varInt(out, count);
    out.writeByte(0);
    MinecraftOutput.varInt(out, 2);
    MinecraftOutput.varInt(out, 1);
    MinecraftOutput.varInt(out, count - 1);
    out.writeByte(0x01);
    MinecraftOutput.varInt(out, arguments.size());
    for (int child = 0; child < arguments.size(); child++) MinecraftOutput.varInt(out, child + 2);
    MinecraftOutput.string(out, "spawn");
    int suggestion = 0;
    for (var argument : arguments.entrySet()) {
      out.writeByte(0x02 | 0x04 | 0x10);
      MinecraftOutput.varInt(out, 0);
      MinecraftOutput.string(out, "arg" + argument.getKey());
      MinecraftOutput.varInt(out, argument.getKey());
      out.write(argument.getValue());
      int type = suggestion++ % 5;
      MinecraftOutput.varInt(out, type);
      if (type == 4) {
        MinecraftOutput.varInt(out, 2);
        MinecraftOutput.string(out, "one");
        MinecraftOutput.string(out, "two");
      }
    }
    out.writeByte(0x01 | 0x04);
    MinecraftOutput.varInt(out, 0);
    MinecraftOutput.string(out, "warp");
    MinecraftOutput.varInt(out, 0);
    byte[] backend = bytes.toByteArray();
    require(List.of("spawn", "warp").equals(CommandGraphs.rootNames(protocol, backend)),
        "the backend's commands are read past every argument, got " + CommandGraphs.rootNames(protocol, backend));

    byte[] merged = CommandGraphs.mergeProxyCommands(protocol, backend, List.of("lobby"));
    List<String> roots = CommandGraphs.rootNames(protocol, merged);
    require(roots != null && roots.containsAll(List.of("spawn", "warp", "alert", "find", "server", "lobby")), "merged tree reads back, got " + roots);
    // The proxy's own arguments, byte for byte: /alert <message> takes the rest of the line, /find <player>
    // one word the server is asked about. Neither has a width after it, and ask_server is an index.
    require(contains(merged, HEX.parseHex("0600" + "07" + "6d657373616765" + "14")), "message is a greedy string");
    require(contains(merged, HEX.parseHex("1600" + "06" + "706c61796572" + "3e" + "00")), "player is a word with ask_server");
    require(!contains(merged, "ask_server".getBytes(java.nio.charset.StandardCharsets.UTF_8)), "no suggestion type is written by name");
  }

  /** The exchange as Mojang's 26.4 classes work it out for these two key pairs. */
  private static void keysMatchMojangs() throws Exception {
    KeyPair server = pair("ce76e584f53d25980e7a0bddf7ab1caa7c7d3748c93442066d54b602e916972b", "584ab94bbed2c8fde734a65c3c4a773dd156444a5a24b3bea86b400579b51b1b");
    KeyPair client = pair("433973d1a2d6b616c2cd6a514369d69dc4123f69a09c6f2d1c54fac20cc929d4", "b47f24e35d1e27136933a0367e6292ceab016236abe03ae61d0805457e3cf324");
    long salt = 0x0102030405060708L;
    KeyAgreement ours = KeyAgreement.asServer(server, "server", client.getPublic(), "Player", 778, salt, true);
    KeyAgreement theirs = KeyAgreement.asClient(client, "Player", server.getPublic(), "server", 778, salt, true);
    for (KeyAgreement side : List.of(ours, theirs)) {
      require(HEX.formatHex(side.signature()).equals("bbaa40761edb0784cb7dd532b2edd0878ee2cae1c9518a8b8fd72180a405b3ad"), "signature");
      require(side.sessionServerId().equals("8GB224NQMGTI7RE8R94IQD7UA3HO4ACPUG0TL7RI"), "session id " + side.sessionServerId());
      require(HEX.formatHex(side.serverToClient(Cipher.ENCRYPT_MODE).update(new byte[24]))
          .equals("10479c381108302bfa2159a80dc387bf9b4faa8ba2ed86e8"), "clientbound stream");
      require(HEX.formatHex(side.clientToServer(Cipher.ENCRYPT_MODE).update(new byte[24]))
          .equals("a1560044bf2c7992ae4c74d9102690cbbe5194b882670efd"), "serverbound stream");
    }
    // Everything the two ends have to agree on is in the signature.
    for (KeyAgreement other : List.of(
        KeyAgreement.asServer(server, "server", client.getPublic(), "Player", 779, salt, true),
        KeyAgreement.asServer(server, "server", client.getPublic(), "Player", 778, salt + 1, true),
        KeyAgreement.asServer(server, "server", client.getPublic(), "Player", 778, salt, false),
        KeyAgreement.asServer(server, "server", client.getPublic(), "player", 778, salt, true))) {
      require(!Arrays.equals(other.signature(), ours.signature()), "a different login signs differently");
    }
    boolean refused = false;
    try { KeyAgreement.decode(java.security.KeyPairGenerator.getInstance("X448").generateKeyPair().getPublic().getEncoded()); }
    catch (java.security.GeneralSecurityException expected) { refused = true; }
    require(refused, "a key of another curve is refused");
  }

  /**
   * A whole join, either link compressed or not: the key exchange when online, Login Success saying
   * what the proxy's link does rather than the backend's, and, when that is compression, nothing after
   * it until the client has acknowledged it and the compressed format from there on.
   */
  private static void login(int number, boolean online, int threshold, int backendThreshold) throws Exception {
    ProtocolDefinition protocol = ProtocolDefinition.forVersion(number);
    String what = number + (online ? " online" : " offline") + ", thresholds " + threshold + " and " + backendThreshold;
    PlayerAuthenticator sessions = online ? new LoginFlowTests.CountingAuthenticator() : null;
    AuthenticationSettings auth = online
        ? new AuthenticationSettings(AuthenticationMode.ONLINE, "http://127.0.0.1:1/unused", 1000) : AuthenticationSettings.offline();
    try (Backend backend = new Backend(protocol, backendThreshold);
         LoginFlowTests.Proxy proxy = new LoginFlowTests.Proxy(List.of(backend.server()), auth, sessions, null, ForwardingMode.NONE, Optional.empty(), threshold);
         Client client = new Client(proxy.port(), protocol, "Keyed")) {
      if (online) client.encrypt(false);
      client.login(what, threshold);
      byte[] join = client.until(PLAY, PacketKind.PLAY_LOGIN);
      require(join[join.length - 2] == (online ? 1 : 0), what + ": Join Game's online mode");
      byte[] large = client.until(PLAY, PacketKind.PLAY_SYSTEM_CHAT);
      require(Arrays.equals(large, backend.large()), what + ": a large packet arrives unchanged");
      require(backend.acknowledged.poll(5, TimeUnit.SECONDS) != null, what + ": the backend's login was acknowledged");
      require(backend.failure == null, what + ": backend " + backend.failure);
    }
  }

  private static void aForgedSignatureIsRefusedInPlaintext() throws Exception {
    ProtocolDefinition protocol = ProtocolDefinition.forVersion(778);
    LoginFlowTests.CountingAuthenticator sessions = new LoginFlowTests.CountingAuthenticator();
    try (Backend backend = new Backend(protocol, -1);
         LoginFlowTests.Proxy proxy = new LoginFlowTests.Proxy(List.of(backend.server()),
             new AuthenticationSettings(AuthenticationMode.ONLINE, "http://127.0.0.1:1/unused", 1000), sessions, null, ForwardingMode.NONE, Optional.empty());
         Client client = new Client(proxy.port(), protocol, "Forger")) {
      client.encrypt(true);
      byte[] refusal = client.transport.read(1 << 20);
      require(protocol.is(LOGIN, TO_CLIENT, PlayPackets.packetId(refusal), PacketKind.LOGIN_DISCONNECT), "a readable Login Disconnect");
      require(sessions.verified.get() == 0, "and the session service was never asked");
    }
  }

  private static void transferProperties() throws Exception {
    ProtocolDefinition protocol = ProtocolDefinition.forVersion(778);
    try (Backend backend = new Backend(protocol, 64);
         LoginFlowTests.Proxy proxy = new LoginFlowTests.Proxy(List.of(backend.server()), AuthenticationSettings.offline(), null, null, ForwardingMode.NONE, Optional.empty());
         Client client = new Client(proxy.port(), protocol, "Hopper")) {
      proxy.recorder.hook = event -> {
        if (event instanceof gg.tame.conduit.api.event.player.PlayerTransferEvent transfer && transfer.host().equals("old.example")) {
          transfer.setTarget("new.example", 25580);
        }
      };
      client.login("transfer", -1);
      client.until(PLAY, PacketKind.PLAY_LOGIN);
      require(waitFor(() -> proxy.runtime.player("Hopper").map(player -> player.connectionState().equals("PLAY")).orElse(false), 10_000), "playing");
      require(proxy.runtime.player("Hopper").orElseThrow().transferToHost("lobby.example", 25570), "sent");
      require(Arrays.equals(client.until(PLAY, PacketKind.PLAY_TRANSFER), transfer(protocol, "lobby.example", 25570, Map.of())),
          "a plugin's transfer ends with an empty map");
      backend.send(transfer(protocol, "backend.example", 25590, Map.of("party", "7")));
      require(Arrays.equals(client.until(PLAY, PacketKind.PLAY_TRANSFER), transfer(protocol, "backend.example", 25590, Map.of("party", "7"))),
          "a backend's transfer arrives as it was sent");
      backend.send(transfer(protocol, "old.example", 25591, Map.of("party", "7")));
      require(Arrays.equals(client.until(PLAY, PacketKind.PLAY_TRANSFER), transfer(protocol, "new.example", 25580, Map.of("party", "7"))),
          "a redirected one keeps its properties");
    }
  }

  private static byte[] transfer(ProtocolDefinition protocol, String host, int port, Map<String, String> properties) throws IOException {
    return packet(protocol.id(PLAY, TO_CLIENT, PacketKind.PLAY_TRANSFER), output -> {
      MinecraftOutput.string(output, host);
      MinecraftOutput.varInt(output, port);
      MinecraftOutput.varInt(output, properties.size());
      for (var property : properties.entrySet()) {
        MinecraftOutput.string(output, property.getKey());
        MinecraftOutput.string(output, property.getValue());
      }
    });
  }

  private static void handshakeProperties() throws Exception {
    String longHost = "play.example?party=" + "7".repeat(900);
    Handshake decoded = Handshake.decode(new Handshake(778, longHost, 25565, Handshake.TRANSFER).encode());
    require(decoded.requestedHost().equals(longHost), "the field is kept as the client wrote it");
    require(decoded.virtualHost().getHostString().equals("play.example"), "the host it names is only the host");
    boolean refused = false;
    try { Handshake.decode(new Handshake(777, longHost, 25565, Handshake.TRANSFER).encode()); } catch (IOException expected) { refused = true; }
    require(refused, "a 26.3 client's field is still held to 255");
    for (String marked : List.of("play.example?party=7\0FML3\0", "play.example\0FML3\0?party=7")) {
      var parsed = FmlAddressMarkers.parse(marked);
      require(parsed.cleanHost().equals("play.example") && parsed.marker() == FmlAddressMarkers.MarkerKind.FML3, "a marker survives properties on either side");
    }
    require(FmlAddressMarkers.parse(longHost).equals(FmlAddressMarkers.parse("play.example")), "forced hosts and the status list see the host");
  }

  /** A client that does what the vanilla one does, in the order it does it. */
  private static final class Client implements AutoCloseable {
    private final ProtocolDefinition protocol;
    private final String name;
    private final Socket socket;
    private PacketTransport transport;
    private ConnectionState state = LOGIN;
    private boolean compressed;

    Client(int port, ProtocolDefinition protocol, String name) throws Exception {
      this.protocol = protocol;
      this.name = name;
      socket = new Socket("127.0.0.1", port);
      socket.setSoTimeout(15_000);
      transport = new PacketTransport(socket.getInputStream(), socket.getOutputStream());
      transport.write(new Handshake(protocol.version().number(), "localhost?party=7", 25565, 2).encode());
      UUID uuid = gg.tame.conduit.login.LoginStart.offlineUuid(name);
      transport.write(packet(protocol.id(LOGIN, TO_SERVER, PacketKind.LOGIN_START), output -> {
        MinecraftOutput.string(output, name);
        output.writeLong(uuid.getMostSignificantBits()); output.writeLong(uuid.getLeastSignificantBits());
      }));
    }

    void encrypt(boolean forge) throws Exception {
      long salt;
      String serverName;
      byte[] serverKey;
      try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(transport.read(4096)))) {
        require(MinecraftInput.varInt(input) == 1, "key request");
        salt = input.readLong();
        serverName = MinecraftInput.string(input, 20);
        serverKey = MinecraftInput.bytes(input, 384);
        require(input.readBoolean() && input.available() == 0, "asks to authenticate, and ends there");
      }
      KeyPair keys = KeyAgreement.generate();
      KeyAgreement agreed = KeyAgreement.asClient(keys, name, KeyAgreement.decode(serverKey), serverName, protocol.version().number(), salt, true);
      byte[] signature = agreed.signature();
      if (forge) signature[0] ^= 1;
      transport.write(packet(1, output -> { MinecraftOutput.bytes(output, keys.getPublic().getEncoded()); output.write(signature); }));
      if (forge) return;
      require(Arrays.equals(transport.read(4096), new byte[] {0x06, 0x01}), "Apply Options says encryption, in plaintext");
      transport.write(new byte[] {0x05});
      transport.enableEncryption(agreed.serverToClient(Cipher.DECRYPT_MODE), agreed.clientToServer(Cipher.ENCRYPT_MODE));
    }

    void login(String what, int threshold) throws Exception {
      compressed = threshold >= 0;
      if (compressed) {
        byte[] announced = transport.read(4096);
        require(Arrays.equals(announced, packet(0x03, output -> MinecraftOutput.varInt(output, threshold))),
            what + ": Set Compression first, got " + HEX.formatHex(announced));
      }
      byte[] success = transport.read(1 << 20);
      require(success[0] == 0x02, what + ": Login Success still in the plain format");
      require(success[success.length - 1] == (compressed ? 2 : 0), what + ": its options say what this link does, got " + success[success.length - 1]);
      if (compressed) {
        // The backend has been configuring for a while by now. What it sent must not have been passed
        // on: the client could not tell which format it was in. Without compression there is only one.
        socket.setSoTimeout(300);
        boolean silent = false;
        try { transport.read(1 << 20); } catch (SocketTimeoutException quiet) { silent = true; }
        require(silent, what + ": nothing follows Login Success before it is acknowledged");
        socket.setSoTimeout(15_000);
      }
      transport.write(PlayPackets.loginAcknowledged(protocol));
      state = CONFIG;
    }

    /** Reads on, finishing Configuration on the way, to the next packet of {@code kind}. */
    byte[] until(ConnectionState wanted, PacketKind kind) throws Exception {
      while (true) {
        byte[] packet = transport.read(1 << 21);
        if (compressed) packet = inflate(packet);
        int id = PlayPackets.packetId(packet);
        if (state == wanted && protocol.is(state, TO_CLIENT, id, kind)) return packet;
        if (state == CONFIG && protocol.is(state, TO_CLIENT, id, PacketKind.CONFIGURATION_FINISH)) {
          byte[] finish = {(byte) protocol.id(CONFIG, TO_SERVER, PacketKind.CONFIGURATION_FINISH)};
          transport.write(compressed ? new byte[] {0, finish[0]} : finish);
          state = PLAY;
        }
      }
    }

    @Override public void close() throws IOException { socket.close(); }
  }

  /** A backend that starts compressing when its Login Success is acknowledged, as a 26.4 server does. */
  private static final class Backend implements AutoCloseable {
    private final ProtocolDefinition protocol;
    private final int threshold;
    private final ServerSocket listener = new ServerSocket(0);
    private final LinkedBlockingQueue<Boolean> acknowledged = new LinkedBlockingQueue<>();
    private volatile Socket playing;
    private volatile Throwable failure;

    Backend(ProtocolDefinition protocol, int threshold) throws IOException {
      this.protocol = protocol;
      this.threshold = threshold;
      Thread.ofPlatform().daemon().name("backend778").start(() -> {
        while (!listener.isClosed()) {
          try (Socket socket = listener.accept()) { serve(socket); }
          catch (IOException ended) { }
          catch (Throwable wrong) { failure = wrong; }
        }
      });
    }

    BackendServer server() { return new BackendServer("lobby", new InetSocketAddress("127.0.0.1", listener.getLocalPort())); }
    byte[] large() throws IOException {
      return packet(protocol.id(PLAY, TO_CLIENT, PacketKind.PLAY_SYSTEM_CHAT), output -> output.write(new byte[5000]));
    }

    private void serve(Socket socket) throws Exception {
      InputStream in = socket.getInputStream();
      if (Handshake.decode(MinecraftFrames.read(in, 4096)).nextState() != 2) {
        MinecraftFrames.read(in, 4096);
        MinecraftFrames.write(socket.getOutputStream(), packet(0, output -> MinecraftOutput.string(output,
            "{\"version\":{\"name\":\"x\",\"protocol\":" + protocol.version().number() + "},\"players\":{\"max\":1,\"online\":0},\"description\":\"\"}")));
        return;
      }
      DataInputStream start = new DataInputStream(new ByteArrayInputStream(MinecraftFrames.read(in, 4096)));
      MinecraftInput.varInt(start);
      String name = MinecraftInput.string(start, 16);
      UUID uuid = new UUID(start.readLong(), start.readLong());
      if (threshold >= 0) MinecraftFrames.write(socket.getOutputStream(), new byte[] {0x03, (byte) (threshold | 0x80), (byte) (threshold >> 7)});
      MinecraftFrames.write(socket.getOutputStream(), packet(0x02, output -> {
        output.writeLong(uuid.getMostSignificantBits()); output.writeLong(uuid.getLeastSignificantBits());
        MinecraftOutput.string(output, name); MinecraftOutput.varInt(output, 0);
        output.writeLong(1); output.writeLong(2);
        output.writeByte(threshold >= 0 ? 2 : 0);
      }));
      require(Arrays.equals(MinecraftFrames.read(in, 4096), new byte[] {0x03}), "Login Acknowledged comes in the plain format");
      acknowledged.add(true);
      playing = socket;
      send(new byte[] {0x03});
      byte[] packet;
      do packet = read(in); while (packet[0] != 0x03);
      send(packet(protocol.id(PLAY, TO_CLIENT, PacketKind.PLAY_LOGIN), output -> output.write(new byte[] {0, 0, 0, 1, 0, 0, 0})));
      send(large());
      while (true) read(in);
    }

    private byte[] read(InputStream in) throws Exception {
      byte[] frame = MinecraftFrames.read(in, 1 << 20);
      return threshold < 0 ? frame : inflate(frame);
    }

    synchronized void send(byte[] packet) throws Exception {
      ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      if (threshold >= 0) {
        boolean deflated = packet.length >= threshold;
        MinecraftOutput.varInt(new DataOutputStream(bytes), deflated ? packet.length : 0);
        if (deflated) {
          var deflater = new java.util.zip.DeflaterOutputStream(bytes);
          deflater.write(packet);
          deflater.finish();
        } else bytes.write(packet);
      } else bytes.write(packet);
      MinecraftFrames.write(playing.getOutputStream(), bytes.toByteArray());
    }

    @Override public void close() throws IOException {
      listener.close();
      if (playing != null) playing.close();
    }
  }

  private static byte[] inflate(byte[] frame) throws Exception {
    DataInputStream in = new DataInputStream(new ByteArrayInputStream(frame));
    int length = MinecraftInput.varInt(in);
    byte[] rest = in.readAllBytes();
    if (length == 0) return rest;
    Inflater inflater = new Inflater();
    inflater.setInput(rest);
    byte[] packet = new byte[length];
    require(inflater.inflate(packet) == length, "zlib body inflates to its declared length");
    inflater.end();
    return packet;
  }

  private static KeyPair pair(String privateKey, String publicKey) throws Exception {
    KeyFactory keys = KeyFactory.getInstance("X25519");
    return new KeyPair(keys.generatePublic(new X509EncodedKeySpec(HEX.parseHex("302a300506032b656e032100" + publicKey))),
        keys.generatePrivate(new PKCS8EncodedKeySpec(HEX.parseHex("302e020100300506032b656e04220420" + privateKey))));
  }

  private static boolean contains(byte[] all, byte[] part) { return HEX.formatHex(all).contains(HEX.formatHex(part)); }

  private static void id(ProtocolDefinition protocol, ConnectionState state, PacketDirection direction, PacketKind kind, int expected) {
    int actual = protocol.id(state, direction, kind);
    require(actual == expected, protocol.version().number() + " " + state + "/" + direction + " " + kind + " = 0x"
        + Integer.toHexString(expected) + ", got 0x" + Integer.toHexString(actual));
  }

  private static void require(boolean condition, String message) {
    if (!condition) throw new AssertionError(message);
  }
}
