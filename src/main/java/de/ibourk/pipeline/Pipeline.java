package de.ibourk.pipeline;

import de.ibourk.pipeline.fhir.FhirServer;
import de.ibourk.pipeline.ingest.Hl7v2Mapper;
import de.ibourk.pipeline.ingest.Hospital;
import de.ibourk.pipeline.ingest.PoctCsvMapper;
import de.ibourk.pipeline.omop.OmopDatabase;
import de.ibourk.pipeline.omop.OmopEtl;
import de.ibourk.pipeline.quality.LabRules;
import de.ibourk.pipeline.quality.QualityLog;
import de.ibourk.pipeline.quality.Validation;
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
import java.util.stream.Stream;
import org.hl7.fhir.r4.model.Encounter;
import org.hl7.fhir.r4.model.Observation;
import org.hl7.fhir.r4.model.Organization;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** Runs the whole flow for every hospital: v2 messages and POCT CSV → validation → FHIR → HAPI → OMOP in DuckDB. */
@Component
public class Pipeline {

    public enum State { IDLE, WAITING_FOR_FHIR, LOADING, TRANSFORMING, DONE, FAILED }

    /** Source records (messages and CSV rows) by validation outcome. */
    public record Quality(int records, int valid, int warnings, int rejected) {

        static Quality of(List<Validation> validations) {
            int valid = 0;
            int warnings = 0;
            int rejected = 0;
            for (Validation v : validations) {
                switch (v.outcome()) {
                    case VALID -> valid++;
                    case WARNING -> warnings++;
                    case REJECTED -> rejected++;
                }
            }
            return new Quality(validations.size(), valid, warnings, rejected);
        }
    }

    /** What the last run did; shown on the dashboard. */
    public record Status(
            State state,
            String message,
            List<String> hospitals,
            int messages,
            int poctRows,
            Quality quality,
            int resourcesLoaded,
            OmopEtl.Counts omop,
            Instant finishedAt) {

        static Status of(State state, String message) {
            return new Status(state, message, List.of(), 0, 0, null, 0, null, null);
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
    private final LabRules rules;
    private final OmopDatabase omop;
    private final AtomicReference<Status> status = new AtomicReference<>(Status.of(State.IDLE, "Not started"));

    public Pipeline(PipelineApplication.Settings settings, FhirServer fhir, LoincMap terminology, LabRules rules,
            OmopDatabase omop) {
        this.settings = settings;
        this.fhir = fhir;
        this.terminology = terminology;
        this.rules = rules;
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

            status.set(Status.of(State.LOADING, "Validating and mapping source data, loading it into FHIR"));
            Ingested in = ingest(settings.dataDir());
            int loaded = fhir.put(in.ordered());
            log.info("Loaded {} resources into {}", loaded, settings.fhirBaseUrl());

            status.set(Status.of(State.TRANSFORMING, "Reading FHIR and building the OMOP tables"));
            List<Organization> organizations = fhir.readAll(Organization.class);
            List<Patient> patients = fhir.readAll(Patient.class);
            List<Encounter> encounters = fhir.readAll(Encounter.class);
            List<Observation> observations = fhir.readAll(Observation.class,
                    Observation.CATEGORY.exactly().systemAndCode(
                            "http://terminology.hl7.org/CodeSystem/observation-category", "laboratory"));
            OmopEtl.Counts counts;
            try (Connection db = omop.connect()) {
                counts = OmopEtl.rebuild(db, organizations, patients, encounters, observations);
                QualityLog.write(db, in.validations());
            }
            log.info("OMOP: {}", counts);

            status.set(new Status(State.DONE, "Done", in.hospitals(), in.messages(), in.poctRows(),
                    Quality.of(in.validations()), loaded, counts, Instant.now()));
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

    /** The mapped resources by type/id, the latest message winning, plus what was read and how it validated. */
    record Ingested(Map<String, Resource> resources, List<Validation> validations, List<String> hospitals,
            int messages, int poctRows) {

        /** Organizations, patients, encounters, observations: every reference points to a resource already loaded. */
        List<Resource> ordered() {
            List<Resource> ordered = new ArrayList<>();
            for (Class<?> type : List.of(Organization.class, Patient.class, Encounter.class, Observation.class)) {
                resources.values().stream().filter(type::isInstance).forEach(ordered::add);
            }
            return ordered;
        }
    }

    /** Reads every hospital folder of the data directory: a folder with a {@code hospital.properties}. */
    Ingested ingest(Path dataDir) throws IOException {
        List<Hospital> hospitals = hospitals(dataDir);
        Map<String, Resource> resources = new LinkedHashMap<>();
        Map<String, Validation> origin = new LinkedHashMap<>();
        List<Validation> validations = new ArrayList<>();
        int messageCount = 0;
        int poctRows = 0;
        for (Hospital hospital : hospitals) {
            Path folder = dataDir.resolve(hospital.id());
            Organization organization = hospital.organization();
            resources.put("Organization/" + hospital.id(), organization);
            Path messagesFile = folder.resolve(MESSAGES_FILE);
            Path poctFile = folder.resolve(POCT_FILE);
            if (!Files.isRegularFile(messagesFile) && !Files.isRegularFile(poctFile)) {
                throw new IOException("Hospital " + hospital.id() + " has neither " + MESSAGES_FILE + " nor " + POCT_FILE);
            }
            if (Files.isRegularFile(messagesFile)) {
                Hl7v2Mapper v2 = new Hl7v2Mapper(hospital, terminology, rules);
                List<String> messages = Hl7v2Mapper.splitMessages(read(messagesFile));
                messageCount += messages.size();
                for (String message : messages) {
                    Validation validation = v2.validation(message);
                    validations.add(validation);
                    for (Resource r : v2.map(message, validation)) {
                        resources.put(key(r), r);
                        origin.put(key(r), validation);
                    }
                    if (validation.rejected()) {
                        log.warn("Rejected {} message {}: {}", hospital.id(), validation.recordId(), validation.issues());
                    }
                }
            }
            if (Files.isRegularFile(poctFile)) {
                for (PoctCsvMapper.Row row : new PoctCsvMapper(hospital, terminology, rules).map(read(poctFile))) {
                    poctRows++;
                    validations.add(row.validation());
                    if (row.observation() != null) {
                        resources.put(key(row.observation()), row.observation());
                        origin.put(key(row.observation()), row.validation());
                    }
                }
            }
        }
        rejectDanglingReferences(resources, origin);
        Quality quality = Quality.of(validations);
        log.info("{} hospitals: {} messages and {} POCT rows; {} valid, {} with warnings, {} rejected; {} resources",
                hospitals.size(), messageCount, poctRows, quality.valid(), quality.warnings(), quality.rejected(),
                resources.size());
        return new Ingested(resources, validations, hospitals.stream().map(Hospital::id).toList(), messageCount, poctRows);
    }

    /**
     * Rejects the records whose resources point to a patient or visit that is not loaded, for example because its
     * ADT was rejected: HAPI would refuse the whole transaction. Repeats until no reference dangles.
     */
    static void rejectDanglingReferences(Map<String, Resource> resources, Map<String, Validation> origin) {
        boolean changed = true;
        while (changed) {
            changed = false;
            for (var entry : List.copyOf(resources.entrySet())) {
                String missing = danglingReference(entry.getValue(), resources);
                if (missing == null) continue;
                Validation validation = origin.get(entry.getKey());
                validation.reject("UNKNOWN_REFERENCE", missing + " is not loaded: its ADT is missing or was rejected");
                origin.entrySet().stream().filter(e -> e.getValue() == validation).map(Map.Entry::getKey)
                        .forEach(resources::remove);
                changed = true;
            }
        }
    }

    private static String danglingReference(Resource resource, Map<String, Resource> resources) {
        List<String> references = new ArrayList<>();
        if (resource instanceof Observation o) {
            references.add(o.getSubject().getReference());
            if (o.hasEncounter()) references.add(o.getEncounter().getReference());
        } else if (resource instanceof Encounter e) {
            references.add(e.getSubject().getReference());
        }
        return references.stream().filter(ref -> !resources.containsKey(ref)).findFirst().orElse(null);
    }

    static List<Hospital> hospitals(Path dataDir) throws IOException {
        if (!Files.isDirectory(dataDir)) throw new IOException("Data directory not found: " + dataDir.toAbsolutePath());
        List<Hospital> hospitals = new ArrayList<>();
        try (Stream<Path> folders = Files.list(dataDir)) {
            for (Path folder : folders.filter(f -> Files.isRegularFile(f.resolve(Hospital.CONFIG_FILE))).sorted().toList()) {
                hospitals.add(Hospital.load(folder));
            }
        }
        if (hospitals.isEmpty()) {
            throw new IOException("No hospital folder with a " + Hospital.CONFIG_FILE + " in " + dataDir.toAbsolutePath());
        }
        return hospitals;
    }

    private static String key(Resource resource) {
        return resource.fhirType() + "/" + resource.getIdElement().getIdPart();
    }

    private static String read(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            throw new IOException("Source file not found: " + file.toAbsolutePath());
        }
        return Files.readString(file, StandardCharsets.UTF_8);
    }
}
