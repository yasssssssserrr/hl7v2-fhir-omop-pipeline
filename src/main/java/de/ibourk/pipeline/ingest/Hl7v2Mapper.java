package de.ibourk.pipeline.ingest;

import ca.uhn.hl7v2.DefaultHapiContext;
import ca.uhn.hl7v2.HL7Exception;
import ca.uhn.hl7v2.HapiContext;
import ca.uhn.hl7v2.model.Message;
import ca.uhn.hl7v2.model.Primitive;
import ca.uhn.hl7v2.model.v251.message.ORU_R01;
import ca.uhn.hl7v2.model.v251.segment.OBR;
import ca.uhn.hl7v2.model.v251.segment.OBX;
import ca.uhn.hl7v2.parser.CanonicalModelClassFactory;
import ca.uhn.hl7v2.parser.PipeParser;
import ca.uhn.hl7v2.util.Terser;
import de.ibourk.pipeline.terminology.LoincMap;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.hl7.fhir.r4.model.Coding;
import org.hl7.fhir.r4.model.DateType;
import org.hl7.fhir.r4.model.Encounter;
import org.hl7.fhir.r4.model.Enumerations.AdministrativeGender;
import org.hl7.fhir.r4.model.Observation.ObservationStatus;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.Period;
import org.hl7.fhir.r4.model.Reference;
import org.hl7.fhir.r4.model.Resource;

/**
 * Maps HL7 v2 messages to FHIR R4, following the HL7 Version 2 to FHIR implementation guide. ADT A01/A03/A04
 * give a {@link Patient} and an {@link Encounter}; ORU^R01 gives lab {@link org.hl7.fhir.r4.model.Observation}s
 * only, because ADT owns the patient and the visit.
 */
public final class Hl7v2Mapper {

    public static final String LIS = "LIS";
    public static final String MRN_SYSTEM = "http://hospital.example.org/fhir/sid/mrn";
    public static final String VISIT_SYSTEM = "http://hospital.example.org/fhir/sid/visit-number";
    private static final String ACT_CODE = "http://terminology.hl7.org/CodeSystem/v3-ActCode";
    private static final DateTimeFormatter V2_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final Pattern V2_TIME = Pattern.compile("(\\d{12})(\\d{2})?(?:\\.\\d{1,4})?([+-]\\d{4})?");
    private static final DateTimeFormatter V2_SECONDS = DateTimeFormatter.ofPattern("uuuuMMddHHmmss");

    private final PipeParser parser;
    private final LoincMap terminology;

    public Hl7v2Mapper(LoincMap terminology) {
        HapiContext context = new DefaultHapiContext();
        // parse every version into the v2.5.1 structures
        context.setModelClassFactory(new CanonicalModelClassFactory("2.5.1"));
        this.parser = context.getPipeParser();
        this.terminology = terminology;
    }

    /**
     * Splits a file of messages, one segment per line, into ER7 strings with carriage-return segment separators.
     * A message starts at each MSH line.
     */
    public static List<String> splitMessages(String file) {
        List<String> messages = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String line : file.split("\\r\\n|\\r|\\n")) {
            if (line.isBlank()) continue;
            if (line.startsWith("MSH|") && current.length() > 0) {
                messages.add(current.toString());
                current.setLength(0);
            }
            current.append(line).append('\r');
        }
        if (current.length() > 0) messages.add(current.toString());
        return messages;
    }

    /** Maps one message; throws {@link HL7Exception} for a message it cannot parse or does not support. */
    public List<Resource> map(String er7) throws HL7Exception {
        Message message = parser.parse(er7);
        Terser terser = new Terser(message);
        String type = terser.get("/MSH-9-1");
        String trigger = terser.get("/MSH-9-2");
        if ("ADT".equals(type) && List.of("A01", "A03", "A04").contains(trigger)) {
            return List.of(patient(terser), encounter(terser, trigger));
        }
        if ("ORU".equals(type) && "R01".equals(trigger)) {
            return observations((ORU_R01) message, terser);
        }
        throw new HL7Exception("Unsupported message type " + type + "^" + trigger);
    }

    private static Patient patient(Terser t) throws HL7Exception {
        String mrn = required(t, "/.PID-3-1");
        Patient patient = new Patient();
        patient.setId(mrn);
        patient.addIdentifier().setSystem(MRN_SYSTEM).setValue(mrn);
        var name = patient.addName().setFamily(t.get("/.PID-5-1"));
        for (String given : new String[] {t.get("/.PID-5-2"), t.get("/.PID-5-3")}) {
            if (given != null) name.addGiven(given);
        }
        String birth = t.get("/.PID-7-1");
        if (birth != null) {
            patient.setBirthDateElement(new DateType(java.sql.Date.valueOf(LocalDate.parse(birth.substring(0, 8), V2_DATE))));
        }
        patient.setGender(gender(t.get("/.PID-8")));
        if (t.get("/.PID-11-3") != null) {
            patient.addAddress()
                    .addLine(t.get("/.PID-11-1"))
                    .setCity(t.get("/.PID-11-3"))
                    .setState(t.get("/.PID-11-4"))
                    .setPostalCode(t.get("/.PID-11-5"))
                    .setCountry(t.get("/.PID-11-6"));
        }
        return patient;
    }

    static AdministrativeGender gender(String v2) {
        if (v2 == null) return AdministrativeGender.UNKNOWN;
        return switch (v2) {
            case "M" -> AdministrativeGender.MALE;
            case "F" -> AdministrativeGender.FEMALE;
            case "O", "A" -> AdministrativeGender.OTHER;
            default -> AdministrativeGender.UNKNOWN;
        };
    }

    private static Encounter encounter(Terser t, String trigger) throws HL7Exception {
        String visit = required(t, "/.PV1-19-1");
        Encounter encounter = new Encounter()
                .setStatus("A03".equals(trigger) ? Encounter.EncounterStatus.FINISHED : Encounter.EncounterStatus.INPROGRESS)
                .setClass_(encounterClass(t.get("/.PV1-2")))
                .setSubject(new Reference("Patient/" + required(t, "/.PID-3-1")));
        encounter.setId(visit);
        encounter.addIdentifier().setSystem(VISIT_SYSTEM).setValue(visit);
        Period period = new Period();
        String admit = t.get("/.PV1-44-1");
        String discharge = t.get("/.PV1-45-1");
        if (admit != null) period.setStart(Date.from(instant(admit)));
        if (discharge != null) period.setEnd(Date.from(instant(discharge)));
        return encounter.setPeriod(period);
    }

    static Coding encounterClass(String patientClass) {
        String v2 = patientClass == null ? "" : patientClass;
        return switch (v2) {
            case "I" -> new Coding(ACT_CODE, "IMP", "inpatient encounter");
            case "E" -> new Coding(ACT_CODE, "EMER", "emergency");
            default -> new Coding(ACT_CODE, "AMB", "ambulatory");
        };
    }

    private List<Resource> observations(ORU_R01 oru, Terser t) throws HL7Exception {
        String patientId = required(t, "/.PID-3-1");
        String encounterId = t.get("/.PV1-19-1");
        List<Resource> resources = new ArrayList<>();
        for (var patientResult : oru.getPATIENT_RESULTAll()) {
            for (var order : patientResult.getORDER_OBSERVATIONAll()) {
                OBR obr = order.getOBR();
                for (var observation : order.getOBSERVATIONAll()) {
                    OBX obx = observation.getOBX();
                    if (obx.getObservationValueReps() == 0
                            || !(obx.getObservationValue(0).getData() instanceof Primitive value)
                            || value.getValue() == null) {
                        continue; // no result in OBX-5, e.g. a cancelled test
                    }
                    String time = obx.getDateTimeOfTheObservation().getTime().getValue();
                    if (time == null) time = obr.getObservationDateTime().getTime().getValue();
                    if (time == null) throw new HL7Exception("OBX without OBX-14 or OBR-7 time");
                    String[] range = referenceRange(obx.getReferencesRange().getValue());
                    resources.add(new LabResult(
                            LIS,
                            patientId,
                            encounterId,
                            obx.getObservationIdentifier().getIdentifier().getValue(),
                            obx.getObservationIdentifier().getText().getValue(),
                            obx.getObservationSubID().getValue(),
                            value.getValue(),
                            obx.getUnits().getIdentifier().getValue(),
                            range == null ? null : new BigDecimal(range[0]),
                            range == null ? null : new BigDecimal(range[1]),
                            instant(time),
                            status(obx.getObservationResultStatus().getValue()))
                            .toObservation(terminology));
                }
            }
        }
        return resources;
    }

    /** OBX-7 as "low-high", or {@code null} when absent or in another form. */
    static String[] referenceRange(String obx7) {
        if (obx7 == null || !obx7.matches("\\d+(\\.\\d+)?-\\d+(\\.\\d+)?")) return null;
        return obx7.split("-");
    }

    static ObservationStatus status(String obx11) {
        if (obx11 == null) return ObservationStatus.UNKNOWN;
        return switch (obx11) {
            case "F" -> ObservationStatus.FINAL;
            case "C" -> ObservationStatus.CORRECTED;
            case "P" -> ObservationStatus.PRELIMINARY;
            default -> ObservationStatus.UNKNOWN;
        };
    }

    /**
     * A v2 DTM to minute precision or finer: {@code YYYYMMDDHHMM[SS[.S+]][+/-ZZZZ]}.
     * shortcut: a time without offset is read as UTC; add a source time zone setting if a feed needs it.
     */
    static Instant instant(String dtm) {
        Matcher m = V2_TIME.matcher(dtm);
        if (!m.matches()) {
            throw new IllegalArgumentException("Not a v2 date/time to the minute: " + dtm);
        }
        LocalDateTime time = LocalDateTime.parse(m.group(1) + (m.group(2) == null ? "00" : m.group(2)), V2_SECONDS);
        return time.toInstant(m.group(3) == null ? ZoneOffset.UTC : ZoneOffset.of(m.group(3)));
    }

    private static String required(Terser t, String path) throws HL7Exception {
        String value = t.get(path);
        if (value == null || value.isBlank()) {
            throw new HL7Exception("Missing required field " + path);
        }
        return value;
    }
}
