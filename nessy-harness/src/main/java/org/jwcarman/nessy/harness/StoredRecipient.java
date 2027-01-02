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

/**
 * A recipient as it is stored.
 *
 * @param kind {@link #CALL} or {@link #APPLICATION}, which says who the outcome goes to and nothing
 *     of what the body holds
 */
record StoredRecipient(String kind, byte[] body) {

  /** A call of another agent. */
  static final String CALL = "call";

  /** The application's handler. */
  static final String APPLICATION = "application";
}
