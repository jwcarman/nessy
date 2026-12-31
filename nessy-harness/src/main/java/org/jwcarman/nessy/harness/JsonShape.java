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

import java.util.List;
import org.jwcarman.methodical.schema.JakartaValidationAnnotations;
import org.jwcarman.methodical.schema.JsonSchemas;
import org.jwcarman.methodical.schema.OpenApiAnnotations;
import org.jwcarman.methodical.schema.validation.SchemaValidator;
import org.jwcarman.methodical.schema.validation.SchemaViolation;
import org.jwcarman.varve.Schema;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The JSON a model is asked to write for a type: the schema it is given, and the reading of what it
 * wrote.
 *
 * <p>Vendors want an object at the root, so a type that is described as anything else is wrapped as
 * {@code {"value": …}}, with the schema's {@code $defs} at the root so that its references still
 * resolve.
 *
 * <p>A property that is {@code null} is taken as absent, since some vendors make every optional
 * property one that must be written and may be {@code null}. A {@code null} item of an array is
 * kept.
 *
 * @param <T> the type
 */
final class JsonShape<T> {

  private static final String VALUE = "value";
  private static final String DEFS = "$defs";
  private static final String DIALECT = "$schema";
  private static final String TYPE = "type";
  private static final String OBJECT = "object";

  // The schema is made from the mapper that reads, so that it says what will be read. An amount is
  // read digit for digit.
  private static final JsonMapper MAPPER =
      JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

  private static final JsonSchemas SCHEMAS =
      JsonSchemas.builder(MAPPER)
          .annotations(new JakartaValidationAnnotations())
          .annotations(new OpenApiAnnotations())
          .requireProperties()
          .build();

  private final Class<T> type;
  private final Schema schema;
  private final boolean wrapped;
  private final SchemaValidator validator;

  private JsonShape(Class<T> type, ObjectNode shape, boolean wrapped) {
    this.type = type;
    this.schema = new Schema(shape.toString());
    this.wrapped = wrapped;
    this.validator = SchemaValidator.compile(shape);
  }

  /**
   * @throws IllegalArgumentException if the type cannot be described
   */
  static <T> JsonShape<T> of(Class<T> type) {
    ObjectNode described = SCHEMAS.forReading(type);
    boolean object = OBJECT.equals(described.path(TYPE).asString(""));
    return new JsonShape<>(type, object ? described : wrap(described), !object);
  }

  private static ObjectNode wrap(ObjectNode inner) {
    JsonNode defs = inner.remove(DEFS);
    JsonNode dialect = inner.remove(DIALECT);
    ObjectNode wrapper = MAPPER.createObjectNode();
    if (dialect != null) {
      wrapper.set(DIALECT, dialect);
    }
    wrapper.put(TYPE, OBJECT);
    wrapper.putObject("properties").set(VALUE, inner);
    wrapper.putArray("required").add(VALUE);
    wrapper.put("additionalProperties", false);
    if (defs != null) {
      wrapper.set(DEFS, defs);
    }
    return wrapper;
  }

  /** What the model is told. */
  Schema schema() {
    return schema;
  }

  /**
   * @throws IllegalArgumentException if it does not fit, saying what is wrong. The message may
   *     quote what was written, so it is not for a log.
   */
  T read(String json) {
    try {
      JsonNode written = MAPPER.readTree(json);
      removeNulls(written);
      List<SchemaViolation> violations = validator.validate(written);
      if (!violations.isEmpty()) {
        throw new IllegalArgumentException(SchemaValidator.describe(violations));
      }
      return MAPPER.treeToValue(wrapped ? written.get(VALUE) : written, type);
    } catch (IllegalArgumentException e) {
      throw e;
    } catch (JacksonException e) {
      throw new IllegalArgumentException(e.getOriginalMessage(), e);
    } catch (RuntimeException e) {
      // Whatever the type throws while it is made is one more way of not fitting.
      throw new IllegalArgumentException(String.valueOf(e.getMessage()), e);
    }
  }

  private static void removeNulls(JsonNode node) {
    if (node instanceof ObjectNode object) {
      object.properties().removeIf(property -> property.getValue().isNull());
      object.forEach(JsonShape::removeNulls);
    } else if (node instanceof ArrayNode array) {
      array.forEach(JsonShape::removeNulls);
    }
  }
}
