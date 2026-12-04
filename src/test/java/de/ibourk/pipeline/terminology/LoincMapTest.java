package de.ibourk.pipeline.terminology;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class LoincMapTest {

    private final LoincMap map = LoincMap.load();

    @Test
    void looksUpLocalCodesPerSourceSystem() {
        assertThat(map.lookup("LIS", "NA-B")).get().satisfies(e -> {
            assertThat(e.loinc()).isEqualTo("2947-0");
            assertThat(e.ucum()).isEqualTo("mmol/L");
        });
        assertThat(map.lookup("POCT", "NA-B")).isEmpty();
        assertThat(map.lookup("LIS", "FERR")).isEmpty();
    }

    @Test
    void everyLoincCodeHasAStandardOmopConcept() throws IOException {
        Set<String> omopLoinc;
        try (InputStream in = getClass().getResourceAsStream("/omop/concept.csv")) {
            omopLoinc = new String(in.readAllBytes(), StandardCharsets.UTF_8).lines()
                    .filter(line -> line.contains(",LOINC,Lab Test,S,"))
                    .map(line -> line.substring(line.lastIndexOf(',') + 1))
                    .collect(Collectors.toSet());
        }

        assertThat(map.entries()).hasSize(21);
        assertThat(map.entries()).extracting(LoincMap.Entry::loinc).allMatch(omopLoinc::contains);
    }

    @Test
    void rejectsDuplicatesAndBrokenRows() {
        String header = "source,local_code,local_display,loinc,ucum\n";
        assertThatThrownBy(() -> LoincMap.parse(header + "LIS,A,a,1-1,1\nLIS,A,b,2-2,1"))
                .hasMessageContaining("Duplicate");
        assertThatThrownBy(() -> LoincMap.parse(header + "LIS,A,a"))
                .hasMessageContaining("5 columns");
    }
}
