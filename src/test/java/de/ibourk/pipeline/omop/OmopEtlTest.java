package de.ibourk.pipeline.omop;

import static org.assertj.core.api.Assertions.assertThat;

import de.ibourk.pipeline.TestMessages;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class OmopEtlTest {

    private OmopDatabase omop;
    private Connection db;
    private OmopEtl.Counts counts;

    @BeforeEach
    void buildOmopFromTheFixtures() throws Exception {
        omop = OmopDatabase.open(null);
        db = omop.connect();
        TestMessages.Fhir fhir = TestMessages.fhir();
        counts = OmopEtl.rebuild(db, fhir.patients(), fhir.encounters(), fhir.observations());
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
        assertThat(counts).isEqualTo(new OmopEtl.Counts(1, 1, 5, 1));
    }

    @Test
    void personHasGenderConceptAndBirthDate() throws SQLException {
        assertThat(rows("SELECT person_id, gender_concept_id, year_of_birth, month_of_birth, day_of_birth, "
                + "person_source_value, gender_source_value FROM person"))
                .containsExactly(List.of(1, OmopEtl.FEMALE, 1965, 2, 12, "P1", "female"));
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
                + "measurement_source_value, visit_occurrence_id FROM measurement WHERE measurement_source_value = 'HBA1C'"))
                .containsExactly(List.of(3004410, 7.1, "%", 4.0, 6.0, "HBA1C", 1));
        assertThat(rows("SELECT measurement_concept_id, value_as_number FROM measurement WHERE measurement_source_value = 'U-PH'"))
                .containsExactly(List.of(3022621, 6.5));
    }

    @Test
    void unmappedCodeGetsConceptZero() throws SQLException {
        assertThat(rows("SELECT measurement_concept_id, value_as_number, unit_source_value FROM measurement "
                + "WHERE measurement_source_value = 'FERR'"))
                .containsExactly(List.of(0, 85.0, "ng/mL"));
    }

    @Test
    void observationPeriodSpansTheData() throws SQLException {
        assertThat(rows("SELECT person_id, CAST(observation_period_start_date AS VARCHAR), "
                + "CAST(observation_period_end_date AS VARCHAR) FROM observation_period"))
                .containsExactly(List.of(1, "2024-03-14", "2024-03-14"));
    }

    @Test
    void secondRunRebuildsTheSameTables() throws Exception {
        TestMessages.Fhir fhir = TestMessages.fhir();

        assertThat(OmopEtl.rebuild(db, fhir.patients(), fhir.encounters(), fhir.observations())).isEqualTo(counts);
        assertThat(rows("SELECT count(*) FROM measurement")).containsExactly(List.of(5L));
        assertThat(rows("SELECT count(*) FROM concept")).containsExactly(List.of(27L));
    }

    @Test
    void mapsEncounterClassesToVisitConcepts() {
        assertThat(OmopEtl.visitConcept("IMP")).isEqualTo(OmopEtl.INPATIENT_VISIT);
        assertThat(OmopEtl.visitConcept("EMER")).isEqualTo(OmopEtl.EMERGENCY_VISIT);
        assertThat(OmopEtl.visitConcept("AMB")).isEqualTo(OmopEtl.OUTPATIENT_VISIT);
    }
}
