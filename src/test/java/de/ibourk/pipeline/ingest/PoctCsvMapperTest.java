package de.ibourk.pipeline.ingest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.ibourk.pipeline.TestMessages;
import de.ibourk.pipeline.terminology.LoincMap;
import java.time.Instant;
import java.util.List;
import org.hl7.fhir.r4.model.Observation;
import org.junit.jupiter.api.Test;

class PoctCsvMapperTest {

    private final PoctCsvMapper mapper = new PoctCsvMapper(LoincMap.load());

    @Test
    void readsDecimalCommasAndGermanLocalTime() {
        List<Observation> observations = mapper.map(TestMessages.POCT_CSV);

        assertThat(observations).hasSize(2);
        Observation ph = observations.get(0);
        assertThat(ph.getCode().getCodingFirstRep().getCode()).isEqualTo("5803-2");
        assertThat(ph.getValueQuantity().getValue()).isEqualByComparingTo("6.5");
        assertThat(ph.getValueQuantity().getUnit()).isEqualTo("pH");
        assertThat(ph.getValueQuantity().getCode()).isEqualTo("[pH]");
        assertThat(ph.getEncounter().getReference()).isEqualTo("Encounter/V1");
        // 09:05 in Lübeck in March is CET, UTC+1
        assertThat(ph.getEffectiveDateTimeType().getValue().toInstant()).isEqualTo(Instant.parse("2024-03-14T08:05:00Z"));
        assertThat(observations.get(1).getValueQuantity().getValue()).isEqualByComparingTo("1.015");
    }

    @Test
    void summerTimeIsUtcPlusTwo() {
        String csv = TestMessages.POCT_CSV.replace("14.03.2024", "14.07.2024");

        assertThat(mapper.map(csv).get(0).getEffectiveDateTimeType().getValue().toInstant())
                .isEqualTo(Instant.parse("2024-07-14T07:05:00Z"));
    }

    @Test
    void rejectsAnUnknownLayoutWithTheLineNumber() {
        assertThatThrownBy(() -> mapper.map("id;value\n1;2"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("header");
        assertThatThrownBy(() -> mapper.map(TestMessages.POCT_CSV.replace("14.03.2024 09:05", "2024-03-14")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("line 2");
        assertThatThrownBy(() -> mapper.map(TestMessages.POCT_CSV + "P1;V1;only three\n"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("line 4");
    }
}
