// SPDX-License-Identifier: GPL-3.0-or-later
package gg.tame.conduit.login;

import gg.tame.conduit.crypto.KeyAgreement;
import gg.tame.conduit.protocol.ConnectionState;
import gg.tame.conduit.protocol.MinecraftInput;
import gg.tame.conduit.protocol.MinecraftOutput;
import gg.tame.conduit.protocol.PacketDirection;
import gg.tame.conduit.protocol.PacketKind;
import gg.tame.conduit.protocol.ProtocolDefinition;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;

/**
 * One client's encryption exchange from 26.4 on, which {@link EncryptionHandshake} does for every
 * release before it.
 *
 * <p>The two packets keep their ids and nothing else: a salt and an X25519 public key go out, and the
 * client's own key and its signature over the whole exchange come back. The other difference is when
 * encryption starts. It used to be on as soon as the client had answered; now the answer, the refusal
 * that may follow it and two more packets are plaintext -- Apply Options, and the client's Options
 * Applied, which is the last thing either end sends before both switch.
 */
public final class KeyExchangeHandshake {
  /** The name a vanilla server goes by, which is part of what both ends derive the keys from. */
  public static final String SERVER_NAME = "server";
  /** The options byte's bits, in Apply Options and at the end of Login Success. */
  public static final int OPTION_ENCRYPTION = 1;
  public static final int OPTION_COMPRESSION = 2;
  private static final int MAX_KEY_BYTES = 384;

  private final ProtocolDefinition protocol;
  private final String username;
  private final KeyPair keys = KeyAgreement.generate();
  private final long salt = new SecureRandom().nextLong();

  /** {@code username} as the client's Login Start wrote it: the client signs with that name. */
  public KeyExchangeHandshake(ProtocolDefinition protocol, String username) {
    this.protocol = protocol;
    this.username = username;
  }

  public byte[] request() throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (DataOutputStream output = new DataOutputStream(bytes)) {
      MinecraftOutput.varInt(output, protocol.id(ConnectionState.LOGIN, PacketDirection.SERVER_TO_CLIENT, PacketKind.LOGIN_ENCRYPTION_REQUEST));
      output.writeLong(salt);
      MinecraftOutput.string(output, SERVER_NAME);
      MinecraftOutput.bytes(output, keys.getPublic().getEncoded());
      output.writeBoolean(true);
    }
    return bytes.toByteArray();
  }

  /** The keys this login agreed on. Throws when the client's signature is not over the same exchange. */
  public KeyAgreement accept(byte[] packet) throws IOException, GeneralSecurityException {
    byte[] encodedKey;
    byte[] signature = new byte[KeyAgreement.SIGNATURE_BYTES];
    try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(packet))) {
      int id = MinecraftInput.varInt(input);
      if (!protocol.is(ConnectionState.LOGIN, PacketDirection.CLIENT_TO_SERVER, id, PacketKind.LOGIN_ENCRYPTION_RESPONSE)) {
        throw new IOException("expected encryption response");
      }
      encodedKey = MinecraftInput.bytes(input, MAX_KEY_BYTES);
      input.readFully(signature);
      if (input.available() != 0) throw new IOException("encryption response contains trailing data");
    }
    PublicKey client = KeyAgreement.decode(encodedKey);
    KeyAgreement agreed = KeyAgreement.asServer(keys, SERVER_NAME, client, username, protocol.version().number(), salt, true);
    if (!MessageDigest.isEqual(agreed.signature(), signature)) throw new GeneralSecurityException("invalid key signature");
    return agreed;
  }

  /** Tells the client to switch encryption on. Its answer is still plaintext. */
  public byte[] applyEncryption() throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream(2);
    try (DataOutputStream output = new DataOutputStream(bytes)) {
      MinecraftOutput.varInt(output, protocol.id(ConnectionState.LOGIN, PacketDirection.SERVER_TO_CLIENT, PacketKind.LOGIN_APPLY_OPTIONS));
      output.writeByte(OPTION_ENCRYPTION);
    }
    return bytes.toByteArray();
  }

  public void requireApplied(byte[] packet) throws IOException {
    try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(packet))) {
      int id = MinecraftInput.varInt(input);
      if (!protocol.is(ConnectionState.LOGIN, PacketDirection.CLIENT_TO_SERVER, id, PacketKind.LOGIN_OPTIONS_APPLIED)
          || input.available() != 0) {
        throw new IOException("expected the client to confirm encryption, got login packet id " + id);
      }
    }
  }
}
