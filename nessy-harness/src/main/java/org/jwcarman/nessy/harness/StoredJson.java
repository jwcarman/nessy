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
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonTypeName;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.stream.Stream;
import org.jwcarman.codec.Codec;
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

  /** The name each state of an agent is saved with, which stays whatever its class is called. */
  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
  @JsonSubTypes({
    @JsonSubTypes.Type(value = AgentState.Idle.class, name = "idle"),
    @JsonSubTypes.Type(value = AgentState.Inferring.class, name = "inferring"),
    @JsonSubTypes.Type(value = AgentState.AwaitingActions.class, name = "awaiting-actions"),
    @JsonSubTypes.Type(value = AgentState.Terminal.class, name = "terminal")
  })
  private interface StateNames {}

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
   * For facts and recipients, which are read strictly: a body with a property too many or a
   * component too few is not the record. A record is written as its components, whatever other
   * methods it has.
   */
  static final CodecFactory FACTS = new JacksonCodecFactory(strict().build());

  private static JsonMapper.Builder strict() {
    return mapper()
        .annotationIntrospector(new ComponentsOnly())
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES);
  }

  /** A record that is saved as the type it is, so that no name for it is written. */
  static <R> Codec<R> oneRecord(Class<R> type) {
    return new JacksonCodecFactory(strict().addMixIn(type, Nameless.class).build()).create(type);
  }

  /**
   * The records of a sealed interface, each saved with the name the interface gives it with
   * Jackson's annotations, as Nessy's own types are. The name of a class is never what is saved, so
   * an interface that would have Jackson fall back on it is refused.
   *
   * @param type a sealed interface that permits only records
   * @throws IllegalArgumentException if the interface does not say that its records are told apart
   *     by name, has a default record, has {@code @JsonSubTypes} that leaves a record out, leaves a
   *     record without a name, gives two records one name, or if a record has a component called as
   *     the property that holds the name
   */
  static <F> Codec<F> namedRecords(Class<F> type) {
    var info = type.getAnnotation(JsonTypeInfo.class);
    if (info == null || info.use() != JsonTypeInfo.Id.NAME) {
      throw new IllegalArgumentException(
          type.getName()
              + " needs @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = \"type\"), so that"
              + " each of its records is saved with a name");
    }
    if (info.defaultImpl() != JsonTypeInfo.class) {
      throw new IllegalArgumentException(
          type.getName()
              + " may not have a defaultImpl, as a record with an unknown name would be read as"
              + " that one");
    }
    var property =
        info.property().isEmpty() ? info.use().getDefaultPropertyName() : info.property();
    var listed = type.getAnnotation(JsonSubTypes.class);
    var named = new HashMap<String, Class<?>>();
    for (Class<?> record : type.getPermittedSubclasses()) {
      // Jackson looks no further than the list, so a record left out of it could not be saved.
      if (listed != null
          && Arrays.stream(listed.value()).noneMatch(entry -> entry.value() == record)) {
        throw new IllegalArgumentException(
            record.getName()
                + " is not listed in @JsonSubTypes on "
                + type.getSimpleName()
                + ": add it there");
      }
      var names = names(type, record);
      if (names.isEmpty()) {
        throw new IllegalArgumentException(
            record.getName()
                + " needs a name: add @JsonTypeName to it, or name it in @JsonSubTypes on "
                + type.getSimpleName());
      }
      for (String name : names) {
        var other = named.put(name, record);
        if (other != null && other != record) {
          throw new IllegalArgumentException(
              other.getName()
                  + " and "
                  + record.getName()
                  + " are both named "
                  + name
                  + ": give each a name of its own");
        }
      }
      if (writtenBeside(info.include()) && hasComponent(record, property)) {
        throw new IllegalArgumentException(
            record.getName()
                + " has a component called "
                + property
                + ", which is where its name is saved: call one of them something else");
      }
    }
    return FACTS.create(type);
  }

  /** The names given to a record, by the interface or else by the record itself. */
  private static List<String> names(Class<?> type, Class<?> record) {
    var listed = type.getAnnotation(JsonSubTypes.class);
    var given =
        Stream.ofNullable(listed)
            .flatMap(subtypes -> Arrays.stream(subtypes.value()))
            .filter(entry -> entry.value() == record)
            .flatMap(entry -> Stream.concat(Stream.of(entry.name()), Arrays.stream(entry.names())))
            .filter(name -> !name.isBlank())
            .toList();
    if (!given.isEmpty()) {
      return given;
    }
    var own = record.getAnnotation(JsonTypeName.class);
    return own == null || own.value().isBlank() ? List.of() : List.of(own.value());
  }

  private static boolean writtenBeside(JsonTypeInfo.As include) {
    return include == JsonTypeInfo.As.PROPERTY || include == JsonTypeInfo.As.EXISTING_PROPERTY;
  }

  private static boolean hasComponent(Class<?> record, String property) {
    return Arrays.stream(record.getRecordComponents())
        .anyMatch(component -> {
          var renamed = component.getAccessor().getAnnotation(JsonProperty.class);
          var name =
              renamed == null || renamed.value().isEmpty() ? component.getName() : renamed.value();
          return name.equals(property);
        });
  }

  @JsonTypeInfo(use = JsonTypeInfo.Id.NONE)
  private interface Nameless {}

  private static JsonMapper.Builder mapper() {
    return JsonMapper.builder(FACTORY)
        .addMixIn(AgentState.class, StateNames.class)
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
