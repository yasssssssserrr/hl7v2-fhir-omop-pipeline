package de.ibourk.pipeline.terminology;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The terminology team's mapping table: a local lab code of a source system to LOINC and UCUM.
 * Loaded from {@code terminology/local-to-loinc.csv}.
 */
public final class LoincMap {

    public static final String LOINC_SYSTEM = "http://loinc.org";
    public static final String UCUM_SYSTEM = "http://unitsofmeasure.org";

    /** One row of the table. */
    public record Entry(String source, String localCode, String localDisplay, String loinc, String ucum) {}

    private final Map<String, Entry> byLocalCode;

    private LoincMap(Map<String, Entry> byLocalCode) {
        this.byLocalCode = byLocalCode;
    }

    public static LoincMap load() {
        try (InputStream in = LoincMap.class.getResourceAsStream("/terminology/local-to-loinc.csv")) {
            if (in == null) {
                throw new IllegalStateException("terminology/local-to-loinc.csv is missing from the classpath");
            }
            return parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Parses the CSV: a header line, then source,local_code,local_display,loinc,ucum (no quoted commas). */
    static LoincMap parse(String csv) {
        Map<String, Entry> entries = new LinkedHashMap<>();
        csv.lines().skip(1).filter(line -> !line.isBlank()).forEach(line -> {
            String[] f = line.split(",", -1);
            if (f.length != 5) {
                throw new IllegalArgumentException("Expected 5 columns in terminology row: " + line);
            }
            Entry entry = new Entry(f[0], f[1], f[2], f[3], f[4]);
            if (entries.put(key(entry.source(), entry.localCode()), entry) != null) {
                throw new IllegalArgumentException("Duplicate local code in terminology table: " + line);
            }
        });
        return new LoincMap(entries);
    }

    public Optional<Entry> lookup(String source, String localCode) {
        return Optional.ofNullable(byLocalCode.get(key(source, localCode)));
    }

    /** All rows, in file order. */
    public Collection<Entry> entries() {
        return byLocalCode.values();
    }

    /** The code system URI of a source system's local codes. */
    public static String localSystem(String source) {
        return "http://hospital.example.org/fhir/CodeSystem/" + source.toLowerCase();
    }

    private static String key(String source, String localCode) {
        return source + "|" + localCode;
    }
}
