package de.ibourk.pipeline.quality;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.ibourk.pipeline.quality.Validation.Outcome;
import de.ibourk.pipeline.terminology.LoincMap;
import org.junit.jupiter.api.Test;

class LabRulesTest {

    private final LabRules rules = LabRules.load();

    private Validation check(String loinc, String value, String unit) {
        Validation validation = new Validation("nord", "LIS", "MSG1");
        rules.check(loinc, value, unit, "OBX 1", validation);
        return validation;
    }

    @Test
    void acceptsAValidValueInAnAcceptedSpelling() {
        assertThat(check("2339-0", "98", "mg/dL").outcome()).isEqualTo(Outcome.VALID);
        assertThat(check("2339-0", "98", "mg/dl").outcome()).isEqualTo(Outcome.VALID);
    }

    @Test
    void rejectsAnotherUnitOrANonNumericValue() {
        assertThat(check("33914-3", "60", "mL/min").issues()).singleElement()
                .satisfies(i -> assertThat(i.code()).isEqualTo("UNIT_INCOMPATIBLE"));
        assertThat(check("2339-0", "98", null).outcome()).isEqualTo(Outcome.REJECTED);
        assertThat(check("2339-0", "high", "mg/dL").issues()).singleElement()
                .satisfies(i -> assertThat(i.code()).isEqualTo("VALUE_NOT_NUMERIC"));
    }

    @Test
    void flagsImplausibleValuesAtBothEnds() {
        assertThat(check("4548-4", "2.3", "%").outcome()).isEqualTo(Outcome.WARNING);
        assertThat(check("4548-4", "25", "%").outcome()).isEqualTo(Outcome.WARNING);
        assertThat(check("4548-4", "3", "%").outcome()).isEqualTo(Outcome.VALID);
    }

    @Test
    void everyMappedLoincCodeHasARuleWhoseUnitsIncludeTheMappedUcum() {
        for (LoincMap.Entry entry : LoincMap.load().entries()) {
            assertThat(rules.rules()).filteredOn(r -> r.loinc().equals(entry.loinc())).singleElement()
                    .satisfies(r -> assertThat(r.units()).contains(entry.ucum()));
        }
    }

    @Test
    void rejectsBrokenRules() {
        String header = "loinc,accepted_units,plausible_low,plausible_high\n";
        assertThatThrownBy(() -> LabRules.parse(header + "1-1,mg,5,1")).hasMessageContaining("low above high");
        assertThatThrownBy(() -> LabRules.parse(header + "1-1,,1,5")).hasMessageContaining("Expected");
        assertThatThrownBy(() -> LabRules.parse("x\n")).hasMessageContaining("header");
    }
}
