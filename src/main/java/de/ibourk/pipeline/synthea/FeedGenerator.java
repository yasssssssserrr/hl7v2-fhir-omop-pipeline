package de.ibourk.pipeline.synthea;

import ca.uhn.hl7v2.DefaultHapiContext;
import ca.uhn.hl7v2.HL7Exception;
import ca.uhn.hl7v2.model.AbstractMessage;
import ca.uhn.hl7v2.model.v251.message.ADT_A01;
import ca.uhn.hl7v2.model.v251.message.ADT_A03;
import ca.uhn.hl7v2.model.v251.message.ORU_R01;
import ca.uhn.hl7v2.parser.PipeParser;
import ca.uhn.hl7v2.util.Terser;
import de.ibourk.pipeline.ingest.PoctCsvMapper;
import de.ibourk.pipeline.terminology.LoincMap;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Turns a Synthea CSV export into what a hospital's source systems would send: HL7 v2.5.1 ADT and ORU messages
 * from the HIS and the laboratory, and the CSV export of the point-of-care testing system. Lab results get the
 * local codes of the terminology table instead of Synthea's LOINC codes; the pipeline maps them back.
 *
 * <pre>./mvnw -q compile exec:java -Dexec.mainClass=de.ibourk.pipeline.synthea.FeedGenerator \
 *     -Dexec.args="path/to/synthea/output/csv data"</pre>
 */
public final class FeedGenerator {

    /** Only lab results from this date on are included. */
    static final String SINCE = "2022-01-01";
    private static final DateTimeFormatter V2_TIME =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmssZ").withZone(ZoneOffset.UTC);

    /** One message before encoding; sorted by time, then admission, results, discharge. */
    private record Pending(Instant time, int order, AbstractMessage message) {}

    /** The generated files: messages one segment per line with a blank line between them, and the POCT CSV. */
    public record Feed(String messages, int messageCount, String poctCsv, int poctRows) {}

    private final PipeParser parser = new DefaultHapiContext().getPipeParser();
    private final Map<String, LoincMap.Entry> byLoinc;

    public FeedGenerator(LoincMap terminology) {
        this.byLoinc = terminology.entries().stream()
                .collect(Collectors.toMap(LoincMap.Entry::loinc, Function.identity()));
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            System.err.println("Usage: FeedGenerator <synthea csv dir> <output dir>");
            System.exit(2);
        }
        Path in = Path.of(args[0]);
        Path out = Path.of(args[1]);
        Feed feed = new FeedGenerator(LoincMap.load()).generate(read(in.resolve("patients.csv")),
                read(in.resolve("encounters.csv")), read(in.resolve("observations.csv")));
        Files.createDirectories(out.resolve("hl7v2"));
        Files.createDirectories(out.resolve("poct"));
        Files.writeString(out.resolve("hl7v2/messages.hl7"), feed.messages(), StandardCharsets.UTF_8);
        Files.writeString(out.resolve("poct/urine-strip.csv"), feed.poctCsv(), StandardCharsets.UTF_8);
        System.out.printf("Wrote %d messages and %d POCT rows to %s%n", feed.messageCount(), feed.poctRows(), out);
    }

    public Feed generate(List<Map<String, String>> patients, List<Map<String, String>> encounters,
            List<Map<String, String>> observations) throws HL7Exception {
        Map<String, Map<String, String>> patientById = index(patients);
        Map<String, Map<String, String>> encounterById = index(encounters);

        // numeric lab results in scope: laboratory results by encounter, POCT results as rows
        Map<String, List<Map<String, String>>> lis = new LinkedHashMap<>();
        List<Map<String, String>> poct = new ArrayList<>();
        for (Map<String, String> obs : observations) {
            LoincMap.Entry entry = byLoinc.get(obs.get("CODE"));
            if (entry == null || !"laboratory".equals(obs.get("CATEGORY")) || !"numeric".equals(obs.get("TYPE"))
                    || obs.get("DATE").compareTo(SINCE) < 0 || !encounterById.containsKey(obs.get("ENCOUNTER"))) {
                continue;
            }
            if (PoctCsvMapper.POCT.equals(entry.source())) {
                poct.add(obs);
            } else {
                lis.computeIfAbsent(obs.get("ENCOUNTER"), k -> new ArrayList<>()).add(obs);
            }
        }

        List<String> encountersInScope = new ArrayList<>(lis.keySet());
        poct.stream().map(o -> o.get("ENCOUNTER")).filter(e -> !lis.containsKey(e)).distinct()
                .forEach(encountersInScope::add);

        List<Pending> pending = new ArrayList<>();
        for (String encounterId : encountersInScope) {
            Map<String, String> encounter = encounterById.get(encounterId);
            Map<String, String> patient = patientById.get(encounter.get("PATIENT"));
            Instant start = Instant.parse(encounter.get("START"));
            Instant stop = encounter.get("STOP").isEmpty() ? start : Instant.parse(encounter.get("STOP"));
            boolean inpatient = "inpatient".equals(encounter.get("ENCOUNTERCLASS"));
            pending.add(new Pending(start, 0, adt(inpatient ? "A01" : "A04", patient, encounter)));
            List<Map<String, String>> results = lis.get(encounterId);
            if (results != null) {
                Instant resulted = results.stream().map(o -> Instant.parse(o.get("DATE")))
                        .max(Comparator.naturalOrder()).orElseThrow();
                pending.add(new Pending(resulted, 1, oru(patient, encounter, results)));
            }
            pending.add(new Pending(stop.isBefore(start) ? start : stop, 2, adt("A03", patient, encounter)));
        }
        pending.sort(Comparator.comparing(Pending::time).thenComparing(Pending::order));

        StringBuilder messages = new StringBuilder();
        for (int i = 0; i < pending.size(); i++) {
            Pending p = pending.get(i);
            Terser t = new Terser(p.message());
            t.set("/MSH-7", V2_TIME.format(p.time()));
            t.set("/MSH-10", "MSG%06d".formatted(i + 1));
            messages.append(parser.encode(p.message()).replace("\r", "\n")).append('\n');
        }

        poct.sort(Comparator.comparing((Map<String, String> o) -> o.get("DATE")).thenComparing(o -> o.get("CODE")));
        StringBuilder csv = new StringBuilder(PoctCsvMapper.HEADER).append('\n');
        for (Map<String, String> obs : poct) {
            LoincMap.Entry entry = byLoinc.get(obs.get("CODE"));
            csv.append(String.join(";",
                    obs.get("PATIENT"),
                    obs.get("ENCOUNTER"),
                    PoctCsvMapper.TIME.format(Instant.parse(obs.get("DATE")).atZone(PoctCsvMapper.ZONE)),
                    entry.localCode(),
                    entry.localDisplay(),
                    obs.get("VALUE").replace('.', ','),
                    obs.get("UNITS"))).append('\n');
        }
        return new Feed(messages.toString(), pending.size(), csv.toString(), poct.size());
    }

    private AbstractMessage adt(String trigger, Map<String, String> patient, Map<String, String> encounter)
            throws HL7Exception {
        boolean discharge = "A03".equals(trigger);
        AbstractMessage message = discharge ? new ADT_A03() : new ADT_A01();
        Terser t = new Terser(message);
        header(t, "HIS", "ADT", trigger, discharge ? "ADT_A03" : "ADT_A01");
        t.set("/EVN-2", V2_TIME.format(Instant.parse(encounter.get(discharge ? "STOP" : "START"))));
        pid(t, "/PID", patient);
        pv1(t, "/PV1", encounter, discharge);
        return message;
    }

    private AbstractMessage oru(Map<String, String> patient, Map<String, String> encounter,
            List<Map<String, String>> results) throws HL7Exception {
        ORU_R01 message = new ORU_R01();
        Terser t = new Terser(message);
        header(t, "LIS", "ORU", "R01", "ORU_R01");
        pid(t, "/PATIENT_RESULT/PATIENT/PID", patient);
        pv1(t, "/PATIENT_RESULT/PATIENT/VISIT/PV1", encounter, false);
        String order = "/PATIENT_RESULT/ORDER_OBSERVATION/";
        t.set(order + "OBR-1", "1");
        t.set(order + "OBR-4-1", "LAB");
        t.set(order + "OBR-4-2", "Laborauftrag");
        t.set(order + "OBR-4-3", "L");
        t.set(order + "OBR-7", V2_TIME.format(Instant.parse(results.get(0).get("DATE"))));
        // Synthea sometimes reports one code twice at the same time; OBX-4 numbers such repeats, as v2 does
        Map<String, Long> perCode = results.stream().collect(Collectors.groupingBy(o -> o.get("CODE"), Collectors.counting()));
        Map<String, Integer> seen = new HashMap<>();
        for (int i = 0; i < results.size(); i++) {
            Map<String, String> obs = results.get(i);
            LoincMap.Entry entry = byLoinc.get(obs.get("CODE"));
            String obx = order + "OBSERVATION(" + i + ")/OBX-";
            t.set(obx + "1", String.valueOf(i + 1));
            t.set(obx + "2", "NM");
            t.set(obx + "3-1", entry.localCode());
            t.set(obx + "3-2", entry.localDisplay());
            t.set(obx + "3-3", "L");
            if (perCode.get(obs.get("CODE")) > 1) {
                t.set(obx + "4", String.valueOf(seen.merge(obs.get("CODE"), 1, Integer::sum)));
            }
            t.set(obx + "5", obs.get("VALUE"));
            t.set(obx + "6-1", obs.get("UNITS"));
            t.set(obx + "11", "F");
            t.set(obx + "14", V2_TIME.format(Instant.parse(obs.get("DATE"))));
        }
        return message;
    }

    /** MSH, without time and control id, which are set once the messages are in order. */
    private static void header(Terser t, String sendingApp, String type, String trigger, String structure)
            throws HL7Exception {
        t.set("/MSH-1", "|");
        t.set("/MSH-2", "^~\\&");
        t.set("/MSH-3", sendingApp);
        t.set("/MSH-4", "KLINIKUM");
        t.set("/MSH-5", "PIPELINE");
        t.set("/MSH-6", "DIZ");
        t.set("/MSH-9-1", type);
        t.set("/MSH-9-2", trigger);
        t.set("/MSH-9-3", structure);
        t.set("/MSH-11", "P");
        t.set("/MSH-12", "2.5.1");
    }

    private static void pid(Terser t, String pid, Map<String, String> p) throws HL7Exception {
        t.set(pid + "-1", "1");
        t.set(pid + "-3-1", p.get("Id"));
        t.set(pid + "-3-4", "KLINIKUM");
        t.set(pid + "-3-5", "MR");
        t.set(pid + "-5-1", p.get("LAST"));
        t.set(pid + "-5-2", p.get("FIRST"));
        t.set(pid + "-5-3", p.get("MIDDLE"));
        t.set(pid + "-7", p.get("BIRTHDATE").replace("-", ""));
        t.set(pid + "-8", p.get("GENDER"));
        t.set(pid + "-11-1", p.get("ADDRESS"));
        t.set(pid + "-11-3", p.get("CITY"));
        t.set(pid + "-11-4", p.get("STATE"));
        t.set(pid + "-11-5", p.get("ZIP"));
        t.set(pid + "-11-6", "US");
    }

    private static void pv1(Terser t, String pv1, Map<String, String> e, boolean discharged) throws HL7Exception {
        t.set(pv1 + "-1", "1");
        t.set(pv1 + "-2", switch (e.get("ENCOUNTERCLASS")) {
            case "inpatient" -> "I";
            case "emergency" -> "E";
            default -> "O";
        });
        t.set(pv1 + "-19-1", e.get("Id"));
        t.set(pv1 + "-44-1", V2_TIME.format(Instant.parse(e.get("START"))));
        if (discharged) t.set(pv1 + "-45-1", V2_TIME.format(Instant.parse(e.get("STOP"))));
    }

    private static Map<String, Map<String, String>> index(List<Map<String, String>> rows) {
        Map<String, Map<String, String>> byId = new HashMap<>();
        rows.forEach(row -> byId.put(row.get("Id"), row));
        return byId;
    }

    /** Reads a Synthea CSV file into rows keyed by column name. */
    static List<Map<String, String>> read(Path file) throws IOException {
        return parseCsv(Files.readString(file, StandardCharsets.UTF_8));
    }

    /** RFC 4180 CSV with a header line: quoted fields may contain commas and doubled quotes, not line breaks. */
    public static List<Map<String, String>> parseCsv(String csv) {
        List<String> lines = csv.lines().filter(l -> !l.isEmpty()).toList();
        List<String> header = fields(lines.get(0));
        List<Map<String, String>> rows = new ArrayList<>();
        for (String line : lines.subList(1, lines.size())) {
            List<String> values = fields(line);
            Map<String, String> row = new HashMap<>();
            for (int i = 0; i < header.size(); i++) {
                row.put(header.get(i), i < values.size() ? values.get(i) : "");
            }
            rows.add(row);
        }
        return rows;
    }

    private static List<String> fields(String line) {
        List<String> fields = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quoted && c == '"' && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                field.append('"');
                i++;
            } else if (c == '"') {
                quoted = !quoted;
            } else if (c == ',' && !quoted) {
                fields.add(field.toString());
                field.setLength(0);
            } else {
                field.append(c);
            }
        }
        fields.add(field.toString());
        return fields;
    }
}
