package com.williamcallahan.javachat.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.williamcallahan.javachat.adapters.in.web.ApiRequestLoggingFilter;
import com.williamcallahan.javachat.support.logging.ExpectedLogEvents;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import io.opentelemetry.api.OpenTelemetry;
import jakarta.servlet.http.HttpServletResponse;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.LazyInitializationBeanFactoryPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.micrometer.observation.autoconfigure.ObservationAutoConfiguration;
import org.springframework.boot.micrometer.tracing.autoconfigure.MicrometerTracingAutoConfiguration;
import org.springframework.boot.micrometer.tracing.opentelemetry.autoconfigure.OpenTelemetryEventPublisherBeansApplicationListener;
import org.springframework.boot.micrometer.tracing.opentelemetry.autoconfigure.OpenTelemetryTracingAutoConfiguration;
import org.springframework.boot.micrometer.tracing.opentelemetry.autoconfigure.otlp.OtlpTracingAutoConfiguration;
import org.springframework.boot.micrometer.tracing.opentelemetry.autoconfigure.otlp.OtlpTracingConnectionDetails;
import org.springframework.boot.opentelemetry.autoconfigure.OpenTelemetrySdkAutoConfiguration;
import org.springframework.boot.opentelemetry.autoconfigure.logging.OpenTelemetryLoggingAutoConfiguration;
import org.springframework.boot.opentelemetry.autoconfigure.logging.otlp.OtlpLoggingAutoConfiguration;
import org.springframework.boot.opentelemetry.autoconfigure.logging.otlp.OtlpLoggingConnectionDetails;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.webmvc.autoconfigure.WebMvcObservationAutoConfiguration;
import org.springframework.core.annotation.OrderUtils;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.filter.ServerHttpObservationFilter;

/** Verifies OpenTelemetry auto-configuration, disabled-by-default OTLP export, and W3C trace propagation. */
class ObservabilityTracingTest {
    private static final String INBOUND_TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String INBOUND_PARENT_SPAN_ID = "00f067aa0ba902b7";
    private static final String INBOUND_TRACEPARENT = "00-" + INBOUND_TRACE_ID + "-" + INBOUND_PARENT_SPAN_ID + "-01";

    private final WebApplicationContextRunner contextRunner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    ObservationAutoConfiguration.class,
                    MicrometerTracingAutoConfiguration.class,
                    OpenTelemetrySdkAutoConfiguration.class,
                    OpenTelemetryTracingAutoConfiguration.class,
                    OtlpTracingAutoConfiguration.class,
                    OpenTelemetryLoggingAutoConfiguration.class,
                    OtlpLoggingAutoConfiguration.class,
                    WebMvcObservationAutoConfiguration.class))
            .withPropertyValues("spring.application.name=java-chat", "management.logging.export.otlp.enabled=false");

    @Test
    void configuresTracingWithoutActivatingOtlpExportersByDefault() {
        contextRunner.run(applicationContext -> {
            assertNull(applicationContext.getStartupFailure());
            assertNotNull(applicationContext.getBean(OpenTelemetry.class));
            assertNotNull(applicationContext.getBean(Tracer.class));
            assertNotNull(applicationContext.getBean(Propagator.class));
            assertNotNull(applicationContext.getBean(ObservationRegistry.class));
            assertTrue(applicationContext
                    .getBeansOfType(OtlpTracingConnectionDetails.class)
                    .isEmpty());
            assertTrue(applicationContext
                    .getBeansOfType(OtlpLoggingConnectionDetails.class)
                    .isEmpty());

            FilterRegistrationBean<?> observationFilterRegistration =
                    applicationContext.getBean("webMvcObservationFilter", FilterRegistrationBean.class);
            Integer requestLoggingOrder = OrderUtils.getOrder(ApiRequestLoggingFilter.class);
            assertNotNull(requestLoggingOrder);
            assertTrue(observationFilterRegistration.getOrder() < requestLoggingOrder);
        });
    }

    @Test
    void propagatesInboundW3cTraceparentIntoApiCompletionLogAndOutboundHeaders() {
        OpenTelemetryEventPublisherBeansApplicationListener.addWrapper();
        contextRunner
                .withInitializer(context -> {
                    context.addBeanFactoryPostProcessor(new LazyInitializationBeanFactoryPostProcessor());
                    context.addApplicationListener(new OpenTelemetryEventPublisherBeansApplicationListener());
                })
                .withPropertyValues("management.tracing.sampling.probability=1.0")
                .run(applicationContext -> {
                    assertNull(applicationContext.getStartupFailure());
                    FilterRegistrationBean<?> observationFilterRegistration =
                            applicationContext.getBean("webMvcObservationFilter", FilterRegistrationBean.class);
                    ServerHttpObservationFilter observationFilter = assertInstanceOf(
                            ServerHttpObservationFilter.class, observationFilterRegistration.getFilter());
                    ApiRequestLoggingFilter requestLoggingFilter = new ApiRequestLoggingFilter();
                    Propagator propagator = applicationContext.getBean(Propagator.class);
                    Tracer tracer = applicationContext.getBean(Tracer.class);

                    MockHttpServletRequest apiRequest = new MockHttpServletRequest("GET", "/api/chat/citations");
                    apiRequest.addHeader("traceparent", INBOUND_TRACEPARENT);
                    MockHttpServletResponse apiResponse = new MockHttpServletResponse();
                    Map<String, String> outboundHeaders = new HashMap<>();

                    try (ExpectedLogEvents capturedLogs = ExpectedLogEvents.capture(
                            (Logger) LoggerFactory.getLogger(ApiRequestLoggingFilter.class))) {
                        observationFilter.doFilter(
                                apiRequest,
                                apiResponse,
                                (servletRequest, servletResponse) -> requestLoggingFilter.doFilter(
                                        servletRequest, servletResponse, (innerRequest, innerResponse) -> {
                                            Span currentSpan = tracer.currentSpan();
                                            assertNotNull(currentSpan);
                                            propagator.inject(currentSpan.context(), outboundHeaders, Map::put);
                                            ((HttpServletResponse) innerResponse).setStatus(200);
                                        }));

                        assertEquals(1, capturedLogs.events().size());
                        ILoggingEvent completion = capturedLogs.events().getFirst();
                        assertEquals(
                                INBOUND_TRACE_ID, completion.getMDCPropertyMap().get("traceId"));
                        String loggedSpanId = completion.getMDCPropertyMap().get("spanId");
                        assertNotNull(loggedSpanId);
                        assertFalse(loggedSpanId.isBlank());
                        assertEquals(16, loggedSpanId.length());
                    }

                    String injectedTraceparent = outboundHeaders.get("traceparent");
                    assertNotNull(injectedTraceparent);
                    assertTrue(injectedTraceparent.startsWith("00-" + INBOUND_TRACE_ID + "-"));
                });
    }

    @Test
    void enablesOnlyOtlpTracingExportWhenCommonEndpointIsConfigured() {
        contextRunner
                .withPropertyValues("management.opentelemetry.otlp.endpoint=http://127.0.0.1:4318")
                .run(applicationContext -> {
                    assertNull(applicationContext.getStartupFailure());
                    assertFalse(applicationContext
                            .getBeansOfType(OtlpTracingConnectionDetails.class)
                            .isEmpty());
                    assertTrue(applicationContext.containsBean("otlpHttpSpanExporter"));
                    assertFalse(applicationContext.containsBean("otlpHttpLogRecordExporter"));
                    assertFalse(applicationContext.containsBean("otlpGrpcLogRecordExporter"));
                });
    }
}
