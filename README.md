# HL7 v2 → FHIR → OMOP lab pipeline

[![CI](https://github.com/yasssssssserrr/hl7v2-fhir-omop-pipeline/actions/workflows/ci.yml/badge.svg)](https://github.com/yasssssssserrr/hl7v2-fhir-omop-pipeline/actions/workflows/ci.yml)

Hospitals still exchange most clinical data as HL7 v2, while research networks such as the Medizininformatik-Initiative work on FHIR and OMOP. This pipeline covers both sides for laboratory data from two hospitals:

1. **Ingest** the feeds each hospital would have: HL7 v2 `ADT^A01/A03/A04` and `ORU^R01` messages from the HIS and the lab system, and a point-of-care urine strip export as a German CSV (semicolons, decimal commas, local time). The two hospitals use different local codes, record number formats, unit spellings and timestamps.
2. **Validate** every message and row: structure, facility, identifiers, timestamps, units against the mapped UCUM unit, and plausible ranges. Technical errors reject the record, implausible values are kept and flagged, and every finding is stored.
3. **Map** them to FHIR R4 `Organization`, `Patient`, `Encounter` and lab `Observation` resources, following the HL7 Version 2 to FHIR implementation guide. A terminology step maps each hospital's local test codes to LOINC and UCUM; only reviewed, approved mappings are applied.
4. **Load** them into a HAPI FHIR server with idempotent `PUT` transactions.
5. **Transform** what is on the FHIR server into an OMOP CDM 5.4 subset (`care_site`, `person`, `visit_occurrence`, `measurement`, `observation_period`) in DuckDB, using standard concept ids checked against OHDSI Athena.
6. **Show** the result on a dashboard: data quality and the most frequent findings, coverage per hospital, codes awaiting review, lab volume, value distributions and example cohorts.

The patients are synthetic, generated with [Synthea](https://github.com/synthetichealth/synthea). The [architecture document](docs/ARCHITECTURE.md) has the validation rules, the mapping tables, the id and ownership rules, the terminology review workflow, the design decisions, and what a production deployment would add.

**Stack:** Java 17, Spring Boot 4, HAPI v2 (v2.5.1 structures), HAPI FHIR (R4), DuckDB, plain HTML/CSS/JS ([design rules](DESIGN.md))

![The dashboard: source records by validation outcome, FHIR resources, OMOP measurements and LOINC coverage, the most frequent data quality findings, coverage per hospital and the codes awaiting review](docs/screenshots/dashboard.png)

## Run it with Docker

```bash
docker compose up --build
```

This starts a [HAPI FHIR](https://hapifhir.io) R4 server on <http://localhost:8080/fhir> and the pipeline with its dashboard on <http://localhost:8090>. The pipeline waits for the FHIR server, validates and loads the committed feeds of both hospitals in [`data/`](data), builds the OMOP tables, and the dashboard shows its progress until it is done (about a minute after HAPI is up).

The API behind the dashboard:

| Endpoint | Returns |
|---|---|
| `GET /api/status` | Run state, hospitals, record counts by outcome (valid, warning, rejected), resources loaded, OMOP counts |
| `GET /api/dashboard` | Totals, data quality findings, coverage per hospital, monthly volume, measurements per concept, terminology with mapping status, example cohorts |
| `GET /api/measurements/{conceptId}/distribution` | Quartiles and a 20-bin histogram for one OMOP concept |

## Run it from source

You need Java 17+ and a FHIR R4 server on <http://localhost:8080/fhir>, for example `docker compose up fhir`.

```bash
./mvnw spring-boot:run
```

| Variable | Default | Meaning |
|---|---|---|
| `PIPELINE_FHIR_BASE_URL` | `http://localhost:8080/fhir` | FHIR server to load into and read back from |
| `PIPELINE_DATA_DIR` | `data` | One folder per hospital, each with `hospital.properties`, `hl7v2/messages.hl7` and `poct/urine-strip.csv` |
| `PIPELINE_DUCKDB_PATH` | `target/omop.duckdb` | OMOP database and quality log, rebuilt on every run |

### Regenerate the feed

The feed is generated once and committed, so neither the build nor CI needs Synthea. To make it again, run [Synthea v4.0.0](https://github.com/synthetichealth/synthea/releases/tag/v4.0.0) with CSV export (`java -jar synthea-with-dependencies.jar -s 42 -p 60 --exporter.csv.export=true`), then (this writes `data/nord` and `data/sued`):

```bash
./mvnw -q compile org.codehaus.mojo:exec-maven-plugin:3.5.1:java \
  -Dexec.mainClass=de.ibourk.pipeline.synthea.FeedGenerator \
  "-Dexec.args=<synthea>/output/csv data"
```

## Data quality and terminology

Each record gets an outcome: **valid**, **warning** (loaded unchanged, finding recorded) or **rejected** (nothing loaded, reasons recorded). The findings go to the `dq_record` and `dq_issue` tables next to OMOP, and the dashboard shows the most frequent ones. Units and plausible ranges per LOINC code are configured in [`lab-rules.csv`](src/main/resources/quality/lab-rules.csv); each hospital's facility, time zone and record number format are in its `hospital.properties`.

The mapping table [`local-to-loinc.csv`](src/main/resources/terminology/local-to-loinc.csv) is keyed by hospital, source system and local code, and every row has a status (`APPROVED`, `PENDING`, `REJECTED`) and a version. A change is a pull request that a second person reviews, so the file history is the audit trail. Results of codes without an approved mapping still load with their local coding, reach OMOP with concept 0, and appear on the dashboard under *Codes awaiting review*. The committed table has one pending row on purpose: Klinikum Süd's `ACR-U`.

What adding the second hospital, validation and mapping status changed, on the same Synthea population:

| | Before | After |
|---|---|---|
| Records with a stored outcome | none | 1,329: 1,223 valid, 72 warnings, 34 rejected |
| eGFR results sent in `mL/min` | stored under the per-1.73 m² UCUM code | 34 messages rejected with the reason |
| Implausible values (HbA1c 2.3 %, creatinine 59.6 mg/dL) | not detected | flagged, values kept |
| v2 times without offset | read as UTC | read in the hospital's time zone |
| LOINC coverage shown | 100 % of 3,146 measurements | 99.6 % of 2,759; the 11 results of the pending code are shown as such |

## Tests

```bash
./mvnw verify
```

The tests cover every validation rule, the v2 and CSV mappers of both hospitals (times with and without offsets, daylight saving time, corrected and cancelled results, pending and unknown codes, repeated codes with OBX-4 sub-IDs), the mapping table and lab rules, the lab Observations against the MII laboratory profile, the OMOP ETL on an in-memory DuckDB (repeated runs, corrections, removals, rollback of a failed run), the analytics queries, the HTTP endpoints, the feed generator, and a run over the whole committed feed: 1,329 records, the only rejects being the 34 eGFR messages with the wrong unit, and every reference resolving. CI also runs the Docker Compose setup end to end: it waits for the run to finish, checks the quality counts, that the FHIR server and the OMOP tables hold the same patients and that only the pending code is unmapped, and takes a screenshot of the dashboard.

## Limits

- Synthetic data only. Synthea's quirks (eGFR in the wrong unit, implausible HbA1c and creatinine values) are left in the feed for the validation to find.
- Lab Observations with an approved mapping are validated against the MII laboratory profile (`ObservationLab`, KDS Laborbefund 2026.0.3) in a test. `Patient` and `Encounter` are not validated against the MII person and case profiles, and codes are not checked against a terminology server.
- No record linkage: the same person at both hospitals is two patients.
- The OMOP load rebuilds the tables from the FHIR server on every run instead of loading increments (idempotent and transactional, fast at this size), and covers only the tables lab data needs.
- No authentication or TLS: the FHIR server and the dashboard are open, as is usual for a local development stack. The architecture document lists what a production deployment needs.

## Related projects

[fhir-terminology-service](https://github.com/yasssssssserrr/fhir-terminology-service) serves this repository's reviewed lab code to LOINC table as a FHIR ConceptMap (with value sets and code system lookups). The pipeline does not call it; the table is a copy. [fhir-isik-mii-validator](https://github.com/yasssssssserrr/fhir-isik-mii-validator) checks FHIR resources against the German profiles. See [how the projects relate](https://github.com/yasssssssserrr/yasssssssserrr#how-the-projects-relate).

## License

[MIT](LICENSE) © Yasser Ibourk
