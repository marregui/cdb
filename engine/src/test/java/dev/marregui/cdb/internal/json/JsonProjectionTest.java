package dev.marregui.cdb.internal.json;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// The projection on the class itself, with names SQL text cannot easily write.
class JsonProjectionTest {

    /// A mapping below a copied object whose name holds control characters adds a member and leaves the object's
    /// repeated name in place: no name a path can write stands for the second of two members of one name.
    @Test
    void aNameWithControlCharactersDoesNotReplaceARepeatedMember() {
        final JsonProjection projection = new JsonProjection();
        projection.add("$.o", "$.o");
        projection.add("$.x", "$.o[\"\\u00001\\u0000a\"]");
        final byte[] doc = "{\"o\":{\"a\":1,\"a\":2},\"x\":9}".getBytes(StandardCharsets.UTF_8);
        assertThat(projection.project(doc, 0, doc.length)).isTrue();
        final String result = new String(projection.bytes(), 0, projection.length(), StandardCharsets.UTF_8);
        assertThat(result).isEqualTo("{\"o\":{\"a\":1,\"a\":2,\"\\u00001\\u0000a\":9}}");
    }
}
