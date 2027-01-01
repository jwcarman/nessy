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

import com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import org.jwcarman.codec.CodecFactory;
import org.jwcarman.codec.jackson.JacksonCodecFactory;
import org.jwcarman.nessy.api.Tokens;
import org.jwcarman.nessy.engine.core.AgentState;
import org.jwcarman.varve.jackson.VarveJacksonModule;
import tools.jackson.core.JsonParser;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.cfg.MapperConfig;
import tools.jackson.databind.introspect.AnnotatedClass;
import tools.jackson.databind.introspect.JacksonAnnotationIntrospector;
import tools.jackson.databind.introspect.VisibilityChecker;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;

/**
 * How everything an agent keeps is written down. The core's states know nothing of how they are
 * saved, so they are told here, and each kind is saved with its name. Varve says how its own
 * content is saved.
 */
final class StoredJson {

  @JsonTypeInfo(use = JsonTypeInfo.Id.SIMPLE_NAME)
  private interface Named {}

  // Whatever can be written can be read back. A limit on reading alone would let a long result be
  // stored and then leave its agent unable to read its own history.
  private static final JsonFactory FACTORY =
      JsonFactory.builder()
          .streamReadConstraints(
              StreamReadConstraints.builder()
                  .maxStringLength(Integer.MAX_VALUE)
                  .maxNameLength(Integer.MAX_VALUE)
                  .maxNumberLength(Integer.MAX_VALUE)
                  .build())
          .build();

  // An amount in evidence is read back digit for digit.
  static final JsonMapper MAPPER =
      mapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

  static final CodecFactory CODECS = new JacksonCodecFactory(MAPPER);

  /**
   * For facts, which are read strictly: a body with a property too many or a component too few is
   * not the record. A record is written as its components, whatever other methods it has.
   */
  static final CodecFactory FACTS =
      new JacksonCodecFactory(
          mapper()
              .annotationIntrospector(new ComponentsOnly())
              .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
              .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
              .build());

  private static JsonMapper.Builder mapper() {
    return JsonMapper.builder(FACTORY)
        .addMixIn(AgentState.class, Named.class)
        .addModule(new VarveJacksonModule())
        .addModule(new SimpleModule().addDeserializer(Tokens.class, new TokensReader()));
  }

  private StoredJson() {}

  /**
   * Takes a record's properties from its fields, which are its components, and from no getter, so
   * that a helper such as {@code isLarge()} is not one.
   */
  private static final class ComponentsOnly extends JacksonAnnotationIntrospector {

    @Override
    public VisibilityChecker findAutoDetectVisibility(
        MapperConfig<?> config, AnnotatedClass type, VisibilityChecker checker) {
      VisibilityChecker found = super.findAutoDetectVisibility(config, type, checker);
      return type.getRawType().isRecord()
          ? found
              .withFieldVisibility(Visibility.ANY)
              .withGetterVisibility(Visibility.NONE)
              .withIsGetterVisibility(Visibility.NONE)
          : found;
    }
  }

  /**
   * A count nobody made is written as {@code null}, which Jackson hands to nothing of {@link
   * Tokens} itself.
   */
  private static final class TokensReader extends ValueDeserializer<Tokens> {

    @Override
    public Tokens deserialize(JsonParser parser, DeserializationContext context) {
      return Tokens.of(parser.getIntValue());
    }

    @Override
    public Tokens getNullValue(DeserializationContext context) {
      return Tokens.none();
    }
  }
}
