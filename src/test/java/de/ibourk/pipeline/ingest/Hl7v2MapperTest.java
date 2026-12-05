package de.ibourk.pipeline.ingest;

import static de.ibourk.pipeline.TestMessages.NORD;
import static de.ibourk.pipeline.TestMessages.RULES;
import static de.ibourk.pipeline.TestMessages.SUED;
import static de.ibourk.pipeline.TestMessages.TERMINOLOGY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import de.ibourk.pipeline.TestMessages;
import de.ibourk.pipeline.quality.Validation;
import de.ibourk.pipeline.quality.Validation.Category;
import de.ibourk.pipeline.quality.Validation.Outcome;
import de.ibourk.pipeline.terminology.LoincMap;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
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

    private static final Clock NOW = Clock.fixed(Instant.parse("2024-06-01T00:00:00Z"), ZoneOffset.UTC);

    /** A message mapped, and the validation it got. */
    private record Mapped(List<Resource> resources, Validation validation) {

        Observation observation(int index) {
            return (Observation) resources.get(index);
        }

        List<String> issueCodes() {
            return validation.issues().stream().map(Validation.Issue::code).toList();
        }
    }

    private static Mapped map(Hospital hospital, String message) {
        String er7 = Hl7v2Mapper.splitMessages(message).get(0);
        Hl7v2Mapper mapper = new Hl7v2Mapper(hospital, TERMINOLOGY, RULES, NOW);
        Validation validation = mapper.validation(er7);
        return new Mapped(mapper.map(er7, validation), validation);
    }

    private static Mapped map(String message) {
        return map(NORD, message);
    }

    @Test
    void admissionGivesPatientAndOpenEncounterOfTheHospital() {
        Mapped mapped = map(TestMessages.ADT_A04);

        assertThat(mapped.validation().outcome()).isEqualTo(Outcome.VALID);
        assertThat(mapped.resources()).hasSize(2);
        Patient patient = (Patient) mapped.resources().get(0);
        assertThat(patient.getIdElement().getIdPart()).isEqualTo("nord-P1");
        assertThat(patient.getIdentifierFirstRep().getSystem()).isEqualTo("http://hospital.example.org/fhir/sid/nord/mrn");
        assertThat(patient.getIdentifierFirstRep().getValue()).isEqualTo("P1");
        assertThat(patient.getManagingOrganization().getReference()).isEqualTo("Organization/nord");
        assertThat(patient.getNameFirstRep().getFamily()).isEqualTo("Muster");
        assertThat(patient.getNameFirstRep().getGiven()).extracting(Object::toString).containsExactly("Erika", "Maria");
        assertThat(patient.getBirthDateElement().getValueAsString()).isEqualTo("1965-02-12");
        assertThat(patient.getGender()).isEqualTo(AdministrativeGender.FEMALE);
        assertThat(patient.getAddressFirstRep().getCity()).isEqualTo("Lübeck");

        Encounter encounter = (Encounter) mapped.resources().get(1);
        assertThat(encounter.getIdElement().getIdPart()).isEqualTo("nord-V1");
        assertThat(encounter.getStatus()).isEqualTo(Encounter.EncounterStatus.INPROGRESS);
        assertThat(encounter.getClass_().getCode()).isEqualTo("AMB");
        assertThat(encounter.getSubject().getReference()).isEqualTo("Patient/nord-P1");
        assertThat(encounter.getServiceProvider().getReference()).isEqualTo("Organization/nord");
        assertThat(encounter.getPeriod().getStart().toInstant()).isEqualTo(Instant.parse("2024-03-14T08:00:00Z"));
        assertThat(encounter.getPeriod().hasEnd()).isFalse();
    }

    @Test
    void dischargeFinishesTheEncounter() {
        Encounter encounter = (Encounter) map(TestMessages.ADT_A03).resources().get(1);

        assertThat(encounter.getStatus()).isEqualTo(Encounter.EncounterStatus.FINISHED);
        assertThat(encounter.getPeriod().getEnd().toInstant()).isEqualTo(Instant.parse("2024-03-14T09:30:00Z"));
    }

    @Test
    void resultsGiveObservationsWithLoincAndLocalCodes() {
        Mapped mapped = map(TestMessages.ORU_R01);

        assertThat(mapped.resources()).hasSize(3).allMatch(Observation.class::isInstance);
        Observation hba1c = mapped.observation(0);
        assertThat(hba1c.getCode().getCoding()).extracting(Coding::getSystem, Coding::getCode).containsExactly(
                tuple(LoincMap.LOINC_SYSTEM, "4548-4"), tuple(LoincMap.localSystem("nord", "LIS"), "HBA1C"));
        assertThat(hba1c.getCategoryFirstRep().getCoding()).extracting(Coding::getSystem, Coding::getCode).containsExactly(
                tuple(LoincMap.LOINC_SYSTEM, "26436-6"),
                tuple("http://terminology.hl7.org/CodeSystem/observation-category", "laboratory"));
        assertThat(hba1c.getMeta().getProfile()).extracting(p -> p.getValue()).containsExactly(LabResult.MII_OBSERVATION_LAB);
        assertThat(hba1c.getIdentifierFirstRep().getValue()).isEqualTo(hba1c.getIdElement().getIdPart());
        assertThat(hba1c.getIdentifierFirstRep().getAssigner().getReference()).isEqualTo("Organization/nord");
        assertThat(hba1c.getSubject().getReference()).isEqualTo("Patient/nord-P1");
        assertThat(hba1c.getEncounter().getReference()).isEqualTo("Encounter/nord-V1");
        assertThat(hba1c.getValueQuantity().getValue()).isEqualByComparingTo("7.1");
        assertThat(hba1c.getValueQuantity().getSystem()).isEqualTo(LoincMap.UCUM_SYSTEM);
        assertThat(hba1c.getValueQuantity().getCode()).isEqualTo("%");
        assertThat(hba1c.getReferenceRangeFirstRep().getLow().getValue()).isEqualByComparingTo("4.0");
        assertThat(hba1c.getReferenceRangeFirstRep().getHigh().getValue()).isEqualByComparingTo("6.0");
        assertThat(hba1c.getStatus()).isEqualTo(ObservationStatus.FINAL);
        assertThat(hba1c.getEffectiveDateTimeType().getValue().toInstant()).isEqualTo(Instant.parse("2024-03-14T08:20:00Z"));
    }

    @Test
    void missingResultIsAWarningAndTheOtherResultsLoad() {
        Mapped mapped = map(TestMessages.ORU_R01);

        assertThat(mapped.validation().outcome()).isEqualTo(Outcome.WARNING);
        assertThat(mapped.validation().issues()).singleElement().satisfies(issue -> {
            assertThat(issue.code()).isEqualTo("RESULT_MISSING");
            assertThat(issue.message()).contains("OBX 3 K-B");
        });
    }

    @Test
    void resultWithoutObx14TakesTheOrderTimeAndKeepsItsStatus() {
        Observation egfr = map(TestMessages.ORU_R01).observation(1);

        assertThat(egfr.getEffectiveDateTimeType().getValue().toInstant()).isEqualTo(Instant.parse("2024-03-14T08:15:00Z"));
        assertThat(egfr.getStatus()).isEqualTo(ObservationStatus.CORRECTED);
        assertThat(egfr.getValueQuantity().getCode()).isEqualTo("mL/min/{1.73_m2}");
    }

    @Test
    void unmappedCodeKeepsOnlyItsLocalCoding() {
        Observation ferritin = map(TestMessages.ORU_R01).observation(2);

        assertThat(ferritin.getCode().getCoding()).singleElement()
                .satisfies(c -> assertThat(c.getCode()).isEqualTo("FERR"));
        assertThat(ferritin.getValueQuantity().getUnit()).isEqualTo("ng/mL");
        assertThat(ferritin.getValueQuantity().hasSystem()).isFalse();
    }

    @Test
    void suspiciousHbA1cIsKeptUnchangedWithAPlausibilityWarning() {
        Mapped mapped = map(TestMessages.ORU_R01.replace("HBA1C^HbA1c^L||7.1", "HBA1C^HbA1c^L||2.3"));

        assertThat(mapped.validation().outcome()).isEqualTo(Outcome.WARNING);
        assertThat(mapped.validation().issues()).anySatisfy(issue -> {
            assertThat(issue.code()).isEqualTo("IMPLAUSIBLE_VALUE");
            assertThat(issue.category()).isEqualTo(Category.PLAUSIBILITY);
            assertThat(issue.message()).contains("2.3 %", "4548-4");
        });
        assertThat(mapped.observation(0).getValueQuantity().getValue()).isEqualByComparingTo("2.3");
    }

    @Test
    void incompatibleUnitRejectsTheMessage() {
        Mapped mapped = map(TestMessages.ORU_R01.replace("52|mL/min/{1.73_m2}", "52|mL/min"));

        assertThat(mapped.validation().outcome()).isEqualTo(Outcome.REJECTED);
        assertThat(mapped.issueCodes()).contains("UNIT_INCOMPATIBLE");
        assertThat(mapped.resources()).isEmpty();
    }

    @Test
    void missingPatientIdRejectsTheMessage() {
        Mapped mapped = map(TestMessages.ADT_A04.replace("P1^^^KLINIKUM_NORD^MR", ""));

        assertThat(mapped.issueCodes()).contains("MISSING_PATIENT_ID");
        assertThat(mapped.resources()).isEmpty();
    }

    @Test
    void patientIdInTheWrongFormatRejectsTheMessage() {
        assertThat(map(TestMessages.ADT_A04.replace("P1^^^", "X-1^^^")).issueCodes()).containsExactly("INVALID_PATIENT_ID");
    }

    @Test
    void malformedAndUnsupportedMessagesAreRejected() {
        assertThat(map("MSH|^~\\&|HIS\nPID|garbage").issueCodes()).containsExactly("MALFORMED");
        assertThat(map("not hl7 at all").issueCodes()).containsExactly("MALFORMED");
        assertThat(map(TestMessages.ADT_A04.replace("ADT^A04^ADT_A01", "ADT^A08^ADT_A01")).issueCodes())
                .containsExactly("UNSUPPORTED_MESSAGE");
    }

    @Test
    void invalidAndFutureTimestampsRejectTheMessage() {
        assertThat(map(TestMessages.ORU_R01.replace("20240314082000+0000", "20241399082000+0000")).issueCodes())
                .contains("INVALID_TIMESTAMP");
        assertThat(map(TestMessages.ORU_R01.replace("20240314082000+0000", "20300314082000+0000")).issueCodes())
                .contains("FUTURE_TIMESTAMP");
        assertThat(map(TestMessages.ADT_A04.replace("19650212", "19651312")).issueCodes()).containsExactly("INVALID_TIMESTAMP");
    }

    @Test
    void messageFromAnotherFacilityIsRejected() {
        assertThat(map(SUED, TestMessages.ADT_A04).issueCodes()).contains("UNEXPECTED_FACILITY");
    }

    @Test
    void sameResultAlwaysGetsTheSameId() {
        assertThat(map(TestMessages.ORU_R01).observation(0).getIdElement().getIdPart())
                .isEqualTo(map(TestMessages.ORU_R01).observation(0).getIdElement().getIdPart());
    }

    @Test
    void repeatedCodeWithSubIdsGivesTwoObservations() {
        String twoEgfr = TestMessages.ORU_R01.replace("OBX|2|NM|EGFR^eGFR (MDRD)^L||52",
                "OBX|2|NM|EGFR^eGFR (MDRD)^L|1|52|mL/min/{1.73_m2}|||||F\nOBX|5|NM|EGFR^eGFR (MDRD)^L|2|47");

        assertThat(map(twoEgfr).resources()).extracting(r -> r.getIdElement().getIdPart()).doesNotHaveDuplicates().hasSize(4);
    }

    @Test
    void equivalentResultsOfTwoHospitalsGetTheSameLoincAndUcumButStaySeparate() {
        Observation nord = map(TestMessages.ORU_R01).observation(0);
        Mapped sued = map(SUED, TestMessages.SUED_ORU);

        assertThat(sued.validation().outcome()).isEqualTo(Outcome.VALID);
        Observation hba1c = sued.observation(0);
        assertThat(hba1c.getCode().getCodingFirstRep().getCode()).isEqualTo(nord.getCode().getCodingFirstRep().getCode());
        assertThat(hba1c.getValueQuantity().getCode()).isEqualTo(nord.getValueQuantity().getCode());
        assertThat(hba1c.getCode().getCoding().get(1).getSystem()).isEqualTo(LoincMap.localSystem("sued", "LIS"));
        assertThat(hba1c.getSubject().getReference()).isEqualTo("Patient/sued-S0000001");
        // potassium sent as mmol/l: stored with the UCUM code, the unit as sent kept
        Observation potassium = sued.observation(1);
        assertThat(potassium.getValueQuantity().getUnit()).isEqualTo("mmol/l");
        assertThat(potassium.getValueQuantity().getCode()).isEqualTo("mmol/L");
    }

    @Test
    void timesWithoutOffsetAreLocalTimeOfTheHospital() {
        // 09:20 in Germany in March is CET, UTC+1
        assertThat(map(SUED, TestMessages.SUED_ORU).observation(0).getEffectiveDateTimeType().getValue().toInstant())
                .isEqualTo(Instant.parse("2024-03-14T08:20:00Z"));
    }

    @Test
    void readsV2TimesWithOffsetOrInTheHospitalZoneWithDaylightSavingTime() {
        assertThat(Hl7v2Mapper.instant("20240314093000+0100", ZoneOffset.UTC)).isEqualTo(Instant.parse("2024-03-14T08:30:00Z"));
        assertThat(Hl7v2Mapper.instant("20240314093000-0500", ZoneOffset.UTC)).isEqualTo(Instant.parse("2024-03-14T14:30:00Z"));
        assertThat(Hl7v2Mapper.instant("20240314093000.123+0000", ZoneOffset.UTC)).isEqualTo(Instant.parse("2024-03-14T09:30:00Z"));
        ZoneId berlin = TestMessages.BERLIN;
        assertThat(Hl7v2Mapper.instant("202401150930", berlin)).isEqualTo(Instant.parse("2024-01-15T08:30:00Z"));
        assertThat(Hl7v2Mapper.instant("202407150930", berlin)).isEqualTo(Instant.parse("2024-07-15T07:30:00Z"));
        ZoneId newYork = ZoneId.of("America/New_York");
        assertThat(Hl7v2Mapper.instant("202407150930", newYork)).isEqualTo(Instant.parse("2024-07-15T13:30:00Z"));
        // 02:30 on 31 March 2024 does not exist in Germany: moved forward to 03:30 CEST
        assertThat(Hl7v2Mapper.instant("202403310230", berlin)).isEqualTo(Instant.parse("2024-03-31T01:30:00Z"));
    }

    @Test
    void splitsAFileIntoMessages() {
        List<String> messages = Hl7v2Mapper.splitMessages(TestMessages.ADT_A04 + "\n" + TestMessages.ORU_R01);

        assertThat(messages).hasSize(2);
        assertThat(messages.get(0)).startsWith("MSH|").contains("\rPV1|").doesNotContain("\n");
        assertThat(messages.get(1)).contains("ORU^R01");
    }

    @Test
    void readsMessageControlIdsWithoutParsing() {
        assertThat(Hl7v2Mapper.controlId("MSH|^~\\&|HIS|K|P|D|20240101||ADT^A04|MSG42|P|2.5.1\rPID|1")).isEqualTo("MSG42");
        assertThat(Hl7v2Mapper.controlId("garbage")).isEqualTo("(no MSH-10)");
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
