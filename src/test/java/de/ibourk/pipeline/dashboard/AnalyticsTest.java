package de.ibourk.pipeline.dashboard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import de.ibourk.pipeline.TestMessages;
import de.ibourk.pipeline.omop.OmopDatabase;
import de.ibourk.pipeline.omop.OmopEtl;
import de.ibourk.pipeline.quality.QualityLog;
import de.ibourk.pipeline.quality.Validation;
import de.ibourk.pipeline.quality.Validation.Category;
import de.ibourk.pipeline.terminology.LoincMap;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AnalyticsTest {

    private OmopDatabase omop;
    private Analytics analytics;

    @BeforeEach
    void buildOmopFromTheFixtures() throws Exception {
        omop = OmopDatabase.open(null);
        TestMessages.Fhir fhir = TestMessages.fhir();
        try (Connection db = omop.connect()) {
            OmopEtl.rebuild(db, fhir.organizations(), fhir.patients(), fhir.encounters(), fhir.observations());
            Validation valid = new Validation("nord", "LIS", "MSG1");
            Validation warned = new Validation("nord", "LIS", "MSG2");
            warned.warn(Category.PLAUSIBILITY, "IMPLAUSIBLE_VALUE", "OBX 1 HBA1C: 2.3 % is outside the plausible range");
            Validation rejected = new Validation("nord", "LIS", "MSG3");
            rejected.reject("UNIT_INCOMPATIBLE", "OBX 2 EGFR: unit 'mL/min' is not accepted");
            rejected.warn(Category.PLAUSIBILITY, "IMPLAUSIBLE_VALUE", "OBX 1 HBA1C: 25 % is outside the plausible range");
            QualityLog.write(db, List.of(valid, warned, rejected));
        }
        analytics = new Analytics(omop, LoincMap.load());
    }

    @AfterEach
    void close() throws SQLException {
        omop.close();
    }

    @Test
    void totalsCountTheTablesAndTheMappedShare() throws SQLException {
        assertThat(analytics.dashboard().totals())
                .isEqualTo(new Analytics.Totals(1, 1, 5, 4, 0.8, "2024-03-14", "2024-03-14"));
    }

    @Test
    void listsMeasurementsPerMonthAndConcept() throws SQLException {
        Analytics.Dashboard dashboard = analytics.dashboard();

        assertThat(dashboard.months()).containsExactly(new Analytics.Month("2024-03", 5));
        assertThat(dashboard.measurements()).hasSize(4).anySatisfy(m -> {
            assertThat(m.loinc()).isEqualTo("4548-4");
            assertThat(m.median()).isEqualTo(7.1);
            assertThat(m.unit()).isEqualTo("%");
        });
    }

    @Test
    void terminologyListsUnmappedCodesFirstWithTheirHospitalAndStatus() throws SQLException {
        var terminology = analytics.dashboard().terminology();

        assertThat(terminology.get(0)).isEqualTo(new Analytics.TermMapping("nord", "LIS", "FERR", null, "UNMAPPED",
                null, null, null, 0, null, 1));
        assertThat(terminology).contains(new Analytics.TermMapping("nord", "POCT", "U-PH", "Urin pH (Streifen)",
                "APPROVED", 1, "5803-2", null, 3022621, "pH of Urine by Test strip", 1));
    }

    @Test
    void qualityCountsRecordsByOutcomeAndRanksIssues() throws SQLException {
        Analytics.Quality quality = analytics.dashboard().quality();

        assertThat(quality.records()).isEqualTo(3);
        assertThat(quality.valid()).isEqualTo(1);
        assertThat(quality.warnings()).isEqualTo(1);
        assertThat(quality.rejected()).isEqualTo(1);
        assertThat(quality.issues()).extracting(Analytics.IssueCount::code, Analytics.IssueCount::records)
                .containsExactly(tuple("IMPLAUSIBLE_VALUE", 2L), tuple("UNIT_INCOMPATIBLE", 1L));
    }

    @Test
    void summarisesEachHospital() throws SQLException {
        assertThat(analytics.dashboard().hospitals()).containsExactly(
                new Analytics.HospitalSummary("nord", "Klinikum Nord", 1, 1, 5, 0.8, 5, 4));
    }

    @Test
    void cohortsUseTheLatestValuePerPerson() throws SQLException {
        assertThat(analytics.dashboard().cohorts())
                .extracting(Analytics.Cohort::name, Analytics.Cohort::persons, Analytics.Cohort::measuredPersons)
                .containsExactly(tuple("HbA1c ≥ 6.5 %", 1L, 1L), tuple("eGFR < 60", 1L, 1L));
    }

    @Test
    void distributionHasQuartilesAndBinsThatAddUp() throws SQLException {
        Analytics.Distribution hba1c = analytics.distribution(Analytics.HBA1C);

        assertThat(hba1c.n()).isEqualTo(1);
        assertThat(hba1c.median()).isEqualTo(7.1);
        assertThat(hba1c.bins()).hasSize(Analytics.BINS);
        assertThat(hba1c.bins().stream().mapToLong(Analytics.Bin::count).sum()).isEqualTo(1);
        assertThat(analytics.distribution(42)).isNull();
    }
}
