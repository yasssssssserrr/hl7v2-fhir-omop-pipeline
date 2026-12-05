package de.ibourk.pipeline.ingest;

import static de.ibourk.pipeline.TestMessages.NORD;
import static de.ibourk.pipeline.TestMessages.RULES;
import static de.ibourk.pipeline.TestMessages.TERMINOLOGY;
import static org.assertj.core.api.Assertions.assertThat;

import de.ibourk.pipeline.TestMessages;
import de.ibourk.pipeline.quality.Validation;
import de.ibourk.pipeline.quality.Validation.Outcome;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.regex.Pattern;
import org.hl7.fhir.r4.model.Observation;
import org.junit.jupiter.api.Test;

class PoctCsvMapperTest {

    private static final Clock NOW = Clock.fixed(Instant.parse("2024-12-01T00:00:00Z"), ZoneOffset.UTC);
    private final PoctCsvMapper mapper = new PoctCsvMapper(NORD, TERMINOLOGY, RULES, NOW);

    private static List<String> codes(PoctCsvMapper.Row row) {
        return row.validation().issues().stream().map(Validation.Issue::code).toList();
    }

    @Test
    void readsDecimalCommasAndGermanLocalTime() {
        List<PoctCsvMapper.Row> rows = mapper.map(TestMessages.POCT_CSV);

        assertThat(rows).hasSize(2).allSatisfy(r -> assertThat(r.validation().outcome()).isEqualTo(Outcome.VALID));
        Observation ph = rows.get(0).observation();
        assertThat(ph.getCode().getCodingFirstRep().getCode()).isEqualTo("5803-2");
        assertThat(ph.getValueQuantity().getValue()).isEqualByComparingTo("6.5");
        assertThat(ph.getValueQuantity().getUnit()).isEqualTo("pH");
        assertThat(ph.getValueQuantity().getCode()).isEqualTo("[pH]");
        assertThat(ph.getSubject().getReference()).isEqualTo("Patient/nord-P1");
        assertThat(ph.getEncounter().getReference()).isEqualTo("Encounter/nord-V1");
        // 09:05 in Lübeck in March is CET, UTC+1
        assertThat(ph.getEffectiveDateTimeType().getValue().toInstant()).isEqualTo(Instant.parse("2024-03-14T08:05:00Z"));
        assertThat(rows.get(1).observation().getValueQuantity().getValue()).isEqualByComparingTo("1.015");
    }

    @Test
    void summerTimeIsUtcPlusTwo() {
        String csv = TestMessages.POCT_CSV.replace("14.03.2024", "14.07.2024");

        assertThat(mapper.map(csv).get(0).observation().getEffectiveDateTimeType().getValue().toInstant())
                .isEqualTo(Instant.parse("2024-07-14T07:05:00Z"));
    }

    @Test
    void usesTheTimeZoneOfTheHospital() {
        Hospital newYork = new Hospital("nord", "Test", "T", ZoneId.of("America/New_York"), Pattern.compile("P[0-9]+"));

        assertThat(new PoctCsvMapper(newYork, TERMINOLOGY, RULES, NOW).map(TestMessages.POCT_CSV).get(0).observation()
                .getEffectiveDateTimeType().getValue().toInstant()).isEqualTo(Instant.parse("2024-03-14T13:05:00Z"));
    }

    @Test
    void aBrokenRowIsRejectedWithItsLineNumberAndTheOthersLoad() {
        List<PoctCsvMapper.Row> rows = mapper.map(TestMessages.POCT_CSV.replace("14.03.2024 09:05;U-PH", "2024-03-14;U-PH")
                + "P1;V1;only three\n;V1;14.03.2024 09:05;U-PH;Urin pH (Streifen);6,5;pH\n");

        assertThat(rows).extracting(r -> r.validation().recordId()).containsExactly("line 2", "line 3", "line 4", "line 5");
        assertThat(codes(rows.get(0))).containsExactly("INVALID_TIMESTAMP");
        assertThat(rows.get(0).observation()).isNull();
        assertThat(rows.get(1).observation()).isNotNull();
        assertThat(codes(rows.get(2))).containsExactly("MALFORMED");
        assertThat(codes(rows.get(3))).containsExactly("MISSING_PATIENT_ID");
    }

    @Test
    void checksUnitsAndPlausibility() {
        List<PoctCsvMapper.Row> rows = mapper.map(TestMessages.POCT_CSV.replace("6,5;pH", "6,5;mmol/L")
                .replace("1,015;{nominal}", "1,5;{nominal}"));

        assertThat(codes(rows.get(0))).containsExactly("UNIT_INCOMPATIBLE");
        assertThat(rows.get(0).observation()).isNull();
        assertThat(rows.get(1).validation().outcome()).isEqualTo(Outcome.WARNING);
        assertThat(codes(rows.get(1))).containsExactly("IMPLAUSIBLE_VALUE");
        assertThat(rows.get(1).observation().getValueQuantity().getValue()).isEqualByComparingTo("1.5");
    }

    @Test
    void aFileWithoutTheHeaderIsOneRejectedRecord() {
        assertThat(mapper.map("id;value\n1;2")).singleElement().satisfies(row -> {
            assertThat(row.validation().recordId()).isEqualTo("header");
            assertThat(codes(row)).containsExactly("MALFORMED");
        });
    }
}
