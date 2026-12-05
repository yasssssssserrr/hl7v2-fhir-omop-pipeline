package de.ibourk.pipeline.ingest;

import de.ibourk.pipeline.quality.LabRules;
import de.ibourk.pipeline.quality.Validation;
import de.ibourk.pipeline.terminology.LoincMap;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import org.hl7.fhir.r4.model.Observation;
import org.hl7.fhir.r4.model.Observation.ObservationStatus;

/**
 * Validates and maps one hospital's CSV export of the point-of-care testing system to lab Observations. The
 * export is what a German spreadsheet produces: semicolons, decimal commas, local time of the hospital. Each row
 * is a record of its own: a broken row is rejected, the others load.
 *
 * <pre>patient_id;visit_number;measured_at;test_code;test_name;result;unit
 * 0b5f...;7c1e...;14.03.2024 09:41;U-PH;Urin pH (Streifen);6,5;pH</pre>
 */
public final class PoctCsvMapper {

    public static final String POCT = "POCT";
    public static final String HEADER = "patient_id;visit_number;measured_at;test_code;test_name;result;unit";
    public static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm");

    /** One CSV row: its validation, and its observation unless the row was rejected. */
    public record Row(Validation validation, Observation observation) {}

    private final Hospital hospital;
    private final LoincMap terminology;
    private final LabRules rules;
    private final Clock clock;

    public PoctCsvMapper(Hospital hospital, LoincMap terminology, LabRules rules) {
        this(hospital, terminology, rules, Clock.systemUTC());
    }

    PoctCsvMapper(Hospital hospital, LoincMap terminology, LabRules rules, Clock clock) {
        this.hospital = hospital;
        this.terminology = terminology;
        this.rules = rules;
        this.clock = clock;
    }

    /** One {@link Row} per data line; a file without the header is one rejected row. */
    public List<Row> map(String csv) {
        List<String> lines = csv.lines().toList();
        if (lines.isEmpty() || !lines.get(0).strip().replace("﻿", "").equals(HEADER)) {
            Validation file = new Validation(hospital.id(), POCT, "header");
            file.reject("MALFORMED", "POCT export must start with the header " + HEADER);
            return List.of(new Row(file, null));
        }
        List<Row> rows = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) {
            if (lines.get(i).isBlank()) continue;
            Validation validation = new Validation(hospital.id(), POCT, "line " + (i + 1));
            Observation observation = row(lines.get(i).split(";", -1), validation);
            rows.add(new Row(validation, validation.rejected() ? null : observation));
        }
        return rows;
    }

    private Observation row(String[] f, Validation validation) {
        if (f.length != 7) {
            validation.reject("MALFORMED", "expected 7 columns, found " + f.length);
            return null;
        }
        if (f[0].isBlank()) {
            validation.reject("MISSING_PATIENT_ID", "patient_id is empty");
            return null;
        }
        if (!hospital.patientIdPattern().matcher(f[0]).matches()) {
            validation.reject("INVALID_PATIENT_ID", "patient_id '" + f[0] + "' does not match the patient id pattern of "
                    + hospital.id());
        }
        if (f[3].isBlank()) validation.reject("MISSING_FIELD", "test_code is empty");
        if (f[5].isBlank()) validation.reject("RESULT_MISSING", f[3] + ": result is empty");
        Instant time = null;
        try {
            time = LocalDateTime.parse(f[2], TIME).atZone(hospital.timeZone()).toInstant();
            if (time.isAfter(clock.instant().plus(Hl7v2Mapper.CLOCK_SKEW))) {
                validation.reject("FUTURE_TIMESTAMP", "measured_at " + f[2] + " is in the future");
            }
        } catch (DateTimeParseException e) {
            validation.reject("INVALID_TIMESTAMP", "measured_at '" + f[2] + "' is not dd.MM.yyyy HH:mm");
        }
        if (validation.rejected()) return null;
        LabResult result = new LabResult(
                hospital.id(),
                POCT,
                hospital.scoped(f[0]),
                f[1].isBlank() ? null : hospital.scoped(f[1]),
                f[3],
                f[4],
                null,
                f[5].replace(',', '.'),
                f[6],
                null,
                null,
                time,
                ObservationStatus.FINAL);
        result.check(terminology, rules, f[3], validation);
        return result.toObservation(terminology);
    }
}
