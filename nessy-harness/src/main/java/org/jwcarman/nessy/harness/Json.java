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

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import org.jwcarman.codec.CodecFactory;
import org.jwcarman.codec.jackson.JacksonCodecFactory;
import org.jwcarman.varve.Block;
import org.jwcarman.varve.InferenceResult;
import org.jwcarman.varve.Turn;
import tools.jackson.databind.json.JsonMapper;

/**
 * How everything an agent keeps is written down. Each kind of a sealed type is saved with its name.
 * Varve knows nothing of JSON, so its types are told here.
 */
final class Json {

  @JsonTypeInfo(use = JsonTypeInfo.Id.SIMPLE_NAME)
  private interface Named {}

  static final CodecFactory CODECS =
      new JacksonCodecFactory(
          JsonMapper.builder()
              .addMixIn(Block.class, Named.class)
              .addMixIn(InferenceResult.class, Named.class)
              .addMixIn(Turn.Result.class, Named.class)
              .build());

  private Json() {}
}
