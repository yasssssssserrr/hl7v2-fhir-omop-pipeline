-- Subset of the OMOP CDM 5.4 (https://ohdsi.github.io/CommonDataModel/cdm54.html):
-- the tables this pipeline fills, with the official column names and types.
CREATE TABLE concept (
    concept_id       INTEGER NOT NULL PRIMARY KEY,
    concept_name     VARCHAR NOT NULL,
    domain_id        VARCHAR NOT NULL,
    vocabulary_id    VARCHAR NOT NULL,
    concept_class_id VARCHAR NOT NULL,
    standard_concept VARCHAR,
    concept_code     VARCHAR NOT NULL,
    valid_start_date DATE    NOT NULL DEFAULT DATE '1970-01-01',
    valid_end_date   DATE    NOT NULL DEFAULT DATE '2099-12-31',
    invalid_reason   VARCHAR
);

CREATE TABLE care_site (
    care_site_id                  INTEGER NOT NULL PRIMARY KEY,
    care_site_name                VARCHAR,
    place_of_service_concept_id   INTEGER,
    location_id                   INTEGER,
    care_site_source_value        VARCHAR,
    place_of_service_source_value VARCHAR
);

CREATE TABLE person (
    person_id                   INTEGER NOT NULL PRIMARY KEY,
    gender_concept_id           INTEGER NOT NULL,
    year_of_birth               INTEGER NOT NULL,
    month_of_birth              INTEGER,
    day_of_birth                INTEGER,
    birth_datetime              TIMESTAMP,
    race_concept_id             INTEGER NOT NULL,
    ethnicity_concept_id        INTEGER NOT NULL,
    location_id                 INTEGER,
    provider_id                 INTEGER,
    care_site_id                INTEGER,
    person_source_value         VARCHAR,
    gender_source_value         VARCHAR,
    gender_source_concept_id    INTEGER,
    race_source_value           VARCHAR,
    race_source_concept_id      INTEGER,
    ethnicity_source_value      VARCHAR,
    ethnicity_source_concept_id INTEGER
);

CREATE TABLE observation_period (
    observation_period_id         INTEGER NOT NULL PRIMARY KEY,
    person_id                     INTEGER NOT NULL,
    observation_period_start_date DATE    NOT NULL,
    observation_period_end_date   DATE    NOT NULL,
    period_type_concept_id        INTEGER NOT NULL
);

CREATE TABLE visit_occurrence (
    visit_occurrence_id           INTEGER NOT NULL PRIMARY KEY,
    person_id                     INTEGER NOT NULL,
    visit_concept_id              INTEGER NOT NULL,
    visit_start_date              DATE    NOT NULL,
    visit_start_datetime          TIMESTAMP,
    visit_end_date                DATE    NOT NULL,
    visit_end_datetime            TIMESTAMP,
    visit_type_concept_id         INTEGER NOT NULL,
    provider_id                   INTEGER,
    care_site_id                  INTEGER,
    visit_source_value            VARCHAR,
    visit_source_concept_id       INTEGER,
    admitted_from_concept_id      INTEGER,
    admitted_from_source_value    VARCHAR,
    discharged_to_concept_id      INTEGER,
    discharged_to_source_value    VARCHAR,
    preceding_visit_occurrence_id INTEGER
);

CREATE TABLE measurement (
    measurement_id                INTEGER NOT NULL PRIMARY KEY,
    person_id                     INTEGER NOT NULL,
    measurement_concept_id        INTEGER NOT NULL,
    measurement_date              DATE    NOT NULL,
    measurement_datetime          TIMESTAMP,
    measurement_time              VARCHAR,
    measurement_type_concept_id   INTEGER NOT NULL,
    operator_concept_id           INTEGER,
    value_as_number               DOUBLE,
    value_as_concept_id           INTEGER,
    unit_concept_id               INTEGER,
    range_low                     DOUBLE,
    range_high                    DOUBLE,
    provider_id                   INTEGER,
    visit_occurrence_id           INTEGER,
    visit_detail_id               INTEGER,
    measurement_source_value      VARCHAR,
    measurement_source_concept_id INTEGER,
    unit_source_value             VARCHAR,
    unit_source_concept_id        INTEGER,
    value_source_value            VARCHAR,
    measurement_event_id          BIGINT,
    meas_event_field_concept_id   INTEGER
);
