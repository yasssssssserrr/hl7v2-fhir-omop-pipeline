package de.ibourk.pipeline.synthea;

import static org.assertj.core.api.Assertions.assertThat;

import de.ibourk.pipeline.TestMessages;
import de.ibourk.pipeline.ingest.Hl7v2Mapper;
import de.ibourk.pipeline.ingest.Hospital;
import de.ibourk.pipeline.ingest.PoctCsvMapper;
import de.ibourk.pipeline.quality.Validation;
import de.ibourk.pipeline.terminology.LoincMap;
import java.util.List;
import java.util.Map;
import org.hl7.fhir.r4.model.Observation;
import org.junit.jupiter.api.Test;

class FeedGeneratorTest {

    private static final String PATIENTS = """
            Id,BIRTHDATE,DEATHDATE,SSN,DRIVERS,PASSPORT,PREFIX,FIRST,MIDDLE,LAST,SUFFIX,MAIDEN,MARITAL,RACE,ETHNICITY,GENDER,BIRTHPLACE,ADDRESS,CITY,STATE,COUNTY,FIPS,ZIP,LAT,LON,HEALTHCARE_EXPENSES,HEALTHCARE_COVERAGE,INCOME
            p-1,1970-05-01,,999-00-0000,,,Mr.,Jon12,,Doe34,,,M,white,nonhispanic,M,Boston  Massachusetts  US,1 Main St,Boston,Massachusetts,Suffolk County,,02101,42.3,-71.0,0,0,50000
            p-2,1980-01-01,,999-00-0001,,,Ms.,Ann56,,Roe78,,,S,white,nonhispanic,F,Boston  Massachusetts  US,2 Main St,Boston,Massachusetts,Suffolk County,,02101,42.3,-71.0,0,0,50000
            """;

    private static final String ENCOUNTERS = """
            Id,START,STOP,PATIENT,ORGANIZATION,PROVIDER,PAYER,ENCOUNTERCLASS,CODE,DESCRIPTION,BASE_ENCOUNTER_COST,TOTAL_CLAIM_COST,PAYER_COVERAGE,REASONCODE,REASONDESCRIPTION
            e-2023,2023-06-01T08:00:00Z,2023-06-01T08:30:00Z,p-1,o,pr,pa,ambulatory,185349003,"Encounter for check up, general (procedure)",85,85,0,,
            e-2020,2020-06-01T08:00:00Z,2020-06-01T08:30:00Z,p-1,o,pr,pa,wellness,410620009,Well child visit (procedure),85,85,0,,
            e-s,2023-01-10T08:00:00Z,2023-01-10T08:30:00Z,p-2,o,pr,pa,ambulatory,185349003,Check up,85,85,0,,
            """;

    /** In scope: glucose (LIS) and urine pH (POCT) in 2023. Out: a vital sign, an unmapped LOINC, a 2020 result. */
    private static final String OBSERVATIONS = """
            DATE,PATIENT,ENCOUNTER,CATEGORY,CODE,DESCRIPTION,VALUE,UNITS,TYPE
            2023-06-01T08:00:00Z,p-1,e-2023,laboratory,2339-0,Glucose [Mass/volume] in Blood,98.4,mg/dL,numeric
            2023-06-01T08:00:00Z,p-1,e-2023,laboratory,5803-2,pH of Urine by Test strip,6.5,pH,numeric
            2023-06-01T08:00:00Z,p-1,e-2023,vital-signs,8302-2,Body Height,180.1,cm,numeric
            2023-06-01T08:00:00Z,p-1,e-2023,laboratory,718-7,Hemoglobin [Mass/volume] in Blood,14.1,g/dL,numeric
            2020-06-01T08:00:00Z,p-1,e-2020,laboratory,2339-0,Glucose [Mass/volume] in Blood,91.0,mg/dL,numeric
            2023-01-10T08:00:00Z,p-2,e-s,laboratory,2339-0,Glucose [Mass/volume] in Blood,101.0,mg/dL,numeric
            """;

    private final LoincMap terminology = LoincMap.load();

    private Map<String, FeedGenerator.Feed> feeds() throws Exception {
        return new FeedGenerator(terminology).generate(FeedGenerator.parseCsv(PATIENTS),
                FeedGenerator.parseCsv(ENCOUNTERS), FeedGenerator.parseCsv(OBSERVATIONS));
    }

    private FeedGenerator.Feed generate() throws Exception {
        return feeds().get("nord");
    }

    /** The site as a hospital; the fixture patient ids (p-1) are not UUIDs, so any record number is accepted. */
    private static Hospital hospital(String id) {
        Hospital h = FeedGenerator.SITES.stream().filter(s -> s.id().equals(id)).findFirst().orElseThrow().hospital();
        return new Hospital(h.id(), h.name(), h.facility(), h.timeZone(), java.util.regex.Pattern.compile(".+"));
    }

    private static Observation mapOne(Hospital hospital, String er7) {
        Hl7v2Mapper mapper = new Hl7v2Mapper(hospital, LoincMap.load(), TestMessages.RULES);
        Validation validation = mapper.validation(er7);
        List<?> resources = mapper.map(er7, validation);
        assertThat(validation.rejected()).as(validation.issues().toString()).isFalse();
        return (Observation) resources.get(0);
    }

    @Test
    void writesAdmissionResultsAndDischargeInTimeOrder() throws Exception {
        List<String> messages = Hl7v2Mapper.splitMessages(generate().messages());

        assertThat(messages).extracting(m -> m.split("\\|")[8])
                .containsExactly("ADT^A04^ADT_A01", "ORU^R01^ORU_R01", "ADT^A03^ADT_A03");
        assertThat(messages.get(1)).contains("OBX|1|NM|GLU-B^Glukose (Vollblut)^L||98.4|mg/dL")
                .doesNotContain("OBX|2");
    }

    @Test
    void localCodesMapBackToSyntheasLoincCodes() throws Exception {
        FeedGenerator.Feed feed = generate();

        Observation glucose = mapOne(hospital("nord"), Hl7v2Mapper.splitMessages(feed.messages()).get(1));
        Observation ph = new PoctCsvMapper(hospital("nord"), terminology, TestMessages.RULES).map(feed.poctCsv())
                .get(0).observation();

        assertThat(glucose.getCode().getCodingFirstRep().getCode()).isEqualTo("2339-0");
        assertThat(glucose.getValueQuantity().getValue()).isEqualByComparingTo("98.4");
        assertThat(ph.getCode().getCodingFirstRep().getCode()).isEqualTo("5803-2");
        assertThat(ph.getValueQuantity().getValue()).isEqualByComparingTo("6.5");
    }

    @Test
    void writesPoctResultsAsAGermanCsvExport() throws Exception {
        FeedGenerator.Feed feed = generate();

        assertThat(feed.poctRows()).isEqualTo(1);
        // 08:00 UTC is 10:00 summer time in Germany
        assertThat(feed.poctCsv().lines().toList().get(1))
                .isEqualTo("p-1;e-2023;01.06.2023 10:00;U-PH;Urin pH (Streifen);6,5;pH");
        assertThat(feed.messages()).contains("|20230601100000+0200");
    }

    @Test
    void secondHospitalGetsItsOwnCodesRecordNumbersLocalTimesAndUnitSpelling() throws Exception {
        List<String> messages = Hl7v2Mapper.splitMessages(feeds().get("sued").messages());

        assertThat(messages).hasSize(3);
        // 08:00 UTC in January is 09:00 in Germany, sent without offset
        assertThat(messages.get(1)).contains("|KLINIKUM_SUED|", "PID|1||S0000001^^^KLINIKUM_SUED^MR",
                "OBX|1|NM|GLUC^Glucose i.S.^L||101.0|mg/dl|||||F|||20230110090000\r");
        Observation glucose = mapOne(hospital("sued"), messages.get(1));
        assertThat(glucose.getCode().getCodingFirstRep().getCode()).isEqualTo("2339-0");
        assertThat(glucose.getEffectiveDateTimeType().getValue().toInstant()).hasToString("2023-01-10T08:00:00Z");
    }

    @Test
    void readsQuotedCsvFields() {
        assertThat(FeedGenerator.parseCsv(ENCOUNTERS).get(0).get("DESCRIPTION"))
                .isEqualTo("Encounter for check up, general (procedure)");
        assertThat(FeedGenerator.parseCsv("A,B\n\"say \"\"hi\"\"\",2").get(0).get("A")).isEqualTo("say \"hi\"");
    }
}
