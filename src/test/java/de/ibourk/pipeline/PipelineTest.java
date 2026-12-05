package de.ibourk.pipeline;

import static org.assertj.core.api.Assertions.assertThat;

import de.ibourk.pipeline.quality.LabRules;
import de.ibourk.pipeline.quality.Validation;
import de.ibourk.pipeline.terminology.LoincMap;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.hl7.fhir.r4.model.Coding;
import org.hl7.fhir.r4.model.Encounter;
import org.hl7.fhir.r4.model.Observation;
import org.hl7.fhir.r4.model.Organization;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.Resource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Runs the validation and mapping step on the committed feed of both hospitals in {@code data/}. */
class PipelineTest {

    private static Pipeline.Ingested in;

    @BeforeAll
    static void ingestTheCommittedFeed() throws Exception {
        Pipeline pipeline = new Pipeline(new PipelineApplication.Settings("http://unused", Path.of("data"), null, false),
                null, LoincMap.load(), LabRules.load(), null);
        in = pipeline.ingest(Path.of("data"));
    }

    private static <T extends Resource> List<T> all(Class<T> type) {
        return in.resources().values().stream().filter(type::isInstance).map(type::cast).toList();
    }

    @Test
    void readsBothHospitals() {
        assertThat(in.hospitals()).containsExactly("nord", "sued");
        assertThat(in.messages()).isEqualTo(695);
        assertThat(in.poctRows()).isEqualTo(634);
        assertThat(in.validations()).hasSize(695 + 634);
        assertThat(all(Organization.class)).extracting(o -> o.getIdElement().getIdPart()).containsExactly("nord", "sued");
    }

    @Test
    void theOnlyFindingsAreSyntheasKnownQuirks() {
        Map<String, Integer> byCode = new HashMap<>();
        in.validations().forEach(v -> v.issues().forEach(i -> byCode.merge(i.code(), 1, Integer::sum)));

        // eGFR sent in mL/min instead of mL/min/1.73 m², and implausible creatinine and HbA1c values
        assertThat(byCode).containsOnlyKeys("UNIT_INCOMPATIBLE", "IMPLAUSIBLE_VALUE");
        assertThat(byCode.get("UNIT_INCOMPATIBLE")).isEqualTo(34);
        assertThat(in.validations()).filteredOn(Validation::rejected)
                .allSatisfy(v -> assertThat(v.recordId()).matches("[NS][0-9]{6}"));
    }

    @Test
    void everyResultOfAnApprovedCodeHasLoincAndOnlyThePendingCodeIsUnmapped() {
        List<Observation> observations = all(Observation.class);

        assertThat(observations).isNotEmpty().allSatisfy(o -> {
            List<String> systems = o.getCode().getCoding().stream().map(Coding::getSystem).toList();
            if (systems.contains(LoincMap.LOINC_SYSTEM)) return;
            assertThat(o.getCode().getCodingFirstRep())
                    .satisfies(c -> assertThat(LoincMap.sourceValue(c.getSystem(), c.getCode())).isEqualTo("sued/LIS/ACR-U"));
        });
    }

    @Test
    void ordersOrganizationsPatientsEncountersObservationsAndFinishesEveryVisit() {
        List<Resource> ordered = in.ordered();

        List<String> types = ordered.stream().map(Resource::fhirType).distinct().toList();
        assertThat(types).containsExactly("Organization", "Patient", "Encounter", "Observation");
        // every visit was discharged with an A03, which replaced its A04
        assertThat(all(Encounter.class))
                .allSatisfy(e -> assertThat(e.getStatus()).isEqualTo(Encounter.EncounterStatus.FINISHED));
    }

    @Test
    void everyReferenceResolvesWithinTheLoad() {
        assertThat(all(Observation.class)).allSatisfy(o -> {
            assertThat(in.resources()).containsKey(o.getSubject().getReference());
            assertThat(in.resources()).containsKey(o.getEncounter().getReference());
        });
        assertThat(all(Patient.class)).allSatisfy(p ->
                assertThat(in.resources()).containsKey(p.getManagingOrganization().getReference()));
    }

    @Test
    void rejectsResultsWhoseAdtIsMissing() {
        Map<String, Resource> resources = new java.util.LinkedHashMap<>();
        Observation orphan = new Observation();
        orphan.setId("o1");
        orphan.setSubject(new org.hl7.fhir.r4.model.Reference("Patient/nord-unknown"));
        resources.put("Observation/o1", orphan);
        Validation validation = new Validation("nord", "LIS", "MSG9");

        Pipeline.rejectDanglingReferences(resources, Map.of("Observation/o1", validation));

        assertThat(resources).isEmpty();
        assertThat(validation.issues()).singleElement().satisfies(i -> assertThat(i.code()).isEqualTo("UNKNOWN_REFERENCE"));
    }
}
