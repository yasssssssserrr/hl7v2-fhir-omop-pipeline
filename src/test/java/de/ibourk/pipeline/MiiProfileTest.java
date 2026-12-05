package de.ibourk.pipeline;

import static org.assertj.core.api.Assertions.assertThat;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.context.support.DefaultProfileValidationSupport;
import ca.uhn.fhir.validation.FhirValidator;
import ca.uhn.fhir.validation.ResultSeverityEnum;
import de.ibourk.pipeline.ingest.LabResult;
import de.ibourk.pipeline.quality.LabRules;
import de.ibourk.pipeline.terminology.LoincMap;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.hl7.fhir.common.hapi.validation.support.CommonCodeSystemsTerminologyService;
import org.hl7.fhir.common.hapi.validation.support.InMemoryTerminologyServerValidationSupport;
import org.hl7.fhir.common.hapi.validation.support.NpmPackageValidationSupport;
import org.hl7.fhir.common.hapi.validation.support.SnapshotGeneratingValidationSupport;
import org.hl7.fhir.common.hapi.validation.support.UnknownCodeSystemWarningValidationSupport;
import org.hl7.fhir.common.hapi.validation.support.ValidationSupportChain;
import org.hl7.fhir.common.hapi.validation.validator.FhirInstanceValidator;
import org.hl7.fhir.r4.model.Observation;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Validates the lab Observations of the committed feed against the MII core data set laboratory profile
 * ({@code ObservationLab}, KDS Laborbefund 2026.0.3), with the profile packages from {@code src/test/resources/mii}.
 * There is no terminology server, so LOINC and UCUM codes are not checked against their code systems.
 */
class MiiProfileTest {

    private static FhirValidator validator;
    private static List<Observation> samples;

    @BeforeAll
    static void setUp() throws Exception {
        FhirContext context = FhirContext.forR4();
        NpmPackageValidationSupport packages = new NpmPackageValidationSupport(context);
        packages.loadPackageFromClasspath("mii/de.medizininformatikinitiative.kerndatensatz.meta-2026.0.0.tgz");
        packages.loadPackageFromClasspath("mii/de.medizininformatikinitiative.kerndatensatz.laborbefund-2026.0.3.tgz");
        ValidationSupportChain chain = new ValidationSupportChain(packages, new DefaultProfileValidationSupport(context),
                new CommonCodeSystemsTerminologyService(context), new InMemoryTerminologyServerValidationSupport(context),
                new SnapshotGeneratingValidationSupport(context), new UnknownCodeSystemWarningValidationSupport(context));
        validator = context.newValidator().registerValidatorModule(new FhirInstanceValidator(chain));

        Pipeline pipeline = new Pipeline(new PipelineApplication.Settings("http://unused", Path.of("data"), null, false),
                null, LoincMap.load(), LabRules.load(), null);
        // one Observation per hospital, source and local code: every shape the feed produces
        Map<String, Observation> byShape = new LinkedHashMap<>();
        pipeline.ingest(Path.of("data")).resources().values().stream()
                .filter(Observation.class::isInstance).map(Observation.class::cast)
                .forEach(o -> byShape.putIfAbsent(localCoding(o), o));
        samples = List.copyOf(byShape.values());
    }

    /** The last coding of an Observation's code is always the hospital's local one. */
    private static String localCoding(Observation o) {
        var codings = o.getCode().getCoding();
        var local = codings.get(codings.size() - 1);
        return local.getSystem() + "|" + local.getCode();
    }

    private static List<String> errors(Observation observation) {
        return validator.validateWithResult(observation).getMessages().stream()
                .filter(m -> m.getSeverity().ordinal() >= ResultSeverityEnum.ERROR.ordinal())
                .map(m -> m.getLocationString() + ": " + m.getMessage()).toList();
    }

    private static boolean claimsProfile(Observation o) {
        return o.getMeta().hasProfile(LabResult.MII_OBSERVATION_LAB);
    }

    @Test
    void coversEveryLocalCodeOfBothHospitals() {
        assertThat(samples).hasSize(42);
        assertThat(samples).filteredOn(MiiProfileTest::claimsProfile).hasSize(41);
    }

    @Test
    void everyMappedNumericObservationConformsToObservationLab() {
        Map<String, List<String>> failures = new LinkedHashMap<>();
        samples.stream().filter(MiiProfileTest::claimsProfile).forEach(o -> {
            List<String> errors = errors(o);
            if (!errors.isEmpty()) failures.put(localCoding(o), errors);
        });
        assertThat(failures).as("errors against ObservationLab").isEmpty();
    }

    @Test
    void anObservationWithoutAnApprovedMappingDoesNotClaimTheProfileButIsValidR4() {
        List<Observation> unmapped = samples.stream().filter(o -> !claimsProfile(o)).toList();
        assertThat(unmapped).extracting(o -> o.getCode().getCodingFirstRep().getCode()).containsExactly("ACR-U");
        assertThat(unmapped).allSatisfy(o -> assertThat(errors(o)).isEmpty());
    }

    @Test
    void theValidatorReallyAppliesTheProfile() {
        Observation broken = samples.stream().filter(MiiProfileTest::claimsProfile).findFirst().orElseThrow().copy();
        broken.setIdentifier(List.of());
        assertThat(errors(broken)).anyMatch(m -> m.contains("identifier"));

        Observation noLoincCategory = samples.stream().filter(MiiProfileTest::claimsProfile).findFirst().orElseThrow().copy();
        noLoincCategory.getCategoryFirstRep().getCoding().removeIf(c -> c.getSystem().equals(LoincMap.LOINC_SYSTEM));
        assertThat(errors(noLoincCategory)).anyMatch(m -> m.contains("category"));

        Observation noUcum = samples.stream().filter(MiiProfileTest::claimsProfile).findFirst().orElseThrow().copy();
        noUcum.getValueQuantity().setSystem(null).setCode(null);
        assertThat(errors(noUcum)).anyMatch(m -> m.contains("value"));
    }
}
