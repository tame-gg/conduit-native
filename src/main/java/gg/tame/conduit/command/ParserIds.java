// SPDX-License-Identifier: GPL-3.0-or-later
package gg.tame.conduit.command;

import gg.tame.conduit.api.command.CommandSyntax;
import gg.tame.conduit.protocol.MinecraftInput;
import gg.tame.conduit.protocol.MinecraftOutput;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/**
 * How a release names an argument node's parser, and how its numbering lines up with the one
 * {@link ArgumentProperties} reads property payloads by.
 *
 * <p>Four shapes have existed:
 *
 * <ul>
 *   <li>1.13 to 1.18.2 write an identifier string, such as {@code brigadier:string}.
 *   <li>1.19 to 26.3 write an index into the registry vanilla builds, where
 *       {@code brigadier:string} is 5.
 *   <li>A release removing {@code brigadier:float} from that registry would move every index
 *       above {@code brigadier:bool} down by one, making {@code brigadier:string} 4. No protocol
 *       Conduit has seen on the wire does this -- see {@link #FLOAT_REMOVED}.
 *   <li>26.4 sorted the registry by name, gave each of the three kinds of string a parser of its own
 *       in place of {@code brigadier:string} and its width, and made the suggestion type an index too.
 * </ul>
 *
 * <p>This matters because a parser decides how many bytes of properties follow it. Read with the
 * wrong numbering, an argument node consumes the wrong length and every byte after it is
 * misinterpreted -- which is why the merge path deliberately copies a backend's nodes without
 * decoding them, and why anything Conduit does decode has to say which release wrote it.
 */
public enum ParserIds {
  /** 1.13 to 1.18.2: the parser is an identifier string. */
  IDENTIFIER,
  /** 1.19 to 26.3: a registry index, the numbering {@link ArgumentProperties} is written against. */
  INDEXED,
  /**
   * The same registry without {@code brigadier:float}, for a release that drops it. Nothing
   * selects this yet; see {@link #FLOAT_REMOVED}.
   */
  INDEXED_NO_FLOAT,
  /** 26.4 and later: a registry of its own, with a parser for each width of string. */
  SORTED;

  /**
   * The protocol at which {@code brigadier:float} leaves the registry, if one ever does.
   *
   * <p>This was 776, on the belief that 26.2 removed it. A 26.2 server's own command tree says
   * otherwise: across the first 955 nodes of one, {@code brigadier:string} is id 5 (68 uses) and
   * id 4 is never used at all -- which is the numbering with float still in it, where 4 is
   * {@code brigadier:long}, a parser vanilla commands barely touch.
   *
   * <p>Getting it wrong is not a subtle mistake. Conduit wrote {@code /alert <message>} as parser
   * 4 with one properties byte meaning "greedy"; the client read parser 4 as
   * {@code brigadier:long}, took that byte as "a maximum follows", swallowed the next eight bytes
   * as that maximum, and every node after it was read from the wrong offset until it ran off the
   * end of the packet and dropped the connection.
   *
   * <p>Set beyond any protocol Conduit knows, so the removal is selected only once a tree that
   * actually does it has been seen. Raising it needs a capture, not a changelog.
   */
  private static final int FLOAT_REMOVED = Integer.MAX_VALUE;
  /** The first protocol to write a registry index rather than an identifier (Minecraft 1.19). */
  private static final int INDEXED_FROM = 759;

  /** The first protocol of the {@link #SORTED} registry (Minecraft 26.4). */
  private static final int SORTED_FROM = 778;
  private static final int SORTED_BOOL = 4;
  private static final int SORTED_DOUBLE = 11;
  private static final int SORTED_FLOAT = 15;
  private static final int SORTED_GREEDY_STRING = 20;
  private static final int SORTED_INTEGER = 24;
  private static final int SORTED_LONG = 29;
  private static final int SORTED_QUOTED_STRING = 42;
  private static final int SORTED_WORD = 62;
  /** {@code ask_server} in {@link #SORTED}'s suggestion types, and the one of them that carries anything. */
  private static final int ASK_SERVER = 0;
  private static final int LITERAL_SUGGESTIONS = 4;

  public static ParserIds forProtocol(int protocolNumber) {
    if (protocolNumber >= FLOAT_REMOVED) return INDEXED_NO_FLOAT;
    if (protocolNumber >= SORTED_FROM) return SORTED;
    if (protocolNumber >= INDEXED_FROM) return INDEXED;
    return IDENTIFIER;
  }

  /** True when a parser is written as a varint index rather than an identifier string. */
  public boolean indexed() {
    return this != IDENTIFIER;
  }

  /**
   * The id to look up properties by, given what this release wrote.
   *
   * <p>{@code brigadier:bool} is 0 in both of the older numberings, so only ids above it shift. For
   * {@link #SORTED} the answer is a parser whose properties are shaped the same, or -1 for the many
   * that have none; the ids are those of 26.4's registry report.
   */
  public int canonical(int id) {
    if (this == SORTED) return switch (id) {
      case SORTED_FLOAT -> 1;
      case SORTED_DOUBLE -> 2;
      // time takes both bounds since 26.4, where it used to take a minimum alone.
      case SORTED_INTEGER, 58 -> 3;
      case SORTED_LONG -> 4;
      // Each names a registry entry by index: the context providers, the loot trio, slot_source.
      case 7, 8, 30, 31, 32, 50 -> 5;
      case 12 -> 6;
      // score_holder, vec2 and vec3.
      case 48, 60, 61 -> 29;
      // resource, resource_or_tag and resource_selector.
      case 43, 45, 46 -> 41;
      case 41 -> ArgumentProperties.PATTERN;
      default -> -1;
    };
    return this == INDEXED_NO_FLOAT && id >= 1 ? id + 1 : id;
  }

  /** The id this release writes for {@code brigadier:string}. */
  public int stringId() {
    return wireId(5);
  }

  /**
   * The id this release writes for a parser whose canonical id is {@code canonical} -- the inverse
   * of {@link #canonical(int)}, for writing a tree rather than reading one.
   *
   * @throws IllegalArgumentException for {@code brigadier:float} under a numbering that has no such
   *     parser, which has no id to write and must not be written as its neighbour's; and for
   *     {@code brigadier:string} under {@link #SORTED}, see {@link #writePhrase}
   */
  public int wireId(int canonical) {
    if (this == SORTED) return switch (canonical) {
      case 0 -> SORTED_BOOL;
      case 1 -> SORTED_FLOAT;
      case 2 -> SORTED_DOUBLE;
      case 3 -> SORTED_INTEGER;
      case 4 -> SORTED_LONG;
      default -> throw new IllegalArgumentException("no one id for parser " + canonical + " in this release");
    };
    if (this != INDEXED_NO_FLOAT) return canonical;
    if (canonical == 1) throw new IllegalArgumentException("this release has no brigadier:float to write");
    return canonical >= 2 ? canonical - 1 : canonical;
  }

  /** Writes a string argument's parser and its width, which from 26.4 are the same thing. */
  void writePhrase(DataOutputStream output, CommandSyntax.Parser.Phrase phrase) throws IOException {
    if (this == SORTED) {
      MinecraftOutput.varInt(output, switch (phrase.width().ordinal()) {
        case 0 -> SORTED_WORD;
        case 1 -> SORTED_QUOTED_STRING;
        default -> SORTED_GREEDY_STRING;
      });
      return;
    }
    if (indexed()) MinecraftOutput.varInt(output, stringId());
    else MinecraftOutput.string(output, "brigadier:string");
    // One varint: 0 single word, 1 quotable, 2 greedy -- the order Width declares them in.
    MinecraftOutput.varInt(output, phrase.width().ordinal());
  }

  /** Writes the suggestion type that has the client ask the server. */
  void writeAskServer(DataOutputStream output) throws IOException {
    if (this == SORTED) MinecraftOutput.varInt(output, ASK_SERVER);
    else MinecraftOutput.string(output, "minecraft:ask_server");
  }

  /** Reads a node's suggestion type, whichever it is, as the bytes it took. */
  byte[] readSuggestions(DataInputStream input) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    DataOutputStream output = new DataOutputStream(bytes);
    if (this != SORTED) {
      MinecraftOutput.string(output, MinecraftInput.string(input, 32767));
      return bytes.toByteArray();
    }
    int type = MinecraftInput.varInt(input);
    if (type < 0 || type > LITERAL_SUGGESTIONS) throw new IOException("unknown suggestion type " + type);
    MinecraftOutput.varInt(output, type);
    if (type == LITERAL_SUGGESTIONS) {
      int count = MinecraftInput.varInt(input);
      if (count < 0 || count > input.available()) throw new IOException(count + " literal suggestions");
      MinecraftOutput.varInt(output, count);
      for (int index = 0; index < count; index++) MinecraftOutput.string(output, MinecraftInput.string(input, 32767));
    }
    return bytes.toByteArray();
  }
}
