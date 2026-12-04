package de.ibourk.pipeline;

import static org.assertj.core.api.Assertions.assertThat;

import de.ibourk.pipeline.terminology.LoincMap;
import java.nio.file.Path;
import java.util.List;
import org.hl7.fhir.r4.model.Encounter;
import org.hl7.fhir.r4.model.Observation;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.Resource;
import org.junit.jupiter.api.Test;

/** Runs the mapping step on the committed feed in {@code data/}. */
class PipelineTest {

    private final Pipeline pipeline = new Pipeline(
            new PipelineApplication.Settings("http://unused", Path.of("data"), null, false), null, LoincMap.load(), null);

    @Test
    void mapsTheWholeFeedWithoutRejectsAndWithLoincForEveryResult() throws Exception {
        Pipeline.Ingested in = pipeline.ingest(Path.of("data"));

        assertThat(in.messages()).isEqualTo(695);
        assertThat(in.rejected()).isZero();
        assertThat(in.poctRows()).isEqualTo(634);
        List<Observation> observations = in.resources().values().stream()
                .filter(Observation.class::isInstance).map(Observation.class::cast).toList();
        // one Observation per OBX segment and POCT row: no two results share an id
        assertThat(observations).hasSize(2512 + 634).allSatisfy(o ->
                assertThat(o.getCode().getCodingFirstRep().getSystem()).isEqualTo(LoincMap.LOINC_SYSTEM));
    }

    @Test
    void ordersPatientsBeforeEncountersBeforeObservationsAndFinishesEveryVisit() throws Exception {
        List<Resource> ordered = pipeline.ingest(Path.of("data")).ordered();

        int lastPatient = indexOfLast(ordered, Patient.class);
        int firstEncounter = ordered.indexOf(ordered.stream().filter(Encounter.class::isInstance).findFirst().orElseThrow());
        int lastEncounter = indexOfLast(ordered, Encounter.class);
        int firstObservation = ordered.indexOf(ordered.stream().filter(Observation.class::isInstance).findFirst().orElseThrow());
        assertThat(lastPatient).isLessThan(firstEncounter);
        assertThat(lastEncounter).isLessThan(firstObservation);
        // every visit was discharged with an A03, which replaced its A04
        assertThat(ordered).filteredOn(Encounter.class::isInstance)
                .allSatisfy(e -> assertThat(((Encounter) e).getStatus()).isEqualTo(Encounter.EncounterStatus.FINISHED));
    }

    @Test
    void readsMessageControlIdsForLogLines() {
        assertThat(Pipeline.controlId("MSH|^~\\&|HIS|K|P|D|20240101||ADT^A04|MSG42|P|2.5.1\rPID|1")).isEqualTo("MSG42");
        assertThat(Pipeline.controlId("garbage")).isEqualTo("(no MSH-10)");
    }

    private static int indexOfLast(List<Resource> resources, Class<?> type) {
        for (int i = resources.size() - 1; i >= 0; i--) {
            if (type.isInstance(resources.get(i))) return i;
        }
        return -1;
    }
}
