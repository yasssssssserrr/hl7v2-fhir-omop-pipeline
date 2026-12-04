package de.ibourk.pipeline.ingest;

import de.ibourk.pipeline.terminology.LoincMap;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;
import org.hl7.fhir.r4.model.CodeableConcept;
import org.hl7.fhir.r4.model.DateTimeType;
import org.hl7.fhir.r4.model.Observation;
import org.hl7.fhir.r4.model.Observation.ObservationStatus;
import org.hl7.fhir.r4.model.Quantity;
import org.hl7.fhir.r4.model.Reference;
import org.hl7.fhir.r4.model.StringType;

/**
 * One lab result as a source system sent it, in local codes. ORU OBX segments and POCT CSV rows both become a
 * {@code LabResult} and then the same FHIR {@link Observation}.
 *
 * @param subId     tells apart results with the same code at the same time (OBX-4), or {@code null}
 * @param value     the result as sent: a number for numeric results, otherwise text
 * @param rangeLow  reference range, or {@code null}
 * @param rangeHigh reference range, or {@code null}
 */
public record LabResult(
        String source,
        String patientId,
        String encounterId,
        String localCode,
        String localDisplay,
        String subId,
        String value,
        String unit,
        BigDecimal rangeLow,
        BigDecimal rangeHigh,
        Instant effective,
        ObservationStatus status) {

    private static final String CATEGORY_SYSTEM = "http://terminology.hl7.org/CodeSystem/observation-category";

    /** Maps to a FHIR Observation, adding the LOINC coding and UCUM unit when the local code is in the table. */
    public Observation toObservation(LoincMap terminology) {
        var mapping = terminology.lookup(source, localCode);
        CodeableConcept code = new CodeableConcept().setText(localDisplay);
        mapping.ifPresent(m -> code.addCoding().setSystem(LoincMap.LOINC_SYSTEM).setCode(m.loinc()));
        code.addCoding().setSystem(LoincMap.localSystem(source)).setCode(localCode).setDisplay(localDisplay);

        Observation observation = new Observation()
                .setStatus(status)
                .setCode(code)
                .setSubject(new Reference("Patient/" + patientId))
                .setEffective(new DateTimeType(Date.from(effective)));
        observation.setId(id());
        observation.addCategory().addCoding().setSystem(CATEGORY_SYSTEM).setCode("laboratory");
        if (encounterId != null) {
            observation.setEncounter(new Reference("Encounter/" + encounterId));
        }

        BigDecimal number = numberOrNull(value);
        if (number != null) {
            Quantity quantity = new Quantity().setValue(number).setUnit(unit);
            mapping.ifPresent(m -> quantity.setSystem(LoincMap.UCUM_SYSTEM).setCode(m.ucum()));
            observation.setValue(quantity);
        } else {
            observation.setValue(new StringType(value));
        }
        if (rangeLow != null || rangeHigh != null) {
            var range = observation.addReferenceRange();
            if (rangeLow != null) range.setLow(new Quantity().setValue(rangeLow).setUnit(unit));
            if (rangeHigh != null) range.setHigh(new Quantity().setValue(rangeHigh).setUnit(unit));
        }
        return observation;
    }

    /**
     * A name-based UUID of source, patient, time, local code and sub-ID: the same result always gets the same id,
     * so a corrected result replaces the earlier one and a second run creates nothing new.
     */
    String id() {
        String name = String.join("|", source, patientId, effective.toString(), localCode);
        if (subId != null) name += "|" + subId;
        return UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static BigDecimal numberOrNull(String value) {
        try {
            return new BigDecimal(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
