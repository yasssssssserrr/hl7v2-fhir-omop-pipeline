# HL7 v2 → FHIR → OMOP lab pipeline

[![CI](https://github.com/yasssssssserrr/hl7v2-fhir-omop-pipeline/actions/workflows/ci.yml/badge.svg)](https://github.com/yasssssssserrr/hl7v2-fhir-omop-pipeline/actions/workflows/ci.yml)

Hospitals still exchange most clinical data as HL7 v2, while research networks such as the Medizininformatik-Initiative work on FHIR and OMOP. This pipeline covers both sides for laboratory data:

1. **Ingest** the feeds a hospital would have: HL7 v2 `ADT^A01/A03/A04` and `ORU^R01` messages from the HIS and the lab system, and a point-of-care urine strip export as a German CSV (semicolons, decimal commas, local time).
2. **Map** them to FHIR R4 `Patient`, `Encounter` and lab `Observation` resources, following the HL7 Version 2 to FHIR implementation guide. A terminology step maps every local test code to LOINC and UCUM.
3. **Load** them into a HAPI FHIR server with idempotent `PUT` transactions.
4. **Transform** what is on the FHIR server into an OMOP CDM 5.4 subset (`person`, `visit_occurrence`, `measurement`, `observation_period`) in DuckDB, using standard concept ids checked against OHDSI Athena.
5. **Show** the result on a small dashboard: what came in, what was loaded, how much maps to standard concepts, and the value distribution of each measurement.

The patients are synthetic, generated with [Synthea](https://github.com/synthetichealth/synthea). The [architecture document](docs/ARCHITECTURE.md) has the mapping tables, the id and ownership rules, and the design decisions.

**Stack:** Java 17, Spring Boot 4, HAPI v2 (v2.5.1 structures), HAPI FHIR (R4), DuckDB, plain HTML/CSS/JS

![The dashboard: 1,329 source records, 3,411 FHIR resources, 3,146 OMOP measurements at 100 % LOINC coverage, monthly volume, the HbA1c distribution and two example cohorts](docs/screenshots/dashboard.png)

## Run it with Docker

```bash
docker compose up --build
```

This starts a [HAPI FHIR](https://hapifhir.io) R4 server on <http://localhost:8080/fhir> and the pipeline with its dashboard on <http://localhost:8090>. The pipeline waits for the FHIR server, loads the committed feed in [`data/`](data), builds the OMOP tables, and the dashboard shows its progress until it is done (about a minute after HAPI is up).

The API behind the dashboard:

| Endpoint | Returns |
|---|---|
| `GET /api/status` | Run state, message and row counts, rejects, resources loaded, OMOP counts |
| `GET /api/dashboard` | Totals, monthly volume, measurements per concept, terminology coverage, example cohorts |
| `GET /api/measurements/{conceptId}/distribution` | Quartiles and a 20-bin histogram for one OMOP concept |

## Run it from source

You need Java 17+ and a FHIR R4 server on <http://localhost:8080/fhir>, for example `docker compose up fhir`.

```bash
./mvnw spring-boot:run
```

| Variable | Default | Meaning |
|---|---|---|
| `PIPELINE_FHIR_BASE_URL` | `http://localhost:8080/fhir` | FHIR server to load into and read back from |
| `PIPELINE_DATA_DIR` | `data` | Folder with `hl7v2/messages.hl7` and `poct/urine-strip.csv` |
| `PIPELINE_DUCKDB_PATH` | `target/omop.duckdb` | OMOP database file, rebuilt on every run |

### Regenerate the feed

The feed is generated once and committed, so neither the build nor CI needs Synthea. To make it again, run [Synthea v4.0.0](https://github.com/synthetichealth/synthea/releases/tag/v4.0.0) with CSV export (`java -jar synthea-with-dependencies.jar -s 42 -p 60 --exporter.csv.export=true`), then:

```bash
./mvnw -q compile org.codehaus.mojo:exec-maven-plugin:3.5.1:java \
  -Dexec.mainClass=de.ibourk.pipeline.synthea.FeedGenerator \
  "-Dexec.args=<synthea>/output/csv data"
```

## Tests

```bash
./mvnw verify
```

The tests cover the v2 and CSV mappers (times with and without offsets, corrected and cancelled results, unmapped codes, repeated codes with OBX-4 sub-IDs), the LOINC map, the OMOP ETL and the analytics queries on an in-memory DuckDB, the HTTP endpoints, the feed generator, and a run of the mapping step over the whole committed feed: 695 messages, none rejected, every result with a LOINC code. CI also runs the Docker Compose setup end to end: it waits for the run to finish, checks that the FHIR server and the OMOP tables hold the same patients, and takes a screenshot of the dashboard.

## Limits

- Synthetic data only. Synthea values are not clinically calibrated: some HbA1c results are as low as 2.3 %, which a real lab would not report.
- One terminology table for one hospital. Codes that are not in it still load to FHIR with their local coding and land in OMOP with `measurement_concept_id = 0`; the dashboard lists them first.
- v2 times without a UTC offset are read as UTC. A real feed would need its source time zone configured.
- The OMOP load rebuilds the tables from the FHIR server on every run instead of loading increments, and covers only the tables lab data needs.
- The FHIR server is open, without authentication, as is usual for a local HAPI test server.

## License

[MIT](LICENSE) © Yasser Ibourk
