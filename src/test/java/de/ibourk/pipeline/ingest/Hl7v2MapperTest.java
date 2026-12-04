package de.ibourk.pipeline.ingest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import ca.uhn.hl7v2.HL7Exception;
import de.ibourk.pipeline.TestMessages;
import de.ibourk.pipeline.terminology.LoincMap;
import java.time.Instant;
import java.util.List;
import org.hl7.fhir.r4.model.Coding;
import org.hl7.fhir.r4.model.Encounter;
import org.hl7.fhir.r4.model.Enumerations.AdministrativeGender;
import org.hl7.fhir.r4.model.Observation;
import org.hl7.fhir.r4.model.Observation.ObservationStatus;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.Resource;
import org.junit.jupiter.api.Test;

class Hl7v2MapperTest {

    private final Hl7v2Mapper mapper = new Hl7v2Mapper(LoincMap.load());

    private List<Resource> map(String message) throws HL7Exception {
        return mapper.map(Hl7v2Mapper.splitMessages(message).get(0));
    }

    @Test
    void admissionGivesPatientAndOpenEncounter() throws HL7Exception {
        List<Resource> resources = map(TestMessages.ADT_A04);

        assertThat(resources).hasSize(2);
        Patient patient = (Patient) resources.get(0);
        assertThat(patient.getIdElement().getIdPart()).isEqualTo("P1");
        assertThat(patient.getIdentifierFirstRep().getSystem()).isEqualTo(Hl7v2Mapper.MRN_SYSTEM);
        assertThat(patient.getNameFirstRep().getFamily()).isEqualTo("Muster");
        assertThat(patient.getNameFirstRep().getGiven()).extracting(Object::toString).containsExactly("Erika", "Maria");
        assertThat(patient.getBirthDateElement().getValueAsString()).isEqualTo("1965-02-12");
        assertThat(patient.getGender()).isEqualTo(AdministrativeGender.FEMALE);
        assertThat(patient.getAddressFirstRep().getCity()).isEqualTo("Lübeck");

        Encounter encounter = (Encounter) resources.get(1);
        assertThat(encounter.getIdElement().getIdPart()).isEqualTo("V1");
        assertThat(encounter.getStatus()).isEqualTo(Encounter.EncounterStatus.INPROGRESS);
        assertThat(encounter.getClass_().getCode()).isEqualTo("AMB");
        assertThat(encounter.getSubject().getReference()).isEqualTo("Patient/P1");
        assertThat(encounter.getPeriod().getStart().toInstant()).isEqualTo(Instant.parse("2024-03-14T08:00:00Z"));
        assertThat(encounter.getPeriod().hasEnd()).isFalse();
    }

    @Test
    void dischargeFinishesTheEncounter() throws HL7Exception {
        Encounter encounter = (Encounter) map(TestMessages.ADT_A03).get(1);

        assertThat(encounter.getStatus()).isEqualTo(Encounter.EncounterStatus.FINISHED);
        assertThat(encounter.getPeriod().getEnd().toInstant()).isEqualTo(Instant.parse("2024-03-14T09:30:00Z"));
    }

    @Test
    void resultsGiveObservationsWithLoincAndLocalCodes() throws HL7Exception {
        List<Resource> resources = map(TestMessages.ORU_R01);

        assertThat(resources).hasSize(3).allMatch(Observation.class::isInstance); // the cancelled test has no value
        Observation hba1c = (Observation) resources.get(0);
        assertThat(hba1c.getCode().getCoding()).extracting(Coding::getSystem, Coding::getCode).containsExactly(
                tuple(LoincMap.LOINC_SYSTEM, "4548-4"), tuple(LoincMap.localSystem("LIS"), "HBA1C"));
        assertThat(hba1c.getCategoryFirstRep().getCodingFirstRep().getCode()).isEqualTo("laboratory");
        assertThat(hba1c.getSubject().getReference()).isEqualTo("Patient/P1");
        assertThat(hba1c.getEncounter().getReference()).isEqualTo("Encounter/V1");
        assertThat(hba1c.getValueQuantity().getValue()).isEqualByComparingTo("7.1");
        assertThat(hba1c.getValueQuantity().getSystem()).isEqualTo(LoincMap.UCUM_SYSTEM);
        assertThat(hba1c.getValueQuantity().getCode()).isEqualTo("%");
        assertThat(hba1c.getReferenceRangeFirstRep().getLow().getValue()).isEqualByComparingTo("4.0");
        assertThat(hba1c.getReferenceRangeFirstRep().getHigh().getValue()).isEqualByComparingTo("6.0");
        assertThat(hba1c.getStatus()).isEqualTo(ObservationStatus.FINAL);
        assertThat(hba1c.getEffectiveDateTimeType().getValue().toInstant()).isEqualTo(Instant.parse("2024-03-14T08:20:00Z"));
    }

    @Test
    void resultWithoutObx14TakesTheOrderTimeAndKeepsItsStatus() throws HL7Exception {
        Observation egfr = (Observation) map(TestMessages.ORU_R01).get(1);

        assertThat(egfr.getEffectiveDateTimeType().getValue().toInstant()).isEqualTo(Instant.parse("2024-03-14T08:15:00Z"));
        assertThat(egfr.getStatus()).isEqualTo(ObservationStatus.CORRECTED);
        assertThat(egfr.getValueQuantity().getCode()).isEqualTo("mL/min/{1.73_m2}");
    }

    @Test
    void unmappedCodeKeepsOnlyItsLocalCoding() throws HL7Exception {
        Observation ferritin = (Observation) map(TestMessages.ORU_R01).get(2);

        assertThat(ferritin.getCode().getCoding()).singleElement()
                .satisfies(c -> assertThat(c.getCode()).isEqualTo("FERR"));
        assertThat(ferritin.getValueQuantity().getUnit()).isEqualTo("ng/mL");
        assertThat(ferritin.getValueQuantity().hasSystem()).isFalse();
    }

    @Test
    void sameResultAlwaysGetsTheSameId() throws HL7Exception {
        assertThat(map(TestMessages.ORU_R01).get(0).getIdElement().getIdPart())
                .isEqualTo(map(TestMessages.ORU_R01).get(0).getIdElement().getIdPart());
    }

    @Test
    void repeatedCodeWithSubIdsGivesTwoObservations() throws HL7Exception {
        String twoEgfr = TestMessages.ORU_R01.replace("OBX|2|NM|EGFR^eGFR (MDRD)^L||52",
                "OBX|2|NM|EGFR^eGFR (MDRD)^L|1|52|mL/min/{1.73_m2}|||||F\nOBX|5|NM|EGFR^eGFR (MDRD)^L|2|47");

        List<Resource> resources = map(twoEgfr);

        assertThat(resources).extracting(r -> r.getIdElement().getIdPart()).doesNotHaveDuplicates().hasSize(4);
    }

    @Test
    void rejectsUnsupportedMessagesAndMissingIds() {
        assertThatThrownBy(() -> map(TestMessages.ADT_A04.replace("ADT^A04^ADT_A01", "ADT^A08^ADT_A01")))
                .isInstanceOf(HL7Exception.class).hasMessageContaining("Unsupported message type ADT^A08");
        assertThatThrownBy(() -> map(TestMessages.ADT_A04.replace("P1^^^KLINIKUM^MR", "")))
                .isInstanceOf(HL7Exception.class).hasMessageContaining("PID-3");
    }

    @Test
    void splitsAFileIntoMessages() {
        List<String> messages = Hl7v2Mapper.splitMessages(TestMessages.ADT_A04 + "\n" + TestMessages.ORU_R01);

        assertThat(messages).hasSize(2);
        assertThat(messages.get(0)).startsWith("MSH|").contains("\rPV1|").doesNotContain("\n");
        assertThat(messages.get(1)).contains("ORU^R01");
    }

    @Test
    void readsV2TimesWithAndWithoutOffset() {
        assertThat(Hl7v2Mapper.instant("20240314093000+0100")).isEqualTo(Instant.parse("2024-03-14T08:30:00Z"));
        assertThat(Hl7v2Mapper.instant("20240314093000-0500")).isEqualTo(Instant.parse("2024-03-14T14:30:00Z"));
        assertThat(Hl7v2Mapper.instant("202403140930")).isEqualTo(Instant.parse("2024-03-14T09:30:00Z"));
        assertThat(Hl7v2Mapper.instant("20240314093000.123+0000")).isEqualTo(Instant.parse("2024-03-14T09:30:00Z"));
    }

    @Test
    void mapsCodedFields() {
        assertThat(Hl7v2Mapper.gender("M")).isEqualTo(AdministrativeGender.MALE);
        assertThat(Hl7v2Mapper.gender("A")).isEqualTo(AdministrativeGender.OTHER);
        assertThat(Hl7v2Mapper.gender("N")).isEqualTo(AdministrativeGender.UNKNOWN);
        assertThat(Hl7v2Mapper.encounterClass("I").getCode()).isEqualTo("IMP");
        assertThat(Hl7v2Mapper.encounterClass("E").getCode()).isEqualTo("EMER");
        assertThat(Hl7v2Mapper.status("P")).isEqualTo(ObservationStatus.PRELIMINARY);
        assertThat(Hl7v2Mapper.status("X")).isEqualTo(ObservationStatus.UNKNOWN);
        assertThat(Hl7v2Mapper.referenceRange("<5")).isNull();
    }
}
