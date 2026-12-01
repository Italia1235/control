package ru.rasulov.customfields.impl;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Iterator;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/** Enough of JSON Schema to check that an object fits a tool's item schema: declared properties, required, type, enum, minLength. */
public final class SchemaFit {

    private SchemaFit() {
    }

    public static void assertFits(JsonNode schema, JsonNode instance) {
        for (Iterator<String> it = instance.fieldNames(); it.hasNext(); ) {
            String name = it.next();
            JsonNode property = schema.get("properties").get(name);
            assertNotNull(name + " is not a property of the target", property);
            JsonNode value = instance.get(name);
            String type = property.get("type").textValue();
            assertTrue(name + " must be " + type, "string".equals(type) ? value.isTextual()
                    : "integer".equals(type) ? value.isIntegralNumber()
                    : "boolean".equals(type) ? value.isBoolean()
                    : "object".equals(type) ? value.isObject()
                    : "array".equals(type) && value.isArray());
            if (property.has("enum")) {
                boolean listed = false;
                for (JsonNode allowed : property.get("enum")) listed |= allowed.equals(value);
                assertTrue(name + "=" + value + " is not in the enum", listed);
            }
            if (property.has("minLength")) {
                assertTrue(name, value.textValue().length() >= property.get("minLength").intValue());
            }
            if ("object".equals(type) && property.has("properties")) assertFits(property, value);
            if ("array".equals(type) && property.has("items") && property.get("items").has("properties")) {
                assertTrue(name + " has more items than allowed", !property.has("maxItems")
                        || value.size() <= property.get("maxItems").intValue());
                for (JsonNode element : value) assertFits(property.get("items"), element);
            }
        }
        for (JsonNode required : schema.get("required")) {
            assertTrue("required " + required.textValue(), instance.has(required.textValue()));
        }
        assertFalse(schema.get("additionalProperties").booleanValue());
    }
}
