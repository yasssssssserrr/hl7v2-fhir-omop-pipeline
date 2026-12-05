package de.ibourk.pipeline.omop;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.ibourk.pipeline.TestMessages;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.hl7.fhir.r4.model.Observation;
import org.hl7.fhir.r4.model.Quantity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class OmopEtlTest {

    private OmopDatabase omop;
    private Connection db;
    private OmopEtl.Counts counts;
    private TestMessages.Fhir fhir;

    @BeforeEach
    void buildOmopFromTheFixtures() throws Exception {
        omop = OmopDatabase.open(null);
        db = omop.connect();
        fhir = TestMessages.fhir();
        counts = rebuild(fhir.observations());
    }

    private OmopEtl.Counts rebuild(List<Observation> observations) throws SQLException {
        return OmopEtl.rebuild(db, fhir.organizations(), fhir.patients(), fhir.encounters(), observations);
    }

    @AfterEach
    void close() throws SQLException {
        db.close();
        omop.close();
    }

    private List<List<Object>> rows(String sql) throws SQLException {
        try (var st = db.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            List<List<Object>> rows = new ArrayList<>();
            while (rs.next()) {
                List<Object> row = new ArrayList<>();
                for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) row.add(rs.getObject(i));
                rows.add(row);
            }
            return rows;
        }
    }

    @Test
    void countsWhatItWrote() {
        // HbA1c, eGFR, ferritin (unmapped), urine pH and specific gravity
        assertThat(counts).isEqualTo(new OmopEtl.Counts(1, 1, 1, 5, 1));
    }

    @Test
    void personHasGenderConceptAndBirthDate() throws SQLException {
        assertThat(rows("SELECT person_id, gender_concept_id, year_of_birth, month_of_birth, day_of_birth, "
                + "person_source_value, gender_source_value, care_site_id FROM person"))
                .containsExactly(List.of(1, OmopEtl.FEMALE, 1965, 2, 12, "nord-P1", "female", 1));
    }

    @Test
    void hospitalBecomesACareSiteOfItsPersonsAndVisits() throws SQLException {
        assertThat(rows("SELECT care_site_id, care_site_name, care_site_source_value FROM care_site"))
                .containsExactly(List.of(1, "Klinikum Nord", "nord"));
        assertThat(rows("SELECT care_site_id FROM visit_occurrence")).containsExactly(List.of(1));
    }

    @Test
    void visitIsAnOutpatientVisitFromAdmissionToDischarge() throws SQLException {
        assertThat(rows("SELECT visit_concept_id, CAST(visit_start_datetime AS VARCHAR), CAST(visit_end_datetime AS VARCHAR), "
                + "visit_type_concept_id, visit_source_value FROM visit_occurrence"))
                .containsExactly(List.of(OmopEtl.OUTPATIENT_VISIT, "2024-03-14 08:00:00", "2024-03-14 09:30:00", OmopEtl.EHR, "AMB"));
    }

    @Test
    void measurementsGetTheirLoincConceptAndKeepTheSource() throws SQLException {
        assertThat(rows("SELECT measurement_concept_id, value_as_number, unit_source_value, range_low, range_high, "
                + "measurement_source_value, visit_occurrence_id FROM measurement WHERE measurement_source_value = 'nord/LIS/HBA1C'"))
                .containsExactly(List.of(3004410, 7.1, "%", 4.0, 6.0, "nord/LIS/HBA1C", 1));
        assertThat(rows("SELECT measurement_concept_id, value_as_number FROM measurement WHERE measurement_source_value = 'nord/POCT/U-PH'"))
                .containsExactly(List.of(3022621, 6.5));
    }

    @Test
    void unmappedCodeGetsConceptZero() throws SQLException {
        assertThat(rows("SELECT measurement_concept_id, value_as_number, unit_source_value FROM measurement "
                + "WHERE measurement_source_value = 'nord/LIS/FERR'"))
                .containsExactly(List.of(0, 85.0, "ng/mL"));
    }

    @Test
    void observationPeriodSpansTheData() throws SQLException {
        assertThat(rows("SELECT person_id, CAST(observation_period_start_date AS VARCHAR), "
                + "CAST(observation_period_end_date AS VARCHAR) FROM observation_period"))
                .containsExactly(List.of(1, "2024-03-14", "2024-03-14"));
    }

    @Test
    void secondRunRebuildsTheSameTablesWithoutDuplicates() throws Exception {
        assertThat(rebuild(TestMessages.fhir().observations())).isEqualTo(counts);
        assertThat(rows("SELECT count(*), count(DISTINCT measurement_source_value || measurement_datetime) FROM measurement"))
                .containsExactly(List.of(5L, 5L));
        assertThat(rows("SELECT count(*) FROM concept")).containsExactly(List.of(27L));
    }

    @Test
    void correctedResultReplacesTheEarlierValue() throws Exception {
        // the same result id (same source, patient, time, code) with a corrected value, as HAPI holds it after a PUT
        List<Observation> corrected = fhir.observations().stream().map(o -> {
            if (!"4548-4".equals(o.getCode().getCodingFirstRep().getCode())) return o;
            Observation copy = o.copy();
            copy.setStatus(Observation.ObservationStatus.CORRECTED).setValue(new Quantity().setValue(6.8).setUnit("%"));
            return copy;
        }).toList();

        rebuild(corrected);

        assertThat(rows("SELECT value_as_number FROM measurement WHERE measurement_concept_id = 3004410"))
                .containsExactly(List.of(6.8));
        assertThat(rows("SELECT count(*) FROM measurement")).containsExactly(List.of(5L));
    }

    @Test
    void resultNoLongerOnTheFhirServerLeavesOmop() throws Exception {
        rebuild(fhir.observations().subList(1, fhir.observations().size()));

        assertThat(rows("SELECT count(*) FROM measurement")).containsExactly(List.of(4L));
    }

    @Test
    void failedRunLeavesThePreviousTablesUntouched() throws Exception {
        Observation broken = fhir.observations().get(0).copy();
        broken.setValue(new Quantity()); // a quantity without a value fails the transformation

        List<Observation> withBroken = new ArrayList<>(fhir.observations());
        broken.setId("broken");
        withBroken.add(broken);
        assertThatThrownBy(() -> rebuild(withBroken)).isInstanceOf(RuntimeException.class);

        assertThat(rows("SELECT count(*) FROM measurement")).containsExactly(List.of(5L));
        assertThat(rebuild(fhir.observations())).isEqualTo(counts); // a retry works
    }

    @Test
    void mapsEncounterClassesToVisitConcepts() {
        assertThat(OmopEtl.visitConcept("IMP")).isEqualTo(OmopEtl.INPATIENT_VISIT);
        assertThat(OmopEtl.visitConcept("EMER")).isEqualTo(OmopEtl.EMERGENCY_VISIT);
        assertThat(OmopEtl.visitConcept("AMB")).isEqualTo(OmopEtl.OUTPATIENT_VISIT);
    }
}
