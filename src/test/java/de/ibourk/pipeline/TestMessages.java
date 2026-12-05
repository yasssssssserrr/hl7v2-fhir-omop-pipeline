package de.ibourk.pipeline;

import de.ibourk.pipeline.ingest.Hl7v2Mapper;
import de.ibourk.pipeline.ingest.Hospital;
import de.ibourk.pipeline.ingest.PoctCsvMapper;
import de.ibourk.pipeline.quality.LabRules;
import de.ibourk.pipeline.quality.Validation;
import de.ibourk.pipeline.terminology.LoincMap;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.hl7.fhir.r4.model.Encounter;
import org.hl7.fhir.r4.model.Observation;
import org.hl7.fhir.r4.model.Organization;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.Resource;

/**
 * HL7 v2 and POCT fixtures shared by the tests: one outpatient visit of patient {@code P1} at Klinikum Nord as
 * its source systems send it, with segments separated by line breaks as in {@code messages.hl7}, and the same
 * kind of results from Klinikum Süd, which uses other codes and sends local times without offset.
 */
public final class TestMessages {

    public static final ZoneId BERLIN = ZoneId.of("Europe/Berlin");
    public static final Hospital NORD = new Hospital("nord", "Klinikum Nord", "KLINIKUM_NORD", BERLIN, Pattern.compile("P[0-9]+"));
    public static final Hospital SUED = new Hospital("sued", "Klinikum Süd", "KLINIKUM_SUED", BERLIN, Pattern.compile("S[0-9]{7}"));
    public static final LoincMap TERMINOLOGY = LoincMap.load();
    public static final LabRules RULES = LabRules.load();

    public static final String ADT_A04 = """
            MSH|^~\\&|HIS|KLINIKUM_NORD|PIPELINE|DIZ|20240314080000+0000||ADT^A04^ADT_A01|MSG1|P|2.5.1
            EVN||20240314080000+0000
            PID|1||P1^^^KLINIKUM_NORD^MR||Muster^Erika^Maria||19650212|F|||Hauptstr. 1^^Lübeck^SH^23552^DE
            PV1|1|O|||||||||||||||||V1|||||||||||||||||||||||||20240314080000+0000
            """;

    public static final String ADT_A03 = """
            MSH|^~\\&|HIS|KLINIKUM_NORD|PIPELINE|DIZ|20240314093000+0000||ADT^A03^ADT_A03|MSG3|P|2.5.1
            EVN||20240314093000+0000
            PID|1||P1^^^KLINIKUM_NORD^MR||Muster^Erika^Maria||19650212|F|||Hauptstr. 1^^Lübeck^SH^23552^DE
            PV1|1|O|||||||||||||||||V1|||||||||||||||||||||||||20240314080000+0000|20240314093000+0000
            """;

    /**
     * HbA1c 7.1 % with a reference range, a corrected eGFR without OBX-14 (time from OBR-7), a cancelled test
     * without a value, and a local code that is not in the terminology table.
     */
    public static final String ORU_R01 = """
            MSH|^~\\&|LIS|KLINIKUM_NORD|PIPELINE|DIZ|20240314083000+0000||ORU^R01^ORU_R01|MSG2|P|2.5.1
            PID|1||P1^^^KLINIKUM_NORD^MR||Muster^Erika^Maria||19650212|F
            PV1|1|O|||||||||||||||||V1
            OBR|1|||LAB^Laborauftrag^L|||20240314081500+0000
            OBX|1|NM|HBA1C^HbA1c^L||7.1|%|4.0-6.0||||F|||20240314082000+0000
            OBX|2|NM|EGFR^eGFR (MDRD)^L||52|mL/min/{1.73_m2}|||||C
            OBX|3|NM|K-B^Kalium (Vollblut)^L|||mmol/L|||||X|||20240314082000+0000
            OBX|4|NM|FERR^Ferritin^L||85|ng/mL|||||F|||20240314082000+0000
            """;

    public static final String POCT_CSV = """
            patient_id;visit_number;measured_at;test_code;test_name;result;unit
            P1;V1;14.03.2024 09:05;U-PH;Urin pH (Streifen);6,5;pH
            P1;V1;14.03.2024 09:05;U-SG;Urin spez. Gewicht (Streifen);1,015;{nominal}
            """;

    /** Klinikum Süd: HbA1c as GLYCO, potassium as K in mmol/l, the time 09:20 local without offset. */
    public static final String SUED_ORU = """
            MSH|^~\\&|LIS|KLINIKUM_SUED|PIPELINE|DIZ|20240314092500||ORU^R01^ORU_R01|S000002|P|2.5.1
            PID|1||S0000001^^^KLINIKUM_SUED^MR||Beispiel^Max||19700101|M
            PV1|1|O|||||||||||||||||F1
            OBR|1|||LAB^Laborauftrag^L|||20240314091500
            OBX|1|NM|GLYCO^Glykohämoglobin A1c^L||7.1|%|||||F|||20240314092000
            OBX|2|NM|K^Kalium^L||4.2|mmol/l|||||F|||20240314092000
            """;

    /** The fixtures mapped to FHIR, the A03 replacing the A04 as in the pipeline. */
    public record Fhir(List<Organization> organizations, List<Patient> patients, List<Encounter> encounters,
            List<Observation> observations) {}

    /** Maps one message of a hospital; the validation it got is thrown away. */
    public static List<Resource> map(Hospital hospital, String message) {
        String er7 = Hl7v2Mapper.splitMessages(message).get(0);
        Hl7v2Mapper mapper = new Hl7v2Mapper(hospital, TERMINOLOGY, RULES);
        return mapper.map(er7, mapper.validation(er7));
    }

    public static Fhir fhir() {
        Map<String, Resource> byId = new LinkedHashMap<>();
        for (String message : List.of(ADT_A04, ORU_R01, ADT_A03)) {
            for (Resource r : map(NORD, message)) {
                byId.put(r.fhirType() + "/" + r.getIdElement().getIdPart(), r);
            }
        }
        new PoctCsvMapper(NORD, TERMINOLOGY, RULES).map(POCT_CSV).stream().map(PoctCsvMapper.Row::observation)
                .forEach(r -> byId.put("Observation/" + r.getIdElement().getIdPart(), r));
        return new Fhir(
                List.of(NORD.organization()),
                byId.values().stream().filter(Patient.class::isInstance).map(Patient.class::cast).toList(),
                byId.values().stream().filter(Encounter.class::isInstance).map(Encounter.class::cast).toList(),
                byId.values().stream().filter(Observation.class::isInstance).map(Observation.class::cast).toList());
    }

    private TestMessages() {}
}
