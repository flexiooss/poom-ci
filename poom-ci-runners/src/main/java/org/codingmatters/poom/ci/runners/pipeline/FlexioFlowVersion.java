package org.codingmatters.poom.ci.runners.pipeline;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.codingmatters.poom.services.logging.CategorizedLogger;

import java.io.File;
import java.util.Optional;

/**
 * Version d'un dépôt au sens flexio-flow, lue dans le {@code flexio-flow.yml} de ses sources :
 * {@code <version>-dev} au niveau {@code dev}, {@code <version>} sinon. Fichier absent, illisible ou sans
 * version : pas de version. Ne lève jamais : la lecture ne doit pas gêner la pipeline.
 */
public class FlexioFlowVersion {
    static private final CategorizedLogger log = CategorizedLogger.getLogger(FlexioFlowVersion.class);

    public static final String FILE = "flexio-flow.yml";

    public static Optional<String> read(File sources) {
        try {
            File file = new File(sources, FILE);
            if (!file.isFile()) {
                return Optional.empty();
            }
            String version = null;
            String level = null;
            try (JsonParser parser = new YAMLFactory().createParser(file)) {
                if (parser.nextToken() != JsonToken.START_OBJECT) {
                    return Optional.empty();
                }
                // champs de premier niveau seulement ; les valeurs non scalaires sont ignorées
                while (parser.nextToken() == JsonToken.FIELD_NAME) {
                    String name = parser.currentName();
                    JsonToken value = parser.nextToken();
                    if (value.isScalarValue()) {
                        if ("version".equals(name)) {
                            version = parser.getValueAsString();
                        } else if ("level".equals(name)) {
                            level = parser.getValueAsString();
                        }
                    } else {
                        parser.skipChildren();
                    }
                }
            }
            if (version == null || version.isBlank()) {
                return Optional.empty();
            }
            version = version.trim();
            return Optional.of(level != null && "dev".equals(level.trim()) ? version + "-dev" : version);
        } catch (Exception e) {
            log.debug("couldn't read flexio-flow version from " + sources, e);
            return Optional.empty();
        }
    }
}
