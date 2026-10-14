// SPDX-License-Identifier: GPL-3.0-or-later
package gg.tame.conduit.config;

/**
 * How players are identified. {@code kickExistingPlayers}: a login of a player who is already
 * connected ends the existing session and goes ahead, instead of being refused. Off by default: in
 * offline mode it would let anyone who types a name kick the player using it.
 */
public record AuthenticationSettings(AuthenticationMode mode, String sessionUrl, int timeoutMillis, boolean kickExistingPlayers) {
  public static final String DEFAULT_SESSION_URL = "https://sessionserver.mojang.com/session/minecraft/hasJoined";
  public AuthenticationSettings {
    if (sessionUrl == null || sessionUrl.isBlank()) throw new IllegalArgumentException("authentication.session-url is required");
    if (mode == AuthenticationMode.ONLINE && !secure(sessionUrl)) {
      throw new IllegalArgumentException("authentication.session-url must use HTTPS");
    }
    if (timeoutMillis < 100 || timeoutMillis > 60_000) throw new IllegalArgumentException("authentication.timeout-millis must be 100..60000");
  }
  /** Whether the session URL may carry an online-mode check: HTTPS, or a loopback address. */
  public boolean sessionUrlSecure() { return secure(sessionUrl); }
  private static boolean secure(String url) {
    // Parsed, not prefix-matched: "http://localhost.evil.example" and "http://127.0.0.1@evil" both
    // began with an allowed prefix while sending the check in the clear to another host.
    java.net.URI uri;
    try { uri = new java.net.URI(url); } catch (java.net.URISyntaxException malformed) { return false; }
    String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
    if (scheme.equals("https")) return uri.getHost() != null;
    if (!scheme.equals("http") || uri.getRawUserInfo() != null) return false;
    String host = uri.getHost();
    return "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "[::1]".equals(host) || "::1".equals(host);
  }
  public AuthenticationSettings(AuthenticationMode mode, String sessionUrl, int timeoutMillis) {
    this(mode, sessionUrl, timeoutMillis, false);
  }
  public static AuthenticationSettings offline() {
    return new AuthenticationSettings(AuthenticationMode.OFFLINE, DEFAULT_SESSION_URL, 5_000);
  }
}
