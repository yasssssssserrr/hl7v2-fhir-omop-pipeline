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
 * The terminology team's mapping table: a local lab code of one hospital's source system to LOINC and UCUM.
 * Loaded from {@code terminology/local-to-loinc.csv}. Local codes are only unique within a hospital and source
 * system, so every lookup takes all three. Only {@link Status#APPROVED} rows are applied to data; a
 * {@link Status#PENDING} row is a proposal waiting for review.
 */
public final class LoincMap {

    public static final String LOINC_SYSTEM = "http://loinc.org";
    public static final String UCUM_SYSTEM = "http://unitsofmeasure.org";
    private static final String LOCAL_SYSTEM_BASE = "http://hospital.example.org/fhir/CodeSystem/";
    private static final String HEADER = "hospital,source,local_code,local_display,loinc,ucum,status,version";

    public enum Status { PENDING, APPROVED, REJECTED }

    /** One row of the table. {@code version} counts the reviewed changes of the row. */
    public record Entry(String hospital, String source, String localCode, String localDisplay, String loinc,
            String ucum, Status status, int version) {

        public boolean approved() {
            return status == Status.APPROVED;
        }
    }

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

    /** Parses the CSV: the header line, then one row per local code (no quoted commas). */
    static LoincMap parse(String csv) {
        var lines = csv.lines().filter(line -> !line.isBlank()).toList();
        if (lines.isEmpty() || !lines.get(0).strip().equals(HEADER)) {
            throw new IllegalArgumentException("Terminology table must start with the header " + HEADER);
        }
        Map<String, Entry> entries = new LinkedHashMap<>();
        for (String line : lines.subList(1, lines.size())) {
            String[] f = line.split(",", -1);
            if (f.length != 8) {
                throw new IllegalArgumentException("Expected 8 columns in terminology row: " + line);
            }
            Entry entry;
            try {
                entry = new Entry(f[0], f[1], f[2], f[3], f[4], f[5], Status.valueOf(f[6]), Integer.parseInt(f[7]));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Bad status or version in terminology row: " + line, e);
            }
            if (entry.approved() && (entry.loinc().isBlank() || entry.ucum().isBlank())) {
                throw new IllegalArgumentException("An approved mapping needs a LOINC code and a UCUM unit: " + line);
            }
            if (entries.put(key(entry.hospital(), entry.source(), entry.localCode()), entry) != null) {
                throw new IllegalArgumentException("Duplicate local code in terminology table: " + line);
            }
        }
        return new LoincMap(entries);
    }

    /** The row for a local code, whatever its status. */
    public Optional<Entry> lookup(String hospital, String source, String localCode) {
        return Optional.ofNullable(byLocalCode.get(key(hospital, source, localCode)));
    }

    /** The mapping to apply to data: the row for a local code if it is approved. */
    public Optional<Entry> approved(String hospital, String source, String localCode) {
        return lookup(hospital, source, localCode).filter(Entry::approved);
    }

    /** All rows, in file order. */
    public Collection<Entry> entries() {
        return byLocalCode.values();
    }

    /** The code system URI of one hospital's source system, e.g. {@code .../CodeSystem/nord/lis}. */
    public static String localSystem(String hospital, String source) {
        return LOCAL_SYSTEM_BASE + hospital + "/" + source.toLowerCase();
    }

    /**
     * Where a local code came from, as {@code hospital/source/code} with the source in capitals; {@code null} for
     * a system that is not a local one. Used as OMOP {@code measurement_source_value}.
     */
    public static String sourceValue(String system, String code) {
        if (system == null || !system.startsWith(LOCAL_SYSTEM_BASE)) return null;
        String[] parts = system.substring(LOCAL_SYSTEM_BASE.length()).split("/", 2);
        if (parts.length != 2) return null;
        return parts[0] + "/" + parts[1].toUpperCase() + "/" + code;
    }

    private static String key(String hospital, String source, String localCode) {
        return hospital + "|" + source + "|" + localCode;
    }
}
