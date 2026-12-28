package org.jahia.community.clamav.filters;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.jahia.community.clamav.ClamavConstants;
import org.jahia.community.clamav.filters.UploadSecurityEvents.Refusal;
import org.jahia.community.clamav.scan.Result;
import org.jahia.community.clamav.scan.Status;
import org.jahia.community.clamav.service.ClamavService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.osgi.service.event.Event;
import org.osgi.service.event.EventAdmin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class UploadSecurityEventsTest {

    private final List<Event> posted = new ArrayList<>();
    private final AtomicLong now = new AtomicLong(1_000_000L);
    private EventAdmin bus;
    private UploadSecurityEvents events;
    private HttpServletRequest request;
    private ClamavService scanner;
    private ClamavFilter filter;

    @BeforeEach
    void setUp() throws Exception {
        bus = mock(EventAdmin.class);
        doAnswer(call -> posted.add(call.getArgument(0))).when(bus).postEvent(any());
        events = new UploadSecurityEvents(bus, () -> "alice", now::get);
        final byte[] body = "the content of the file".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        request = mock(HttpServletRequest.class);
        when(request.getMethod()).thenReturn("POST");
        when(request.getContentType()).thenReturn("application/octet-stream");
        when(request.getContentLengthLong()).thenReturn((long) body.length);
        when(request.getRemoteAddr()).thenReturn("192.0.2.10");
        when(request.getRequestURI()).thenReturn("/modules/forms/live/fileupload;jsessionid=abc");
        when(request.getInputStream()).thenReturn(new ClamavFilterDoFilterTest.ByteArrayServletInputStream(body));
        scanner = mock(ClamavService.class);
        when(scanner.ping()).thenReturn(true);
        filter = new ClamavFilter();
        filter.setClamavService(scanner);
        filter.setSecurityEvents(events);
    }

    private void upload(FilterChain chain) throws Exception {
        filter.doFilter(request, mock(HttpServletResponse.class), chain);
    }

    private Event onlyEvent() {
        assertThat(posted).hasSize(1);
        assertThat(posted.get(0).getTopic()).isEqualTo("org/jahia/community/security/audit/UPLOAD_REFUSED");
        return posted.get(0);
    }

    @Test
    @DisplayName("malware: the event gives the user, the address, the path and the name of the malware, and no session identifier")
    void malware() throws Exception {
        when(scanner.scan(any())).thenReturn(new Result(Status.FAILED, "stream: Eicar FOUND", "Eicar"));

        upload(mock(FilterChain.class));

        final Event event = onlyEvent();
        assertThat(event.getProperty("actor")).isEqualTo("alice");
        assertThat(event.getProperty("sourceIp")).isEqualTo("192.0.2.10");
        assertThat(event.getProperty("path")).isEqualTo("/modules/forms/live/fileupload");
        assertThat(event.getProperty("method")).isEqualTo("POST");
        assertThat(event.getProperty("malwareName")).isEqualTo("Eicar");
        assertThat(event.getProperty("reason")).isEqualTo("malware");
        assertThat(event.getProperty("outcome")).isEqualTo("denied");
        assertThat(event.getProperty("category")).isEqualTo("malware");
    }

    @Test
    @DisplayName("a clean upload posts nothing")
    void clean() throws Exception {
        when(scanner.scan(any())).thenReturn(new Result(Status.PASSED, "stream: OK"));

        upload(mock(FilterChain.class));

        assertThat(posted).isEmpty();
    }

    @Test
    @DisplayName("a clean upload whose request fails after the filter is not a refused upload")
    void failureAfterTheFilter() throws Exception {
        when(scanner.scan(any())).thenReturn(new Result(Status.PASSED, "stream: OK"));
        final FilterChain chain = mock(FilterChain.class);
        doThrow(new ServletException("the application failed")).when(chain).doFilter(any(), any());

        upload(chain);

        assertThat(posted).isEmpty();
    }

    @Test
    @DisplayName("scanner down, body too large and unreadable body each give their reason")
    void otherReasons() throws Exception {
        when(scanner.ping()).thenReturn(false);
        upload(mock(FilterChain.class));
        when(scanner.ping()).thenReturn(true);
        when(request.getInputStream()).thenThrow(new java.io.IOException("broken connection"));
        upload(mock(FilterChain.class));
        when(request.getContentLengthLong()).thenReturn(ClamavConstants.DEFAULT_MAX_SCAN_BYTES + 1);
        upload(mock(FilterChain.class));

        assertThat(posted).extracting(event -> event.getProperty("reason"))
                .containsExactly("scannerUnavailable", "scanError", "tooLarge");
    }

    @Test
    @DisplayName("each reason has its own limit, and the next event says how many were left out")
    void limits() {
        for (int i = 0; i < 25; i++) {
            events.uploadRefused(request, Refusal.SCANNER_UNAVAILABLE, null);
        }
        assertThat(posted).hasSize(10);

        events.uploadRefused(request, Refusal.MALWARE, "Eicar");
        assertThat(posted).hasSize(11);

        now.addAndGet(60_000L);
        events.uploadRefused(request, Refusal.SCANNER_UNAVAILABLE, null);
        assertThat(posted.get(11).getProperty("silencedEvents")).isEqualTo(15L);
    }

    @Test
    @DisplayName("one address with many infected files does not hide the infected file of another address")
    void malwareLimitOfAnAddress() {
        for (int i = 0; i < 200; i++) {
            events.uploadRefused(request, Refusal.MALWARE, "Eicar");
        }
        assertThat(posted).hasSize(UploadSecurityEvents.MALWARE_EVENTS_PER_ADDRESS);

        when(request.getRemoteAddr()).thenReturn("192.0.2.20");
        events.uploadRefused(request, Refusal.MALWARE, "Eicar");
        assertThat(posted.get(10).getProperty("sourceIp")).isEqualTo("192.0.2.20");

        when(request.getRemoteAddr()).thenReturn("192.0.2.10");
        now.addAndGet(60_000L);
        events.uploadRefused(request, Refusal.MALWARE, "Eicar");
        assertThat(posted.get(11).getProperty("silencedEvents")).isEqualTo(190L);
    }

    @Test
    @DisplayName("the limit of the node keeps the count of the limit of an address")
    void malwareLimitOfTheNode() {
        for (int i = 0; i < 15; i++) {
            events.uploadRefused(request, Refusal.MALWARE, "Eicar");
        }
        now.addAndGet(60_000L);
        for (int i = 0; i < Refusal.MALWARE.eventsPerMinute(); i++) {
            when(request.getRemoteAddr()).thenReturn("203.0.113." + i);
            events.uploadRefused(request, Refusal.MALWARE, "Eicar");
        }
        when(request.getRemoteAddr()).thenReturn("192.0.2.10");
        events.uploadRefused(request, Refusal.MALWARE, "Eicar");
        now.addAndGet(60_000L);
        events.uploadRefused(request, Refusal.MALWARE, "Eicar");

        assertThat(posted.get(posted.size() - 1).getProperty("silencedEvents")).isEqualTo(6L);
    }

    @Test
    @DisplayName("during an elevation of jahia-sudo, the actor is the real user")
    void elevatedUser() {
        when(request.getAttribute(UploadSecurityEvents.SUDO_REAL_USER)).thenReturn("bob");

        events.uploadRefused(request, Refusal.MALWARE, "Eicar");

        assertThat(onlyEvent().getProperty("actor")).isEqualTo("bob");
        assertThat(onlyEvent().getProperty("effectiveUser")).isEqualTo("alice");
    }

    @Test
    @DisplayName("an answer that cannot be sent gives one event, with the real reason")
    void oneEventWhenTheAnswerFails() throws Exception {
        when(scanner.scan(any())).thenReturn(new Result(Status.FAILED, "stream: Eicar FOUND", "Eicar"));
        final HttpServletResponse response = mock(HttpServletResponse.class);
        doThrow(new java.io.IOException("the client left")).when(response).sendError(403);

        filter.doFilter(request, response, mock(FilterChain.class));

        assertThat(onlyEvent().getProperty("reason")).isEqualTo("malware");
    }

    @Test
    @DisplayName("no bus, a bus that fails and an unknown user never break the answer")
    void neverFails() {
        assertThatCode(() -> new UploadSecurityEvents().uploadRefused(request, Refusal.MALWARE, "Eicar"))
                .doesNotThrowAnyException();
        final EventAdmin broken = mock(EventAdmin.class);
        doThrow(new IllegalStateException("the bus is gone")).when(broken).postEvent(any());
        final UploadSecurityEvents failing = new UploadSecurityEvents(broken, () -> null, now::get);

        assertThatCode(() -> failing.uploadRefused(request, Refusal.MALWARE, "a\r\nb")).doesNotThrowAnyException();
        verify(broken).postEvent(any());
    }

    @Test
    @DisplayName("the new bus stays when the old one leaves afterwards")
    void rebinding() {
        final EventAdmin newBus = mock(EventAdmin.class);
        events.setEventAdmin(newBus);
        events.unsetEventAdmin(bus);

        events.uploadRefused(request, Refusal.MALWARE, "a\r\nb");

        verify(newBus).postEvent(any());
        assertThat(posted).isEmpty();
    }
}
