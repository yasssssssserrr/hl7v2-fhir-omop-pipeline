package de.ibourk.pipeline;

import ca.uhn.hl7v2.HL7Exception;
import de.ibourk.pipeline.fhir.FhirServer;
import de.ibourk.pipeline.ingest.Hl7v2Mapper;
import de.ibourk.pipeline.ingest.PoctCsvMapper;
import de.ibourk.pipeline.omop.OmopDatabase;
import de.ibourk.pipeline.omop.OmopEtl;
import de.ibourk.pipeline.terminology.LoincMap;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.hl7.fhir.r4.model.Encounter;
import org.hl7.fhir.r4.model.Observation;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** Runs the whole flow: v2 messages and POCT CSV → FHIR → HAPI → OMOP in DuckDB. */
@Component
public class Pipeline {

    public enum State { IDLE, WAITING_FOR_FHIR, LOADING, TRANSFORMING, DONE, FAILED }

    /** What the last run did; shown on the dashboard. */
    public record Status(
            State state,
            String message,
            int messages,
            int rejectedMessages,
            int poctRows,
            int resourcesLoaded,
            OmopEtl.Counts omop,
            Instant finishedAt) {

        static Status of(State state, String message) {
            return new Status(state, message, 0, 0, 0, 0, null, null);
        }
    }

    static final String MESSAGES_FILE = "hl7v2/messages.hl7";
    static final String POCT_FILE = "poct/urine-strip.csv";
    private static final Duration FHIR_WAIT = Duration.ofMinutes(10);
    private static final Duration FHIR_RETRY = Duration.ofSeconds(5);
    private static final Logger log = LoggerFactory.getLogger(Pipeline.class);

    private final PipelineApplication.Settings settings;
    private final FhirServer fhir;
    private final LoincMap terminology;
    private final OmopDatabase omop;
    private final AtomicReference<Status> status = new AtomicReference<>(Status.of(State.IDLE, "Not started"));

    public Pipeline(PipelineApplication.Settings settings, FhirServer fhir, LoincMap terminology, OmopDatabase omop) {
        this.settings = settings;
        this.fhir = fhir;
        this.terminology = terminology;
        this.omop = omop;
    }

    public Status status() {
        return status.get();
    }

    @EventListener(ApplicationReadyEvent.class)
    void runOnStartup() {
        if (settings.runOnStartup()) {
            new Thread(this::run, "pipeline").start();
        }
    }

    /** Runs the pipeline once; the outcome is in {@link #status()}. */
    public void run() {
        try {
            status.set(Status.of(State.WAITING_FOR_FHIR, "Waiting for the FHIR server at " + settings.fhirBaseUrl()));
            waitForFhir();

            status.set(Status.of(State.LOADING, "Mapping source data and loading it into FHIR"));
            Ingested in = ingest(settings.dataDir());
            int loaded = fhir.put(in.ordered());
            log.info("Loaded {} resources into {}", loaded, settings.fhirBaseUrl());

            status.set(Status.of(State.TRANSFORMING, "Reading FHIR and building the OMOP tables"));
            List<Patient> patients = fhir.readAll(Patient.class);
            List<Encounter> encounters = fhir.readAll(Encounter.class);
            List<Observation> observations = fhir.readAll(Observation.class,
                    Observation.CATEGORY.exactly().systemAndCode(
                            "http://terminology.hl7.org/CodeSystem/observation-category", "laboratory"));
            OmopEtl.Counts counts;
            try (Connection db = omop.connect()) {
                counts = OmopEtl.rebuild(db, patients, encounters, observations);
            }
            log.info("OMOP: {}", counts);

            status.set(new Status(State.DONE, "Done", in.messages(), in.rejected(), in.poctRows(), loaded, counts, Instant.now()));
        } catch (Exception e) {
            log.error("Pipeline failed", e);
            status.set(Status.of(State.FAILED, e.getClass().getSimpleName() + ": " + e.getMessage()));
        }
    }

    private void waitForFhir() throws InterruptedException {
        Instant deadline = Instant.now().plus(FHIR_WAIT);
        while (true) {
            try {
                fhir.ping();
                return;
            } catch (RuntimeException e) {
                if (Instant.now().isAfter(deadline)) {
                    throw new IllegalStateException("FHIR server not reachable after " + FHIR_WAIT.toMinutes() + " minutes", e);
                }
                Thread.sleep(FHIR_RETRY.toMillis());
            }
        }
    }

    /** The mapped resources by type/id, the latest message winning, plus what was read. */
    record Ingested(Map<String, Resource> resources, int messages, int rejected, int poctRows) {

        /** Patients, then encounters, then observations, so every reference points to a resource already loaded. */
        List<Resource> ordered() {
            List<Resource> ordered = new ArrayList<>();
            for (Class<?> type : List.of(Patient.class, Encounter.class, Observation.class)) {
                resources.values().stream().filter(type::isInstance).forEach(ordered::add);
            }
            return ordered;
        }
    }

    Ingested ingest(Path dataDir) throws IOException {
        Map<String, Resource> resources = new LinkedHashMap<>();
        Hl7v2Mapper v2 = new Hl7v2Mapper(terminology);
        List<String> messages = Hl7v2Mapper.splitMessages(read(dataDir.resolve(MESSAGES_FILE)));
        int rejected = 0;
        for (String message : messages) {
            try {
                v2.map(message).forEach(r -> resources.put(r.fhirType() + "/" + r.getIdElement().getIdPart(), r));
            } catch (HL7Exception | RuntimeException e) {
                rejected++;
                log.warn("Rejected message {}: {}", controlId(message), e.getMessage());
            }
        }
        List<Observation> poct = new PoctCsvMapper(terminology).map(read(dataDir.resolve(POCT_FILE)));
        poct.forEach(r -> resources.put("Observation/" + r.getIdElement().getIdPart(), r));
        log.info("Mapped {} messages ({} rejected) and {} POCT rows to {} resources",
                messages.size(), rejected, poct.size(), resources.size());
        return new Ingested(resources, messages.size(), rejected, poct.size());
    }

    private static String read(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            throw new IOException("Source file not found: " + file.toAbsolutePath());
        }
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    /** MSH-10, for log lines about a message that may not parse. */
    static String controlId(String er7) {
        String msh = er7.split("\r", 2)[0];
        String[] fields = msh.split("\\|", -1);
        return fields.length > 9 ? fields[9] : "(no MSH-10)";
    }
}
