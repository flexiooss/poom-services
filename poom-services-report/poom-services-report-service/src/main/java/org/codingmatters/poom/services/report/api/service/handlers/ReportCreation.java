package org.codingmatters.poom.services.report.api.service.handlers;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.codingmatters.poom.services.logging.CategorizedLogger;
import org.codingmatters.poom.services.report.api.ReportsPostRequest;
import org.codingmatters.poom.services.report.api.ReportsPostResponse;
import org.codingmatters.poom.services.report.api.optional.OptionalReportsPostResponse;
import org.codingmatters.poom.services.report.api.reportspostresponse.Status201;
import org.codingmatters.poom.services.report.api.types.Error;
import org.codingmatters.poom.services.report.api.types.Report;
import org.codingmatters.poom.services.support.date.UTC;
import org.codingmatters.rest.api.Processor;
import org.codingmatters.rest.api.client.okhttp.HttpClientWrapper;
import org.codingmatters.rest.api.client.okhttp.OkHttpClientWrapper;

import java.io.IOException;
import java.io.StringWriter;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.function.Function;

public class ReportCreation implements Function<ReportsPostRequest, ReportsPostResponse> {
    static private final CategorizedLogger log = CategorizedLogger.getLogger(ReportCreation.class);
    static private final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    private final ReportStore store;
    private final HttpClientWrapper client = OkHttpClientWrapper.build();

    private final ExecutorService callbackPool;
    private final Optional<String> callbackUrl;
    private final Optional<String> callbackBearer;
    private final JsonFactory jsonFactory = new JsonFactory();

    public ReportCreation(ReportStore store, Optional<String> callbackUrl, ExecutorService callbackPool) {
        this(store, callbackUrl, Optional.empty(), callbackPool);
    }

    public ReportCreation(ReportStore store, Optional<String> callbackUrl, Optional<String> callbackBearer, ExecutorService callbackPool) {
        this.store = store;
        this.callbackUrl = callbackUrl;
        this.callbackBearer = callbackBearer != null ? callbackBearer : Optional.empty();
        this.callbackPool = callbackPool;
    }

    @Override
    public ReportsPostResponse apply(ReportsPostRequest request) {
        Report report = Report.builder()
                .name(request.xName())
                .version(request.xVersion())
                .mainClass(request.xMainClass())
                .containerId(request.xContainerId())
                .start(request.xStart())
                .end(request.xEnd())
                .exitStatus(request.xExitStatus())
                .hasDump(request.opt().payload().content().isPresent() && request.payload().content().length() > 0)
                .reportedAt(UTC.now())
                .build();

        OptionalReportsPostResponse invalid = this.validate(request);
        if(invalid.isPresent()) {
            return invalid.get();
        }

        try {
            Report result = this.store.store(report, request.opt().payload());
            log.info("report stored {} dump, storing {}", report.hasDump() ? "with" : "without", report);
            if(this.callbackPool != null) {
                this.callbackPool.submit(() -> this.notify(result));
            }
            return ReportsPostResponse.builder().status201(Status201.builder()
                    .payload(result)
                    .build()).build();
        } catch (ReportStore.ReportStoreException e) {
            return ReportsPostResponse.builder()
                    .status500(status -> status.payload(error -> error
                            .code(Error.Code.UNEXPECTED_ERROR)
                            .token(log.tokenized().error("error while storing request " + request, e))
                            .description("unexpected error, see logs.")
                    ))
                    .build();
        }


    }

    /**
     * @return true when the callback url has been notified with a 2xx status
     */
    boolean notify(Report report) {
        if(! this.callbackUrl.isPresent()) {
            log.debug("not notifying report as no callback url defined");
            return false;
        }
        String url = this.callbackUrl.get();
        try {
            Request.Builder request = new Request.Builder()
                    .url(url)
                    .post(RequestBody.create(this.callbackBody(report), JSON));
            this.callbackBearer.ifPresent(bearer -> request.header("Authorization", "Bearer " + bearer));

            try(Response response = this.client.execute(request.build())) {
                if(response.isSuccessful()) {
                    log.info("notified report to {}", url);
                    return true;
                }
                log.error("error notifying report to {}, response status was {}", url, response.code());
                return false;
            }
        } catch (IOException e) {
            log.error("error while notifying report to " + url, e);
            return false;
        }
    }

    /**
     * Null values are omitted : the callback receives only the properties actually reported.
     */
    private String callbackBody(Report report) throws IOException {
        StringWriter body = new StringWriter();
        try(JsonGenerator generator = this.jsonFactory.createGenerator(body)) {
            generator.writeStartObject();
            this.writeIfNotNull(generator, "name", report.name());
            this.writeIfNotNull(generator, "version", report.version());
            this.writeIfNotNull(generator, "main-class", report.mainClass());
            this.writeIfNotNull(generator, "container-id", report.containerId());
            this.writeIfNotNull(generator, "start", this.formatted(report.start()));
            this.writeIfNotNull(generator, "end", this.formatted(report.end()));
            this.writeIfNotNull(generator, "exit-status", report.exitStatus());
            this.writeIfNotNull(generator, "has-dump", report.hasDump() != null ? report.hasDump().toString() : null);
            this.writeIfNotNull(generator, "reported-at", this.formatted(report.reportedAt()));
            generator.writeEndObject();
        }
        return body.toString();
    }

    private void writeIfNotNull(JsonGenerator generator, String name, String value) throws IOException {
        if(value != null) {
            generator.writeStringField(name, value);
        }
    }

    private String formatted(LocalDateTime date) {
        return date != null ? date.format(Processor.Formatters.DATETIMEONLY.formatter) : null;
    }

    private OptionalReportsPostResponse validate(ReportsPostRequest request) {
        return this
                .mandatoryHeader(request, "x-start", request.opt().xStart())
                .orElse(this.mandatoryHeader(request, "x-end", request.opt().xEnd())
                .orElse(this.mandatoryHeader(request, "x-version", request.opt().xVersion())
                .orElse(this.mandatoryHeader(request, "x-name", request.opt().xName())
                .orElse(this.mandatoryHeader(request, "x-exit-status", request.opt().xExitStatus())
                .orElse(OptionalReportsPostResponse.of(null))))));
    }

    private Optional<OptionalReportsPostResponse> mandatoryHeader(ReportsPostRequest request, String name, Optional value) {
        if(! value.isPresent()) {
            return Optional.of(this.invalid(name + " header must be setted", log.tokenized().info("invalid request, {} must be setted, was {}", name, request)));
        }
        return Optional.ofNullable(null);
    }

    private OptionalReportsPostResponse invalid(String description, String token) {
        return OptionalReportsPostResponse.of(ReportsPostResponse.builder()
                .status400(status -> status.payload(error -> error.code(Error.Code.ILLEGAL_REQUEST).description(description).token(token)))
                .build());
    }
}
