package dev.marregui.cdb.internal.json;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What a schema and the list of a document's errors hold at most.
class JsonSchemaLimitsTest {

    /// A document that lacks more members than the list takes gets a full list, in the order of the names.
    @Test
    void missingMembersPastTheLimit(@TempDir final Path root) {
        final StringBuilder names = new StringBuilder();
        final int missing = JsonSchemaErrors.MAX + 20;
        for (int i = 0; i < missing; i++) {
            names.append(i == 0 ? "\"" : ",\"").append('m').append(1_000 + i).append('"');
        }
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (d VARCHAR)");
            cdb.run("INSERT INTO t VALUES ('{}')");
            final String errors = "json_schema_errors(d, '{\"required\":[" + names + "]}')";
            assertThat(cdb.run("SELECT json_array_length(" + errors + ") FROM t").getLong(0, 0))
                    .isEqualTo(JsonSchemaErrors.MAX);
            assertThat(cdb.run("SELECT json_extract(" + errors + ", '$[99].path') FROM t").getText(0, 0))
                    .isEqualTo("$/m1099");
        }
    }

    /// A list that the document's repeated names have filled takes no entry for the text that follows them.
    @Test
    void invalidTextAfterAFullList() {
        final StringBuilder text = new StringBuilder("[{");
        for (int i = 0; i < JsonSchemaErrors.MAX + 20; i++) {
            text.append("\"m").append(i).append("\":1,\"m").append(i).append("\":2,");
        }
        final byte[] document = text.append("\"z\":1},}").toString().getBytes(StandardCharsets.UTF_8);
        final JsonSchemaErrors found = new JsonSchemaErrors();
        JsonSchema.compile("{}").errors(new Json(), document, 0, document.length, found);
        assertThat(found.text().toString().split("duplicate key", -1)).hasSize(JsonSchemaErrors.MAX + 1);
        assertThat(found.text().toString()).doesNotContain("invalid JSON");
    }

    /// A schema that names a keyword or a property twice is refused, also where one of the names is escaped.
    @Test
    void nameWrittenTwice() {
        assertThatThrownBy(() -> JsonSchema.compile("{\"minimum\":1,\"minimum\":2}")).isInstanceOf(CdbException.class)
                .hasMessageContaining("duplicate key");
        assertThatThrownBy(() -> JsonSchema.compile("{\"properties\":{\"ab\":true,\"a\\u0062\":true}}"))
                .isInstanceOf(CdbException.class).hasMessageContaining("duplicate key");
    }
}
