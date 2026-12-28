// SPDX-License-Identifier: GPL-3.0-or-later
package gg.tame.conduit.crypto;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.interfaces.XECPublicKey;
import java.security.spec.NamedParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Random;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The session keys a 26.4 login agrees on, which replaced sending an RSA-encrypted secret.
 *
 * <p>Both ends generate an X25519 pair and exchange public keys. HKDF-SHA256 over the shared secret
 * gives four keys: one AES key per direction, one that signs the exchange so neither side's key can
 * have been replaced on the way, and one whose digest is what the session service is asked about.
 * The names, protocol number, salt and authentication flag both ends believe in go into the keys or
 * the signature, so a login that disagrees on any of them fails here rather than later.
 *
 * <p>The server is always side A and the client side B, whichever of the two this object stands for.
 */
public final class KeyAgreement {
  /** The raw length of the client's signature, which its packet carries with no length ahead of it. */
  public static final int SIGNATURE_BYTES = 32;
  private static final byte SEPARATOR = '+';
  private static final int STREAM_KEY_BYTES = 16;
  private static final int DIGEST_BYTES = 32;
  /** Follows the login's own salt in HKDF's extract step; a constant of the protocol. */
  private static final long[] SALT = {3195254534265565831L, 8302438179253405948L, 6794457759077931664L};
  /** RFC 4648's extended-hex alphabet, which is what the session service's id is written in. */
  private static final char[] BASE32_HEX = "0123456789ABCDEFGHIJKLMNOPQRSTUV".toCharArray();
  /** 200 bits: whole Base32 characters, so there is never any padding. */
  private static final int SESSION_ID_BYTES = 25;

  private final byte[] serverToClientKey;
  private final byte[] clientToServerKey;
  private final byte[] signature;
  private final String sessionServerId;
  private final byte[] serverToClientIv = new byte[STREAM_KEY_BYTES];
  private final byte[] clientToServerIv = new byte[STREAM_KEY_BYTES];

  private KeyAgreement(byte[] secret, PublicKey server, String serverName, PublicKey client, String clientName,
                       int protocol, long salt, boolean authenticate) throws GeneralSecurityException {
    ByteBuffer extractSalt = ByteBuffer.allocate(Long.BYTES * (1 + SALT.length)).putLong(salt);
    for (long part : SALT) extractSalt.putLong(part);
    byte[] pseudorandom = hmac(extractSalt.array(), secret);
    String names = "a=" + serverName + ";b=" + clientName;
    String connection = names + ";protocol=" + protocol;
    this.serverToClientKey = expand(pseudorandom, "a_to_b;" + connection, STREAM_KEY_BYTES);
    this.clientToServerKey = expand(pseudorandom, "b_to_a;" + connection, STREAM_KEY_BYTES);
    byte[] authenticateKey = expand(pseudorandom, "authenticate;" + names, DIGEST_BYTES);
    byte[] verifyKey = expand(pseudorandom, "verify;" + names, DIGEST_BYTES);
    this.signature = hmac(verifyKey, joined(
        ByteBuffer.allocate(Integer.BYTES).putInt(protocol).array(),
        ByteBuffer.allocate(Long.BYTES).putLong(salt).array(),
        new byte[] {(byte) (authenticate ? 1 : 2)},
        serverName.getBytes(StandardCharsets.UTF_8), server.getEncoded(),
        clientName.getBytes(StandardCharsets.UTF_8), client.getEncoded()));
    this.sessionServerId = base32Hex(Arrays.copyOf(
        hmac(authenticateKey, joined(server.getEncoded(), client.getEncoded())), SESSION_ID_BYTES));
    // Not a source of secrecy and not meant as one: both ends seed the same generator with the
    // signature so that neither has to send an IV. The generator is part of the protocol.
    Random ivs = new Random(Arrays.hashCode(signature));
    ivs.nextBytes(serverToClientIv);
    ivs.nextBytes(clientToServerIv);
  }

  public static KeyPair generate() {
    try {
      KeyPairGenerator generator = KeyPairGenerator.getInstance("X25519");
      return generator.generateKeyPair();
    } catch (GeneralSecurityException exception) { throw new IllegalStateException("X25519 unavailable", exception); }
  }

  /** Reads a peer's X.509 public key, refusing anything that is not an X25519 one. */
  public static PublicKey decode(byte[] encoded) throws GeneralSecurityException {
    PublicKey key = KeyFactory.getInstance("XDH").generatePublic(new X509EncodedKeySpec(encoded));
    if (!(key instanceof XECPublicKey xec) || !(xec.getParams() instanceof NamedParameterSpec named)
        || !NamedParameterSpec.X25519.getName().equals(named.getName())) {
      throw new GeneralSecurityException("not an X25519 public key");
    }
    return key;
  }

  /** The keys as the server of a login derives them, from its own pair and the client's public key. */
  public static KeyAgreement asServer(KeyPair server, String serverName, PublicKey client, String clientName,
                                      int protocol, long salt, boolean authenticate) throws GeneralSecurityException {
    return new KeyAgreement(secret(server, client), server.getPublic(), serverName, client, clientName, protocol, salt, authenticate);
  }

  /** The keys as the client of a login derives them. */
  public static KeyAgreement asClient(KeyPair client, String clientName, PublicKey server, String serverName,
                                      int protocol, long salt, boolean authenticate) throws GeneralSecurityException {
    return new KeyAgreement(secret(client, server), server, serverName, client.getPublic(), clientName, protocol, salt, authenticate);
  }

  /** What the client signs the exchange with, and the server checks it against. */
  public byte[] signature() { return signature.clone(); }
  /** What the session service is told the client joined, and is asked whether it did. */
  public String sessionServerId() { return sessionServerId; }
  /** The clientbound stream, for {@link Cipher#ENCRYPT_MODE} on the server or {@link Cipher#DECRYPT_MODE} on the client. */
  public Cipher serverToClient(int mode) { return AesCfb8.cipher(mode, serverToClientKey, serverToClientIv); }
  /** The serverbound stream, the other way round. */
  public Cipher clientToServer(int mode) { return AesCfb8.cipher(mode, clientToServerKey, clientToServerIv); }

  private static byte[] secret(KeyPair own, PublicKey peer) throws GeneralSecurityException {
    javax.crypto.KeyAgreement agreement = javax.crypto.KeyAgreement.getInstance("X25519");
    agreement.init(own.getPrivate());
    agreement.doPhase(peer, true);
    return agreement.generateSecret();
  }

  /** HKDF-Expand (RFC 5869). Written out because the JDK's own KDF API is newer than Java 21. */
  private static byte[] expand(byte[] pseudorandom, String info, int length) throws GeneralSecurityException {
    byte[] label = info.getBytes(StandardCharsets.UTF_8);
    byte[] output = new byte[length];
    byte[] block = new byte[0];
    int written = 0;
    for (int counter = 1; written < length; counter++) {
      ByteBuffer input = ByteBuffer.allocate(block.length + label.length + 1).put(block).put(label).put((byte) counter);
      block = hmac(pseudorandom, input.array());
      int taken = Math.min(block.length, length - written);
      System.arraycopy(block, 0, output, written, taken);
      written += taken;
    }
    return output;
  }

  private static byte[] hmac(byte[] key, byte[] data) throws GeneralSecurityException {
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(key, "HmacSHA256"));
    return mac.doFinal(data);
  }

  private static byte[] joined(byte[]... parts) {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try {
      for (int index = 0; index < parts.length; index++) {
        if (index > 0) bytes.write(SEPARATOR);
        bytes.write(parts[index]);
      }
    } catch (IOException impossible) { throw new IllegalStateException(impossible); }
    return bytes.toByteArray();
  }

  private static String base32Hex(byte[] data) {
    StringBuilder text = new StringBuilder(data.length * 8 / 5);
    int buffer = 0;
    int bits = 0;
    for (byte value : data) {
      buffer = buffer << 8 | (value & 0xFF);
      bits += 8;
      while (bits >= 5) {
        bits -= 5;
        text.append(BASE32_HEX[buffer >> bits & 31]);
      }
    }
    return text.toString();
  }
}
