# Architecture

Hospitals exchange clinical data as HL7 v2 messages, research platforms such as the Medizininformatik-Initiative (MII) consume FHIR, and analysts work on the OMOP Common Data Model. This pipeline connects the three for laboratory data from several hospitals, on synthetic data:

1. **Ingest** HL7 v2 messages (ADT and ORU) from each hospital's information and laboratory systems, and a CSV export from its point-of-care testing (POCT) system.
2. **Validate** every message and CSV row: structure, required fields, identifiers, timestamps, units and plausibility. A technical error rejects the record; an implausible value is loaded unchanged and flagged.
3. **Map** them to FHIR R4: `Organization`, `Patient`, `Encounter` and laboratory `Observation`s. A terminology step translates each hospital's local lab codes to LOINC and its units to UCUM.
4. **Load** the resources into a HAPI FHIR server.
5. **Transform** the FHIR data into OMOP CDM 5.4 tables in DuckDB.
6. **Show** the result on a dashboard: data quality, per-hospital coverage, codes awaiting review, lab volume, distributions and cohorts.

## Data flow

```mermaid
flowchart LR
    subgraph Nord["Klinikum Nord (synthetic)"]
        N1["HIS + LIS<br/>HL7 v2 ADT, ORU"]
        N2["POCT<br/>CSV export"]
    end
    subgraph Sued["Klinikum Süd (synthetic)"]
        S1["HIS + LIS<br/>HL7 v2 ADT, ORU"]
        S2["POCT<br/>CSV export"]
    end
    subgraph Pipeline["pipeline (Spring Boot)"]
        Val["Validation<br/>structure, ids, times,<br/>units, plausibility"]
        Map["v2 / CSV → FHIR<br/>HAPI v2 parser"]
        Term["Terminology<br/>hospital + local code → LOINC<br/>unit → UCUM"]
        ETL["FHIR → OMOP ETL"]
        Dash["Dashboard<br/>/api/* + static page"]
    end
    FHIR[("HAPI FHIR R4")]
    OMOP[("DuckDB<br/>OMOP CDM 5.4<br/>+ quality log")]

    N1 --> Val
    N2 --> Val
    S1 --> Val
    S2 --> Val
    Val -- "valid and warned records" --> Map
    Val -- "findings" --> OMOP
    Map <--> Term
    Map -- "transaction Bundles (PUT)" --> FHIR
    FHIR -- "search + offset paging" --> ETL
    ETL --> OMOP
    OMOP --> Dash
```

The FHIR server sits in the middle on purpose. The OMOP ETL reads only from FHIR, not from the v2 messages, so it works against any R4 server with the same resources, as an MII data integration centre (DIZ) would run it against its FHIR store.

## Hospitals

Each hospital is a folder under `data/` with a `hospital.properties`. Adding a hospital means adding a folder and its rows in the terminology table; nothing about a hospital is in the code.

```properties
name=Klinikum Süd
# MSH-4 its messages must carry
facility=KLINIKUM_SUED
# zone of times sent without UTC offset, and of its POCT export
time-zone=Europe/Berlin
# form of its medical record numbers
patient-id-pattern=S[0-9]{7}
```

Identifiers are only unique within a hospital, so every patient and visit id is prefixed with the hospital id (`sued-S0000001`), identifier systems are per hospital (`.../sid/sued/mrn`), and the same person treated at both hospitals is two patients. There is no master patient index; linking records across hospitals is out of scope and, for research, belongs to a trusted third party after pseudonymisation.

**Time zones.** A v2 time with an offset (`20240314093000+0100`) is read as sent. A time without one is local time of the sending hospital, converted with its configured zone, so daylight saving time applies: 09:20 in January is 08:20 UTC, in July 07:20 UTC. A local time in the spring gap moves forward, one in the autumn overlap takes the earlier offset. FHIR and OMOP store UTC; the source message keeps the original.

## Source data

[Synthea](https://github.com/synthetichealth/synthea) generates the patients (v4.0.0, seed 42, 60 living patients, CSV export). Synthea does not write HL7 v2, so `FeedGenerator` turns its CSV into what the source systems of two hospitals would send, splitting the patients between them:

| | Klinikum Nord (`data/nord`) | Klinikum Süd (`data/sued`) |
|---|---|---|
| Messages, POCT rows | 440, 562 | 255, 72 |
| Record numbers | Synthea UUID | `S0000001` |
| Lab codes | `NA-B` *Natrium (Vollblut)*, `HBA1C` | `NA` *Natrium*, `GLYCO` *Glykohämoglobin A1c* |
| v2 times | with UTC offset | local time, no offset |
| Units | `mg/dL`, `mmol/L` | `mg/dl`, `mmol/l` |

Per hospital, `hl7v2/messages.hl7` holds `ADT^A01` or `ADT^A04` at the start of each encounter with lab results, `ORU^R01` with its results, and `ADT^A03` at the discharge, in time order, v2.5.1, one segment per line. `poct/urine-strip.csv` holds urine test strip results, semicolon-separated with decimal commas, as German spreadsheet exports are. Only lab results from 2022 onward are included.

The feed is not cleaned: it carries Synthea's own quirks, which the validation finds (see *Data quality*).

## Data quality

Validation sits between reading a record and creating FHIR resources ([`quality`](../src/main/java/de/ibourk/pipeline/quality)). A record is one v2 message or one CSV row, and gets one outcome:

| Outcome | Effect |
|---|---|
| `VALID` | Loaded |
| `WARNING` | Loaded unchanged; the finding is recorded |
| `REJECTED` | None of its resources are loaded; the reasons are recorded |

A finding is either **technical** (the record breaks the interface contract; usually rejects) or **plausibility** (the record is readable, a value is odd; never rejects). Suspicious values are never changed or deleted.

| Code | Outcome | Check |
|---|---|---|
| `MALFORMED` | rejected | not parseable as v2, a CSV row without 7 columns, or a CSV without its header |
| `UNSUPPORTED_MESSAGE` | rejected | message type other than ADT A01/A03/A04 and ORU R01 |
| `UNEXPECTED_FACILITY` | rejected | MSH-4 is not the hospital's facility |
| `MISSING_PATIENT_ID`, `INVALID_PATIENT_ID` | rejected | PID-3 empty, or not in the hospital's record number format |
| `MISSING_VISIT_NUMBER`, `MISSING_FIELD` | rejected | PV1-19 of an ADT, OBX-3, a CSV test code |
| `INVALID_TIMESTAMP`, `FUTURE_TIMESTAMP`, `MISSING_TIMESTAMP` | rejected | not a valid date/time, more than an hour in the future, a result or discharge without a time |
| `UNIT_INCOMPATIBLE` | rejected | the unit is not a spelling of the mapping's UCUM unit, so the value would be stored under the wrong unit |
| `VALUE_NOT_NUMERIC` | rejected | a mapped numeric test with a text value |
| `UNKNOWN_REFERENCE` | rejected | a result or visit for a patient or visit whose ADT is missing or was rejected (HAPI would refuse the whole transaction) |
| `RESULT_MISSING` | warning (v2), rejected (CSV) | an OBX without a value, for example a cancelled test; a CSV row without a result carries nothing |
| `IMPLAUSIBLE_VALUE` | warning (plausibility) | outside the plausible range of its LOINC code |

The lab rules are configuration, not code: [`lab-rules.csv`](../src/main/resources/quality/lab-rules.csv) lists per LOINC code the accepted unit spellings and a plausible range. The ranges are wide engineering limits for catching broken data, not clinical reference ranges. Record number formats and facilities are in each `hospital.properties`.

Every run writes its findings to DuckDB next to the OMOP tables: `dq_record` (one row per record and its outcome) and `dq_issue` (one row per finding). On the committed feed: 1,329 records, 1,223 valid, 72 with warnings, 34 rejected.

- **34 rejected:** Synthea emits some eGFR results (LOINC 33914-3, per 1.73 m²) in `mL/min`. The first version of this pipeline stored them under the UCUM code `mL/min/{1.73_m2}`, which was wrong.
- **72 warnings:** HbA1c below 3 % and creatinine above 30 mg/dL, both Synthea artefacts.

A message is rejected as a whole, the way an integration engine answers `AR`/`AE` and the sender corrects and resends. Rejecting single results would keep more data but leave orders half loaded.

## HL7 v2 → FHIR

The segment mappings follow the [HL7 Version 2 to FHIR implementation guide](https://build.fhir.org/ig/HL7/v2-to-fhir/):

| v2 | FHIR | Notes |
|---|---|---|
| MSH-4 | `Organization` | The hospital; `Patient.managingOrganization` and `Encounter.serviceProvider` point to it |
| PID-3 | `Patient.id`, `Patient.identifier` | The medical record number, prefixed with the hospital id in the resource id |
| PID-5 | `Patient.name` | |
| PID-7 | `Patient.birthDate` | |
| PID-8 | `Patient.gender` | `M` male, `F` female, `O`/`A` other, `U`/`N` unknown |
| PID-11 | `Patient.address` | |
| PV1-2 | `Encounter.class` | `I` → `IMP`, `E` → `EMER`, `O` → `AMB` (v3 ActCode) |
| PV1-19 | `Encounter.id`, `Encounter.identifier` | The visit number, prefixed with the hospital id in the resource id |
| PV1-44 / PV1-45 | `Encounter.period` | Admission and discharge time |
| MSH-9 trigger | `Encounter.status` | A01/A04 → `in-progress`, A03 → `finished` |
| OBX-3 | `Observation.code` | Local code (code system per hospital and source), plus the LOINC coding if the mapping is approved |
| OBX-5 / OBX-6 | `Observation.valueQuantity` | Numeric value; unit as sent, with the UCUM code of the mapping |
| OBX-7 | `Observation.referenceRange` | `low-high` |
| OBX-11 | `Observation.status` | `F` final, `C` corrected, `P` preliminary, otherwise `unknown` |
| OBX-14, else OBR-7 | `Observation.effectiveDateTime` | |

Every `Observation` gets the categories LOINC `26436-6` and `laboratory`, an `identifier` (type `OBI`, one identifier system per hospital, assigned by the hospital's `Organization`), and references its `Patient` and `Encounter`. POCT rows map to the same `Observation` shape.

**Which message owns what.** ADT messages own `Patient` and `Encounter`; ORU messages and POCT rows only add `Observation`s. The PID and PV1 segments of an ORU are used for the references, not to update the patient. A v2 ADT carries a full snapshot of the patient and the visit, so the latest message wins: the `A03` replaces the `A01` and finishes the encounter.

### MII profile conformance

A numeric result with an approved mapping claims the MII core data set laboratory profile in `meta.profile`: `ObservationLab` of *KDS Laborbefund* 2026.0.3 (module laboratory). A test ([`MiiProfileTest`](../src/test/java/de/ibourk/pipeline/MiiProfileTest.java)) checks that claim with the HAPI FHIR validator and the two profile packages (`laborbefund` and its dependency `meta`, committed under `src/test/resources/mii`, so the build needs no network). It validates one Observation per hospital, source and local code, 42 in all, and asserts:

- all 41 Observations of approved codes have no validation errors against `ObservationLab`;
- the Observation of the pending code (`ACR-U`) does not claim the profile, since the profile needs a LOINC code and a UCUM quantity, and is valid R4;
- removing a required element (the identifier, the LOINC category coding or the UCUM code) each produces an error, so the test would notice if the profile were not being applied.

What this does not show:

- **Only Observations are validated.** `Patient` and `Encounter` are plain R4 and are not validated against the MII person and case profiles (*Person*, *Fall*). Those need identifier types, contact levels and departments that the source messages do not carry, and their packages depend on other versions of the `meta` and German base profile packages than the laboratory module does.
- **No terminology validation.** The test has no terminology server, so the LOINC and UCUM codes are not checked against their code systems and the validator reports them as unknown code systems (warnings). The LOINC codes were checked against Athena when the mapping table was made.
- **Warnings remain**: the IPS value set for `Observation.code` (a preferred binding) is not loaded, and the resources have no narrative or performer.
- It is a conformance check against one published package version, not an MII certification.

**Idempotent ids.** Every resource id comes from the source data: the hospital, the medical record number, the visit number, and for observations a name-based UUID of hospital, source system, patient, time, local code and the OBX-4 sub-ID. The sub-ID keeps two results with the same code and time apart: Synthea emits some eGFR values twice in the same second, and the generator numbers them in OBX-4 as a lab system would. The loader sends `PUT` requests in transaction Bundles, so running the pipeline twice changes nothing, and a corrected result (`OBX-11 = C`) replaces the preliminary one instead of adding a second.

## Terminology

[`local-to-loinc.csv`](../src/main/resources/terminology/local-to-loinc.csv) is the mapping table a terminology team maintains, one row per local code:

| Column | Meaning |
|---|---|
| `hospital`, `source`, `local_code` | The key. A local code means something only within one hospital and one source system: `HBA1C` at Nord and `GLYCO` at Süd are the same test, and the same code at two hospitals may be two tests |
| `local_display` | The name in the hospital's catalogue |
| `loinc`, `ucum` | The standard code and unit |
| `status` | `APPROVED` (applied to data), `PENDING` (proposed, waiting for review) or `REJECTED` (reviewed and refused) |
| `version` | Counts the reviewed changes of the row |

Only approved rows are applied. `Observation.code` always keeps the local coding and adds the LOINC coding, so nothing from the source is lost. A code without an approved mapping keeps only its local coding; the OMOP ETL then sets concept 0, and the dashboard lists it under *Codes awaiting review* with its hospital, its status and the proposed LOINC code if there is one.

**Review workflow.** The table lives in the repository, so a mapping change is a pull request: someone proposes a row as `PENDING`, a second person checks the LOINC code against [Athena](https://athena.ohdsi.org) or the LOINC browser and sets it to `APPROVED`, and the version goes up. The history of every mapping, with author, reviewer and date, is the history of that file. The committed table has one pending row on purpose: Süd's `ACR-U` (urine albumin/creatinine), whose 11 results reach OMOP with concept 0 until the row is approved.

All 21 LOINC codes in the table were checked against their OHDSI Athena entries. They are the codes Synthea uses, so a generated feed maps back to exactly the codes Synthea started with; a test checks this round trip, and another checks that every mapped LOINC code has a lab rule whose units include the mapped UCUM unit.

## FHIR → OMOP CDM 5.4

The ETL reads every `Organization`, `Patient`, `Encounter` and laboratory `Observation` from the FHIR server with `_offset` paging sorted by id (HAPI 9.0 answers the `_getpages` links of a multi-page search with HTTP 500) and rebuilds these tables in DuckDB ([DDL](../src/main/resources/omop/ddl.sql)):

| OMOP table | From | Rules |
|---|---|---|
| `care_site` | `Organization` | One per hospital; `care_site_source_value` = hospital id |
| `person` | `Patient` | `gender_concept_id` 8507 male, 8532 female, else 0; `person_source_value` = FHIR id; `care_site_id` of the hospital |
| `visit_occurrence` | `Encounter` | `visit_concept_id` 9201 inpatient (`IMP`), 9203 emergency (`EMER`), 9202 outpatient (others); `care_site_id` of the hospital |
| `measurement` | `Observation` | `measurement_concept_id` from the LOINC code via `concept`, 0 without one; `measurement_source_value` = `hospital/source/local code` (`sued/LIS/GLYCO`); value, unit and reference range as sent |
| `observation_period` | `visit_occurrence`, `measurement` | first to last date per person |
| `concept` | [`concept.csv`](../src/main/resources/omop/concept.csv) | The 21 LOINC concepts in use, plus the gender, visit and type concepts |

All rows have the type concept 32817 (EHR). Integer ids are assigned in a stable order of the FHIR ids. Source concepts and `unit_concept_id` stay 0: the local codes have no OMOP concepts, and the UCUM unit concepts are not bundled.

**Rebuild, not increments.** Every run rebuilds the OMOP tables from what is on the FHIR server, in one transaction. That gives the guarantees an incremental ETL has to work for: running it again produces the same rows and no duplicates; a corrected observation (same id, new version) replaces its value; an observation removed from FHIR leaves OMOP; and a failed run rolls back and leaves the previous tables as they were, so a retry is safe. Tests cover each of these. At 3,000 resources the rebuild takes seconds. An incremental ETL (a processing-state table of FHIR id, `meta.versionId`, `_lastUpdated`, status and OMOP id, fed by `_lastUpdated` searches, plus handling of deletes through `_history`) pays off from millions of resources or a near-real-time requirement; it is the first change for a production load, not before.

The `concept` table is a subset of the OMOP vocabularies, enough for this data. A real deployment loads the full vocabularies from [Athena](https://athena.ohdsi.org); the ETL looks concepts up through the table, so it does not change.

## Dashboard

The pipeline application serves a single page at `/` and a small JSON API that runs SQL on the OMOP tables and the quality log:

| Endpoint | Content |
|---|---|
| `GET /api/status` | Pipeline state (waiting for FHIR, loading, transforming, done, failed), hospitals, record counts by outcome, resources loaded, OMOP counts |
| `GET /api/dashboard` | Totals, data quality and the most frequent findings, per-hospital coverage, monthly lab volume, measurements per concept, terminology with mapping status, example cohorts |
| `GET /api/measurements/{conceptId}/distribution` | Histogram and percentiles of one measurement |

## Runtime

```mermaid
sequenceDiagram
    participant P as pipeline
    participant F as HAPI FHIR
    participant D as DuckDB
    P->>F: GET /metadata (retry until HAPI is up)
    P->>P: per hospital: read messages and CSV, validate, map to FHIR
    P->>F: POST transaction Bundles (Organization, Patient, Encounter, Observation)
    P->>F: GET Organization, Patient, Encounter, Observation?category=laboratory (_offset paging)
    P->>D: rebuild OMOP tables, write quality log
    Note over P: dashboard reads DuckDB
```

The pipeline runs once when the application starts. The dashboard is served from the start and shows the state until the data is there.

## Modules

| Package | Responsibility |
|---|---|
| `ingest` | Hospital configuration; read `messages.hl7` and the POCT CSV; map v2 messages and CSV rows to FHIR resources |
| `quality` | Validation outcomes and findings, lab rules, the quality log in DuckDB |
| `terminology` | Hospital + source + local code → LOINC and UCUM, with status and version |
| `fhir` | Write resources to the FHIR server and read them back |
| `omop` | DDL, vocabulary subset, FHIR → OMOP ETL |
| `dashboard` | SQL queries and the JSON API; the page is in `src/main/resources/static` |
| `synthea` | `FeedGenerator`: Synthea CSV → v2 messages and POCT CSV of both hospitals (run once; its output is committed) |

## Decisions

| Decision | Why |
|---|---|
| Java 17, Spring Boot 4, HAPI v2 and HAPI FHIR | HAPI is the reference implementation for both HL7 standards in Java |
| FHIR server between v2 and OMOP | The research side reads FHIR only, like the MII core data set; the v2 details stay in one place |
| DuckDB for OMOP | An embedded, file-based analytics database; the OMOP file can be opened with the DuckDB CLI or Python without a database server |
| Validation inside the mapping, reported as findings | The checks need the parsed message the mapper already has; findings instead of exceptions let one bad record fail alone |
| Reject the whole message on a technical error | Matches v2 acknowledgement semantics (`AR`/`AE`); no half-loaded orders |
| Mapping table in the repository, approval by pull request | Four-eyes review, history and rollback without building a user and role system |
| Hospitals as data folders with a properties file | A new hospital needs no code change |
| Full OMOP rebuild instead of an incremental ETL | Idempotent, retry-safe and simple at this size; see *FHIR → OMOP* |
| Generated feed committed to the repository | The build and CI need neither Synthea nor its 200 MB jar; `FeedGenerator` documents how the files were made |
| Plain HTML, CSS and JavaScript for the dashboard | A few charts and tables do not need a front-end build |

## Production deployment

The Docker Compose setup is a development environment: HAPI FHIR without authentication, plain HTTP, the dashboard open to anyone who reaches port 8090. Before it touches real patient data, a deployment needs:

| Area | What |
|---|---|
| Authentication | An identity provider (for example Keycloak) issuing OAuth 2.0 / OpenID Connect tokens; HAPI FHIR and the dashboard API accept only valid tokens (a HAPI interceptor, a Spring Security resource server) |
| Authorisation | Roles: the pipeline's service account writes FHIR; analysts read OMOP and the dashboard; terminologists approve mappings (pull request permissions); administrators run the stack. SMART on FHIR scopes for FHIR access |
| TLS | HTTPS everywhere, terminated at a reverse proxy with certificates from the hospital PKI; MLLP over TLS for live v2 feeds |
| Audit | FHIR `AuditEvent`s for every read and write; pipeline runs, rejected records and mapping changes are already traceable (quality log, git history) |
| Secrets | Credentials from environment variables or a secret store, never in the repository; the pipeline already takes all settings from environment variables |
| Environments | Separate development, test and production stacks with their own FHIR servers and databases; synthetic data only outside production |
| Persistence | HAPI on PostgreSQL instead of its embedded H2; backups of FHIR and the OMOP database |
| Pseudonymisation | Research data leaves the clinical side only pseudonymised, through a trusted third party (in the MII, the DIZ with a pseudonymisation service such as gPAS). OMOP would then hold pseudonyms in `person_source_value`, and birth dates coarsened as the data use agreement requires |

## Upgrade: before and after

Measured on the same Synthea population (seed 42), before and after hospitals, validation and terminology status were added.

| | Before | After |
|---|---|---|
| Hospitals | 1 | 2, with their own codes, record numbers, time handling and units |
| Records checked | none recorded (an unreadable message was skipped with a log line) | 1,329, each with an outcome stored in DuckDB |
| eGFR results in `mL/min` | 34 messages loaded, values stored under the per-1.73 m² UCUM code | 34 messages rejected with the reason |
| Implausible values | not detected | 72 records flagged, values kept |
| v2 times without offset | read as UTC | read in the hospital's time zone, with daylight saving time |
| Mapping status | none (every row applied) | approved, pending, rejected, with version; 41 of 42 local codes approved |
| Unmapped codes | listed by code only | listed with hospital, source, status and proposed LOINC |
| OMOP measurements | 3,146 | 2,759 (the rejected messages are not loaded) |
| Repeated run | no duplicates (rebuild) | no duplicates, plus tests for correction, removal and failed-run rollback |
| Test methods | 40 | 71 |

## Scope

Not built, on purpose:

- **Validation of `Patient` and `Encounter` against the MII person and case profiles**, and of codes against a terminology server. Lab Observations are validated against `ObservationLab` (see *MII profile conformance*); the rest of the resources are plain R4.
- **Live interfaces** (MLLP listener, message acknowledgements). The pipeline reads files; the validation outcome maps directly to an `ACK` with `AA`, `AE` or `AR`.
- **An incremental OMOP ETL** (see *FHIR → OMOP*).
- **A user interface for approving mappings.** Approval is a reviewed change of the mapping table.
- **Other data**: conditions, medications, procedures, vital signs. The flow is the same; mapping tables and OMOP domains would grow.
- **Unit conversion.** Values stay in the unit they were sent in; a unit that is not a spelling of the mapped UCUM unit is rejected rather than converted.
- **The full OMOP vocabularies.** A subset of 27 concepts is bundled.
- **Pseudonymisation and record linkage** (see *Production deployment*).
