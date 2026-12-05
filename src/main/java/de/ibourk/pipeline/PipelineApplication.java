package de.ibourk.pipeline;

import ca.uhn.fhir.context.FhirContext;
import de.ibourk.pipeline.fhir.FhirServer;
import de.ibourk.pipeline.omop.OmopDatabase;
import de.ibourk.pipeline.quality.LabRules;
import de.ibourk.pipeline.terminology.LoincMap;
import java.nio.file.Path;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
@EnableConfigurationProperties(PipelineApplication.Settings.class)
public class PipelineApplication {

    /** {@code pipeline.*} in application.yml. */
    @ConfigurationProperties("pipeline")
    public record Settings(String fhirBaseUrl, Path dataDir, Path duckdbPath, boolean runOnStartup) {}

    public static void main(String[] args) {
        SpringApplication.run(PipelineApplication.class, args);
    }

    @Bean
    FhirServer fhirServer(Settings settings) {
        return new FhirServer(FhirContext.forR4(), settings.fhirBaseUrl());
    }

    @Bean
    LoincMap loincMap() {
        return LoincMap.load();
    }

    @Bean
    LabRules labRules() {
        return LabRules.load();
    }

    @Bean(destroyMethod = "close")
    OmopDatabase omopDatabase(Settings settings) {
        return OmopDatabase.open(settings.duckdbPath());
    }
}
