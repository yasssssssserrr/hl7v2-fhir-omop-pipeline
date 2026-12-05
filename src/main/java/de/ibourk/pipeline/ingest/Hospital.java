package de.ibourk.pipeline.ingest;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.Properties;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.hl7.fhir.r4.model.Organization;

/**
 * One hospital that sends data, configured by {@code hospital.properties} in its folder under the data directory.
 * Adding a hospital means adding a folder; nothing about a hospital is in the code.
 *
 * @param id               short lower-case id, prefixed to its patient and visit ids (they are only unique per hospital)
 * @param facility         the MSH-4 sending facility its messages must carry
 * @param timeZone         the zone of times it sends without a UTC offset, and of its POCT export
 * @param patientIdPattern the form of its medical record numbers
 */
public record Hospital(String id, String name, String facility, ZoneId timeZone, Pattern patientIdPattern) {

    public static final String CONFIG_FILE = "hospital.properties";
    private static final Pattern ID = Pattern.compile("[a-z0-9]{1,20}");

    public Hospital {
        if (!ID.matcher(id).matches()) {
            throw new IllegalArgumentException("Hospital id must be 1-20 lower-case letters or digits: " + id);
        }
    }

    /** Reads {@code hospital.properties} of a hospital folder; the folder name is the hospital id. */
    public static Hospital load(Path folder) throws IOException {
        Properties p = new Properties();
        try (Reader in = Files.newBufferedReader(folder.resolve(CONFIG_FILE), StandardCharsets.UTF_8)) {
            p.load(in);
        }
        String id = folder.getFileName().toString();
        try {
            return new Hospital(id, required(p, "name", id), required(p, "facility", id),
                    ZoneId.of(required(p, "time-zone", id)), Pattern.compile(required(p, "patient-id-pattern", id)));
        } catch (DateTimeException | PatternSyntaxException e) {
            throw new IllegalArgumentException("Bad " + CONFIG_FILE + " for hospital " + id + ": " + e.getMessage(), e);
        }
    }

    /** The FHIR id of a patient or visit number of this hospital. */
    public String scoped(String localId) {
        return id + "-" + localId;
    }

    public String identifierSystem(String kind) {
        return identifierSystem(id, kind);
    }

    /** The identifier system of one kind of identifier of the hospital with this id. */
    public static String identifierSystem(String hospitalId, String kind) {
        return "http://hospital.example.org/fhir/sid/" + hospitalId + "/" + kind;
    }

    /** The FHIR Organization its patients and encounters point to; the OMOP ETL makes it a care_site. */
    public Organization organization() {
        Organization organization = new Organization().setName(name);
        organization.setId(id);
        organization.addIdentifier().setSystem("http://hospital.example.org/fhir/sid/facility").setValue(facility);
        return organization;
    }

    private static String required(Properties p, String key, String id) {
        String value = p.getProperty(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(CONFIG_FILE + " of hospital " + id + " has no " + key);
        }
        return value.strip();
    }
}
