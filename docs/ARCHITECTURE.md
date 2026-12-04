# Architecture

Hospitals exchange clinical data as HL7 v2 messages, research platforms such as the Medizininformatik-Initiative (MII) consume FHIR, and analysts work on the OMOP Common Data Model. This pipeline connects the three on synthetic data:

1. **Ingest** HL7 v2 messages (ADT and ORU) from the hospital information and laboratory systems, and a CSV export from a point-of-care testing (POCT) system.
2. **Map** them to FHIR R4: `Patient`, `Encounter` and laboratory `Observation`s. A terminology step translates the local lab codes to LOINC and the local units to UCUM.
3. **Load** the resources into a HAPI FHIR server.
4. **Transform** the FHIR data into OMOP CDM 5.4 tables in DuckDB.
5. **Show** the result on a dashboard: data volume, lab trends, value distributions and terminology coverage.

## Data flow

```mermaid
flowchart LR
    subgraph Sources["Source systems (synthetic, from Synthea)"]
        ADT["HIS<br/>HL7 v2 ADT A01/A03/A04"]
        ORU["LIS<br/>HL7 v2 ORU^R01"]
        CSV["POCT<br/>CSV export"]
    end
    subgraph Pipeline["pipeline (Spring Boot)"]
        Map["v2 / CSV → FHIR<br/>HAPI v2 parser"]
        Term["Terminology<br/>local code → LOINC<br/>local unit → UCUM"]
        ETL["FHIR → OMOP ETL"]
        Dash["Dashboard<br/>/api/* + static page"]
    end
    FHIR[("HAPI FHIR R4")]
    OMOP[("DuckDB<br/>OMOP CDM 5.4")]

    ADT --> Map
    ORU --> Map
    CSV --> Map
    Map <--> Term
    Map -- "transaction Bundles (PUT)" --> FHIR
    FHIR -- "search + paging" --> ETL
    ETL --> OMOP
    OMOP --> Dash
```

The FHIR server sits in the middle on purpose. The OMOP ETL reads only from FHIR, not from the v2 messages, so it works against any R4 server with the same resources, as an MII data integration centre (DIZ) would run it against its FHIR store.

## Source data

[Synthea](https://github.com/synthetichealth/synthea) generates the patients (v4.0.0, seed 42, 60 living patients, CSV export). Synthea does not write HL7 v2, so `FeedGenerator` turns its CSV into what the source systems of a hospital would send:

| Source | File | Content |
|---|---|---|
| HIS (admission) | `data/hl7v2/messages.hl7` | `ADT^A01` (inpatient admission) or `ADT^A04` (outpatient registration) at the start of each encounter with lab results, `ADT^A03` (discharge) at its end |
| LIS (laboratory) | `data/hl7v2/messages.hl7` | `ORU^R01` per encounter: basic metabolic panel, eGFR, lipid panel, HbA1c, urine albumin/creatinine ratio |
| POCT (ward devices) | `data/poct/urine-strip.csv` | Urine test strip results, semicolon-separated with decimal commas, as German spreadsheet exports are |

All messages are v2.5.1, in one file in time order, one segment per line. The systems use their own local codes with German names (`NA-B` *Natrium (Vollblut)*, `U-PH` *Urin pH (Streifen)*), not LOINC, as most hospital catalogues do. Only lab results from 2022 onward are included.

## HL7 v2 → FHIR

The segment mappings follow the [HL7 Version 2 to FHIR implementation guide](https://build.fhir.org/ig/HL7/v2-to-fhir/):

| v2 | FHIR | Notes |
|---|---|---|
| PID-3 | `Patient.id`, `Patient.identifier` | The medical record number; becomes the resource id, so a patient maps to the same resource on every message |
| PID-5 | `Patient.name` | |
| PID-7 | `Patient.birthDate` | |
| PID-8 | `Patient.gender` | `M` male, `F` female, `O`/`A` other, `U`/`N` unknown |
| PID-11 | `Patient.address` | |
| PV1-2 | `Encounter.class` | `I` → `IMP`, `E` → `EMER`, `O` → `AMB` (v3 ActCode) |
| PV1-19 | `Encounter.id`, `Encounter.identifier` | The visit number |
| PV1-44 / PV1-45 | `Encounter.period` | Admission and discharge time |
| MSH-9 trigger | `Encounter.status` | A01/A04 → `in-progress`, A03 → `finished` |
| OBX-3 | `Observation.code` | Local code, plus the LOINC coding from the terminology step |
| OBX-5 / OBX-6 | `Observation.valueQuantity` | Numeric value; unit as sent, with the UCUM code from the terminology step |
| OBX-7 | `Observation.referenceRange` | `low-high` |
| OBX-11 | `Observation.status` | `F` final, `C` corrected, `P` preliminary, otherwise `unknown` |
| OBX-14, else OBR-7 | `Observation.effectiveDateTime` | |

Every `Observation` gets the category `laboratory` and references its `Patient` and `Encounter`. POCT rows map to the same `Observation` shape.

**Which message owns what.** ADT messages own `Patient` and `Encounter`; ORU messages and POCT rows only add `Observation`s. The PID and PV1 segments of an ORU are used for the references, not to update the patient. A v2 ADT carries a full snapshot of the patient and the visit, so the latest message wins: the `A03` replaces the `A01` and finishes the encounter.

**Idempotent ids.** Every resource id comes from the source data: the medical record number, the visit number, and for observations a name-based UUID of source system, patient, time, local code and the OBX-4 sub-ID. The sub-ID keeps two results with the same code and time apart: Synthea emits some eGFR values twice in the same second, and the generator numbers them in OBX-4 as a lab system would. The loader sends `PUT` requests in transaction Bundles, so running the pipeline twice changes nothing, and a corrected result (`OBX-11 = C`) replaces the preliminary one instead of adding a second.

## Terminology

[`local-to-loinc.csv`](../src/main/resources/terminology/local-to-loinc.csv) is the mapping table a terminology team would maintain: source system, local code, local name, LOINC code, UCUM unit. `Observation.code` keeps the local coding and adds the LOINC coding, so nothing from the source is lost. A code without a mapping keeps only its local coding; the OMOP ETL then sets concept 0 and the dashboard lists it as unmapped.

All 21 LOINC codes were checked against their OHDSI Athena entries. They are the codes Synthea uses, so a generated feed maps back to exactly the codes Synthea started with; a test checks this round trip.

## FHIR → OMOP CDM 5.4

The ETL reads every `Patient`, `Encounter` and laboratory `Observation` from the FHIR server with paged searches and rebuilds these tables in DuckDB ([DDL](../src/main/resources/omop/ddl.sql)):

| OMOP table | From | Rules |
|---|---|---|
| `person` | `Patient` | `gender_concept_id` 8507 male, 8532 female, else 0; `person_source_value` = FHIR id |
| `visit_occurrence` | `Encounter` | `visit_concept_id` 9201 inpatient (`IMP`), 9203 emergency (`EMER`), 9202 outpatient (others) |
| `measurement` | `Observation` | `measurement_concept_id` from the LOINC code via `concept`; `measurement_source_value` = local code; value, unit and reference range as sent |
| `observation_period` | `visit_occurrence` | first to last visit per person |
| `concept` | [`concept.csv`](../src/main/resources/omop/concept.csv) | The 21 LOINC concepts in use, plus the gender, visit and type concepts |

All rows have the type concept 32817 (EHR). Integer ids are assigned in a stable order of the FHIR ids. Source concepts and `unit_concept_id` stay 0: the local codes have no OMOP concepts, and the UCUM unit concepts are not bundled.

The `concept` table is a subset of the OMOP vocabularies, enough for this data. A real deployment loads the full vocabularies from [Athena](https://athena.ohdsi.org); the ETL looks concepts up through the table, so it does not change.

## Dashboard

The pipeline application serves a single page at `/` and a small JSON API that runs SQL on the OMOP tables:

| Endpoint | Content |
|---|---|
| `GET /api/status` | Pipeline state (waiting for FHIR, loading, transforming, done, failed) and counts |
| `GET /api/dashboard` | Totals, monthly lab volume, measurements per concept, terminology coverage |
| `GET /api/measurements/{conceptId}/distribution` | Histogram and percentiles of one measurement |

## Runtime

```mermaid
sequenceDiagram
    participant P as pipeline
    participant F as HAPI FHIR
    participant D as DuckDB
    P->>F: GET /metadata (retry until HAPI is up)
    P->>P: parse messages.hl7 and urine-strip.csv, map to FHIR
    P->>F: POST transaction Bundles (Patient, Encounter, Observation)
    P->>F: GET Patient, Encounter, Observation?category=laboratory (paged)
    P->>D: rebuild OMOP tables
    Note over P: dashboard reads DuckDB
```

The pipeline runs once when the application starts. The dashboard is served from the start and shows the state until the data is there.

## Modules

| Package | Responsibility |
|---|---|
| `ingest` | Read `messages.hl7` and the POCT CSV; map v2 messages and CSV rows to FHIR resources |
| `terminology` | Local code → LOINC and UCUM |
| `fhir` | Write resources to the FHIR server and read them back |
| `omop` | DDL, vocabulary subset, FHIR → OMOP ETL |
| `dashboard` | SQL queries and the JSON API; the page is in `src/main/resources/static` |
| `synthea` | `FeedGenerator`: Synthea CSV → v2 messages and POCT CSV (run once; its output is committed) |

## Decisions

| Decision | Why |
|---|---|
| Java 17, Spring Boot 4, HAPI v2 and HAPI FHIR | HAPI is the reference implementation for both HL7 standards in Java |
| FHIR server between v2 and OMOP | The research side reads FHIR only, like the MII core data set; the v2 details stay in one place |
| DuckDB for OMOP | An embedded, file-based analytics database; the OMOP file can be opened with the DuckDB CLI or Python without a database server |
| Generated feed committed to the repository | The build and CI need neither Synthea nor its 200 MB jar; `FeedGenerator` documents how the files were made |
| Local codes in the feed, LOINC added by the pipeline | Hospital catalogues use local codes; mapping them is the step that makes the data usable for research |
| Plain HTML, CSS and JavaScript for the dashboard | Four charts do not need a front-end build |

## Scope

Not built, on purpose:

- **Validation against the MII core data set profiles** (for example *KDS Laborbefund*). The resources follow the shape of the laboratory module (category `laboratory`, LOINC, UCUM quantities) but are not validated against it.
- **Live interfaces** (MLLP listener, message acknowledgements). The pipeline reads files.
- **Other data**: conditions, medications, vital signs, deaths. The flow is the same; the mapping tables would grow.
- **Unit conversion.** Values stay in the unit they were sent in.
- **Pseudonymisation.** The data is synthetic. A real DIZ pseudonymises before data leaves the clinical side.
