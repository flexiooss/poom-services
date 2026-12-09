package org.codingmatters.poom.services.report.api.service.handlers;

import org.codingmatters.poom.services.domain.exceptions.RepositoryException;
import org.codingmatters.poom.services.report.api.types.Report;
import org.codingmatters.poom.services.report.api.types.ReportQuery;
import org.codingmatters.poom.services.domain.entities.PagedEntityList;
import org.codingmatters.rest.api.Processor;
import org.codingmatters.rest.api.types.File;
import org.codingmatters.rest.api.types.optional.OptionalFile;
import org.codingmatters.rest.undertow.support.UndertowResource;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.undertow.util.HttpString;
import org.junit.Ignore;
import org.junit.Rule;
import org.junit.Test;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.Matchers.*;
import static org.junit.Assert.assertThat;

public class ReportCreationCallbackTest extends AbstractReportCreationTest {

    private ReportStore store = new ReportStore(){
        @Override
        public PagedEntityList<Report> all(long startIndex, long endIndex) throws RepositoryException {
            return null;
        }

        @Override
        public PagedEntityList<Report> search(ReportQuery query, long startIndex, long endIndex) throws RepositoryException {
            return null;
        }

        @Override
        public Report store(Report report, OptionalFile dump) throws ReportStoreException {
            return report.withId("12").withReportedAt(LocalDateTime.parse("2012-12-12T12:12:12Z", Processor.Formatters.DATETIMEONLY.formatter));
        }

        @Override
        public Optional<Report> report(String id) throws ReportStoreException {
            return Optional.empty();
        }

        @Override
        public Optional<File> dump(String id) throws ReportStoreException {
            return Optional.empty();
        }
    };

    private final AtomicReference<String> lastMethod = new AtomicReference<>();
    private final AtomicReference<String> lastContentType = new AtomicReference<>();
    private final AtomicReference<String> lastAuthorization = new AtomicReference<>();
    private final AtomicReference<String> lastQueryString = new AtomicReference<>();
    private final AtomicReference<Map<String, Object>> lastBody = new AtomicReference<>();
    private final AtomicInteger responseStatus = new AtomicInteger(204);

    @Rule
    public UndertowResource callbackService = new UndertowResource(exchange -> {
        this.lastMethod.set(exchange.getRequestMethod().toString());
        this.lastContentType.set(exchange.getRequestHeaders().getFirst(HttpString.tryFromString("Content-Type")));
        this.lastAuthorization.set(exchange.getRequestHeaders().getFirst(HttpString.tryFromString("Authorization")));
        this.lastQueryString.set(exchange.getQueryString());
        exchange.getRequestReceiver().receiveFullString((ex, body) -> {
            try {
                this.lastBody.set(new ObjectMapper().readValue(body, Map.class));
            } catch (Exception e) {
                throw new RuntimeException("callback body is not json : " + body, e);
            }
            ex.setStatusCode(this.responseStatus.get());
            ex.endExchange();
        });
    });

    @Test
    public void givenNoCallbackUrl__whenReportCreated__thenCallbackIsNotCalled() throws Exception {
        ExecutorService callbackPool = Executors.newFixedThreadPool(1);
        new ReportCreation(
                this.store,
                Optional.empty(),
                callbackPool
        ).apply(this.requestWithHeadersSet().build())
                .opt().status201().orElseThrow(() -> new AssertionError("entity should be created"));

        callbackPool.shutdown();
        callbackPool.awaitTermination(1, TimeUnit.MINUTES);

        assertThat(this.lastMethod.get(), is(nullValue()));
    }

    @Test
    public void givenCallbackUrl__whenReportCreated__thenCallbackIsPostedWithReportPropertiesAsJson() throws Exception {
        ExecutorService callbackPool = Executors.newFixedThreadPool(1);
        new ReportCreation(
                this.store,
                Optional.of(this.callbackService.baseUrl()),
                callbackPool
        ).apply(this.requestWithHeadersSet()
                .xExitStatus("12")
                .build())
                .opt().status201().orElseThrow(() -> new AssertionError("entity should be created"));


        callbackPool.shutdown();
        callbackPool.awaitTermination(1, TimeUnit.MINUTES);

        assertThat(this.lastMethod.get(), is("POST"));
        assertThat(this.lastContentType.get(), startsWith("application/json"));
        assertThat(this.lastQueryString.get(), is(emptyOrNullString()));

        Map<String, Object> body = this.lastBody.get();
        assertThat(body.get("name"), is(SERVICE_NAME));
        assertThat(body.get("version"), is(SERVICE_VERSION));
        assertThat(body.get("main-class"), is(MAIN_CLASS));
        assertThat(body.get("container-id"), is(CONTAINER_ID));
        assertThat(body.get("start"), is(START.format(Processor.Formatters.DATETIMEONLY.formatter)));
        assertThat(body.get("end"), is(END.format(Processor.Formatters.DATETIMEONLY.formatter)));
        assertThat(body.get("exit-status"), is("12"));
        assertThat(body.get("has-dump"), is("false"));
        assertThat(body.get("reported-at"), is("2012-12-12T12:12:12Z"));
        assertThat(body.size(), is(9));
    }

    @Test
    public void givenNoCallbackBearer__whenNotified__thenNoAuthorizationHeader() throws Exception {
        new ReportCreation(this.store, Optional.of(this.callbackService.baseUrl()), Optional.empty(), null)
                .notify(this.storedReport());

        assertThat(this.lastMethod.get(), is("POST"));
        assertThat(this.lastAuthorization.get(), is(nullValue()));
    }

    @Test
    public void givenCallbackBearer__whenNotified__thenAuthorizationHeaderIsSet() throws Exception {
        new ReportCreation(this.store, Optional.of(this.callbackService.baseUrl()), Optional.of("a-bearer"), null)
                .notify(this.storedReport());

        assertThat(this.lastAuthorization.get(), is("Bearer a-bearer"));
    }

    @Test
    public void givenReportWithoutOptionalProperties__whenNotified__thenNullPropertiesAreOmitted() throws Exception {
        new ReportCreation(this.store, Optional.of(this.callbackService.baseUrl()), Optional.empty(), null)
                .notify(this.storedReport().withMainClass(null).withContainerId(null));

        assertThat(this.lastBody.get().containsKey("main-class"), is(false));
        assertThat(this.lastBody.get().containsKey("container-id"), is(false));
        assertThat(this.lastBody.get().get("name"), is(SERVICE_NAME));
    }

    @Test
    public void givenCallbackRespondsNoContent__whenNotified__thenNotificationSucceeds() throws Exception {
        this.responseStatus.set(204);
        boolean notified = new ReportCreation(this.store, Optional.of(this.callbackService.baseUrl()), Optional.empty(), null)
                .notify(this.storedReport());

        assertThat(notified, is(true));
    }

    @Test
    public void givenCallbackRespondsOk__whenNotified__thenNotificationSucceeds() throws Exception {
        this.responseStatus.set(200);
        boolean notified = new ReportCreation(this.store, Optional.of(this.callbackService.baseUrl()), Optional.empty(), null)
                .notify(this.storedReport());

        assertThat(notified, is(true));
    }

    @Test
    public void givenCallbackRespondsForbidden__whenNotified__thenNotificationFails() throws Exception {
        this.responseStatus.set(403);
        boolean notified = new ReportCreation(this.store, Optional.of(this.callbackService.baseUrl()), Optional.empty(), null)
                .notify(this.storedReport());

        assertThat(notified, is(false));
    }

    private Report storedReport() throws Exception {
        return this.store.store(Report.builder()
                .name(SERVICE_NAME)
                .version(SERVICE_VERSION)
                .mainClass(MAIN_CLASS)
                .containerId(CONTAINER_ID)
                .start(START)
                .end(END)
                .exitStatus(EXIT_STATUS)
                .hasDump(false)
                .build(), null);
    }

    @Ignore
    @Test
    public void realCallback() throws Exception {
        ExecutorService callbackPool = Executors.newFixedThreadPool(1);
        new ReportCreation(
                this.store,
                Optional.of("https://api.flexio.io/httpin/my/in/<entry-point-id>"),
                Optional.of("<bearer>"),
                callbackPool
        ).apply(this.requestWithHeadersSet()
                .xExitStatus("12")
                .build())
                .opt().status201().orElseThrow(() -> new AssertionError("entity should be created"));


        callbackPool.shutdown();
        callbackPool.awaitTermination(1, TimeUnit.MINUTES);
    }
}
