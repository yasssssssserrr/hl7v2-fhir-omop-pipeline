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

    private static final String HEADER = "hospital,source,local_code,local_display,loinc,ucum,status,version\n";
    private final LoincMap map = LoincMap.load();

    @Test
    void looksUpLocalCodesPerHospitalAndSourceSystem() {
        assertThat(map.approved("nord", "LIS", "NA-B")).get().satisfies(e -> {
            assertThat(e.loinc()).isEqualTo("2947-0");
            assertThat(e.ucum()).isEqualTo("mmol/L");
        });
        assertThat(map.lookup("nord", "POCT", "NA-B")).isEmpty();
        assertThat(map.lookup("sued", "LIS", "NA-B")).isEmpty();
        assertThat(map.lookup("nord", "LIS", "FERR")).isEmpty();
    }

    @Test
    void differentLocalCodesOfTwoHospitalsMapToTheSameLoinc() {
        assertThat(map.approved("nord", "LIS", "HBA1C")).get().extracting(LoincMap.Entry::loinc).isEqualTo("4548-4");
        assertThat(map.approved("sued", "LIS", "GLYCO")).get().extracting(LoincMap.Entry::loinc).isEqualTo("4548-4");
    }

    @Test
    void aPendingMappingIsKnownButNotApplied() {
        assertThat(map.lookup("sued", "LIS", "ACR-U")).get().extracting(LoincMap.Entry::status)
                .isEqualTo(LoincMap.Status.PENDING);
        assertThat(map.approved("sued", "LIS", "ACR-U")).isEmpty();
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

        assertThat(map.entries()).hasSize(42);
        assertThat(map.entries()).extracting(LoincMap.Entry::loinc).allMatch(omopLoinc::contains);
    }

    @Test
    void sourceValueNamesHospitalSourceAndCode() {
        assertThat(LoincMap.sourceValue(LoincMap.localSystem("sued", "POCT"), "STIX-PH")).isEqualTo("sued/POCT/STIX-PH");
        assertThat(LoincMap.sourceValue(LoincMap.LOINC_SYSTEM, "4548-4")).isNull();
    }

    @Test
    void rejectsDuplicatesBrokenRowsAndIncompleteApprovals() {
        assertThatThrownBy(() -> LoincMap.parse(HEADER + "a,LIS,A,a,1-1,1,APPROVED,1\na,LIS,A,b,2-2,1,APPROVED,1"))
                .hasMessageContaining("Duplicate");
        assertThatThrownBy(() -> LoincMap.parse(HEADER + "a,LIS,A")).hasMessageContaining("8 columns");
        assertThatThrownBy(() -> LoincMap.parse(HEADER + "a,LIS,A,a,1-1,1,MAYBE,1")).hasMessageContaining("status");
        assertThatThrownBy(() -> LoincMap.parse(HEADER + "a,LIS,A,a,,,APPROVED,1")).hasMessageContaining("approved");
        assertThat(LoincMap.parse(HEADER + "a,LIS,A,a,,,PENDING,1").entries()).hasSize(1);
        assertThatThrownBy(() -> LoincMap.parse("source,local_code\n")).hasMessageContaining("header");
    }
}
