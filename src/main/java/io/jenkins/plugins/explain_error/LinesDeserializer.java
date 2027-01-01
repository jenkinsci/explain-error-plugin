package io.jenkins.plugins.explain_error;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads a text field of {@link JenkinsLogAnalysis} that a model may answer with a list of lines instead, as
 * small models do with the log lines of {@link JenkinsLogAnalysis#errorSignature()}. The lines are joined, one
 * per line, rather than the whole answer being thrown away.
 */
public class LinesDeserializer extends StdDeserializer<String> {

    public LinesDeserializer() {
        super(String.class);
    }

    @Override
    public String deserialize(JsonParser parser, DeserializationContext context) throws IOException {
        if (parser.currentToken() != JsonToken.START_ARRAY) {
            return context.readValue(parser, String.class);
        }
        List<String> lines = new ArrayList<>();
        JsonNode array = parser.readValueAsTree();
        for (JsonNode node : array) {
            if (!node.isNull()) {
                lines.add(node.asText().stripTrailing());
            }
        }
        return String.join("\n", lines);
    }
}
