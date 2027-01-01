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
package org.jwcarman.nessy.summaries;

import com.zaxxer.hikari.HikariDataSource;
import javax.sql.DataSource;
import org.jwcarman.mimeo.Mimeo;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** One real database for the tests of this module, made when first asked for. */
final class Database {

  private static final class Shared {
    static final HikariDataSource DATA_SOURCE = connect();
    static final DataSourceTransactionManager TRANSACTIONS =
        new DataSourceTransactionManager(DATA_SOURCE);

    private static HikariDataSource connect() {
      var database = Mimeo.newDatabase();
      var source = new HikariDataSource();
      source.setJdbcUrl(database.url());
      source.setUsername(database.username());
      source.setPassword(database.password());
      source.setMaximumPoolSize(20);
      return source;
    }
  }

  private Database() {}

  static DataSource dataSource() {
    return Shared.DATA_SOURCE;
  }

  static JdbcTemplate jdbc() {
    return new JdbcTemplate(Shared.DATA_SOURCE);
  }

  static TransactionTemplate transactions() {
    return new TransactionTemplate(Shared.TRANSACTIONS);
  }
}
