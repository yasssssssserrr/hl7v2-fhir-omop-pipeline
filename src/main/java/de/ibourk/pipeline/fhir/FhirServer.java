package de.ibourk.pipeline.fhir;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.rest.client.api.IGenericClient;
import ca.uhn.fhir.rest.gclient.ICriterion;
import java.util.ArrayList;
import java.util.List;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.Bundle.BundleType;
import org.hl7.fhir.r4.model.Bundle.HTTPVerb;
import org.hl7.fhir.r4.model.CapabilityStatement;
import org.hl7.fhir.r4.model.Resource;

/** Writes resources to a FHIR R4 server and reads them back. */
public class FhirServer {

    /** Entries per transaction Bundle: small enough for HAPI's defaults, large enough to load quickly. */
    static final int BATCH_SIZE = 500;
    private static final int PAGE_SIZE = 200;

    private final IGenericClient client;

    public FhirServer(FhirContext context, String baseUrl) {
        context.getRestfulClientFactory().setSocketTimeout(120_000);
        this.client = context.newRestfulGenericClient(baseUrl);
    }

    /** Throws if the server does not answer {@code GET /metadata}. */
    public void ping() {
        client.capabilities().ofType(CapabilityStatement.class).execute();
    }

    /**
     * Creates or replaces the resources by id ({@code PUT Type/id}) in transaction Bundles, in the order given.
     * Pass patients before the resources that reference them.
     *
     * @return the number of resources sent
     */
    public int put(List<? extends Resource> resources) {
        for (int from = 0; from < resources.size(); from += BATCH_SIZE) {
            var batch = resources.subList(from, Math.min(from + BATCH_SIZE, resources.size()));
            client.transaction().withBundle(transaction(batch)).execute();
        }
        return resources.size();
    }

    static Bundle transaction(List<? extends Resource> resources) {
        Bundle bundle = new Bundle().setType(BundleType.TRANSACTION);
        for (Resource resource : resources) {
            String url = resource.fhirType() + "/" + resource.getIdElement().getIdPart();
            bundle.addEntry()
                    .setResource(resource)
                    .getRequest().setMethod(HTTPVerb.PUT).setUrl(url);
        }
        return bundle;
    }

    /** Every resource of a type that matches the criteria, following the server's paging links. */
    public <T extends Resource> List<T> readAll(Class<T> type, ICriterion<?>... criteria) {
        // _offset paging, sorted by id so pages are stable: HAPI JPA 9.0 fails with HTTP 500 on its
        // _getpages links (cached search results) once a search has more than one page
        List<T> all = new ArrayList<>();
        while (true) {
            var query = client.search().forResource(type)
                    .sort().ascending("_id")
                    .count(PAGE_SIZE)
                    .offset(all.size())
                    .returnBundle(Bundle.class);
            for (ICriterion<?> criterion : criteria) {
                query = query.and(criterion);
            }
            List<Bundle.BundleEntryComponent> entries = query.execute().getEntry();
            for (var entry : entries) {
                all.add(type.cast(entry.getResource()));
            }
            if (entries.size() < PAGE_SIZE) {
                return all;
            }
        }
    }
}
