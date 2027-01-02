/*
 * Copyright © 2026 James Carman
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.jwcarman.nessy.harness;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import org.jwcarman.codec.BoundCodecFactory;
import org.jwcarman.codec.Codec;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.nessy.api.PayloadRef;
import org.jwcarman.varve.Block;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * What the agents of one kind were told, said and were given back, and the documents that say what
 * they were shown. Each piece is filed under the hash of what it holds, so writing it again changes
 * nothing.
 */
final class Contents {

  private record Stored(List<Block> blocks) {}

  private record StoredDocument(JsonNode document) {}

  private static final Codec<Stored> CODEC = StoredJson.CODECS.create(Stored.class);
  private static final Codec<StoredDocument> DOCUMENTS =
      StoredJson.CODECS.create(StoredDocument.class);
  private static final HexFormat HEX = HexFormat.of();

  private final JdbcClient jdbc;
  private final Codecs codecs;
  private final AgentType type;
  private final TransactionTemplate transactions;

  Contents(JdbcTemplate operations, Codecs codecs, TransactionTemplate transactions) {
    this.jdbc = JdbcClient.create(operations);
    this.codecs = codecs;
    this.type = codecs.type();
    this.transactions = transactions;
  }

  BoundCodecFactory<Saved, byte[]> encryption() {
    return codecs.factory();
  }

  PayloadRef put(AgentId agentId, List<? extends Block> content) {
    return file(agentId, CODEC.encode(new Stored(List.copyOf(content))));
  }

  PayloadRef putDocument(AgentId agentId, JsonNode document) {
    return file(agentId, DOCUMENTS.encode(new StoredDocument(document)));
  }

  private PayloadRef file(AgentId agentId, byte[] body) {
    // Of what was written, not of what is saved: the same content is then filed once.
    byte[] hash = sha256(body);
    var ref = HEX.formatHex(hash);
    byte[] sealed = codecs.seal(saved(agentId, ref), body);
    // Said, rather than left to the connection: a pool may not commit by itself.
    transactions.executeWithoutResult(status ->
        jdbc.sql(
                """
                INSERT INTO nessy_content (agent_type, agent_id, hash, body) VALUES (?, ?, ?, ?)
                ON CONFLICT DO NOTHING
                """)
            .params(type.value(), agentId.value(), hash, sealed)
            .update());
    return PayloadRef.of(ref);
  }

  private Saved saved(AgentId agentId, String hash) {
    return new Saved.Content(type.value(), agentId.value(), hash);
  }

  /**
   * All the blocks referred to, in one query.
   *
   * @throws IllegalStateException if any of it is not there, or is a document
   */
  Map<PayloadRef, List<Block>> get(AgentId agentId, Collection<PayloadRef> refs) {
    return read(
        agentId,
        refs,
        (ref, body) -> {
          var blocks = CODEC.decode(body).blocks();
          if (blocks == null) {
            throw new IllegalStateException("the content behind " + ref + " is not blocks");
          }
          return blocks;
        });
  }

  /**
   * All the documents referred to, in one query.
   *
   * @throws IllegalStateException if any of it is not there, or is not a document
   */
  Map<PayloadRef, JsonNode> getDocuments(AgentId agentId, Collection<PayloadRef> refs) {
    return read(
        agentId,
        refs,
        (ref, body) -> {
          var document = DOCUMENTS.decode(body).document();
          if (document == null || document.isNull()) {
            throw new IllegalStateException("the content behind " + ref + " is not a document");
          }
          return document;
        });
  }

  /** What is filed behind each reference, as {@code decoded} makes it; no query for none. */
  private <T> Map<PayloadRef, T> read(
      AgentId agentId, Collection<PayloadRef> refs, BiFunction<PayloadRef, byte[], T> decoded) {
    var wanted = new LinkedHashSet<>(refs);
    Map<PayloadRef, T> found = new HashMap<>();
    if (wanted.isEmpty()) {
      return found;
    }
    jdbc.sql(
            """
            SELECT hash, body FROM nessy_content
            WHERE agent_type = :type AND agent_id = :agent AND hash IN (:hashes)
            """)
        .param("type", type.value())
        .param("agent", agentId.value())
        .param("hashes", wanted.stream().map(ref -> HEX.parseHex(ref.value())).toList())
        .query(row -> {
          var ref = PayloadRef.of(HEX.formatHex(row.getBytes("hash")));
          var body = codecs.open(saved(agentId, ref.value()), row.getBytes("body"));
          found.put(ref, decoded.apply(ref, body));
        });
    for (PayloadRef ref : wanted) {
      if (!found.containsKey(ref)) {
        throw missing(ref);
      }
    }
    return found;
  }

  private static IllegalStateException missing(PayloadRef ref) {
    return new IllegalStateException("there is no content behind " + ref);
  }

  private static byte[] sha256(byte[] body) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(body);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("every Java has SHA-256", e);
    }
  }
}
