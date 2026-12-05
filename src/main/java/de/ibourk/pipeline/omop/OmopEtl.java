package de.ibourk.pipeline.omop;

import de.ibourk.pipeline.terminology.LoincMap;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.hl7.fhir.r4.model.Coding;
import org.hl7.fhir.r4.model.Encounter;
import org.hl7.fhir.r4.model.Enumerations.AdministrativeGender;
import org.hl7.fhir.r4.model.Observation;
import org.hl7.fhir.r4.model.Organization;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.Quantity;
import org.hl7.fhir.r4.model.Reference;
import org.hl7.fhir.r4.model.Resource;

/**
 * Rebuilds the OMOP CDM 5.4 tables from FHIR Organizations (care sites), Patients, Encounters and lab
 * Observations. Integer ids follow the order of the FHIR ids, so the same input gives the same tables, and a run
 * that fails leaves the previous tables untouched (one transaction).
 */
public final class OmopEtl {

    public static final int MALE = 8507;
    public static final int FEMALE = 8532;
    public static final int INPATIENT_VISIT = 9201;
    public static final int OUTPATIENT_VISIT = 9202;
    public static final int EMERGENCY_VISIT = 9203;
    public static final int EHR = 32817;
    private static final List<String> TABLES =
            List.of("measurement", "visit_occurrence", "observation_period", "person", "care_site", "concept");

    /** Rows written per table, and measurements without a standard concept. */
    public record Counts(int careSites, int persons, int visits, int measurements, int unmappedMeasurements) {}

    private OmopEtl() {}

    public static Counts rebuild(Connection db, List<Organization> organizations, List<Patient> patients,
            List<Encounter> encounters, List<Observation> observations) throws SQLException {
        boolean autoCommit = db.getAutoCommit();
        db.setAutoCommit(false);
        try {
            createSchema(db);
            Map<String, Integer> loincConcepts = loincConcepts(db);
            Map<String, Integer> careSites = careSites(db, organizations);
            Map<String, Integer> persons = persons(db, patients, careSites);
            Map<String, Integer> visits = visits(db, encounters, persons, careSites);
            int[] measured = measurements(db, observations, persons, visits, loincConcepts);
            observationPeriods(db);
            db.commit();
            return new Counts(careSites.size(), persons.size(), visits.size(), measured[0], measured[1]);
        } catch (SQLException | RuntimeException e) {
            db.rollback();
            throw e;
        } finally {
            db.setAutoCommit(autoCommit);
        }
    }

    private static void createSchema(Connection db) throws SQLException {
        try (Statement st = db.createStatement()) {
            for (String table : TABLES) {
                st.execute("DROP TABLE IF EXISTS " + table);
            }
            for (String ddl : resource("/omop/ddl.sql").replaceAll("(?m)^--.*$", "").split(";")) {
                if (!ddl.isBlank()) st.execute(ddl);
            }
            // DuckDB's CSV reader handles the quoted names; it needs a file, and the CSV may sit inside the jar
            Path concepts = Files.createTempFile("concept", ".csv");
            try {
                Files.writeString(concepts, resource("/omop/concept.csv"));
                st.execute("INSERT INTO concept (concept_id, concept_name, domain_id, vocabulary_id, concept_class_id, "
                        + "standard_concept, concept_code) SELECT * FROM read_csv('"
                        + concepts.toString().replace("'", "''") + "', header = true, all_varchar = true)");
            } finally {
                Files.deleteIfExists(concepts);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Map<String, Integer> loincConcepts(Connection db) throws SQLException {
        Map<String, Integer> concepts = new HashMap<>();
        try (Statement st = db.createStatement();
                var rs = st.executeQuery(
                        "SELECT concept_code, concept_id FROM concept WHERE vocabulary_id = 'LOINC' AND standard_concept = 'S'")) {
            while (rs.next()) concepts.put(rs.getString(1), rs.getInt(2));
        }
        return concepts;
    }

    /** One care site per hospital; the source value is the hospital id. */
    private static Map<String, Integer> careSites(Connection db, List<Organization> organizations) throws SQLException {
        Map<String, Integer> ids = new HashMap<>();
        try (PreparedStatement ps = db.prepareStatement(
                "INSERT INTO care_site (care_site_id, care_site_name, care_site_source_value) VALUES (?, ?, ?)")) {
            for (Organization organization : sortedById(organizations)) {
                int id = ids.size() + 1;
                ps.setInt(1, id);
                ps.setString(2, organization.getName());
                ps.setString(3, organization.getIdElement().getIdPart());
                ps.addBatch();
                ids.put(organization.getIdElement().getIdPart(), id);
            }
            ps.executeBatch();
        }
        return ids;
    }

    private static Map<String, Integer> persons(Connection db, List<Patient> patients, Map<String, Integer> careSites)
            throws SQLException {
        Map<String, Integer> ids = new HashMap<>();
        try (PreparedStatement ps = db.prepareStatement("INSERT INTO person (person_id, gender_concept_id, year_of_birth, "
                + "month_of_birth, day_of_birth, birth_datetime, race_concept_id, ethnicity_concept_id, person_source_value, "
                + "gender_source_value, care_site_id) VALUES (?, ?, ?, ?, ?, ?, 0, 0, ?, ?, ?)")) {
            for (Patient patient : sortedById(patients)) {
                if (!patient.hasBirthDate()) continue; // year_of_birth is required in OMOP
                int id = ids.size() + 1;
                var birth = patient.getBirthDateElement();
                ps.setInt(1, id);
                ps.setInt(2, genderConcept(patient.getGender()));
                ps.setInt(3, birth.getYear());
                ps.setInt(4, birth.getMonth() + 1); // DateType months are 0-based
                ps.setInt(5, birth.getDay());
                ps.setTimestamp(6, Timestamp.valueOf(LocalDateTime.of(birth.getYear(), birth.getMonth() + 1, birth.getDay(), 0, 0)));
                ps.setString(7, patient.getIdElement().getIdPart());
                ps.setString(8, patient.hasGender() ? patient.getGender().toCode() : null);
                setInt(ps, 9, careSites.get(idOf(patient.getManagingOrganization())));
                ps.addBatch();
                ids.put(patient.getIdElement().getIdPart(), id);
            }
            ps.executeBatch();
        }
        return ids;
    }

    static int genderConcept(AdministrativeGender gender) {
        if (gender == AdministrativeGender.MALE) return MALE;
        if (gender == AdministrativeGender.FEMALE) return FEMALE;
        return 0;
    }

    private static Map<String, Integer> visits(Connection db, List<Encounter> encounters, Map<String, Integer> persons,
            Map<String, Integer> careSites) throws SQLException {
        Map<String, Integer> ids = new HashMap<>();
        try (PreparedStatement ps = db.prepareStatement("INSERT INTO visit_occurrence (visit_occurrence_id, person_id, "
                + "visit_concept_id, visit_start_date, visit_start_datetime, visit_end_date, visit_end_datetime, "
                + "visit_type_concept_id, visit_source_value, care_site_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            for (Encounter encounter : sortedById(encounters)) {
                Integer person = persons.get(idOf(encounter.getSubject()));
                if (person == null || !encounter.getPeriod().hasStart()) continue;
                int id = ids.size() + 1;
                LocalDateTime start = utc(encounter.getPeriod().getStart());
                // OMOP requires an end date; an open visit ends on its start date by convention
                LocalDateTime end = encounter.getPeriod().hasEnd() ? utc(encounter.getPeriod().getEnd()) : start;
                String visitClass = encounter.getClass_().getCode();
                ps.setInt(1, id);
                ps.setInt(2, person);
                ps.setInt(3, visitConcept(visitClass));
                ps.setDate(4, Date.valueOf(start.toLocalDate()));
                ps.setTimestamp(5, Timestamp.valueOf(start));
                ps.setDate(6, Date.valueOf(end.toLocalDate()));
                ps.setTimestamp(7, Timestamp.valueOf(end));
                ps.setInt(8, EHR);
                ps.setString(9, visitClass);
                setInt(ps, 10, careSites.get(idOf(encounter.getServiceProvider())));
                ps.addBatch();
                ids.put(encounter.getIdElement().getIdPart(), id);
            }
            ps.executeBatch();
        }
        return ids;
    }

    static int visitConcept(String encounterClass) {
        if ("IMP".equals(encounterClass)) return INPATIENT_VISIT;
        if ("EMER".equals(encounterClass)) return EMERGENCY_VISIT;
        return OUTPATIENT_VISIT;
    }

    /** @return {rows written, of which without a standard concept} */
    private static int[] measurements(Connection db, List<Observation> observations, Map<String, Integer> persons,
            Map<String, Integer> visits, Map<String, Integer> loincConcepts) throws SQLException {
        int written = 0;
        int unmapped = 0;
        try (PreparedStatement ps = db.prepareStatement("INSERT INTO measurement (measurement_id, person_id, "
                + "measurement_concept_id, measurement_date, measurement_datetime, measurement_type_concept_id, "
                + "value_as_number, unit_concept_id, range_low, range_high, visit_occurrence_id, measurement_source_value, "
                + "measurement_source_concept_id, unit_source_value, value_source_value) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, 0, ?, ?)")) {
            for (Observation observation : sortedById(observations)) {
                Integer person = persons.get(idOf(observation.getSubject()));
                if (person == null || !observation.hasEffectiveDateTimeType()) continue;
                String loinc = code(observation, true);
                Integer concept = loinc == null ? null : loincConcepts.get(loinc);
                if (concept == null) unmapped++;
                LocalDateTime time = utc(observation.getEffectiveDateTimeType().getValue());
                Quantity quantity = observation.hasValueQuantity() ? observation.getValueQuantity() : null;
                var range = observation.hasReferenceRange() ? observation.getReferenceRangeFirstRep() : null;
                Integer visit = observation.hasEncounter() ? visits.get(idOf(observation.getEncounter())) : null;

                ps.setInt(1, ++written);
                ps.setInt(2, person);
                ps.setInt(3, concept == null ? 0 : concept);
                ps.setDate(4, Date.valueOf(time.toLocalDate()));
                ps.setTimestamp(5, Timestamp.valueOf(time));
                ps.setInt(6, EHR);
                setDouble(ps, 7, quantity == null ? null : quantity.getValue().doubleValue());
                setDouble(ps, 8, range != null && range.hasLow() ? range.getLow().getValue().doubleValue() : null);
                setDouble(ps, 9, range != null && range.hasHigh() ? range.getHigh().getValue().doubleValue() : null);
                if (visit == null) ps.setNull(10, Types.INTEGER); else ps.setInt(10, visit);
                ps.setString(11, sourceValue(observation));
                ps.setString(12, quantity == null ? null : quantity.getUnit());
                ps.setString(13, quantity == null ? observation.getValue().primitiveValue() : quantity.getValue().toPlainString());
                ps.addBatch();
            }
            ps.executeBatch();
        }
        return new int[] {written, unmapped};
    }

    private static void observationPeriods(Connection db) throws SQLException {
        try (Statement st = db.createStatement()) {
            st.execute("""
                    INSERT INTO observation_period
                    SELECT row_number() OVER (ORDER BY person_id), person_id, min(start_date), max(end_date), %d
                    FROM (SELECT person_id, visit_start_date AS start_date, visit_end_date AS end_date FROM visit_occurrence
                          UNION ALL
                          SELECT person_id, measurement_date, measurement_date FROM measurement)
                    GROUP BY person_id
                    """.formatted(EHR));
        }
    }

    /** The LOINC code, or with {@code loinc = false} the verbatim source code (the first coding that is not LOINC). */
    private static String code(Observation observation, boolean loinc) {
        return observation.getCode().getCoding().stream()
                .filter(c -> LoincMap.LOINC_SYSTEM.equals(c.getSystem()) == loinc)
                .map(Coding::getCode)
                .findFirst().orElse(null);
    }

    /** The local code with its hospital and source system, {@code nord/LIS/HBA1C}, so it stays traceable. */
    private static String sourceValue(Observation observation) {
        return observation.getCode().getCoding().stream()
                .map(c -> LoincMap.sourceValue(c.getSystem(), c.getCode()))
                .filter(java.util.Objects::nonNull)
                .findFirst().orElse(code(observation, false));
    }

    private static String idOf(Reference reference) {
        return reference == null ? null : reference.getReferenceElement().getIdPart();
    }

    private static LocalDateTime utc(java.util.Date date) {
        return date.toInstant().atOffset(ZoneOffset.UTC).toLocalDateTime();
    }

    private static void setInt(PreparedStatement ps, int index, Integer value) throws SQLException {
        if (value == null) ps.setNull(index, Types.INTEGER); else ps.setInt(index, value);
    }

    private static void setDouble(PreparedStatement ps, int index, Double value) throws SQLException {
        if (value == null) ps.setNull(index, Types.DOUBLE); else ps.setDouble(index, value);
    }

    private static <T extends Resource> List<T> sortedById(List<T> resources) {
        return resources.stream().sorted(Comparator.comparing(r -> r.getIdElement().getIdPart())).toList();
    }

    private static String resource(String path) throws IOException {
        try (InputStream in = OmopEtl.class.getResourceAsStream(path)) {
            if (in == null) throw new IllegalStateException(path + " is missing from the classpath");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
