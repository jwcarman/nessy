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
package org.jwcarman.nessy.memory.notebook;

import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import javax.sql.DataSource;
import org.jwcarman.codec.Codec;
import org.jwcarman.codec.CodecFactory;
import org.jwcarman.codec.jackson.JacksonCodecFactory;
import org.jwcarman.mimeo.Mimeo;
import org.jwcarman.nessy.api.AgentId;
import org.jwcarman.nessy.api.AgentType;
import org.jwcarman.specular.TypeRef;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Somewhere to keep what the tools write, and what a test of a store needs.
 *
 * <p><b>Real PostgreSQL, not H2.</b> H2 binds a bare UUID to a TEXT column, which PostgreSQL
 * refuses. One database for the JVM, copied by mimeo from a migrated template; agents are addressed
 * by fresh random ids, so tests do not have to clean up after each other.
 */
final class Calls {

  static final AgentType TYPE = new AgentType("chat");

  private static final class Shared {
    static final HikariDataSource DATA_SOURCE = connect();

    private static HikariDataSource connect() {
      var database = Mimeo.newDatabase();
      var source = new HikariDataSource();
      source.setJdbcUrl(database.url());
      source.setUsername(database.username());
      source.setPassword(database.password());
      source.setMaximumPoolSize(10);
      return source;
    }
  }

  private Calls() {}

  static AgentId agent() {
    return AgentId.random();
  }

  /** The shared database, with every migration declared on the test class path run against it. */
  static DataSource database() {
    return Shared.DATA_SOURCE;
  }

  /** The codec factory an application would hand the store: Jackson, nothing appended. */
  static CodecFactory codecs() {
    return new JacksonCodecFactory(JsonMapper.builder().build());
  }

  /**
   * The same factory with every byte XORed after Jackson, so a stored value is visibly not what was
   * written. Not a cipher; enough to make a row unreadable to anyone who does not undo it.
   */
  static CodecFactory transforming() {
    CodecFactory jackson = codecs();
    Codec<byte[]> xor =
        new Codec<>() {
          @Override
          public byte[] encode(byte[] bytes) {
            return flip(bytes);
          }

          @Override
          public byte[] decode(byte[] bytes) {
            return flip(bytes);
          }
        };
    return new CodecFactory() {
      @Override
      public <T> Codec<T> create(TypeRef<T> type) {
        return jackson.create(type).andThen(xor);
      }
    };
  }

  private static byte[] flip(byte[] bytes) {
    byte[] out = new byte[bytes.length];
    for (int i = 0; i < bytes.length; i++) {
      out[i] = (byte) (bytes[i] ^ 0x5A);
    }
    return out;
  }

  /** What a column holds, as text, read with plain JDBC and no codec. */
  static String raw(DataSource database, String sql, Object... params) {
    byte[] bytes = JdbcClient.create(database).sql(sql).params(params).query(byte[].class).single();
    return new String(bytes, StandardCharsets.UTF_8);
  }
}
