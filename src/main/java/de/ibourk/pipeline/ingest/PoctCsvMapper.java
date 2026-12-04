package de.ibourk.pipeline.ingest;

import de.ibourk.pipeline.terminology.LoincMap;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import org.hl7.fhir.r4.model.Observation;
import org.hl7.fhir.r4.model.Observation.ObservationStatus;

/**
 * Maps the CSV export of the point-of-care testing system to lab Observations. The export is what a German
 * spreadsheet produces: semicolons, decimal commas, local time.
 *
 * <pre>patient_id;visit_number;measured_at;test_code;test_name;result;unit
 * 0b5f...;7c1e...;14.03.2024 09:41;U-PH;Urin pH (Streifen);6,5;pH</pre>
 */
public final class PoctCsvMapper {

    public static final String POCT = "POCT";
    public static final String HEADER = "patient_id;visit_number;measured_at;test_code;test_name;result;unit";
    public static final ZoneId ZONE = ZoneId.of("Europe/Berlin");
    public static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm");

    private final LoincMap terminology;

    public PoctCsvMapper(LoincMap terminology) {
        this.terminology = terminology;
    }

    /** Maps every row; throws {@link IllegalArgumentException} naming the line for a row it cannot read. */
    public List<Observation> map(String csv) {
        List<String> lines = csv.lines().filter(line -> !line.isBlank()).toList();
        if (lines.isEmpty() || !lines.get(0).strip().replace("﻿", "").equals(HEADER)) {
            throw new IllegalArgumentException("POCT export must start with the header " + HEADER);
        }
        List<Observation> observations = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) {
            String[] f = lines.get(i).split(";", -1);
            if (f.length != 7) {
                throw new IllegalArgumentException("POCT line " + (i + 1) + ": expected 7 columns");
            }
            try {
                LabResult result = new LabResult(
                        POCT,
                        f[0],
                        f[1].isBlank() ? null : f[1],
                        f[3],
                        f[4],
                        null,
                        f[5].replace(',', '.'),
                        f[6],
                        null,
                        null,
                        LocalDateTime.parse(f[2], TIME).atZone(ZONE).toInstant(),
                        ObservationStatus.FINAL);
                observations.add(result.toObservation(terminology));
            } catch (DateTimeParseException e) {
                throw new IllegalArgumentException("POCT line " + (i + 1) + ": measured_at is not dd.MM.yyyy HH:mm", e);
            }
        }
        return observations;
    }
}
