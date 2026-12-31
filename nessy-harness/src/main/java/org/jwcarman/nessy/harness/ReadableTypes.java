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
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.cfg.MapperConfig;
import tools.jackson.databind.deser.AbstractDeserializer;
import tools.jackson.databind.deser.SettableBeanProperty;
import tools.jackson.databind.deser.ValueInstantiator;
import tools.jackson.databind.deser.bean.BeanDeserializerBase;
import tools.jackson.databind.deser.std.ContainerDeserializerBase;
import tools.jackson.databind.deser.std.ReferenceTypeDeserializer;
import tools.jackson.databind.introspect.Annotated;
import tools.jackson.databind.introspect.AnnotatedMember;
import tools.jackson.databind.introspect.JacksonAnnotationIntrospector;
import tools.jackson.databind.jsontype.NamedType;
import tools.jackson.databind.jsontype.TypeDeserializer;
import tools.jackson.databind.jsontype.impl.SimpleNameIdResolver;
import tools.jackson.databind.jsontype.impl.TypeNameIdResolver;

/**
 * Asks a mapper whether it could ever read a type, so that one it cannot is found before a model is
 * asked to write it. It looks at the deserializers the mapper would use, for the type and for all
 * that it holds. What it cannot tell it lets pass. It refuses a type that is abstract with nothing
 * to say which class to make, and a sealed type told apart by names that {@code @JsonSubTypes} does
 * not list: the mapper reads its permitted subclasses, but the schema the model is given does not
 * name them.
 */
final class ReadableTypes {

  /** Finds only the subtypes that are declared, and not the permitted subclasses as well. */
  private static final class Declared extends JacksonAnnotationIntrospector {

    private static final long serialVersionUID = 1L;

    @Override
    protected List<NamedType> findSubtypesByPermittedSubclasses(
        MapperConfig<?> config, Annotated annotated, Class<?> base) {
      return List.of();
    }
  }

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
    var readable = new ReadableTypes(mapper);
    JavaType asked = mapper.constructType(type);
    readable.check(
        asked, readable.deserializer(asked), readable.context.findTypeDeserializer(asked), null);
  }

  private ValueDeserializer<?> deserializer(JavaType type) {
    return context.findContextualValueDeserializer(type, null);
  }

  /**
   * @param typed what tells which class to make, or null if nothing does
   * @param member the property that holds the type, or null if none does
   */
  private void check(
      JavaType type, ValueDeserializer<?> values, TypeDeserializer typed, AnnotatedMember member) {
    if (typed != null) {
      subtypes(type, typed, member);
    } else if (values instanceof AbstractDeserializer) {
      throw unreadable(type);
    } else if (seen.add(type)) {
      held(type, values, member);
    }
  }

  private void held(JavaType type, ValueDeserializer<?> values, AnnotatedMember member) {
    switch (values) {
      case BeanDeserializerBase bean -> properties(bean);
      case ContainerDeserializerBase<?> container -> {
        if (container.getContentDeserializer() != null) {
          content(type, container.getContentType(), container.getContentDeserializer(), member);
        }
      }
      case ReferenceTypeDeserializer<?> reference -> {
        // A reader of one's own for what is inside cannot be asked for from here.
        if (member == null
            || context
                    .getAnnotationIntrospector()
                    .findContentDeserializer(context.getConfig(), member)
                == null) {
          JavaType inside = type.getReferencedType();
          content(type, inside, deserializer(inside), member);
        }
      }
      default -> {
        // It reads in a way of its own.
      }
    }
  }

  private void content(
      JavaType holder, JavaType type, ValueDeserializer<?> values, AnnotatedMember member) {
    var typed =
        member == null
            ? context.findTypeDeserializer(type)
            : context.findPropertyContentTypeDeserializer(holder, member);
    check(type, values, typed, member);
  }

  private void properties(BeanDeserializerBase bean) {
    ValueInstantiator made = bean.getValueInstantiator();
    // One made of a single value, such as a string, never has its properties read.
    if (made.canCreateUsingDefault() || made.canCreateFromObjectWith()) {
      bean.properties().forEachRemaining(this::property);
    }
  }

  private void property(SettableBeanProperty property) {
    if (property.getValueDeserializer() != null) {
      check(
          property.getType(),
          property.getValueDeserializer(),
          property.getValueTypeDeserializer(),
          property.getMember());
    }
  }

  /** A type told apart by name can be read if there is at least one class to make. */
  private void subtypes(JavaType type, TypeDeserializer typed, AnnotatedMember member) {
    var ids = typed.getTypeIdResolver().getClass();
    // Class names, and ways of one's own, can lead to classes that are listed nowhere.
    boolean listed = ids == TypeNameIdResolver.class || ids == SimpleNameIdResolver.class;
    if (!listed || typed.getDefaultImpl() != null) {
      return;
    }
    // Asked wherever the type is held, since one property may declare what another does not.
    requireDeclared(type, typed, member);
    if (!seen.add(type)) {
      return;
    }
    var resolver = context.getConfig().getSubtypeResolver();
    var named =
        member == null
            ? resolver.collectAndResolveSubtypesByTypeId(
                context.getConfig(), context.introspectClassAnnotations(type))
            : resolver.collectAndResolveSubtypesByTypeId(context.getConfig(), member, type);
    int made = 0;
    for (NamedType subtype : named) {
      if (made(type, subtype.getType())) {
        made++;
      }
    }
    if (made == 0) {
      throw unreadable(type);
    }
  }

  private void requireDeclared(JavaType type, TypeDeserializer typed, AnnotatedMember member) {
    var by = typed.getTypeIdResolver().getMechanism();
    if (!type.getRawClass().isSealed()
        || (by != JsonTypeInfo.Id.NAME && by != JsonTypeInfo.Id.SIMPLE_NAME)) {
      return;
    }
    if (declares(context.introspectClassAnnotations(type))
        || (member != null && declares(member))) {
      return;
    }
    throw new IllegalArgumentException(
        "list the kinds of "
            + type.getRawClass().getName()
            + " with @JsonSubTypes: without it the model cannot be told their names");
  }

  private boolean declares(Annotated annotated) {
    List<NamedType> found = DECLARED.findSubtypes(context.getConfig(), annotated);
    return found != null && !found.isEmpty();
  }

  /** Whether one of the subtypes is a class that can be made, having checked what it holds. */
  private boolean made(JavaType base, Class<?> subtype) {
    JavaType type =
        subtype == base.getRawClass() ? base : context.constructSpecializedType(base, subtype);
    var values = deserializer(type);
    if (values instanceof AbstractDeserializer) {
      return false;
    }
    held(type, values, null);
    return true;
  }

  private static IllegalArgumentException unreadable(JavaType type) {
    return new IllegalArgumentException(
        "nothing says which class to make for "
            + type.getRawClass().getName()
            + ", so it could never be read");
  }
}
