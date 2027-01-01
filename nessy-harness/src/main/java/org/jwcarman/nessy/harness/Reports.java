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
 * What an agent's rules plan besides the core's own work.
 *
 * @param answer whether a turn that ends fills a slot
 * @param outcome whether a turn that ends may owe an outcome
 * @param story whether saved events are told to listeners
 * @param summaries whether a summaries contributor is given work after a turn ends
 */
record Reports(boolean answer, boolean outcome, boolean story, boolean summaries) {

  static final Reports NONE = new Reports(false, false, false, false);
}
