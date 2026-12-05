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
import de.ibourk.pipeline.quality.LabRules;
import de.ibourk.pipeline.quality.Validation;
import de.ibourk.pipeline.quality.Validation.Category;
import de.ibourk.pipeline.terminology.LoincMap;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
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
 * Validates and maps the HL7 v2 messages of one hospital to FHIR R4, following the HL7 Version 2 to FHIR
 * implementation guide. ADT A01/A03/A04 give a {@link Patient} and an {@link Encounter}; ORU^R01 gives lab
 * {@link org.hl7.fhir.r4.model.Observation}s only, because ADT owns the patient and the visit. A message with a
 * technical error is rejected as a whole and gives no resources.
 */
public final class Hl7v2Mapper {

    public static final String LIS = "LIS";
    private static final String ACT_CODE = "http://terminology.hl7.org/CodeSystem/v3-ActCode";
    private static final Pattern V2_TIME = Pattern.compile("(\\d{12})(\\d{2})?(?:\\.\\d{1,4})?([+-]\\d{4})?");
    private static final DateTimeFormatter V2_SECONDS = DateTimeFormatter.ofPattern("uuuuMMddHHmmss");
    private static final DateTimeFormatter V2_DATE = DateTimeFormatter.ofPattern("uuuuMMdd");
    /** Clocks of source systems drift; a time this far ahead of ours is still accepted. */
    static final Duration CLOCK_SKEW = Duration.ofHours(1);

    private final PipeParser parser;
    private final Hospital hospital;
    private final LoincMap terminology;
    private final LabRules rules;
    private final Clock clock;

    public Hl7v2Mapper(Hospital hospital, LoincMap terminology, LabRules rules) {
        this(hospital, terminology, rules, Clock.systemUTC());
    }

    Hl7v2Mapper(Hospital hospital, LoincMap terminology, LabRules rules, Clock clock) {
        HapiContext context = new DefaultHapiContext();
        // parse every version into the v2.5.1 structures
        context.setModelClassFactory(new CanonicalModelClassFactory("2.5.1"));
        this.parser = context.getPipeParser();
        this.hospital = hospital;
        this.terminology = terminology;
        this.rules = rules;
        this.clock = clock;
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

    /** MSH-10, read without parsing, to name a message that may not parse. */
    public static String controlId(String er7) {
        String[] fields = er7.split("\r", 2)[0].split("\\|", -1);
        return fields.length > 9 && !fields[9].isBlank() ? fields[9] : "(no MSH-10)";
    }

    /** A validation for one message of this hospital. */
    public Validation validation(String er7) {
        return new Validation(hospital.id(), LIS, controlId(er7));
    }

    /** Maps one message, recording what is wrong with it; returns no resources if it is rejected. */
    public List<Resource> map(String er7, Validation validation) {
        Message message;
        try {
            message = parser.parse(er7);
        } catch (HL7Exception e) {
            validation.reject("MALFORMED", "Not a parseable HL7 v2 message: " + e.getMessage());
            return List.of();
        }
        try {
            List<Resource> resources = map(message, new Fields(new Terser(message), validation));
            return validation.rejected() ? List.of() : resources;
        } catch (HL7Exception e) {
            validation.reject("MALFORMED", e.getMessage());
            return List.of();
        }
    }

    private List<Resource> map(Message message, Fields f) throws HL7Exception {
        String type = f.get("/MSH-9-1");
        String trigger = f.get("/MSH-9-2");
        if (!hospital.facility().equals(f.get("/MSH-4-1"))) {
            f.validation.reject("UNEXPECTED_FACILITY", "MSH-4 is '" + f.get("/MSH-4-1") + "', expected "
                    + hospital.facility() + " for hospital " + hospital.id());
        }
        String mrn = f.required("/.PID-3-1", "MISSING_PATIENT_ID");
        if (mrn != null && !hospital.patientIdPattern().matcher(mrn).matches()) {
            f.validation.reject("INVALID_PATIENT_ID", "PID-3 '" + mrn + "' does not match the patient id pattern of "
                    + hospital.id());
        }
        if ("ADT".equals(type) && List.of("A01", "A03", "A04").contains(trigger)) {
            return List.of(patient(f, mrn), encounter(f, trigger, mrn));
        }
        if ("ORU".equals(type) && "R01".equals(trigger)) {
            return observations((ORU_R01) message, f, mrn);
        }
        f.validation.reject("UNSUPPORTED_MESSAGE", "Unsupported message type " + type + "^" + trigger);
        return List.of();
    }

    private Patient patient(Fields f, String mrn) throws HL7Exception {
        Patient patient = new Patient();
        patient.setId(hospital.scoped(String.valueOf(mrn)));
        patient.addIdentifier().setSystem(hospital.identifierSystem("mrn")).setValue(mrn);
        patient.setManagingOrganization(new Reference("Organization/" + hospital.id()));
        var name = patient.addName().setFamily(f.get("/.PID-5-1"));
        for (String given : new String[] {f.get("/.PID-5-2"), f.get("/.PID-5-3")}) {
            if (given != null) name.addGiven(given);
        }
        LocalDate birth = f.date("/.PID-7-1");
        if (birth != null) patient.setBirthDateElement(new DateType(java.sql.Date.valueOf(birth)));
        patient.setGender(gender(f.get("/.PID-8")));
        if (f.get("/.PID-11-3") != null) {
            patient.addAddress()
                    .addLine(f.get("/.PID-11-1"))
                    .setCity(f.get("/.PID-11-3"))
                    .setState(f.get("/.PID-11-4"))
                    .setPostalCode(f.get("/.PID-11-5"))
                    .setCountry(f.get("/.PID-11-6"));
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

    private Encounter encounter(Fields f, String trigger, String mrn) throws HL7Exception {
        String visit = f.required("/.PV1-19-1", "MISSING_VISIT_NUMBER");
        Encounter encounter = new Encounter()
                .setStatus("A03".equals(trigger) ? Encounter.EncounterStatus.FINISHED : Encounter.EncounterStatus.INPROGRESS)
                .setClass_(encounterClass(f.get("/.PV1-2")))
                .setSubject(new Reference("Patient/" + hospital.scoped(String.valueOf(mrn))))
                .setServiceProvider(new Reference("Organization/" + hospital.id()));
        encounter.setId(hospital.scoped(String.valueOf(visit)));
        encounter.addIdentifier().setSystem(hospital.identifierSystem("visit-number")).setValue(visit);
        Period period = new Period();
        Instant admit = f.time("/.PV1-44-1");
        Instant discharge = f.time("/.PV1-45-1");
        if (admit != null) period.setStart(Date.from(admit));
        if (discharge != null) period.setEnd(Date.from(discharge));
        if ("A03".equals(trigger) && discharge == null) {
            f.validation.reject("MISSING_TIMESTAMP", "A03 without discharge time in PV1-45");
        }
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

    private List<Resource> observations(ORU_R01 oru, Fields f, String mrn) throws HL7Exception {
        String visit = f.get("/.PV1-19-1");
        List<Resource> resources = new ArrayList<>();
        for (var patientResult : oru.getPATIENT_RESULTAll()) {
            for (var order : patientResult.getORDER_OBSERVATIONAll()) {
                OBR obr = order.getOBR();
                for (var observation : order.getOBSERVATIONAll()) {
                    OBX obx = observation.getOBX();
                    String code = obx.getObservationIdentifier().getIdentifier().getValue();
                    String what = "OBX " + obx.getSetIDOBX().getValue() + " " + code;
                    if (obx.getObservationValueReps() == 0
                            || !(obx.getObservationValue(0).getData() instanceof Primitive value)
                            || value.getValue() == null) {
                        f.validation.warn(Category.TECHNICAL, "RESULT_MISSING", what + ": no result in OBX-5 (status "
                                + obx.getObservationResultStatus().getValue() + ")");
                        continue;
                    }
                    if (code == null) {
                        f.validation.reject("MISSING_FIELD", what + ": no code in OBX-3");
                        continue;
                    }
                    String raw = obx.getDateTimeOfTheObservation().getTime().getValue();
                    if (raw == null) raw = obr.getObservationDateTime().getTime().getValue();
                    Instant time = f.time(raw, what + " OBX-14/OBR-7");
                    if (time == null) {
                        f.validation.reject("MISSING_TIMESTAMP", what + ": no time in OBX-14 or OBR-7");
                        continue;
                    }
                    String[] range = referenceRange(obx.getReferencesRange().getValue());
                    LabResult result = new LabResult(
                            hospital.id(),
                            LIS,
                            hospital.scoped(String.valueOf(mrn)),
                            visit == null ? null : hospital.scoped(visit),
                            code,
                            obx.getObservationIdentifier().getText().getValue(),
                            obx.getObservationSubID().getValue(),
                            value.getValue(),
                            obx.getUnits().getIdentifier().getValue(),
                            range == null ? null : new BigDecimal(range[0]),
                            range == null ? null : new BigDecimal(range[1]),
                            time,
                            status(obx.getObservationResultStatus().getValue()));
                    result.check(terminology, rules, what, f.validation);
                    resources.add(result.toObservation(terminology));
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
     * A v2 DTM to minute precision or finer: {@code YYYYMMDDHHMM[SS[.S+]][+/-ZZZZ]}. A time without offset is
     * local time of the sending hospital: daylight saving time applies, a time in the spring gap moves forward
     * and a time in the autumn overlap takes the earlier offset ({@link LocalDateTime#atZone}).
     */
    static Instant instant(String dtm, ZoneId zone) {
        Matcher m = V2_TIME.matcher(dtm);
        if (!m.matches()) {
            throw new DateTimeParseException("Not a v2 date/time to the minute", dtm, 0);
        }
        LocalDateTime time = LocalDateTime.parse(m.group(1) + (m.group(2) == null ? "00" : m.group(2)), V2_SECONDS);
        return m.group(3) == null ? time.atZone(zone).toInstant() : time.toInstant(ZoneOffset.of(m.group(3)));
    }

    /** Field access for one message that records missing and bad values instead of throwing. */
    private final class Fields {
        private final Terser terser;
        private final Validation validation;

        Fields(Terser terser, Validation validation) {
            this.terser = terser;
            this.validation = validation;
        }

        String get(String path) throws HL7Exception {
            String value = terser.get(path);
            return value == null || value.isBlank() ? null : value;
        }

        String required(String path, String code) throws HL7Exception {
            String value = get(path);
            if (value == null) validation.reject(code, "Missing required field " + path.replace("/.", ""));
            return value;
        }

        Instant time(String path) throws HL7Exception {
            return time(get(path), path.replace("/.", ""));
        }

        /** A time in the past (allowing for clock skew), or {@code null} if absent; a bad one is recorded. */
        Instant time(String raw, String what) {
            if (raw == null) return null;
            try {
                Instant time = instant(raw, hospital.timeZone());
                if (time.isAfter(clock.instant().plus(CLOCK_SKEW))) {
                    validation.reject("FUTURE_TIMESTAMP", what + ": " + raw + " is in the future");
                }
                return time;
            } catch (DateTimeException e) { // also an offset such as +9999
                validation.reject("INVALID_TIMESTAMP", what + ": '" + raw + "' is not a valid v2 date/time");
                return null;
            }
        }

        LocalDate date(String path) throws HL7Exception {
            String raw = get(path);
            if (raw == null) return null;
            try {
                LocalDate date = LocalDate.parse(raw.length() >= 8 ? raw.substring(0, 8) : raw, V2_DATE);
                if (date.isAfter(LocalDate.now(clock))) {
                    validation.reject("FUTURE_TIMESTAMP", path.replace("/.", "") + ": " + raw + " is in the future");
                }
                return date;
            } catch (DateTimeParseException e) {
                validation.reject("INVALID_TIMESTAMP", path.replace("/.", "") + ": '" + raw + "' is not a valid date");
                return null;
            }
        }
    }
}
