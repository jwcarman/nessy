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

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.cfg.MapperConfig;
import tools.jackson.databind.deser.AbstractDeserializer;
import tools.jackson.databind.deser.SettableBeanProperty;
import tools.jackson.databind.deser.bean.BeanDeserializerBase;
import tools.jackson.databind.deser.std.ContainerDeserializerBase;
import tools.jackson.databind.deser.std.ReferenceTypeDeserializer;
import tools.jackson.databind.introspect.Annotated;
import tools.jackson.databind.introspect.AnnotatedMember;
import tools.jackson.databind.introspect.JacksonAnnotationIntrospector;
import tools.jackson.databind.jsontype.NamedType;
import tools.jackson.databind.jsontype.TypeDeserializer;
import tools.jackson.databind.jsontype.impl.AsDeductionTypeDeserializer;
import tools.jackson.databind.jsontype.impl.SimpleNameIdResolver;
import tools.jackson.databind.jsontype.impl.TypeNameIdResolver;

/**
 * Finds, before a model is asked to write a type, two ways in which no answer could ever be read:
 * an abstract type with nothing to say which class to make, and a sealed type told apart by names
 * that {@code @JsonSubTypes} does not list, so that the model cannot be told them. It looks at the
 * type, at the properties of what it holds, and inside an {@code Optional}, a collection, an array
 * or a {@code Map}. It does not look into the kinds of a tagged type. Whatever it cannot tell
 * passes.
 */
final class ReadableTypes {

  private static final Logger LOG = LoggerFactory.getLogger(ReadableTypes.class);
  private static final Declared DECLARED = new Declared();

  private final DeserializationContext context;
  private final Set<JavaType> seen = new HashSet<>();

  private ReadableTypes(ObjectMapper mapper) {
    this.context = mapper._deserializationContext();
  }

  /**
   * @throws IllegalArgumentException if the type is, or holds, one that cannot be read, naming it
   */
  static void require(ObjectMapper mapper, Class<?> type) {
    try {
      var walk = new ReadableTypes(mapper);
      JavaType root = mapper.constructType(type);
      walk.look(root, walk.deserializer(root), walk.context.findTypeDeserializer(root), null);
    } catch (Unreadable e) {
      throw e;
    } catch (RuntimeException e) {
      // What cannot be looked into is not known to be wrong.
      LOG.debug("{} could not be looked into", type.getName(), e);
    }
  }

  private ValueDeserializer<?> deserializer(JavaType type) {
    return context.findContextualValueDeserializer(type, null);
  }

  /**
   * @param typed what Jackson reads the name of a class with, or null if nothing does
   * @param member the property that holds the type, or null if none does
   */
  private void look(
      JavaType type, ValueDeserializer<?> values, TypeDeserializer typed, AnnotatedMember member) {
    if (typed != null) {
      requireListed(type, typed, member);
    } else if (values instanceof AbstractDeserializer) {
      throw new Unreadable("nothing says which class to make for " + type.getRawClass().getName());
    } else if (seen.add(type)) {
      inside(type, values, member);
    }
  }

  private void inside(JavaType type, ValueDeserializer<?> values, AnnotatedMember member) {
    if (values instanceof BeanDeserializerBase bean) {
      var made = bean.getValueInstantiator();
      // One made of a single value, such as a string, never has its properties read.
      if (made.canCreateUsingDefault() || made.canCreateFromObjectWith()) {
        bean.properties().forEachRemaining(this::property);
      }
    } else if (values instanceof ContainerDeserializerBase<?> container
        && (type.isCollectionLikeType() || type.isMapLikeType() || type.isArrayType())) {
      content(type, container.getContentType(), container.getContentDeserializer(), member);
    } else if (values instanceof ReferenceTypeDeserializer<?>
        // A property's own reader for what is inside cannot be asked for from here.
        && (member == null
            || context.getAnnotationIntrospector().findContentDeserializer(config(), member)
                == null)) {
      JavaType inner = type.getReferencedType();
      content(type, inner, deserializer(inner), member);
    }
  }

  private void property(SettableBeanProperty property) {
    look(
        property.getType(),
        property.getValueDeserializer(),
        property.getValueTypeDeserializer(),
        property.getMember());
  }

  private void content(
      JavaType holder, JavaType type, ValueDeserializer<?> values, AnnotatedMember member) {
    var typed =
        member == null
            ? context.findTypeDeserializer(type)
            : context.findPropertyContentTypeDeserializer(holder, member);
    look(type, values, typed, member);
  }

  private void requireListed(JavaType type, TypeDeserializer typed, AnnotatedMember member) {
    var ids = typed.getTypeIdResolver().getClass();
    boolean byName = ids == TypeNameIdResolver.class || ids == SimpleNameIdResolver.class;
    if (byName
        && !(typed instanceof AsDeductionTypeDeserializer)
        && typed.getDefaultImpl() == null
        && type.isAbstract()
        && type.getRawClass().isSealed()
        && !declares(context.introspectClassAnnotations(type))
        && (member == null || !declares(member))) {
      throw new Unreadable(
          "list the kinds of "
              + type.getRawClass().getName()
              + " with @JsonSubTypes: without it the model cannot be told their names");
    }
  }

  private boolean declares(Annotated annotated) {
    List<NamedType> found = DECLARED.findSubtypes(config(), annotated);
    return found != null && !found.isEmpty();
  }

  private MapperConfig<?> config() {
    return context.getConfig();
  }

  /** Finds only the subtypes that are declared, and not the permitted subclasses as well. */
  private static final class Declared extends JacksonAnnotationIntrospector {

    private static final long serialVersionUID = 1L;

    @Override
    protected List<NamedType> findSubtypesByPermittedSubclasses(
        MapperConfig<?> config, Annotated annotated, Class<?> base) {
      return List.of();
    }
  }

  private static final class Unreadable extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    Unreadable(String message) {
      super(message);
    }
  }
}
